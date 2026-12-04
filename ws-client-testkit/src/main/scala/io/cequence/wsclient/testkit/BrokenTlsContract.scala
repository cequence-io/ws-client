package io.cequence.wsclient.testkit

import com.sun.net.httpserver.HttpExchange
import io.cequence.wsclient.domain.{
  CequenceWSException,
  RichResponse,
  SimpleRichResponse,
  SiteBinding,
  StatusData
}
import io.cequence.wsclient.service.{WSClientEngine, WSClientOutputStreamCore}
import io.cequence.wsclient.service.spi.{TransportSettings, WSClientEngineRegistry}
import play.api.libs.json.JsString

import java.io.IOException
import java.net.{ServerSocket, Socket}
import java.nio.ByteBuffer
import java.util.concurrent.{ConcurrentLinkedQueue, TimeoutException}
import javax.net.ssl.{KeyManager, SSLContext, TrustManager}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/**
 * How an engine behaves in a JVM whose TLS cannot start. A JVM-wide TLS setting can stop TLS
 * altogether - the post-quantum hybrid-only key exchange setting does on a Java without the
 * hybrid (11 / 17 / 21) - and the JDK then fails with errors that Scala treats as fatal (a
 * request that never completes) and Pekko as a reason to stop the JVM. Every https request
 * must fail at once, with the cause named, on the Future, stream and call paths, without
 * opening a connection - a failure the site's `recoverErrors` is offered, on every engine.
 *
 * What does not need TLS depends on how far TLS gets, and the contract holds each engine to
 * what the docs say (compatibility.md, "Post-quantum TLS"). Where only the handshake fails
 * (Java 11 / 17) every engine is created and serves http. Where not even a TLS engine can be
 * created (Java 21+), an HTTP client that sets up TLS regardless cannot work: the sttp engine
 * cannot be created (its java.net.http backend), http fails as clearly on the jdk, pekko-http
 * and Play engines, and zio-http serves it.
 *
 * Runs in a JVM of its own whose TLS cannot start - one started with `jdk.tls.namedGroups`
 * naming a group no JDK has: each engine module's `*BrokenTlsSpec`, which the build puts in
 * such a JVM (`brokenTlsJvm` in build.sbt). In any other JVM the contract FAILS (it tests TLS
 * itself, not how the JVM was started). Should that JVM stop (Pekko's
 * `jvm-exit-on-fatal-error`), sbt fails the run.
 */
object BrokenTlsContract {

  val runSeparately: String =
    "needs a JVM whose TLS cannot start (jdk.tls.namedGroups naming a group no JDK has) - " +
      "the build runs it in one (brokenTlsJvm in build.sbt)"

  // what the engines' exception says (TlsPreflight)
  private val ClearMessage = "TLS cannot start in this JVM"

  // generous: a hang is what this catches, and the failure is meant to be immediate
  private val Deadline = 20.seconds

  /** The problems found - empty when the engine behaves. */
  def problems(engineId: String): Seq[String] =
    if (!tlsCannotStart) Seq(s"TLS starts in this JVM - the contract $runSeparately")
    else
      (createEngine(engineId), creationFails(engineId)) match {
        case (Left(Some(problem)), _) => Seq(problem)
        // the engine cannot be created, with the cause named - where that is expected
        case (Left(None), true) => Nil
        case (Left(None), false) =>
          Seq(
            "creating the engine fails (with the cause named) - expected of the sttp engine " +
              "only, where TLS cannot even create an engine (Java 21+)"
          )
        case (Right(engine), expectedToFail) =>
          val created =
            if (expectedToFail)
              Seq(
                "the engine was created - expected a failure naming the cause (its " +
                  "java.net.http backend sets up TLS when created on this Java)"
              )
            else Nil
          try created ++ check(engine, engineId)
          finally
            try engine.close()
            catch { case NonFatal(_) => () }
      }

  /** Whether TLS cannot start in this JVM - what the contract needs. */
  def tlsCannotStart: Boolean = tlsFailure.isDefined

  // how TLS fails in this JVM: `true` when not even an engine can be created (Java 21+ reads
  // the key exchange groups there), `false` when only the handshake fails (11 / 17); None
  // when it starts. The same in-memory ClientHello the engines' check builds - independently,
  // so a broken check cannot make the contract pass in a JVM whose TLS works
  private lazy val tlsFailure: Option[Boolean] = {
    var engineCreated = false
    try {
      val context = SSLContext.getInstance("TLS")
      context.init(Array.empty[KeyManager], Array.empty[TrustManager], null)
      val engine = context.createSSLEngine("contract.invalid", 443)
      engineCreated = true
      engine.setUseClientMode(true)
      engine.wrap(
        ByteBuffer.allocate(0),
        ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      )
      None
    } catch {
      case _: LinkageError => Some(!engineCreated)
      case NonFatal(_)     => None
    }
  }

  private def noTlsEngine: Boolean = tlsFailure.contains(true)

  // the documented behavior, per engine: sttp's own backend is a java.net.http client, created
  // with the engine - and that client sets up TLS when created on Java 21+
  private def creationFails(engineId: String): Boolean = noTlsEngine && engineId == "sttp"

  // ... and http: java.net.http, pekko-http and Play WS's client set up TLS for http too, so
  // http fails as clearly where no TLS engine can be created; Netty under zio-http does not
  private def httpFails(engineId: String): Boolean = noTlsEngine && engineId != "zio-http"

  private def createEngine(engineId: String): Either[Option[String], WSClientEngine] =
    try Right(WSClientEngineRegistry(TransportSettings(), Some(engineId)))
    catch {
      case e: LinkageError => Left(Some(s"creating the engine: a fatal ${describe(e)}"))
      case NonFatal(e) if namesCause(e) => Left(None)
      case NonFatal(e)                  => Left(Some(s"creating the engine: ${describe(e)}"))
    }

  private def check(
    engine: WSClientEngine,
    engineId: String
  ): Seq[String] = {
    implicit val ec: ExecutionContext = ExecutionContext.global

    val https = withSilentServer {
      (
        port,
        connections
      ) =>
        val site = SiteBinding(s"https://localhost:$port")

        val requests: Seq[(String, () => Future[Any])] = Seq(
          "https GET" -> (() => engine.execGETRich(site, "ping")),
          "https POST" -> (() =>
            engine.execPOSTRich(site, "ping", bodyParams = Seq("a" -> Some(JsString("b"))))
          ),
          "https GET call" -> (() => engine.execGETRichCall(site, "ping").toFuture)
        ) ++ (engine match {
          case streaming: WSClientOutputStreamCore =>
            Seq(
              "https stream" -> (() =>
                streaming.execRawAsyncStream(site, "events", "GET").runToSeq
              )
            )
          case _ => Nil
        })

        val failures = requests.flatMap { case (what, request) =>
          outcome(what)(request()) match {
            case Left(problem)         => Some(problem)
            case Right(Success(value)) => Some(s"$what: succeeded ($value)")
            case Right(Failure(e)) =>
              if (namesCause(e)) None
              else Some(s"$what: failed without naming the cause - ${describe(e)}")
          }
        }
        // the failure is offered to the site's recovery, as any failure of a request is - the
        // same on every engine, multipart included
        val recovering = site.copy(recoverErrors = Some(_ => {
          case e if namesCause(e) =>
            SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
        }))
        val recoveries = Seq[(String, () => Future[RichResponse])](
          "https GET" -> (() => engine.execGETRich(recovering, "ping")),
          "https POST" -> (() =>
            engine
              .execPOSTRich(recovering, "ping", bodyParams = Seq("a" -> Some(JsString("b"))))
          ),
          "https multipart POST" -> (() =>
            engine.execPOSTMultipartRich(
              recovering,
              "ping",
              bodyParams = Seq("a" -> Some("b"))
            )
          )
        ).flatMap { case (what, request) =>
          outcome(what)(request()) match {
            case Left(problem)                                           => Some(problem)
            case Right(Success(response)) if response.status.code == 599 => None
            case Right(result) =>
              Some(s"$what: the failure was not offered to the site's recoverErrors - $result")
          }
        }

        val connected = connections()
        failures ++ recoveries ++
          (if (connected > 0) Seq(s"https: $connected connection(s) opened, expected none")
           else Nil)
    }

    // after the https failures: an http request is served, unless the engine's HTTP client
    // needs TLS on this Java (httpFails) - then it fails as clearly. Either way exactly as
    // documented: the other outcome is a regression
    val http = TestServers.withServer(
      "/ping" -> { (exchange: HttpExchange) =>
        TestServers.respond(exchange, 200, """{"ok":true}""")
      }
    ) { port =>
      outcome("http GET")(
        engine.execGETRich(SiteBinding(s"http://localhost:$port"), "ping")
      ) match {
        case Left(problem) => Some(problem)
        case Right(Success(response: RichResponse)) if response.status.code == 200 =>
          if (httpFails(engineId))
            Some(
              "http GET: served - expected a failure naming the cause (this engine's HTTP " +
                "client sets up TLS for http too on this Java)"
            )
          else None
        case Right(Success(response)) => Some(s"http GET: unexpected response $response")
        case Right(Failure(e)) =>
          if (!namesCause(e)) Some(s"http GET: failed - ${describe(e)}")
          else if (!httpFails(engineId))
            Some(
              "http GET: failed (with the cause named) - expected a response: http needs no " +
                s"TLS on this engine and Java - ${describe(e)}"
            )
          else None
      }
    }

    https ++ http
  }

  // the future's result, or what went wrong getting it
  private[testkit] def outcome[T](
    what: String
  )(
    start: => Future[T]
  ): Either[String, Try[T]] =
    (try Right(start)
    catch {
      case e: LinkageError => Left(s"$what: threw a fatal ${describe(e)} at the call")
      case NonFatal(e) =>
        Left(s"$what: threw at the call instead of failing its future - ${describe(e)}")
    }).flatMap { future =>
      try {
        Await.ready(future, Deadline)
        Right(future.value.get)
      } catch {
        case _: TimeoutException => Left(s"$what: no result within $Deadline - it hangs")
      }
    }

  private def namesCause(e: Throwable): Boolean =
    e.isInstanceOf[CequenceWSException] &&
      Option(e.getMessage).exists(_.contains(ClearMessage))

  private[testkit] def describe(e: Throwable): String =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(5)
      .map(t => s"${t.getClass.getName}: ${t.getMessage}")
      .mkString(" <- ")

  // a server that accepts connections and never answers - counting them: an https request must
  // fail before it connects. The count is taken through a marker connection of the counter's
  // own: the server accepts in the order of arrival, so once the marker is accepted, every
  // connection opened before is too (a count read at once could miss the last one)
  private def withSilentServer[T](test: (Int, () => Int) => T): T = {
    val server = new ServerSocket(0)
    val sockets = new ConcurrentLinkedQueue[Socket]
    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            sockets.add(server.accept())
            ()
          }
        catch { case _: IOException => () }
    })
    thread.setDaemon(true)
    thread.start()

    def connections(): Int = {
      val marker = new Socket("localhost", server.getLocalPort)
      try {
        def others: Option[Int] = {
          val accepted = sockets.toArray(Array.empty[Socket])
          if (accepted.exists(_.getPort == marker.getLocalPort)) Some(accepted.length - 1)
          else None
        }
        val deadline = System.nanoTime() + 10.seconds.toNanos
        while (others.isEmpty && System.nanoTime() < deadline) Thread.sleep(5)
        others.getOrElse(
          throw new IllegalStateException("the silent server did not accept a connection")
        )
      } finally marker.close()
    }

    try test(server.getLocalPort, () => connections())
    finally {
      server.close()
      sockets.forEach { socket =>
        Try(socket.close())
        ()
      }
    }
  }
}
