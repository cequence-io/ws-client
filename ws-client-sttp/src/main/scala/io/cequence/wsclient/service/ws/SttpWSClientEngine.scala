package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.WSClientEngine
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.stream.Bytes
import play.api.libs.json.{JsValue, Json}
import sttp.client4._
import sttp.client4.httpclient.HttpClientFutureBackend
import sttp.model.{MediaType, Method, Uri}

import java.io.File
import java.nio.charset.Charset
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.TimeoutException
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}

/**
 * A SITE-STATELESS engine backed by sttp (client4) - one adapter that unlocks every sttp
 * `Future` backend (JDK HttpClient, OkHttp, Armeria, Pekko-HTTP, ...). It owns a single
 * `Backend[Future]` and serves any number of sites: every call takes a
 * [[io.cequence.wsclient.domain.SiteBinding]] carrying the base URL, auth context, error
 * recovery, and logging label for that call.
 *
 * No streaming support (`WSClientInputStreamExtraAkka`/`-Pekko` /
 * `WSClientOutputStreamExtraAkka`/`-Pekko`).
 *
 * Timeout mapping: sttp exposes a single per-request timeout, to which `requestTimeout` is
 * mapped - with the JDK backend it covers only the wait for the response headers, so the
 * engine reads the body under the rest of the same budget (up to 1.1.4 a body that stalled
 * after the headers hung the call forever, parking an `ExecutionContext.global` thread);
 * `readTimeout`/`pooledConnectionIdleTimeout` are ignored, and `connectTimeout` can only be
 * set on the backend itself (the discovery provider does this via `TransportSettings`; with
 * `SttpWSClientEngine.apply` configure it via `BackendOptions` on your own backend).
 *
 * Redirects are never followed (a per-request option, so it binds caller-supplied backends
 * too) - a 3xx comes back as a non-acceptable status, like on every other engine.
 *
 * `close()` closes the backend.
 */
final class SttpWSClientEngine private[ws] (
  private[ws] val backend: Backend[Future],
  override val transportSettings: TransportSettings,
  // sttp on its own java.net.http backend (the provider, copy): drop the headers java.net.http
  // refuses, and check that the JDK's TLS can start. A caller-supplied backend is never
  // filtered nor checked - its HTTP client and its TLS are the caller's (Netty on OpenSSL,
  // OkHttp on Conscrypt, a stub)
  ownJdkBackend: Boolean
)(
  implicit override protected val ec: ExecutionContext
) extends WSClientEngine
    with EngineSupport {

  // the 1.1.x constructor (binary compatibility): a caller-supplied backend
  private[ws] def this(
    backend: Backend[Future],
    transportSettings: TransportSettings
  )(
    implicit ec: ExecutionContext
  ) = this(backend, transportSettings, false)

  // the copy always builds its own OWNED backend from the given settings (via
  // SttpWSClientEngine.buildBackend) and closes it independently of this engine - the
  // existing backend may be caller-injected (its connect timeout/proxy config is opaque), so
  // reflecting new settings requires a fresh backend rather than reusing this one. There is no
  // actor system here (sttp uses only `ec`), so `reuseExecContext` makes no difference either
  // way: the copy always inherits `this.ec`
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): SttpWSClientEngine =
    new SttpWSClientEngine(
      SttpWSClientEngine.buildBackend(transportSettings),
      transportSettings,
      ownJdkBackend = true
    )(ec)

  // sttp maps only the request timeout (per request); a partially-specified Timeouts falls
  // back to the default instead of dropping it
  private val requestTimeoutMs: Int =
    transportSettings.timeouts.requestTimeout.getOrElse(EngineSupport.DefaultRequestTimeoutMs)

  override protected def defaultRecoverErrors
    : String => PartialFunction[Throwable, RichResponse] =
    SttpWSClientEngine.defaultRecoverErrors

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
      request(site, Method.GET, endPoint, endPointParam, params, extraHeaders),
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
    execRequest(
      site,
      withJsonBody(
        request(site, Method.POST, endPoint, endPointParam, params, extraHeaders),
        body
      ),
      Some(endPoint),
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
      withMultipartBody(
        request(site, Method.POST, endPoint, endPointParam, params, extraHeaders),
        fileParams,
        bodyParams,
        useInMemoryBody
      ),
      Some(endPoint),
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
    val bodyData = bodyParams.collect { case (key, Some(value)) =>
      (key, value.toString)
    }

    execRequest(
      site,
      request(site, Method.POST, endPoint, endPointParam, params, extraHeaders)
        // as an ordered Seq (not a Map): repeated keys (array-style form fields) keep every
        // value, as on the jdk / pekko-http engines; toList - immutable Seq on Scala 2.12
        .body(bodyData.toList, "utf-8"),
      Some(endPoint),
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
      request(site, Method.POST, endPoint, endPointParam, urlParams, extraHeaders).body(file),
      Some(endPoint),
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
      request(site, Method.DELETE, endPoint, endPointParam, params, extraHeaders),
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
    execRequest(
      site,
      withJsonBody(
        request(site, Method.PATCH, endPoint, endPointParam, params, extraHeaders),
        toJsBodyObject(bodyParams)
      ),
      Some(endPoint),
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
      withJsonBody(
        request(site, Method.PUT, endPoint, endPointParam, params, extraHeaders),
        body
      ),
      Some(endPoint),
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
      withMultipartBody(
        request(site, Method.PUT, endPoint, endPointParam, params, extraHeaders),
        fileParams,
        bodyParams,
        useInMemoryBody
      ),
      Some(endPoint),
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
      request(site, Method.PUT, endPoint, endPointParam, urlParams, extraHeaders).body(file),
      Some(endPoint),
      acceptableStatusCodes
    )

  /////////
  // Aux //
  /////////

  private def request(
    site: SiteBinding,
    method: Method,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    extraHeaders: Seq[(String, String)]
  ): Request[String] = {
    // resolved ONCE per request, so its headers and query params always come from the same
    // evaluation of a dynamic context (e.g. the same tenant/token)
    val requestContext = site.requestContextFn()

    baseRequest(requestContext, extraHeaders)
      .method(method, uri(site, requestContext, endPoint, endPointParam, params))
  }

  private def baseRequest(
    requestContext: WsRequestContext,
    extraHeaders: Seq[(String, String)]
  ) = {
    // the engine's own backend runs on java.net.http, which refuses Host, Connection,
    // Content-Length, Expect, Upgrade from a caller; a caller-supplied backend gets every header
    val allHeaders = requestContext.authHeaders ++ extraHeaders
    val headers =
      if (ownJdkBackend) JdkRestrictedHeaders.filter(allHeaders) else allHeaders
    // a name the caller repeats (e.g. Anthropic's one `anthropic-beta` line per flag) keeps
    // every value - up to 1.2.0 (sttp's default Replace) only the last one went out. A name's
    // FIRST caller value still replaces what basicRequest pre-sets (Accept-Encoding), and
    // Content-Type, a single-valued field, keeps last-wins as on jdk / pekko-http (sttp's JDK
    // backend would send only the first): a per-call value overrides the site's
    val (withHeaders, _) =
      headers.foldLeft((basicRequest, Set.empty[String])) {
        case ((request, seen), (key, value)) =>
          val name = key.toLowerCase(java.util.Locale.ROOT)
          val onDuplicate =
            if (seen(name) && name != "content-type") DuplicateHeaderBehavior.Add
            else DuplicateHeaderBehavior.Replace
          (request.header(key, value, onDuplicate), seen + name)
      }

    withHeaders
      .readTimeout(requestTimeoutMs.millis)
      // sttp follows redirects by default, re-sending bodies and custom secret headers (e.g.
      // X-Api-Key) to whatever origin the Location names; no other engine follows redirects
      .followRedirects(false)
      .response(asStringAlways)
  }

  // the body bytes and their charset (from Content-Type, else UTF-8 - as asStringAlways), read
  // under the request deadline: java.net.http's HttpRequest.timeout (sttp's readTimeout) stops
  // at the response headers. At the deadline the stream is closed - which unblocks the read
  // and makes java.net.http close the connection - and the call fails with an
  // HttpTimeoutException (-> CequenceWSTimeoutException). sttp evaluates the function in a
  // plain Future: the read is marked `blocking` here
  private def asBytesWithDeadline(deadlineNanos: Long): ResponseAs[(Array[Byte], Charset)] =
    asInputStreamAlways { stream =>
      val expired = new java.util.concurrent.atomic.AtomicBoolean(false)
      val timer = EngineSupport.deadlineScheduler.schedule(
        new Runnable {
          override def run(): Unit = {
            expired.set(true)
            stream.close()
          }
        },
        math.max((deadlineNanos - System.nanoTime()) / 1000000L, 0L),
        java.util.concurrent.TimeUnit.MILLISECONDS
      )
      try scala.concurrent.blocking(stream.readAllBytes())
      catch {
        case _: java.io.IOException if expired.get =>
          throw new java.net.http.HttpTimeoutException(
            s"response body not received within $requestTimeoutMs ms"
          )
      } finally {
        timer.cancel(false)
        ()
      }
    }.mapWithMetadata {
      (
        bytes,
        metadata
      ) =>
        (bytes, SttpWSClientEngine.charsetOf(metadata.contentType))
    }

  // sttp parses and re-renders the URL: the wire form is sttp's rendering of it
  override def wireUrl(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil
  ): String =
    uri(site, site.requestContextFn(), endPoint, endPointParam, params).toString

  private def uri(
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

    Uri.unsafeParse(site.createURL(Some(endPoint), endPointParam)).addParams(definedParams: _*)
  }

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
      scala.util.Try(
        withRequestBody(
          request(site, Method(m), endPoint, endPointParam, params, extraHeaders),
          body
        )
      ) match {
        case scala.util.Success(built) =>
          execRequest(site, built, Some(endPoint), acceptableStatusCodes)
        case scala.util.Failure(e) => Future.failed(e)
      }
    }

  // an `execRich` body: JSON as every JSON body; text and bytes unchanged, with their type
  // unless the caller sent one
  private def withRequestBody(
    request: Request[String],
    body: RequestBody
  ): Request[String] = body match {
    case RequestBody.Empty      => request
    case RequestBody.Json(json) => withJsonBody(request, json)
    case RequestBody.Text(text, mediaType) =>
      withBytesBody(request, Bytes.utf8(text), mediaType)
    case RequestBody.Binary(data, mediaType) => withBytesBody(request, data, mediaType)
  }

  private def withBytesBody(
    request: Request[String],
    bytes: Bytes,
    mediaType: String
  ): Request[String] = {
    val withBody = request.body(RequestBody.wholeArray(bytes))
    if (request.header("Content-Type").isDefined) withBody else withBody.contentType(mediaType)
  }

  // application/json unless the caller sent a Content-Type (as on the other engines)
  private def withJsonBody(
    request: Request[String],
    body: JsValue
  ): Request[String] = {
    val withBody = request.body(renderJsonBody(body))
    if (request.header("Content-Type").isDefined) withBody
    else withBody.contentType(MediaType.ApplicationJson)
  }

  private def withMultipartBody(
    request: Request[String],
    fileParams: Seq[(String, File, Option[String])],
    bodyParams: Seq[(String, Option[Any])],
    useInMemoryBody: Boolean
  )(
    implicit filePartToContent: FilePart => String
  ): Request[String] =
    if (useInMemoryBody) {
      // fully materialized body with a known Content-Length - avoids chunked transfer
      // encoding, which some backends/proxies (e.g. Cloudflare) reject
      val formData = MultipartFormData(
        dataParts = EngineSupport.groupValues(bodyParams.collect { case (key, Some(value)) =>
          (key, value.toString)
        }),
        files = fileParams.map { case (key, file, headerFileName) =>
          FilePart(key, file.getPath, headerFileName)
        }
      )
      val boundary = MultipartBodyBuilder.generateBoundary

      request
        .body(MultipartBodyBuilder.buildInMemory(formData, boundary))
        .contentType(MultipartBodyBuilder.contentTypeHeaderValue(boundary))
    } else
      request.multipartBody(multipartParts(fileParams, bodyParams))

  private def multipartParts(
    fileParams: Seq[(String, File, Option[String])],
    bodyParams: Seq[(String, Option[Any])]
  )(
    implicit filePartToContent: FilePart => String
  ) = {
    // sttp escapes '"' but not CR / LF in Content-Disposition parameters - hand it the
    // encoded names (MultipartParams) so a name can never add part headers
    val dataParts = bodyParams.collect { case (key, Some(value)) =>
      multipart(MultipartParams.escape(key), value.toString)
    }

    val fileParts = fileParams.map { case (key, file, headerFileName) =>
      val filePart = FilePart(key, file.getPath, headerFileName)
      val base = multipartFile(MultipartParams.escape(key), file)
        .fileName(MultipartParams.escape(filePart.filenameAux))

      parseContentType(filePartToContent(filePart)).map(base.contentType).getOrElse(base)
    }

    // immutable Seq required by multipartBody on Scala 2.12
    (dataParts ++ fileParts).toList
  }

  // the (implicit) file-part-to-content function produces a raw header line
  // ("content-type: <media type>\r\n") or an empty string - extract the media type from it
  private def parseContentType(headerLine: String): Option[MediaType] =
    EngineSupport.contentTypeOfHeaderLine(headerLine).flatMap(MediaType.parse(_).toOption)

  private def execRequest(
    site: SiteBinding,
    request: Request[String],
    endPointForLogging: Option[String],
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] =
    // on its own backend (java.net.http, on the JVM's default TLS context) an https request in
    // a JVM whose TLS cannot start fails here, with the cause named - offered to the site's
    // recoverErrors like a failure of the send
    (if (ownJdkBackend) TlsPreflight.failureFor(request.uri.toString, defaultContext = true)
     else None) match {
      case Some(tlsFailure) =>
        Future
          .failed[RichResponse](tlsFailure)
          .recover(recoverErrors(site)(serviceAndEndpoint(site, endPointForLogging)))
      case None => send(site, request, endPointForLogging, acceptableStatusCodes)
    }

  private def send(
    site: SiteBinding,
    request: Request[String],
    endPointForLogging: Option[String],
    acceptableStatusCodes: Seq[Int]
  ): Future[RichResponse] =
    request
      .response(asBytesWithDeadline(System.nanoTime() + requestTimeoutMs * 1000000L))
      .send(backend)
      .map { rawResponse =>
        // the text decoded as before, the raw bytes kept where they differ (binary-safe `bytes`)
        val (bytes, charset) = rawResponse.body
        val body = ResponseBodies(bytes, charset, serviceName(site), endPointForLogging)
        val response =
          if (acceptableStatusCodes.contains(rawResponse.code.code))
            Some(body)
          else None

        SimpleRichResponse(
          response,
          status = StatusData(rawResponse.code.code, body.string),
          headers = rawResponse.headers.groupBy(_.name).map { case (name, headers) =>
            name -> headers.map(_.value)
          }
        )
      }
      .recover(recoverErrors(site)(serviceAndEndpoint(site, endPointForLogging)))

  override def close(): Unit = {
    backend.close()
    ()
  }
}

object SttpWSClientEngine {

  import ThrowableUtil.{causeChain, hasCause}

  def apply(
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit backend: Backend[Future],
    ec: ExecutionContext
  ): SttpWSClientEngine =
    new SttpWSClientEngine(backend, transportSettings)

  // hoisted out of SttpWSClientEngineProvider so `copy` can build a freshly-owned backend from
  // new settings too - connect timeout and proxy are backend-level options in sttp - honor
  // them here, where the backend is built (an engine can only set the per-request timeout per
  // call)
  private[ws] def buildBackend(settings: TransportSettings): Backend[Future] = {
    val optionsWithTimeout = settings.timeouts.connectTimeout
      .map(ms => BackendOptions.Default.copy(connectionTimeout = ms.millis))
      .getOrElse(BackendOptions.Default)

    val options = settings.proxyURL.map { proxyUrl =>
      val (host, port) = ProxyUrlUtil.hostAndPort(proxyUrl)
      optionsWithTimeout.copy(
        proxy = Some(BackendOptions.Proxy(host, port, BackendOptions.ProxyType.Http))
      )
    }.getOrElse(optionsWithTimeout)

    // the backend builds a java.net.http HttpClient, which on Java 21+ initializes TLS: a JVM
    // whose TLS cannot start fails it with a LinkageError - an exception instead
    try HttpClientFutureBackend(options)
    catch {
      case e: LinkageError => throw TlsPreflight.linkageFailure("create the HTTP client", e)
    }
  }

  // sttp's SttpClientException message is "Exception when sending request: <method> <uri>" -
  // the FULL request URI, query string (API keys passed as query params) included - so neither
  // its text nor the wrapper itself may reach a Cequence exception: a failure is described by
  // the transport cause below the deepest wrapper (the failure itself without a wrapper)
  private def transportCause(e: Throwable): Option[Throwable] =
    causeChain(e).collect { case wrapper: SttpClientException => wrapper }.toList.lastOption
      .fold(Option(e))(wrapper => Option(wrapper.getCause))

  // the charset parameter of a Content-Type, UTF-8 when absent, malformed or unsupported
  private[ws] def charsetOf(contentType: Option[String]): java.nio.charset.Charset =
    contentType
      .flatMap(ct => MediaType.parse(ct).toOption)
      .flatMap(_.charset)
      .map(_.trim.stripPrefix("\"").stripSuffix("\""))
      .flatMap(name => scala.util.Try(java.nio.charset.Charset.forName(name)).toOption)
      .getOrElse(java.nio.charset.StandardCharsets.UTF_8)

  // the transport cause as every engine describes a failure (ThrowableUtil.describe: its first
  // message down the chain, else the chain's class names) - never `e` itself, whose sttp
  // wrapper message carries the URI
  private def describe(e: Throwable): String =
    transportCause(e).map(ThrowableUtil.describe).getOrElse(e.getClass.getName)

  private[ws] def defaultRecoverErrors: String => PartialFunction[Throwable, RichResponse] = {
    (serviceEndPointName: String) =>
      {
        // sttp wraps backend exceptions in SttpClientException - inspect the cause chain
        case e: Exception
            if hasCause(e, classOf[TimeoutException]) ||
              hasCause(e, classOf[java.net.http.HttpTimeoutException]) =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${describe(e)}.",
            transportCause(e).orNull
          )
        // the default (JDK HttpClient) backend reports a DNS failure as ConnectException
        // caused by UnresolvedAddressException, never as UnknownHostException
        case e: Exception
            if hasCause(e, classOf[UnknownHostException]) ||
              hasCause(e, classOf[UnresolvedAddressException]) =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${describe(e)}.",
            transportCause(e).orNull
          )
        // every other sttp failure (connection refused / reset, read errors, ...): the
        // URI-bearing sttp wrapper must never escape
        case e: Exception if hasCause(e, classOf[SttpClientException]) =>
          throw new CequenceWSException(
            s"${serviceEndPointName} failed: ${describe(e)}.",
            transportCause(e).orNull
          )
      }
  }
}
