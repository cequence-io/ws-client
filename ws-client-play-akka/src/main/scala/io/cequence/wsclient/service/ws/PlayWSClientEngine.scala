package io.cequence.wsclient.service.ws

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import akka.util.ByteString
import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.{WSClientEngine, WSClientInputStreamExtraAkka}
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.stream.Bytes
import io.cequence.wsclient.service.ws.PlayWSMultipartWritable.{
  writeableOf_MultipartFormData,
  writeableOf_MultipartFormDataInMemory
}
import play.api.libs.json.{JsObject, JsValue}
import play.api.libs.ws.JsonBodyWritables._
import play.api.libs.ws.{
  BodyWritable,
  DefaultBodyWritables,
  InMemoryBody,
  DefaultWSProxyServer,
  StandaloneWSClient,
  StandaloneWSRequest
}
import play.api.libs.ws.ahc.StandaloneAhcWSClient
import play.shaded.ahc.io.netty.buffer.ByteBuf
import play.shaded.ahc.io.netty.channel.{
  Channel,
  ChannelDuplexHandler,
  ChannelHandlerContext,
  ChannelInboundHandlerAdapter,
  ChannelPromise
}
import play.shaded.ahc.io.netty.channel.embedded.EmbeddedChannel
import play.shaded.ahc.io.netty.handler.codec.compression.DecompressionException
import play.shaded.ahc.io.netty.handler.codec.http.{
  HttpContentDecompressor,
  HttpMethod,
  HttpRequest,
  HttpResponse,
  HttpStatusClass,
  LastHttpContent
}
import play.shaded.ahc.io.netty.util.ReferenceCountUtil
import play.shaded.ahc.org.asynchttpclient.AsyncHttpClientConfig
import play.shaded.ahc.org.asynchttpclient.config.{
  AsyncHttpClientConfigDefaults,
  AsyncHttpClientConfigHelper
}
import play.shaded.ahc.org.asynchttpclient.netty.channel.ChannelManager

import java.io.File
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.{SSLContext, TrustManager}
import scala.concurrent.{ExecutionContext, Future}
import scala.sys.ShutdownHookThread
import scala.util.Try
import scala.util.control.NonFatal

/**
 * The Play WS (Akka) flavor of the site-stateless [[WSClientEngine]] - owns the lazily-created
 * `StandaloneWSClient` (a shaded AsyncHttpClient underneath) and, optionally, the actor system
 * it runs on. Every call takes a [[SiteBinding]] first, so ONE engine instance (one client,
 * one connection pool) serves any number of sites/providers.
 *
 * @param transportSettings
 *   client-level settings (timeouts, proxy) baked into the underlying AHC client on first use
 * @param ownedSystem
 *   terminated on `close()` - set only by a discovery provider whose engine owns a dedicated
 *   actor system (see `PlayAkkaWSClientEngineProvider`); a caller-supplied system/materializer
 *   (the default, via [[PlayWSClientEngine.apply]]) is never touched
 * @param newExecEnv
 *   factory for a fresh owned daemon actor system, used by `copy(reuseExecContext = false)` -
 *   set only by a discovery provider (mirrors `ownedSystem`, and is threaded into every copy
 *   so copies-of-copies keep the ability); `None` for a caller-supplied environment, in which
 *   case that flavor of `copy` throws a `CequenceWSException`
 *
 * @since Jan
 *   2023
 */
class PlayWSClientEngine(
  val transportSettings: TransportSettings = TransportSettings(),
  ownedSystem: Option[ActorSystem] = None,
  newExecEnv: Option[() => ActorSystem] = None
)(
  implicit val materializer: Materializer,
  val ec: ExecutionContext
) extends WSClientEngine
    with WSClientInputStreamExtraAkka {

  // qualified-private on purpose: plain-private trait members are excluded from zinc's API
  // hash, so downstream implementers would not be recompiled -> AbstractMethodError
  private[ws] val clientCreated = new AtomicBoolean(false)
  private[ws] var closedFlag = false // guarded by the instance monitor (lazy init + close())
  @volatile private[ws] var shutdownHook: Option[ShutdownHookThread] = None

  // defaults in ms
  private object DefaultTimeouts {
    val readTimeout = 60000
    val requestTimeout = 60000
    val connectTimeout = EngineSupport.DefaultConnectTimeoutMs
    val pooledConnectionIdleTimeout = 60000
  }

  // the explicit synchronized block (not just the lazy val's own thread-safety) is what
  // serializes creation against close(): Scala 2 lazy init happens to hold the instance
  // monitor, but Scala 3's CAS-based lazy vals do NOT - so take it explicitly
  private[ws] lazy val client: StandaloneWSClient = synchronized {
    import play.shaded.ahc.org.asynchttpclient._

    // close() takes the same monitor - so a client can never be created after close() ran
    // (nothing would ever close it)
    if (closedFlag)
      throw new IllegalStateException("The WS client engine is already closed.")

    val timeouts = transportSettings.timeouts

    val configBuilder = new DefaultAsyncHttpClientConfig.Builder()
      .setConnectTimeout(timeouts.connectTimeout.getOrElse(DefaultTimeouts.connectTimeout))
      .setReadTimeout(timeouts.readTimeout.getOrElse(DefaultTimeouts.readTimeout))
      .setPooledConnectionIdleTimeout(
        timeouts.pooledConnectionIdleTimeout.getOrElse(
          DefaultTimeouts.pooledConnectionIdleTimeout
        )
      )
      .setRequestTimeout(timeouts.requestTimeout.getOrElse(DefaultTimeouts.requestTimeout))
      // engines are site-stateless: no cookie jar. The builder's default is ONE engine-wide
      // cookie store (Play's own AhcConfigBuilder disables it too), which replayed a cookie one
      // SiteBinding received on every other SiteBinding's requests - and over a site's own
      // Cookie header
      .setCookieStore(null)
      // never follow a redirect - explicitly: the builder's default comes from the shaded AHC's
      // properties, which -Dplay.shaded.ahc.org.asynchttpclient.followRedirect=true flips JVM-wide.
      // Following re-sends bodies and custom secret headers (X-Api-Key) to whatever origin the
      // Location names - on AHC < 2.14.5 (play-ws 2.1 / 2.2.0-M2) Authorization and Cookie too
      // (CVE-2026-40490, CVE-2026-45300)
      .setFollowRedirect(false)
    // fails a proxy's non-200 reply to CONNECT, and (AHC < 2.16.1) bounds response inflation
    configBuilder.setHttpAdditionalChannelInitializer(PlayWSClientEngine.channelInitializer)
    // the shaded AHC's own default (TLSv1.2/1.1/1) fails the handshake with TLS-1.3-only hosts -
    // offer the JDK's default client protocols instead, unless the operator configured AHC's list
    // creating the client sets up TLS: a JVM whose TLS cannot start fails it with a
    // LinkageError - fatal to Scala, so it would escape the caller's future - an exception instead
    val client =
      try {
        PlayWSClientEngine.tlsProtocols.foreach(protocols =>
          configBuilder.setEnabledProtocols(protocols)
        )
        new StandaloneAhcWSClient(new DefaultAsyncHttpClient(configBuilder.build))
      } catch {
        case e: LinkageError => throw TlsPreflight.linkageFailure("create the HTTP client", e)
      }

    // a safety net for engines that are never closed explicitly; removed again in close() -
    // otherwise repeated create/close cycles would accumulate hooks (each retaining a client)
    shutdownHook = Some(scala.sys.addShutdownHook(client.close()))
    clientCreated.set(true)

    client
  }

  /**
   * A copy with the given client-level settings - always builds its own HTTP client (from
   * `transportSettings`), so it is closed independently of this engine (see
   * `WSClientEngine.copy` for the full contract).
   *
   *   - `reuseExecContext = true`: the copy runs on THIS engine's actor system / materializer
   *     / execution context (`ownedSystem = None` - the copy's `close()` never terminates the
   *     shared system). Close the environment-owning original only AFTER copies that reuse it.
   *   - `reuseExecContext = false`: the copy creates its OWN owned daemon actor system via the
   *     `newExecEnv` factory - available only on engines built through a discovery provider;
   *     an engine built via the explicit `apply` (or otherwise on a caller-supplied
   *     environment) has none and throws a [[CequenceWSException]].
   */
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): PlayWSClientEngine =
    if (reuseExecContext)
      new PlayWSClientEngine(transportSettings, ownedSystem = None, newExecEnv)(
        materializer,
        ec
      )
    else {
      val mkSystem = newExecEnv.getOrElse(
        throw new CequenceWSException(
          "This engine's execution environment was caller-supplied - create a new engine " +
            "via the explicit factory or the discovery registry."
        )
      )
      val system = mkSystem()

      new PlayWSClientEngine(transportSettings, ownedSystem = Some(system), newExecEnv)(
        Materializer(system),
        system.dispatcher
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

    execRequestAux(
      site,
      request,
      _.get(),
      acceptableStatusCodes,
      Some(endPoint)
    )
  }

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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

    execPOSTWithStatusAux(
      site,
      request,
      body,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)
    val formData = createMultipartFormData(fileParams, bodyParams)

    implicit val writeable: BodyWritable[MultipartFormData] =
      if (useInMemoryBody)
        writeableOf_MultipartFormDataInMemory("utf-8")
      else
        writeableOf_MultipartFormData("utf-8")

    execPOSTWithStatusAux(
      site,
      request,
      formData,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  override def execPOSTURLEncodedRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)
    // repeated keys (array-style form fields) keep every value
    val bodyData = EngineSupport.groupValues(bodyParams.collect { case (key, Some(value)) =>
      (key, value.toString)
    })

    implicit val writeable: BodyWritable[Map[String, Seq[String]]] =
      DefaultBodyWritables.writeableOf_urlEncodedForm

    execPOSTWithStatusAux(
      site,
      request,
      bodyData,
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, urlParams, extraHeaders)

    implicit val writable = DefaultBodyWritables.writableOf_File

    execPOSTWithStatusAux(
      site,
      request,
      file,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  override def execPOSTSourceRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    source: Source[ByteString, _],
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, urlParams, extraHeaders)

    implicit val writable = DefaultBodyWritables.writableOf_Source

    execPOSTWithStatusAux(
      site,
      request,
      source,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  private def execPOSTWithStatusAux[B: BodyWritable](
    site: SiteBinding,
    request: StandaloneWSRequest,
    body: B,
    endPointForLogging: Option[String], // only for logging
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] =
    execRequestAux(
      site,
      request,
      _.post(body),
      acceptableStatusCodes,
      endPointForLogging
    )

  // create a multipart form data holder contain classic data (key-value) parts as well as file parts
  private def createMultipartFormData(
    fileParams: Seq[(String, File, Option[String])] = Nil,
    bodyParams: Seq[(String, Option[Any])] = Nil
  ) = MultipartFormData(
    dataParts = EngineSupport.groupValues(bodyParams.collect { case (key, Some(value)) =>
      (key, value.toString)
    }),
    files = fileParams.map { case (key, file, headerFileName) =>
      FilePart(key, file.getPath, headerFileName)
    }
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

    execRequestAux(
      site,
      request,
      _.delete(),
      acceptableStatusCodes,
      Some(endPoint)
    )
  }

  ////////////
  // PATCH //
  ////////////

  override def execPATCHRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)
    val jsonBody = toJsBodyObject(bodyParams)

    execPATCHAux(
      site,
      request,
      jsonBody,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  private def execPATCHAux[T: BodyWritable](
    site: SiteBinding,
    request: StandaloneWSRequest,
    body: T,
    endPointForLogging: Option[String], // only for logging
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ) =
    execRequestAux(
      site,
      request,
      _.patch(body),
      acceptableStatusCodes,
      endPointForLogging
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

    execPUTAux(
      site,
      request,
      body,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  /**
   * @param fileParams
   *   the third param in a tuple is a display (header) file name
   */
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
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)
    val formData = createMultipartFormData(fileParams, bodyParams)

    implicit val writeable: BodyWritable[MultipartFormData] =
      if (useInMemoryBody)
        writeableOf_MultipartFormDataInMemory("utf-8")
      else
        writeableOf_MultipartFormData("utf-8")

    execPUTAux(
      site,
      request,
      formData,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  override def execPUTFileRich(
    site: SiteBinding,
    endPoint: String,
    endPointParam: Option[String] = None,
    urlParams: Seq[(String, Option[Any])] = Nil,
    file: java.io.File,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ): Future[RichResponse] = failingFuture(site, endPoint) {
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, urlParams, extraHeaders)

    implicit val writable = DefaultBodyWritables.writableOf_File

    execPUTAux(
      site,
      request,
      file,
      Some(endPoint),
      acceptableStatusCodes
    )
  }

  private def execPUTAux[T: BodyWritable](
    site: SiteBinding,
    request: StandaloneWSRequest,
    body: T,
    endPointForLogging: Option[String], // only for logging
    acceptableStatusCodes: Seq[Int] = defaultAcceptableStatusCodes
  ) =
    execRequestAux(
      site,
      request,
      _.put(body),
      acceptableStatusCodes,
      endPointForLogging
    )

  ///////////////////////
  // Any method / body //
  ///////////////////////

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
      failingFuture(site, endPoint) {
        val request =
          getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

        execRequestAux(
          site,
          withRequestBody(request, body),
          _.execute(m),
          acceptableStatusCodes,
          Some(endPoint)
        )
      }
    }

  // an `execRich` body: JSON as every JSON body; text and bytes unchanged. Play WS adds the
  // body's Content-Type only where the request has none - a caller-provided one wins
  protected[ws] def withRequestBody(
    request: StandaloneWSRequest,
    body: RequestBody
  ): StandaloneWSRequest = body match {
    case RequestBody.Empty      => request
    case RequestBody.Json(json) => request.withBody(json)
    case RequestBody.Text(text, mediaType) =>
      withBytesBody(request, Bytes.utf8(text), mediaType)
    case RequestBody.Binary(data, mediaType) => withBytesBody(request, data, mediaType)
  }

  private def withBytesBody(
    request: StandaloneWSRequest,
    bytes: Bytes,
    mediaType: String
  ): StandaloneWSRequest =
    request.withBody(
      ByteString.fromArrayUnsafe(bytes.unsafeArray, bytes.unsafeOffset, bytes.length)
    )(BodyWritable[ByteString](InMemoryBody(_), mediaType))

  ////////////////
  // WS Request //
  ////////////////

  protected[ws] def getWSRequestOptional(
    site: SiteBinding,
    endPoint: Option[String],
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil
  ): StandaloneWSRequest#Self = {
    val requestContext = site.requestContextFn()

    val extraStringParams = requestContext.extraParams.map { case (tag, value) =>
      (tag, Some(value))
    }
    val paramsString = paramsOptionalAsString(params ++ extraStringParams)
    val baseUrl = site.createURL(endPoint, endPointParam)
    // append with '&' when the URL already carries a query (e.g. Azure-style ?api-version=...)
    val url =
      if (baseUrl.contains("?") && paramsString.startsWith("?"))
        baseUrl + "&" + paramsString.drop(1)
      else
        baseUrl + paramsString

    // an https request in a JVM whose TLS cannot start fails here (before the client exists),
    // with the cause named - the exec methods fail their future with it (failingFuture). An
    // http one too where TLS cannot even create an engine (Java 21+): the client cannot be
    // created then, and every attempt would leave a timer thread of the AsyncHttpClient behind
    TlsPreflight
      .failureForAnyRequest(
        url,
        defaultContext = false, // Netty builds a TLS context of its own
        "Play WS's HTTP client sets up TLS when it is created"
      )
      .foreach(e => throw e)

    val request = requestFor(url, site, endPoint)

    val requestWithProxy = transportSettings.proxyURL.map { proxyUrl =>
      val (host, port) = ProxyUrlUtil.hostAndPort(proxyUrl)
      request.withProxyServer(DefaultWSProxyServer(host, port))
    }.getOrElse(request)

    // Content-Type is single-valued and Play WS uses the FIRST one it holds: keep only the last
    // (since 1.2.1), so a per-call value overrides the site's - as on every other engine. Any
    // other repeated name keeps every value
    val headers = requestContext.authHeaders ++ extraHeaders
    val (contentTypes, others) =
      headers.partition { case (name, _) => name.equalsIgnoreCase("Content-Type") }

    requestWithProxy.addHttpHeaders(others ++ contentTypes.lastOption: _*)
  }

  // the URL never enters a message (query params may hold API keys). Play WS quotes it whole -
  // "Invalid URL <url>" for one without a scheme, a host or a numeric port, and at the send for
  // a scheme that is not http(s) - so both are checked here, and its exception is not kept as
  // the cause
  private def requestFor(
    url: String,
    site: SiteBinding,
    endPoint: Option[String]
  ): StandaloneWSRequest = {
    def invalid(reason: String) =
      new CequenceWSException(
        s"${serviceAndEndpoint(site, endPoint)}: Invalid request URL. $reason."
      )

    // the client first: its own failures (a closed engine) are not about the URL
    val wsClient = client
    if (
      !url.regionMatches(true, 0, "http://", 0, 7) &&
      !url.regionMatches(true, 0, "https://", 0, 8)
    )
      throw invalid("The scheme must be http or https")
    try wsClient.url(url)
    catch {
      case _: IllegalArgumentException => throw invalid("No valid host name or port")
    }
  }

  // a request that cannot be built - an https request in a JVM whose TLS cannot start, an
  // invalid URL, a request context that throws, a closed engine - fails the returned future (up
  // to 1.3.0 it was thrown at the call, past the caller's recover), and is offered to the
  // site's recoverErrors like a failure of the request itself (as on the jdk engine)
  private def failingFuture(
    site: SiteBinding,
    endPoint: String
  )(
    body: => Future[RichResponse]
  ): Future[RichResponse] =
    try body
    catch {
      case NonFatal(e) =>
        Future.failed[RichResponse](e).recover(siteRecovery(site, Some(endPoint)))
    }

  private def siteRecovery(
    site: SiteBinding,
    endPointForLogging: Option[String]
  ): PartialFunction[Throwable, RichResponse] =
    SiteBinding.resolveRecoverErrors(
      site.recoverErrors,
      PlayWSClientEngine.defaultRecoverErrors
    )(serviceAndEndpoint(site, endPointForLogging))

  private def execRequestAux(
    site: SiteBinding,
    request: StandaloneWSRequest,
    exec: StandaloneWSRequest => Future[StandaloneWSRequest#Response],
    acceptableStatusCodes: Seq[Int] = Nil,
    endPointForLogging: Option[String] = None // only for logging
  ): Future[RichResponse] = {
    exec(request).map { rawResponse =>
      val playWsResponse =
        if (acceptableStatusCodes.contains(rawResponse.status))
          Some(
            PlayWsResponse(
              rawResponse = rawResponse,
              serviceNameForLogging = serviceName(site),
              endpointForLogging = endPointForLogging
            )
          )
        else None

      PlayWsRichResponse(
        playWsResponse,
        status = StatusData(rawResponse.status, rawResponse.body),
        headers = rawResponse.headers.map { case (k, v) => k -> v.toSeq }
      )
    }.recover(siteRecovery(site, endPointForLogging))
  }

  // aux

  protected def paramsAsString(params: Seq[(String, Any)]): String =
    paramsOptionalAsString(params.map { case (tag, value) => (tag, Some(value)) })

  // keys and values are raw - percent-encoded here (up to 1.1.4 they went in verbatim: a '#'
  // cut the query off, '&' / '=' split a value, '+' read as a space)
  protected def paramsOptionalAsString(params: Seq[(String, Option[Any])]): String = {
    import PlayWSClientEngine.encodeQueryComponent

    val string = params.collect { case (tag, Some(value)) =>
      s"${encodeQueryComponent(tag)}=${encodeQueryComponent(value.toString)}"
    }.mkString("&")

    if (string.nonEmpty) s"?$string" else ""
  }

  protected def serviceName(site: SiteBinding): String =
    site.label.getOrElse(getClass.getSimpleName)

  protected def serviceAndEndpoint(
    site: SiteBinding,
    endPointForLogging: Option[String]
  ): String =
    s"${serviceName(site)}${endPointForLogging.map("." + _).getOrElse("")}"

  ///////////
  // CLOSE //
  ///////////

  // synchronized on the instance monitor - the same monitor the client-creation block takes -
  // so close() cannot interleave with an in-flight first-request client creation (it waits,
  // then sees clientCreated=true and closes properly); closedFlag stops any LATER first use
  // from creating a client nothing would ever close
  override def close(): Unit = {
    synchronized {
      closedFlag = true
      // closing an engine whose client was never used must not force its creation
      if (clientCreated.get()) {
        client.close()
        shutdownHook.foreach { hook =>
          // removal fails benignly if the JVM is already shutting down
          try hook.remove()
          catch { case _: IllegalStateException => }
        }
        shutdownHook = None
      }
    }
    // terminating the actor system is independent of (and always follows) the client close -
    // only set when THIS engine owns the system (see the class doc)
    ownedSystem.foreach(_.terminate())
  }
}

object PlayWSClientEngine {

  // the list every shaded AHC so far (play-ws 2.1 - 3.0) ships in its ahc-default.properties
  private val AhcShippedProtocols = Seq("TLSv1.2", "TLSv1.1", "TLSv1")

  // the shaded AHC's property for that list: play.shaded.ahc.org.asynchttpclient.enabledProtocols
  private val AhcEnabledProtocolsProperty =
    AsyncHttpClientConfigDefaults.ASYNC_CLIENT_CONFIG_ROOT +
      AsyncHttpClientConfigDefaults.ENABLED_PROTOCOLS_CONFIG

  def apply(
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit materializer: Materializer,
    ec: ExecutionContext
  ): PlayWSClientEngine = new PlayWSClientEngine(transportSettings)

  /**
   * RFC 3986 percent-encoding of a query key or value: every byte of its UTF-8 form but the
   * unreserved characters (letters, digits, `-`, `.`, `_`, `~`). `URLEncoder` alone writes
   * form encoding, whose `+` for a space an RFC 3986 server reads as a literal `+`.
   */
  private[ws] def encodeQueryComponent(value: String): String =
    WireFormat.encodeQueryComponent(value)

  /**
   * The TLS protocols the engine's client offers - or `None` to leave the shaded AHC's own
   * list in force.
   *
   * The shaded AHC ships `TLSv1.2, TLSv1.1, TLSv1` as its default (and the JDK disables the
   * last two), so TLS-1.3-only hosts failed the handshake. Unless the operator configured
   * AHC's list - `-Dplay.shaded.ahc.org.asynchttpclient.enabledProtocols=...` (an empty value
   * means "Netty's defaults"), or that key in an `ahc.properties` resource next to AHC's own
   * `ahc-default.properties`, i.e. under `play/shaded/ahc/org/asynchttpclient/config/` - that
   * shipped default is replaced with the JDK's default CLIENT protocols: the list
   * `java.net.http.HttpClient` (so the jdk / sttp engines) offers - `TLSv1.3, TLSv1.2` on JDK
   * 11+, honoring `jdk.tls.client.protocols` and `jdk.tls.disabledAlgorithms`, and never
   * naming a protocol the JSSE lacks (AHC would pass it on verbatim, failing every HTTPS
   * call). The list is read from a throwaway `SSLContext`, NOT `SSLContext.getDefault`, which
   * would initialize the JVM-wide default context (its key and trust store included) as a side
   * effect; if the JDK yields no list, AHC's own stays in force.
   */
  private[ws] def tlsProtocols: Option[Array[String]] = tlsProtocols(customAhcProperties)

  // `customProperties`: the custom ahc.properties the shaded AHC loads, if any
  private[ws] def tlsProtocols(
    customProperties: Option[java.util.Properties]
  ): Option[Array[String]] =
    if (ahcProtocolsConfigured(customProperties)) None else jdkClientProtocols

  // the property is set, or the custom ahc.properties sets the key (either to ANY value - one
  // equal to the shipped default is still an explicit choice), or the list AHC resolved differs
  // from the shipped default
  private def ahcProtocolsConfigured(customProperties: Option[java.util.Properties]): Boolean =
    System.getProperty(AhcEnabledProtocolsProperty) != null ||
      customProperties.exists(_.containsKey(AhcEnabledProtocolsProperty)) ||
      !Option(AsyncHttpClientConfigDefaults.defaultEnabledProtocols())
        .map(_.toSeq)
        .contains(AhcShippedProtocols)

  // the custom ahc.properties the shaded AHC loads: relative to its config package - the lookup
  // its own Config class uses (a classpath-root ahc.properties is NOT read); None if absent
  private[ws] def customAhcProperties: Option[java.util.Properties] =
    ahcConfigResource("ahc.properties")

  private[ws] def ahcConfigResource(name: String): Option[java.util.Properties] =
    Option(classOf[AsyncHttpClientConfigDefaults].getResourceAsStream(name)).flatMap { in =>
      try
        Try {
          val properties = new java.util.Properties
          properties.load(in)
          properties
        }.toOption
      finally
        in.close()
    }

  // a context initialized with no key and no trust managers reads neither store (Netty's own
  // SslUtils idiom) and reports the same default client protocols as SSLContext.getDefault
  private def jdkClientProtocols: Option[Array[String]] =
    Try {
      val context = SSLContext.getInstance("TLS")
      context.init(null, Array.empty[TrustManager], null)
      context.getDefaultSSLParameters.getProtocols
    }.toOption.filter(_.nonEmpty)

  // the shaded AHC's decompression limit (AHC 2.16.1+):
  // play.shaded.ahc.org.asynchttpclient.maxDecompressedResponseSize
  private[ws] val AhcMaxDecompressedResponseSizeProperty =
    AsyncHttpClientConfigDefaults.ASYNC_CLIENT_CONFIG_ROOT + "maxDecompressedResponseSize"

  // AHC 2.16.1's default
  private val DefaultMaxDecompressedResponseSize = 256 * 1024 * 1024

  // AHC 2.16.1+ (play-ws 3.0.14 / 2.2.18) bounds decompression itself
  private val ahcBoundsDecompression =
    classOf[AsyncHttpClientConfig].getMethods.exists(
      _.getName == "getMaxDecompressedResponseSize"
    )

  /**
   * For a shaded AHC without a decompression limit (play-ws 2.1.x / 2.2.0-M2 - AHC < 2.16.1,
   * which inflates gzip / deflate response bodies without any, CVE-2026-85721), the channel
   * initializer replacing its response inflater with a bounded one: AHC 2.16.1's own fix - a
   * response whose decompressed body exceeds `maxDecompressedResponseSize` bytes (256 MiB by
   * default, 0 or less: no limit; the AHC property, read from the same sources) fails with a
   * `DecompressionException`, the rest of its body dropped. The count covers the whole
   * response - a long-lived compressed stream included. `None` for an AHC with the limit.
   */
  /**
   * The engine's AHC channel initializer: the [[ConnectReplyGuard]] on every channel, plus the
   * [[boundedInflater]] where the shaded AHC lacks its own decompression limit. Read per
   * client, as the inflater's limit property is.
   */
  private[ws] def channelInitializer: java.util.function.Consumer[Channel] = {
    val inflater = boundedInflater
    channel => {
      inflater.foreach(_.accept(channel))
      channel
        .pipeline()
        .addBefore(
          ChannelManager.AHC_HTTP_HANDLER,
          ConnectReplyGuardName,
          new ConnectReplyGuard
        )
      ()
    }
  }

  private[ws] val ConnectReplyGuardName = "ws-client-connect-guard"

  /**
   * Fails a proxy's non-200 reply to CONNECT. Through `TransportSettings.proxyURL` an https
   * target is reached through a CONNECT tunnel, and only a 200 reply establishes one. Up to
   * 1.1.4 the engine took any other reply as the https target's own response, so the proxy, or
   * anyone on the plain-HTTP hop to it, could author "HTTPS" responses (a forged 202 with any
   * JSON body accepted as success). Such a reply now fails the request with an IOException -
   * as java.net.http ("Tunnel failed") and Netty's HttpProxyHandler do - its body is dropped
   * and the channel closed. A 200 passes (the TLS handshake follows); plain http targets
   * (absolute-form, no CONNECT) are unaffected.
   */
  private final class ConnectReplyGuard extends ChannelDuplexHandler {
    private var connectPending = false
    private var discarding = false

    override def write(
      ctx: ChannelHandlerContext,
      msg: Any,
      promise: ChannelPromise
    ): Unit = {
      msg match {
        case request: HttpRequest if request.method == HttpMethod.CONNECT =>
          connectPending = true
        case _ =>
      }
      ctx.write(msg, promise)
      ()
    }

    override def channelRead(
      ctx: ChannelHandlerContext,
      msg: Any
    ): Unit =
      if (discarding) {
        if (msg.isInstanceOf[LastHttpContent]) discarding = false
        ReferenceCountUtil.release(msg)
        ()
      } else
        msg match {
          case response: HttpResponse
              if connectPending && response.status.codeClass != HttpStatusClass.INFORMATIONAL =>
            connectPending = false
            if (response.status.code == 200) ctx.fireChannelRead(response)
            else {
              val status = response.status.code
              discarding = !response.isInstanceOf[LastHttpContent]
              ReferenceCountUtil.release(response)
              ctx.fireExceptionCaught(
                new java.io.IOException(
                  s"Proxy tunnel failed: CONNECT answered with HTTP $status"
                )
              )
              ctx.close()
            }
            ()

          case other =>
            ctx.fireChannelRead(other)
            ()
        }
  }

  private[ws] def boundedInflater: Option[java.util.function.Consumer[Channel]] =
    if (ahcBoundsDecompression) None
    else {
      val maxBytes = Option(
        AsyncHttpClientConfigHelper.getAsyncHttpClientConfig.getString(
          AhcMaxDecompressedResponseSizeProperty
        )
      ).map(_.trim.toInt).getOrElse(DefaultMaxDecompressedResponseSize)
      // the engine never sets it, so the builder's value is the default
      val keepEncodingHeader = AsyncHttpClientConfigDefaults.defaultKeepEncodingHeader()
      val initializer: java.util.function.Consumer[Channel] = channel =>
        channel
          .pipeline()
          .replace(
            ChannelManager.INFLATER_HANDLER,
            ChannelManager.INFLATER_HANDLER,
            new BoundedInflater(keepEncodingHeader, maxBytes.toLong)
          )
      Some(initializer)
    }

  // AHC 2.16.1's BoundedHttpContentDecompressor: the decoder of each compressed response counts
  // the bytes it produces - unless the limit is 0 or less, AHC's "no limit"
  private final class BoundedInflater(
    keepEncodingHeader: Boolean,
    maxBytes: Long
  ) extends HttpContentDecompressor {

    override protected def newContentDecoder(contentEncoding: String): EmbeddedChannel = {
      val decoder = super.newContentDecoder(contentEncoding)
      if (decoder != null && maxBytes > 0)
        decoder.pipeline().addLast(new DecompressedSizeLimit(maxBytes))
      decoder
    }

    // as AHC's own inflater
    override protected def getTargetContentEncoding(contentEncoding: String): String =
      if (keepEncodingHeader) contentEncoding
      else super.getTargetContentEncoding(contentEncoding)
  }

  private final class DecompressedSizeLimit(maxBytes: Long)
      extends ChannelInboundHandlerAdapter {

    private var decompressedBytes = 0L
    private var exceeded = false

    override def channelRead(
      ctx: ChannelHandlerContext,
      msg: Any
    ): Unit =
      if (exceeded) ReferenceCountUtil.release(msg) // the rest of an oversized body
      else
        msg match {
          case bytes: ByteBuf =>
            decompressedBytes += bytes.readableBytes
            if (decompressedBytes > maxBytes) {
              exceeded = true
              ReferenceCountUtil.release(bytes)
              throw new DecompressionException(
                s"Decompressed response body exceeds the maximum of $maxBytes bytes " +
                  s"($decompressedBytes bytes decompressed so far)"
              )
            }
            ctx.fireChannelRead(bytes)

          case other =>
            ctx.fireChannelRead(other)
        }
  }

  private[ws] def defaultRecoverErrors: String => PartialFunction[Throwable, RichResponse] = {
    (serviceEndPointName: String) =>
      {
        case e: TimeoutException =>
          throw new CequenceWSTimeoutException(
            s"${serviceEndPointName} timed out: ${ThrowableUtil.describe(e)}."
          )
        case e: UnknownHostException =>
          throw new CequenceWSUnknownHostException(
            s"${serviceEndPointName} cannot resolve a host name: ${ThrowableUtil.describe(e)}."
          )
      }
  }
}
