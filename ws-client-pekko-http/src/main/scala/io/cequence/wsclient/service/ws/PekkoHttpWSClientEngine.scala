package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.{
  JsonStreamFrames,
  SourcePublishersPekko,
  StreamedResponse,
  StreamFailures,
  StreamedBody,
  WSClientEngine,
  WSClientInputStreamExtraPekko,
  WSClientOutputStreamExtraPekko
}
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.stream.{AsyncStream, Bytes, SourceCompiler, SourceInterop}
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.settings.{
  ClientConnectionSettings,
  ConnectionPoolSettings
}
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.scaladsl.{Framing, Sink, Source}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.ByteString
import org.slf4j.LoggerFactory
import play.api.libs.json.JsValue

import java.io.File
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}

/**
 * An engine backed directly by the pekko-http client - no Play WS / shaded AsyncHttpClient
 * layer. Supports input streaming (`execPOSTSourceRich`) via chunked request entities and
 * output streaming (`execJsonStream` / `execRawStream`) for SSE.
 *
 * SITE-STATELESS: the engine owns the `Http()` client, its connection pool, and the actor
 * system/materializer they run on; it holds no per-service state at all. Every method takes a
 * [[io.cequence.wsclient.domain.SiteBinding]] (base URL, auth context, error recovery, label)
 * as its first parameter, so ONE engine instance serves any number of sites/providers.
 *
 * @param ownsSystem
 *   when `true`, `close()` drains the shared `Http()` connection pools and terminates the
 *   actor system - set by the discovery provider, whose engines own a dedicated system. When
 *   `false` (the default - e.g. for a caller-supplied system shared with other clients),
 *   `close()` is a deliberate no-op: tearing down a system this engine does not own would
 *   disrupt unrelated pekko-http clients running on it.
 * @param newExecEnv
 *   an optional factory for a brand new, owned actor system - threaded through by
 *   [[copy]](reuseExecContext = false) to build a fully independent engine. Engines built
 *   without one (e.g. via [[PekkoHttpWSClientEngine.apply]] on a caller-supplied system) throw
 *   a [[io.cequence.wsclient.domain.CequenceWSException]] if such a copy is requested. Set by
 *   the discovery provider (`PekkoHttpWSClientEngineProvider`).
 */
class PekkoHttpWSClientEngine(
  val transportSettings: TransportSettings = TransportSettings(),
  ownsSystem: Boolean = false,
  newExecEnv: Option[() => ActorSystem] = None
)(
  implicit val system: ActorSystem,
  val ec: ExecutionContext
) extends WSClientEngine
    with WSClientInputStreamExtraPekko
    with WSClientOutputStreamExtraPekko
    with EngineSupport {

  private val logger = LoggerFactory.getLogger("PekkoHttpWSClientEngine")

  private val defaultReadoutTimeout: Int = 120 * 1000 // two minutes

  // the system-wide materializer; its lifecycle is bound to the actor system
  private implicit lazy val materializer: Materializer =
    SystemMaterializer(system).materializer

  private lazy val http = Http()

  private lazy val poolSettings: ConnectionPoolSettings = {
    // pekko-http only supports CONNECT-tunneling proxies (ClientTransport.httpsProxy), which
    // plain-http requests routinely can't use - so the proxy URL is not honored here
    transportSettings.proxyURL.foreach(proxyUrl =>
      logger.warn(
        s"PekkoHttpWSClientEngine: TransportSettings.proxyURL (${ProxyUrlUtil.redacted(proxyUrl)}) is not supported by the pekko-http engine and is IGNORED - use the Play, jdk, or sttp engine for proxied traffic."
      )
    )

    val base = PekkoHttpWSClientEngine.sizedForApiUse(ConnectionPoolSettings(system), system)
    transportSettings.timeouts.connectTimeout
      .map(ms =>
        base.withConnectionSettings(
          ClientConnectionSettings(system).withConnectingTimeout(ms.millis)
        )
      )
      .getOrElse(base)
  }

  private val timeouts: Timeouts = EngineSupport.resolveTimeouts(
    transportSettings.timeouts,
    Timeouts(
      requestTimeout = Some(EngineSupport.DefaultRequestTimeoutMs),
      readTimeout = Some(defaultReadoutTimeout)
    )
  )

  // deadline for reading a non-2xx stream's body (for the error message only)
  private val errorBodyReadTimeout: FiniteDuration =
    math
      .min(
        timeouts.requestTimeout.getOrElse(EngineSupport.DefaultRequestTimeoutMs),
        EngineSupport.ErrorBodyReadTimeoutMs
      )
      .millis

  override protected def defaultRecoverErrors
    : String => PartialFunction[Throwable, RichResponse] =
    PekkoHttpWSClientEngine.defaultRecoverErrors

  //////////
  // Copy //
  //////////

  /**
   * A new engine with the given transport settings, closed independently of this engine.
   * pekko-http keeps its connection pools per actor system, keyed by host and pool settings: a
   * copy on the SAME system (`reuseExecContext = true`) with equal connection settings shares
   * this engine's per-host pools (requests queue behind each other's once a host's
   * `max-connections` are in use); only a copy on its own system (`reuseExecContext = false`)
   * gets its own pools.
   *
   *   - `reuseExecContext = true` (default): the copy runs on THIS engine's actor system /
   *     dispatcher and does NOT own it (`ownsSystem = false`), so its `close()` only drains
   *     its own connection pool - the shared system is untouched. Close order matters only for
   *     the system itself: if this engine owns its system, close the copies BEFORE (or without
   *     regard to) this engine, but never rely on a copy after this engine has terminated the
   *     system.
   *   - `reuseExecContext = false`: the copy creates and owns a BRAND NEW actor system, built
   *     via the `newExecEnv` factory this engine was constructed with - fully independent,
   *     terminated by the copy's own `close()`. Only supported when a factory was supplied
   *     (e.g. by the discovery provider); an engine built on a caller-supplied system (via
   *     [[PekkoHttpWSClientEngine.apply]]) throws a
   *     [[io.cequence.wsclient.domain.CequenceWSException]].
   *
   * Either way, the `newExecEnv` factory (if any) is threaded through to the copy, so further
   * `copy(reuseExecContext = false)` calls on it keep working.
   */
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): PekkoHttpWSClientEngine =
    if (reuseExecContext)
      new PekkoHttpWSClientEngine(transportSettings, ownsSystem = false, newExecEnv)(
        system,
        ec
      )
    else {
      val mkSystem = newExecEnv.getOrElse(
        throw new CequenceWSException(
          "this engine's execution environment was caller-supplied - create a new engine " +
            "via the explicit factory or the discovery registry"
        )
      )
      val newSystem = mkSystem()
      new PekkoHttpWSClientEngine(transportSettings, ownsSystem = true, newExecEnv)(
        newSystem,
        newSystem.dispatcher
      )
    }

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
      HttpMethods.GET,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      HttpEntity.Empty,
      acceptableStatusCodes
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
    execPOSTBodyRich(
      site,
      endPoint,
      endPointParam,
      params,
      toJsBodyObject(bodyParams),
      extraHeaders,
      acceptableStatusCodes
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
      HttpMethods.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      jsonEntity(body),
      acceptableStatusCodes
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
      HttpMethods.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      multipartEntity(fileParams, bodyParams, useInMemoryBody),
      acceptableStatusCodes
    )

  override def execPOSTURLEncodedRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] = {
    val fields = bodyParams.collect { case (key, Some(value)) => (key, value.toString) }

    execRequest(
      site,
      HttpMethods.POST,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      FormData(fields: _*).toEntity,
      acceptableStatusCodes
    )
  }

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
      HttpMethods.POST,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      HttpEntity.fromPath(ContentTypes.`application/octet-stream`, file.toPath),
      acceptableStatusCodes
    )

  override def execPOSTSourceRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    source: Source[ByteString, _],
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequest(
      site,
      HttpMethods.POST,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      HttpEntity(ContentTypes.`application/octet-stream`, source),
      acceptableStatusCodes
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
      HttpMethods.DELETE,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      HttpEntity.Empty,
      acceptableStatusCodes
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
      HttpMethods.PATCH,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      jsonEntity(toJsBodyObject(bodyParams)),
      acceptableStatusCodes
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
    execPUTBodyRich(
      site,
      endPoint,
      endPointParam,
      params,
      toJsBodyObject(bodyParams),
      extraHeaders,
      acceptableStatusCodes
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
      HttpMethods.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      jsonEntity(body),
      acceptableStatusCodes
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
      HttpMethods.PUT,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      multipartEntity(fileParams, bodyParams, useInMemoryBody),
      acceptableStatusCodes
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
      HttpMethods.PUT,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      HttpEntity.fromPath(ContentTypes.`application/octet-stream`, file.toPath),
      acceptableStatusCodes
    )

  //////////////////////////
  // Streaming (output)   //
  //////////////////////////

  private val streamLogger = LoggerFactory.getLogger("PekkoHttpWSClientEngine")

  protected val defaultMaxFrameLength = JsonStreamFrames.DefaultMaxFrameLength

  override def execJsonStreamPublisher(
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
  ): java.util.concurrent.Flow.Publisher[JsValue] =
    SourcePublishersPekko.deferred(
      execJsonStream(
        site,
        endPoint,
        method,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        framingDelimiter,
        maxFrameLength,
        stripPrefix,
        stripSuffix
      )
    )

  override def execRawStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer] =
    SourcePublishersPekko.deferred(
      execRawStream(site, endPoint, method, endPointParam, params, bodyParams, extraHeaders)
        // normalize transport failures to the Cequence taxonomy on the PUBLISHER path only,
        // matching the jdk engine (the Source-typed execRawStream keeps its raw errors)
        .recover(handleException(site, endPoint))
        .map(_.asByteBuffer)
    )

  override def execJsonStream(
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
  ): Source[JsValue, NotUsed] = {
    val source = execRawStream(
      site,
      endPoint,
      method,
      endPointParam,
      params,
      bodyParams,
      extraHeaders
    ).via(
      Framing.delimiter(
        ByteString(framingDelimiter),
        maxFrameLength.getOrElse(defaultMaxFrameLength),
        allowTruncation = true
      )
    ).map(parseFrame(stripPrefix, stripSuffix))
      // an oversized frame fails with the typed exception (since 1.2.0; the message is unchanged)
      .mapError(
        StreamFailures.frameTooLong(
          serviceAndEndpoint(site, Some(endPoint)),
          maxFrameLength.getOrElse(defaultMaxFrameLength)
        )
      )
      .recover(handleException(site, endPoint))

    // take until the end of stream marked with the structural [DONE] sentinel
    source.takeWhile(_ != JsonStreamFrames.EndOfStream).collect {
      case JsonStreamFrames.JsonFrame(json) => json
    }
  }

  // backend-neutral streams as NATIVE leaves (since 1.2.0): an Akka consumer gets this engine's
  // own Source back - no bridge; any other consumer runs it on this engine's materializer. The
  // request fires per run (`lazySource`), not when the method is called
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
    SourceInterop.engineLeaf(
      Source
        .lazySource(() =>
          execJsonStream(
            site,
            endPoint,
            method,
            endPointParam,
            params,
            bodyParams,
            extraHeaders,
            framingDelimiter,
            maxFrameLength,
            stripPrefix,
            stripSuffix
          )
        )
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

  override def execRawAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): AsyncStream[Bytes] =
    SourceInterop.byteStringEngineLeaf(
      Source
        .lazySource(() =>
          execRawStream(
            site,
            endPoint,
            method,
            endPointParam,
            params,
            bodyParams,
            extraHeaders
          )
            // the Cequence taxonomy, as on the publisher path
            .recover(handleException[ByteString](site, endPoint))
        )
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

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
      // evaluate entity and request (including site.requestContextFn) synchronously on the
      // calling thread, as execGETRich / execPOSTBodyRich do; a request that cannot be built
      // fails the future (never throws at the call)
      scala.util.Try(
        buildRequest(
          site,
          requestMethod(m),
          endPoint,
          endPointParam,
          params,
          extraHeaders,
          requestEntity(body)
        )
      ) match {
        case scala.util.Success(request) =>
          execBuiltRequest(site, request, endPoint, acceptableStatusCodes)
        case scala.util.Failure(e) =>
          Future.failed(e)
      }
    }

  override def execRawStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): Source[ByteString, NotUsed] = {
    val httpMethod = requestMethod(method)

    val entity: RequestEntity =
      if (bodyParams.nonEmpty) jsonEntity(toJsBodyObject(bodyParams)) else HttpEntity.Empty

    val request =
      buildRequest(site, httpMethod, endPoint, endPointParam, params, extraHeaders, entity)

    val svc = serviceAndEndpoint(site, Some(endPoint))

    // a non-2xx status fails the stream with a bounded diagnostic
    val source =
      streamedResponse(request, _ / 100 == 2).map(_.bodyOrFailure(svc))

    // a run that ends before the response head arrived still aborts the request at once
    // (`StreamedBody` - otherwise only pekko-http's response-entity-subscription-timeout
    // would, with a warning). A failure is logged once, by its kind (`StreamFailures.log`: a
    // non-2xx status at DEBUG, anything else at ERROR) - no `.log` stage: it would log every
    // body chunk at DEBUG
    StreamedBody.of(source).recover { case e: Throwable =>
      StreamFailures.log(streamLogger, s"$svc: execRawStream failed: ${e.getMessage}.", e)
      throw e
    }
  }

  // the response's head first, then its body (`execStreamRichCall`), as a NATIVE leaf (an
  // Akka / Pekko consumer gets this Source): the request is sent per run, its body never
  // exposed before the status was checked; a run that ends before the head arrived aborts the
  // request (`StreamedBody`), as on the raw stream. Pre-head failures use `defaultRecoverErrors`
  // (matching `execRich` so `site.recoverErrors` sees the same exception without premature ERROR
  // logging); body failures use `handleException`
  override protected def responsePartStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] =
    SourceInterop.engineLeaf[ResponsePart](
      Source
        .lazySource(() =>
          // a request that cannot be built fails the run with that exception itself - outside
          // the head / body error mappers, which are for failures of a request that was sent
          scala.util.Try(
            buildRequest(
              site,
              requestMethod(method),
              endPoint,
              endPointParam,
              params,
              extraHeaders,
              requestEntity(body)
            )
          ) match {
            case scala.util.Failure(e) => Source.failed[ResponsePart](e)
            case scala.util.Success(request) =>
              val headRecover =
                PekkoHttpWSClientEngine.defaultRecoverErrors(
                  serviceAndEndpoint(site, Some(endPoint))
                )
              StreamedBody.of[ResponsePart](
                streamedResponse(request, acceptable).recover {
                  case e if headRecover.isDefinedAt(e) => headRecover(e); throw e
                }.map(_.parts(handleException[ResponsePart](site, endPoint)))
              )
          }
        )
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

  // a streaming request's response, once its status and headers arrived (the raw and the
  // head-first streams)
  private def streamedResponse(
    request: HttpRequest,
    acceptable: Int => Boolean
  ): Future[StreamedResponse] =
    singleRequestWithTimeout(request).flatMap(response =>
      StreamedResponse.of(
        response.status.intValue,
        headerMap(response),
        response.entity.dataBytes,
        acceptable,
        errorBodyReadTimeout
      )
    )

  // the response headers - with the entity-bound Content-Type and Content-Length, which
  // pekko-http keeps out of them (as the other engines report them). A non-empty body sent
  // without a Content-Type is application/octet-stream to pekko-http (RFC 9110 8.3), and so
  // reported
  private def headerMap(response: HttpResponse): Map[String, Seq[String]] = {
    val entityHeaders =
      (if (response.entity.contentType == ContentTypes.NoContentType) Nil
       else Seq("Content-Type" -> response.entity.contentType.value)) ++
        response.entity.contentLengthOption.map(length => "Content-Length" -> length.toString)

    (response.headers.map(header => header.name -> header.value) ++ entityHeaders)
      .groupBy(_._1)
      .map { case (name, values) => name -> values.map(_._2) }
  }

  // frame semantics (data:-prefix, [DONE], strip, error mapping) live in the shared,
  // backend-agnostic JsonStreamFrames. The [DONE] sentinel stays a STRUCTURAL FrameResult
  // (never a JsValue element), so a legitimate JSON-string payload "[DONE]" cannot be
  // mistaken for it.
  private def parseFrame(
    stripPrefix: Option[String],
    stripSuffix: Option[String]
  )(
    byteString: ByteString
  ): JsonStreamFrames.FrameResult = {
    val string = byteString.utf8String

    JsonStreamFrames.parseFrame(string, stripPrefix, stripSuffix)
  }

  protected def handleException[T](
    site: SiteBinding,
    endPoint: String
  ): PartialFunction[Throwable, T] =
    StreamFailures.handle(serviceAndEndpoint(site, Some(endPoint)), streamLogger)

  // pekko-http parses and re-renders the URL: the wire form is pekko-http's rendering of it
  override def wireUrl(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil
  ): String =
    requestUri(site, site.requestContextFn(), endPoint, endPointParam, params).toString

  private def requestUri(
    site: SiteBinding,
    requestContext: WsRequestContext,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])]
  ): Uri = {
    val extraStringParams = requestContext.extraParams.map { case (tag, value) =>
      (tag, Some(value))
    }
    val definedParams = (params ++ extraStringParams).collect { case (key, Some(value)) =>
      (key, value.toString)
    }

    // merge with any query already embedded in coreUrl/endPoint (e.g. ?api-version=...) -
    // withQuery alone would REPLACE it
    val baseUri = Uri(site.createURL(Some(endPoint), endPointParam))
    if (definedParams.isEmpty) baseUri
    else baseUri.withQuery(Uri.Query(baseUri.query() ++ definedParams: _*))
  }

  /////////
  // Aux //
  /////////

  private def requestMethod(method: String): HttpMethod =
    HttpMethods
      .getForKey(method.toUpperCase(java.util.Locale.ROOT))
      .getOrElse(HttpMethod.custom(method))

  // an `execRich` body: JSON as every JSON body; text and bytes unchanged, with their type (a
  // caller-provided Content-Type replaces it in buildRequest)
  private def requestEntity(body: RequestBody): RequestEntity = body match {
    case RequestBody.Empty                   => HttpEntity.Empty
    case RequestBody.Json(json)              => jsonEntity(json)
    case RequestBody.Text(text, mediaType)   => bytesEntity(Bytes.utf8(text), mediaType)
    case RequestBody.Binary(data, mediaType) => bytesEntity(data, mediaType)
  }

  private def bytesEntity(
    bytes: Bytes,
    mediaType: String
  ): RequestEntity = {
    val contentType = ContentType.parse(mediaType) match {
      case Right(parsed) => parsed
      case Left(_) =>
        throw new CequenceWSException(s"Invalid Content-Type of the request body: $mediaType")
    }
    HttpEntity(contentType, SourceCompiler.ToByteString(bytes))
  }

  private def jsonEntity(body: JsValue): RequestEntity =
    HttpEntity(ContentTypes.`application/json`, renderJsonBody(body))

  private def multipartEntity(
    fileParams: Seq[(String, File, Option[String])],
    bodyParams: Seq[(String, Option[Any])],
    useInMemoryBody: Boolean
  )(
    implicit filePartToContent: FilePart => String
  ): RequestEntity = {
    // pekko-http DROPS a Content-Disposition header whose name carries CR / LF (the part then
    // has no name) - hand it the encoded names (MultipartParams). File names need no encoding:
    // pekko-http renders them safely itself (unsafe characters replaced, plus an RFC 5987
    // filename*)
    val dataParts = bodyParams.collect { case (key, Some(value)) =>
      Multipart.FormData.BodyPart
        .Strict(MultipartParams.escape(key), HttpEntity(value.toString))
    }

    if (useInMemoryBody) {
      // strict (fully materialized) parts yield a strict entity with a Content-Length -
      // avoids chunked transfer encoding, which some backends/proxies (e.g. Cloudflare) reject
      val fileParts = fileParams.map { case (key, file, headerFileName) =>
        val filePart = FilePart(key, file.getPath, headerFileName)
        val contentType = parseContentType(filePartToContent(filePart))
          .getOrElse(ContentTypes.`application/octet-stream`)

        Multipart.FormData.BodyPart.Strict(
          MultipartParams.escape(key),
          HttpEntity.Strict(
            contentType,
            ByteString(java.nio.file.Files.readAllBytes(file.toPath))
          ),
          Map("filename" -> filePart.filenameAux)
        )
      }

      Multipart.FormData((dataParts ++ fileParts): _*).toEntity
    } else {
      val fileParts = fileParams.map { case (key, file, headerFileName) =>
        val filePart = FilePart(key, file.getPath, headerFileName)
        val contentType = parseContentType(filePartToContent(filePart))
          .getOrElse(ContentTypes.`application/octet-stream`)

        Multipart.FormData.BodyPart(
          MultipartParams.escape(key),
          HttpEntity.fromPath(contentType, file.toPath),
          Map("filename" -> filePart.filenameAux)
        )
      }

      Multipart.FormData((dataParts ++ fileParts): _*).toEntity
    }
  }

  // the (implicit) file-part-to-content function produces a raw header line
  // ("content-type: <media type>\r\n") or an empty string - extract the content type from it
  private def parseContentType(headerLine: String): Option[ContentType] =
    EngineSupport.contentTypeOfHeaderLine(headerLine).flatMap(ContentType.parse(_).toOption)

  private def buildRequest(
    site: SiteBinding,
    method: HttpMethod,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    entity: RequestEntity
  ): HttpRequest = {
    val requestContext = site.requestContextFn()
    val uri = requestUri(site, requestContext, endPoint, endPointParam, params)

    val allHeaders = requestContext.authHeaders ++ extraHeaders

    // Content-Type is entity-bound in pekko-http - passed as a RawHeader it would be dropped
    // with a warning; apply it to the entity instead (the caller-provided value wins)
    val finalEntity = allHeaders
      .filter(h => h._1.equalsIgnoreCase("Content-Type"))
      .lastOption
      .flatMap { case (_, value) => ContentType.parse(value).toOption }
      .map(entity.withContentType(_))
      .getOrElse(entity)

    val headers = allHeaders.collect {
      case (key, value) if !key.equalsIgnoreCase("Content-Type") => RawHeader(key, value)
    }.toList

    HttpRequest(method = method, uri = uri, headers = headers, entity = finalEntity)
  }

  // every request goes out here. In a JVM whose TLS cannot start an https request is never
  // handed to pekko-http - nor an http one where creating a TLS engine fails already (Java 21+):
  // pekko-http's connection pool creates one for every connection (TLSPlacebo), and the JDK's
  // fatal error would reach Pekko's jvm-exit-on-fatal-error, which stops the JVM
  private def singleRequestWithTimeout(request: HttpRequest): Future[HttpResponse] =
    TlsPreflight.failureForAnyRequest(
      request.uri.toString,
      defaultContext = true, // pekko-http connects with the JVM's default TLS context
      "pekko-http sets up TLS for every connection"
    ) match {
      case Some(tlsFailure) => Future.failed(tlsFailure)
      case None             => sendWithTimeout(request)
    }

  private def sendWithTimeout(request: HttpRequest): Future[HttpResponse] = {
    val responseFuture = http.singleRequest(request, settings = poolSettings)

    timeouts.requestTimeout.map { ms =>
      val result = Future.firstCompletedOf(
        Seq(
          responseFuture,
          after(ms.millis, system.scheduler)(
            Future.failed(new TimeoutException(s"Request timed out after $ms ms"))
          )
        )
      )
      // the timer won: ABORT a late response (cancelling its entity closes the connection and
      // frees the pool slot at once). Up to 1.1.4 it was drained - discardBytes read a late
      // response, an SSE generation included, to its very end, holding the slot meanwhile.
      // pekko-http cannot withdraw a request that is still queued for a connection: it is sent
      // once a slot frees, after its caller saw the timeout - which the pool sizing
      // (sizedForApiUse) leaves to calls beyond max-connections in flight to one host
      result.failed.foreach(_ =>
        responseFuture.foreach(_.entity.dataBytes.runWith(Sink.cancelled))
      )
      result
    }.getOrElse(responseFuture)
  }

  private def execRequest(
    site: SiteBinding,
    method: HttpMethod,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    entity: RequestEntity,
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] = {
    val request =
      buildRequest(site, method, endPoint, endPointParam, params, extraHeaders, entity)
    execBuiltRequest(site, request, endPoint, acceptableStatusCodes)
  }

  private def execBuiltRequest(
    site: SiteBinding,
    request: HttpRequest,
    endPoint: String,
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] =
    singleRequestWithTimeout(request).flatMap { rawResponse =>
      val readTimeout = timeouts.readTimeout.getOrElse(defaultReadoutTimeout)

      rawResponse.entity.toStrict(readTimeout.millis).map { strictEntity =>
        // the text is UTF-8, as before; the raw bytes kept where they differ (binary-safe `bytes`)
        val body = ResponseBodies(
          strictEntity.data.toArrayUnsafe(),
          java.nio.charset.StandardCharsets.UTF_8,
          serviceName(site),
          Some(endPoint)
        )

        val response =
          if (acceptableStatusCodes.contains(rawResponse.status.intValue))
            Some(body)
          else None

        SimpleRichResponse(
          response,
          status = StatusData(rawResponse.status.intValue, body.string),
          headers = headerMap(rawResponse)
        )
      }
    }.recover(recoverErrors(site)(serviceAndEndpoint(site, Some(endPoint))))

  ///////////
  // Close //
  ///////////

  private val closed = new AtomicBoolean(false)

  // this engine shares the actor system's Http() extension and its connection pools - shutting
  // them down here would disrupt unrelated pekko-http clients on the same system unless this
  // engine OWNS the system (the discovery provider's case). Idempotent either way
  override def close(): Unit =
    if (ownsSystem && closed.compareAndSet(false, true)) {
      http.shutdownAllConnectionPools().onComplete(_ => system.terminate())
      ()
    }
}

object PekkoHttpWSClientEngine {

  private val MaxConnectionsPath = "pekko.http.host-connection-pool.max-connections"
  private val MaxOpenRequestsPath = "pekko.http.host-connection-pool.max-open-requests"

  // per-host pool size for a site-stateless engine (as the zio-http engine's 1024): pekko-http's
  // default of 4 connections let one site's slow calls (long generations, SSE streams) hold a
  // host's whole pool, so every other site of the engine queued behind them - and timed out
  private[ws] val MaxConnectionsPerHost = 1024
  private[ws] val MaxOpenRequestsPerHost = 2048 // pekko: a power of 2

  /**
   * `settings` with the per-host limits raised to [[MaxConnectionsPerHost]] /
   * [[MaxOpenRequestsPerHost]] - each one only while it still has pekko-http's own default
   * (reference.conf): a value the application configured stays in force.
   */
  private[ws] def sizedForApiUse(
    settings: ConnectionPoolSettings,
    system: ActorSystem
  ): ConnectionPoolSettings = {
    val config = system.settings.config
    val reference =
      com.typesafe.config.ConfigFactory.defaultReference(system.getClass.getClassLoader)
    def isDefault(path: String) = config.getInt(path) == reference.getInt(path)

    val withConnections =
      if (isDefault(MaxConnectionsPath)) settings.withMaxConnections(MaxConnectionsPerHost)
      else settings
    if (isDefault(MaxOpenRequestsPath))
      withConnections.withMaxOpenRequests(
        math.max(
          MaxOpenRequestsPerHost,
          Integer.highestOneBit(withConnections.maxConnections) * 2
        )
      )
    else withConnections
  }

  /**
   * Creates a self-contained engine on the given (caller-supplied) actor system - `ownsSystem`
   * is `false`, matching a shared/caller-owned system: this engine's `close()` is a deliberate
   * no-op, the system remains the caller's responsibility. The discovery provider
   * (`PekkoHttpWSClientEngineProvider`) instead constructs the engine directly with
   * `ownsSystem = true` on a dedicated system it created for that purpose.
   */
  def apply(
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit system: ActorSystem,
    ec: ExecutionContext
  ): PekkoHttpWSClientEngine =
    new PekkoHttpWSClientEngine(transportSettings)(system, ec)

  private[ws] def defaultRecoverErrors: String => PartialFunction[Throwable, RichResponse] = {
    (serviceEndPointName: String) =>
      {
        case e: TimeoutException =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${ThrowableUtil.describe(e)}."
          )
        case e: Exception
            if ThrowableUtil.hasCause(e, classOf[UnknownHostException]) ||
              ThrowableUtil.hasCause(e, classOf[UnresolvedAddressException]) =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${ThrowableUtil.describe(e)}."
          )
      }
  }
}
