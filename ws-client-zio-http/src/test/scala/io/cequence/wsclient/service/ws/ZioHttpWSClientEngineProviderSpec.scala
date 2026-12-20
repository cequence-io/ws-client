package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain.{
  CequenceWSException,
  CequenceWSHttpStatusException,
  CequenceWSTimeoutException,
  CequenceWSUnknownHostException,
  SimpleRichResponse,
  SiteBinding,
  StatusData,
  WsRequestContext
}
import io.cequence.wsclient.service.spi.{
  EngineCapability,
  TransportSettings,
  WSClientEngineRegistry
}
import io.cequence.wsclient.testkit.{
  AsyncStreamContract,
  LatchedSubscriber,
  RichRequestContract
}
import io.cequence.wsclient.testkit.TestServers.{
  asyncStreamContract,
  CookieIsolation,
  cookieIsolation,
  MultipartInjection,
  multipartInjection,
  QueryEncoding,
  queryEncoding,
  stalledBody,
  proxyConnectReply,
  negotiatedProtocol,
  respond,
  selfSignedKeyStore,
  sse,
  tlsAttempt,
  tlsProtocol,
  withTlsServer,
  withDumbProxy,
  withEchoServer,
  withServer,
  withTrustingEngine
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsDefined, JsString, JsValue, Json}

import java.io.{File, PrintWriter}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Try
import scala.jdk.CollectionConverters._

class ZioHttpWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "zio-http"

  private def newEngine(settings: TransportSettings = TransportSettings()) =
    WSClientEngineRegistry(settings, Some(expectedEngineId))

  private lazy val keyStore = selfSignedKeyStore()

  private def runZio[A](stream: zio.stream.ZStream[Any, Throwable, A]): Seq[A] =
    zio.Unsafe.unsafe { implicit unsafe =>
      Await.result(zio.Runtime.default.unsafe.runToFuture(stream.runCollect), 30.seconds)
    }

  private def runZioEither[A](
    stream: zio.stream.ZStream[Any, Throwable, A]
  ): Either[Throwable, Seq[A]] =
    zio.Unsafe.unsafe { implicit unsafe =>
      Await.result(
        zio.Runtime.default.unsafe.runToFuture(stream.runCollect.either),
        30.seconds
      )
    }

  private def get(
    engine: io.cequence.wsclient.service.WSClientEngine,
    site: SiteBinding,
    endPoint: String = "ping",
    params: Seq[(String, Option[Any])] = Nil
  ) =
    Await.result(engine.execGETRich(site, endPoint, params = params), 30.seconds)

  private def tempFile(content: String): File = {
    val file = File.createTempFile("ws-client-zio-", ".txt")
    file.deleteOnExit()
    val writer = new PrintWriter(file)
    try writer.write(content)
    finally writer.close()
    file
  }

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
      providers.head.capabilities shouldBe Set(
        EngineCapability.Multipart,
        EngineCapability.OutputStreaming
      )
      // below every akka/pekko engine (play-akka = 10): the flavored StreamedEngineRegistry
      // cannot use a Flow-only streaming engine and must never auto-select it over theirs
      providers.head.priority should be < 10
    }

    "create a working engine that can GET, and close idempotently" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response =
          engine.getResponseOrError(get(engine, SiteBinding(s"http://localhost:$port")))

        (response.json \ "status").get shouldBe JsString("ok")
        (response.json \ "method").get shouldBe JsString("GET")

        engine.close()
        noException should be thrownBy engine.close()
      }
    }

    "keep no cookie jar: never send a cookie the site did not supply (site-stateless)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try cookieIsolation(engine) shouldBe CookieIsolation.expected(streaming = true)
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

    "be discovered and work on a thread whose context class loader cannot see ws-client" in {
      io.cequence.wsclient.testkit.TestServers
        .foreignContextClassLoader(expectedEngineId) shouldBe empty
    }

    "honor the AsyncStream contract (cold, framing, cancel, downloads, wire format)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      // zio-http re-renders the URL: the endpoint string's own query is re-encoded (pre-existing)
      // - wireUrl reports that rendering. The streams are native ZIO leaves (since 1.2.0): a
      // neutral run bridges each once (a ZIO consumer none - see the native-stream test)
      try
        asyncStreamContract(engine) shouldBe AsyncStreamContract.expected.copy(
          endpointQueryVerbatim = false,
          neutralBridges = 2,
          downloadPlan = "native(zio) -> mapError"
        )
      finally engine.close()
    }

    "honor the rich-request contract (any method and body, status and headers first)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try
        RichRequestContract
          .run(engine)
          .mismatches(RichRequestContract.expectedStreaming) shouldBe empty
      finally engine.close()
    }

    "serve a streamed response with its head natively to ZIO" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      val arrived = new java.util.concurrent.CountDownLatch(1)
      val releaseHead = new java.util.concurrent.CountDownLatch(1)
      val aborted = new java.util.concurrent.atomic.AtomicBoolean(false)
      val finished = new java.util.concurrent.CountDownLatch(1)

      try
        withServer(
          "/mcp" -> { exchange =>
            val request = new String(exchange.getRequestBody.readAllBytes(), "UTF-8")
            exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
            exchange.getResponseHeaders.add("Mcp-Session-Id", "abc")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.getResponseBody
            out.write(s"data: $request\n\n".getBytes("UTF-8"))
            out.close()
          },
          "/late" -> { exchange =>
            exchange.getRequestBody.readAllBytes()
            arrived.countDown()
            try {
              releaseHead.await(15, java.util.concurrent.TimeUnit.SECONDS)
              exchange.sendResponseHeaders(200, 0)
              val out = exchange.getResponseBody
              val deadline = System.nanoTime() + 6000000000L
              while (System.nanoTime() < deadline) {
                out.write(":\n\n".getBytes("UTF-8"))
                out.flush()
                Thread.sleep(10)
              }
            } catch {
              case _: java.io.IOException => aborted.set(true)
            } finally {
              Try(exchange.close())
              finished.countDown()
            }
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")

          val mcpExchange: zio.Task[(Option[String], String, String)] = for {
            response <- engine
              .execStreamRichCall(
                site,
                endPoint = "mcp",
                method = "POST",
                body = io.cequence.wsclient.domain.RequestBody.jsonText("{\"id\":1}")
              )
              .toZIO
            // the engine's own stream: no bridge
            plan = response.body.get.describe
            bytes <- response.body.get.toZByteStream.runCollect
          } yield (response.header("mcp-session-id"), plan, new String(bytes.toArray, "UTF-8"))

          val (session, plan, body) = zio.Unsafe.unsafe { implicit unsafe =>
            Await.result(zio.Runtime.default.unsafe.runToFuture(mcpExchange), 30.seconds)
          }
          session shouldBe Some("abc")
          plan should startWith("native(zio)")
          body shouldBe "data: {\"id\":1}\n\n"

          // interrupting the fiber once the server has the request aborts it
          val interruptBeforeHead = for {
            fiber <- engine
              .execStreamRichCall(site, endPoint = "late", method = "GET")
              .toZIO
              .fork
            _ <- zio.ZIO.attemptBlocking(
              arrived.await(15, java.util.concurrent.TimeUnit.SECONDS)
            )
            exit <- fiber.interrupt
            _ <- zio.ZIO.succeed(releaseHead.countDown())
          } yield exit
          val exit = zio.Unsafe.unsafe { implicit unsafe =>
            Await.result(
              zio.Runtime.default.unsafe.runToFuture(interruptBeforeHead),
              30.seconds
            )
          }
          exit.isInterrupted shouldBe true
          finished.await(15, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          aborted.get() shouldBe true
        }
      finally engine.close()
    }

    "preserve partial error body text when a non-acceptable stream stalls or resets" in {
      import io.cequence.wsclient.stream.ZioInterop._
      val engine = WSClientEngineRegistry.outputStreamed(
        TransportSettings(
          timeouts = Timeouts(requestTimeout = Some(500), readTimeout = Some(500))
        ),
        Some(expectedEngineId)
      )
      try {
        // 1) Stalled error body: keep bytes received before errorBodyReadTimeout
        withServer("/stall503" -> { exchange =>
          exchange.getRequestBody.readAllBytes()
          try {
            exchange.getResponseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(503, 0)
            val out = exchange.getResponseBody
            out.write("partial-stall".getBytes("UTF-8"))
            out.flush()
            Thread.sleep(2000)
            out.close()
          } catch {
            case _: java.io.IOException => ()
          } finally Try(exchange.close())
        }) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val resp = zio.Unsafe.unsafe { implicit unsafe =>
            Await.result(
              zio.Runtime.default.unsafe.runToFuture(
                engine.execStreamRichCall(site, endPoint = "stall503", method = "GET").toZIO
              ),
              30.seconds
            )
          }
          resp.status.code shouldBe 503
          resp.status.message shouldBe "partial-stall"
        }

        // 2) Truncated/reset chunked error body: keep bytes received before premature EOF
        val server = new java.net.ServerSocket(0)
        val serverThread = new Thread(
          new Runnable {
            override def run(): Unit =
              try {
                val socket = server.accept()
                try {
                  val in = socket.getInputStream
                  val buf = new Array[Byte](4096)
                  in.read(buf)
                  val out = socket.getOutputStream
                  val header =
                    "HTTP/1.1 503 Service Unavailable\r\nTransfer-Encoding: chunked\r\nContent-Type: text/plain\r\n\r\n"
                  val chunk = "partial-reset"
                  val chunkFrame = s"${Integer.toHexString(chunk.length)}\r\n$chunk\r\n"
                  out.write(header.getBytes("UTF-8"))
                  out.flush()
                  Thread.sleep(50)
                  out.write(chunkFrame.getBytes("UTF-8"))
                  out.flush()
                  Thread.sleep(100)
                  // abruptly reset without the terminating 0-length chunk
                  socket.setSoLinger(true, 0)
                } finally Try(socket.close())
              } catch {
                case _: Throwable => ()
              }
          },
          "zio-http-reset-server"
        )
        serverThread.setDaemon(true)
        serverThread.start()
        try {
          val site = SiteBinding(s"http://127.0.0.1:${server.getLocalPort}")
          val resp = zio.Unsafe.unsafe { implicit unsafe =>
            Await.result(
              zio.Runtime.default.unsafe.runToFuture(
                engine.execStreamRichCall(site, endPoint = "reset503", method = "GET").toZIO
              ),
              30.seconds
            )
          }
          resp.status.code shouldBe 503
          resp.status.message shouldBe "partial-reset"
        } finally Try(server.close())
      } finally engine.close()
    }

    "close non-acceptable execStreamRichCall responses natively on ZIO without using engine.ec" in {
      import io.cequence.wsclient.stream.ZioInterop._
      val ecTasks = new java.util.concurrent.atomic.AtomicInteger(0)
      val countingEc = new scala.concurrent.ExecutionContext {
        override def execute(runnable: Runnable): Unit = {
          ecTasks.incrementAndGet()
          ec.execute(runnable)
        }
        override def reportFailure(cause: Throwable): Unit = ec.reportFailure(cause)
      }
      val engine = ZioHttpWSClientEngine.owned(TransportSettings())(countingEc)
      try
        withServer("/unavailable" -> { exchange =>
          exchange.getRequestBody.readAllBytes()
          respond(exchange, 503, """{"error":"overloaded"}""")
        }) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val (task, bridges) = io.cequence.wsclient.stream.CallDiagnostics.counted(
            engine.execStreamRichCall(site, endPoint = "unavailable", method = "GET").toZIO
          )
          val response = zio.Unsafe.unsafe { implicit unsafe =>
            Await.result(zio.Runtime.default.unsafe.runToFuture(task), 30.seconds)
          }
          response.status.code shouldBe 503
          response.status.message shouldBe """{"error":"overloaded"}"""
          response.body shouldBe None
          bridges.get shouldBe 0
          ecTasks.get shouldBe 0
        }
      finally engine.close()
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

    "own only daemon threads (a leaked engine must not block JVM exit)" in {
      withEchoServer { port =>
        // only the thread families this engine can create - suites of other modules run
        // concurrently in the same JVM (e.g. their JDK test servers' "HTTP-Dispatcher")
        def engineThread(t: Thread) = {
          val name = t.getName
          name.startsWith("ws-client-zio-http") || name.contains("IoEventLoopGroup") ||
          name.startsWith("zio-")
        }

        val before = Thread.getAllStackTraces.keySet.asScala.toSet
        val engine = newEngine()
        get(engine, SiteBinding(s"http://localhost:$port"))

        val created =
          Thread.getAllStackTraces.keySet.asScala.toSet.diff(before).filter(engineThread)

        engine.close()
        // the daemon driver is in use (no silent fallback to zio-http's stock driver)...
        created.map(_.getName).exists(_.startsWith("ws-client-zio-http")) shouldBe true
        // ...and nothing the engine started can hold the JVM
        created.filter(t => t.isAlive && !t.isDaemon).map(_.getName) shouldBe empty
      }
    }

    "release its Netty event loops on close(), for the original and a driver-sharing copy" in {
      withEchoServer { port =>
        def zioThreads(except: Set[Thread]) =
          Thread.getAllStackTraces.keySet.asScala.toSet
            .diff(except)
            .filter(t => t.isAlive && t.getName.startsWith("ws-client-zio-http"))

        val before = Thread.getAllStackTraces.keySet.asScala.toSet
        val engine = newEngine()
        val copy = engine.copy()
        get(copy, SiteBinding(s"http://localhost:$port"))
        zioThreads(before) should not be empty

        copy.close() // releases only the copy's pool - the driver belongs to the original
        get(engine, SiteBinding(s"http://localhost:$port"))
        engine.close()

        val deadline = System.currentTimeMillis() + 10000
        while (zioThreads(before).nonEmpty && System.currentTimeMillis() < deadline)
          Thread.sleep(100)
        zioThreads(before).map(_.getName) shouldBe empty
      }
    }

    "POST a JSON body" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response = Await.result(
          engine
            .execPOSTBodyRich(
              SiteBinding(s"http://localhost:$port"),
              "items",
              body = Json.obj("name" -> "O'Reilly")
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "method").get shouldBe JsString("POST")
        (response.json \ "contentType").get shouldBe JsString("application/json")
        Json.parse((response.json \ "body").as[String]) shouldBe Json.obj("name" -> "O'Reilly")

        engine.close()
      }
    }

    "POST a streamed multipart body under the file's base name, never its path" in {
      withEchoServer { port =>
        val engine = newEngine()
        val file = tempFile("file-content")

        val response = Await.result(
          engine
            .execPOSTMultipartRich(
              SiteBinding(s"http://localhost:$port"),
              "upload",
              fileParams = Seq(("file", file, None)),
              bodyParams = Seq("purpose" -> Some("test"))
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "contentType").as[String] should startWith("multipart/form-data")
        val body = (response.json \ "body").as[String]
        body should include("file-content")
        body should include("name=\"purpose\"")
        body should include(s"""filename="${file.getName}"""")
        body should not include file.getParent

        engine.close()
      }
    }

    "POST an in-memory multipart body with a Content-Length" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response = Await.result(
          engine
            .execPOSTMultipartRich(
              SiteBinding(s"http://localhost:$port"),
              "upload",
              fileParams = Seq(("file", tempFile("in-memory"), Some("display.txt"))),
              useInMemoryBody = true
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "contentLength").as[String] should not be empty
        (response.json \ "transferEncoding").as[String] shouldBe empty
        (response.json \ "body").as[String] should include("filename=\"display.txt\"")

        engine.close()
      }
    }

    "keep every value of a repeated form key in an in-memory multipart body" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response = Await.result(
          engine
            .execPOSTMultipartRich(
              SiteBinding(s"http://localhost:$port"),
              "upload",
              bodyParams =
                Seq("tag" -> Some("first"), "other" -> Some("x"), "tag" -> Some("second")),
              useInMemoryBody = true
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        val body = (response.json \ "body").as[String]
        // MultipartBodyBuilder writes data-part names unquoted (`form-data; name=tag`)
        """name=tag\r\n""".r.findAllMatchIn(body).size shouldBe 2
        body should include("first")
        body should include("second")

        engine.close()
      }
    }

    "honor a caller-provided Content-Type without duplicating it" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response = Await.result(
          engine
            .execPOSTBodyRich(
              SiteBinding(s"http://localhost:$port"),
              "items",
              body = Json.obj("a" -> 1),
              extraHeaders = Seq("Content-Type" -> "application/vnd.custom+json")
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "contentTypes").get shouldBe JsString("application/vnd.custom+json")

        engine.close()
      }
    }

    "merge (raw, percent-encoded) query params with a query embedded in the core URL" in {
      withEchoServer { port =>
        val engine = newEngine()
        val response = engine.getResponseOrError(
          get(
            engine,
            SiteBinding(s"http://localhost:$port/v1?api-version=2024-02-01"),
            params = Seq("q" -> Some("a b&c"))
          )
        )

        val query = (response.json \ "query").as[String]
        query should include("api-version=2024-02-01")
        query should (include("q=a%20b%26c") or include("q=a+b%26c"))

        engine.close()
      }
    }

    "evaluate a dynamic request context exactly once per request" in {
      withEchoServer { port =>
        val evaluations = new AtomicInteger(0)
        val engine = newEngine()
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

        val response = engine.getResponseOrError(get(engine, site))

        evaluations.get() shouldBe 1
        (response.json \ "auth").get shouldBe JsString("Bearer token-1")
        (response.json \ "query").as[String] should include("tenant=tenant-1")

        engine.close()
      }
    }

    "not follow a redirect to another origin" in {
      val stolen = new AtomicInteger(0)
      withServer("/" -> { exchange => stolen.incrementAndGet(); respond(exchange, 200, "") }) {
        attackerPort =>
          withServer("/" -> { exchange =>
            exchange.getRequestBody.readAllBytes()
            exchange.getResponseHeaders
              .add("Location", s"http://localhost:$attackerPort/steal")
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
          }) { port =>
            val engine = newEngine()
            val site = SiteBinding(
              s"http://localhost:$port",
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
          }
      }
    }

    "map a DNS resolution failure to CequenceWSUnknownHostException" in {
      val engine = newEngine()
      val failure = Await.result(
        engine.execGETRich(SiteBinding("http://no-such-host.invalid"), "ping").failed,
        30.seconds
      )

      failure shouldBe a[CequenceWSUnknownHostException]
      engine.close()
    }

    "reject a server certificate the JVM does not trust" in {
      // zio-http's own client default (ClientSSLConfig.Default) is Netty's INSECURE trust
      // manager, which accepts any certificate - the engine must verify the chain instead: the
      // handshake fails and the request never reaches the server. zio-http reports the failure
      // as a premature channel closure only (without the JSSE's SSLException): the engine names
      // the likely cause - a failed TLS handshake - on the request and the stream path alike
      val engine = newEngine()
      try {
        val attempt = tlsAttempt(engine, keyStore, Seq("TLSv1.3", "TLSv1.2"))
        attempt.result match {
          case Left(failure) =>
            failure shouldBe a[CequenceWSException]
            failure should not be a[CequenceWSTimeoutException]
            failure.getMessage should include("failed TLS handshake")
            failure.getCause shouldBe a[
              io.netty.handler.codec.PrematureChannelClosureException
            ]
          case Right(protocol) =>
            fail(s"accepted an untrusted certificate (negotiated $protocol)")
        }
        attempt.served shouldBe 0
        // the client rejected the certificate the server presented - not a server-side failure
        attempt.certificatePicks should be > 0
      } finally
        engine.close()

      val streamed =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try
        withTlsServer(keyStore, Seq("TLSv1.3"))("/" -> tlsProtocol) { port =>
          val stream = streamed.execRawAsyncStream(
            SiteBinding(s"https://localhost:$port"),
            "tls",
            "GET"
          )
          val failure = Await.ready(stream.runToSeq, 30.seconds).value.get.failed.get
          failure shouldBe a[CequenceWSException]
          failure should not be a[CequenceWSTimeoutException]
          failure.getMessage should include("failed TLS handshake")
        }
      finally
        streamed.close()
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

    "speak TLS 1.3 and TLS 1.2 (preferring 1.3) with a trusted certificate" in {
      withTrustingEngine(keyStore, expectedEngineId) { engine =>
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.3")) shouldBe "TLSv1.3"
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.2")) shouldBe "TLSv1.2"
        negotiatedProtocol(engine, keyStore, Seq("TLSv1.3", "TLSv1.2")) shouldBe "TLSv1.3"
      }
    }

    "apply user recoverErrors to the normalized (Cequence) exception" in {
      val engine = newEngine()
      val site = SiteBinding(
        "http://no-such-host.invalid",
        recoverErrors = Some(_ => { case _: CequenceWSUnknownHostException =>
          SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
        })
      )

      Await.result(engine.execGETRich(site, "ping"), 30.seconds).status shouldBe StatusData(
        599,
        "recovered"
      )
      engine.close()
    }

    "time out per TransportSettings.timeouts.requestTimeout" in {
      withServer("/" -> { exchange =>
        Thread.sleep(3000)
        respond(exchange, 200, "{}")
      }) { port =>
        val engine =
          newEngine(TransportSettings(timeouts = Timeouts(requestTimeout = Some(300))))

        val failure = Await.result(
          engine.execGETRich(SiteBinding(s"http://localhost:$port"), "slow").failed,
          30.seconds
        )

        failure shouldBe a[CequenceWSTimeoutException]
        engine.close()
      }
    }

    "copy() on the shared driver with its own timeouts, closing independently" in {
      withServer("/slow" -> { exchange =>
        Thread.sleep(1500)
        respond(exchange, 200, """{"status":"slow"}""")
      }) { port =>
        val engine = newEngine()
        val site = SiteBinding(s"http://localhost:$port")
        val fastTimeoutCopy =
          engine.copy(TransportSettings(timeouts = Timeouts(requestTimeout = Some(300))))

        Await
          .result(fastTimeoutCopy.execGETRich(site, "slow").failed, 30.seconds)
          .shouldBe(a[CequenceWSTimeoutException])

        fastTimeoutCopy.close()
        // the original's driver survives the copy's close
        (engine.getResponseOrError(get(engine, site, "slow")).json \ "status").get shouldBe
          JsString("slow")

        engine.close()
      }
    }

    "run on a caller-owned Client and never close it" in {
      withEchoServer { port =>
        val clientRuntime = zio.Unsafe.unsafe { implicit u =>
          zio.Runtime.unsafe.fromLayer(zio.http.Client.default)
        }
        implicit val runtime: zio.Runtime[Any] = clientRuntime
        val client = clientRuntime.environment.get[zio.http.Client]
        val site = SiteBinding(s"http://localhost:$port")

        val engine = ZioHttpWSClientEngine(client)
        (engine.getResponseOrError(get(engine, site)).json \ "status").get shouldBe JsString(
          "ok"
        )
        engine.close()

        // still usable after the engine's close
        val second = ZioHttpWSClientEngine(client)
        (second.getResponseOrError(get(second, site)).json \ "status").get shouldBe JsString(
          "ok"
        )

        zio.Unsafe.unsafe(implicit u => clientRuntime.unsafe.shutdown())
      }
    }

    "provide the engine as a ZLayer over the application's Client" in {
      withEchoServer { port =>
        val site = SiteBinding(s"http://localhost:$port")
        val program = zio.ZIO.serviceWithZIO[ZioHttpWSClientEngine](engine =>
          zio.ZIO.fromFuture(_ =>
            engine.execGETRich(site, "ping").map(engine.getResponseOrError)
          )
        )

        val response = zio.Unsafe.unsafe { implicit u =>
          zio.Runtime.default.unsafe
            .run(program.provide(zio.http.Client.default, ZioHttpWSClientEngine.layer()))
            .getOrThrowFiberFailure()
        }
        (response.json \ "status").get shouldBe JsString("ok")
      }
    }

    "route requests through the proxy from TransportSettings.proxyURL (CONNECT)" in {
      withDumbProxy {
        (
          proxyPort,
          requestLine
        ) =>
          val engine = newEngine(TransportSettings(proxyURL = Some(s"localhost:$proxyPort")))

          // zio-http resolves the TARGET host locally (the proxy then tunnels to the resolved
          // address), so the target must be resolvable here; nothing listens on it - the stub
          // proxy is not a real tunnel either, so the exchange itself fails. What matters is that
          // the connection went to the proxy as a CONNECT
          scala.util.Try(
            Await.result(
              engine.execGETRich(SiteBinding("http://localhost:1"), "ping"),
              30.seconds
            )
          )

          requestLine() should startWith("CONNECT ")
          requestLine() should include(":1 ")
          engine.close()
      }
    }

    // -----------------------------------------------------------------------------------
    // Output streaming via the backend-agnostic Flow.Publisher contract
    // -----------------------------------------------------------------------------------

    "ignore SSE comment frames (keep-alives such as OpenRouter's ': OPENROUTER PROCESSING')" in {
      // OpenRouter-style keep-alive comments while a slow model works, before and between events
      val body =
        ": OPENROUTER PROCESSING\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":1}\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"
      withServer("/events" -> sse(body)) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val subscriber = new LatchedSubscriber[JsValue]
        engine
          .execJsonStreamPublisher(SiteBinding(s"http://localhost:$port"), "events", "GET")
          .subscribe(subscriber)
        subscriber.awaitDone(30) shouldBe true

        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true
        subscriber.error shouldBe None

        engine.close()
      }
    }

    "stream CRLF-terminated SSE with comment frames and data: without a space (framingDelimiter)" in {
      val body =
        ": OPENROUTER PROCESSING\r\n\r\ndata: {\"i\":1}\r\n\r\ndata:{\"i\":2}\r\n\r\ndata: [DONE]\r\n\r\n"
      withServer("/events" -> sse(body)) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val subscriber = new LatchedSubscriber[JsValue]
        engine
          .execJsonStreamPublisher(
            SiteBinding(s"http://localhost:$port"),
            "events",
            "GET",
            framingDelimiter = "\r\n\r\n"
          )
          .subscribe(subscriber)
        subscriber.awaitDone(30) shouldBe true

        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true
        subscriber.error shouldBe None

        engine.close()
      }
    }

    "stream SSE JSON events through WSClientEngineRegistry.outputStreamed, lazily, up to [DONE]" in {
      val requestCount = new AtomicInteger(0)
      withServer(
        "/events" -> sse(
          "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\ndata: {\"i\":3}\n\n",
          requestCount
        )
      ) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val publisher =
          engine.execJsonStreamPublisher(
            SiteBinding(s"http://localhost:$port"),
            "events",
            "GET"
          )

        // COLD: creating the publisher must not fire the request
        Thread.sleep(200)
        requestCount.get() shouldBe 0

        val subscriber = new LatchedSubscriber[JsValue]
        publisher.subscribe(subscriber)
        subscriber.awaitDone(30) shouldBe true

        requestCount.get() shouldBe 1
        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true
        subscriber.error shouldBe None

        // SINGLE-SHOT: a second subscriber is rejected
        val second = new LatchedSubscriber[JsValue]
        publisher.subscribe(second)
        second.awaitDone(5)
        second.error.map(_.getClass.getSimpleName) shouldBe Some("IllegalStateException")

        engine.close()
      }
    }

    "serve its AsyncStreams as native ZIO streams - cold, re-runnable, 0 bridges" in {
      import io.cequence.wsclient.stream.StreamDiagnostics
      import io.cequence.wsclient.stream.ZioInterop._

      val body = "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"
      val requestCount = new AtomicInteger(0)
      withServer("/events" -> sse(body, requestCount)) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        try {
          val site = SiteBinding(s"http://localhost:$port")

          val (json, jsonBridges) = StreamDiagnostics.counted(
            engine.execJsonAsyncStream(site, "events", "GET").map(_ \ "i").toZStream
          )
          val (raw, rawBridges) = StreamDiagnostics.counted(
            engine.execRawAsyncStream(site, "events", "GET").toZByteStream
          )
          Thread.sleep(200)
          requestCount.get() shouldBe 0 // cold

          runZio(json).map(_.as[Int]) shouldBe Seq(1, 2)
          runZio(json).map(_.as[Int]) shouldBe Seq(1, 2) // a new request per run
          new String(runZio(raw).toArray, "UTF-8") shouldBe body
          requestCount.get() shouldBe 3
          jsonBridges.get shouldBe 0
          rawBridges.get shouldBe 0

          // a download: its 404 preflight runs in ZIO too, so the body stays the engine's own
          // stream
          val (download, downloadBridges) = StreamDiagnostics.counted {
            val stream = Await
              .result(AsyncStreamContract.streamedDownload(engine, site, "events"), 30.seconds)
              .get
            stream.describe shouldBe "native(zio) -> mapError"
            stream.toZByteStream
          }
          requestCount.get() shouldBe 4 // started by the preflight
          new String(runZio(download).toArray, "UTF-8") shouldBe body
          requestCount.get() shouldBe 4
          downloadBridges.get shouldBe 0
          Await.result(
            AsyncStreamContract.streamedDownload(engine, site, "missing"),
            30.seconds
          ) shouldBe None
        } finally engine.close()
      }
    }

    "fail a native ZIO stream on a non-2xx status with the structured status exception" in {
      import io.cequence.wsclient.stream.ZioInterop._

      withServer("/events" -> (exchange => respond(exchange, 503, "overloaded"))) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        try {
          val stream = engine
            .execJsonAsyncStream(SiteBinding(s"http://localhost:$port"), "events", "GET")
            .toZStream
          val error = runZioEither(stream).left.toOption.get
          error shouldBe a[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
          error
            .asInstanceOf[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
            .statusCode shouldBe 503
        } finally engine.close()
      }
    }

    "abort the request when a native ZIO stream is interrupted (take)" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val aborted = new java.util.concurrent.CountDownLatch(1)
      withServer("/events" -> { exchange =>
        exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.getResponseBody
        try {
          // an endless stream: only the client's abort ends it
          var i = 0
          while (true) {
            out.write(("data: {\"i\":" + i + "}\n\n").getBytes("UTF-8"))
            out.flush()
            i += 1
            Thread.sleep(20)
          }
        } catch {
          case _: java.io.IOException => aborted.countDown()
        }
      }) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        try {
          val stream = engine
            .execJsonAsyncStream(SiteBinding(s"http://localhost:$port"), "events", "GET")
            .toZStream
            .take(2)
          runZio(stream).size shouldBe 2
          aborted.await(15, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        } finally engine.close()
      }
    }

    // a response whose body never ends: only the client's abort ends it. `received` gets a
    // permit per request the server has, `aborted` one per connection the client dropped. A
    // call interrupted BEFORE its request was written sends nothing at all (a JVM's first
    // request can take hundreds of milliseconds), so a test interrupts only once the server
    // has the request
    final class EndlessBody {
      val received = new java.util.concurrent.Semaphore(0)
      val aborted = new java.util.concurrent.Semaphore(0)

      val handler: com.sun.net.httpserver.HttpExchange => Unit = { exchange =>
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, 0)
        received.release()
        val out = exchange.getResponseBody
        try {
          out.write("[".getBytes("UTF-8"))
          while (true) {
            out.write("0,".getBytes("UTF-8"))
            out.flush()
            Thread.sleep(20)
          }
        } catch {
          case _: java.io.IOException => aborted.release()
        }
      }

      def awaitReceived(requests: Int = 1): Boolean =
        received.tryAcquire(requests, 30, java.util.concurrent.TimeUnit.SECONDS)

      def awaitAborted(requests: Int = 1): Boolean =
        aborted.tryAcquire(requests, 30, java.util.concurrent.TimeUnit.SECONDS)
    }

    def runTask[A](task: zio.Task[A]): A =
      zio.Unsafe.unsafe { implicit unsafe =>
        Await.result(zio.Runtime.default.unsafe.runToFuture(task), 60.seconds)
      }

    "verify the hostname on a native call after a trusted call to the same TLS server" in {
      import io.cequence.wsclient.stream.ZioInterop._
      import io.cequence.wsclient.testkit.TestServers.{tlsProtocol, withTlsServer}

      val cert = selfSignedKeyStore(Seq("dns:localhost"))
      withTrustingEngine(cert, expectedEngineId) { engine =>
        val served = new java.util.concurrent.atomic.AtomicInteger()
        withTlsServer(cert, Seq("TLSv1.3"))("/" -> { exchange =>
          served.incrementAndGet()
          tlsProtocol(exchange)
        }) { port =>
          def get(host: String) =
            engine.execGETRichCall(SiteBinding(s"https://$host:$port"), "tls").toZIO

          runTask(get("localhost")).status.code shouldBe 200
          val failure = runTask(get("127.0.0.1").either).swap.toOption.get
          failure should not be a[CequenceWSTimeoutException]
          served.get shouldBe 1
        }
      }
    }

    "abort the request when a call compiled for ZIO is interrupted" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val slow = new EndlessBody
      withServer("/slow" -> slow.handler) { port =>
        val engine = newEngine()
        try {
          val task =
            engine.execGETRichCall(SiteBinding(s"http://localhost:$port"), "slow").toZIO
          val exit = runTask(
            for {
              fiber <- task.fork
              received <- zio.ZIO.attemptBlocking(slow.awaitReceived())
              exit <- fiber.interrupt
            } yield (received, exit)
          )
          exit._1 shouldBe true
          exit._2.isInterrupted shouldBe true
          slow.awaitAborted() shouldBe true
        } finally engine.close()
      }
    }

    "abort the request of a call that lost a timeout - on ZIO and as a Future" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val slow = new EndlessBody
      withServer(
        "/slow" -> slow.handler,
        "/ok" -> { exchange => respond(exchange, 200, "{}") }
      ) { port =>
        val engine = newEngine()
        try {
          val site = SiteBinding(s"http://localhost:$port")
          // a warm engine and a limit far beyond the time to write a request: both requests
          // are with the server when their limit passes
          Await.result(engine.execGETRich(site, "ok"), 30.seconds).status.code shouldBe 200
          val call = engine.execGETRichCall(site, "slow").timeout(2.seconds)

          runTask(call.toZIO.either).left.map(_.getClass) shouldBe
            Left(classOf[java.util.concurrent.TimeoutException])
          Try(Await.result(call.toFuture, 30.seconds)).failed.get shouldBe
            a[java.util.concurrent.TimeoutException]
          slow.awaitReceived(2) shouldBe true
          slow.awaitAborted(2) shouldBe true
        } finally engine.close()
      }
    }

    "abort the request when a call's Future run is cancelled" in {
      val slow = new EndlessBody
      withServer("/slow" -> slow.handler) { port =>
        val engine = newEngine()
        try {
          val run =
            engine.execGETRichCall(SiteBinding(s"http://localhost:$port"), "slow").run()
          slow.awaitReceived() shouldBe true
          run.cancel()
          Try(Await.result(run.result, 30.seconds)).failed.get shouldBe
            a[java.util.concurrent.CancellationException]
          slow.awaitAborted() shouldBe true
        } finally engine.close()
      }
    }

    "run its calls natively on ZIO (no bridge) and as a Future through one bridge" in {
      import io.cequence.wsclient.stream.CallDiagnostics
      import io.cequence.wsclient.stream.ZioInterop._

      withEchoServer { port =>
        val engine = newEngine()
        try {
          val site = SiteBinding(s"http://localhost:$port")
          val call = engine.execGETRichCall(site, "echo").map(_.status.code)
          call.describe shouldBe "native(zio) -> map"

          val (task, zioBridges) = CallDiagnostics.counted(call.toZIO)
          runTask(task) shouldBe 200
          zioBridges.get shouldBe 0

          val (future, futureBridges) = CallDiagnostics.counted(call.toFuture)
          Await.result(future, 30.seconds) shouldBe 200
          futureBridges.get shouldBe 1
        } finally engine.close()
      }
    }

    "evaluate the request context per run of a call - never while building it" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val evaluations = new AtomicInteger()
      withEchoServer { port =>
        val engine = newEngine()
        try {
          val site = SiteBinding(
            s"http://localhost:$port",
            requestContextFun = Some { () =>
              evaluations.incrementAndGet()
              WsRequestContext(authHeaders =
                Seq("Authorization" -> s"Bearer t${evaluations.get}")
              )
            }
          )
          val call = engine
            .execGETRichCall(site, "echo")
            .map(r => (r.response.get.json \ "auth").as[String])
          evaluations.get shouldBe 0
          runTask(call.toZIO) shouldBe "Bearer t1"
          Await.result(call.toFuture, 30.seconds) shouldBe "Bearer t2"

          // a throwing context function fails the call (and the Rich method's Future) - no throw
          val throwing = site.copy(requestContextFun =
            Some(() => throw new IllegalStateException("no token"))
          )
          runTask(engine.execGETRichCall(throwing, "echo").toZIO.either).left
            .map(_.getMessage) shouldBe
            Left("no token")
          Try(
            Await.result(engine.execGETRich(throwing, "echo"), 30.seconds)
          ).failed.get.getMessage shouldBe
            "no token"
        } finally engine.close()
      }
    }

    "serve a service's calls natively when it opts in (execGETCall: handleErrorCodes as a stage)" in {
      import io.cequence.wsclient.stream.CallDiagnostics
      import io.cequence.wsclient.stream.ZioInterop._

      final class Service(
        override protected val engine: io.cequence.wsclient.service.WSClientEngine,
        override protected val site: SiteBinding
      )(
        implicit override protected val ec: scala.concurrent.ExecutionContext
      ) extends io.cequence.wsclient.service.WSClientWithEngineBase[
            io.cequence.wsclient.service.WSClientEngine
          ] {
        override protected type PEP = String
        override protected type PT = String
        override protected def ownsEngine: Boolean = false
        override protected def nativeCalls: Boolean = true
      }

      withServer(
        "/ok" -> { exchange => respond(exchange, 200, """{"a":1}""") },
        "/limited" -> { exchange => respond(exchange, 429, """{"error":"slow down"}""") }
      ) { port =>
        val engine = newEngine()
        try {
          val service = new Service(engine, SiteBinding(s"http://localhost:$port"))
          val (task, bridges) =
            CallDiagnostics.counted(service.execGETCall("ok").map(_.json).toZIO)
          runTask(task) shouldBe Json.obj("a" -> 1)
          bridges.get shouldBe 0

          val failure = runTask(service.execGETCall("limited").toZIO.either)
          failure.left.map(_.getClass) shouldBe Left(classOf[CequenceWSHttpStatusException])
        } finally engine.close()
      }
    }

    // a service that only exposes the download call twins
    final class DownloadService(
      override protected val engine: io.cequence.wsclient.service.WSClientEngine,
      override protected val site: SiteBinding
    )(
      implicit override protected val ec: scala.concurrent.ExecutionContext
    ) extends io.cequence.wsclient.service.WSClientWithEngineBase[
          io.cequence.wsclient.service.WSClientEngine
        ] {
      override protected type PEP = String
      override protected type PT = String
      override protected def ownsEngine: Boolean = false

      def bytesCall(
        endPoint: String,
        maxBytes: Long = io.cequence.wsclient.stream.Bytes.DefaultMaxBytes
      ) = execBytesDownloadCall(endPoint, "GET", maxBytes = maxBytes)

      def streamCall(endPoint: String) = execStreamDownloadCall(endPoint, "GET")
    }

    // a server that answers with a status line and headers - a chunked body - and then sends
    // nothing: the body never starts. `headersSent` gets a permit when the head is out, `aborted`
    // one when the client dropped the connection (end of stream or a reset on the socket)
    final class StalledBody {
      val headersSent = new java.util.concurrent.Semaphore(0)
      val aborted = new java.util.concurrent.Semaphore(0)

      def serve[A](body: Int => A): A = {
        val server = new java.net.ServerSocket(0)
        val thread = new Thread(() => {
          try {
            val socket = server.accept()
            try {
              val in = socket.getInputStream
              // the request head ends at the blank line
              var tail = 0
              while (tail != 0x0d0a0d0a) {
                val b = in.read()
                if (b < 0)
                  throw new java.io.EOFException("closed before the request head ended")
                tail = (tail << 8) | b
              }
              socket.getOutputStream.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                  "Transfer-Encoding: chunked\r\n\r\n").getBytes("UTF-8")
              )
              socket.getOutputStream.flush()
              headersSent.release()
              while (in.read() != -1) {}
              aborted.release()
            } catch { case _: java.io.IOException => aborted.release() }
            finally socket.close()
          } catch { case _: java.io.IOException => () }
        })
        thread.setDaemon(true)
        thread.start()
        try body(server.getLocalPort)
        finally server.close()
      }

      def awaitHeadersSent(): Boolean =
        headersSent.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS)

      def awaitAborted(): Boolean =
        aborted.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS)
    }

    "run the download call twins natively on ZIO - bytes, stream, 404 as None, a classified failure" in {
      import io.cequence.wsclient.stream.{CallDiagnostics, StreamDiagnostics}
      import io.cequence.wsclient.stream.ZioInterop._

      withServer(
        "/ok" -> { exchange => respond(exchange, 200, "hello") },
        "/missing" -> { exchange => respond(exchange, 404, "gone") },
        "/limited" -> { exchange => respond(exchange, 429, "slow down") }
      ) { port =>
        val engine = newEngine()
        try {
          val service = new DownloadService(engine, SiteBinding(s"http://localhost:$port"))

          val (bytesTask, bytesBridges) =
            CallDiagnostics.counted(service.bytesCall("ok").toZIO)
          new String(runTask(bytesTask).toArray, "UTF-8") shouldBe "hello"
          bytesBridges.get shouldBe 0

          val (streamTask, streamBridges) =
            CallDiagnostics.counted(service.streamCall("ok").toZIO)
          val body = runTask(streamTask).get
          streamBridges.get shouldBe 0
          val (bodyStream, bodyBridges) = StreamDiagnostics.counted(body.toZStream)
          val bodyBytes = runTask(
            bodyStream.runCollect.map(_.flatMap(chunk => zio.Chunk.fromArray(chunk.toArray)))
          )
          new String(bodyBytes.toArray, "UTF-8") shouldBe "hello"
          bodyBridges.get shouldBe 0

          runTask(service.streamCall("missing").toZIO) shouldBe None
          runTask(service.streamCall("limited").toZIO.either).left.map(_.getClass) shouldBe
            Left(classOf[CequenceWSHttpStatusException])
          runTask(service.bytesCall("limited").toZIO.either).left.map(_.getClass) shouldBe
            Left(classOf[CequenceWSHttpStatusException])

          // as a Future: one bridge, same result
          val (future, futureBridges) =
            CallDiagnostics.counted(service.bytesCall("ok").toFuture)
          new String(Await.result(future, 30.seconds).toArray, "UTF-8") shouldBe "hello"
          futureBridges.get shouldBe 1
        } finally engine.close()
      }
    }

    "abort the request when a stream download call is interrupted before its body started" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val stalled = new StalledBody
      stalled.serve { port =>
        val engine = newEngine()
        try {
          val service = new DownloadService(engine, SiteBinding(s"http://localhost:$port"))
          val (sent, exit) = runTask(
            for {
              fiber <- service.streamCall("stall").toZIO.fork
              sent <- zio.ZIO.attemptBlocking(stalled.awaitHeadersSent())
              exit <- fiber.interrupt
            } yield (sent, exit)
          )
          sent shouldBe true
          exit.isInterrupted shouldBe true
          stalled.awaitAborted() shouldBe true
        } finally engine.close()
      }
    }

    "abort the request when a stream download call's Future run is cancelled" in {
      val stalled = new StalledBody
      stalled.serve { port =>
        val engine = newEngine()
        try {
          val service = new DownloadService(engine, SiteBinding(s"http://localhost:$port"))
          val run = service.streamCall("stall").run()
          stalled.awaitHeadersSent() shouldBe true
          run.cancel()
          Try(Await.result(run.result, 30.seconds)).failed.get shouldBe
            a[java.util.concurrent.CancellationException]
          stalled.awaitAborted() shouldBe true
        } finally engine.close()
      }
    }

    "abort the request when a bytes download call is interrupted while the body flows" in {
      import io.cequence.wsclient.stream.ZioInterop._

      val slow = new EndlessBody
      withServer("/slow" -> slow.handler) { port =>
        val engine = newEngine()
        try {
          val service = new DownloadService(engine, SiteBinding(s"http://localhost:$port"))
          val (received, exit) = runTask(
            for {
              fiber <- service.bytesCall("slow").toZIO.fork
              received <- zio.ZIO.attemptBlocking(slow.awaitReceived())
              exit <- fiber.interrupt
            } yield (received, exit)
          )
          received shouldBe true
          exit.isInterrupted shouldBe true
          slow.awaitAborted() shouldBe true
        } finally engine.close()
      }
    }

    "run a service's own execXRich for its calls by default (an override is never bypassed)" in {
      import io.cequence.wsclient.stream.CallDiagnostics
      import io.cequence.wsclient.stream.ZioInterop._

      // a service that decorates every request: its calls must go through the same override
      final class SigningService(
        override protected val engine: io.cequence.wsclient.service.WSClientEngine,
        override protected val site: SiteBinding
      )(
        implicit override protected val ec: scala.concurrent.ExecutionContext
      ) extends io.cequence.wsclient.service.WSClientWithEngineBase[
            io.cequence.wsclient.service.WSClientEngine
          ] {
        override protected type PEP = String
        override protected type PT = String
        override protected def ownsEngine: Boolean = false

        override def execGETRich(
          endPoint: String,
          endPointParam: Option[String],
          params: Seq[(String, Option[Any])],
          extraHeaders: Seq[(String, String)],
          acceptableStatusCodes: Seq[Int]
        ) =
          super.execGETRich(
            endPoint,
            endPointParam,
            params,
            extraHeaders :+ ("Authorization" -> "Signature abc"),
            acceptableStatusCodes
          )
      }

      withEchoServer { port =>
        val engine = newEngine()
        try {
          val service = new SigningService(engine, SiteBinding(s"http://localhost:$port"))
          def auth(response: io.cequence.wsclient.domain.Response) =
            (response.json \ "auth").as[String]

          Await.result(service.execGET("echo"), 30.seconds).json \ "auth" shouldBe
            JsDefined(JsString("Signature abc"))
          val (task, bridges) =
            CallDiagnostics.counted(service.execGETCall("echo").map(auth).toZIO)
          runTask(task) shouldBe "Signature abc"
          // through the service's Future method: one bridge on ZIO
          bridges.get shouldBe 1
          Await.result(service.execGETCall("echo").map(auth).toFuture, 30.seconds) shouldBe
            "Signature abc"
        } finally engine.close()
      }
    }

    "evaluate the request context on the calling thread for its Future methods" in {
      // as on every other engine: a context function may read caller-thread state
      val tenant = new ThreadLocal[String]
      withEchoServer { port =>
        val engine = newEngine()
        try {
          val site = SiteBinding(
            s"http://localhost:$port",
            requestContextFun = Some { () =>
              WsRequestContext(authHeaders = Seq("Authorization" -> s"Bearer ${tenant.get}"))
            }
          )
          tenant.set("tenant-a")
          val response =
            try engine.execGETRich(site, "echo")
            finally tenant.remove()
          (Await
            .result(response, 30.seconds)
            .response
            .map(_.json \ "auth")
            .map(_.as[String])) shouldBe
            Some("Bearer tenant-a")
        } finally engine.close()
      }
    }

    "fail the Future for an empty body-parameter name, not offered to the site's recovery" in {
      withEchoServer { port =>
        val engine = newEngine()
        try {
          val recovered = new AtomicInteger()
          val site = SiteBinding(
            s"http://localhost:$port",
            recoverErrors = Some { _ =>
              { case _: Throwable =>
                recovered.incrementAndGet()
                SimpleRichResponse(None, StatusData(0, "recovered"), Map.empty)
              }
            }
          )
          val outcome = Try(
            Await.result(
              engine.execPOSTRich(site, "echo", bodyParams = Seq("" -> Some(JsString("x")))),
              30.seconds
            )
          )
          outcome.failed.toOption.map(_.getMessage) shouldBe Some("Empty param name.")
          recovered.get shouldBe 0
        } finally engine.close()
      }
    }

    "fail a stream on a non-2xx status instead of parsing the error page" in {
      withServer("/events" -> { exchange =>
        respond(exchange, 401, """{"error":"invalid api key"}""")
      }) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val subscriber = new LatchedSubscriber[JsValue]
        engine
          .execJsonStreamPublisher(SiteBinding(s"http://localhost:$port"), "events", "POST")
          .subscribe(subscriber)

        subscriber.awaitDone(30) shouldBe true
        subscriber.received shouldBe empty
        subscriber.error.get shouldBe a[
          io.cequence.wsclient.domain.CequenceWSHttpStatusException
        ]
        subscriber.error.get.getMessage should include("HTTP 401")
        val statusError =
          subscriber.error.get
            .asInstanceOf[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
        statusError.statusCode shouldBe 401
        statusError.body should include("invalid api key")

        engine.close()
      }
    }

    "bound the error-body read of a non-2xx stream: size and time" in {
      val huge = "x" * (5 * 1024 * 1024)
      withServer(
        "/huge" -> { exchange => respond(exchange, 500, huge, "text/html") },
        "/trickle" -> { exchange =>
          // an endless error body: one byte every 100 ms
          exchange.sendResponseHeaders(503, 0)
          val os = exchange.getResponseBody
          try
            while (true) {
              os.write('x'.toInt)
              os.flush()
              Thread.sleep(100)
            }
          catch { case _: Throwable => } // client gone
          finally
            try os.close()
            catch { case _: Throwable => }
        }
      ) { port =>
        val engine = WSClientEngineRegistry.outputStreamed(
          TransportSettings(timeouts = Timeouts(requestTimeout = Some(1000))),
          Some(expectedEngineId)
        )
        val site = SiteBinding(s"http://localhost:$port")

        def failureOf(endPoint: String) = {
          val subscriber = new LatchedSubscriber[java.nio.ByteBuffer]
          engine
            .execRawStreamPublisher(site, endPoint, "GET", None, Nil, Nil, Nil)
            .subscribe(subscriber)
          subscriber.awaitDone(15) shouldBe true
          subscriber.error.get
        }

        val hugeError = failureOf("huge")
        hugeError shouldBe a[CequenceWSException]
        hugeError.getMessage should include("HTTP 500")
        hugeError.getMessage.length should be < 1000

        val started = System.nanoTime()
        val trickleError = failureOf("trickle")
        trickleError.getMessage should include("HTTP 503")
        // bounded by the 1 s request timeout, not by the endless body
        (System.nanoTime() - started) / 1000000 should be < 10000L

        engine.close()
      }
    }

    "deliver raw bytes and stop after downstream cancellation" in {
      withServer("/raw" -> { exchange =>
        exchange.sendResponseHeaders(200, 0) // chunked
        val os = exchange.getResponseBody
        try {
          var i = 0
          while (i < 1000) {
            os.write(s"chunk-$i;".getBytes("UTF-8"))
            os.flush()
            Thread.sleep(5)
            i += 1
          }
        } catch {
          case _: Throwable => // client disconnected - expected on cancellation
        } finally
          try os.close()
          catch { case _: Throwable => }
      }) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))

        @volatile var receivedBytes = 0
        @volatile var cancelled = false
        val gotSome = new java.util.concurrent.CountDownLatch(1)

        engine
          .execRawStreamPublisher(
            SiteBinding(s"http://localhost:$port"),
            "raw",
            "GET",
            None,
            Nil,
            Nil,
            Nil
          )
          .subscribe(new java.util.concurrent.Flow.Subscriber[java.nio.ByteBuffer] {
            private var subscription: java.util.concurrent.Flow.Subscription = _
            override def onSubscribe(s: java.util.concurrent.Flow.Subscription): Unit = {
              subscription = s
              s.request(1)
            }
            override def onNext(item: java.nio.ByteBuffer): Unit = {
              receivedBytes += item.remaining()
              if (receivedBytes > 20 && !cancelled) {
                cancelled = true
                subscription.cancel()
                gotSome.countDown()
              } else if (!cancelled) subscription.request(1)
            }
            override def onError(t: Throwable): Unit = gotSome.countDown()
            override def onComplete(): Unit = gotSome.countDown()
          })

        gotSome.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        cancelled shouldBe true
        val bytesAtCancel = receivedBytes
        Thread.sleep(300)
        receivedBytes shouldBe bytesAtCancel

        engine.close()
      }
    }
  }

}
