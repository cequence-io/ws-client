package io.cequence.wsclient.service

import io.cequence.wsclient.domain.{
  CequenceWSException,
  RequestBody,
  RichResponse,
  SiteBinding
}
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.service.ws.{FilePart, WireFormat}
import io.cequence.wsclient.stream.AsyncCall
import play.api.libs.json.{JsObject, JsValue}

import java.io.File
import scala.concurrent.Future

/**
 * A fully SITE-STATELESS HTTP engine: the client/backend, its execution environment (actor
 * system / thread pools), and client-level settings
 * ([[io.cequence.wsclient.service.spi.TransportSettings]] - timeouts, proxy). Nothing here
 * binds an engine to a particular service: every call takes a
 * [[io.cequence.wsclient.domain.SiteBinding]] (base URL, auth context, error recovery, label),
 * so ONE engine instance serves any number of sites/providers at once - one connection pool,
 * one actor system.
 *
 * Services normally do not call these methods directly - they extend `WSClientWithEngineBase`,
 * which holds the service's [[SiteBinding]] and threads it into every call.
 *
 * Lifecycle: `close()` releases the client and any owned execution environment (idempotent).
 * An engine is shared by design - close it once, when done with ALL services using it.
 * Services created by the plain factories own a private engine and close it with the service;
 * services created via a `withEngine` hatch do NOT close the shared engine.
 *
 * Obtain an engine via `WSClientEngineRegistry` (classpath discovery) or a backend's explicit
 * factory (e.g. `PlayWSClientEngine(...)` on your own materializer).
 */
trait WSClientEngine extends WSClientBase {

  /**
   * The client-level settings (timeouts, proxy) this engine's HTTP client was built with.
   */
  def transportSettings: TransportSettings

  /**
   * A new engine with the given client-level settings. The copy ALWAYS builds its own HTTP
   * client (from `transportSettings`), so it is closed independently of this engine:
   *
   *   - `reuseExecContext = true` (default): the copy runs on THIS engine's execution
   *     environment (actor system / materializer / execution context) - the cheap way to get
   *     "its own engine" for a service that needs different timeouts, without paying for
   *     another actor system. Close the environment-owning original AFTER its copies.
   *   - `reuseExecContext = false`: the copy creates its OWN execution environment (an owned
   *     daemon actor system, like the discovery path) - fully independent. Supported only for
   *     engines that know how to build one (discovery-created engines); engines built on a
   *     caller-supplied environment throw a
   *     [[io.cequence.wsclient.domain.CequenceWSException]]. For engines without an actor
   *     system (jdk, sttp) the flag makes no difference.
   */
  def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): WSClientEngine

  /////////
  // GET //
  /////////

  def execGETRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  //////////
  // POST //
  //////////

  def execPOSTRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  def execPOSTBodyRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
  def execPOSTMultipartRich(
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
  ): Future[RichResponse]

  def execPOSTURLEncodedRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  def execPOSTFileRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  ////////////
  // DELETE //
  ////////////

  def execDELETERich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  ///////////
  // PATCH //
  ///////////

  def execPATCHRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  /**
   * A PATCH with `body` as its JSON body - the PATCH counterpart of [[execPOSTBodyRich]]
   * (since
   * 1.4.0): any JSON value (an array, a primitive), not only an object.
   */
  def execPATCHBodyRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRich(
      site = site,
      endPoint = endPoint,
      method = "PATCH",
      endPointParam = endPointParam,
      params = params,
      body = RequestBody.Json(body),
      extraHeaders = extraHeaders,
      acceptableStatusCodes = acceptableStatusCodes
    )

  /////////
  // PUT //
  /////////

  def execPUTRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  def execPUTBodyRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
  def execPUTMultipartRich(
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
  ): Future[RichResponse]

  def execPUTFileRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse]

  /////////////////////
  // ANY METHOD/BODY //
  /////////////////////

  /**
   * A request with any of the methods GET, POST, PUT, PATCH and DELETE (given in any letter
   * case) and any [[io.cequence.wsclient.domain.RequestBody]] (since 1.4.0) - a JSON value of
   * any kind, text sent byte for byte (JSON rendered by another library, a signed payload),
   * bytes, or none; also a body on a DELETE. The response, status handling and failures are
   * those of the method-specific calls (`execPOSTBodyRich` ...). A GET takes no body: a GET
   * with one fails, as does any other method, with a
   * [[io.cequence.wsclient.domain.CequenceWSException]].
   *
   * Every ws-client engine implements it. The default - for an engine from elsewhere - sends
   * what the method-specific calls can express (a GET or DELETE without a body, a POST or PUT
   * with a JSON body) and fails anything else as unsupported.
   */
  def execRich(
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
      (m, body) match {
        case ("GET", RequestBody.Empty) =>
          execGETRich(
            site,
            endPoint,
            endPointParam,
            params,
            extraHeaders,
            acceptableStatusCodes
          )
        case ("DELETE", RequestBody.Empty) =>
          execDELETERich(
            site,
            endPoint,
            endPointParam,
            params,
            extraHeaders,
            acceptableStatusCodes
          )
        case ("POST", RequestBody.Json(json)) =>
          execPOSTBodyRich(
            site,
            endPoint,
            endPointParam,
            params,
            json,
            extraHeaders,
            acceptableStatusCodes
          )
        case ("PUT", RequestBody.Json(json)) =>
          execPUTBodyRich(
            site,
            endPoint,
            endPointParam,
            params,
            json,
            extraHeaders,
            acceptableStatusCodes
          )
        case _ =>
          Future.failed(
            new CequenceWSException(
              s"${getClass.getSimpleName} does not support a $m request with " +
                s"${WSClientEngine.describe(body)}."
            )
          )
      }
    }

  ///////////
  // CALLS //
  ///////////

  // The `...RichCall` twins (since 1.3.0): each `execXRich` as a lazy, backend-neutral
  // AsyncCall - every RUN is a new request (a re-run is a new, possibly billed, request), and
  // its response, status handling and failures are those of `execXRich`. The defaults run
  // `execXRich` per run (a `Future` leaf: no bridge for a `Future` consumer, one for a ZIO
  // one), so every engine has them; an engine on an effect system overrides them with its
  // NATIVE effect (zio-http: interrupting the run aborts the request). An engine that
  // overrides an `execXRich` - e.g. one that signs requests - keeps the default twin (which
  // goes through the override) or overrides the twin too.

  def execGETRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execGETRich(site, endPoint, endPointParam, params, extraHeaders, acceptableStatusCodes)
    )

  def execPOSTRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPOSTRich(
        site,
        endPoint,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execPOSTBodyRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPOSTBodyRich(
        site,
        endPoint,
        endPointParam,
        params,
        body,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
  def execPOSTMultipartRichCall(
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
    AsyncCall.future(
      execPOSTMultipartRich(
        site,
        endPoint,
        endPointParam,
        params,
        fileParams,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes,
        useInMemoryBody
      )(filePartToContent)
    )

  def execPOSTURLEncodedRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPOSTURLEncodedRich(
        site,
        endPoint,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execPOSTFileRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPOSTFileRich(
        site,
        endPoint,
        endPointParam,
        urlParams,
        file,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execDELETERichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execDELETERich(
        site,
        endPoint,
        endPointParam,
        params,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execPATCHRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPATCHRich(
        site,
        endPoint,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execPATCHBodyRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    execRichCall(
      site = site,
      endPoint = endPoint,
      method = "PATCH",
      endPointParam = endPointParam,
      params = params,
      body = RequestBody.Json(body),
      extraHeaders = extraHeaders,
      acceptableStatusCodes = acceptableStatusCodes
    )

  /** [[execRich]] as a call (since 1.4.0). */
  def execRichCall(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execRich(
        site = site,
        endPoint = endPoint,
        method = method,
        endPointParam = endPointParam,
        params = params,
        body = body,
        extraHeaders = extraHeaders,
        acceptableStatusCodes = acceptableStatusCodes
      )
    )

  def execPUTRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPUTRich(
        site,
        endPoint,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  def execPUTBodyRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: JsValue,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPUTBodyRich(
        site,
        endPoint,
        endPointParam,
        params,
        body,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
  def execPUTMultipartRichCall(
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
    AsyncCall.future(
      execPUTMultipartRich(
        site,
        endPoint,
        endPointParam,
        params,
        fileParams,
        bodyParams,
        extraHeaders,
        acceptableStatusCodes,
        useInMemoryBody
      )(filePartToContent)
    )

  def execPUTFileRichCall(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): AsyncCall[RichResponse] =
    AsyncCall.future(
      execPUTFileRich(
        site,
        endPoint,
        endPointParam,
        urlParams,
        file,
        extraHeaders,
        acceptableStatusCodes
      )
    )

  /////////////////
  // WIRE FORMAT //
  /////////////////

  /**
   * The exact JSON text this engine sends as the body for `json` (since 1.2.0) - for request
   * signers (e.g. AWS SigV4) that must sign the bytes on the wire. Every engine renders bodies
   * with [[io.cequence.wsclient.service.ws.WireFormat.jsonBody]].
   */
  def renderJsonBody(json: JsValue): String = WireFormat.jsonBody(json)

  /**
   * The exact URL (path and query) this engine sends for these arguments (since 1.2.0) - for
   * request signers. The parameters include the site's `WsRequestContext.extraParams` (the
   * context function is evaluated for this call; a request evaluates it again - with a
   * `requestContextFun`, sign and send with one fixed binding: `site.copy(requestContext =
   * site.requestContextFn(), requestContextFun = None)`). The default is the base URL with an
   * RFC 3986-encoded query appended (a query in the endpoint string kept byte for byte) - the
   * Play and jdk engines; an engine whose HTTP library normalizes the URL overrides it with
   * that library's rendering.
   */
  def wireUrl(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil
  ): String =
    WireFormat.url(site.createURL(Some(endPoint), endPointParam), wireParams(site, params))

  // the call's parameters plus the site's extra params (one evaluation of the context function)
  private[wsclient] def wireParams(
    site: SiteBinding,
    params: Seq[(String, Option[Any])]
  ): Seq[(String, Option[Any])] =
    params ++ site.requestContextFn().extraParams.map { case (key, value) =>
      key -> Some(value)
    }

  /////////
  // AUX //
  /////////

  protected def toOptionalParams(
    params: Seq[(String, Any)]
  ): Seq[(String, Some[Any])] =
    params.map { case (a, b) => (a, Some(b)) }

  protected[service] def toJsBodyObject(
    bodyParams: Seq[(String, Option[JsValue])]
  ): JsObject = {
    val fields = bodyParams.collect { case (fieldName, Some(jsValue)) =>
      if (fieldName.trim.nonEmpty)
        Seq((fieldName, jsValue))
      else
        jsValue match {
          case JsObject(fields) => fields.toSeq
          case _                => throw new CequenceWSException("Empty param name.")
        }
    }.flatten

    JsObject(fields)
  }
}

object WSClientEngine {

  // the methods `execRich` (and the service downloads) take
  private[wsclient] val RequestMethods: Seq[String] =
    Seq("GET", "POST", "PUT", "PATCH", "DELETE")

  // the method of an `execRich` request, normalized - or why the request cannot be sent
  private[wsclient] def requestMethod(
    method: String,
    body: RequestBody
  ): Either[CequenceWSException, String] = {
    val normalized = String.valueOf(method).toUpperCase(java.util.Locale.ROOT)
    if (!RequestMethods.contains(normalized))
      Left(
        new CequenceWSException(
          s"Unsupported request method: $method (one of ${RequestMethods.mkString(", ")})."
        )
      )
    else if (normalized == "GET" && body != RequestBody.Empty)
      Left(new CequenceWSException(s"A GET request takes no body (given ${describe(body)})."))
    else
      Right(normalized)
  }

  /**
   * `run` with the method of an `execRich` request, normalized - or, for a method / body pair
   * `execRich` does not take, the failure of [[requestMethod]].
   */
  private[wsclient] def withRequestMethod[A](
    method: String,
    body: RequestBody
  )(
    run: String => Future[A]
  ): Future[A] =
    requestMethod(method, body).fold(invalid => Future.failed[A](invalid), run)

  /** [[withRequestMethod]] for a call. */
  private[wsclient] def withRequestMethodCall[A](
    method: String,
    body: RequestBody
  )(
    run: String => AsyncCall[A]
  ): AsyncCall[A] =
    requestMethod(method, body).fold(invalid => AsyncCall.failed[A](invalid), run)

  private[wsclient] def describe(body: RequestBody): String = body match {
    case RequestBody.Empty     => "no body"
    case _: RequestBody.Json   => "a JSON body"
    case _: RequestBody.Text   => "a text body"
    case _: RequestBody.Binary => "a binary body"
  }
}
