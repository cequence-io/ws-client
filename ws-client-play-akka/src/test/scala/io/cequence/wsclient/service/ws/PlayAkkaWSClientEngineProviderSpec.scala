package io.cequence.wsclient.service.ws

import akka.actor.ActorSystem
import akka.stream.Materializer
import com.sun.net.httpserver.HttpExchange
import io.cequence.wsclient.domain.{
  CequenceWSException,
  CequenceWSTimeoutException,
  SiteBinding,
  WsRequestContext
}
import io.cequence.wsclient.service.WSClientEngine
import io.cequence.wsclient.service.spi.{
  EngineCapability,
  TransportSettings,
  WSClientEngineRegistry
}
import io.cequence.wsclient.testkit.UnbuildableRequestContract
import io.cequence.wsclient.testkit.TestServers.{
  CookieIsolation,
  cookieIsolation,
  MultipartInjection,
  multipartInjection,
  QueryEncoding,
  queryEncoding,
  stalledBody,
  proxyConnectReply,
  connectTunnel,
  negotiatedProtocol,
  respond,
  selfSignedKeyStore,
  tlsAttempt,
  tlsProtocol,
  withDefaultTrustStore,
  withDumbProxy,
  withEchoServer,
  withServer,
  withSystemProperties,
  withTlsServer,
  withTrustingEngine
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsString, Json}
import play.shaded.ahc.io.netty.handler.codec.compression.DecompressionException
import play.shaded.ahc.org.asynchttpclient.config.AsyncHttpClientConfigHelper

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

class PlayAkkaWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "play-akka"

  private val ping: HttpExchange => Unit = respond(_, 200, """{"status":"ok"}""")

  private val slowPing: HttpExchange => Unit = exchange => {
    Thread.sleep(1000)
    respond(exchange, 200, """{"status":"ok"}""")
  }

  private lazy val keyStore = selfSignedKeyStore()

  private val AhcEnabledProtocolsKey = "play.shaded.ahc.org.asynchttpclient.enabledProtocols"

  private val AhcFollowRedirectKey = "play.shaded.ahc.org.asynchttpclient.followRedirect"

  private val AhcMaxDecompressedResponseSizeKey =
    "play.shaded.ahc.org.asynchttpclient.maxDecompressedResponseSize"

  // the shaded AHC caches its properties: reload after every change (and after the restore)
  private def withAhcProperty[T](
    key: String,
    value: Option[String]
  )(
    body: => T
  ): T =
    withSystemProperties(
      Seq(key -> value),
      AsyncHttpClientConfigHelper.reloadProperties()
    )(body)

  private def withAhcEnabledProtocols[T](value: Option[String])(body: => T): T =
    withAhcProperty(AhcEnabledProtocolsKey, value)(body)

  s"$expectedEngineId provider" should {

    "negotiate the post-quantum hybrid key exchange (X25519MLKEM768) where the JDK has it" in {
      import io.cequence.wsclient.testkit.TestServers.{
        keyExchangeProbe,
        tlsSupportsGroup,
        X25519MLKEM768
      }
      assume(
        tlsSupportsGroup(X25519MLKEM768),
        s"this JDK's TLS has no $X25519MLKEM768"
      )
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try keyExchangeProbe(engine).verdict shouldBe Right(())
      finally engine.close()
    }

    "send (or, on java.net.http, drop) caller-set Host / Connection headers - never fail" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.TestServers
          .restrictedHeaders(engine) shouldBe a[Right[_, _]]
      finally engine.close()
    }

    "bound a non-JSON body in the json error message, keeping the cause" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.TestServers.nonJsonBodyError(engine) match {
          case Right(messageLength) => messageLength should be < 1000
          case Left(problem)        => fail(problem)
        }
      finally engine.close()
    }

    "keep a buffered response's raw bytes (Response.bytes)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try {
        val (intact, latin1) = io.cequence.wsclient.testkit.TestServers.bufferedBytes(engine)
        intact shouldBe true
        info(s"Latin-1 text decoded as: $latin1")
      } finally engine.close()
    }

    "be discovered via ServiceLoader with the expected id and capabilities" in {
      val providers = WSClientEngineRegistry.providers

      providers.map(_.engineId) shouldBe Seq(expectedEngineId)

      val provider = providers.head
      provider.capabilities should contain allOf (
        EngineCapability.InputStreaming,
        EngineCapability.Multipart
      )
    }

    "create a working engine that can GET, and close idempotently" in {
      withServer("/ping" -> ping) { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:${port}")

        val response = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")

        engine.close()
        noException should be thrownBy engine.close()
      }
    }

    "keep no cookie jar: never send a cookie the site did not supply (site-stateless)" in {
      // the shaded AHC builder's default is ONE engine-wide cookie jar (Play's own
      // AhcConfigBuilder disables it) - it replayed a cookie one SiteBinding received on every
      // other SiteBinding's requests
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try {
        cookieIsolation(engine) shouldBe CookieIsolation.expected(streaming = false)

        // a copy builds its own client - from the same configuration
        val copy = engine.copy()
        try cookieIsolation(copy) shouldBe CookieIsolation.expected(streaming = false)
        finally copy.close()
      } finally engine.close()
    }

    "keep caller-supplied multipart names inside their Content-Disposition parameter" in {
      // a quote or CR/LF in a display file name, file key or data-part name used to add
      // parameters, part headers and a content prefix to the part
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        Seq(false, true).foreach { useInMemoryBody =>
          withClue(s"useInMemoryBody = $useInMemoryBody: ") {
            multipartInjection(engine, useInMemoryBody) shouldBe MultipartInjection.expected
          }
        }
      finally engine.close()
    }

    "percent-encode query param keys and values (raw values in, decoded as sent)" in {
      // the Play engines put them into the URL verbatim up to 1.1.4: a '#' cut the query off
      // (Pinecone's fetch(ids) with "doc#0" came back empty), '&' / '=' split a value, '+'
      // read as a space
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try queryEncoding(engine) shouldBe QueryEncoding.expected
      finally engine.close()
    }

    "send every value of a repeated header name" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.TestServers.repeatedHeaders(engine) shouldBe
          Seq("first-2025-01-01", "second", "third")
      finally engine.close()
    }

    "let a per-call Content-Type and Accept-Encoding override, not join" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.TestServers.headerOverrides(engine) shouldBe
          (Seq("application/x-www-form-urlencoded") -> Seq("identity"))
      finally engine.close()
    }

    "describe a refused connection and an unresolvable host" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try io.cequence.wsclient.testkit.TestServers.connectionFailures(engine) shouldBe empty
      finally engine.close()
    }

    "never put a caller-supplied line break on the wire (no header or request injection)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try io.cequence.wsclient.testkit.TestServers.lineBreakInjection(engine) shouldBe empty
      finally engine.close()
    }

    "keep the site's credentials out of the CONNECT request to a proxy" in {
      val head = io.cequence.wsclient.testkit.TestServers.connectRequestHead(settings =>
        WSClientEngineRegistry(settings, Some(expectedEngineId))
      )
      head should startWith("CONNECT ")
      head should not include "connect-secret-token"
      head should not include "connect-secret-key"
    }

    "give the same responses, status handling and failures through its calls (AsyncCall)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try io.cequence.wsclient.testkit.TestServers.callTwins(engine) shouldBe empty
      finally engine.close()
    }

    "honor the rich-request contract (any method and body)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.RichRequestContract
          .run(engine)
          .mismatches(
            // Play WS's client (AHC) adds a charset to a text/* Content-Type that has none - on
            // every request; the body is UTF-8 then
            io.cequence.wsclient.testkit.RichRequestContract.expectedBuffered.map {
              case ("PUT caller type", _) =>
                "PUT caller type" -> "PUT text/csv; charset=UTF-8 a,b\n1,2"
              case line => line
            }
          ) shouldBe empty
      finally engine.close()
    }

    "be discovered and work on a thread whose context class loader cannot see ws-client" in {
      io.cequence.wsclient.testkit.TestServers
        .foreignContextClassLoader(expectedEngineId) shouldBe empty
    }

    "fail a call whose response stalls after the headers within the request / read timeout" in {
      // up to 1.1.4 the jdk and sttp engines hung forever: java.net.http's HttpRequest.timeout
      // stops at the response headers
      val result =
        stalledBody()(settings => WSClientEngineRegistry(settings, Some(expectedEngineId)))

      result.nonStreamed shouldBe a[Left[_, _]]
      result.nonStreamedMs should be < 6000L
      result.streamed.foreach(_ shouldBe a[Left[_, _]])
      result.streamedMs.foreach(_ should be < 6000L)
    }

    "fail a proxy's non-200 reply to CONNECT instead of taking it as the https site's response" in {
      // up to 1.1.4 the Play engines took a forged 202 - and its body - from the proxy as the
      // https site's own response (only a 200 establishes a tunnel)
      val result =
        proxyConnectReply(settings => WSClientEngineRegistry(settings, Some(expectedEngineId)))

      result.proxySawConnect shouldBe true
      result.nonStreamed shouldBe a[Left[_, _]]
      result.streamed.foreach(_ shouldBe a[Left[_, _]])
    }

    "still tunnel an https call through a proxy that answers CONNECT with 200" in {
      // the CONNECT reply guard passes a 200: the TLS handshake follows through the tunnel
      connectTunnel(selfSignedKeyStore())(settings =>
        WSClientEngineRegistry(settings, Some(expectedEngineId))
      ) shouldBe ((200, 1))
    }

    "never follow a redirect - not even with the shaded AHC's followRedirect property set" in {
      // the AHC builder's default comes from that JVM-wide property; following re-sent bodies
      // and custom secret headers (X-Api-Key; on AHC < 2.14.5 Authorization and Cookie too) to
      // whatever origin the Location named
      val stolen = new AtomicInteger(0)
      val steal: HttpExchange => Unit = { exchange =>
        stolen.incrementAndGet()
        respond(exchange, 200, "{}")
      }
      withServer("/" -> steal) { otherPort =>
        // 307 preserves the method and the body - the most dangerous redirect to follow
        val redirect: HttpExchange => Unit = { exchange =>
          exchange.getRequestBody.readAllBytes()
          exchange.getResponseHeaders.add("Location", s"http://localhost:$otherPort/steal")
          exchange.sendResponseHeaders(307, -1)
          exchange.close()
        }
        withServer("/" -> redirect) { port =>
          val site = SiteBinding(
            s"http://localhost:$port",
            WsRequestContext(authHeaders = Seq("X-Api-Key" -> "secret"))
          )
          Seq(None, Some("true")).foreach { followRedirect =>
            withAhcProperty(AhcFollowRedirectKey, followRedirect) {
              val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
              try {
                val response = Await.result(
                  engine
                    .execPOSTBodyRich(site, "upload", body = Json.obj("data" -> "private")),
                  30.seconds
                )
                withClue(s"followRedirect property = $followRedirect: ") {
                  response.status.code shouldBe 307
                  response.response shouldBe None
                  stolen.get() shouldBe 0
                }
              } finally engine.close()
            }
          }
        }
      }
    }

    "fail a response whose decompressed body exceeds the shaded AHC's limit" in {
      // AHC < 2.16.1 inflated gzip / deflate bodies without any limit - ~500 KB on the wire
      // exhausted a 768 MB heap (CVE-2026-85721)
      def gzip(bytes: Array[Byte]): Array[Byte] = {
        val out = new ByteArrayOutputStream()
        val gzipOut = new GZIPOutputStream(out)
        gzipOut.write(bytes)
        gzipOut.close()
        out.toByteArray
      }
      def serve(
        body: Array[Byte],
        gzipped: Boolean
      ): HttpExchange => Unit = {
        val bytes = if (gzipped) gzip(body) else body
        exchange => {
          if (gzipped) exchange.getResponseHeaders.add("Content-Encoding", "gzip")
          exchange.getResponseHeaders.add("Content-Type", "text/plain")
          exchange.sendResponseHeaders(200, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
          exchange.close()
        }
      }
      val mebibyte = 1024 * 1024

      withServer(
        "/bomb" -> serve(new Array[Byte](4 * mebibyte), gzipped = true),
        "/compressed" -> serve(Array.fill(mebibyte / 2)('x'.toByte), gzipped = true),
        "/plain" -> serve(Array.fill(2 * mebibyte)('x'.toByte), gzipped = false)
      ) { port =>
        val site = SiteBinding(s"http://localhost:$port")
        def withEngine[T](maxDecompressedSize: Option[Int])(test: WSClientEngine => T): T =
          withAhcProperty(
            AhcMaxDecompressedResponseSizeKey,
            maxDecompressedSize.map(_.toString)
          ) {
            val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
            try test(engine)
            finally engine.close()
          }
        def bodyLength(
          engine: WSClientEngine,
          endPoint: String
        ) =
          Await
            .result(engine.execGETRich(site, endPoint), 30.seconds)
            .response
            .map(_.string.length)

        withEngine(Some(mebibyte)) { engine =>
          val failure = the[DecompressionException] thrownBy bodyLength(engine, "bomb")
          failure.getMessage should startWith(
            s"Decompressed response body exceeds the maximum of $mebibyte bytes"
          )
          // within the limit a compressed body is decompressed; an uncompressed one never counts
          bodyLength(engine, "compressed") shouldBe Some(mebibyte / 2)
          bodyLength(engine, "plain") shouldBe Some(2 * mebibyte)
        }
        // the default limit: 256 MiB
        withEngine(None)(bodyLength(_, "bomb")) shouldBe Some(4 * mebibyte)
        // 0 or less: no limit, as in AHC 2.16.1
        Seq(0, -1).foreach { noLimit =>
          withEngine(Some(noLimit))(bodyLength(_, "bomb")) shouldBe Some(4 * mebibyte)
        }
      }
    }

    "create its client without initializing the JVM default SSLContext" in {
      // a client on SSLContext.getDefault (java.net.http, HttpsURLConnection - the jdk / sttp
      // engines) must still pick up a trust store configured AFTER this engine's first request:
      // the engine reads the JDK's protocol list from a throwaway context, never getDefault
      withServer("/ping" -> ping) { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        try
          Await.result(
            engine
              .execGETRich(SiteBinding(s"http://localhost:$port"), "ping")
              .map(engine.getResponseOrError),
            30.seconds
          )
        finally
          engine.close()
      }

      withTlsServer(keyStore, Seq("TLSv1.3", "TLSv1.2"))("/" -> tlsProtocol) { port =>
        withDefaultTrustStore(keyStore) {
          val response = HttpClient
            .newHttpClient()
            .send(
              HttpRequest.newBuilder(URI.create(s"https://localhost:$port/tls")).build(),
              HttpResponse.BodyHandlers.ofString()
            )
          response.statusCode shouldBe 200
        }
      }
    }

    "speak TLS 1.3 (TLS-1.3-only hosts) and TLS 1.2, preferring 1.3" in {
      withTrustingEngine(keyStore, expectedEngineId) { engine =>
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.3")) shouldBe "TLSv1.3"
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.2")) shouldBe "TLSv1.2"
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.3", "TLSv1.2")) shouldBe "TLSv1.3"
      }
    }

    "leave an explicitly configured AHC enabledProtocols list in force" in {
      // the no-code way to pin the protocols (also what enables TLS 1.3 on ws-client <= 1.1.1)
      withAhcEnabledProtocols(Some("TLSv1.2")) {
        withTrustingEngine(keyStore, expectedEngineId) { engine =>
          negotiatedProtocol(engine, keyStore, Seq("TLSv1.3", "TLSv1.2")) shouldBe "TLSv1.2"
        }
      }
    }

    "offer the JDK's default TLS client protocols unless AHC's enabledProtocols is configured" in {
      val jdkClientProtocols = SSLContext.getDefault.getDefaultSSLParameters.getProtocols.toSeq

      // AHC's shipped default is replaced (a changed shipped default would show up here)
      withAhcEnabledProtocols(None) {
        PlayWSClientEngine.tlsProtocols.map(_.toSeq) shouldBe Some(jdkClientProtocols)
      }
      // an explicit list stays in force: an empty one too (it means "Netty's defaults"), and
      // one that merely repeats AHC's shipped default
      Seq("TLSv1.2", "", "TLSv1.2, TLSv1.1, TLSv1").foreach { configured =>
        withAhcEnabledProtocols(Some(configured)) {
          PlayWSClientEngine.tlsProtocols shouldBe None
        }
      }
    }

    "treat an enabledProtocols key in the custom ahc.properties as configured, whatever its value" in {
      // the shaded AHC reads that resource relative to its config package - the lookup the
      // engine uses too, proven by finding AHC's own shipped defaults there
      PlayWSClientEngine
        .ahcConfigResource("ahc-default.properties")
        .map(_.getProperty(AhcEnabledProtocolsKey).replace(" ", "")) shouldBe
        Some("TLSv1.2,TLSv1.1,TLSv1")
      PlayWSClientEngine.customAhcProperties shouldBe None // none on this test classpath

      def properties(entries: (String, String)*) = {
        val result = new java.util.Properties
        entries.foreach { case (key, value) => result.setProperty(key, value) }
        result
      }

      withAhcEnabledProtocols(None) {
        // the key set to exactly the shipped list is still an explicit choice
        PlayWSClientEngine.tlsProtocols(
          Some(properties(AhcEnabledProtocolsKey -> "TLSv1.2,TLSv1.1,TLSv1"))
        ) shouldBe None
        // an unrelated ahc.properties is not
        PlayWSClientEngine
          .tlsProtocols(
            Some(properties("play.shaded.ahc.org.asynchttpclient.maxConnections" -> "5"))
          )
          .isDefined shouldBe true
      }
    }

    "reject a server certificate the JVM does not trust" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try {
        val attempt = tlsAttempt(engine, keyStore, Seq("TLSv1.3", "TLSv1.2"))
        attempt.result match {
          case Left(failure) => failure should not be a[CequenceWSTimeoutException]
          case Right(protocol) =>
            fail(s"accepted an untrusted certificate (negotiated $protocol)")
        }
        attempt.served shouldBe 0
        // the client rejected the certificate the server presented - not a server-side failure
        attempt.certificatePicks should be > 0
      } finally
        engine.close()
    }

    "reject a trusted certificate that does not name the host" in {
      // a certificate for localhost only (no IP SAN): fine via localhost, rejected via 127.0.0.1
      val localhostOnly = selfSignedKeyStore(Seq("dns:localhost"))

      withTrustingEngine(localhostOnly, expectedEngineId) { engine =>
        negotiatedProtocol(engine, localhostOnly, Seq("TLSv1.3")) shouldBe "TLSv1.3"

        val attempt =
          tlsAttempt(engine, localhostOnly, Seq("TLSv1.3", "TLSv1.2"), host = "127.0.0.1")
        attempt.result match {
          case Left(failure) => failure should not be a[CequenceWSTimeoutException]
          case Right(protocol) =>
            fail(s"accepted a certificate that does not name the host (negotiated $protocol)")
        }
        attempt.served shouldBe 0
        // the client rejected the certificate the server presented - not a server-side failure
        attempt.certificatePicks should be > 0
      }
    }

    "POST repeated form keys in an in-memory multipart body, and a streamed one under the file's base name" in {
      withEchoServer { port =>
        val file = java.io.File.createTempFile("ws-client-play-", ".txt")
        file.deleteOnExit()
        val writer = new java.io.PrintWriter(file)
        writer.print("file-content")
        writer.close()

        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")
        def post(useInMemoryBody: Boolean) =
          (Await
            .result(
              engine
                .execPOSTMultipartRich(
                  site,
                  "upload",
                  fileParams = Seq(("file", file, None)),
                  bodyParams = Seq("tag" -> Some("first"), "tag" -> Some("second")),
                  useInMemoryBody = useInMemoryBody
                )
                .map(engine.getResponseOrError),
              30.seconds
            )
            .json \ "body").as[String]

        Seq(true, false).foreach { inMemory =>
          val body = post(inMemory)
          withClue(s"useInMemoryBody = $inMemory: ") {
            """name="?tag"?\r\n""".r.findAllMatchIn(body).size shouldBe 2
            body should include("first")
            body should include("second")
            body should include(s"""filename="${file.getName}"""")
            body should not include file.getParent
          }
        }

        engine.close()
      }
    }

    "POST every value of a repeated URL-encoded form key" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val body = (Await
          .result(
            engine
              .execPOSTURLEncodedRich(
                SiteBinding(s"http://localhost:$port"),
                "form",
                bodyParams =
                  Seq("color" -> Some("red"), "size" -> Some("L"), "color" -> Some("blue"))
              )
              .map(engine.getResponseOrError),
            30.seconds
          )
          .json \ "body").as[String]

        // grouped by key (first-occurrence order), every value kept
        body shouldBe "color=red&color=blue&size=L"

        engine.close()
      }
    }

    "merge query params with a query already embedded in the endpoint" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val response = Await.result(
          engine
            .execGETRich(
              site,
              "ping?api-version=2024-02-01&prefix=a%2Fb%20c%2Bd",
              params = Seq("tag" -> Some("value"))
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        // the endpoint's own (caller-encoded) query goes out as written - never encoded again
        // as the params are: a SigV4-signed query must match the signed one byte for byte
        (response.json \ "query").get.as[String] shouldBe
          "api-version=2024-02-01&prefix=a%2Fb%20c%2Bd&tag=value"

        engine.close()
      }
    }

    "re-evaluate a dynamic request context on every request" in {
      withEchoServer { port =>
        // simulates a token refresh happening between two requests
        @volatile var token = "t1"
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(
          s"http://localhost:$port",
          requestContextFun = Some(() =>
            WsRequestContext(authHeaders = Seq("Authorization" -> s"Bearer $token"))
          )
        )

        val first = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        token = "t2"
        val second = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )

        (first.json \ "auth").get shouldBe JsString("Bearer t1")
        (second.json \ "auth").get shouldBe JsString("Bearer t2")

        engine.close()
      }
    }

    "route requests through the proxy from TransportSettings.proxyURL" in {
      withDumbProxy {
        (
          proxyPort,
          requestLine
        ) =>
          val engine = WSClientEngineRegistry(
            TransportSettings(proxyURL = Some(s"localhost:$proxyPort")),
            Some(expectedEngineId)
          )
          // never resolved or connected to - the proxy answers instead
          val site = SiteBinding(coreUrl = "http://target.example.com:8080")

          val response = Await.result(
            engine.execGETRich(site, "ping").map(engine.getResponseOrError),
            30.seconds
          )
          (response.json \ "status").get shouldBe JsString("proxied")
          requestLine() should startWith("GET http://target.example.com:8080/ping")

          engine.close()
      }
    }

    "serve two independent sites (auth, servers) from one engine" in {
      withEchoServer { portA =>
        withEchoServer { portB =>
          val system = ActorSystem("play-akka-engine-sharing-spec")
          implicit val materializer: Materializer = Materializer(system)
          implicit val ec: ExecutionContext = system.dispatcher

          val engine = new PlayWSClientEngine()
          try {
            val siteA = SiteBinding(
              coreUrl = s"http://localhost:$portA",
              requestContext =
                WsRequestContext(authHeaders = Seq("Authorization" -> "Bearer A"))
            )
            val siteB = SiteBinding(
              coreUrl = s"http://localhost:$portB",
              requestContext =
                WsRequestContext(authHeaders = Seq("Authorization" -> "Bearer B"))
            )

            val responseA = Await.result(
              engine.execGETRich(siteA, "ping").map(engine.getResponseOrError),
              30.seconds
            )
            val responseB = Await.result(
              engine.execGETRich(siteB, "ping").map(engine.getResponseOrError),
              30.seconds
            )

            (responseA.json \ "auth").get shouldBe JsString("Bearer A")
            (responseB.json \ "auth").get shouldBe JsString("Bearer B")
          } finally {
            engine.close()
            system.terminate()
            ()
          }
        }
      }
    }

    "run its owned actor system on daemon threads (leaked engines must not block JVM exit)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try {
        val systemThreads = Thread.getAllStackTraces.keySet.toArray
          .map(_.asInstanceOf[Thread])
          .filter(_.getName.startsWith(s"ws-client-$expectedEngineId"))
        systemThreads should not be empty
        all(systemThreads.map(_.isDaemon).toSeq) shouldBe true
      } finally
        engine.close()
    }

    "fail a request it cannot build with that failure itself, the URL never in it" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try UnbuildableRequestContract.problems(engine) shouldBe empty
      finally engine.close()
    }

    "refuse to create a client after close() (close/first-use ordering)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      val site = SiteBinding("http://localhost:59999") // never contacted
      engine.close()

      // a first use AFTER close must fail fast instead of creating a client
      // nothing would ever close
      val thrown = intercept[Throwable] {
        Await.result(engine.execGETRich(site, "ping"), 10.seconds)
      }
      // the IllegalStateException may surface directly or wrapped by the engine's recovery
      def chain(t: Throwable): Seq[Throwable] =
        Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(5).toSeq
      assert(
        chain(thrown).exists(_.isInstanceOf[IllegalStateException]) ||
          thrown.getMessage.contains("already closed"),
        s"expected fail-fast after close, got: $thrown"
      )
    }

    "terminate its owned actor system on close (provider path)" in {
      val engine = new PlayAkkaWSClientEngineProvider()
        .newEngine(TransportSettings())
        .asInstanceOf[PlayWSClientEngine]
      val system = engine.materializer.system

      engine.close()

      Await.result(system.whenTerminated, 10.seconds)
    }

    "copy() with reuseExecContext=true (default) shares this engine's actor system" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

        val copy = engine.copy()

        copy.materializer.system should be theSameInstanceAs engine.materializer.system

        val response = Await.result(
          copy.execGETRich(site, "ping").map(copy.getResponseOrError),
          30.seconds
        )
        (response.json \ "query").get shouldBe JsString("")

        // the copy does NOT own the shared system - close() is a deliberate no-op, leaving
        // both the system and the original engine fully functional
        copy.close()
        noException should be thrownBy copy.close()
        noException should be thrownBy Await.result(
          engine.execGETRich(site, "ping"),
          30.seconds
        )

        val system = engine.materializer.system
        engine.close()
        Await.result(system.whenTerminated, 10.seconds)
      }
    }

    "copy(transportSettings) honors the new settings independent of the original" in {
      withServer("/ping" -> slowPing) { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSClientEngine]
        val site = SiteBinding(s"http://localhost:${port}")

        val tightTimeoutCopy = engine.copy(
          transportSettings = TransportSettings(Timeouts(requestTimeout = Some(300)))
        )

        a[CequenceWSTimeoutException] should be thrownBy Await.result(
          tightTimeoutCopy.execGETRich(site, "ping").map(tightTimeoutCopy.getResponseOrError),
          10.seconds
        )

        // the original engine's (much longer) default timeout tolerates the same 1 s delay
        val response = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")

        tightTimeoutCopy.close()
        engine.close()
      }
    }

    "copy(reuseExecContext = false) creates an independent, daemonic actor system" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

        val independentCopy = engine.copy(reuseExecContext = false)

        independentCopy.materializer.system should not be theSameInstanceAs(
          engine.materializer.system
        )

        val isDaemon = Await.result(
          Future(Thread.currentThread().isDaemon)(independentCopy.ec),
          10.seconds
        )
        isDaemon shouldBe true

        val response = Await.result(
          independentCopy.execGETRich(site, "ping").map(independentCopy.getResponseOrError),
          30.seconds
        )
        (response.json \ "query").get shouldBe JsString("")

        // closing the copy terminates ONLY its own (newly-created) system
        independentCopy.close()
        Await.result(independentCopy.materializer.system.whenTerminated, 10.seconds)

        noException should be thrownBy Await.result(
          engine.execGETRich(site, "ping"),
          30.seconds
        )

        engine.close()
      }
    }

    "copy(reuseExecContext = false) on a caller-supplied (apply-created) engine throws" in {
      val testSystem = ActorSystem("play-akka-engine-spec-copy-throws")
      try {
        val engine = PlayWSClientEngine()(Materializer(testSystem), testSystem.dispatcher)

        a[CequenceWSException] should be thrownBy engine.copy(reuseExecContext = false)

        engine.close()
      } finally {
        testSystem.terminate()
        ()
      }
    }
  }
}
