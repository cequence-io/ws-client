package io.cequence.wsclient.testkit

import com.sun.net.httpserver.HttpExchange
import io.cequence.wsclient.domain.{CequenceWSException, RichResponse, SiteBinding}
import io.cequence.wsclient.service.{WSClientEngine, WSClientOutputStreamCore}
import io.cequence.wsclient.service.spi.{TransportSettings, WSClientEngineRegistry}
import play.api.libs.json.JsString

import java.io.IOException
import java.net.{ServerSocket, Socket}
import java.nio.ByteBuffer
import java.util.concurrent.{ConcurrentLinkedQueue, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger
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
 * opening a connection; an http request must still complete, or fail as clearly.
 *
 * Runs in a JVM of its own, started with `-Djdk.tls.namedGroups=`[[NoSuchGroup]]: each engine
 * module's `*BrokenTlsSpec`, which the build puts in such a JVM (`brokenTlsJvm` in build.sbt).
 * Should that JVM stop (Pekko's `jvm-exit-on-fatal-error`), sbt fails the run.
 */
object BrokenTlsContract {

  /** A key exchange group no JDK has: naming only it stops TLS on every Java version. */
  val NoSuchGroup = "ws-client-no-such-group"

  /** Whether this JVM was started for the contract. */
  def inBrokenTlsJvm: Boolean = sys.props.get("jdk.tls.namedGroups").contains(NoSuchGroup)

  val runSeparately: String =
    s"needs a JVM started with -Djdk.tls.namedGroups=$NoSuchGroup - the build runs it in one"

  // what the engines' exception says (TlsPreflight)
  private val ClearMessage = "TLS cannot start in this JVM"

  // generous: a hang is what this catches, and the failure is meant to be immediate
  private val Deadline = 20.seconds

  /** The problems found - empty when the engine behaves. */
  def problems(engineId: String): Seq[String] =
    if (!tlsCannotStart)
      Seq("TLS starts in this JVM - the contract needs one whose TLS cannot start")
    else
      createEngine(engineId) match {
        case Left(problem) =>
          problem.toSeq // the engine cannot be created, with the cause named
        case Right(engine) =>
          try check(engine)
          finally
            try engine.close()
            catch { case NonFatal(_) => () }
      }

  // the same in-memory ClientHello the engines' check builds - independently, so a broken
  // check cannot make the contract pass in a JVM whose TLS works
  private lazy val tlsCannotStart: Boolean =
    try {
      val context = SSLContext.getInstance("TLS")
      context.init(Array.empty[KeyManager], Array.empty[TrustManager], null)
      val engine = context.createSSLEngine("contract.invalid", 443)
      engine.setUseClientMode(true)
      engine.wrap(
        ByteBuffer.allocate(0),
        ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      )
      false
    } catch {
      case _: LinkageError => true
      case NonFatal(_)     => false
    }

  // a client that needs TLS on this Java (java.net.http's on Java 21) cannot be created: fine
  // when the engine says why
  private def createEngine(engineId: String): Either[Option[String], WSClientEngine] =
    try Right(WSClientEngineRegistry(TransportSettings(), Some(engineId)))
    catch {
      case e: LinkageError => Left(Some(s"creating the engine: a fatal ${describe(e)}"))
      case NonFatal(e) if namesCause(e) => Left(None)
      case NonFatal(e)                  => Left(Some(s"creating the engine: ${describe(e)}"))
    }

  private def check(engine: WSClientEngine): Seq[String] = {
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
        val connected = connections()
        failures ++
          (if (connected > 0) Seq(s"https: $connected connection(s) opened, expected none")
           else Nil)
    }

    // after the https failures: an http request is served, unless the HTTP client itself
    // needs TLS on this Java - then it fails as clearly
    val http = TestServers.withServer(
      "/ping" -> { (exchange: HttpExchange) =>
        TestServers.respond(exchange, 200, """{"ok":true}""")
      }
    ) { port =>
      outcome("http GET")(
        engine.execGETRich(SiteBinding(s"http://localhost:$port"), "ping")
      ) match {
        case Left(problem) => Some(problem)
        case Right(Success(response: RichResponse)) if response.status.code == 200 => None
        case Right(Success(response)) => Some(s"http GET: unexpected response $response")
        case Right(Failure(e)) =>
          if (namesCause(e)) None else Some(s"http GET: failed - ${describe(e)}")
      }
    }

    https ++ http
  }

  // the future's result, or what went wrong getting it
  private def outcome[T](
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

  private def describe(e: Throwable): String =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(5)
      .map(t => s"${t.getClass.getName}: ${t.getMessage}")
      .mkString(" <- ")

  // a server that accepts connections and never answers - counting them: an https request must
  // fail before it connects
  private def withSilentServer[T](test: (Int, () => Int) => T): T = {
    val server = new ServerSocket(0)
    val accepted = new AtomicInteger
    val sockets = new ConcurrentLinkedQueue[Socket]
    val thread = new Thread(new Runnable {
      override def run(): Unit =
        try
          while (true) {
            sockets.add(server.accept())
            accepted.incrementAndGet()
          }
        catch { case _: IOException => () }
    })
    thread.setDaemon(true)
    thread.start()
    try test(server.getLocalPort, () => accepted.get)
    finally {
      server.close()
      sockets.forEach { socket =>
        Try(socket.close())
        ()
      }
    }
  }
}
