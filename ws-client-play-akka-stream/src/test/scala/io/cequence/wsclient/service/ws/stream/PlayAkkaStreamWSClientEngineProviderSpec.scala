package io.cequence.wsclient.service.ws.stream

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Sink
import com.sun.net.httpserver.HttpExchange
import io.cequence.wsclient.domain.{
  CequenceWSException,
  CequenceWSTimeoutException,
  SiteBinding
}
import io.cequence.wsclient.service.spi.{
  EngineCapability,
  StreamedEngineRegistry,
  TransportSettings,
  WSClientEngineRegistry
}
import io.cequence.wsclient.service.ws.Timeouts
import io.cequence.wsclient.testkit.{
  AsyncStreamContract,
  LatchedSubscriber,
  UnbuildableRequestContract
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
  echo,
  respond,
  sse,
  withServer
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsString, Json}

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

class PlayAkkaStreamWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "play-akka-stream"
  private val expectedBaseEngineId = "play-akka"

  private val sseBody = "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"

  // OpenRouter-style keep-alive comments while a slow model works, before and between events
  private val sseBodyWithComments =
    ": OPENROUTER PROCESSING\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":1}\n\n: OPENROUTER PROCESSING\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n"

  private val ping: HttpExchange => Unit = respond(_, 200, """{"status":"ok"}""")

  private val slowPing: HttpExchange => Unit = exchange => {
    Thread.sleep(1000)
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
        val runSystem = akka.actor.ActorSystem("native-leaf-spec")
        implicit val runMaterializer: akka.stream.Materializer =
          akka.stream.Materializer(runSystem)
        try {
          import io.cequence.wsclient.stream.SourceInterop._
          import io.cequence.wsclient.stream.StreamDiagnostics.counted
          import scala.concurrent.Await
          import scala.concurrent.duration._

          val site = io.cequence.wsclient.domain.SiteBinding(s"http://localhost:$port")
          val stream =
            engine.execJsonAsyncStream(site, "sse", "GET").map(json => (json \ "n").as[Int])
          stream.describe should startWith("native(akka)")
          Thread.sleep(100)
          requests.get() shouldBe 0 // cold

          val (source, bridges) = counted(stream.toSource)
          Await.result(source.runWith(akka.stream.scaladsl.Sink.seq), 30.seconds) shouldBe Seq(
            1,
            2
          )
          Await.result(source.runWith(akka.stream.scaladsl.Sink.seq), 30.seconds) shouldBe Seq(
            1,
            2
          )
          bridges.get shouldBe 0
          requests.get() shouldBe 2 // a request per run

          // raw bytes: the engine's own ByteString source, without a bridge
          val (raw, rawBridges) =
            counted(engine.execRawAsyncStream(site, "sse", "GET").toByteStringSource)
          Await.result(
            raw.runWith(akka.stream.scaladsl.Sink.fold(0)(_ + _.length)),
            30.seconds
          ) should be > 0
          rawBridges.get shouldBe 0

          // a download: its 404 preflight runs in akka streams too, so the body stays the
          // engine's own source - through a materializer of another actor system as well
          val (download, downloadBridges) = counted {
            val body = Await
              .result(AsyncStreamContract.streamedDownload(engine, site, "sse"), 30.seconds)
              .get
            body.describe shouldBe "native(akka) -> mapError"
            body.toByteStringSource
          }
          Await.result(
            download.runWith(akka.stream.scaladsl.Sink.fold(0)(_ + _.length)),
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
            // Play WS's client (AHC) adds a charset to a text/* Content-Type that has none - on
            // every request; the body is UTF-8 then
            io.cequence.wsclient.testkit.RichRequestContract.expectedStreaming.map {
              case ("PUT caller type", _) =>
                "PUT caller type" -> "PUT text/csv; charset=UTF-8 a,b\n1,2"
              case line => line
            }
          ) shouldBe empty
      finally engine.close()
    }

    "honor the AsyncStream contract (cold, framing, cancel, downloads, wire format)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      // the engine's streams are native leaves: a neutral consumer bridges once per stream
      try
        asyncStreamContract(engine) shouldBe AsyncStreamContract.expected
          .copy(neutralBridges = 2, downloadPlan = "native(akka) -> mapError")
      finally engine.close()
    }

    "be discovered alongside the base engine and win auto-selection" in {
      val providers = WSClientEngineRegistry.providers

      providers.map(_.engineId) shouldBe Seq(expectedEngineId, expectedBaseEngineId)
      providers.head.capabilities shouldBe Set(
        EngineCapability.InputStreaming,
        EngineCapability.OutputStreaming,
        EngineCapability.Multipart
      )

      WSClientEngineRegistry.provider().engineId shouldBe expectedEngineId
    }

    "ignore SSE comment frames (keep-alives such as OpenRouter's ': OPENROUTER PROCESSING')" in {
      withServer("/events" -> sse(sseBodyWithComments)) { port =>
        val runSystem = ActorSystem("stream-spec-runner")
        try {
          val engine = StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET")
              .runWith(Sink.seq)(akka.stream.Materializer(runSystem)),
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
        val runSystem = ActorSystem("stream-spec-runner")
        try {
          val engine = StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET", framingDelimiter = "\r\n\r\n")
              .runWith(Sink.seq)(akka.stream.Materializer(runSystem)),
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

    // Scala 3: Play WS 2.2.0-M2's own stream() buffers the whole body and cannot be cancelled
    "deliver a streamed body incrementally and abort the request when the stream is cancelled" in {
      val writes = new java.util.concurrent.atomic.AtomicInteger(0)
      val clientGone = new java.util.concurrent.CountDownLatch(1)

      // 30 events 100 ms apart; a failing write means the client closed the connection
      val slowEvents: HttpExchange => Unit = exchange => {
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.getResponseBody
        try {
          (1 to 30).foreach { i =>
            out.write(s"""data: {"i":$i}\n\n""".getBytes("UTF-8"))
            out.flush()
            writes.incrementAndGet()
            Thread.sleep(100)
          }
          out.close()
        } catch {
          case _: java.io.IOException => clientGone.countDown()
        }
      }

      withServer("/events" -> slowEvents) { port =>
        val runSystem = ActorSystem("stream-spec-incremental")
        try {
          val engine = StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")
          val started = System.nanoTime()

          val first = Await.result(
            engine
              .execRawStream(site, "events", "GET", None, Nil, Nil, Nil)
              .take(1)
              .runWith(Sink.head)(akka.stream.Materializer(runSystem)),
            30.seconds
          )
          val elapsedMs = (System.nanoTime() - started) / 1000000

          first.utf8String should startWith("""data: {"i":1}""")
          // the whole body takes 3 s; a buffering transport hands it over only then
          elapsedMs should be < 2000L
          clientGone.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          writes.get() should be < 30

          engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "stream SSE JSON events via StreamedEngineRegistry and close idempotently" in {
      withServer("/events" -> sse(sseBody)) { port =>
        val runSystem = ActorSystem("stream-spec-runner")
        try {
          val engine = StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val site = SiteBinding(s"http://localhost:${port}")

          val events = Await.result(
            engine
              .execJsonStream(site, "events", "GET")
              .runWith(Sink.seq)(
                akka.stream.Materializer(runSystem)
              ),
            30.seconds
          )

          events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

          engine.close()
          noException should be thrownBy engine.close()
        } finally {
          runSystem.terminate()
          ()
        }
      }
    }

    "run its owned actor system on daemon threads (leaked engines must not block JVM exit)" in {
      val engine =
        StreamedEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try {
        val systemThreads = Thread.getAllStackTraces.keySet.toArray
          .map(_.asInstanceOf[Thread])
          .filter(_.getName.startsWith(s"ws-client-$expectedEngineId"))
        systemThreads should not be empty
        all(systemThreads.map(_.isDaemon).toSeq) shouldBe true
      } finally
        engine.close()
    }

    "refuse to create a client after close() (close/first-use ordering)" in {
      val engine =
        StreamedEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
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

    "classify a stream's non-2xx status through the service's handleErrorCodes" in {
      withServer("/events" -> { exchange =>
        respond(exchange, 429, """{"error":"slow down"}""")
      }) { port =>
        val runSystem = akka.actor.ActorSystem("stream-classify-spec-runner")
        try {
          val streamingEngine =
            io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
              TransportSettings(),
              Some(expectedEngineId)
            )
          val service = new StreamingTestService(
            streamingEngine,
            SiteBinding(s"http://localhost:$port")
          )

          val failure = Await.result(
            service
              .execJsonStream("events", "POST")
              .runWith(akka.stream.scaladsl.Sink.seq)(akka.stream.Materializer(runSystem))
              .failed,
            30.seconds
          )

          failure shouldBe a[RateLimitedTestException]
          failure.getMessage shouldBe """429: {"error":"slow down"}"""

          streamingEngine.close()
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
        val runSystem = akka.actor.ActorSystem("stream-error-spec-runner")
        try {
          val engine = io.cequence.wsclient.service.spi.StreamedEngineRegistry.outputStreamed(
            TransportSettings(),
            Some(expectedEngineId)
          )
          val failure = Await.result(
            engine
              .execJsonStream(SiteBinding(s"http://localhost:$port"), "events", "POST")
              .runWith(akka.stream.scaladsl.Sink.seq)(
                akka.stream.Materializer(runSystem)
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

    "expose the neutral Flow.Publisher contract (cold, [DONE]-terminated)" in {
      val requestCount = new java.util.concurrent.atomic.AtomicInteger(0)
      withServer("/events" -> sse(sseBody, requestCount)) { port =>
        val engine = StreamedEngineRegistry.outputStreamed(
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

    "stream a request body via StreamedEngineRegistry.inputStreamed" in {
      withServer("/" -> echo) { port =>
        val engine = StreamedEngineRegistry.inputStreamed(
          TransportSettings(),
          Some(expectedEngineId)
        )
        val site = SiteBinding(s"http://localhost:${port}")

        val source = akka.stream.scaladsl.Source(
          List(akka.util.ByteString("hello-"), akka.util.ByteString("stream"))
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

    "share one engine across a plain-GET site and an SSE-streaming site" in {
      withServer("/ping" -> ping) { pingPort =>
        withServer("/events" -> sse(sseBody)) { eventsPort =>
          val system = ActorSystem("play-akka-stream-engine-sharing-spec")
          implicit val materializer: Materializer = Materializer(system)
          implicit val ec: ExecutionContext = system.dispatcher

          val engine = new PlayWSStreamClientEngine()
          try {
            // a plain (unary) site - shares the engine's client with the streaming site
            val pingSite = SiteBinding(s"http://localhost:${pingPort}")
            // a DIFFERENT site for the Source-typed streaming call, same shared engine
            val eventsSite = SiteBinding(s"http://localhost:${eventsPort}")

            val pingResponse = Await.result(
              engine.execGETRich(pingSite, "ping").map(engine.getResponseOrError),
              30.seconds
            )
            (pingResponse.json \ "status").get shouldBe JsString("ok")

            val events = Await.result(
              engine.execJsonStream(eventsSite, "events", "GET").runWith(Sink.seq),
              30.seconds
            )
            events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))
          } finally {
            engine.close()
            system.terminate()
            ()
          }
        }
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

    "fail a request it cannot build with that failure itself, the URL never in it" in {
      val engine =
        StreamedEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try UnbuildableRequestContract.problems(engine) shouldBe empty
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

    "copy() with reuseExecContext=true (default) shares this engine's actor system" in {
      withServer("/ping" -> ping) { port =>
        val engine = StreamedEngineRegistry
          .outputStreamed(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSStreamClientEngine]
        val site = SiteBinding(s"http://localhost:${port}")

        val copy = engine.copy()

        copy.materializer.system should be theSameInstanceAs engine.materializer.system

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

        val system = engine.materializer.system
        engine.close()
        Await.result(system.whenTerminated, 10.seconds)
      }
    }

    "copy(transportSettings) honors the new settings independent of the original" in {
      withServer("/ping" -> slowPing) { port =>
        val engine = StreamedEngineRegistry
          .outputStreamed(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSStreamClientEngine]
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
      withServer("/ping" -> ping) { port =>
        val engine = StreamedEngineRegistry
          .outputStreamed(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSStreamClientEngine]
        val site = SiteBinding(s"http://localhost:${port}")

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
        (response.json \ "status").get shouldBe JsString("ok")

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
      val testSystem = ActorSystem("play-akka-stream-engine-spec-copy-throws")
      try {
        val engine =
          PlayWSStreamClientEngine()(Materializer(testSystem), testSystem.dispatcher)

        a[CequenceWSException] should be thrownBy engine.copy(reuseExecContext = false)

        engine.close()
      } finally {
        testSystem.terminate()
        ()
      }
    }

    "a copy still streams SSE, with a static return type of PlayWSStreamClientEngine" in {
      withServer("/events" -> sse(sseBody)) { port =>
        val engine = StreamedEngineRegistry
          .outputStreamed(TransportSettings(), Some(expectedEngineId))
          .asInstanceOf[PlayWSStreamClientEngine]

        // no cast needed: engine.copy() is statically typed as PlayWSStreamClientEngine, so
        // its streaming methods (mixed in via WSClientOutputStreamExtraAkka) are available
        // directly
        val copy: PlayWSStreamClientEngine = engine.copy()
        val site = SiteBinding(s"http://localhost:${port}")

        val events = Await.result(
          copy.execJsonStream(site, "events", "GET").runWith(Sink.seq)(copy.materializer),
          30.seconds
        )
        events shouldBe Seq(Json.obj("i" -> 1), Json.obj("i" -> 2))

        copy.close()
        engine.close()
      }
    }
  }
}

// a service with its own error classification - what downstream clients do via handleErrorCodes
final class RateLimitedTestException(message: String) extends RuntimeException(message)

final class StreamingTestService(
  override protected val engine: io.cequence.wsclient.service.WSClientEngine
    with io.cequence.wsclient.service.WSClientOutputStreamExtraAkka,
  override protected val site: SiteBinding
)(
  implicit executionContext: scala.concurrent.ExecutionContext
) extends io.cequence.wsclient.service.WSClientWithEngineOutputStreamingBase[
      io.cequence.wsclient.service.WSClientEngine
        with io.cequence.wsclient.service.WSClientOutputStreamExtraAkka
    ] {
  protected type PEP = String
  protected type PT = String

  override protected implicit val ec: scala.concurrent.ExecutionContext = executionContext

  override protected def handleErrorCodes(
    httpCode: Int,
    message: String
  ): Nothing =
    throw new RateLimitedTestException(s"$httpCode: $message")
}
