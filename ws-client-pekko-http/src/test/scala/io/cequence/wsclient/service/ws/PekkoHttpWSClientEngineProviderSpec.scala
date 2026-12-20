package io.cequence.wsclient.service.ws

import com.sun.net.httpserver.HttpExchange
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
import io.cequence.wsclient.testkit.{AsyncStreamContract, LatchedSubscriber}
import io.cequence.wsclient.testkit.TestServers.{
  asyncStreamContract,
  CookieIsolation,
  cookieIsolation,
  MultipartInjection,
  multipartInjection,
  QueryEncoding,
  queryEncoding,
  stalledBody,
  ReceivedPart,
  respond,
  sse,
  withEchoServer,
  withServer
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsString, Json}

import scala.concurrent.{Await, Future}
import scala.concurrent.duration._

class PekkoHttpWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "pekko-http"

  private val sseBody = "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"

  // OpenRouter-style keep-alive comments while a slow model works, before and between events
  private val sseBodyWithComments =
    ": OPENROUTER PROCESSING\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":1}\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"

  // responds only after `delayMs` - used to exercise request-timeout behavior
  private def slowOk(delayMs: Long): HttpExchange => Unit = exchange => {
    Thread.sleep(delayMs)
    respond(exchange, 200, """{"status":"ok"}""")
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

    "serve its AsyncStreams as native Sources: cold, no bridge, typed frame overflow" in {
      val requests = new java.util.concurrent.atomic.AtomicInteger()
      io.cequence.wsclient.testkit.TestServers.withServer(
        "/sse" -> io.cequence.wsclient.testkit.TestServers
          .sse("data: {\"n\":1}\n\ndata: {\"n\":2}\n\ndata: [DONE]\n\n", requests),
        "/big" -> io.cequence.wsclient.testkit.TestServers.sse("data: " + "1" * 300 + "\n\n")
      ) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val runSystem = org.apache.pekko.actor.ActorSystem("native-leaf-spec")
        implicit val runMaterializer: org.apache.pekko.stream.Materializer =
          org.apache.pekko.stream.Materializer(runSystem)
        try {
          import io.cequence.wsclient.stream.SourceInterop._
          import io.cequence.wsclient.stream.StreamDiagnostics.counted
          import scala.concurrent.Await
          import scala.concurrent.duration._

          val site = io.cequence.wsclient.domain.SiteBinding(s"http://localhost:$port")
          val stream =
            engine.execJsonAsyncStream(site, "sse", "GET").map(json => (json \ "n").as[Int])
          stream.describe should startWith("native(pekko)")
          Thread.sleep(100)
          requests.get() shouldBe 0 // cold

          val (source, bridges) = counted(stream.toSource)
          Await.result(
            source.runWith(org.apache.pekko.stream.scaladsl.Sink.seq),
            30.seconds
          ) shouldBe Seq(1, 2)
          Await.result(
            source.runWith(org.apache.pekko.stream.scaladsl.Sink.seq),
            30.seconds
          ) shouldBe Seq(1, 2)
          bridges.get shouldBe 0
          requests.get() shouldBe 2 // a request per run

          // raw bytes: the engine's own ByteString source, without a bridge
          val (raw, rawBridges) =
            counted(engine.execRawAsyncStream(site, "sse", "GET").toByteStringSource)
          Await.result(
            raw.runWith(org.apache.pekko.stream.scaladsl.Sink.fold(0)(_ + _.length)),
            30.seconds
          ) should be > 0
          rawBridges.get shouldBe 0

          // a download: its 404 preflight runs in pekko streams too, so the body stays the
          // engine's own source - through a materializer of another actor system as well
          val (download, downloadBridges) = counted {
            val body = Await
              .result(AsyncStreamContract.streamedDownload(engine, site, "sse"), 30.seconds)
              .get
            body.describe shouldBe "native(pekko) -> mapError"
            body.toByteStringSource
          }
          Await.result(
            download.runWith(org.apache.pekko.stream.scaladsl.Sink.fold(0)(_ + _.length)),
            30.seconds
          ) should be > 0
          downloadBridges.get shouldBe 0
          Await.result(
            AsyncStreamContract.streamedDownload(engine, site, "missing"),
            30.seconds
          ) shouldBe None

          // consumed outside the backend: the engine's materializer runs it (one bridge)
          val (neutral, neutralBridges) = counted(stream.runToSeq)
          Await.result(neutral, 30.seconds) shouldBe Seq(1, 2)
          neutralBridges.get shouldBe 1

          // an oversized frame fails with the typed exception
          val oversized =
            engine.execJsonAsyncStream(site, "big", "GET", maxFrameLength = Some(100))
          val failure = scala.util.Try(Await.result(oversized.runToSeq, 30.seconds)).failed.get
          failure shouldBe a[io.cequence.wsclient.domain.CequenceWSFrameTooLongException]
          failure
            .asInstanceOf[io.cequence.wsclient.domain.CequenceWSFrameTooLongException]
            .maxFrameLength shouldBe 100
        } finally {
          engine.close()
          runSystem.terminate()
          ()
        }
      }
    }

    "honor the rich-request contract (any method and body, status and headers first)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try
        io.cequence.wsclient.testkit.RichRequestContract
          .run(engine)
          .mismatches(
            io.cequence.wsclient.testkit.RichRequestContract.expectedStreaming
          ) shouldBe empty
      finally engine.close()
    }

    "honor the AsyncStream contract (cold, framing, cancel, downloads, wire format)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      // the engine's streams are native leaves: a neutral consumer bridges once per stream
      try
        asyncStreamContract(engine) shouldBe AsyncStreamContract.expected.copy(
          endpointQueryVerbatim = false,
          neutralBridges = 2,
          downloadPlan = "native(pekko) -> mapError"
        )
      finally engine.close()
    }

    "be discovered via ServiceLoader with the expected id and capabilities" in {
      val providers = WSClientEngineRegistry.providers

      providers.map(_.engineId) shouldBe Seq(expectedEngineId)
      providers.head.capabilities should contain allOf (
        EngineCapability.InputStreaming,
        EngineCapability.OutputStreaming,
        EngineCapability.Multipart
      )
    }

    "create a working engine that can GET and POST JSON, and close idempotently" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val getResponse = Await.result(
          engine.execGETRich(site, "ping").map(engine.getResponseOrError),
          30.seconds
        )
        (getResponse.json \ "status").get shouldBe JsString("ok")
        (getResponse.json \ "method").get shouldBe JsString("GET")

        val postResponse = Await.result(
          engine
            .execPOSTRich(
              site,
              "items",
              bodyParams = Seq("name" -> Some(JsString("John")))
            )
            .map(engine.getResponseOrError),
          30.seconds
        )
        (postResponse.json \ "method").get shouldBe JsString("POST")
        (postResponse.json \ "contentType").get shouldBe JsString("application/json")
        Json.parse((postResponse.json \ "body").get.as[String]) shouldBe Json.obj(
          "name" -> "John"
        )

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
      // a quote or CR/LF in a file key or data-part name used to drop the part's
      // Content-Disposition (no name at all). pekko-http renders FILE names itself, safely:
      // unsafe characters become '?', the original travels RFC 5987-encoded in filename*
      val expected = MultipartInjection.expected.updated(
        1,
        ReceivedPart(
          1,
          Nil,
          Seq(
            "filename" -> "a?; name=?x??X-Injected: 1????P",
            "filename*" -> "UTF-8''a%22%3B%20name%3D%22x%0D%0AX-Injected%3A%201%0D%0A%0D%0AP",
            "name" -> "file"
          ),
          MultipartInjection.FileContent
        )
      )
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try
        Seq(false, true).foreach { useInMemoryBody =>
          withClue(s"useInMemoryBody = $useInMemoryBody: ") {
            multipartInjection(engine, useInMemoryBody) shouldBe expected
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

    "give the same responses, status handling and failures through its calls (AsyncCall)" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      try io.cequence.wsclient.testkit.TestServers.callTwins(engine) shouldBe empty
      finally engine.close()
    }

    "be discovered and work on a thread whose context class loader cannot see ws-client" in {
      io.cequence.wsclient.testkit.TestServers
        .foreignContextClassLoader(expectedEngineId) shouldBe empty
    }

    "fail a call whose response stalls after the headers within the request / read timeout" in {
      // up to 1.1.4 the jdk and sttp engines hung forever: java.net.http's HttpRequest.timeout
      // stops at the response headers (pekko-http streams: bounded only by pekko's own client idle-timeout, not checked)
      val result = stalledBody(checkStream = false)(settings =>
        WSClientEngineRegistry(settings, Some(expectedEngineId))
      )

      result.nonStreamed shouldBe a[Left[_, _]]
      result.nonStreamedMs should be < 6000L
      result.streamed.foreach(_ shouldBe a[Left[_, _]])
      result.streamedMs.foreach(_ should be < 6000L)
    }

    "not queue other sites' calls behind one site's slow calls (pekko-http's 4-connection pool)" in {
      // up to 1.1.4 the engine kept pekko-http's default of 4 connections per host: a 5th call
      // to the host waited for one of the first four to finish
      val arrivals = new java.util.concurrent.ConcurrentLinkedQueue[java.lang.Long]()
      val slow: HttpExchange => Unit = { exchange =>
        arrivals.add(System.nanoTime())
        Thread.sleep(2000)
        respond(exchange, 200, "{}")
      }
      withServer("/" -> slow) { port =>
        val engine = WSClientEngineRegistry(
          TransportSettings(Timeouts(requestTimeout = Some(20000))),
          Some(expectedEngineId)
        )
        try {
          val siteA =
            SiteBinding(s"http://localhost:$port", WsRequestContext(Seq("X-Site" -> "a")))
          val siteB =
            SiteBinding(s"http://localhost:$port", WsRequestContext(Seq("X-Site" -> "b")))
          val calls =
            (1 to 5).map(i => engine.execGETRich(siteA, s"slow/a$i")) :+
              engine.execGETRich(siteB, "slow/b1")
          Await
            .result(Future.sequence(calls), 30.seconds)
            .map(_.status.code)
            .toSet shouldBe Set(200)

          val times = arrivals.toArray.map(_.asInstanceOf[java.lang.Long].longValue).sorted
          times.length shouldBe 6
          // all six in flight at once - not two waves 2 s apart
          (times.last - times.head) / 1000000L should be < 1500L
        } finally engine.close()
      }
    }

    "abort a response that arrives after the request timeout instead of reading it to its end" in {
      // up to 1.1.4 a late response was drained (discardBytes): an SSE generation the caller had
      // given up on was read to its last event, holding a pooled connection meanwhile
      val server = new java.net.ServerSocket(0)
      val writeFailed = new java.util.concurrent.CountDownLatch(1)
      val thread = new Thread(new Runnable {
        override def run(): Unit = {
          val socket = server.accept()
          try {
            val in = new java.io.BufferedReader(
              new java.io.InputStreamReader(socket.getInputStream, "UTF-8")
            )
            var line = in.readLine()
            while (line != null && line.nonEmpty) line = in.readLine()
            Thread.sleep(1500) // headers only after the client's 1 s request timeout
            val out = socket.getOutputStream
            out.write(
              "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
                .getBytes("UTF-8")
            )
            (1 to 80).foreach { _ =>
              out.write("9\r\ndata: x\n\n\r\n".getBytes("UTF-8"))
              out.flush()
              Thread.sleep(100)
            }
          } catch {
            case _: java.io.IOException => writeFailed.countDown()
          } finally socket.close()
        }
      })
      thread.setDaemon(true)
      thread.start()

      val engine = WSClientEngineRegistry(
        TransportSettings(Timeouts(requestTimeout = Some(1000))),
        Some(expectedEngineId)
      )
      try {
        val result = Await.ready(
          engine.execGETRich(SiteBinding(s"http://localhost:${server.getLocalPort}"), "late"),
          30.seconds
        )
        result.value.get.failed.get shouldBe a[CequenceWSTimeoutException]
        // the client closed the connection soon after the late headers (the server would
        // otherwise write for 8 s)
        writeFailed.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      } finally {
        engine.close()
        server.close()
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
              "ping?api-version=2024-02-01",
              params = Seq("tag" -> Some("value"))
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        val query = (response.json \ "query").get.as[String]
        query should include("api-version=2024-02-01")
        query should include("tag=value")

        engine.close()
      }
    }

    "honor a Content-Type passed via extraHeaders" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:$port")

        val response = Await.result(
          engine
            .execPOSTRich(
              site,
              "items",
              bodyParams = Seq("name" -> Some(JsString("John"))),
              extraHeaders = Seq("Content-Type" -> "application/xml")
            )
            .map(engine.getResponseOrError),
          30.seconds
        )

        (response.json \ "contentType").get.as[String] should startWith("application/xml")

        engine.close()
      }
    }

    "POST an in-memory multipart body with a Content-Length" in {
      withEchoServer { port =>
        val file = java.io.File.createTempFile("ws-client-pekko-http-test", ".txt")
        file.deleteOnExit()
        val writer = new java.io.PrintWriter(file)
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
        body should include("test")

        engine.close()
      }
    }

    "stream a request body via StreamedEngineRegistry.inputStreamed" in {
      withEchoServer { port =>
        val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.inputStreamed(
          TransportSettings(),
          Some(expectedEngineId)
        )
        val site = SiteBinding(s"http://localhost:$port")

        val source = org.apache.pekko.stream.scaladsl.Source(
          List(
            org.apache.pekko.util.ByteString("hello-"),
            org.apache.pekko.util.ByteString("stream")
          )
        )

        val response = Await.result(
          engine
            .execPOSTSourceRich(site, "upload", source = source)
            .map(engine.getResponseOrError),
          30.seconds
        )
        (response.json \ "body").get shouldBe JsString("hello-stream")

        engine.close()
      }
    }

    "ignore SSE comment frames (keep-alives such as OpenRouter's ': OPENROUTER PROCESSING')" in {
      withServer("/events" -> sse(sseBodyWithComments)) { port =>
        val runSystem = org.apache.pekko.actor.ActorSystem("stream-spec-runner")
        try {
          val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET")
              .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
                org.apache.pekko.stream.Materializer(runSystem)
              ),
            30.seconds
          )

          events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

          engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "stream CRLF-terminated SSE with comment frames and data: without a space (framingDelimiter)" in {
      val body =
        ": OPENROUTER PROCESSING\r\n\r\ndata: {\"i\":1}\r\n\r\ndata:{\"i\":2}\r\n\r\ndata: [DONE]\r\n\r\n"
      withServer("/events" -> sse(body)) { port =>
        val runSystem = org.apache.pekko.actor.ActorSystem("stream-spec-runner")
        try {
          val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET", framingDelimiter = "\r\n\r\n")
              .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
                org.apache.pekko.stream.Materializer(runSystem)
              ),
            30.seconds
          )

          events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

          engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "stream SSE JSON events via StreamedEngineRegistry" in {
      withServer("/events" -> sse(sseBody)) { port =>
        val runSystem = org.apache.pekko.actor.ActorSystem("stream-spec-runner")
        try {
          val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET")
              .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
                org.apache.pekko.stream.Materializer(runSystem)
              ),
            30.seconds
          )

          events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

          engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "fail a stream on a non-2xx status instead of parsing the error page" in {
      withServer("/events" -> { exchange =>
        respond(exchange, 401, """{"error":"invalid api key"}""")
      }) { port =>
        val runSystem = org.apache.pekko.actor.ActorSystem("stream-error-spec-runner")
        try {
          val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val failure = Await.result(
            engine
              .execJsonStream(SiteBinding(s"http://localhost:$port"), "events", "POST")
              .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
                org.apache.pekko.stream.Materializer(runSystem)
              )
              .failed,
            30.seconds
          )

          failure shouldBe a[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
          val statusError =
            failure.asInstanceOf[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
          statusError.statusCode shouldBe 401
          statusError.body should include("invalid api key")
          failure.getMessage should include("HTTP 401")
          failure.getMessage should include("invalid api key")

          engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "map a DNS resolution failure to CequenceWSUnknownHostException on a streamed call too" in {
      // pekko-http reports it as a StreamTcpException CAUSED BY the UnknownHostException (the
      // unary path classifies on the cause chain - the stream path must too). A host of its
      // own: pekko-http's host pool keeps retrying a dead host for a while
      val runSystem = org.apache.pekko.actor.ActorSystem("stream-dns-spec-runner")
      try {
        val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
          TransportSettings(),
          Some(expectedEngineId)
        )
        val site = SiteBinding("http://nonexistent-host-ws-client-stream-test.invalid")

        val failure = Await.result(
          engine
            .execJsonStream(site, "events", "GET")
            .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
              org.apache.pekko.stream.Materializer(runSystem)
            )
            .failed,
          30.seconds
        )

        failure shouldBe a[CequenceWSUnknownHostException]
        // the backend's exception rides along as the cause
        (ThrowableUtil.hasCause(failure, classOf[java.net.UnknownHostException]) ||
          ThrowableUtil.hasCause(
            failure,
            classOf[java.nio.channels.UnresolvedAddressException]
          )) shouldBe true

        engine.close()
      } finally {
        runSystem.terminate()
        ()
      }
    }

    "expose the neutral Flow.Publisher contract (cold, [DONE]-terminated)" in {
      val requestCount = new java.util.concurrent.atomic.AtomicInteger(0)
      withServer("/events" -> sse(sseBody, requestCount)) { port =>
        val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
          TransportSettings(),
          Some(expectedEngineId)
        )
        val site = SiteBinding(s"http://localhost:${port}")

        // the same flavored engine also carries the backend-agnostic publisher contract
        val publisher = engine.execJsonStreamPublisher(site, "events", "GET")

        Thread.sleep(200)
        requestCount.get() shouldBe 0 // COLD: no request until the first subscribe

        // a plain Flow.Subscriber - no akka/pekko types involved on the consumer side
        val subscriber = new LatchedSubscriber[play.api.libs.json.JsValue]
        publisher.subscribe(subscriber)

        subscriber.awaitDone(30) shouldBe true
        requestCount.get() shouldBe 1
        subscriber.completed shouldBe true
        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))

        engine.close()
      }
    }

    "serve two sites through one engine, with correctly isolated auth headers" in {
      withEchoServer { portA =>
        withEchoServer { portB =>
          val testSystem = org.apache.pekko.actor.ActorSystem("pekko-http-engine-spec-sites")
          try {
            val engine = PekkoHttpWSClientEngine()(testSystem, testSystem.dispatcher)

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

            // close() on a caller-supplied (non-owned) system is a deliberate no-op - the
            // system, and any sibling site still using this engine, are left alone
            engine.close()
            noException should be thrownBy engine.close()
            noException should be thrownBy Await.result(
              engine.execGETRich(siteA, "ping"),
              30.seconds
            )
          } finally {
            testSystem.terminate()
            ()
          }
        }
      }
    }

    "terminate its dedicated actor system when the provider's engine is closed" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PekkoHttpWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

        Await.result(engine.execGETRich(site, "ping"), 30.seconds)

        engine.close()
        noException should be thrownBy engine.close()

        // the dedicated actor system the provider created for this engine is actually
        // terminated - not just the pool shutdown fired-and-forgotten
        Await.ready(engine.system.whenTerminated, 10.seconds)
      }
    }

    "copy() with reuseExecContext=true (default) shares this engine's actor system" in {
      withEchoServer { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PekkoHttpWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

        val copy = engine.copy()

        copy.system should be theSameInstanceAs engine.system

        val response = Await.result(
          copy.execGETRich(site, "ping").map(copy.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")

        // the copy does NOT own the shared system - close() is a deliberate no-op, leaving
        // both the system and the original engine fully functional
        copy.close()
        noException should be thrownBy copy.close()
        noException should be thrownBy Await.result(
          engine.execGETRich(site, "ping"),
          30.seconds
        )

        engine.close()
      }
    }

    "copy(transportSettings) honors the new settings independent of the original" in {
      withServer("/" -> slowOk(1000)) { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PekkoHttpWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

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
          .asInstanceOf[PekkoHttpWSClientEngine]
        val site = SiteBinding(s"http://localhost:$port")

        val independentCopy = engine.copy(reuseExecContext = false)

        independentCopy.system should not be theSameInstanceAs(engine.system)

        val isDaemon = Await.result(
          Future(Thread.currentThread().isDaemon)(independentCopy.ec),
          10.seconds
        )
        isDaemon shouldBe true

        val response = Await.result(
          independentCopy.execGETRich(site, "ping").map(independentCopy.getResponseOrError),
          30.seconds
        )
        (response.json \ "status").get shouldBe JsString("ok")

        // closing the copy terminates ONLY its own (newly-created) system
        independentCopy.close()
        Await.ready(independentCopy.system.whenTerminated, 10.seconds)

        noException should be thrownBy Await.result(
          engine.execGETRich(site, "ping"),
          30.seconds
        )

        engine.close()
      }
    }

    "copy(reuseExecContext = false) on a caller-supplied (apply-created) engine throws" in {
      val testSystem =
        org.apache.pekko.actor.ActorSystem("pekko-http-engine-spec-copy-throws")
      try {
        val engine = PekkoHttpWSClientEngine()(testSystem, testSystem.dispatcher)

        a[CequenceWSException] should be thrownBy engine.copy(reuseExecContext = false)

        engine.close()
      } finally {
        testSystem.terminate()
        ()
      }
    }

    "a copy still streams SSE, with a static return type of PekkoHttpWSClientEngine" in {
      withServer("/events" -> sse(sseBody)) { port =>
        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PekkoHttpWSClientEngine]

        // no cast needed: engine.copy() is statically typed as PekkoHttpWSClientEngine, so
        // its streaming methods (mixed in via WSClientOutputStreamExtraPekko) are available
        // directly
        val copy: PekkoHttpWSClientEngine = engine.copy()
        val site = SiteBinding(s"http://localhost:${port}")

        val events = Await.result(
          copy
            .execJsonStream(site, "events", "GET")
            .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)(
              org.apache.pekko.stream.Materializer(copy.system)
            ),
          30.seconds
        )

        events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

        copy.close()
        engine.close()
      }
    }

    "preserve the exact casing of a custom HTTP method on raw streams while upper-casing standard ones" in {
      val methodsSeen = new java.util.concurrent.CopyOnWriteArrayList[String]()
      withServer("/custom" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        methodsSeen.add(exchange.getRequestMethod)
        respond(exchange, 200, "ok", "text/plain")
      }) { port =>
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        try {
          val site = SiteBinding(s"http://127.0.0.1:$port")
          Await
            .result(
              engine.execRawAsyncStream(site, "custom", "Notify").runToBytes(),
              10.seconds
            )
            .utf8String shouldBe "ok"
          Await
            .result(engine.execRawAsyncStream(site, "custom", "post").runToBytes(), 10.seconds)
            .utf8String shouldBe "ok"
          methodsSeen.toArray.toList shouldBe List("Notify", "POST")
        } finally engine.close()
      }
    }
  }
}
