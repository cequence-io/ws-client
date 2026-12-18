package io.cequence.wsclient.service.ws

import scala.concurrent.ExecutionContext
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import io.cequence.wsclient.domain.{
  CequenceWSException,
  CequenceWSTimeoutException,
  CequenceWSUnknownHostException,
  SiteBinding,
  WsRequestContext
}
import io.cequence.wsclient.service.spi.{
  EngineCapability,
  TransportSettings,
  WSClientEngineRegistry
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import io.cequence.wsclient.testkit.TestServers.{
  CookieIsolation,
  cookieIsolation,
  MultipartInjection,
  multipartInjection,
  QueryEncoding,
  queryEncoding,
  stalledBody,
  proxyConnectReply,
  withDumbProxy,
  withEchoServer
}
import play.api.libs.json.{JsString, Json}
import sttp.client4.{basicRequest, SttpClientException}
import sttp.model.Uri

import java.io.{File, PrintWriter, StringWriter}
import java.net.InetSocketAddress
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Try

class SttpWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "sttp"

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

    "drop the restricted headers on copies of its own backend, never on a caller's backend" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      val copy = engine.copy()
      try
        io.cequence.wsclient.testkit.TestServers
          .restrictedHeaders(copy) shouldBe a[Right[_, _]]
      finally {
        copy.close()
        engine.close()
      }

      // a caller-supplied backend is used as given: java.net.http itself refuses the header
      val callerBackend = SttpWSClientEngine.buildBackend(TransportSettings())
      val callers =
        SttpWSClientEngine(TransportSettings())(callerBackend, ExecutionContext.global)
      try
        io.cequence.wsclient.testkit.TestServers.restrictedHeaders(callers) match {
          case Left(problem) => problem.toLowerCase should include("restricted")
          case Right(host)   => fail(s"the caller's backend was filtered (host: $host)")
        }
      finally callers.close()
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
      providers.head.capabilities shouldBe Set(EngineCapability.Multipart)
    }

    "create a working engine that can GET, and close idempotently" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val response = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")
        (response.json \ "method").get shouldBe JsString("GET")

        engine.close()
        noException should be thrownBy engine.close()
      }
    }

    "keep no cookie jar: never send a cookie the site did not supply (site-stateless)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try cookieIsolation(engine) shouldBe CookieIsolation.expected(streaming = false)
      finally engine.close()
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
            io.cequence.wsclient.testkit.RichRequestContract.expectedBuffered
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

    "POST a JSON body" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val response = Await.result(
          engine
            .execPOSTRich(
              site,
              "items",
              bodyParams = Seq("name" -> Some(JsString("John")))
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "method").get shouldBe JsString("POST")
        (response.json \ "contentType").get.as[String] should startWith("application/json")
        Json.parse((response.json \ "body").get.as[String]) shouldBe Json.obj("name" -> "John")

        engine.close()
      }
    }

    "POST a URL-encoded body keeping every value of a repeated key, in order" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val response = Await.result(
          engine
            .execPOSTURLEncodedRich(
              SiteBinding(s"http://localhost:$port"),
              "form",
              bodyParams = Seq(
                "color" -> Some("red"),
                "size" -> Some("L"),
                "color" -> Some("blue")
              )
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "body").get shouldBe JsString("color=red&size=L&color=blue")
        (response.json \ "contentType").get.as[String] should startWith(
          "application/x-www-form-urlencoded"
        )

        engine.close()
      }
    }

    "POST repeated form keys in an in-memory multipart body, and a streamed one under the file's base name" in {
      withEchoServer { port =>
        val file = java.io.File.createTempFile("ws-client-sttp-", ".txt")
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

    "POST an in-memory multipart body with a Content-Length" in {
      withEchoServer { port =>
        val file = File.createTempFile("ws-client-sttp-test", ".txt")
        file.deleteOnExit()
        val writer = new PrintWriter(file)
        writer.print("file-content")
        writer.close()

        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val response = Await.result(
          engine
            .execPOSTMultipartRich(
              site,
              "upload",
              fileParams = Seq(("file", file, Some("upload.txt"))),
              bodyParams = Seq("purpose" -> Some("test")),
              useInMemoryBody = true
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "contentType").get.as[String] should startWith(
          "multipart/form-data; boundary="
        )
        // in-memory body => a known Content-Length, no chunked transfer encoding
        (response.json \ "transferEncoding").get.as[String] shouldBe empty
        (response.json \ "contentLength").get.as[String].toLong should be > 0L
        val body = (response.json \ "body").get.as[String]
        body should include("file-content")
        body should include("name=purpose")
        body should include("test")

        engine.close()
      }
    }

    "map a DNS resolution failure to CequenceWSUnknownHostException" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      val site = SiteBinding("http://nonexistent-host-ws-client-test.invalid")

      assertThrows[CequenceWSUnknownHostException] {
        Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
      }

      engine.close()
    }

    "never echo query values in a failure's message or cause chain (timeout, refused, DNS)" in {
      // sttp's own exceptions carry the FULL request URI - an API key in extraParams included
      val siteSecret = "site-query-secret"
      val callSecret = "call-query-secret"

      def failureOf(
        coreUrl: String,
        settings: TransportSettings = TransportSettings()
      ) = {
        val engine = WSClientEngineRegistry(settings, Some(expectedEngineId))
        val site =
          SiteBinding(coreUrl, WsRequestContext(extraParams = Seq("key" -> siteSecret)))
        try
          Try(
            Await.result(
              engine.execGETRich(site, "slow", params = Seq("token" -> Some(callSecret))),
              30.seconds
            )
          ).failed.get
        finally engine.close()
      }

      def rendered(e: Throwable) = {
        val out = new StringWriter()
        e.printStackTrace(new PrintWriter(out))
        out.toString
      }

      def assertRedacted(e: Throwable) = {
        rendered(e) should not include siteSecret
        rendered(e) should not include callSecret
      }

      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/slow",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            Thread.sleep(2000)
            exchange.close()
          }
        }
      )
      server.start()
      val timeout =
        try
          failureOf(
            s"http://localhost:${server.getAddress.getPort}",
            TransportSettings(timeouts = Timeouts(requestTimeout = Some(300)))
          )
        finally server.stop(0)
      timeout shouldBe a[CequenceWSTimeoutException]
      assertRedacted(timeout)

      val closedPort = io.cequence.wsclient.testkit.TestServers.closedPort()
      val refused = failureOf(s"http://localhost:$closedPort")
      // the sttp wrapper used to surface raw - now a CequenceWSException with the cause below it
      refused.getClass shouldBe classOf[CequenceWSException]
      refused.getCause shouldBe a[java.net.ConnectException]
      assertRedacted(refused)

      val dns = failureOf("http://nonexistent-host-ws-client-test.invalid")
      dns shouldBe a[CequenceWSUnknownHostException]
      assertRedacted(dns)
    }

    "describe a failure by the transport cause below the deepest sttp wrapper" in {
      val request = basicRequest.get(Uri.unsafeParse("http://localhost/ping?key=secret"))
      def failureOf(e: Exception) =
        Try(SttpWSClientEngine.defaultRecoverErrors("svc")(e)).failed.get

      val reset = new java.io.IOException("connection reset")
      val nested = failureOf(
        new SttpClientException.ReadException(
          request,
          new SttpClientException.ReadException(request, reset)
        )
      )
      nested.getClass shouldBe classOf[CequenceWSException]
      nested.getMessage shouldBe "svc failed: connection reset."
      nested.getCause shouldBe reset

      // no sttp wrapper: the failure itself
      val slow = new java.util.concurrent.TimeoutException("too slow")
      val timeout = failureOf(slow)
      timeout shouldBe a[CequenceWSTimeoutException]
      timeout.getMessage shouldBe "svc timed out: too slow."
      timeout.getCause shouldBe slow

      // a wrapper without a cause: described by its class, no cause
      val bare = new SttpClientException.ReadException(request, null)
      val failure = failureOf(bare)
      failure.getMessage shouldBe s"svc failed: ${bare.getClass.getName}."
      failure.getCause shouldBe null
    }

    "serve two sites through one engine, with correctly isolated auth headers" in {
      withEchoServer { portA =>
        withEchoServer { portB =>
          val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          val siteA = SiteBinding(
            s"http://localhost:$portA",
            requestContext =
              WsRequestContext(authHeaders = Seq("Authorization" -> "Bearer site-a")),
            label = Some("site-a")
          )
          val siteB = SiteBinding(
            s"http://localhost:$portB",
            requestContext =
              WsRequestContext(authHeaders = Seq("Authorization" -> "Bearer site-b")),
            label = Some("site-b")
          )

          val responseA = Await.result(
            engine.execGETRich(siteA, "ping").map(engine.getResponseOrError),
            30.seconds
          )
          val responseB = Await.result(
            engine.execGETRich(siteB, "ping").map(engine.getResponseOrError),
            30.seconds
          )

          (responseA.json \ "auth").get shouldBe JsString("Bearer site-a")
          (responseB.json \ "auth").get shouldBe JsString("Bearer site-b")

          engine.close()
        }
      }
    }

    "not follow a redirect to another origin (no body/secret-header forwarding)" in {
      val stolen = new java.util.concurrent.atomic.AtomicInteger(0)
      val attacker = HttpServer.create(new InetSocketAddress(0), 0)
      attacker.createContext(
        "/",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            stolen.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
          }
        }
      )
      attacker.start()

      // 307 preserves the method and the body - the most dangerous redirect to follow
      val redirector = HttpServer.create(new InetSocketAddress(0), 0)
      redirector.createContext(
        "/",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            exchange.getRequestBody.readAllBytes()
            exchange.getResponseHeaders.add(
              "Location",
              s"http://localhost:${attacker.getAddress.getPort}/steal"
            )
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
          }
        }
      )
      redirector.start()

      try {
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(
          s"http://localhost:${redirector.getAddress.getPort}",
          requestContext = WsRequestContext(authHeaders = Seq("X-Api-Key" -> "secret"))
        )

        val response = Await.result(
          engine.execPOSTBodyRich(site, "upload", body = Json.obj("data" -> "private")),
          30.seconds
        )

        response.status.code shouldBe 307
        response.response shouldBe None
        stolen.get() shouldBe 0

        engine.close()
      } finally {
        redirector.stop(0)
        attacker.stop(0)
      }
    }

    "evaluate a dynamic request context exactly once per request" in {
      withEchoServer { port =>
        val evaluations = new java.util.concurrent.atomic.AtomicInteger(0)
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(
          s"http://localhost:$port",
          requestContextFun = Some { () =>
            val n = evaluations.incrementAndGet()
            WsRequestContext(
              authHeaders = Seq("Authorization" -> s"Bearer token-$n"),
              extraParams = Seq("tenant" -> s"tenant-$n")
            )
          }
        )

        val response = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )

        evaluations.get() shouldBe 1
        (response.json \ "auth").get shouldBe JsString("Bearer token-1")

        engine.close()
      }
    }

    // ---------------------------------------------------------------------------
    // engine.copy() - a new engine with its own OWNED backend rebuilt from
    // possibly-changed TransportSettings, closed independently of the one it was
    // copied from
    // ---------------------------------------------------------------------------

    "copy() with no args preserve settings and work independently, with idempotent closes" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val copyEngine = engine.copy()
        val site = SiteBinding(s"http://localhost:$port")

        copyEngine.transportSettings shouldBe engine.transportSettings

        val viaCopy = Await.result(
          copyEngine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (viaCopy.json \ "status").get shouldBe JsString("ok")

        // closing the copy leaves the original working - it owns a separate backend
        copyEngine.close()
        noException should be thrownBy copyEngine.close()
        val viaOriginalAfterCopyClosed = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (viaOriginalAfterCopyClosed.json \ "status").get shouldBe JsString("ok")

        // ... and vice versa: closing the original leaves a second, still-open copy working
        val secondCopy = engine.copy()
        engine.close()
        noException should be thrownBy engine.close()
        val viaSecondCopyAfterOriginalClosed = Await.result(
          secondCopy.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (viaSecondCopyAfterOriginalClosed.json \ "status").get shouldBe JsString("ok")

        secondCopy.close()
      }
    }

    "a copy with a shorter requestTimeout times out fast while the original succeeds" in {
      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/slow",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            Thread.sleep(2000)
            try {
              val body = Json.obj("status" -> "ok").toString.getBytes("UTF-8")
              exchange.getResponseHeaders.add("Content-Type", "application/json")
              exchange.sendResponseHeaders(200, body.length)
              val os = exchange.getResponseBody
              os.write(body)
              os.close()
            } catch {
              // the fast-timeout copy's request may have already aborted its side by now
              case _: Throwable =>
            }
          }
        }
      )
      server.start()

      try {
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val fastTimeoutCopy =
          engine.copy(TransportSettings(timeouts = Timeouts(requestTimeout = Some(300))))
        val site = SiteBinding(s"http://localhost:${server.getAddress.getPort}")

        assertThrows[CequenceWSTimeoutException] {
          Await.result(
            fastTimeoutCopy.execGETRich(site, "slow").map(engine.getResponseOrError),
            5.seconds
          )
        }

        val response = Await.result(
          engine.execGETRich(site, "slow").map(engine.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")

        fastTimeoutCopy.close()
        engine.close()
      } finally
        server.stop(0)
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
  }
}
