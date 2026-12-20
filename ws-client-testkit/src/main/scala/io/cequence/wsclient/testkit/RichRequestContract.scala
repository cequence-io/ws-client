package io.cequence.wsclient.testkit

import com.sun.net.httpserver.HttpExchange
import io.cequence.wsclient.domain.{
  RequestBody,
  RichResponse,
  RichStreamResponse,
  SimpleRichResponse,
  SiteBinding,
  StatusData
}
import io.cequence.wsclient.service.{
  WSClientEngine,
  WSClientOutputStreamCore,
  WSClientWithEngineBase
}
import io.cequence.wsclient.stream.Bytes
import play.api.libs.json.{JsArray, JsNumber, JsString, Json}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * What an engine did with `execRich` / `execRichCall` / `execPATCHBodyRich` and - on an engine
 * with output streaming - `execStreamRichCall` (since 1.4.0), against an embedded server (see
 * [[RichRequestContract.run]]). Each line is `name -> observation`; each engine spec compares
 * them with [[RichRequestContract.expected]] / [[RichRequestContract.expectedStreaming]]
 * (adjusting what its HTTP library legitimately differs in).
 */
final case class RichRequestContract(lines: Seq[(String, String)]) {

  /** How these lines differ from `expected`: one message per differing or missing line. */
  def mismatches(expected: Seq[(String, String)]): Seq[String] = {
    val actual = lines.toMap
    val names = expected.map(_._1) ++ lines.map(_._1).filterNot(expected.map(_._1).contains)
    names.flatMap { name =>
      val want = expected.find(_._1 == name).map(_._2)
      val got = actual.get(name)
      if (want == got) None
      else Some(s"$name: expected ${want.getOrElse("(none)")}, got ${got.getOrElse("(none)")}")
    }
  }
}

object RichRequestContract {

  // every byte value
  private val AllBytes: Array[Byte] = (0 until 256).map(_.toByte).toArray

  // JSON as another library renders it: spacing and key order a play-json round trip would
  // change - sent byte for byte
  private val ForeignJson = "{ \"b\" : 1,\n  \"a\" : [ 1.50, \"\\u00e9\" ] }"

  val expected: Seq[(String, String)] = Seq(
    "POST text" -> s"POST application/json $ForeignJson",
    "PATCH array" -> "PATCH application/json [1,\"two\"]",
    "PATCH body rich" -> "PATCH application/json \"just a string\"",
    "DELETE binary" -> "DELETE application/octet-stream bytes intact",
    "DELETE no body" -> "DELETE - ",
    "PUT caller type" -> "PUT text/csv a,b\n1,2",
    "JSON caller type" -> "PATCH application/merge-patch+json {\"a\":null}",
    "GET" -> "GET - ",
    "POST empty" -> "POST - ",
    "patch lower case" -> "PATCH application/json {\"x\":1}",
    "execRich context thread" -> "caller-token",
    "execPATCHBodyRich context thread" -> "caller-token",
    "call" -> "POST text/plain; charset=UTF-8 per run",
    "call runs" -> "2",
    "GET with a body" -> "CequenceWSException: A GET request takes no body (given a text body).",
    "TRACE" -> ("CequenceWSException: Unsupported request method: TRACE " +
      "(one of GET, POST, PUT, PATCH, DELETE)."),
    // a service on the engine (on an engine without output streaming: the buffered body)
    "service rich" -> "PATCH application/octet-stream bytes intact",
    "service stream" -> "200 svc",
    "service stream 503" -> "503 None {\"error\":\"overloaded\"}",
    "service stream 206" -> "206 part",
    "service stream second run" -> "fails",
    "service stream recovered" -> "599 None recovered"
  )

  /** [[expected]] on an engine without output streaming. */
  val expectedBuffered: Seq[(String, String)] = expected ++ Seq(
    // the service's own execRichCall (and its execRich override) serves the request
    "service stream override" -> "applied"
  )

  val expectedStreaming: Seq[(String, String)] = expected ++ Seq(
    // the engine's stream serves the request: the service's execRich override does not apply
    "service stream override" -> "not applied",
    "stream 206" -> "206 part",
    "head before body" -> "200 s-1 text/event-stream",
    "body after head" -> "data: 1\n\n",
    "stream POST" -> s"200 $ForeignJson",
    "acceptable 404" -> "404 Some(not here)",
    "not acceptable 503" -> "503 None {\"error\":\"overloaded\"} 7",
    "prefix" -> "1000 truncated",
    "prefix aborted request" -> "true",
    "discard aborted request" -> "true",
    "short prefix" -> "5 whole",
    "cancel before head" -> "cancelled",
    "cancel aborted request" -> "true",
    "second body run" -> "fails",
    "stream GET with a body" -> "CequenceWSException",
    "stream recover refused parity" -> "599"
  )

  private final class ContractService(
    override protected val engine: WSClientEngine,
    override protected val site: SiteBinding
  )(
    implicit override protected val ec: ExecutionContext
  ) extends WSClientWithEngineBase[WSClientEngine] {
    override protected type PEP = String
    override protected type PT = String
    override protected def ownsEngine: Boolean = false

    // a service that adds a header to every execRich request (as a signing service would)
    override def execRich(
      endPoint: String,
      method: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      body: RequestBody,
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] =
      super.execRich(
        endPoint,
        method,
        endPointParam,
        params,
        body,
        extraHeaders :+ ("X-Signed" -> "yes"),
        acceptableStatusCodes
      )
  }

  /**
   * Runs the contract on `engine`, against an embedded server: the streaming lines too if the
   * engine streams.
   */
  def run(engine: WSClientEngine): RichRequestContract = {
    implicit val ec: ExecutionContext = ExecutionContext.global

    def await[T](f: Future[T]): T = Await.result(f, 30.seconds)

    val seen = new AtomicReference[String]("")
    val runs = new java.util.concurrent.atomic.AtomicInteger()
    val bodyReleased, lateArrived, releaseLateHead = new CountDownLatch(1)
    val prefixFinished, lateFinished, discardFinished = new CountDownLatch(1)
    val prefixAborted, lateAborted, discardAborted = new AtomicBoolean(false)

    def describe(
      method: String,
      contentType: Option[String],
      body: Array[Byte]
    ): String = {
      val text =
        if (java.util.Arrays.equals(body, AllBytes)) "bytes intact"
        else new String(body, "UTF-8")
      s"$method ${contentType.getOrElse("-")} $text"
    }

    def secondRunOutcome(f: => Future[Any]): String =
      Try(await(f)) match {
        case Failure(_: java.util.concurrent.TimeoutException) => "hangs"
        case Failure(_)                                        => "fails"
        case Success(_)                                        => "runs"
      }

    // writes until the client goes away (or `seconds` pass): whether it went away
    def writeUntilGone(
      exchange: HttpExchange,
      seconds: Int,
      chunk: Array[Byte]
    ): Boolean = {
      val out = exchange.getResponseBody
      try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong)
        while (System.nanoTime() < deadline) {
          out.write(chunk)
          out.flush()
          Thread.sleep(10)
        }
        false
      } catch {
        case _: java.io.IOException => true
      } finally Try(exchange.close())
    }

    val contexts: Seq[(String, HttpExchange => Unit)] = Seq(
      // records method, Content-Type and body
      "/echo" -> { exchange =>
        val body = exchange.getRequestBody.readAllBytes()
        val contentType = Option(exchange.getRequestHeaders.get("Content-Type")).map(values =>
          String.join(", ", values)
        )
        if (exchange.getRequestURI.getPath.endsWith("/run")) runs.incrementAndGet()
        seen.set(describe(exchange.getRequestMethod, contentType, body))
        TestServers.respond(exchange, 200, new String(body, "UTF-8"), "application/json")
      },
      // the head at once, the body only once the test saw the head
      "/held" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
        exchange.getResponseHeaders.add("Mcp-Session-Id", "s-1")
        exchange.sendResponseHeaders(200, 0)
        exchange.getResponseBody.flush()
        bodyReleased.await(20, TimeUnit.SECONDS)
        val out = exchange.getResponseBody
        out.write("data: 1\n\n".getBytes("UTF-8"))
        out.close()
      },
      "/missing" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        TestServers.respond(exchange, 404, "not here", "text/plain")
      },
      "/unavailable" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Retry-After", "7")
        TestServers.respond(exchange, 503, "{\"error\":\"overloaded\"}", "application/json")
      },
      "/big" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "application/octet-stream")
        exchange.sendResponseHeaders(200, 0)
        prefixAborted.set(writeUntilGone(exchange, 10, new Array[Byte](16 * 1024)))
        prefixFinished.countDown()
      },
      "/unread" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        discardAborted.set(writeUntilGone(exchange, 10, ":keepalive\n\n".getBytes("UTF-8")))
        discardFinished.countDown()
      },
      "/partial" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        TestServers.respond(exchange, 206, "part", "text/plain")
      },
      "/signed" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        val signed = Option(exchange.getRequestHeaders.getFirst("X-Signed")).isDefined
        TestServers.respond(
          exchange,
          200,
          if (signed) "applied" else "not applied",
          "text/plain"
        )
      },
      "/short" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        TestServers.respond(exchange, 200, "hello", "text/plain")
      },
      // holds the head until the test sees the request and cancels it
      "/late" -> { exchange =>
        exchange.getRequestBody.readAllBytes()
        lateArrived.countDown()
        try {
          releaseLateHead.await(15, TimeUnit.SECONDS)
          exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
          exchange.sendResponseHeaders(200, 0)
          lateAborted.set(writeUntilGone(exchange, 6, ":keepalive\n\n".getBytes("UTF-8")))
        } catch {
          case _: java.io.IOException => lateAborted.set(true)
        } finally lateFinished.countDown()
      }
    )

    def failure(f: => Future[Any]): String =
      Try(await(f)) match {
        case Failure(e) => s"${e.getClass.getSimpleName}: ${e.getMessage}"
        case Success(v) => s"succeeded: $v"
      }

    TestServers.withServer(contexts: _*) { port =>
      val site = SiteBinding(s"http://127.0.0.1:$port")

      def observe(request: => Future[Any]): String = {
        seen.set("(no request)")
        await(request)
        seen.get()
      }

      val lines = Seq.newBuilder[(String, String)]

      lines += "POST text" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "POST",
          body = RequestBody.jsonText(ForeignJson)
        )
      )
      lines += "PATCH array" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "PATCH",
          body = RequestBody.Json(JsArray(Seq(JsNumber(1), JsString("two"))))
        )
      )
      lines += "PATCH body rich" -> observe(
        engine.execPATCHBodyRich(site, "echo", body = JsString("just a string"))
      )
      lines += "DELETE binary" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "DELETE",
          body = RequestBody.Binary(Bytes(AllBytes))
        )
      )
      lines += "DELETE no body" -> observe(
        engine.execRich(site, endPoint = "echo", method = "DELETE")
      )
      lines += "PUT caller type" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "PUT",
          body = RequestBody.Text("a,b\n1,2"),
          extraHeaders = Seq("Content-Type" -> "text/csv")
        )
      )
      lines += "JSON caller type" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "PATCH",
          body = RequestBody.Json(Json.obj("a" -> play.api.libs.json.JsNull)),
          extraHeaders = Seq("Content-Type" -> "application/merge-patch+json")
        )
      )
      lines += "GET" -> observe(engine.execRich(site, endPoint = "echo", method = "GET"))
      lines += "POST empty" -> observe(
        engine.execRich(site, endPoint = "echo", method = "POST")
      )
      lines += "patch lower case" -> observe(
        engine.execRich(
          site,
          endPoint = "echo",
          method = "patch",
          body = RequestBody.Json(Json.obj("x" -> 1))
        )
      )
      // requestContextFun runs synchronously on the calling thread (ThreadLocal tokens)
      val threadToken = new ThreadLocal[String]()
      val ctxSite = SiteBinding(
        s"http://127.0.0.1:$port",
        requestContextFun = Some { () =>
          val tok = Option(threadToken.get()).getOrElse("MISSING")
          io.cequence.wsclient.domain
            .WsRequestContext(authHeaders = Seq("X-Thread-Tok" -> tok))
        }
      )
      val authSeen = new AtomicReference[String]("")
      TestServers.withServer(
        "/ctx" -> { exchange =>
          exchange.getRequestBody.readAllBytes()
          authSeen.set(
            Option(exchange.getRequestHeaders.getFirst("X-Thread-Tok")).getOrElse("-")
          )
          TestServers.respond(exchange, 200, "{}", "application/json")
        }
      ) { ctxPort =>
        val dynamicSite = ctxSite.copy(coreUrl = s"http://127.0.0.1:$ctxPort")
        threadToken.set("caller-token")
        try {
          val f1 = engine.execRich(
            dynamicSite,
            endPoint = "ctx",
            method = "POST",
            body = RequestBody.Text("{}")
          )
          threadToken.remove()
          await(f1)
          lines += "execRich context thread" -> authSeen.get()

          authSeen.set("")
          threadToken.set("caller-token")
          val f2 = engine.execPATCHBodyRich(dynamicSite, "ctx", body = Json.obj("k" -> 1))
          threadToken.remove()
          await(f2)
          lines += "execPATCHBodyRich context thread" -> authSeen.get()
        } finally threadToken.remove()
      }
      // lazy: a request per run, none before
      val call =
        engine.execRichCall(
          site,
          endPoint = "echo/run",
          method = "POST",
          body = RequestBody.Text("per run")
        )
      Thread.sleep(100)
      lines += "call" -> observe(call.toFuture.flatMap(_ => call.toFuture))
      lines += "call runs" -> runs.get().toString
      lines += "GET with a body" -> failure(
        engine.execRich(site, endPoint = "echo", method = "GET", body = RequestBody.Text("x"))
      )
      lines += "TRACE" -> failure(engine.execRich(site, endPoint = "echo", method = "TRACE"))

      val service = new ContractService(engine, site)
      lines += "service rich" -> observe(
        service.execRich("echo", "PATCH", body = RequestBody.Binary(Bytes(AllBytes)))
      )
      val serviceStream = await(
        service.execStreamRich("echo", "POST", body = RequestBody.Text("svc"))
      )
      lines += "service stream" -> s"${serviceStream.status.code} ${serviceStream.body.fold(
          "None"
        )(body => await(body.runToBytes()).utf8String)}"
      val serviceFailure = await(service.execStreamRich("unavailable", "GET"))
      lines += "service stream 503" ->
        s"${serviceFailure.status.code} ${serviceFailure.body} ${serviceFailure.status.message}"
      val partial = await(service.execStreamRich("partial", "GET"))
      lines += "service stream 206" -> s"${partial.status.code} ${partial.body.fold("None")(body => await(body.runToBytes()).utf8String)}"
      val serviceOnce = await(service.execStreamRich("short", "GET"))
      await(serviceOnce.body.get.runDrain)
      lines += "service stream second run" -> secondRunOutcome(serviceOnce.body.get.runDrain)
      // nothing listens on port 1: the site's recoverErrors answers
      val recovering = new ContractService(
        engine,
        SiteBinding(
          "http://127.0.0.1:1",
          recoverErrors = Some(_ => { case _: Throwable =>
            SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
          })
        )
      )
      val recovered = await(recovering.execStreamRich("x", "GET"))
      lines += "service stream recovered" ->
        s"${recovered.status.code} ${recovered.body} ${recovered.status.message}"
      val signed = await(service.execStreamRich("signed", "GET"))
      lines += "service stream override" -> signed.body.fold("None")(body =>
        await(body.runToBytes()).utf8String
      )

      engine match {
        case streaming: WSClientOutputStreamCore =>
          def stream(
            endPoint: String,
            method: String,
            body: RequestBody = RequestBody.Empty,
            acceptable: Seq[Int] = Seq(200)
          ): Future[RichStreamResponse] =
            streaming
              .execStreamRichCall(
                site,
                endPoint = endPoint,
                method = method,
                body = body,
                acceptableStatusCodes = acceptable
              )
              .toFuture

          def text(response: RichStreamResponse): String =
            response.body.fold("None")(body => await(body.runToBytes()).utf8String)

          // the call completes with the head while the server still holds the body back
          val held = Try(Await.result(stream("held", "POST"), 10.seconds))
          bodyReleased.countDown()
          lines += "head before body" -> (held match {
            case Success(response) =>
              Seq(
                response.status.code.toString,
                response.header("mcp-session-id").getOrElse("-"),
                response.header("CONTENT-TYPE").getOrElse("-")
              ).mkString(" ")
            case Failure(e) => s"${e.getClass.getSimpleName}: ${e.getMessage}"
          })
          lines += "body after head" -> held.map(text).getOrElse("-")

          val posted = await(stream("echo", "POST", RequestBody.jsonText(ForeignJson)))
          lines += "stream POST" -> s"${posted.status.code} ${text(posted)}"

          val missing = await(stream("missing", "GET", acceptable = Seq(200, 404)))
          lines += "acceptable 404" ->
            s"${missing.status.code} ${missing.body.map(_ => text(missing))}"

          val unavailable = await(stream("unavailable", "GET"))
          lines += "not acceptable 503" -> Seq(
            unavailable.status.code.toString,
            unavailable.body.toString,
            unavailable.status.message,
            unavailable.header("retry-after").getOrElse("-")
          ).mkString(" ")

          val big = await(stream("big", "GET"))
          val prefix = await(big.body.get.runToBytesPrefix(1000))
          lines += "prefix" ->
            s"${prefix.bytes.length} ${if (prefix.truncated) "truncated" else "whole"}"
          prefixFinished.await(15, TimeUnit.SECONDS)
          lines += "prefix aborted request" -> prefixAborted.get().toString

          await(stream("unread", "GET")).discard()
          discardFinished.await(15, TimeUnit.SECONDS)
          lines += "discard aborted request" -> discardAborted.get().toString

          val partialStream =
            await(streaming.execStreamRich(site, endPoint = "partial", method = "GET"))
          lines += "stream 206" -> s"${partialStream.status.code} ${text(partialStream)}"

          val short = await(stream("short", "GET"))
          val shortPrefix = await(short.body.get.runToBytesPrefix(1000))
          lines += "short prefix" ->
            s"${shortPrefix.bytes.length} ${if (shortPrefix.truncated) "truncated" else "whole"}"

          // cancel only once the server has the request: before, there is nothing to abort
          val lateRun =
            streaming.execStreamRichCall(site, endPoint = "late", method = "GET").run()
          val arrived = lateArrived.await(15, TimeUnit.SECONDS)
          lateRun.cancel()
          val lateOutcome = Try(await(lateRun.result))
          releaseLateHead.countDown()
          lines += "cancel before head" -> (if (!arrived) "never arrived"
                                            else
                                              lateOutcome match {
                                                case Failure(
                                                      _: java.util.concurrent.CancellationException
                                                    ) =>
                                                  "cancelled"
                                                case Failure(e) => e.getClass.getSimpleName
                                                case Success(_) => "completed"
                                              })
          lateFinished.await(15, TimeUnit.SECONDS)
          lines += "cancel aborted request" -> lateAborted.get().toString

          val once = await(stream("short", "GET"))
          await(once.body.get.runDrain)
          lines += "second body run" -> secondRunOutcome(once.body.get.runDrain)

          lines += "stream GET with a body" -> failure(
            stream("echo", "GET", RequestBody.Text("x"))
          ).takeWhile(_ != ':')

          // site.recoverErrors sees the exact same refused-connection exception class in
          // execStreamRichCall as in execRich (separate closed ports to avoid pool backoff)
          def freeClosedPort(): Int = {
            val s = new java.net.ServerSocket(0)
            val p = s.getLocalPort
            s.close()
            p
          }
          val seenClass = new AtomicReference[Class[_ <: Throwable]]()
          val richRefusedSite = SiteBinding(
            s"http://127.0.0.1:${freeClosedPort()}",
            recoverErrors = Some(_ => { case e: Throwable =>
              seenClass.set(e.getClass)
              SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
            })
          )
          await(engine.execRich(richRefusedSite, endPoint = "refused", method = "GET"))
          val expectedClass = seenClass.get()
          val streamRefusedSite = SiteBinding(
            s"http://127.0.0.1:${freeClosedPort()}",
            recoverErrors = Some(_ => {
              case e: Throwable if expectedClass != null && e.getClass == expectedClass =>
                SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
            })
          )
          lines += "stream recover refused parity" -> (Try(
            await(
              streaming
                .execStreamRichCall(streamRefusedSite, endPoint = "refused", method = "GET")
                .toFuture
            )
          ) match {
            case Success(resp) => resp.status.code.toString
            case Failure(e) =>
              s"failed: ${e.getClass.getName} (expected ${Option(expectedClass).map(_.getName).getOrElse("null")})"
          })

        case _ => ()
      }

      RichRequestContract(lines.result())
    }
  }
}
