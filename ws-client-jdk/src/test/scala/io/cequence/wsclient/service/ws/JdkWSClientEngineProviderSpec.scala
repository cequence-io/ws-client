package io.cequence.wsclient.service.ws

import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import io.cequence.wsclient.domain.{
  CequenceWSException,
  CequenceWSTimeoutException,
  CequenceWSUnknownHostException,
  SimpleRichResponse,
  SiteBinding,
  StatusData,
  WsRequestContext
}
import io.cequence.wsclient.service.spi.{
  EngineCapability,
  HttpVersion,
  TransportSettings,
  WSClientEngineRegistry
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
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
  proxyConnectReply,
  respond,
  sse,
  withDumbProxy,
  withEchoServer,
  withServer
}
import play.api.libs.json.{JsString, JsValue, Json}

import java.io.{File, PrintWriter}
import java.net.InetSocketAddress
import scala.concurrent.Await
import scala.concurrent.duration._

class JdkWSClientEngineProviderSpec extends AnyWordSpec with Matchers {

  implicit private val ec: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.global

  private val expectedEngineId = "jdk"

  s"$expectedEngineId provider" should {

    "tell by the key exchange probe whether a client offers X25519MLKEM768 (both ways)" in {
      import io.cequence.wsclient.testkit.TestServers.{
        keyExchangeProbeWith,
        setNamedGroups,
        tlsSupportsGroup,
        X25519MLKEM768
      }
      import java.net.URI
      import java.net.http.{HttpClient, HttpRequest, HttpResponse}
      import scala.concurrent.Future

      assume(
        tlsSupportsGroup(X25519MLKEM768),
        s"this JDK's TLS has no $X25519MLKEM768"
      )
      def get(client: HttpClient)(url: String): Future[Any] =
        Future(
          client.send(
            HttpRequest.newBuilder(URI.create(url)).build(),
            HttpResponse.BodyHandlers.discarding()
          )
        )

      // the JDK's defaults offer the hybrid first
      keyExchangeProbeWith(X25519MLKEM768)(get(HttpClient.newHttpClient())).verdict shouldBe
        Right(())

      // a client restricted to the classical groups does not - a plain SSLSocket: java.net.http
      // drops the named groups of the SSLParameters it is given on JDK 25 (25.0.5), JDK 27
      // applies them
      def classicalGet(url: String): Future[Any] = Future {
        val uri = URI.create(url)
        val context = javax.net.ssl.SSLContext.getInstance("TLS")
        context.init(null, null, null)
        val socket = context.getSocketFactory
          .createSocket(uri.getHost, uri.getPort)
          .asInstanceOf[javax.net.ssl.SSLSocket]
        try {
          val parameters = socket.getSSLParameters
          setNamedGroups(parameters, Seq("x25519", "secp256r1"))
          socket.setSSLParameters(parameters)
          socket.startHandshake()
        } finally socket.close()
      }
      val probe = keyExchangeProbeWith(X25519MLKEM768)(classicalGet)
      probe.noCommonGroup shouldBe true
      probe.verdict.isLeft shouldBe true
    }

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

    "drop only the refused headers java.net.http derives itself (never e.g. Referer)" in {

      JdkRestrictedHeaders.isRestricted("Host") shouldBe true

      JdkRestrictedHeaders.isRestricted("content-length") shouldBe true

      JdkRestrictedHeaders.isRestricted("Referer") shouldBe false

      JdkRestrictedHeaders.isRestricted("X-Api-Key") shouldBe false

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
      try asyncStreamContract(engine) shouldBe AsyncStreamContract.expected
      finally engine.close()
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

    "not pull body bytes or arm the idle timeout before response.body is read" in {
      val readTimeoutMs = 300
      val chunksWritten = new java.util.concurrent.atomic.AtomicInteger(0)
      val allowBody = new java.util.concurrent.CountDownLatch(1)
      val engine = WSClientEngineRegistry.outputStreamed(
        TransportSettings(timeouts = Timeouts(readTimeout = Some(readTimeoutMs))),
        Some(expectedEngineId)
      )
      try
        withServer(
          "/slowstart" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            exchange.getResponseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(200, 0)
            exchange.getResponseBody.flush()
            allowBody.await(10, java.util.concurrent.TimeUnit.SECONDS)
            val out = exchange.getResponseBody
            out.write("after-pause".getBytes("UTF-8"))
            out.close()
          },
          "/eager" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            exchange.getResponseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.getResponseBody
            val chunk = Array.fill[Byte](16 * 1024)('x'.toByte)
            try {
              var i = 0
              while (i < 64) {
                out.write(chunk)
                out.flush()
                chunksWritten.incrementAndGet()
                i += 1
              }
            } catch {
              case _: java.io.IOException => ()
            } finally scala.util.Try(exchange.close())
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")

          // pause longer than readTimeout after head arrival before touching response.body
          val resp = Await.result(
            engine.execStreamRichCall(site, endPoint = "slowstart", method = "GET").toFuture,
            10.seconds
          )
          resp.status.code shouldBe 200
          Thread.sleep(readTimeoutMs + 200L)
          allowBody.countDown()
          Await
            .result(resp.body.get.runToBytes(), 10.seconds)
            .utf8String shouldBe "after-pause"

          // discarding an eager stream without reading body aborts promptly
          val eager = Await.result(
            engine.execStreamRichCall(site, endPoint = "eager", method = "GET").toFuture,
            10.seconds
          )
          eager.status.code shouldBe 200
          eager.discard()
        }
      finally engine.close()
    }

    "abort the connection when execStreamRichCall is cancelled during a slow non-2xx error body" in {
      val firstChunkSent = new java.util.concurrent.CountDownLatch(1)
      val serverAborted = new java.util.concurrent.atomic.AtomicBoolean(false)
      val serverDone = new java.util.concurrent.CountDownLatch(1)
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try
        withServer(
          "/slow503" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            try {
              exchange.getResponseHeaders.add("Content-Type", "text/plain")
              exchange.sendResponseHeaders(503, 0)
              val out = exchange.getResponseBody
              val chunk = Array.fill[Byte](256)('e'.toByte)
              var i = 0
              while (i < 40) {
                out.write(chunk)
                out.flush()
                if (i == 0) firstChunkSent.countDown()
                Thread.sleep(100)
                i += 1
              }
              out.close()
            } catch {
              case _: java.io.IOException => serverAborted.set(true)
            } finally {
              scala.util.Try(exchange.close())
              serverDone.countDown()
            }
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val run =
            engine.execStreamRichCall(site, endPoint = "slow503", method = "GET").run()
          firstChunkSent.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          run.cancel()
          val cancelled = scala.util.Try(Await.result(run.result, 10.seconds))
          cancelled.failed.get shouldBe a[java.util.concurrent.CancellationException]
          serverDone.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          serverAborted.get() shouldBe true
        }
      finally engine.close()
    }

    "abort the connection when execRawAsyncStream is cancelled before the response head arrives" in {
      val requestArrived = new java.util.concurrent.CountDownLatch(1)
      val releaseHead = new java.util.concurrent.CountDownLatch(1)
      val serverAborted = new java.util.concurrent.atomic.AtomicBoolean(false)
      val serverDone = new java.util.concurrent.CountDownLatch(1)
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      try
        withServer(
          "/latehead" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            requestArrived.countDown()
            releaseHead.await(5, java.util.concurrent.TimeUnit.SECONDS)
            try {
              exchange.getResponseHeaders.add("Content-Type", "application/octet-stream")
              exchange.sendResponseHeaders(200, 0)
              val out = exchange.getResponseBody
              val chunk = Array.fill[Byte](16 * 1024)('a'.toByte)
              var i = 0
              while (i < 300) {
                out.write(chunk)
                out.flush()
                Thread.sleep(10)
                i += 1
              }
              out.close()
            } catch {
              case _: java.io.IOException => serverAborted.set(true)
            } finally {
              scala.util.Try(exchange.close())
              serverDone.countDown()
            }
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val run = engine.execRawAsyncStream(site, "latehead", "GET").run(_ => ())
          requestArrived.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          run.cancel()
          Thread.sleep(100)
          releaseHead.countDown()
          serverDone.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          serverAborted.get() shouldBe true
        }
      finally engine.close()
    }

    "not count a slow subscriber's blocking onNext as upstream idle time" in {
      val firstConsumed, secondConsumed = new java.util.concurrent.CountDownLatch(1)
      val engine = WSClientEngineRegistry.outputStreamed(
        TransportSettings(
          timeouts = Timeouts(readTimeout = Some(1000), requestTimeout = Some(5000))
        ),
        Some(expectedEngineId)
      )
      try
        withServer(
          "/slowconsumer" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            exchange.getResponseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.getResponseBody
            out.write("first".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            out.flush()
            firstConsumed.await(5, java.util.concurrent.TimeUnit.SECONDS)
            out.write("-second".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            out.flush()
            secondConsumed.await(5, java.util.concurrent.TimeUnit.SECONDS)
            // idle for less than the timeout, but for more than it with the subscriber's 900 ms
            Thread.sleep(400)
            out.write("-third".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            out.flush()
            out.close()
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val chunks = new java.util.concurrent.CopyOnWriteArrayList[String]()
          val error = new java.util.concurrent.atomic.AtomicReference[Throwable]()
          val done = new java.util.concurrent.CountDownLatch(1)
          engine
            .execRawStreamPublisher(site, "slowconsumer", "GET", None, Nil, Nil, Nil)
            .subscribe(new java.util.concurrent.Flow.Subscriber[java.nio.ByteBuffer] {
              // all at once: demand that appears again would restart the idle clock
              override def onSubscribe(s: java.util.concurrent.Flow.Subscription): Unit =
                s.request(Long.MaxValue)
              override def onNext(buf: java.nio.ByteBuffer): Unit = {
                val arr = new Array[Byte](buf.remaining())
                buf.get(arr)
                chunks.add(new String(arr, java.nio.charset.StandardCharsets.UTF_8))
                // blocks on the second chunk: the first may arrive within onSubscribe, before the
                // idle timer is started
                if (firstConsumed.getCount > 0) firstConsumed.countDown()
                else if (secondConsumed.getCount > 0) {
                  Thread.sleep(900)
                  secondConsumed.countDown()
                }
              }
              override def onError(t: Throwable): Unit = {
                error.set(t)
                done.countDown()
              }
              override def onComplete(): Unit = done.countDown()
            })
          done.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          Option(error.get()) shouldBe None
          chunks.toArray.mkString shouldBe "first-second-third"
        }
      finally engine.close()
    }

    "stop the idle timer without a late onError when a raw stream subscriber throws in onNext" in {
      val serverDone = new java.util.concurrent.CountDownLatch(1)
      val engine = WSClientEngineRegistry.outputStreamed(
        TransportSettings(
          timeouts = Timeouts(readTimeout = Some(250), requestTimeout = Some(5000))
        ),
        Some(expectedEngineId)
      )
      try
        withServer(
          "/throwsub" -> { (exchange: HttpExchange) =>
            exchange.getRequestBody.readAllBytes()
            try {
              exchange.getResponseHeaders.add("Content-Type", "text/plain")
              exchange.sendResponseHeaders(200, 0)
              val out = exchange.getResponseBody
              out.write("boom".getBytes(java.nio.charset.StandardCharsets.UTF_8))
              out.flush()
              Thread.sleep(1500)
              out.close()
            } catch {
              case _: java.io.IOException => ()
            } finally {
              scala.util.Try(exchange.close())
              serverDone.countDown()
            }
          }
        ) { port =>
          val site = SiteBinding(s"http://127.0.0.1:$port")
          val threw = new java.util.concurrent.CountDownLatch(1)
          val errors = new java.util.concurrent.atomic.AtomicInteger(0)
          engine
            .execRawStreamPublisher(site, "throwsub", "GET", None, Nil, Nil, Nil)
            .subscribe(new java.util.concurrent.Flow.Subscriber[java.nio.ByteBuffer] {
              override def onSubscribe(s: java.util.concurrent.Flow.Subscription): Unit =
                s.request(Long.MaxValue)
              override def onNext(buf: java.nio.ByteBuffer): Unit = {
                threw.countDown()
                throw new RuntimeException("subscriber failure")
              }
              override def onError(t: Throwable): Unit = {
                errors.incrementAndGet()
                ()
              }
              override def onComplete(): Unit = ()
            })
          threw.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
          // wait well past the 250 ms idle timeout: no late onError should arrive
          Thread.sleep(500)
          errors.get() shouldBe 0
        }
      finally engine.close()
    }

    "speak the configured HTTP version" in {
      // java.net.http defaults to HTTP/2: over plain http it offers an h2c upgrade
      def upgradeHeaderSent(settings: TransportSettings): Boolean = {
        val upgrade = new java.util.concurrent.atomic.AtomicReference[String]("")
        withServer("/" -> { (exchange: HttpExchange) =>
          upgrade.set(Option(exchange.getRequestHeaders.getFirst("Upgrade")).getOrElse(""))
          respond(exchange, 200, "{}")
        }) { port =>
          val engine = WSClientEngineRegistry(settings, Some(expectedEngineId))
          try
            Await.result(
              engine.execGETRich(SiteBinding(s"http://localhost:$port"), "v"),
              10.seconds
            )
          finally engine.close()
        }
        upgrade.get().contains("h2c")
      }

      upgradeHeaderSent(TransportSettings()) shouldBe true
      upgradeHeaderSent(TransportSettings(httpVersion = Some(HttpVersion.Http2))) shouldBe true
      upgradeHeaderSent(
        TransportSettings(httpVersion = Some(HttpVersion.Http11))
      ) shouldBe false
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
        (response.json \ "contentType").get shouldBe JsString("application/json")
        Json.parse((response.json \ "body").get.as[String]) shouldBe Json.obj("name" -> "John")

        engine.close()
      }
    }

    "POST a multipart body with repeated keys, under the file's base name" in {
      withEchoServer { port =>
        val file = File.createTempFile("ws-client-jdk-test", ".txt")
        file.deleteOnExit()
        val writer = new PrintWriter(file)
        writer.print("file-content")
        writer.close()

        val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
        val body = (Await
          .result(
            engine
              .execPOSTMultipartRich(
                SiteBinding(s"http://localhost:$port"),
                "upload",
                fileParams = Seq(("file", file, None)),
                bodyParams = Seq("tag" -> Some("first"), "tag" -> Some("second"))
              )
              .map(engine.getResponseOrError),
            30.seconds
          )
          .json \ "body").as[String]

        """name=tag\r\n""".r.findAllMatchIn(body).size shouldBe 2
        body should include("first")
        body should include("second")
        body should include(s"""filename="${file.getName}"""")
        body should not include file.getParent

        engine.close()
      }
    }

    "POST a multipart body" in {
      withEchoServer { port =>
        val file = File.createTempFile("ws-client-jdk-test", ".txt")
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
              bodyParams = Seq("purpose" -> Some("test"))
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
        body should include("""name="file"; filename="upload.txt"""")
        body should include("file-content")
        body should include("name=purpose")
        body should include("test")

        engine.close()
      }
    }

    "honor a caller-provided Content-Type without duplicating it" in {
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

        (response.json \ "contentTypes").get shouldBe JsString("application/xml")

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

    "fail an invalid request URL through the future / the stream, without the URL (its query may hold a key)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      val site = SiteBinding(
        "http://localhost:9",
        WsRequestContext(extraParams = Seq("api_key" -> "s3cr3t-key"))
      )

      // never thrown by the call itself
      val call = engine.execGETRich(site, "not a path")
      val failure = intercept[CequenceWSException](Await.result(call, 30.seconds))
      failure.getMessage should include("Invalid request URL")
      failure.getMessage should include("Illegal character in path at index")
      failure.getMessage should not include "s3cr3t-key"
      failure.getMessage should not include "api_key"

      val posted = engine.execPOSTRich(site, "not a path", bodyParams = Seq("a" -> None))
      intercept[CequenceWSException](Await.result(posted, 30.seconds))

      val subscriber = new LatchedSubscriber[JsValue]
      engine.execJsonStreamPublisher(site, "not a path", "POST").subscribe(subscriber)
      subscriber.awaitDone(30) shouldBe true
      subscriber.error.get shouldBe a[CequenceWSException]
      subscriber.error.get.getMessage should include("Invalid request URL")
      subscriber.error.get.getMessage should not include "s3cr3t-key"

      engine.close()
    }

    // an Error that Scala treats as fatal: without care it is thrown at the call, and a
    // stream's subscriber never hears of it
    "fail the future and the stream when building a request ends in a LinkageError" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      val site = SiteBinding(
        "http://localhost:9",
        requestContextFun = Some(() => throw new NoClassDefFoundError("com/example/Missing"))
      )

      val failure = intercept[CequenceWSException](
        Await.result(engine.execGETRich(site, "ping"), 30.seconds)
      )
      failure.getMessage should include("Cannot send the request: ")
      failure.getMessage should include("com/example/Missing")

      val subscriber = new LatchedSubscriber[JsValue]
      engine.execJsonStreamPublisher(site, "events", "GET").subscribe(subscriber)
      subscriber.awaitDone(30) shouldBe true
      subscriber.error.get.getMessage should include("Cannot send the request: ")

      val streamed = intercept[CequenceWSException](
        Await.result(engine.execRawAsyncStream(site, "events", "GET").runToSeq, 30.seconds)
      )
      streamed.getMessage should include("com/example/Missing")

      engine.close()
    }

    "fail a URL without a valid host without quoting it (java.net.http's check quotes it whole)" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      // '_' is not a host-name character: URI parses the authority as registry-based, no host
      val site = SiteBinding(
        "http://my_service.internal/api",
        WsRequestContext(extraParams = Seq("api_key" -> "s3cr3t-key"))
      )

      val failure = intercept[CequenceWSException](
        Await.result(engine.execGETRich(site, "items"), 30.seconds)
      )
      failure.getMessage should include("No valid host name")
      failure.getMessage should not include "s3cr3t-key"
      failure.getMessage should not include "my_service"

      val subscriber = new LatchedSubscriber[JsValue]
      engine.execJsonStreamPublisher(site, "items", "POST").subscribe(subscriber)
      subscriber.awaitDone(30) shouldBe true
      subscriber.error.get shouldBe a[CequenceWSException]
      subscriber.error.get.getMessage should include("No valid host name")
      subscriber.error.get.getMessage should not include "s3cr3t-key"

      engine.close()
    }

    "fail a refused connection with a described ConnectException - a site's recoverErrors on it still applies" in {
      val engine =
        WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
      val closedPort = io.cequence.wsclient.testkit.TestServers.closedPort()
      val site = SiteBinding(s"http://localhost:$closedPort")

      // buffered: still a ConnectException (as up to 1.2.0 and on the Play / pekko-http /
      // zio-http engines), now with a message, the original as its cause
      val refused = intercept[java.net.ConnectException](
        Await.result(engine.execGETRich(site, "ping"), 30.seconds)
      )
      refused.getMessage should include("cannot connect")
      refused.getMessage should not include "null"
      refused.getCause shouldBe a[java.net.ConnectException]

      val recovering = site.copy(recoverErrors = Some((_: String) => {
        case _: java.net.ConnectException =>
          SimpleRichResponse(None, StatusData(599, "connect-fallback"), Map.empty)
      }))
      Await.result(engine.execGETRich(recovering, "ping"), 30.seconds).status.message shouldBe
        "connect-fallback"

      // streamed: a CequenceWSException, the ConnectException as its cause
      val subscriber = new LatchedSubscriber[JsValue]
      engine.execJsonStreamPublisher(site, "events", "GET").subscribe(subscriber)
      subscriber.awaitDone(30) shouldBe true
      val streamFailure = subscriber.error.get
      streamFailure shouldBe a[CequenceWSException]
      streamFailure.getMessage should include("Cannot connect")
      streamFailure.getMessage should not include "null"
      streamFailure.getCause shouldBe a[java.net.ConnectException]

      engine.close()
    }

    "apply user recoverErrors to the normalized (Cequence) exception" in {
      val engine = WSClientEngineRegistry(TransportSettings(), Some(expectedEngineId))
      val site = SiteBinding(
        "http://nonexistent-host-ws-client-test.invalid",
        recoverErrors = Some((_: String) => { case _: CequenceWSUnknownHostException =>
          SimpleRichResponse(None, StatusData(599, "dns-fallback"), Map.empty)
        })
      )

      val response = Await.result(engine.execGETRich(site, "ping"), 30.seconds)
      response.status.code shouldBe 599
      response.status.message shouldBe "dns-fallback"

      engine.close()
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

    // ---------------------------------------------------------------------------
    // engine.copy() - a new engine with a client rebuilt from possibly-changed
    // TransportSettings, closed independently of the one it was copied from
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

        // closing the copy leaves the original working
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

    // ---------------------------------------------------------------------------
    // Output streaming via the backend-agnostic Flow.Publisher contract - consumed
    // with a hand-rolled java.util.concurrent.Flow.Subscriber: NO stream library
    // anywhere (this module cannot even reference akka/pekko - enforced at compile
    // time by its dependency set)
    // ---------------------------------------------------------------------------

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
      val requestCount = new java.util.concurrent.atomic.AtomicInteger(0)
      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/events",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            requestCount.incrementAndGet()
            val body =
              "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n".getBytes("UTF-8")
            exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.length)
            val os = exchange.getResponseBody
            os.write(body)
            os.close()
          }
        }
      )
      server.start()

      try {
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:${server.getAddress.getPort}")

        val publisher = engine.execJsonStreamPublisher(site, "events", "GET")

        // COLD contract: creating the publisher must not fire the request
        Thread.sleep(200)
        requestCount.get() shouldBe 0

        val subscriber = new LatchedSubscriber[JsValue]
        publisher.subscribe(subscriber)
        subscriber.awaitDone(30)

        requestCount.get() shouldBe 1
        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true
        subscriber.error shouldBe None

        // SINGLE-SHOT contract: a second subscriber is rejected
        val second = new LatchedSubscriber[JsValue]
        publisher.subscribe(second)
        second.awaitDone(5)
        second.error.map(_.getClass.getSimpleName) shouldBe Some("IllegalStateException")

        engine.close()
      } finally
        server.stop(0)
    }

    "stream SSE JSON events through a copy() of a streamed-capable engine" in {
      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/events",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            val body =
              "data: {\"i\":1}\n\ndata: {\"i\":2}\n\ndata: [DONE]\n\n".getBytes("UTF-8")
            exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.length)
            val os = exchange.getResponseBody
            os.write(body)
            os.close()
          }
        }
      )
      server.start()

      try {
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        // .copy() is narrowed by WSClientOutputStreamCore, so it keeps streaming capability
        val copyEngine = engine.copy()
        val site = SiteBinding(s"http://localhost:${server.getAddress.getPort}")

        val subscriber = new LatchedSubscriber[JsValue]
        copyEngine.execJsonStreamPublisher(site, "events", "GET").subscribe(subscriber)
        subscriber.awaitDone(30)

        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true
        subscriber.error shouldBe None

        copyEngine.close()
        engine.close()
      } finally
        server.stop(0)
    }

    "honor custom framing with strip prefix/suffix (Gemini style)" in {
      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/stream",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
            val body = "[{\"i\":1}\n,\r\n{\"i\":2}]\n,\r\n".getBytes("UTF-8")
            exchange.sendResponseHeaders(200, body.length)
            val os = exchange.getResponseBody
            os.write(body)
            os.close()
          }
        }
      )
      server.start()

      try {
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:${server.getAddress.getPort}")

        val subscriber = new LatchedSubscriber[JsValue]
        engine
          .execJsonStreamPublisher(
            site,
            "stream",
            "GET",
            framingDelimiter = "\n,\r\n",
            stripPrefix = Some("["),
            stripSuffix = Some("]")
          )
          .subscribe(subscriber)
        subscriber.awaitDone(30)

        subscriber.received shouldBe List(Json.obj("i" -> 1), Json.obj("i" -> 2))
        subscriber.completed shouldBe true

        engine.close()
      } finally
        server.stop(0)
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
        val statusError =
          subscriber.error.get
            .asInstanceOf[io.cequence.wsclient.domain.CequenceWSHttpStatusException]
        statusError.statusCode shouldBe 401
        statusError.body should include("invalid api key")
        subscriber.error.get.getMessage should include("HTTP 401")
        subscriber.error.get.getMessage should include("invalid api key")

        engine.close()
      }
    }

    "deliver raw bytes and stop after downstream cancellation" in {
      val server = HttpServer.create(new InetSocketAddress(0), 0)
      server.createContext(
        "/raw",
        new HttpHandler {
          override def handle(exchange: HttpExchange): Unit = {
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
          }
        }
      )
      server.start()

      try {
        val engine =
          WSClientEngineRegistry.outputStreamed(TransportSettings(), Some(expectedEngineId))
        val site = SiteBinding(s"http://localhost:${server.getAddress.getPort}")

        @volatile var receivedBytes = 0
        @volatile var cancelled = false
        val gotSome = new java.util.concurrent.CountDownLatch(1)

        engine
          .execRawStreamPublisher(site, "raw", "GET", None, Nil, Nil, Nil)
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
        // no further delivery after cancel
        receivedBytes shouldBe bytesAtCancel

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
