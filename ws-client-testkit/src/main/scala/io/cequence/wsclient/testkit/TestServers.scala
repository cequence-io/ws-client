package io.cequence.wsclient.testkit

import com.sun.net.httpserver.{
  HttpExchange,
  HttpHandler,
  HttpServer,
  HttpsConfigurator,
  HttpsExchange,
  HttpsParameters,
  HttpsServer
}
import io.cequence.wsclient.domain.{RichResponse, SiteBinding, WsRequestContext}
import io.cequence.wsclient.service.{WSClientEngine, WSClientOutputStreamCore}
import io.cequence.wsclient.service.spi.{TransportSettings, WSClientEngineRegistry}
import io.cequence.wsclient.service.ws.Timeouts
import io.cequence.wsclient.stream.AsyncCall
import play.api.libs.json.{JsValue, Json}

import java.io.File
import java.net.{InetSocketAddress, ServerSocket, Socket, URL, URLClassLoader, URLDecoder}
import java.nio.file.Files
import java.security.{KeyStore, Principal, PrivateKey}
import java.security.cert.X509Certificate
import java.util.concurrent.{Executors, ThreadFactory, TimeoutException}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import javax.net.ssl.{
  KeyManager,
  KeyManagerFactory,
  SSLContext,
  SSLEngine,
  SSLParameters,
  SSLServerSocket,
  SSLSocket,
  TrustManager,
  X509ExtendedKeyManager
}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/**
 * Embedded servers and TLS fixtures for the engine specs (test-only module, never published).
 * Each server helper binds an ephemeral port, runs the test with it, and stops the server
 * afterwards.
 */
object TestServers {

  /**
   * A server with the given `path -> handler` contexts; returns the test's result.
   */
  def withServer[T](
    contexts: (String, HttpExchange => Unit)*
  )(
    test: Int => T
  ): T =
    serve(HttpServer.create(new InetSocketAddress(0), 0), contexts)(test)

  // registers the contexts, runs `test` with the bound port and stops the server. Handlers run
  // on a daemon thread pool: the JDK default runs them one at a time on the dispatcher thread,
  // so a slow handler (e.g. serving a request its client has already timed out) would stall
  // the next request
  private def serve[T](
    server: HttpServer,
    contexts: Seq[(String, HttpExchange => Unit)]
  )(
    test: Int => T
  ): T = {
    val executor = Executors.newCachedThreadPool(new ThreadFactory {
      override def newThread(runnable: Runnable): Thread = {
        val thread = new Thread(runnable, "ws-client-test-server")
        thread.setDaemon(true)
        thread
      }
    })
    server.setExecutor(executor)
    contexts.foreach { case (path, handler) =>
      server.createContext(
        path,
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = handler(exchange)
        }
      )
    }
    server.start()
    try
      test(server.getAddress.getPort)
    finally {
      server.stop(0)
      executor.shutdownNow()
    }
  }

  def respond(
    exchange: HttpExchange,
    status: Int,
    body: String,
    contentType: String = "application/json"
  ): Unit = {
    val bytes = body.getBytes("UTF-8")
    exchange.getResponseHeaders.add("Content-Type", contentType)
    exchange.sendResponseHeaders(status, if (bytes.isEmpty) -1 else bytes.length.toLong)
    val os = exchange.getResponseBody
    os.write(bytes)
    os.close()
  }

  /**
   * Echoes the request as JSON: `status` ("ok"), `method`, `contentType`, `contentTypes` (all
   * values comma-joined - catches duplicated headers), `transferEncoding`, `contentLength`,
   * `query` (raw), `auth` (Authorization), `apiKey` (X-Api-Key), `body`.
   */
  def withEchoServer[T](test: Int => T): T =
    withServer("/" -> echo)(test)

  val echo: HttpExchange => Unit = exchange => {
    def header(name: String) =
      Option(exchange.getRequestHeaders.getFirst(name)).getOrElse[String]("")

    val requestBody = new String(exchange.getRequestBody.readAllBytes(), "UTF-8")
    val response = Json.obj(
      "status" -> "ok",
      "method" -> exchange.getRequestMethod,
      "contentType" -> header("Content-Type"),
      "contentTypes" -> Option(exchange.getRequestHeaders.get("Content-Type"))
        .map(String.join(",", _))
        .getOrElse[String](""),
      "transferEncoding" -> header("Transfer-encoding"),
      "contentLength" -> header("Content-length"),
      "query" -> Option(exchange.getRequestURI.getRawQuery).getOrElse[String](""),
      "auth" -> header("Authorization"),
      "apiKey" -> header("X-Api-Key"),
      "body" -> requestBody
    )
    respond(exchange, 200, response.toString)
  }

  /**
   * Serves a fixed SSE body (`text/event-stream`), counting the requests it receives.
   */
  def sse(
    body: String,
    requestCount: java.util.concurrent.atomic.AtomicInteger =
      new java.util.concurrent.atomic.AtomicInteger(0)
  ): HttpExchange => Unit = exchange => {
    requestCount.incrementAndGet()
    exchange.getRequestBody.readAllBytes()
    respond(exchange, 200, body, "text/event-stream")
  }

  /**
   * A single-connection-at-a-time HTTP proxy stub: captures the first request line
   * (absolute-form `GET http://host/path` for proxied plain-http requests, `CONNECT host:port`
   * for tunnelling clients) and answers every connection with `{"status":"proxied"}`.
   */
  def withDumbProxy(test: (Int, () => String) => Unit): Unit = {
    val server = new ServerSocket(0)
    @volatile var requestLine = ""

    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try {
          // serve until the test closes the server socket - some clients probe with an
          // extra connection, so a single accept would be flaky
          while (true) {
            val socket = server.accept()
            try {
              val in = new java.io.BufferedReader(
                new java.io.InputStreamReader(socket.getInputStream, "UTF-8")
              )
              val firstLine = in.readLine()
              if (firstLine != null && requestLine.isEmpty) requestLine = firstLine
              // drain the headers
              var line = in.readLine()
              while (line != null && line.nonEmpty) line = in.readLine()

              val body = """{"status":"proxied"}"""
              val response =
                s"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
              socket.getOutputStream.write(response.getBytes("UTF-8"))
              socket.getOutputStream.flush()
            } finally
              socket.close()
          }
        } catch {
          case _: Throwable => // server closed by the test - nothing to do
        }
    })
    thread.setDaemon(true)
    thread.start()

    try
      test(server.getLocalPort, () => requestLine)
    finally
      server.close()
  }

  final case class TestKeyStore(
    file: File,
    password: String
  )

  /**
   * A fresh PKCS12 keystore with a self-signed certificate for the given subject alternative
   * names - by default `localhost` and `127.0.0.1` (generated by the JDK's keytool) - the key
   * for [[withTlsServer]], and usable as a trust store.
   */
  def selfSignedKeyStore(
    subjectAltNames: Seq[String] = Seq("dns:localhost", "ip:127.0.0.1")
  ): TestKeyStore = {
    val dir = Files.createTempDirectory("ws-client-tls-").toFile
    val file = new File(dir, "localhost.p12")
    // deleteOnExit runs in REVERSE registration order: register the directory first so its file
    // is gone by the time it is deleted (and both before keytool runs, in case keytool fails)
    dir.deleteOnExit()
    file.deleteOnExit()
    val password = "test-password"
    val keytool = new File(new File(System.getProperty("java.home"), "bin"), "keytool")

    val process = new ProcessBuilder(
      keytool.getPath,
      "-genkeypair",
      "-alias",
      "localhost",
      "-keyalg",
      "RSA",
      "-keysize",
      "2048",
      "-dname",
      "CN=localhost",
      "-ext",
      s"SAN=${subjectAltNames.mkString(",")}",
      "-validity",
      "2",
      "-storetype",
      "PKCS12",
      "-keystore",
      file.getPath,
      "-storepass",
      password,
      "-keypass",
      password
    ).redirectErrorStream(true).start()
    val output = new String(process.getInputStream.readAllBytes(), "UTF-8")
    require(process.waitFor() == 0, s"keytool failed: $output")

    TestKeyStore(file, password)
  }

  /**
   * An HTTPS server (certificate from `keyStore`) that accepts ONLY the given TLS `protocols`
   * (e.g. `Seq("TLSv1.3")`), with the given `path -> handler` contexts; returns the test's
   * result.
   */
  def withTlsServer[T](
    keyStore: TestKeyStore,
    protocols: Seq[String]
  )(
    contexts: (String, HttpExchange => Unit)*
  )(
    test: Int => T
  ): T = tlsServer(keyStore, protocols, () => ())(contexts)(test)

  // `onPick` runs whenever the server picks its certificate - in TLS 1.3 only once the
  // handshake got that far (a protocol, a cipher and a key exchange agreed)
  private def tlsServer[T](
    keyStore: TestKeyStore,
    protocols: Seq[String],
    onPick: () => Unit
  )(
    contexts: Seq[(String, HttpExchange => Unit)]
  )(
    test: Int => T
  ): T = {
    val sslContext = tlsServerContext(keyStore, onPick)

    val server = HttpsServer.create(new InetSocketAddress(0), 0)
    server.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
      override def configure(params: HttpsParameters): Unit = {
        val sslParameters = sslContext.getDefaultSSLParameters
        sslParameters.setProtocols(protocols.toArray)
        params.setSSLParameters(sslParameters)
      }
    })
    serve(server, contexts)(test)
  }

  /**
   * Responds with the TLS protocol the connection negotiated - `{"protocol": "TLSv1.3"}`.
   */
  val tlsProtocol: HttpExchange => Unit = exchange => {
    exchange.getRequestBody.readAllBytes()
    val protocol = exchange.asInstanceOf[HttpsExchange].getSSLSession.getProtocol
    respond(exchange, 200, Json.obj("protocol" -> protocol).toString)
  }

  /**
   * Runs `body` with the given system properties set (`None` clears one), restoring the
   * previous values afterwards; `afterChange` runs after every change - the initial one and
   * the restore - for consumers that cache the properties (e.g. the shaded AHC's config).
   * JVM-GLOBAL: use only in a forked test JVM whose suites run sequentially.
   */
  def withSystemProperties[T](
    properties: Seq[(String, Option[String])],
    afterChange: => Unit = ()
  )(
    body: => T
  ): T = {
    def set(values: Seq[(String, Option[String])]): Unit = {
      values.foreach {
        case (key, Some(value)) => System.setProperty(key, value)
        case (key, None)        => System.clearProperty(key)
      }
      afterChange
    }

    val previous = properties.map { case (key, _) => key -> Option(System.getProperty(key)) }
    set(properties)
    try body
    finally set(previous)
  }

  /**
   * Runs `body` with the JVM's default trust store (`javax.net.ssl.trustStore`) pointed at
   * `keyStore`, restoring the previous settings afterwards - for clients with no hook for a
   * custom trust store. TLS clients capture the trust store when they build their SSL context,
   * so create (and first use) the client under test INSIDE `body`. JVM-GLOBAL: use only in a
   * forked test JVM whose suites run sequentially.
   */
  def withDefaultTrustStore[T](keyStore: TestKeyStore)(body: => T): T =
    withSystemProperties(
      Seq(
        "javax.net.ssl.trustStore" -> Some(keyStore.file.getPath),
        "javax.net.ssl.trustStorePassword" -> Some(keyStore.password),
        "javax.net.ssl.trustStoreType" -> Some("PKCS12")
      )
    )(body)

  /**
   * Runs `body` with a fresh discovery-created engine (`engineId`) whose client trusts the
   * certificate in `keyStore`, and closes the engine afterwards. The client captures the trust
   * store when it is created - on the first request - so the engine is created and first used
   * inside [[withDefaultTrustStore]]. That works for clients building their own `SSLContext`
   * from the `javax.net.ssl.*` properties (the Play engines' shaded AHC), not for clients on
   * the `SSLContext.getDefault` singleton (jdk / sttp), which is initialized once per JVM.
   */
  def withTrustingEngine[T](
    keyStore: TestKeyStore,
    engineId: String
  )(
    body: WSClientEngine => T
  ): T =
    withDefaultTrustStore(keyStore) {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(engineId))
      try body(engine)
      finally engine.close()
    }

  /**
   * @param served
   *   how many requests reached the server
   * @param certificatePicks
   *   how often the server picked its certificate to present: a client-side rejection (an
   *   untrusted certificate, a host name mismatch) needs at least one - with none the
   *   handshake failed before the client saw a certificate
   */
  final case class TlsAttempt(
    result: Either[Throwable, String],
    served: Int,
    certificatePicks: Int
  )

  /**
   * One GET through `engine` to `https://$host:$port` of a [[withTlsServer]] (certificate from
   * `keyStore`, accepting only `serverProtocols`): the negotiated protocol or the failure,
   * plus how many requests reached the server - none when TLS rejects the connection
   * (untrusted certificate, host name mismatch), which tells a rejection from a later failure.
   * A request that does not complete within 30 s fails the caller with a `TimeoutException`.
   */
  def tlsAttempt(
    engine: WSClientEngine,
    keyStore: TestKeyStore,
    serverProtocols: Seq[String],
    host: String = "localhost"
  )(
    implicit ec: ExecutionContext
  ): TlsAttempt = {
    val served = new AtomicInteger(0)
    val countingTlsProtocol: HttpExchange => Unit = { exchange =>
      served.incrementAndGet()
      tlsProtocol(exchange)
    }

    val picks = new AtomicInteger(0)
    tlsServer(keyStore, serverProtocols, () => { picks.incrementAndGet(); () })(
      Seq("/" -> countingTlsProtocol)
    ) { port =>
      val request = engine
        .execGETRich(SiteBinding(s"https://$host:$port"), "tls")
        .map(engine.getResponseOrError)
      val result = Await
        .ready(request, 30.seconds)
        .value
        .get
        .map(response => (response.json \ "protocol").as[String])
        .toEither
      TlsAttempt(result, served.get, picks.get)
    }
  }

  /**
   * The TLS protocol `engine` negotiates with a [[withTlsServer]] (certificate from
   * `keyStore`) that accepts only `serverProtocols` - e.g. `"TLSv1.3"`; throws the failure
   * otherwise.
   */
  def negotiatedProtocol(
    engine: WSClientEngine,
    keyStore: TestKeyStore,
    serverProtocols: Seq[String]
  )(
    implicit ec: ExecutionContext
  ): String =
    tlsAttempt(engine, keyStore, serverProtocols).result.fold(throw _, identity)

  // a server-side SSLContext presenting the certificate in `keyStore`; `onPick` runs whenever
  // the server picks it for a handshake
  private def tlsServerContext(
    keyStore: TestKeyStore,
    onPick: () => Unit = () => ()
  ): SSLContext = {
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keyManagers.init(
      KeyStore.getInstance(keyStore.file, keyStore.password.toCharArray),
      keyStore.password.toCharArray
    )
    val delegate = keyManagers.getKeyManagers.collectFirst { case m: X509ExtendedKeyManager =>
      m
    }.get
    val picking: KeyManager = new X509ExtendedKeyManager {
      override def getClientAliases(
        keyType: String,
        issuers: Array[Principal]
      ): Array[String] = delegate.getClientAliases(keyType, issuers)
      override def chooseClientAlias(
        keyType: Array[String],
        issuers: Array[Principal],
        socket: Socket
      ): String = delegate.chooseClientAlias(keyType, issuers, socket)
      override def getServerAliases(
        keyType: String,
        issuers: Array[Principal]
      ): Array[String] = delegate.getServerAliases(keyType, issuers)
      override def chooseServerAlias(
        keyType: String,
        issuers: Array[Principal],
        socket: Socket
      ): String = {
        onPick()
        delegate.chooseServerAlias(keyType, issuers, socket)
      }
      // the SSLEngine twins (HttpsServer runs an SSLEngine): X509ExtendedKeyManager's defaults
      // return null - no certificate, so every handshake would fail on the server
      override def chooseEngineClientAlias(
        keyType: Array[String],
        issuers: Array[Principal],
        engine: SSLEngine
      ): String = delegate.chooseEngineClientAlias(keyType, issuers, engine)
      override def chooseEngineServerAlias(
        keyType: String,
        issuers: Array[Principal],
        engine: SSLEngine
      ): String = {
        onPick()
        delegate.chooseEngineServerAlias(keyType, issuers, engine)
      }
      override def getCertificateChain(alias: String): Array[X509Certificate] =
        delegate.getCertificateChain(alias)
      override def getPrivateKey(alias: String): PrivateKey = delegate.getPrivateKey(alias)
    }
    val sslContext = SSLContext.getInstance("TLS")
    sslContext.init(Array(picking), null, null)
    sslContext
  }

  /**
   * The hybrid post-quantum TLS 1.3 key exchange: ML-KEM-768 combined with X25519. JDK 27 and
   * JDK 25 from 25.0.5 (the JEP 527 backport) implement it and offer it first by default.
   */
  val X25519MLKEM768 = "X25519MLKEM768"

  /**
   * Whether this JVM's TLS implements the key exchange `group` (e.g. [[X25519MLKEM768]]: JDK
   * 25.0.5+, 27+). Read from a throwaway `SSLContext`, never `SSLContext.getDefault`, which
   * would initialize the JVM-wide default context.
   */
  def tlsSupportsGroup(group: String): Boolean =
    Try {
      val context = SSLContext.getInstance("TLS")
      context.init(null, Array.empty[TrustManager], null)
      val groups = classOf[SSLParameters]
        .getMethod("getNamedGroups")
        .invoke(context.getSupportedSSLParameters)
        .asInstanceOf[Array[String]]
      groups != null && groups.contains(group)
    }.getOrElse(false)

  /**
   * Restricts `parameters` to the key exchange `groups`. `SSLParameters.setNamedGroups` is a
   * JDK 20 API and the build compiles on JDK 17, so it is called by reflection; fails on an
   * older JDK.
   */
  def setNamedGroups(
    parameters: SSLParameters,
    groups: Seq[String]
  ): Unit = {
    classOf[SSLParameters]
      .getMethod("setNamedGroups", classOf[Array[String]])
      .invoke(parameters, groups.toArray.asInstanceOf[AnyRef])
    ()
  }

  private val HandshakeCompleted = "handshake completed"

  /**
   * What a GET to a TLS 1.3 server that accepts ONLY the key exchange `group` came to:
   * `client` is the request's outcome, `server` how each handshake the server saw ended, and
   * `certificatePicks` how often the server picked its certificate. The JDK's server picks it
   * only once it agreed on a key exchange group with the client - never when they have none in
   * common (checked by the probe's control in the jdk engine spec). The certificate is
   * self-signed and never trusted: a client must not complete the handshake.
   */
  final case class KeyExchangeProbe(
    group: String,
    client: Either[Throwable, Any],
    server: Seq[String],
    certificatePicks: Int
  ) {

    /** The server found no group in common: the client did not offer `group`. */
    def noCommonGroup: Boolean = server.exists(_.contains("No common named group"))

    /** The handshake completed: the client accepted an UNTRUSTED certificate. */
    def handshakeCompleted: Boolean = server.contains(HandshakeCompleted)

    /** The server got past the key exchange - in `group`, the only one it accepts. */
    def groupAgreed: Boolean = certificatePicks > 0 && !noCommonGroup

    /**
     * Right when the client and the server agreed on `group` (and the client did not accept
     * the untrusted certificate); Left: what happened instead.
     */
    def verdict: Either[String, Unit] =
      if (noCommonGroup)
        Left(s"the client did not offer $group - server: ${server.mkString("; ")}")
      else if (handshakeCompleted) Left("the client accepted an untrusted certificate")
      else if (groupAgreed) Right(())
      else Left(s"undecided - client: $client, server: ${server.mkString("; ")}")
  }

  /**
   * One GET through `engine` to a TLS 1.3 server that accepts only the key exchange `group` -
   * by default the post-quantum hybrid [[X25519MLKEM768]]; `verdict` is Right when the engine
   * negotiated it. Needs a JDK whose TLS implements `group` ([[tlsSupportsGroup]]).
   */
  def keyExchangeProbe(
    engine: WSClientEngine,
    group: String = X25519MLKEM768
  )(
    implicit ec: ExecutionContext
  ): KeyExchangeProbe =
    keyExchangeProbeWith(group)(url =>
      engine.execGETRich(SiteBinding(url), "tls").map(engine.getResponseOrError)
    )

  /** [[keyExchangeProbe]] for any client: `get` sends one GET to the given URL. */
  def keyExchangeProbeWith(
    group: String
  )(
    get: String => Future[Any]
  ): KeyExchangeProbe = {
    val picks = new AtomicInteger(0)
    val serverSocket = tlsServerContext(
      selfSignedKeyStore(),
      () => { picks.incrementAndGet(); () }
    ).getServerSocketFactory.createServerSocket(0).asInstanceOf[SSLServerSocket]
    val parameters = serverSocket.getSSLParameters
    parameters.setProtocols(Array("TLSv1.3"))
    setNamedGroups(parameters, Seq(group))
    serverSocket.setSSLParameters(parameters)

    val accepted = new AtomicInteger(0)
    val outcomes = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val acceptor = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val socket = serverSocket.accept().asInstanceOf[SSLSocket]
            accepted.incrementAndGet()
            try {
              socket.setSoTimeout(30000)
              socket.startHandshake()
              outcomes.add(HandshakeCompleted)
              val out = socket.getOutputStream
              out.write(
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(
                  "US-ASCII"
                )
              )
              out.flush()
            } catch {
              case NonFatal(e) => outcomes.add(s"${e.getClass.getSimpleName}: ${e.getMessage}")
            } finally socket.close()
          }
        catch { case _: java.io.IOException => () } // the server socket was closed
    })
    acceptor.setDaemon(true)
    acceptor.start()

    try {
      val client = Await
        .ready(get(s"https://localhost:${serverSocket.getLocalPort}"), 30.seconds)
        .value
        .get
        .toEither
      // the server records how a handshake ended once the client is done with it: wait for
      // every accepted connection
      val deadline = System.nanoTime() + 10.seconds.toNanos
      while (
        (accepted.get == 0 || outcomes.size < accepted.get) && System.nanoTime() < deadline
      ) Thread.sleep(10)
      KeyExchangeProbe(group, client, outcomes.toArray(Array.empty[String]).toList, picks.get)
    } finally {
      serverSocket.close()
      acceptor.join(5000)
    }
  }

  /**
   * What the requests of the [[cookieIsolation]] scenario carried in their `Cookie` header (""
   * for none), and whether the caller still saw the `Set-Cookie` header of the cookie-setting
   * response.
   */
  final case class CookieIsolation(
    setCookieSurfaced: Boolean,
    sameSite: String,
    otherTenant: String,
    otherPort: String,
    domainPlanted: String,
    siteSupplied: String,
    streamed: Option[String]
  )

  object CookieIsolation {

    /**
     * A site-stateless engine keeps NO cookie jar: it surfaces `Set-Cookie` to the caller, but
     * only ever sends the cookies a site supplies itself. `streamed` is checked (`Some`) on
     * streaming engines only.
     */
    def expected(streaming: Boolean): CookieIsolation =
      CookieIsolation(
        setCookieSurfaced = true,
        sameSite = "",
        otherTenant = "",
        otherPort = "",
        domainPlanted = "",
        siteSupplied = "site=supplied",
        streamed = if (streaming) Some("") else None
      )
  }

  /**
   * The cookie-isolation scenario on `engine`. Tenant A (`Bearer tenant-a`) logs in at
   * `http://127.0.0.1:A`, whose server answers with a session `Set-Cookie`. Then each of these
   * sends a request that records the `Cookie` header it carried: tenant A again; tenant B (own
   * credentials, same host and port); a site on another port of the same host; a `localhost`
   * site, after that other-port server set a cookie with `Domain=localhost`; a site supplying
   * its own `Cookie` header; and, on streaming engines, tenant B's SSE request. A request that
   * does not complete within 30 s fails the caller with a `TimeoutException`.
   */
  def cookieIsolation(engine: WSClientEngine): CookieIsolation = {
    def cookieOf(exchange: HttpExchange) =
      Option(exchange.getRequestHeaders.getFirst("Cookie")).getOrElse[String]("")

    def setCookie(value: String): HttpExchange => Unit = { exchange =>
      exchange.getRequestBody.readAllBytes()
      exchange.getResponseHeaders.add("Set-Cookie", value)
      respond(exchange, 200, """{"status":"ok"}""")
    }

    val cookieEcho: HttpExchange => Unit = { exchange =>
      exchange.getRequestBody.readAllBytes()
      respond(exchange, 200, Json.obj("cookie" -> cookieOf(exchange)).toString)
    }

    val cookieEchoEvents: HttpExchange => Unit = { exchange =>
      exchange.getRequestBody.readAllBytes()
      val event = Json.obj("cookie" -> cookieOf(exchange))
      respond(exchange, 200, s"data: $event\n\ndata: [DONE]\n\n", "text/event-stream")
    }

    withServer(
      "/login" -> setCookie("session=tenant-a-session; Path=/"),
      "/data" -> cookieEcho,
      "/events" -> cookieEchoEvents
    ) { portA =>
      withServer(
        "/plant" -> setCookie("planted=other-port-cookie; Domain=localhost; Path=/"),
        "/data" -> cookieEcho
      ) { portB =>
        def binding(
          coreUrl: String,
          headers: (String, String)*
        ) =
          SiteBinding(coreUrl, WsRequestContext(authHeaders = headers))

        val tenantA = binding(s"http://127.0.0.1:$portA", "Authorization" -> "Bearer tenant-a")
        val tenantB = binding(s"http://127.0.0.1:$portA", "Authorization" -> "Bearer tenant-b")
        val otherPortSite = binding(s"http://127.0.0.1:$portB")
        val localhostSite = binding(s"http://localhost:$portA")
        val supplyingSite = binding(s"http://127.0.0.1:$portA", "Cookie" -> "site=supplied")

        def get(
          site: SiteBinding,
          endPoint: String
        ) =
          Await.result(engine.execGETRich(site, endPoint), 30.seconds)

        def cookieSentBy(site: SiteBinding) =
          (engine.getResponseOrError(get(site, "data")).json \ "cookie").as[String]

        val login = get(tenantA, "login")
        val setCookieSurfaced = login.headers.exists { case (name, values) =>
          name.equalsIgnoreCase("Set-Cookie") && values.exists(_.contains("tenant-a-session"))
        }
        val sameSite = cookieSentBy(tenantA)
        val otherTenant = cookieSentBy(tenantB)
        val otherPort = cookieSentBy(otherPortSite)
        get(otherPortSite, "plant")
        val domainPlanted = cookieSentBy(localhostSite)
        val siteSupplied = cookieSentBy(supplyingSite)

        val streamed = engine match {
          case streaming: WSClientOutputStreamCore =>
            val subscriber = new LatchedSubscriber[JsValue]
            streaming.execJsonStreamPublisher(tenantB, "events", "GET").subscribe(subscriber)
            if (!subscriber.awaitDone(30))
              throw new TimeoutException("The SSE request did not complete within 30 s.")
            subscriber.error.foreach(error => throw error)
            subscriber.received match {
              case Seq(event) => Some((event \ "cookie").as[String])
              case events =>
                throw new IllegalStateException(s"Expected one SSE event, got: $events")
            }

          case _ => None
        }

        CookieIsolation(
          setCookieSurfaced = setCookieSurfaced,
          sameSite = sameSite,
          otherTenant = otherTenant,
          otherPort = otherPort,
          domainPlanted = domainPlanted,
          siteSupplied = siteSupplied,
          streamed = streamed
        )
      }
    }
  }

  /**
   * One part of a multipart body as a receiver parses it: the number of `Content-Disposition`
   * headers, the names of any other part headers than `Content-Disposition` / `Content-Type`
   * (lower-cased), the `Content-Disposition` parameters (quoted-strings unquoted, sorted by
   * name - their order carries no meaning; a duplicate stays visible) and the content.
   */
  final case class ReceivedPart(
    dispositions: Int,
    otherHeaders: Seq[String],
    dispositionParams: Seq[(String, String)],
    content: String
  )

  object MultipartInjection {

    // caller-supplied names that try to leave their quoted-string: an extra parameter, extra
    // part headers and (via the blank line) a content prefix
    val DataName = "k\"\r\nY-Injected: 2"
    val FileKey = "f\"; filename=\"evil.sh\r\nZ-Injected: 3"
    val DisplayName = "a\"; name=\"x\r\nX-Injected: 1\r\n\r\nP"
    val DataValue = "data-value"
    val FileContent = "file-content"
    val FileName = "upload.txt"

    // the WHATWG / RFC 7578 4.2 encoding of a Content-Disposition parameter value
    def html5Escaped(value: String): String =
      value.replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A")

    /**
     * The parts the scenario posts (one data part, a file under a display name, a file under
     * its base name), each staying ONE part with one `Content-Disposition` header and its own
     * content - the names HTML5-encoded (the Play, jdk, sttp and zio-http engines).
     */
    val expected: Seq[ReceivedPart] = Seq(
      ReceivedPart(1, Nil, Seq("name" -> html5Escaped(DataName)), DataValue),
      ReceivedPart(
        1,
        Nil,
        Seq("filename" -> html5Escaped(DisplayName), "name" -> "file"),
        FileContent
      ),
      ReceivedPart(
        1,
        Nil,
        Seq("filename" -> FileName, "name" -> html5Escaped(FileKey)),
        FileContent
      )
    )
  }

  /**
   * Posts a multipart body whose data-part name, file key and display file name (see
   * [[MultipartInjection]]) carry quotes and CR/LF, and returns its parts as the server
   * received them.
   */
  def multipartInjection(
    engine: WSClientEngine,
    useInMemoryBody: Boolean
  ): Seq[ReceivedPart] = {
    import MultipartInjection._

    val dir = Files.createTempDirectory("ws-client-multipart")
    val file = dir.resolve(FileName).toFile
    Files.write(file.toPath, FileContent.getBytes("UTF-8"))

    try
      withEchoServer { port =>
        val response = engine.getResponseOrError(
          Await.result(
            engine.execPOSTMultipartRich(
              SiteBinding(s"http://localhost:$port"),
              "upload",
              fileParams = Seq(("file", file, Some(DisplayName)), (FileKey, file, None)),
              bodyParams = Seq(DataName -> Some(DataValue)),
              useInMemoryBody = useInMemoryBody
            ),
            30.seconds
          )
        )
        val contentType = (response.json \ "contentType").as[String]
        val boundary = contentType
          .split(";")
          .map(_.trim)
          .collectFirst {
            case param if param.startsWith("boundary=") =>
              param.stripPrefix("boundary=").stripPrefix("\"").stripSuffix("\"")
          }
          .getOrElse(throw new IllegalStateException(s"No boundary in: $contentType"))

        parseMultipart((response.json \ "body").as[String], boundary)
      }
    finally {
      Files.deleteIfExists(file.toPath)
      Files.deleteIfExists(dir)
    }
  }

  private def parseMultipart(
    body: String,
    boundary: String
  ): Seq[ReceivedPart] =
    body
      .split(java.util.regex.Pattern.quote("--" + boundary), -1)
      .toSeq
      .drop(1) // the (empty) preamble
      .takeWhile(!_.startsWith("--")) // the close delimiter and epilogue
      .map { part =>
        val withoutCrlf = part.stripPrefix("\r\n").stripSuffix("\r\n")
        val headerEnd = withoutCrlf.indexOf("\r\n\r\n")
        val (headerBlock, content) =
          if (headerEnd < 0) (withoutCrlf, "")
          else (withoutCrlf.substring(0, headerEnd), withoutCrlf.substring(headerEnd + 4))
        val headers = headerBlock.split("\r\n").toSeq.filter(_.nonEmpty).map { line =>
          val colon = line.indexOf(':')
          if (colon < 0) (line.toLowerCase, "")
          else (line.substring(0, colon).trim.toLowerCase, line.substring(colon + 1).trim)
        }
        val dispositions = headers.filter(_._1 == "content-disposition")
        ReceivedPart(
          dispositions = dispositions.size,
          otherHeaders = headers
            .map(_._1)
            .filterNot(
              Set("content-disposition", "content-type")
            ),
          dispositionParams = dispositions.headOption
            .map(header => dispositionParams(header._2).sortBy(_._1))
            .getOrElse(Nil),
          content = content
        )
      }

  /**
   * The outcome of calls to a server that sends complete response headers and then stalls:
   * `Left(error message)` or `Right(what was received)`, plus the milliseconds each took.
   */
  final case class StalledBody(
    nonStreamed: Either[String, String],
    nonStreamedMs: Long,
    streamed: Option[Either[String, String]],
    streamedMs: Option[Long]
  )

  /**
   * The stalled-body scenario on an engine built by `newEngine` with `requestTimeout = 1500`
   * and `readTimeout = 1000`: a non-streamed GET whose response promises 100 body bytes and
   * sends 6, and (on engines implementing `WSClientOutputStreamCore`, if `checkStream`) an SSE
   * call that gets one event and then nothing. The server keeps every connection open. Each
   * call is given 15 s - an engine whose deadline stops at the response headers never
   * finishes.
   */
  def stalledBody(
    checkStream: Boolean = true
  )(
    newEngine: TransportSettings => WSClientEngine
  ): StalledBody = {
    val server = new ServerSocket(0)
    val sockets = new java.util.concurrent.ConcurrentLinkedQueue[java.net.Socket]()
    val acceptor = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val socket = server.accept()
            sockets.add(socket)
            val in = new java.io.BufferedReader(
              new java.io.InputStreamReader(socket.getInputStream, "UTF-8")
            )
            val requestLine = Option(in.readLine()).getOrElse("")
            var line = in.readLine()
            while (line != null && line.nonEmpty) line = in.readLine()
            val response =
              if (requestLine.contains("/sse"))
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "f\r\ndata: {\"n\":1}\n\n\r\n"
              else
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"a\":1"
            socket.getOutputStream.write(response.getBytes("UTF-8"))
            socket.getOutputStream.flush()
            // ... and nothing more: the connection stays open until the scenario ends
          }
        catch {
          case _: Throwable => // server closed by the scenario
        }
    })
    acceptor.setDaemon(true)
    acceptor.start()

    val engine = newEngine(
      TransportSettings(Timeouts(requestTimeout = Some(1500), readTimeout = Some(1000)))
    )
    try {
      val site = SiteBinding(s"http://127.0.0.1:${server.getLocalPort}")

      val start = System.nanoTime()
      val nonStreamed =
        Try(Await.result(engine.execGETRich(site, "after-headers"), 15.seconds)) match {
          case Success(rich) => Right(s"HTTP ${rich.status.code}: ${rich.status.message}")
          case Failure(e)    => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
        }
      val nonStreamedMs = (System.nanoTime() - start) / 1000000L

      val streamed = engine match {
        case streaming: WSClientOutputStreamCore if checkStream =>
          val streamStart = System.nanoTime()
          val subscriber = new LatchedSubscriber[JsValue]
          streaming.execJsonStreamPublisher(site, "sse", "GET").subscribe(subscriber)
          val outcome =
            if (!subscriber.awaitDone(15))
              Right(s"no terminal signal, events: ${subscriber.received}")
            else
              subscriber.error match {
                case Some(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
                case None    => Right(s"completed, events: ${subscriber.received}")
              }
          Some((outcome, (System.nanoTime() - streamStart) / 1000000L))
        case _ => None
      }

      StalledBody(nonStreamed, nonStreamedMs, streamed.map(_._1), streamed.map(_._2))
    } finally {
      engine.close()
      server.close()
      sockets.forEach(socket => socket.close())
    }
  }

  /**
   * A real (if minimal) tunnelling proxy: answers `CONNECT host:port` with `200 Connection
   * established` and relays bytes both ways to that target. Passes the count of tunnels it
   * opened to the test.
   */
  def withConnectProxy[T](test: (Int, () => Int) => T): T = {
    val server = new ServerSocket(0)
    val tunnels = new AtomicInteger(0)

    def pump(
      from: java.io.InputStream,
      to: java.io.OutputStream
    ): Thread = {
      val t = new Thread(new Runnable {
        override def run(): Unit =
          try {
            val buffer = new Array[Byte](8192)
            var n = from.read(buffer)
            while (n >= 0) {
              to.write(buffer, 0, n)
              to.flush()
              n = from.read(buffer)
            }
          } catch {
            case _: Throwable => // either side closed
          } finally
            try to.close()
            catch { case _: Throwable => }
      })
      t.setDaemon(true)
      t.start()
      t
    }

    val acceptor = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val client = server.accept()
            val in = client.getInputStream
            // the request head, byte by byte - nothing of the tunnelled stream may be consumed
            val head = new StringBuilder
            while (!head.endsWith("\r\n\r\n")) {
              val b = in.read()
              if (b < 0) throw new java.io.EOFException("client closed before CONNECT")
              head.append(b.toChar)
            }
            val target = head.toString.split(" ")(1)
            val Array(host, port) = target.split(":")
            val upstream = new java.net.Socket(host, port.toInt)
            tunnels.incrementAndGet()
            client.getOutputStream.write(
              "HTTP/1.1 200 Connection established\r\n\r\n".getBytes("UTF-8")
            )
            client.getOutputStream.flush()
            pump(in, upstream.getOutputStream)
            pump(upstream.getInputStream, client.getOutputStream)
          }
        catch {
          case _: Throwable => // server closed by the test
        }
    })
    acceptor.setDaemon(true)
    acceptor.start()

    try test(server.getLocalPort, () => tunnels.get())
    finally server.close()
  }

  /**
   * A complete https call through [[withConnectProxy]] to a TLS test server whose certificate
   * the engine (built by `newEngine` with `proxyURL` set, created and first used under that
   * trust store) trusts: the status received and the number of tunnels the proxy opened.
   */
  def connectTunnel(
    keyStore: TestKeyStore
  )(
    newEngine: TransportSettings => WSClientEngine
  ): (Int, Int) =
    withTlsServer(keyStore, Seq("TLSv1.3", "TLSv1.2"))("/" -> echo) { tlsPort =>
      withConnectProxy {
        (
          proxyPort,
          tunnels
        ) =>
          withDefaultTrustStore(keyStore) {
            val engine = newEngine(TransportSettings(proxyURL = Some(s"127.0.0.1:$proxyPort")))
            try {
              val rich = Await.result(
                engine.execGETRich(SiteBinding(s"https://localhost:$tlsPort"), "ping"),
                30.seconds
              )
              (rich.status.code, tunnels())
            } finally engine.close()
          }
      }
    }

  /**
   * What a caller observed through a forward proxy that answers every CONNECT with a non-200
   * reply carrying a body ([[ProxyConnectReply.ForgedBody]]): whether the proxy saw a CONNECT,
   * and the outcome of a non-streamed GET and (on engines implementing
   * `WSClientOutputStreamCore`) of an SSE call - `Left(error message)` or `Right("HTTP
   * <status>: <body>" / "events: ...")`.
   */
  final case class ProxyConnectReply(
    proxySawConnect: Boolean,
    nonStreamed: Either[String, String],
    streamed: Option[Either[String, String]]
  )

  object ProxyConnectReply {
    // a 202 is in the default acceptable statuses: accepted as the https site's own response,
    // the proxy (or anyone on the plain-HTTP hop to it) authored an "HTTPS" response
    val ForgedBody = "data: {\"id\":\"forged-by-proxy\"}\n\n"
  }

  /**
   * The proxy-CONNECT-reply scenario on an engine built by `newEngine` with `proxyURL` set: an
   * https site (never connected to directly - the proxy is the only server) is called through
   * a loopback proxy that answers CONNECT with `HTTP/1.1 202` and
   * [[ProxyConnectReply.ForgedBody]]. A tunnelling engine must fail both calls: only a 200
   * reply to CONNECT establishes a tunnel.
   */
  def proxyConnectReply(newEngine: TransportSettings => WSClientEngine): ProxyConnectReply = {
    import ProxyConnectReply._

    val server = new ServerSocket(0)
    @volatile var sawConnect = false
    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val socket = server.accept()
            try {
              val in = new java.io.BufferedReader(
                new java.io.InputStreamReader(socket.getInputStream, "UTF-8")
              )
              val firstLine = Option(in.readLine()).getOrElse("")
              if (firstLine.startsWith("CONNECT ")) sawConnect = true
              var line = in.readLine()
              while (line != null && line.nonEmpty) line = in.readLine()

              val body = ForgedBody.getBytes("UTF-8")
              val head =
                s"HTTP/1.1 202 Accepted\r\nContent-Type: text/event-stream\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"
              socket.getOutputStream.write(head.getBytes("UTF-8") ++ body)
              socket.getOutputStream.flush()
            } finally socket.close()
          }
        catch {
          case _: Throwable => // server closed by the scenario
        }
    })
    thread.setDaemon(true)
    thread.start()

    val engine = newEngine(
      TransportSettings(proxyURL = Some(s"127.0.0.1:${server.getLocalPort}"))
    )
    try {
      // a closed port: a tunnelling engine never connects to the site itself
      val site = SiteBinding("https://localhost:1/v1")

      val nonStreamed =
        Try(Await.result(engine.execGETRich(site, "models"), 30.seconds)) match {
          case Success(rich) =>
            Right(s"HTTP ${rich.status.code}: ${rich.response.map(_.string).getOrElse("")}")
          case Failure(e) => Left(String.valueOf(e.getMessage))
        }

      val streamed = engine match {
        case streaming: WSClientOutputStreamCore =>
          val subscriber = new LatchedSubscriber[JsValue]
          streaming
            .execJsonStreamPublisher(site, "chat/completions", "POST")
            .subscribe(subscriber)
          if (!subscriber.awaitDone(30)) throw new TimeoutException("SSE call did not finish")
          Some(
            subscriber.error match {
              case Some(e) => Left(String.valueOf(e.getMessage))
              case None    => Right(s"events: ${subscriber.received.mkString(", ")}")
            }
          )
        case _ => None
      }

      ProxyConnectReply(sawConnect, nonStreamed, streamed)
    } finally {
      engine.close()
      server.close()
    }
  }

  /**
   * The query as the server received it: the endpoint string's own query (raw, as many pairs
   * as the endpoint wrote), then the parameters - each `&`-separated pair split at its first
   * `=`, both sides form-decoded (`+` is a space, as most servers read it; a malformed escape
   * comes back as `<undecodable:...>`).
   */
  final case class ReceivedQuery(
    endpointQuery: String,
    params: Seq[(String, String)]
  )

  object QueryEncoding {

    // a query the endpoint string carries itself (Azure's api-version) - not a parameter
    val EndpointQuery = "api-version=2024-02-01"

    /**
     * Raw values (and keys) holding characters that are reserved in a query or need encoding:
     * a `#` used to start a fragment, so the rest of the query was lost (Pinecone's
     * `fetch(ids)` with `doc#0`); `&` / `=` split a value; `+` reads as a space; a bare `%`;
     * an encoded-looking value that is still a raw value; non-ASCII; a key that needs
     * encoding.
     */
    val Params: Seq[(String, String)] = Seq(
      "ids" -> "doc#0",
      "ids" -> "doc#1",
      "q" -> "a b&c=d",
      "expr" -> "1+1",
      "pct" -> "100%",
      "pre" -> "a%20b",
      "text" -> ("na" + 0xef.toChar + "ve " + 0x65e5.toChar + 0x672c.toChar),
      "odd key&x=" -> "v"
    )

    // a base64-style API key in WsRequestContext.extraParams
    val ExtraParam: (String, String) = "key" -> "k+/="

    val expected: ReceivedQuery = ReceivedQuery(EndpointQuery, Params :+ ExtraParam)
  }

  /**
   * Whether a buffered (non-streamed) GET of a binary body - every byte value, invalid UTF-8
   * included - comes back intact through `Response.bytes`, and the text `Response.string`
   * decodes from a Latin-1 body declared by its Content-Type charset (since 1.2.0).
   */
  def bufferedBytes(engine: io.cequence.wsclient.service.WSClientEngine): (Boolean, String) = {
    val binary: Array[Byte] = (0 until 256).map(_.toByte).toArray ++
      Array[Byte](0xc3.toByte, 0x28, 0xa0.toByte, 0xa1.toByte)
    val latin1 = "caf" + 0xe9.toChar
    def send(
      exchange: HttpExchange,
      bytes: Array[Byte],
      contentType: String
    ): Unit = {
      exchange.getResponseHeaders.add("Content-Type", contentType)
      exchange.sendResponseHeaders(200, bytes.length.toLong)
      val out = exchange.getResponseBody
      out.write(bytes)
      out.close()
    }
    withServer(
      "/binary" -> { (exchange: HttpExchange) =>
        send(exchange, binary, "application/octet-stream")
      },
      "/latin1" -> { (exchange: HttpExchange) =>
        send(exchange, latin1.getBytes("ISO-8859-1"), "text/plain; charset=ISO-8859-1")
      }
    ) { port =>
      val site = SiteBinding(s"http://localhost:$port")
      def get(endPoint: String) =
        engine.getResponseOrError(Await.result(engine.execGETRich(site, endPoint), 30.seconds))
      (get("binary").bytes.toArray.toSeq == binary.toSeq, get("latin1").string)
    }
  }

  /**
   * What a GET with caller-set connection-level headers (`Host`, `Connection` - which some
   * HTTP clients reserve for themselves) did: `Right(the Host header the server received)` or
   * `Left(the failure)`.
   */
  def restrictedHeaders(engine: io.cequence.wsclient.service.WSClientEngine)
    : Either[String, String] =
    withServer("/" -> { (exchange: HttpExchange) =>
      val host = Option(exchange.getRequestHeaders.getFirst("Host")).getOrElse("")
      respond(exchange, 200, Json.obj("host" -> host).toString)
    }) { port =>
      Try(
        Await.result(
          engine.execGETRich(
            SiteBinding(s"http://localhost:$port"),
            "resource",
            extraHeaders = Seq("Host" -> s"localhost:$port", "Connection" -> "keep-alive")
          ),
          30.seconds
        )
      ) match {
        case Success(rich) if rich.status.code == 200 =>
          Right((engine.getResponseOrError(rich).json \ "host").as[String])
        case Success(rich) => Left(s"HTTP ${rich.status.code}")
        case Failure(e)    => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
      }
    }

  /**
   * A large non-JSON 200 body (since 1.2.0): `json` fails with a `CequenceWSException` whose
   * message carries a bounded excerpt - a remote value never enters a message whole - and
   * whose cause is set. Right(message length) or Left(what went wrong).
   */
  def nonJsonBodyError(engine: io.cequence.wsclient.service.WSClientEngine)
    : Either[String, Int] =
    withServer("/" -> { (exchange: HttpExchange) =>
      respond(exchange, 200, "<html>" + ("x" * 10000) + "</html>", "text/html")
    }) { port =>
      Try(
        Await.result(
          engine.execGETRich(SiteBinding(s"http://localhost:$port"), "page"),
          30.seconds
        )
      ) match {
        case Success(rich) =>
          Try(engine.getResponseOrError(rich).json) match {
            case Failure(e: io.cequence.wsclient.domain.CequenceWSException)
                if e.getCause != null =>
              Right(e.getMessage.length)
            case other => Left(s"unexpected: $other")
          }
        case Failure(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
      }
    }

  /**
   * The `AsyncStream` contract of a streaming engine (since 1.2.0) - see
   * [[AsyncStreamContract]]: cold and re-runnable streams, SSE framing, status failures,
   * cancellation, binary-safe downloads, and the wire format (`wireUrl`, `renderJsonBody`).
   */
  def asyncStreamContract(
    engine: io.cequence.wsclient.service.WSClientEngine
      with io.cequence.wsclient.service.WSClientOutputStreamCore
  ): AsyncStreamContract =
    AsyncStreamContract.run(engine)

  /**
   * GETs `items?`[[QueryEncoding.EndpointQuery]] with [[QueryEncoding.Params]] and an extra
   * param from the site's request context, and returns the query as the server received it.
   */
  def queryEncoding(engine: WSClientEngine): ReceivedQuery = {
    import QueryEncoding._

    def decode(value: String) =
      try URLDecoder.decode(value, "UTF-8")
      catch { case _: IllegalArgumentException => s"<undecodable:$value>" }

    withEchoServer { port =>
      val site = SiteBinding(
        s"http://localhost:$port",
        WsRequestContext(extraParams = Seq(ExtraParam))
      )
      val response = engine.getResponseOrError(
        Await.result(
          engine.execGETRich(
            site,
            s"items?$EndpointQuery",
            params = Params.map { case (key, value) => key -> Some(value) }
          ),
          30.seconds
        )
      )

      val pairs = (response.json \ "query").as[String].split("&").toSeq
      val (endpointPairs, paramPairs) = pairs.splitAt(EndpointQuery.split("&").length)

      ReceivedQuery(
        endpointPairs.mkString("&"),
        paramPairs.filter(_.nonEmpty).map { pair =>
          pair.split("=", 2) match {
            case Array(key, value) => decode(key) -> decode(value)
            case Array(key)        => decode(key) -> ""
          }
        }
      )
    }
  }

  /**
   * Sends one header name three times - twice from the site's request context, once as an
   * extra header spelled in another case - and returns the values the server received for it,
   * in order (since 1.2.1). Every field line is split at commas: by RFC 9110, `a, b` on one
   * line is the same as two lines, so an engine may send either. Anthropic sends each beta
   * flag as its own `anthropic-beta` line; up to 1.2.0 zio-http and sttp kept only the last
   * one.
   */
  def repeatedHeaders(engine: WSClientEngine): Seq[String] =
    withServer("/" -> { (exchange: HttpExchange) =>
      val lines = Option(exchange.getRequestHeaders.get("anthropic-beta"))
      val values = lines.toSeq
        .flatMap(list => (0 until list.size).map(list.get))
        .flatMap(_.split(','))
        .map(_.trim)
      respond(exchange, 200, Json.toJson(values).toString)
    }) { port =>
      val site = SiteBinding(
        s"http://localhost:$port",
        WsRequestContext(authHeaders =
          Seq("anthropic-beta" -> "first-2025-01-01", "anthropic-beta" -> "second")
        )
      )
      val rich = Await.result(
        engine.execGETRich(site, "resource", extraHeaders = Seq("Anthropic-Beta" -> "third")),
        30.seconds
      )
      engine.getResponseOrError(rich).json.as[Seq[String]]
    }

  /**
   * The `Content-Type` and `Accept-Encoding` lines the server received for a url-encoded POST
   * whose site sets `Content-Type: text/plain` and whose call sets `Content-Type:
   * application/x-www-form-urlencoded` and `Accept-Encoding: identity` (since 1.2.1).
   * Expected: exactly the per-call values - Content-Type is single-valued, so the last one
   * wins (joined it is malformed), and a caller's header replaces a default the HTTP library
   * sets itself (sttp pre-sets `Accept-Encoding: gzip, deflate`). Every line is split at
   * commas.
   */
  def headerOverrides(engine: WSClientEngine): (Seq[String], Seq[String]) =
    withServer("/" -> { (exchange: HttpExchange) =>
      def values(name: String) =
        Option(exchange.getRequestHeaders.get(name)).toSeq
          .flatMap(list => (0 until list.size).map(list.get))
          .flatMap(_.split(','))
          .map(_.trim)
      exchange.getRequestBody.readAllBytes()
      respond(
        exchange,
        200,
        Json
          .obj(
            "contentTypes" -> values("Content-Type"),
            "acceptEncodings" -> values("Accept-Encoding")
          )
          .toString
      )
    }) { port =>
      val site = SiteBinding(
        s"http://localhost:$port",
        WsRequestContext(authHeaders = Seq("Content-Type" -> "text/plain"))
      )
      val rich = Await.result(
        engine.execPOSTURLEncodedRich(
          site,
          "form",
          bodyParams = Seq("a" -> Some("1")),
          extraHeaders = Seq(
            "Content-Type" -> "application/x-www-form-urlencoded",
            "Accept-Encoding" -> "identity"
          )
        ),
        30.seconds
      )
      val json = engine.getResponseOrError(rich).json
      ((json \ "contentTypes").as[Seq[String]], (json \ "acceptEncodings").as[Seq[String]])
    }

  /** A port nothing listens on (it was free a moment ago). */
  def closedPort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  /**
   * What is wrong with the failures of a request to a port nothing listens on and of one to an
   * unresolvable host (since 1.2.1) - empty when both messages say what happened and the
   * second is a `CequenceWSUnknownHostException`. java.net.http throws both without a message,
   * which up to 1.2.0 the jdk engine rendered as "null". The refused connection's TYPE is not
   * uniform: the Play, pekko-http and zio-http engines fail with their client's own exception
   * (a `ConnectException` or a wrapper of it), jdk and sttp with a `CequenceWSException`.
   */
  def connectionFailures(engine: WSClientEngine): Seq[String] = {
    val closedPort = TestServers.closedPort()

    def problem(
      url: String,
      expected: Class[_ <: Throwable]
    ): Option[String] =
      Try(Await.result(engine.execGETRich(SiteBinding(url), "resource"), 30.seconds)) match {
        case Failure(e)
            if expected
              .isInstance(e) && e.getMessage != null && !e.getMessage.contains("null") =>
          None
        case Failure(e)    => Some(s"$url: ${e.getClass.getName}: ${e.getMessage}")
        case Success(rich) => Some(s"$url: HTTP ${rich.status.code}")
      }

    Seq(
      problem(s"http://localhost:$closedPort", classOf[Exception]),
      problem(
        "http://unresolvable.invalid",
        classOf[io.cequence.wsclient.domain.CequenceWSUnknownHostException]
      )
    ).flatten
  }

  /**
   * The head of the `CONNECT` request an engine sends to an HTTP proxy for an https site whose
   * requests carry credentials (`Authorization: Bearer connect-secret-token`, `X-Api-Key:
   * connect-secret-key`) - they are for the site, inside the tunnel: the proxy (and whoever
   * reads the plaintext hop to it) must never see them. The proxy refuses the tunnel (502).
   */
  def connectRequestHead(newEngine: TransportSettings => WSClientEngine): String = {
    val server = new ServerSocket(0)
    val head = new AtomicReference[String]("")
    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val socket = server.accept()
            try {
              val in = new java.io.BufferedReader(
                new java.io.InputStreamReader(socket.getInputStream, "ISO-8859-1")
              )
              val lines = Iterator
                .continually(in.readLine())
                .takeWhile(line => line != null && line.nonEmpty)
                .toList
              if (lines.headOption.exists(_.startsWith("CONNECT ")))
                head.compareAndSet("", lines.mkString("\n"))
              socket.getOutputStream.write(
                "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                  .getBytes("UTF-8")
              )
              socket.getOutputStream.flush()
            } finally socket.close()
          }
        catch {
          case _: java.io.IOException => // server closed by the scenario
        }
    })
    thread.setDaemon(true)
    thread.start()

    val engine = newEngine(
      TransportSettings(proxyURL = Some(s"127.0.0.1:${server.getLocalPort}"))
    )
    try {
      val site = SiteBinding(
        "https://localhost:1/v1",
        WsRequestContext(authHeaders =
          Seq(
            "Authorization" -> "Bearer connect-secret-token",
            "X-Api-Key" -> "connect-secret-key"
          )
        )
      )
      Try(Await.result(engine.execGETRich(site, "models"), 30.seconds))
      head.get
    } finally {
      engine.close()
      server.close()
    }
  }

  /**
   * What reaches the wire when a caller-supplied value carries a line break - an endpoint, an
   * endpoint parameter (often an id from user input), a query parameter, a header value or a
   * header name, each followed by `X-Injected: ...`: the problems, empty when no request put
   * the injected text on a line of its own (a request may fail instead, or go out with the
   * line break encoded). A line break that reached the wire raw would let a value add headers
   * or a second request (request smuggling).
   */
  def lineBreakInjection(engine: WSClientEngine): Seq[String] = {
    val server = new ServerSocket(0)
    val received = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            val socket = server.accept()
            try {
              // everything the client sends: the wait for its first bytes is long (a cold
              // engine's first request), then a quiet moment ends the capture - an injected
              // second request is caught too
              socket.setSoTimeout(30000)
              val in = socket.getInputStream
              val bytes = new java.io.ByteArrayOutputStream()
              val buffer = new Array[Byte](8192)
              try {
                var read = in.read(buffer)
                while (read >= 0) {
                  bytes.write(buffer, 0, read)
                  socket.setSoTimeout(300)
                  read = in.read(buffer)
                }
              } catch { case _: java.net.SocketTimeoutException => () }
              received.add(new String(bytes.toByteArray, "ISO-8859-1"))
              socket.getOutputStream.write(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                  .getBytes("UTF-8")
              )
              socket.getOutputStream.flush()
            } finally socket.close()
          }
        catch {
          case _: java.io.IOException => // server closed by the scenario
        }
    })
    thread.setDaemon(true)
    thread.start()

    try {
      val site = SiteBinding(s"http://localhost:${server.getLocalPort}")
      def injected(tag: String) = s"x\r\nX-Injected: $tag\r\nX-Other: y"
      val vectors: Seq[(String, () => Future[RichResponse])] = Seq(
        "endpoint" -> (() => engine.execGETRich(site, injected("endpoint"))),
        "endpoint-param" -> (() =>
          engine.execGETRich(site, "items", endPointParam = Some(injected("endpoint-param")))
        ),
        "second-request" -> (() =>
          engine.execGETRich(
            site,
            "items HTTP/1.1\r\nHost: h\r\n\r\nGET /smuggled HTTP/1.1\r\nX-Injected: second-request"
          )
        ),
        "query-value" -> (() =>
          engine.execGETRich(site, "items", params = Seq("q" -> Some(injected("query-value"))))
        ),
        "query-key" -> (() =>
          engine.execGETRich(site, "items", params = Seq(injected("query-key") -> Some("v")))
        ),
        "header-value" -> (() =>
          engine
            .execGETRich(site, "items", extraHeaders = Seq("X-A" -> injected("header-value")))
        ),
        "header-name" -> (() =>
          engine.execGETRich(
            site,
            "items",
            extraHeaders = Seq("X-A: a\r\nX-Injected" -> "header-name")
          )
        ),
        "body-less POST endpoint" -> (() =>
          engine.execPOSTRich(site, injected("post-endpoint"))
        )
      )

      // what the requests of `send` put on the wire, and whether a line starts with the
      // injected header's name - a header of its own (or a smuggled request's)
      def wireOf(send: () => Future[RichResponse]): (Try[RichResponse], String, Boolean) = {
        received.clear()
        // a throw out of the call counts as a refusal too
        val outcome = Try(Await.result(send(), 30.seconds))
        Thread.sleep(50)
        val wire = received.toArray(Array.empty[String]).mkString("\n---\n")
        (outcome, wire, "(?im)^x-injected\\s*:".r.findFirstIn(wire).isDefined)
      }

      // the control: a header sent on purpose must be detected, or the check sees nothing
      val (_, controlWire, controlSeen) = wireOf(() =>
        engine.execGETRich(site, "items", extraHeaders = Seq("X-Injected" -> "control"))
      )
      val control =
        if (controlSeen) Nil
        else
          Seq(
            s"control: a real X-Injected header was not detected in: ${controlWire.take(200)}"
          )

      control ++ vectors.flatMap { case (name, send) =>
        val (outcome, wire, onOwnLine) = wireOf(send)
        // a request that went through must have been seen: an empty capture proves nothing
        val unseen = outcome.isSuccess && wire.trim.isEmpty
        if (onOwnLine)
          Some(
            s"$name: the injected header reached the wire on its own line " +
              s"(${outcome.fold(e => s"failed: ${e.getClass.getSimpleName}", r => s"HTTP ${r.status.code}")}): " +
              wire.take(300).replace("\r", "\\r").replace("\n", "\\n")
          )
        else if (unseen)
          Some(s"$name: the request succeeded, but the server captured nothing of it")
        else None
      }
    } finally server.close()
  }

  /**
   * The engine's calls (`execXRichCall`, since 1.3.0) against its Rich methods, method by
   * method: the same request reaches the server (method, query, content type, body - multipart
   * boundaries aside) and the same response, status handling or kind of failure comes back.
   * Building the calls sends nothing; each run sends one request. The differences - empty when
   * the twins agree.
   */
  def callTwins(engine: WSClientEngine): Seq[String] = {
    implicit val ec: ExecutionContext = ExecutionContext.global
    val requests = new AtomicInteger()
    val file = File.createTempFile("ws-client-call-", ".txt")
    file.deleteOnExit()
    Files.write(file.toPath, "file content".getBytes("UTF-8"))
    // the failing requests of a twin go to two different hosts / ports: a pool (pekko-http's)
    // backs off a host after a failed connect, which would delay the second request
    val (closedPort1, closedPort2) = (closedPort(), closedPort())

    withServer(
      "/echo" -> { (exchange: HttpExchange) =>
        requests.incrementAndGet()
        echo(exchange)
      },
      "/missing" -> { (exchange: HttpExchange) =>
        requests.incrementAndGet()
        respond(exchange, 404, """{"error":"not here"}""")
      }
    ) { port =>
      val site = SiteBinding(s"http://localhost:$port")
      val params = Seq("q" -> Some("a b&c"))
      val jsonParams = Seq("name" -> Some(Json.toJson("value")))
      val formParams = Seq("field" -> Some("x y"))
      val files = Seq(("file", file, Some("upload.txt")))
      val body = Json.obj("k" -> "v")
      val (refused1, refused2) =
        (
          SiteBinding(s"http://localhost:$closedPort1"),
          SiteBinding(s"http://localhost:$closedPort2")
        )
      val (unknownHost1, unknownHost2) =
        (
          SiteBinding("http://unresolvable-1.invalid"),
          SiteBinding("http://unresolvable-2.invalid")
        )

      type Twin = (String, () => Future[RichResponse], AsyncCall[RichResponse])
      // the calls are built first, all of them: nothing may be sent before they run
      val twins: Seq[Twin] = Seq(
        (
          "GET",
          () => engine.execGETRich(site, "echo", params = params),
          engine.execGETRichCall(site, "echo", params = params)
        ),
        (
          "POST",
          () => engine.execPOSTRich(site, "echo", params = params, bodyParams = jsonParams),
          engine.execPOSTRichCall(site, "echo", params = params, bodyParams = jsonParams)
        ),
        (
          "POST body",
          () => engine.execPOSTBodyRich(site, "echo", body = body),
          engine.execPOSTBodyRichCall(site, "echo", body = body)
        ),
        (
          "POST multipart",
          () =>
            engine.execPOSTMultipartRich(
              site,
              "echo",
              fileParams = files,
              bodyParams = formParams
            ),
          engine.execPOSTMultipartRichCall(
            site,
            "echo",
            fileParams = files,
            bodyParams = formParams
          )
        ),
        (
          "POST URL-encoded",
          () => engine.execPOSTURLEncodedRich(site, "echo", bodyParams = formParams),
          engine.execPOSTURLEncodedRichCall(site, "echo", bodyParams = formParams)
        ),
        (
          "POST file",
          () => engine.execPOSTFileRich(site, "echo", file = file),
          engine.execPOSTFileRichCall(site, "echo", file = file)
        ),
        (
          "DELETE",
          () => engine.execDELETERich(site, "echo", params = params),
          engine.execDELETERichCall(site, "echo", params = params)
        ),
        (
          "PATCH",
          () => engine.execPATCHRich(site, "echo", bodyParams = jsonParams),
          engine.execPATCHRichCall(site, "echo", bodyParams = jsonParams)
        ),
        (
          "PUT",
          () => engine.execPUTRich(site, "echo", bodyParams = jsonParams),
          engine.execPUTRichCall(site, "echo", bodyParams = jsonParams)
        ),
        (
          "PUT body",
          () => engine.execPUTBodyRich(site, "echo", body = body),
          engine.execPUTBodyRichCall(site, "echo", body = body)
        ),
        (
          "PUT multipart",
          () =>
            engine
              .execPUTMultipartRich(site, "echo", fileParams = files, bodyParams = formParams),
          engine.execPUTMultipartRichCall(
            site,
            "echo",
            fileParams = files,
            bodyParams = formParams
          )
        ),
        (
          "PUT file",
          () => engine.execPUTFileRich(site, "echo", file = file),
          engine.execPUTFileRichCall(site, "echo", file = file)
        ),
        (
          "GET 404",
          () => engine.execGETRich(site, "missing"),
          engine.execGETRichCall(site, "missing")
        ),
        (
          "GET 404 acceptable",
          () => engine.execGETRich(site, "missing", acceptableStatusCodes = Seq(404)),
          engine.execGETRichCall(site, "missing", acceptableStatusCodes = Seq(404))
        ),
        (
          "refused",
          () => engine.execGETRich(refused1, "x"),
          engine.execGETRichCall(refused2, "x")
        ),
        (
          "unknown host",
          () => engine.execGETRich(unknownHost1, "x"),
          engine.execGETRichCall(unknownHost2, "x")
        )
      )
      val sentWhileBuilding = requests.get()

      val boundary = "boundary=([A-Za-z0-9'()+_,./:=?-]+)".r
      def outcome(future: => Future[RichResponse]): String =
        Try(Await.result(future, 30.seconds)) match {
          case Success(rich) =>
            val text =
              s"${rich.status.code} ${rich.status.message} ${rich.response.map(_.string)}"
            boundary.findAllMatchIn(text).map(_.group(1)).foldLeft(text)(_.replace(_, "B"))
          // a failure's class only: its message quotes the resolver's / the OS's own words,
          // which differ from one lookup to the next ("<host>: Name or service not known" /
          // "<host>")
          case Failure(e) => e.getClass.getName
        }

      val built =
        if (sentWhileBuilding == 0) Nil
        else Seq(s"building the calls sent $sentWhileBuilding requests")

      built ++ twins.flatMap { case (name, rich, call) =>
        val before = requests.get()
        val expected = outcome(rich())
        val afterRich = requests.get()
        val actual = outcome(call.toFuture)
        val sentByCall = requests.get() - afterRich
        val sentByRich = afterRich - before
        val response =
          if (expected == actual) Nil
          else Seq(s"$name: the call gave [$actual], the Rich method [$expected]")
        val sent =
          if (sentByCall == sentByRich) Nil
          else Seq(s"$name: the call sent $sentByCall requests, the Rich method $sentByRich")
        response ++ sent
      }
    }
  }

  /**
   * What goes wrong when a thread whose context class loader cannot see ws-client - and one
   * without a context class loader - creates the engine `engineId` by discovery and sends a
   * GET with it (since 1.2.2): empty when both work. sbt's in-process `run` leaves its own
   * loader on the pool threads of `ExecutionContext.global`: up to 1.2.1 discovery found no
   * engine there, and the Akka / Pekko engines could not create their actor system either.
   */
  def foreignContextClassLoader(engineId: String): Seq[String] =
    withServer("/" -> { (exchange: HttpExchange) => respond(exchange, 200, "\"pong\"") }) {
      port =>
        // a null parent: the loader sees the JDK's classes only
        val foreign = new URLClassLoader(Array.empty[URL], null)
        Seq("a foreign" -> foreign, "no" -> null).flatMap { case (label, contextClassLoader) =>
          val body = onThread(contextClassLoader) {
            val engine = WSClientEngineRegistry(TransportSettings(), Some(engineId))
            try {
              val site = SiteBinding(s"http://localhost:$port")
              val rich = Await.result(engine.execGETRich(site, "ping"), 30.seconds)
              engine.getResponseOrError(rich).string
            } finally engine.close()
          }
          body match {
            case Success("\"pong\"") => None
            case Success(other)      => Some(s"$label context class loader: body $other")
            case Failure(e) =>
              Some(s"$label context class loader: ${e.getClass.getName}: ${e.getMessage}")
          }
        }
    }

  // runs `body` on a new thread with the given context class loader; a Throwable that escapes
  // `Try` (a LinkageError) is reported through the thread's uncaught-exception handler
  private def onThread[T](contextClassLoader: ClassLoader)(body: => T): Try[T] = {
    val result = new AtomicReference[Try[T]](
      Failure(new TimeoutException("the thread did not finish within 60 s"))
    )
    val thread = new Thread(
      new Runnable { override def run(): Unit = result.set(Try(body)) },
      "ws-client-context-class-loader-test"
    )
    thread.setContextClassLoader(contextClassLoader)
    thread.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler {
      override def uncaughtException(
        t: Thread,
        e: Throwable
      ): Unit = result.set(Failure(e))
    })
    thread.setDaemon(true)
    thread.start()
    thread.join(60000)
    result.get
  }

  // `form-data; key=token; key="quoted \" string"` -> the (key, value) pairs
  private def dispositionParams(value: String): Seq[(String, String)] = {
    val params = Seq.newBuilder[(String, String)]
    var i = value.indexOf(';')
    while (i >= 0 && i < value.length) {
      i += 1
      while (i < value.length && value.charAt(i) == ' ') i += 1
      val eq = value.indexOf('=', i)
      if (eq < 0) i = -1
      else {
        val key = value.substring(i, eq).trim.toLowerCase
        val result = new StringBuilder
        i = eq + 1
        if (i < value.length && value.charAt(i) == '"') {
          i += 1
          while (i < value.length && value.charAt(i) != '"') {
            if (value.charAt(i) == '\\' && i + 1 < value.length) i += 1
            result += value.charAt(i)
            i += 1
          }
          i += 1 // the closing quote
        } else
          while (i < value.length && value.charAt(i) != ';') {
            result += value.charAt(i)
            i += 1
          }
        params += key -> result.toString.trim
        i = value.indexOf(';', i)
      }
    }
    params.result()
  }
}
