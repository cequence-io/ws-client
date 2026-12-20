package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.service.{
  JsonStreamFrames,
  WSClientEngine,
  WSClientOutputStreamCore
}
import io.cequence.wsclient.stream.{
  AsyncCall,
  AsyncStream,
  Bytes,
  DeferredPublisher,
  ErrorMappedPublisher,
  JsonStreamPipes,
  StreamTransformers,
  TransformPublisher,
  ZioCompiler,
  ZioInterop
}
import org.reactivestreams.FlowAdapters
import play.api.libs.json.JsValue
import zio.http.netty.NettyConfig
import zio.http.netty.client.NettyClientDriver
import zio.http.{
  Body,
  Boundary,
  Client,
  ClientDriver,
  DnsResolver,
  Form,
  FormField,
  Header,
  Headers,
  MediaType,
  Method,
  QueryParams,
  Request,
  Response,
  URL,
  ZClient
}
import zio.interop.reactivestreams.Adapters
import zio.stream.ZStream
import zio.{Cause, Chunk, Exit, Runtime, Scope, Unsafe, ZEnvironment, ZIO, ZLayer}

import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.PrematureChannelClosureException
import io.netty.handler.ssl.{OpenSsl, SslContext, SslProvider}
import io.netty.channel.{Channel, ChannelFactory, EventLoopGroup, MultiThreadIoEventLoopGroup}
import io.netty.util.concurrent.{DefaultThreadFactory, ThreadPerTaskExecutor}

import java.io.File
import java.lang.reflect.Constructor
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.UnresolvedAddressException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{Flow, TimeoutException}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/**
 * A SITE-STATELESS engine on the [[https://zio.dev/zio-http zio-http]] client (Netty) and the
 * ZIO runtime. Every call takes a [[io.cequence.wsclient.domain.SiteBinding]] carrying the
 * base URL, auth context, error recovery and logging label; the `Future`-based engine contract
 * is served by running each ZIO effect to a `Future`.
 *
 *   - NATIVE CALLS (since 1.3.0): the `execXRichCall` twins return the request's ZIO effect as
 *     an [[io.cequence.wsclient.stream.AsyncCall]] leaf - compiled for ZIO (`toZIO`) it runs
 *     in the calling fiber, and interrupting the fiber aborts the request; the `Future`
 *     methods run the same effect
 *   - OUTPUT streaming via the backend-agnostic
 *     [[io.cequence.wsclient.service.WSClientOutputStreamCore]] (`java.util.concurrent.Flow`)
 *     contract, with the same framing / `[DONE]` pipeline as the jdk engine. The HTTP status
 *     is checked before any body byte is exposed: a non-2xx response fails the stream with a
 *     structured `CequenceWSHttpStatusException` (status code + bounded body) instead of being
 *     parsed as data. No input streaming (that capability is akka/pekko `Source`-typed).
 *   - timeouts: `connectTimeout` -> zio-http `connectionTimeout` (default 5 s); `readTimeout`
 * -> `idleTimeout`, a read-idle timeout on the channel (default 120 s - it also bounds the gap
 * between SSE events); `pooledConnectionIdleTimeout` -> the idle TTL of the dynamic connection
 * pool (default 60 s); `requestTimeout` (default 120 s) is applied per call and bounds the
 * whole exchange for plain calls, but only the wait for the response headers for streams (a
 * long-lived stream is bounded by the read-idle timeout instead)
 *   - redirects are never followed; query-param values are taken raw and percent-encoded (the
 *     jdk/sttp/pekko-http contract)
 *   - `proxyURL` is honored through Netty's HTTP proxy handler, which tunnels via `CONNECT`.
 *     Unlike the Play/jdk/sttp engines, the TARGET host name is still resolved through local
 *     DNS (the tunnel goes to the resolved address) - on networks where only the proxy can
 *     resolve external names, use one of those engines
 *   - a caller-provided `Content-Type` (auth or extra headers) overrides the default of JSON,
 *     file and URL-encoded bodies; multipart bodies keep their generated boundary type
 *   - multipart file parts are sent under the file's base name (or the given display name) -
 *     never the local path
 *
 * Lifecycle: engines created by discovery (`WSClientEngineRegistry`) OWN their client stack -
 * a Netty driver (event loops on DAEMON threads, so a leaked engine cannot block JVM exit, and
 * a DNS resolver) plus the client's connection pool - and release it on `close()`
 * (idempotent). Engines built on a caller-supplied `Client` (`apply` / `layer`) never close
 * it.
 */
final class ZioHttpWSClientEngine private[ws] (
  client: Client,
  runtime: Runtime[Any],
  override val transportSettings: TransportSettings,
  owned: Option[ZioHttpWSClientEngine.OwnedStack]
)(
  implicit override protected val ec: ExecutionContext
) extends WSClientEngine
    with WSClientOutputStreamCore
    with EngineSupport {

  import ZioHttpWSClientEngine._

  /**
   * A new engine with its own client (connection pool) built from `transportSettings`, closed
   * independently of this one. With `reuseExecContext = true` (default) and an OWNED stack,
   * the copy shares this engine's Netty driver (event loops, DNS resolver) - close this engine
   * after its copies. Otherwise (or for an engine on a caller-supplied `Client`) the copy gets
   * its own complete, owned stack.
   */
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): ZioHttpWSClientEngine = {
    val stack = owned.filter(_ => reuseExecContext) match {
      case Some(original) => clientStack(original.driverEnvironment, transportSettings)
      case None           => fullStack(transportSettings)
    }
    fromStack(stack, transportSettings)
  }

  private val timeouts: Timeouts = resolvedTimeouts(transportSettings)

  private val requestTimeout: zio.Duration =
    zio.Duration.fromMillis(timeouts.requestTimeout.getOrElse(0).toLong)

  // deadline for reading a non-2xx stream's body (for the error message only)
  private val errorBodyReadTimeout: zio.Duration =
    zio.Duration.fromMillis(
      math.min(requestTimeout.toMillis, EngineSupport.ErrorBodyReadTimeoutMs.toLong)
    )

  override protected def defaultRecoverErrors
    : String => PartialFunction[Throwable, RichResponse] =
    ZioHttpWSClientEngine.defaultRecoverErrors

  /////////
  // GET //
  /////////

  override def execGETRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.GET,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      noBody
    )

  //////////
  // POST //
  //////////

  override def execPOSTRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  override def execPOSTBodyRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(body)
    )

  override def execPOSTMultipartRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    fileParams: Seq[(String, File, Option[String])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes,
    useInMemoryBody: Boolean = false
  )(
    implicit filePartToContent: FilePart => String = contentTypeByExtension
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      multipartBody(fileParams, bodyParams, useInMemoryBody)
    )

  override def execPOSTURLEncodedRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      urlEncodedBody(bodyParams)
    )

  override def execPOSTFileRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      acceptableStatusCodes,
      fileBody(file)
    )

  ////////////
  // DELETE //
  ////////////

  override def execDELETERich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.DELETE,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      noBody
    )

  ///////////
  // PATCH //
  ///////////

  override def execPATCHRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.PATCH,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  /////////
  // PUT //
  /////////

  override def execPUTRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  override def execPUTBodyRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(body)
    )

  override def execPUTMultipartRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    fileParams: Seq[(String, File, Option[String])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes,
    useInMemoryBody: Boolean = false
  )(
    implicit filePartToContent: FilePart => String = contentTypeByExtension
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      multipartBody(fileParams, bodyParams, useInMemoryBody)
    )

  override def execPUTFileRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      acceptableStatusCodes,
      fileBody(file)
    )

  ////////////////////////////////
  // Calls (native, since 1.3.0) //
  ////////////////////////////////

  // the calls are this engine's own ZIO effects (`ZioInterop.engineCall`): compiled for ZIO
  // (`toZIO`) they run in the calling fiber - no bridge, and interrupting the fiber aborts the
  // request; `toFuture` runs them on this engine's runtime (one bridge). The Rich methods above
  // run the SAME effect (`send`); they differ only in when and where the request context is
  // evaluated: at the call on the calling thread there, per run here

  override def execGETRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.GET,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      noBody
    )

  override def execPOSTRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  override def execPOSTBodyRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(body)
    )

  override def execPOSTMultipartRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    fileParams: Seq[(String, File, Option[String])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes,
    useInMemoryBody: Boolean = false
  )(
    implicit filePartToContent: FilePart => String = contentTypeByExtension
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      multipartBody(fileParams, bodyParams, useInMemoryBody)
    )

  override def execPOSTURLEncodedRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      urlEncodedBody(bodyParams)
    )

  override def execPOSTFileRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.POST,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      acceptableStatusCodes,
      fileBody(file)
    )

  override def execDELETERichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.DELETE,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      noBody
    )

  override def execPATCHRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.PATCH,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  override def execPUTRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(toJsBodyObject(bodyParams))
    )

  override def execPUTBodyRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      jsonBody(body)
    )

  override def execPUTMultipartRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    fileParams: Seq[(String, File, Option[String])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes,
    useInMemoryBody: Boolean = false
  )(
    implicit filePartToContent: FilePart => String = contentTypeByExtension
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      acceptableStatusCodes,
      multipartBody(fileParams, bodyParams, useInMemoryBody)
    )

  override def execPUTFileRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    requestCall(
      site,
      Method.PUT,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      acceptableStatusCodes,
      fileBody(file)
    )

  ///////////////////////
  // Any method / body //
  ///////////////////////

  override def execRich(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    WSClientEngine.withRequestMethod(method, body) { m =>
      execRequest(
        site,
        Method.fromString(m),
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        acceptableStatusCodes,
        requestBody(body),
        defaultContentType(body)
      )
    }

  override def execRichCall(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    WSClientEngine.withRequestMethodCall(method, body) { m =>
      requestCall(
        site,
        Method.fromString(m),
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        acceptableStatusCodes,
        requestBody(body),
        defaultContentType(body)
      )
    }

  ////////////////////////
  // Streaming (output) //
  ////////////////////////

  override def execJsonStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    framingDelimiter: String = JsonStreamFrames.DefaultFramingDelimiter,
    maxFrameLength: Option[Int] = None,
    stripPrefix: Option[String] = None,
    stripSuffix: Option[String] = None
  ): Flow.Publisher[JsValue] = {
    val framed = new TransformPublisher(
      execRawStreamPublisher(
        site,
        endPoint,
        method,
        endPointParam,
        params,
        bodyParams,
        extraHeaders
      ),
      () =>
        new StreamTransformers.DelimiterFramer(
          framingDelimiter.getBytes(StandardCharsets.UTF_8),
          maxFrameLength.getOrElse(JsonStreamFrames.DefaultMaxFrameLength)
        )
    )

    val json = new TransformPublisher(
      framed,
      () => new StreamTransformers.JsonFrameParser(stripPrefix, stripSuffix)
    )

    new ErrorMappedPublisher(json, mapStreamError(site, endPoint))
  }

  override def execRawStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): Flow.Publisher[ByteBuffer] =
    // deferred: the request fires only when the first subscriber arrives (cold publisher),
    // and a second subscription is rejected (single-shot)
    new DeferredPublisher(() => {
      val bytes = bodyChunks(
        site,
        endPoint,
        method,
        endPointParam,
        params,
        bodyParams,
        extraHeaders
      ).map(chunk => ByteBuffer.wrap(chunk.toArray))

      val publisher = Unsafe.unsafe { implicit u =>
        runtime.unsafe.run(Adapters.streamToPublisher(bytes)).getOrThrowFiberFailure()
      }

      new ErrorMappedPublisher(
        FlowAdapters.toFlowPublisher(publisher),
        mapStreamError(site, endPoint)
      )
    })

  // backend-neutral streams as NATIVE ZIO leaves (since 1.2.0): a ZIO consumer (`toZStream`,
  // `toZByteStream`) gets this engine's own stream - no bridge; any other consumer runs it on
  // this engine's runtime. The request fires per run (`ZStream.suspend`), and interrupting
  // the run closes its scope, which aborts the request
  override def execJsonAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)],
    framingDelimiter: String,
    maxFrameLength: Option[Int],
    stripPrefix: Option[String],
    stripSuffix: Option[String]
  ): AsyncStream[JsValue] =
    execRawAsyncStream(site, endPoint, method, endPointParam, params, bodyParams, extraHeaders)
      .via(
        JsonStreamPipes.jsonFrames(
          framingDelimiter,
          maxFrameLength.getOrElse(JsonStreamFrames.DefaultMaxFrameLength),
          stripPrefix,
          stripSuffix
        )
      )
      .mapError { case e => mapStreamError(site, endPoint)(e) }

  override def execRawAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): AsyncStream[Bytes] =
    ZioInterop.byteChunkEngineLeaf(
      ZStream.suspend(
        bodyChunks(site, endPoint, method, endPointParam, params, bodyParams, extraHeaders)
          // the Cequence taxonomy, as on the publisher path (a defect too; an interruption
          // stays one)
          .mapErrorCause(cause =>
            ZioCompiler
              .failureOf(cause)
              .fold(cause)(error => Cause.fail(mapStreamError(site, endPoint)(error)))
          )
      ),
      runtime
    )

  // the response's head, then its parts, as a NATIVE ZIO leaf (`execStreamRichCall`):
  // pre-head failures carry the `execRich` default normalization (matching `execRich` so
  // `site.recoverErrors` sees the same exception); body failures carry `mapStreamError`. For a
  // non-acceptable status the child request scope closes immediately after reading the bounded
  // diagnostic body, before `ResponseHead` is emitted
  override protected def responsePartStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] = {
    val label = serviceAndEndpoint(site, Some(endPoint))
    val headErrorMapper: Cause[Throwable] => Cause[Throwable] = cause =>
      ZioCompiler.failureOf(cause).fold(cause) {
        // a request that cannot be built: that exception itself
        case unbuilt: ZioHttpWSClientEngine.UnbuiltRequest => Cause.fail(unbuilt.getCause)
        case error => Cause.fail(mapHeadError(label, error))
      }
    val bodyErrorMapper: Cause[Throwable] => Cause[Throwable] = cause =>
      ZioCompiler.failureOf(cause).fold(cause) { error =>
        Cause.fail(mapStreamError(site, endPoint)(error))
      }

    ZioInterop.engineLeaf(
      ZStream.unwrapScoped[Any](
        ZIO.scopeWith { outerScope =>
          outerScope.fork.flatMap { requestScope =>
            streamedResponse(
              site,
              Method.fromString(method),
              endPoint,
              endPointParam,
              params,
              extraHeaders,
              requestBody(body),
              defaultContentType(body),
              acceptable
            ).provideSomeEnvironment[Any](_.add[Scope](requestScope))
              .mapErrorCause(headErrorMapper)
              .flatMap { case (head, chunks) =>
                if (head.errorBody.isDefined)
                  requestScope.close(Exit.unit).as(ZStream.succeed[ResponsePart](head))
                else
                  ZIO.succeed(
                    ZStream.succeed[ResponsePart](head) ++
                      chunks
                        .map(chunk => ResponseChunk(ZioCompiler.FromChunk(chunk)))
                        .mapErrorCause(bodyErrorMapper)
                  )
              }
          }
        }
      ),
      runtime
    )
  }

  private def mapHeadError(
    label: String,
    e: Throwable
  ): Throwable = {
    val normalized = e match {
      case p: PrematureChannelClosureException => closedBeforeResponse(label, p)
      case other                               => other
    }
    val defaultPF = ZioHttpWSClientEngine.defaultRecoverErrors(label)
    if (defaultPF.isDefinedAt(normalized))
      try {
        defaultPF(normalized)
        normalized
      } catch {
        case NonFatal(mapped) => mapped
      }
    else normalized
  }

  // the response body as received, once the status was checked (2xx, else a structured
  // failure); built per call - the request context, the body and the request itself are
  // evaluated when the stream runs
  private def bodyChunks(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): ZStream[Any, Throwable, Chunk[Byte]] = {
    val label = serviceAndEndpoint(site, Some(endPoint))
    val body = if (bodyParams.nonEmpty) jsonBody(toJsBodyObject(bodyParams)) else noBody

    ZStream.unwrapScoped[Any](
      streamedResponse(
        site,
        Method.fromString(method),
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        body,
        None,
        code => code / 100 == 2
      ).mapError {
        case unbuilt: ZioHttpWSClientEngine.UnbuiltRequest =>
          unbuilt.getCause // mapped as any other failure
        case error => error
      }.flatMap { case (head, chunks) =>
        head.errorBody match {
          case None => ZIO.succeed(chunks)
          // never expose an error page as stream data
          case Some(errorBody) =>
            ZIO.fail(EngineSupport.streamStatusException(label, head.code, errorBody))
        }
      }
    )
  }

  // a streaming request's response, once its status and headers arrived (within the request
  // timeout): the head, and - for an acceptable status - the body's chunks as received. For
  // any other status the head carries a bounded diagnostic of the body and the body is empty:
  // at most EngineSupport.MaxErrorBodyBytes are read, within the error-body read timeout, so a
  // huge or never-ending error body is neither buffered nor able to stall the stream. A
  // request that cannot be built fails with an UnbuiltRequest
  private def streamedResponse(
    site: SiteBinding,
    method: Method,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    body: BodyFactory,
    defaultContentType: Option[String],
    acceptable: Int => Boolean
  ): ZIO[Scope, Throwable, (ResponseHead, ZStream[Any, Throwable, Chunk[Byte]])] = {
    val label = serviceAndEndpoint(site, Some(endPoint))

    ZIO
      .suspend(
        buildRequest(
          site,
          method,
          endPoint,
          endPointParam,
          params,
          extraHeaders,
          body,
          defaultContentType
        )
      )
      .mapError(new ZioHttpWSClientEngine.UnbuiltRequest(_))
      .flatMap(request =>
        ZClient.streaming(request).provideSomeEnvironment[Scope](_.add[Client](client))
      )
      .timeoutFail(timeoutException(label))(requestTimeout)
      .flatMap { response =>
        val code = response.status.code
        val headers = headerMap(response)

        if (acceptable(code))
          ZIO.succeed((ResponseHead(code, headers, None), response.body.asStream.chunks))
        else
          response.body.asStream
            .take(EngineSupport.MaxErrorBodyBytes.toLong)
            .catchAll(_ => ZStream.empty)
            .interruptAfter(errorBodyReadTimeout)
            .runCollect
            .map(bytes =>
              (
                ResponseHead(
                  code,
                  headers,
                  Some(new String(bytes.toArray, StandardCharsets.UTF_8))
                ),
                ZStream.empty: ZStream[Any, Throwable, Chunk[Byte]]
              )
            )
      }
  }

  private def mapStreamError(
    site: SiteBinding,
    endPoint: String
  )(
    e: Throwable
  ): Throwable = {
    def label = serviceAndEndpoint(site, Some(endPoint))

    e match {
      case ce: CequenceWSException => ce
      // Reactive Streams contract violations (e.g. a second subscription to a one-shot
      // publisher) are caller errors, not transport failures - pass them through unmapped
      case ise: IllegalStateException => ise
      case e if isTimeout(e) =>
        new CequenceWSTimeoutException(s"$label: Time out. ${ThrowableUtil.describe(e)}.", e)
      case e if isUnknownHost(e) =>
        new CequenceWSUnknownHostException(
          s"$label: Host name cannot be resolved. ${ThrowableUtil.describe(e)}.",
          e
        )
      case e: PrematureChannelClosureException => closedBeforeResponse(label, e)
      case e =>
        new CequenceWSException(s"$label: Fatal problem! ${ThrowableUtil.describe(e)}.", e)
    }
  }

  // zio-http fails a request whose connection closed before a response arrived with Netty's
  // PrematureChannelClosureException alone - also when the TLS handshake failed: zio-http fails
  // the request on the channel's close, and the handshake's exception reaches only Netty's log
  // (the pipeline's tail). Name the likely cause, keeping zio-http's exception as the cause
  private def closedBeforeResponse(
    label: String,
    e: PrematureChannelClosureException
  ): CequenceWSException =
    new CequenceWSException(
      s"$label: The connection closed before a response arrived. Over https that is usually a " +
        "failed TLS handshake (an untrusted certificate, a host name mismatch, or no protocol, " +
        "cipher or key exchange in common), whose exception zio-http does not pass on: Netty " +
        "logs it (io.netty.channel.DefaultChannelPipeline, WARN), and " +
        "-Djavax.net.debug=ssl:handshake shows the handshake.",
      e
    )

  /////////
  // Aux //
  /////////

  // the Future methods: the request context and the body parameters are evaluated NOW, on the
  // calling thread (as on every other engine - a context function may read caller-thread
  // state), outside the request timeout and the site's error recovery; a throw there fails
  // the returned Future (a Future-returning method never throws)
  private def execRequest(
    site: SiteBinding,
    method: Method,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    acceptableStatusCodes: Seq[Int],
    body: => BodyFactory,
    defaultContentType: Option[String] = None
  ): Future[RichResponse] =
    Try(
      buildRequest(
        site,
        method,
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        body,
        defaultContentType
      )
    ) match {
      case Success(request) => run(send(site, endPoint, acceptableStatusCodes, request))
      case Failure(e)       => Future.failed(e)
    }

  // the calls: the same, per RUN - on the fiber when compiled for ZIO
  private def requestCall(
    site: SiteBinding,
    method: Method,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    acceptableStatusCodes: Seq[Int],
    body: => BodyFactory,
    defaultContentType: Option[String] = None
  ): AsyncCall[RichResponse] =
    ZioInterop.engineCall(
      ZIO
        .attempt(
          buildRequest(
            site,
            method,
            endPoint,
            endPointParam,
            params,
            extraHeaders,
            body,
            defaultContentType
          )
        )
        .flatMap(request => send(site, endPoint, acceptableStatusCodes, request)),
      runtime
    )

  // one request as a ZIO effect: what both paths run. Bounded by the request timeout (which
  // interrupts - aborts - the request), then the site's error recovery (a defect counts as a
  // failure there, as it did when the recovery ran on the Future; an interruption is not
  // offered to it). Interrupting the effect aborts the request
  private def send(
    site: SiteBinding,
    endPoint: String,
    acceptableStatusCodes: Seq[Int],
    request: ZIO[Any, Throwable, Request]
  ): ZIO[Any, Throwable, RichResponse] = {
    val label = serviceAndEndpoint(site, Some(endPoint))

    val effect = for {
      built <- request
      response <- ZClient.batched(built).provideEnvironment(ZEnvironment[Client](client))
      // a batched response's body is in memory: read once - the text UTF-8, as zio-http's
      // `asString` decodes it, the raw bytes kept where they differ (binary-safe `bytes`)
      bytes <- response.body.asArray
      richResponse <- ZIO.attempt(
        toRichResponse(site, endPoint, response, bytes, acceptableStatusCodes)
      )
    } yield richResponse

    effect.timeoutFail(timeoutException(label))(requestTimeout).catchAllCause { cause =>
      ZioCompiler.failureOf(cause) match {
        case None          => ZIO.refailCause(cause)
        case Some(failure) =>
          // a connection closed before a response (a failed TLS handshake, on zio-http) is
          // offered to the recovery - and fails the call - with its likely cause named
          val error = failure match {
            case e: PrematureChannelClosureException => closedBeforeResponse(label, e)
            case other                               => other
          }
          // one evaluation of the recovery's guards; a throw in it is the failure
          ZIO
            .attempt(
              recoverErrors(site)(label).applyOrElse[Throwable, Any](error, NotRecovered)
            )
            .flatMap { recovered =>
              if (recovered.asInstanceOf[AnyRef] ne NotRecoveredMarker)
                ZIO.succeed(recovered.asInstanceOf[RichResponse])
              else if (error eq failure) ZIO.refailCause(cause)
              else ZIO.fail(error)
            }
      }
    }
  }

  private def buildRequest(
    site: SiteBinding,
    method: Method,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    body: BodyFactory,
    defaultContentType: Option[String]
  ): ZIO[Any, Throwable, Request] = {
    // resolved ONCE per request, so its headers and query params always come from the same
    // evaluation of a dynamic context (e.g. the same tenant/token)
    val requestContext = site.requestContextFn()
    val callerHeaders = requestContext.authHeaders ++ extraHeaders
    val callerContentType = callerHeaders.exists { case (name, _) => isContentType(name) }
    // a body's own type, sent as a header (a caller-provided one wins)
    val headers =
      if (callerContentType) callerHeaders
      else defaultContentType.map("Content-Type" -> _).toSeq ++ callerHeaders

    for {
      url <- ZIO.fromEither(requestUrl(site, requestContext, endPoint, endPointParam, params))
      // an https request in a JVM whose TLS cannot start fails here, with the cause named -
      // zio-http would report it as an empty ClosedChannelException (Netty's channel
      // initializer fails, its exception only logged). Netty builds its own TLS context (not
      // the JVM's default one); on OpenSSL only where that depends on the JDK's TLS
      _ <- ZIO.fromEither(
        (if (ZioHttpWSClientEngine.checksJdkTls)
           TlsPreflight.failureFor(url.encode, defaultContext = false)
         else None).toLeft(())
      )
      requestBody <- body(callerContentType)
    } yield Request(
      method = method,
      url = url,
      headers = Headers(joinRepeated(headers).map { case (name, value) =>
        Header.Custom(name, value)
      }),
      body = requestBody
    )
  }

  // zio-http's Netty conversion keeps ONE value per header name (`set`; only a few response
  // headers are added): a name the caller repeats - Anthropic sends one `anthropic-beta` line
  // per flag - goes out as one line with its values joined, which RFC 9110 defines as the same
  // field (`; ` for Cookie, RFC 6265). Content-Type is single-valued - joined it would be
  // malformed - so its LAST value wins, as on jdk / pekko-http and as here up to 1.2.0: a
  // per-call value overrides the site's. Names compare case-insensitively; the first spelling
  // and the order of first appearance are kept. Up to 1.2.0 only the last value went out
  private[ws] def joinRepeated(headers: Seq[(String, String)]): Seq[(String, String)] =
    headers.foldLeft(Vector.empty[(String, String)]) { case (joined, (name, value)) =>
      joined.indexWhere { case (seen, _) => seen.equalsIgnoreCase(name) } match {
        case -1 => joined :+ (name -> value)
        case i =>
          val (seen, values) = joined(i)
          val combined =
            if (isContentType(seen)) value
            else if (seen.equalsIgnoreCase("cookie")) values + "; " + value
            else values + ", " + value
          joined.updated(i, seen -> combined)
      }
    }

  private def toRichResponse(
    site: SiteBinding,
    endPoint: String,
    response: Response,
    bytes: Array[Byte],
    acceptableStatusCodes: Seq[Int]
  ): RichResponse = {
    val code = response.status.code
    val body =
      ResponseBodies(bytes, StandardCharsets.UTF_8, serviceName(site), Some(endPoint))

    SimpleRichResponse(
      if (acceptableStatusCodes.contains(code))
        Some(body)
      else None,
      status = StatusData(code, body.string),
      headers = headerMap(response)
    )
  }

  private def headerMap(response: Response): Map[String, Seq[String]] =
    response.headers.toList.groupBy(_.headerName).map { case (name, headers) =>
      name -> headers.map(_.renderedValue)
    }

  // zio-http parses and re-renders the URL: the wire form is zio-http's rendering of it
  override def wireUrl(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil
  ): String =
    requestUrl(site, site.requestContextFn(), endPoint, endPointParam, params) match {
      case Right(url) => url.encode
      case Left(e)    => throw e
    }

  private def requestUrl(
    site: SiteBinding,
    requestContext: WsRequestContext,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])]
  ): Either[Exception, URL] = {
    val queryParams = (params ++ requestContext.extraParams.map { case (key, value) =>
      (key, Some(value))
    }).collect { case (key, Some(value)) => (key, value.toString) }

    URL.decode(site.createURL(Some(endPoint), endPointParam)).map { baseUrl =>
      // appended to (never replacing) a query already embedded in coreUrl/endPoint
      if (queryParams.isEmpty) baseUrl
      else
        baseUrl.addQueryParams(
          QueryParams(queryParams.map { case (key, value) =>
            key -> Chunk.single(value)
          }: _*)
        )
    }
  }

  // a body, given whether the CALLER already supplies a Content-Type header: zio-http lets a
  // body's own media type win over the request headers, so bodies whose type the caller may
  // override are built without one in that case
  private type BodyFactory = Boolean => ZIO[Any, Throwable, Body]

  private val noBody: BodyFactory = _ => ZIO.succeed(Body.empty)

  private def jsonBody(json: JsValue): BodyFactory = callerContentType => {
    val body = Body.fromString(renderJsonBody(json))
    ZIO.succeed(if (callerContentType) body else body.contentType(MediaType.application.json))
  }

  // an `execRich` body: JSON as every JSON body; text and bytes unchanged, their type sent as
  // a header (`defaultContentType`) - zio-http would re-render a media type
  private def requestBody(body: RequestBody): BodyFactory = body match {
    case RequestBody.Empty           => noBody
    case RequestBody.Json(json)      => jsonBody(json)
    case RequestBody.Text(text, _)   => bytesBody(Bytes.utf8(text))
    case RequestBody.Binary(data, _) => bytesBody(data)
  }

  private def bytesBody(bytes: Bytes): BodyFactory = {
    val body = Body.fromArray(RequestBody.wholeArray(bytes))
    _ => ZIO.succeed(body)
  }

  // the header a text / binary body sends unless the caller sent one (a JSON body sets its own)
  private def defaultContentType(body: RequestBody): Option[String] = body match {
    case RequestBody.Empty | RequestBody.Json(_) => None
    case RequestBody.Text(_, mediaType)          => Some(mediaType)
    case RequestBody.Binary(_, mediaType)        => Some(mediaType)
  }

  private def fileBody(file: File): BodyFactory = callerContentType =>
    Body
      .fromFile(file)
      .map(body =>
        if (callerContentType) body else body.contentType(MediaType.application.`octet-stream`)
      )

  private def urlEncodedBody(bodyParams: Seq[(String, Option[Any])]): BodyFactory =
    callerContentType => {
      val form = Form(bodyParams.collect { case (key, Some(value)) =>
        FormField.simpleField(key, value.toString)
      }: _*)
      val body = Body.fromString(form.urlEncoded(StandardCharsets.UTF_8))
      ZIO.succeed(
        if (callerContentType) body
        else body.contentType(MediaType.application.`x-www-form-urlencoded`)
      )
    }

  private def multipartBody(
    fileParams: Seq[(String, File, Option[String])],
    bodyParams: Seq[(String, Option[Any])],
    useInMemoryBody: Boolean
  )(
    implicit filePartToContent: FilePart => String
  ): BodyFactory = _ => {
    // sent under the base name (or the given display name) - never the local path
    val fileParts = fileParams.map { case (key, file, displayName) =>
      (FilePart(key, file.getPath, Some(displayName.getOrElse(file.getName))), file)
    }
    val dataParts = bodyParams.collect { case (key, Some(value)) => (key, value.toString) }

    if (useInMemoryBody)
      // fully materialized body with a known Content-Length - avoids chunked transfer
      // encoding, which some backends/proxies (e.g. Cloudflare) reject
      ZIO.attemptBlocking {
        val boundary = MultipartBodyBuilder.generateBoundary
        val formData = MultipartFormData(
          dataParts = EngineSupport.groupValues(dataParts),
          files = fileParts.map(_._1)
        )
        Body
          .fromArray(MultipartBodyBuilder.buildInMemory(formData, boundary))
          .contentType(MediaType.multipart.`form-data`, Boundary(boundary))
      }
    else {
      // zio-http writes Content-Disposition parameters unescaped - hand it the encoded names
      // (MultipartParams) so a name can never add parameters or part headers
      val fields = dataParts.map { case (key, value) =>
        FormField.simpleField(MultipartParams.escape(key), value)
      } ++
        fileParts.map { case (filePart, file) =>
          FormField.streamingBinaryField(
            MultipartParams.escape(filePart.key),
            ZStream.fromFile(file).orDie,
            EngineSupport
              .contentTypeOfHeaderLine(filePartToContent(filePart))
              .flatMap(MediaType.forContentType)
              .getOrElse(MediaType.application.`octet-stream`),
            filename = Some(MultipartParams.escape(filePart.filenameAux))
          )
        }

      ZIO.attemptBlocking(fileParts.foreach { case (_, file) =>
        // fail fast (and as a failed Future) instead of as a stream defect mid-upload
        if (!file.canRead) throw new java.io.FileNotFoundException(file.getPath)
      }) *> Body.fromMultipartFormUUID(Form(fields: _*))
    }
  }

  private def isContentType(headerName: String) = headerName.equalsIgnoreCase("Content-Type")

  private def timeoutException(label: String) =
    new TimeoutException(s"$label: no response within ${requestTimeout.toMillis} ms")

  private def run[A](effect: ZIO[Any, Throwable, A]): Future[A] =
    Unsafe.unsafe(implicit u => runtime.unsafe.runToFuture(effect))

  ///////////
  // Close //
  ///////////

  private val closed = new AtomicBoolean(false)

  override def close(): Unit =
    owned.foreach(stack =>
      if (closed.compareAndSet(false, true))
        stack.shutdown()
    )
}

object ZioHttpWSClientEngine {

  // marks a failure to build the request in `streamedResponse`
  private[ws] final class UnbuiltRequest(cause: Throwable) extends Exception(cause)

  private val logger = org.slf4j.LoggerFactory.getLogger("ZioHttpWSClientEngine")

  // zio-http builds its TLS contexts without naming a provider, so Netty takes OpenSSL when
  // netty-tcnative is on the classpath. Then the JDK's TLS does not apply: not its default key
  // exchange groups (Netty's own: the post-quantum hybrid first on BoringSSL / AWS-LC, whatever
  // the Java version), not the security property jdk.tls.disabledAlgorithms. Netty itself reads
  // jdk.tls.namedGroups (keeping the names the library knows - none known: its defaults) and
  // jdk.tls.client.protocols. Warns once (at the first request) when jdk.tls.disabledAlgorithms
  // disables what OpenSSL still offers
  private[ws] lazy val jdkTls: Boolean = {
    val jdk = SslContext.defaultClientProvider() == SslProvider.JDK
    if (!jdk)
      TlsPreflight
        .notOnOtherTls("zio-http", OpenSsl.versionString())
        .foreach(message => logger.warn(message))
    jdk
  }

  // whether a JDK TLS that cannot start concerns this engine: on the JDK's TLS always. On
  // OpenSSL, Netty still asks the JDK's TLS whether TLS 1.3 exists, and where that question
  // fails already (Java 21+ in such a JVM) it turns TLS 1.3 off for OpenSSL too - a request
  // would silently use TLS 1.2 with a classical key exchange, or fail its handshake unnamed (a
  // list of TLS-1.3-only groups). On Java 11 / 17 the question is answered and OpenSSL works
  private[ws] lazy val checksJdkTls: Boolean =
    jdkTls || !SslProvider.isTlsv13Supported(SslProvider.OPENSSL)

  private val DefaultReadTimeoutMs: Int = 120 * 1000
  private val DefaultPooledIdleTimeoutMs: Int = 60 * 1000 // matches the Play engines
  private val MaxConnectionsPerHost = 1024

  /**
   * An engine on a caller-supplied `Client` and `Runtime` - e.g. the ones of a ZIO
   * application, sharing its connection pool. The engine never closes them. The client's own
   * configuration (connect/idle timeouts, proxy, TLS) applies; of `transportSettings` only the
   * per-call `requestTimeout` does. TLS: give the client
   * `.ssl(ClientSSLConfig.FromSystemTrustStore)` (what discovery-created engines use) or a
   * trust store of your own - zio-http's default `ClientSSLConfig.Default` is Netty's insecure
   * trust manager, which accepts ANY certificate.
   */
  def apply(
    client: Client,
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit runtime: Runtime[Any],
    ec: ExecutionContext
  ): ZioHttpWSClientEngine =
    new ZioHttpWSClientEngine(client, runtime, transportSettings, None)

  /**
   * The engine as a layer over the application's `Client`, running on the application's
   * runtime and executor (see `apply`).
   */
  def layer(
    transportSettings: TransportSettings = TransportSettings()
  ): ZLayer[Client, Nothing, ZioHttpWSClientEngine] = {
    ZLayer.fromZIO(
      for {
        client <- ZIO.service[Client]
        runtime <- ZIO.runtime[Any]
        executor <- ZIO.executor
      } yield new ZioHttpWSClientEngine(client, runtime, transportSettings, None)(
        executor.asExecutionContext
      )
    )
  }

  // the Netty driver (event loops + DNS resolver) of an owned stack - shared by copies
  private type DriverEnv = ClientDriver with DnsResolver

  private[ws] final class OwnedStack(
    val runtime: Runtime[Client],
    val shutdown: () => Unit,
    val driverEnvironment: ZEnvironment[DriverEnv]
  )

  /**
   * Builds `layer` on a scope of its own, returning its runtime and the scope's release. Not
   * `Runtime.unsafe.fromLayer`: that registers a JVM shutdown hook per call and never removes
   * it, so hooks (each keeping a closed stack reachable) would pile up across engine
   * create/close cycles and copies. On a build failure the scope is closed, releasing whatever
   * was already acquired (e.g. the event loops of a half-built driver).
   */
  private def scopedRuntime[R](layer: ZLayer[Any, Throwable, R]): (Runtime[R], () => Unit) =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run {
        Scope.make.flatMap { scope =>
          scope
            .extend[Any](layer.toRuntime)
            .onError(cause => scope.close(Exit.failCause(cause)))
            .map { runtime =>
              val release = () =>
                Unsafe.unsafe { implicit u =>
                  Runtime.default.unsafe.run(scope.close(Exit.unit)).getOrThrowFiberFailure()
                }
              (runtime, release)
            }
        }
      }.getOrThrowFiberFailure()
    }

  /**
   * A self-contained, OWNED engine (discovery path): its own Netty driver and client, released
   * by `close()`.
   */
  private[ws] def owned(
    transportSettings: TransportSettings
  )(
    implicit ec: ExecutionContext
  ): ZioHttpWSClientEngine =
    fromStack(fullStack(transportSettings), transportSettings)

  private def fromStack(
    stack: OwnedStack,
    transportSettings: TransportSettings
  )(
    implicit ec: ExecutionContext
  ): ZioHttpWSClientEngine =
    new ZioHttpWSClientEngine(
      stack.runtime.environment.get[Client],
      stack.runtime,
      transportSettings,
      Some(stack)
    )

  private def fullStack(transportSettings: TransportSettings): OwnedStack = {
    def build(driver: ZLayer[Any, Throwable, ClientDriver]) = {
      val (runtime, shutdown) =
        scopedRuntime((driver ++ DnsResolver.default) >+> clientLayer(transportSettings))
      new OwnedStack(runtime, shutdown, runtime.environment)
    }

    val nettyConfig = NettyConfig.defaultWithFastShutdown
    def stockDriver = ZLayer.succeed(nettyConfig) >>> NettyClientDriver.live

    DaemonDriver.constructors match {
      case Some(constructors) =>
        try
          // daemon event-loop threads: a never-closed engine must not block JVM exit
          build(DaemonDriver.layer(nettyConfig, constructors))
        catch {
          case e: Throwable if NonFatal(e) || e.isInstanceOf[LinkageError] =>
            logger.warn(
              s"Could not build the daemon-threaded zio-http driver (${e.getMessage}) - using the stock one, whose threads are NOT daemon: close() the engine before JVM exit."
            )
            build(stockDriver)
        }

      case None => build(stockDriver)
    }
  }

  /**
   * A zio-http client driver whose Netty event loops run on DAEMON threads (zio-http's stock
   * driver uses Netty's default, non-daemon ones, and offers no public hook for them). Built
   * from public zio-http / Netty API plus two constructors that are package-private in Scala
   * (public in bytecode) - `NettyClientDriver` and `NettyRuntime` - reached REFLECTIVELY: a
   * zio-http upgrade that changes them cannot break compilation, only the lookup below, which
   * then falls back to the stock driver with a warning.
   */
  private object DaemonDriver {

    final case class Constructors(
      driver: Constructor[_],
      nettyRuntime: Constructor[_]
    )

    lazy val constructors: Option[Constructors] =
      Try {
        val nettyRuntimeClass = Class.forName("zio.http.netty.NettyRuntime")
        Constructors(
          driver = classOf[NettyClientDriver].getConstructor(
            classOf[ChannelFactory[_]],
            classOf[EventLoopGroup],
            nettyRuntimeClass
          ),
          nettyRuntime = nettyRuntimeClass.getConstructor(classOf[Runtime[_]])
        )
      }.fold(
        e => {
          logger.warn(
            s"zio-http internals changed (${e.getMessage}) - using the stock Netty driver, whose threads are NOT daemon: close() the engine before JVM exit."
          )
          None
        },
        Some(_)
      )

    def layer(
      config: NettyConfig,
      constructors: Constructors
    ): ZLayer[Any, Throwable, ClientDriver] =
      ZLayer.scoped {
        for {
          eventLoopGroup <- ZIO.acquireRelease(
            ZIO.succeed(
              new MultiThreadIoEventLoopGroup(
                config.nThreads,
                new ThreadPerTaskExecutor(
                  new DefaultThreadFactory("ws-client-zio-http", true)
                ),
                NioIoHandler.newFactory()
              )
            )
          )(group =>
            ZIO
              .attemptBlocking(
                group
                  .shutdownGracefully(
                    config.shutdownQuietPeriod,
                    config.shutdownTimeOut,
                    config.shutdownTimeUnit
                  )
                  .await()
              )
              .ignore
          )
          runtime <- ZIO.runtime[Any]
          driver <- ZIO.attempt {
            val channelFactory = new ChannelFactory[Channel] {
              override def newChannel(): Channel = new NioSocketChannel()
            }
            constructors.driver
              .newInstance(
                channelFactory,
                eventLoopGroup,
                constructors.nettyRuntime.newInstance(runtime).asInstanceOf[AnyRef]
              )
              .asInstanceOf[ClientDriver]
          }
        } yield driver
      }
  }

  // a new client (connection pool) on an EXISTING driver - the driver stays owned by the
  // engine that created it
  private def clientStack(
    driverEnvironment: ZEnvironment[DriverEnv],
    transportSettings: TransportSettings
  ): OwnedStack = {
    val (runtime, shutdown) =
      scopedRuntime(
        ZLayer.succeedEnvironment(driverEnvironment) >>> clientLayer(transportSettings)
      )
    new OwnedStack(runtime, shutdown, driverEnvironment)
  }

  private def clientLayer(
    transportSettings: TransportSettings
  ): ZLayer[DriverEnv, Throwable, Client] = {
    (ZLayer.succeed(clientConfig(transportSettings)) ++ ZLayer.environment[DriverEnv]) >>>
      Client.customized
  }

  private def resolvedTimeouts(transportSettings: TransportSettings): Timeouts =
    EngineSupport.resolveTimeouts(
      transportSettings.timeouts,
      Timeouts(
        requestTimeout = Some(EngineSupport.DefaultRequestTimeoutMs),
        readTimeout = Some(DefaultReadTimeoutMs),
        connectTimeout = Some(EngineSupport.DefaultConnectTimeoutMs),
        pooledConnectionIdleTimeout = Some(DefaultPooledIdleTimeoutMs)
      )
    )

  private[ws] def clientConfig(transportSettings: TransportSettings): ZClient.Config = {
    val timeouts = resolvedTimeouts(transportSettings)
    def millis(value: Option[Int]) = zio.Duration.fromMillis(value.getOrElse(0).toLong)

    val base = ZClient.Config.default
      // zio-http's own default (ClientSSLConfig.Default) is Netty's INSECURE trust manager - no
      // certificate chain and no host name verification - so verify against the JVM's default
      // trust store (javax.net.ssl.trustStore / cacerts) like every other engine
      .ssl(zio.http.ClientSSLConfig.FromSystemTrustStore)
      .connectionTimeout(millis(timeouts.connectTimeout))
      .idleTimeout(millis(timeouts.readTimeout))
      // zio-http's default is a FIXED pool of 10 connections - too few for concurrent API use
      .dynamicConnectionPool(
        minimum = 1,
        maximum = MaxConnectionsPerHost,
        ttl = millis(timeouts.pooledConnectionIdleTimeout)
      )

    transportSettings.proxyURL.fold(base) { proxyUrl =>
      val (host, port) = ProxyUrlUtil.hostAndPort(proxyUrl)
      val url = URL
        .decode(s"http://$host:$port")
        .fold(
          e => throw new CequenceWSException(s"Invalid proxy: ${e.getMessage}", e),
          identity
        )
      base.proxy(zio.http.Proxy(url))
    }
  }

  private def isTimeout(e: Throwable): Boolean =
    ThrowableUtil.hasCause(e, classOf[TimeoutException]) ||
      ThrowableUtil.hasCause(e, classOf[io.netty.handler.timeout.TimeoutException]) ||
      ThrowableUtil.hasCause(e, classOf[io.netty.channel.ConnectTimeoutException])

  private def isUnknownHost(e: Throwable): Boolean =
    ThrowableUtil.hasCause(e, classOf[UnknownHostException]) ||
      ThrowableUtil.hasCause(e, classOf[UnresolvedAddressException])

  // what `applyOrElse` gives when the site's recovery is not defined for a failure
  private object NotRecoveredMarker
  private val NotRecovered: Throwable => Any = _ => NotRecoveredMarker

  private[ws] def defaultRecoverErrors: String => PartialFunction[Throwable, RichResponse] = {
    (serviceEndPointName: String) =>
      {
        case e: Exception if isTimeout(e) =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${ThrowableUtil.describe(e)}.",
            e
          )
        case e: Exception if isUnknownHost(e) =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${ThrowableUtil.describe(e)}.",
            e
          )
      }
  }
}
