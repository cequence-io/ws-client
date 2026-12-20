package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.{
  JsonStreamFrames,
  WSClientEngine,
  WSClientOutputStreamCore
}
import io.cequence.wsclient.service.spi.{HttpVersion, TransportSettings}
import io.cequence.wsclient.stream.{
  AsyncStream,
  BoundedBodyReader,
  Bytes,
  DeferredPublisher,
  ErrorMappedPublisher,
  StreamTransformers,
  TransformPublisher
}
import io.cequence.wsclient.stream.impl.{
  Cursor,
  Cursors,
  FromCursor,
  RunContext,
  SubscriberCursor,
  Trampoline
}
import play.api.libs.json.JsValue

import java.io.File
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.net.{ConnectException, URI, URISyntaxException, URLEncoder, UnknownHostException}
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CompletableFuture, CompletionException, CompletionStage}
import scala.concurrent.{blocking, ExecutionContext, Future, Promise}
import scala.util.control.NonFatal

/**
 * A dependency-free, SITE-STATELESS engine backed by the JDK 11+ `java.net.http.HttpClient` -
 * needs only `ws-client-core` (no Akka/Pekko/Play). It owns a single, lazily-built
 * `HttpClient` (connect timeout + proxy sourced from `transportSettings`) and serves any
 * number of sites: every call takes a [[io.cequence.wsclient.domain.SiteBinding]] carrying the
 * base URL, auth context, error recovery, and logging label for that call.
 *
 * Notes:
 *   - multipart bodies are always materialized in memory (the `useInMemoryBody` flag is
 *     effectively always on)
 *   - OUTPUT streaming is supported through the backend-agnostic
 *     [[io.cequence.wsclient.service.WSClientOutputStreamCore]] (`java.util.concurrent.Flow`)
 *     contract - `java.net.http` exposes response bodies as Flow publishers natively. The
 *     akka/pekko `Source`-typed `WSClientOutputStreamExtraAkka`/`-Pekko` traits are NOT
 *     implemented (this module is stream-library-free); akka/pekko consumers can wrap via
 *     `Source.fromPublisher`.
 *   - there is no INPUT streaming support (`WSClientInputStreamExtraAkka`/`-Pekko`)
 *   - `requestTimeout` covers the whole exchange of a non-streamed call: `java.net.http`'s own
 *     `HttpRequest.timeout` stops at the response headers, so the engine also bounds the body
 *     (`DeadlineBodySubscriber` - up to 1.1.4 a body that stalled after the headers hung the
 *     call forever). A stream fails once it delivers nothing for `readTimeout` (default: the
 *     request timeout) while its subscriber waits for data (`IdleTimeoutPublisher`) - a
 *     healthy long-lived SSE stream is not cut off. `pooledConnectionIdleTimeout` is ignored
 *   - `close()` is a no-op - `java.net.http.HttpClient` needs no explicit teardown - but is
 *     trivially idempotent, for consistency with the other backends
 */
final class JdkWSClientEngine private[ws] (
  override val transportSettings: TransportSettings
)(
  implicit override protected val ec: ExecutionContext
) extends WSClientEngine
    with WSClientOutputStreamCore
    with EngineSupport {

  // the copy always builds its own HttpClient from the given settings, so it is closed
  // independently of this engine - there is no actor system here (jdk uses only `ec`), so
  // `reuseExecContext` makes no difference either way: the copy always inherits `this.ec`
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): JdkWSClientEngine = new JdkWSClientEngine(transportSettings)(ec)

  private val defaultConnectTimeout: Int = EngineSupport.DefaultConnectTimeoutMs

  private lazy val client: HttpClient = {
    val builder = HttpClient.newBuilder()
    val connectTimeout =
      transportSettings.timeouts.connectTimeout.orElse(Some(defaultConnectTimeout))
    connectTimeout.foreach(ms => builder.connectTimeout(Duration.ofMillis(ms)))
    transportSettings.proxyURL.foreach { proxyUrl =>
      val (host, port) = ProxyUrlUtil.hostAndPort(proxyUrl)
      builder.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port)))
    }
    transportSettings.httpVersion.foreach {
      case HttpVersion.Http11 => builder.version(HttpClient.Version.HTTP_1_1)
      case HttpVersion.Http2  => builder.version(HttpClient.Version.HTTP_2)
    }
    // on Java 21+ building the client initializes TLS: a JVM whose TLS cannot start fails it
    // with a LinkageError - fatal to Scala, so it would escape the caller's future
    try builder.build()
    catch {
      case e: LinkageError => throw TlsPreflight.linkageFailure("create the HTTP client", e)
    }
  }

  // java.net.http has no defaults of its own - without the per-field resolution a
  // partially-specified Timeouts would mean an indefinite hang
  private val timeouts: Timeouts = EngineSupport.resolveTimeouts(
    transportSettings.timeouts,
    Timeouts(requestTimeout = Some(EngineSupport.DefaultRequestTimeoutMs))
  )

  private val requestTimeoutMs: Long =
    timeouts.requestTimeout.getOrElse(EngineSupport.DefaultRequestTimeoutMs).toLong

  // a stream delivering nothing for this long (while its subscriber waits for data) fails
  private val streamIdleTimeoutMs: Long =
    timeouts.readTimeout.map(_.toLong).getOrElse(requestTimeoutMs)

  // deadline for reading a non-2xx stream's body (for the error message only)
  private val errorBodyReadTimeoutMs: Long = math
    .min(
      timeouts.requestTimeout.getOrElse(EngineSupport.DefaultRequestTimeoutMs),
      EngineSupport.ErrorBodyReadTimeoutMs
    )
    .toLong

  override protected def defaultRecoverErrors
    : String => PartialFunction[Throwable, RichResponse] =
    JdkWSClientEngine.defaultRecoverErrors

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
      requestBuilder(site, endPoint, endPointParam, params, extraHeaders).GET(),
      Some(endPoint),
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
    execWithBody(
      site,
      "POST",
      endPoint,
      endPointParam,
      params,
      RequestBody.Json(body),
      extraHeaders,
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
    execWithMultipartBody(
      site,
      "POST",
      endPoint,
      endPointParam,
      params,
      fileParams,
      bodyParams,
      extraHeaders,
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
    val bodyString = bodyParams.collect { case (key, Some(value)) =>
      s"${encode(key)}=${encode(value.toString)}"
    }.mkString("&")

    def request = requestBuilder(
      site,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      defaultContentType = Some("application/x-www-form-urlencoded")
    ).method("POST", BodyPublishers.ofString(bodyString))

    execRequest(site, request, Some(endPoint), acceptableStatusCodes)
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
    execWithFileBody(
      site,
      "POST",
      endPoint,
      endPointParam,
      urlParams,
      file,
      extraHeaders,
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
      requestBuilder(site, endPoint, endPointParam, params, extraHeaders).DELETE(),
      Some(endPoint),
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
    execWithBody(
      site,
      "PATCH",
      endPoint,
      endPointParam,
      params,
      RequestBody.Json(toJsBodyObject(bodyParams)),
      extraHeaders,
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
    execWithBody(
      site,
      "PUT",
      endPoint,
      endPointParam,
      params,
      RequestBody.Json(body),
      extraHeaders,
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
    execWithMultipartBody(
      site,
      "PUT",
      endPoint,
      endPointParam,
      params,
      fileParams,
      bodyParams,
      extraHeaders,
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
    execWithFileBody(
      site,
      "PUT",
      endPoint,
      endPointParam,
      urlParams,
      file,
      extraHeaders,
      acceptableStatusCodes
    )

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
  ): java.util.concurrent.Flow.Publisher[JsValue] = {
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
          framingDelimiter.getBytes(java.nio.charset.StandardCharsets.UTF_8),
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
  ): java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer] =
    // deferred: the request fires only when the first subscriber arrives (cold publisher),
    // mirroring the blueprint laziness of the Source-typed engines
    new DeferredPublisher(() =>
      withoutLinkageError {
        val body =
          if (bodyParams.nonEmpty) RequestBody.Json(toJsBodyObject(bodyParams))
          else RequestBody.Empty
        val label = serviceAndEndpoint(site, Some(endPoint))

        new ErrorMappedPublisher(
          sendForStream[java.nio.ByteBuffer](
            streamRequest(site, method, endPoint, endPointParam, params, body, extraHeaders),
            _ / 100 == 2
          ) {
            (
              head,
              bytes
            ) =>
              head.errorBody match {
                case None => CompletableFuture.completedFuture(bytes)
                // never expose an error page as stream data
                case Some(errorBody) =>
                  CompletableFuture.failedFuture(
                    EngineSupport.streamStatusException(label, head.code, errorBody)
                  )
              }
          },
          mapStreamError(site, endPoint)
        )
      }
    )

  // the response's head first, then its body (`execStreamRichCall`): the head arrives before
  // any body byte is requested and before the body's idle timeout is armed; pre-head failures
  // carry `defaultRecoverErrors` (matching `execRich` so `site.recoverErrors` sees the same
  // exception), body failures carry `mapStreamError`. Cancelling before the head, during a slow
  // non-acceptable error body, or via `discard()` aborts the HTTP exchange on Java 11 and 16+
  override protected[wsclient] def responsePartStream(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] =
    FromCursor[ResponsePart](
      ctx =>
        new JdkResponsePartCursor(
          site,
          method,
          endPoint,
          endPointParam,
          params,
          body,
          extraHeaders,
          acceptable,
          ctx
        ),
      "jdk-response-parts"
    )

  private final class JdkResponsePartCursor(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean,
    ctx: RunContext
  ) extends Cursor[ResponsePart] {

    private val lock = new Object
    private val headPromise = Promise[Option[ResponsePart]]()
    private val handler = new CancellablePublisherHandler

    // guarded by `lock`
    private var cancelled = false
    private var headAsked = false
    private var bodyDone = false
    private var bodyPublisher: java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer] = _
    private var bodyCursor: Cursor[java.nio.ByteBuffer] = _
    private var activeErrorReader: CompletableFuture[String] = _

    private val sent: CompletableFuture[
      HttpResponse[java.util.concurrent.Flow.Publisher[java.util.List[java.nio.ByteBuffer]]]
    ] =
      try {
        val future = withoutLinkageError {
          val request =
            streamRequest(site, method, endPoint, endPointParam, params, body, extraHeaders)
          client.sendAsync(request, handler)
        }
        future.whenComplete {
          (
            response,
            error
          ) =>
            if (error != null) {
              val mapped = mapHeadError(site, endPoint)(unwrap(error))
              if (lock.synchronized(!cancelled)) headPromise.tryFailure(mapped)
            } else {
              val head = ResponseHead(response.statusCode(), headersToMap(response), None)
              if (acceptable(head.code)) {
                val timed = new IdleTimeoutPublisher(
                  response.body(),
                  streamIdleTimeoutMs,
                  s"no stream data received for $streamIdleTimeoutMs ms"
                )
                val bytes = new TransformPublisher(
                  timed,
                  () => new StreamTransformers.ByteBufferListFlatten
                )
                val bodyPub = new ErrorMappedPublisher(
                  bytes,
                  mapStreamError(site, endPoint)
                )
                val abortNow = lock.synchronized {
                  if (cancelled) true
                  else {
                    bodyPublisher = bodyPub
                    false
                  }
                }
                if (abortNow) {
                  handler.cancel()
                  headPromise.trySuccess(None)
                } else
                  headPromise.trySuccess(Some(head))
              } else {
                val bytes = new TransformPublisher(
                  response.body(),
                  () => new StreamTransformers.ByteBufferListFlatten
                )
                val reader = BoundedBodyReader.utf8(
                  bytes,
                  EngineSupport.MaxErrorBodyBytes,
                  errorBodyReadTimeoutMs
                )
                val abortNow = lock.synchronized {
                  if (cancelled) true
                  else {
                    activeErrorReader = reader
                    false
                  }
                }
                if (abortNow) {
                  reader.cancel(true)
                  handler.cancel()
                  headPromise.trySuccess(None)
                } else
                  reader.whenComplete {
                    (
                      errorBody,
                      readError
                    ) =>
                      handler.cancel()
                      val text =
                        if (readError != null || errorBody == null) "" else errorBody
                      val deliver = lock.synchronized {
                        activeErrorReader = null
                        bodyDone = true
                        !cancelled
                      }
                      if (deliver)
                        headPromise.trySuccess(Some(head.copy(errorBody = Some(text))))
                      else
                        headPromise.trySuccess(None)
                      ()
                  }
              }
            }
            ()
        }
        future
      } catch {
        case NonFatal(e) =>
          headPromise.tryFailure(e)
          null
      }

    override def next(): Future[Option[ResponsePart]] = {
      val askHead = lock.synchronized {
        if (headAsked) false
        else {
          headAsked = true
          true
        }
      }
      if (askHead)
        headPromise.future
      else {
        var existing: Cursor[java.nio.ByteBuffer] = null
        var pubToOpen: java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer] = null
        var done = false
        lock.synchronized {
          if (cancelled || bodyDone) done = true
          else if (bodyCursor != null) existing = bodyCursor
          else if (bodyPublisher != null) {
            pubToOpen = bodyPublisher
            bodyPublisher = null
          } else done = true
        }
        if (done) Cursors.NoneFuture
        else {
          val cursor =
            if (existing != null) existing
            else {
              val opened = SubscriberCursor[java.nio.ByteBuffer](
                () => pubToOpen,
                Cursors.BridgeBufferSize,
                ctx
              )
              val cancelNow = lock.synchronized {
                if (cancelled) true
                else {
                  bodyCursor = opened
                  false
                }
              }
              if (cancelNow) {
                opened.cancel()
                return Cursors.NoneFuture
              }
              opened
            }
          cursor.next().map(_.map(buf => ResponseChunk(Bytes.fromByteBuffer(buf))))(Trampoline)
        }
      }
    }

    override def cancel(): Unit = {
      var reader: CompletableFuture[String] = null
      var cursor: Cursor[java.nio.ByteBuffer] = null
      val first = lock.synchronized {
        if (cancelled) false
        else {
          cancelled = true
          bodyDone = true
          bodyPublisher = null
          reader = activeErrorReader
          activeErrorReader = null
          cursor = bodyCursor
          bodyCursor = null
          true
        }
      }
      if (first) {
        headPromise.trySuccess(None)
        handler.cancel()
        if (sent != null) sent.cancel(true)
        if (reader != null) reader.cancel(true)
        if (cursor != null) cursor.cancel()
      }
    }
  }

  private def mapHeadError(
    site: SiteBinding,
    endPoint: String
  )(
    e: Throwable
  ): Throwable = {
    val label = serviceAndEndpoint(site, Some(endPoint))
    val defaultPF = JdkWSClientEngine.defaultRecoverErrors(label)
    if (defaultPF.isDefinedAt(e))
      try {
        defaultPF(e)
        e
      } catch {
        case NonFatal(normalized) => normalized
      }
    else e
  }

  private def streamRequest(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)]
  ): HttpRequest =
    requestBuilder(
      site,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      defaultContentType = body.contentType
    ).method(method, bodyPublisher(body)).build()

  // sends a streaming request; its publisher is what `publisher` makes of the response's head
  // and body, once the status and headers arrived. For an acceptable status the body is the
  // response's (nothing bounds it after the head but the idle timeout); for any other the head
  // carries a bounded diagnostic of the body and the body is empty. Only the failures of the
  // request that was sent come through the publisher (a request that cannot be built throws:
  // the caller's DeferredPublisher signals that exception itself). A cancel before the head
  // cancels the exchange (aborted at once on Java 16+, on head arrival on Java 11 via
  // CancellablePublisherHandler) and cancels any in-flight BoundedBodyReader
  private def sendForStream[T](
    request: HttpRequest,
    acceptable: Int => Boolean
  )(
    publisher: (
      ResponseHead,
      java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer]
    ) => CompletionStage[java.util.concurrent.Flow.Publisher[T]]
  ): java.util.concurrent.Flow.Publisher[T] = {
    type Body = java.util.concurrent.Flow.Publisher[java.util.List[java.nio.ByteBuffer]]
    type Published = java.util.concurrent.Flow.Publisher[T]

    val handler = new CancellablePublisherHandler
    val earlyCancelled = new AtomicBoolean(false)
    val activeErrorReader = new AtomicReference[CompletableFuture[String]]()

    val sent = client.sendAsync(request, handler)
    val published = sent.thenCompose[Published](
      new java.util.function.Function[HttpResponse[Body], CompletionStage[Published]] {
        override def apply(response: HttpResponse[Body]): CompletionStage[Published] = {
          val head = ResponseHead(response.statusCode(), headersToMap(response), None)

          if (acceptable(head.code)) {
            val timed = new IdleTimeoutPublisher(
              response.body(),
              streamIdleTimeoutMs,
              s"no stream data received for $streamIdleTimeoutMs ms"
            )
            val bytes = new TransformPublisher(
              timed,
              () => new StreamTransformers.ByteBufferListFlatten
            )
            publisher(head, bytes)
          } else {
            val bytes = new TransformPublisher(
              response.body(),
              () => new StreamTransformers.ByteBufferListFlatten
            )
            val reader = BoundedBodyReader.utf8(
              bytes,
              EngineSupport.MaxErrorBodyBytes,
              errorBodyReadTimeoutMs
            )
            activeErrorReader.set(reader)
            if (earlyCancelled.get()) {
              reader.cancel(true)
              handler.cancel()
            }
            reader.thenCompose[Published](
              new java.util.function.Function[String, CompletionStage[Published]] {
                override def apply(errorBody: String): CompletionStage[Published] = {
                  activeErrorReader.compareAndSet(reader, null)
                  handler.cancel()
                  publisher(
                    head.copy(errorBody = Some(errorBody)),
                    CancellablePublisherHandler.emptyPublisher[java.nio.ByteBuffer]
                  )
                }
              }
            )
          }
        }
      }
    )

    new CancellableFuturePublisher[T](
      published,
      () => {
        earlyCancelled.set(true)
        handler.cancel()
        sent.cancel(true)
        val reader = activeErrorReader.getAndSet(null)
        if (reader != null) reader.cancel(true)
        ()
      }
    )
  }

  // the stream path's form of execRequest's LinkageError case: an exception instead, which the
  // publisher signals - the error itself would escape it, and the subscriber never hear
  private def withoutLinkageError[T](body: => T): T =
    try body
    catch {
      case e: LinkageError => throw TlsPreflight.linkageFailure("send the request", e)
    }

  // mirrors the akka/pekko engines' stream handleException taxonomy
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
      // java.net.http's exceptions often carry no message: describe them from the cause chain;
      // the original is the cause of every mapped failure
      case e: HttpTimeoutException =>
        new CequenceWSTimeoutException(s"$label: Time out. ${ThrowableUtil.describe(e)}.", e)
      case e: java.util.concurrent.TimeoutException =>
        new CequenceWSTimeoutException(s"$label: Time out. ${ThrowableUtil.describe(e)}.", e)
      case e: UnknownHostException =>
        new CequenceWSUnknownHostException(
          s"$label: Host name cannot be resolved. ${ThrowableUtil.describe(e)}.",
          e
        )
      case e: ConnectException
          if ThrowableUtil.hasCause(e, classOf[UnresolvedAddressException]) =>
        new CequenceWSUnknownHostException(
          s"$label: Host name cannot be resolved. ${ThrowableUtil.describe(e)}.",
          e
        )
      case e: ConnectException =>
        new CequenceWSException(s"$label: Cannot connect. ${ThrowableUtil.describe(e)}.", e)
      case e: Throwable =>
        new CequenceWSException(s"$label: Fatal problem! ${ThrowableUtil.describe(e)}.", e)
    }
  }

  /////////
  // Aux //
  /////////

  override def execRich(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    WSClientEngine.withRequestMethod(method, body) { m =>
      execWithBody(
        site,
        m,
        endPoint,
        endPointParam,
        params,
        body,
        extraHeaders,
        acceptableStatusCodes
      )
    }

  // JSON rendered as every JSON body; text and bytes unchanged
  private def bodyPublisher(body: RequestBody): HttpRequest.BodyPublisher = body match {
    case RequestBody.Empty         => BodyPublishers.noBody()
    case RequestBody.Json(json)    => BodyPublishers.ofString(renderJsonBody(json))
    case RequestBody.Text(text, _) => BodyPublishers.ofString(text) // UTF-8
    case RequestBody.Binary(data, _) =>
      BodyPublishers.ofByteArray(data.unsafeArray, data.unsafeOffset, data.length)
  }

  // a request with a body of any kind (the JSON calls send RequestBody.Json), its type sent
  // unless the caller sent one
  private def execWithBody(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] = {
    def request = requestBuilder(
      site,
      endPoint,
      endPointParam,
      params,
      extraHeaders,
      defaultContentType = body.contentType
    ).method(method, bodyPublisher(body))

    execRequest(site, request, Some(endPoint), acceptableStatusCodes)
  }

  private def execWithFileBody(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    urlParams: Seq[(String, Option[Any])],
    file: java.io.File,
    extraHeaders: Seq[(String, String)],
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] = {
    def request = requestBuilder(
      site,
      endPoint,
      endPointParam,
      urlParams,
      extraHeaders,
      defaultContentType = Some("application/octet-stream")
    ).method(method, BodyPublishers.ofFile(file.toPath))

    execRequest(site, request, Some(endPoint), acceptableStatusCodes)
  }

  private def execWithMultipartBody(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    fileParams: Seq[(String, File, Option[String])],
    bodyParams: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    acceptableStatusCodes: Seq[Int]
  )(
    implicit filePartToContent: FilePart => String
  ): Future[RichResponse] = {
    val formData = MultipartFormData(
      dataParts = EngineSupport.groupValues(bodyParams.collect { case (key, Some(value)) =>
        (key, value.toString)
      }),
      files = fileParams.map { case (key, file, headerFileName) =>
        FilePart(key, file.getPath, headerFileName)
      }
    )

    // materializing the body reads whole files - keep that blocking work off the caller's thread
    Future {
      blocking {
        val boundary = MultipartBodyBuilder.generateBoundary
        (boundary, MultipartBodyBuilder.buildInMemory(formData, boundary))
      }
    }.flatMap { case (boundary, bytes) =>
      // built inside execRequest (by name), as on every other call: a request that cannot be
      // built is then offered to the site's recoverErrors too
      def request = requestBuilder(
        site,
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        defaultContentType = Some(MultipartBodyBuilder.contentTypeHeaderValue(boundary))
      ).method(method, BodyPublishers.ofByteArray(bytes))

      execRequest(site, request, Some(endPoint), acceptableStatusCodes)
    }
  }

  private def requestBuilder(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)],
    defaultContentType: Option[String] = None
  ): HttpRequest.Builder = {
    val requestContext = site.requestContextFn()

    val extraStringParams = requestContext.extraParams.map { case (tag, value) =>
      (tag, Some(value))
    }

    // RFC 3986-encoded parameters (%20 for a space; up to 1.1.5 form encoding, '+'), appended
    // with '&' to a query the endpoint string carries - which is sent byte for byte (`wireUrl`)
    val url = WireFormat.url(
      site.createURL(Some(endPoint), endPointParam),
      params ++ extraStringParams
    )
    // an https request in a JVM whose TLS cannot start fails here, with the cause named
    // (java.net.http connects with the JVM's default TLS context)
    TlsPreflight.check(url, defaultContext = true)

    val builder = HttpRequest.newBuilder(requestUri(url, site, endPoint))
    timeouts.requestTimeout.foreach(ms => builder.timeout(Duration.ofMillis(ms)))

    // java.net.http refuses Host, Connection, Content-Length, Expect, Upgrade from a caller
    val allHeaders =
      JdkRestrictedHeaders.filter(requestContext.authHeaders ++ extraHeaders)
    allHeaders.foreach { case (key, value) =>
      // setHeader for Content-Type - `header` appends, which would send two Content-Type
      // headers once the body-implied default is added below (or the caller repeats it)
      if (isContentType(key)) builder.setHeader(key, value) else builder.header(key, value)
    }
    // the body-implied content type is a default only - a caller-provided header wins
    if (!allHeaders.exists(h => isContentType(h._1)))
      defaultContentType.foreach(builder.setHeader("Content-Type", _))
    builder
  }

  // URI.create's message quotes the whole URL - whose query may hold an API key: only the
  // reason and the position are reported
  // the URL never enters a message (query params may hold API keys): java.net.http's own checks
  // quote it whole - URI's syntax error, and HttpRequest.newBuilder's "unsupported URI <url>"
  // for a URI without a host (e.g. a host name with '_', which URI parses as a registry-based
  // authority) or without an http / https scheme - so both are checked here first
  private def requestUri(
    url: String,
    site: SiteBinding,
    endPoint: String
  ): URI = {
    def invalid(reason: String) =
      new CequenceWSException(
        s"${serviceAndEndpoint(site, Some(endPoint))}: Invalid request URL. $reason."
      )

    val uri =
      try new URI(url)
      catch {
        case e: URISyntaxException => throw invalid(s"${e.getReason} at index ${e.getIndex}")
      }
    val scheme = Option(uri.getScheme).map(_.toLowerCase(java.util.Locale.ROOT))

    if (!scheme.exists(s => s == "http" || s == "https"))
      throw invalid("The scheme must be http or https")
    if (uri.getHost == null)
      throw invalid("No valid host name (letters, digits, '-' and '.' only)")
    uri
  }

  private def isContentType(headerName: String) = headerName.equalsIgnoreCase("Content-Type")

  // `request` is built here: a request that cannot be built (an invalid URL, a throwing
  // request-context function) fails the future, never the call
  private def execRequest(
    site: SiteBinding,
    request: => HttpRequest.Builder,
    endPointForLogging: Option[String],
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] = {
    val promise = Promise[HttpResponse[Array[Byte]]]()

    // HttpRequest.timeout covers the wait for the headers only - bound the body by the rest of
    // the same budget. The text is decoded as BodyHandlers.ofString does (the Content-Type's
    // charset, else UTF-8); the raw bytes are kept where it does not reproduce them
    // (binary-safe `Response.bytes`)
    val startNanos = System.nanoTime()
    val handler: HttpResponse.BodyHandler[Array[Byte]] = responseInfo =>
      new DeadlineBodySubscriber(
        BodyHandlers.ofByteArray().apply(responseInfo),
        requestTimeoutMs - (System.nanoTime() - startNanos) / 1000000L,
        s"response body not received within $requestTimeoutMs ms"
      )

    try {
      // the request first: building it checks that TLS can start (before the client exists)
      val built = request.build()
      client.sendAsync(built, handler).whenComplete {
        (
          response,
          error
        ) =>
          if (error != null) promise.tryFailure(unwrap(error))
          else promise.trySuccess(response)
          ()
      }
    } catch {
      case NonFatal(e) => promise.tryFailure(e)
      // a class that cannot be loaded while the request is built or handed over (TLS's own
      // such errors are caught before - the check in requestBuilder, the client): fatal to
      // Scala, so it would be thrown at the call
      case e: LinkageError =>
        promise.tryFailure(TlsPreflight.linkageFailure("send the request", e))
    }

    promise.future.map { rawResponse =>
      val charset = EngineSupport.charsetOf(
        Option(rawResponse.headers.firstValue("Content-Type").orElse(null))
      )
      val body =
        ResponseBodies(rawResponse.body, charset, serviceName(site), endPointForLogging)
      val response =
        if (acceptableStatusCodes.contains(rawResponse.statusCode))
          Some(body)
        else None

      SimpleRichResponse(
        response,
        status = StatusData(rawResponse.statusCode, body.string),
        headers = headersToMap(rawResponse)
      )
    }.recover(recoverErrors(site)(serviceAndEndpoint(site, endPointForLogging)))
  }

  private def headersToMap(response: HttpResponse[_]): Map[String, Seq[String]] = {
    val builder = Map.newBuilder[String, Seq[String]]
    response.headers.map.forEach {
      (
        key,
        values
      ) =>
        val valuesBuilder = Seq.newBuilder[String]
        values.forEach(value => valuesBuilder += value)
        builder += key -> valuesBuilder.result()
    }
    builder.result()
  }

  private def unwrap(e: Throwable): Throwable = e match {
    case ce: CompletionException if ce.getCause != null => ce.getCause
    case other                                          => other
  }

  private def encode(value: String) = URLEncoder.encode(value, "UTF-8")

  // java.net.http.HttpClient needs no explicit teardown - trivially idempotent
  override def close(): Unit = ()
}

object JdkWSClientEngine {

  def apply(
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit ec: ExecutionContext
  ): JdkWSClientEngine = new JdkWSClientEngine(transportSettings)

  private[ws] def defaultRecoverErrors: String => PartialFunction[Throwable, RichResponse] = {
    (serviceEndPointName: String) =>
      {
        // java.net.http's exceptions often carry no message: describe them from the cause chain
        case e: HttpTimeoutException =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${ThrowableUtil.describe(e)}."
          )
        case e: java.util.concurrent.TimeoutException =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${ThrowableUtil.describe(e)}."
          )
        case e: UnknownHostException =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${ThrowableUtil.describe(e)}."
          )
        // java.net.http reports a DNS failure as ConnectException caused by
        // UnresolvedAddressException, never as UnknownHostException
        case e: ConnectException
            if ThrowableUtil.hasCause(e, classOf[UnresolvedAddressException]) =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${ThrowableUtil.describe(e)}."
          )
        // any other connect failure (a refused connection): java.net.http's ConnectException
        // has no message ("null" up to 1.2.0). It stays a ConnectException - as on the Play,
        // pekko-http and zio-http engines, and so a site's recoverErrors matching it still
        // does - with a message and the original as its cause
        case e: ConnectException =>
          val described =
            new ConnectException(
              s"${serviceEndPointName} cannot connect: ${ThrowableUtil.describe(e)}."
            )
          described.initCause(e)
          throw described
      }
  }
}
