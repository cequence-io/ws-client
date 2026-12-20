package io.cequence.wsclient.verification

import akka.NotUsed
import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import io.cequence.wsclient.domain.{
  ResponseChunk,
  ResponseHead,
  ResponsePart,
  RichStreamResponses
}
import io.cequence.wsclient.stream.SourceInterop._
import io.cequence.wsclient.stream.ZioInterop._
import io.cequence.wsclient.stream.{AsyncCall, AsyncStream, Bytes}
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatest.wordspec.AnyWordSpec
import zio.{
  Cause,
  Fiber,
  FiberId,
  Runtime,
  RuntimeFlag,
  RuntimeFlags,
  Supervisor,
  Unsafe,
  ZEnvironment,
  ZIO
}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.ExecutionContext

/**
 * Deterministic step-by-step interruption proof for Akka/Pekko `SourceLeaf` streams
 * (`pekko-http`, `play-pekko-stream`, `play-akka-stream`) preflighted and run on ZIO:
 * `preflightCall.toZIO`, `preflightCallMap.toZIO`, and `RichStreamResponses.fromParts.toZIO`
 * interrupted at every ZIO fiber step either deliver the open stream to the caller or cancel
 * it immediately (zero leaks, zero false discards).
 */
class SourceLeafZioHandOverSpec extends AnyWordSpec with Matchers with Eventually {

  override implicit val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(20, Millis))

  implicit private val ec: ExecutionContext = ExecutionContext.global
  implicit private val runtime: Runtime[Any] = Runtime.default

  private def unsafeRun[A](zio: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => runtime.unsafe.run(zio).getOrThrowFiberFailure())

  private final class InterruptAt(at: Int) extends Supervisor[Unit] {
    val target = new AtomicReference[FiberId]()
    val fired = new AtomicBoolean(false)
    private val steps = new AtomicInteger(0)

    override def value(
      implicit trace: zio.Trace
    ): ZIO[Any, Nothing, Unit] = ZIO.unit

    override def onStart[R, E, A](
      environment: ZEnvironment[R],
      effect: ZIO[R, E, A],
      parent: Option[Fiber.Runtime[Any, Any]],
      fiber: Fiber.Runtime[E, A]
    )(
      implicit unsafe: Unsafe
    ): Unit = ()

    override def onEnd[R, E, A](
      value: zio.Exit[E, A],
      fiber: Fiber.Runtime[E, A]
    )(
      implicit unsafe: Unsafe
    ): Unit = ()

    override def onEffect[E, A](
      fiber: Fiber.Runtime[E, A],
      effect: ZIO[_, _, _]
    )(
      implicit unsafe: Unsafe
    ): Unit =
      if (fiber.id == target.get && steps.incrementAndGet() == at) {
        fired.set(true)
        fiber.unsafe.interrupt(Cause.interrupt(FiberId.None))
      }
  }

  private def interruptedAt[T](
    at: Int,
    call: ZIO[Any, Throwable, T]
  ): (Boolean, Option[T]) = {
    val supervisor = new InterruptAt(at)
    val received = new AtomicReference[T]()
    val caller = ZIO.fiberId.flatMap { id =>
      supervisor.target.set(id)
      call.map(received.set)
    }
    unsafeRun(
      caller
        .withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.OpSupervision))
        .supervised(supervisor)
        .fork
        .flatMap(_.await)
    )
    (supervisor.fired.get, Option(received.get))
  }

  private def atEveryStep(check: Int => Boolean): Unit =
    (1 to 3).foreach { _ =>
      val steps = Iterator.from(1).takeWhile(check).size
      steps should be > 5
    }

  private def withMaterializer(body: Materializer => Unit): Unit = {
    val system = ActorSystem("source-leaf-zio-handover-spec")
    try body(Materializer(system))
    finally {
      system.terminate()
      ()
    }
  }

  "Akka/Pekko SourceLeaf preflight on ZIO, interrupted at any step" should {

    "deliver preflightCall or cancel the Source" in withMaterializer { implicit mat =>
      atEveryStep { at =>
        val opened = new AtomicInteger(0)
        val closed = new AtomicInteger(0)
        val stream: AsyncStream[Int] = Source.lazySource { () =>
          opened.incrementAndGet()
          Source.single(1).concat(Source.maybe[Int]).watchTermination() {
            (
              _,
              done
            ) =>
              done.onComplete(_ => closed.incrementAndGet())
              NotUsed
          }
        }.mapMaterializedValue(_ => NotUsed).toAsyncStream

        val (fired, received) = interruptedAt(at, stream.preflightCall.toZIO)
        received.foreach { handedOver =>
          withClue(s"delivered at step $at, must not be prematurely closed:") {
            closed.get shouldBe 0
          }
          unsafeRun(handedOver.toZStream.take(1).runCollect).toList shouldBe List(1)
        }
        withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
          eventually(closed.get shouldBe opened.get)
        }
        fired
      }
    }

    "deliver RichStreamResponses.fromParts (execStreamRichCall) or cancel the Source" in withMaterializer {
      implicit mat =>
        atEveryStep { at =>
          val opened = new AtomicInteger(0)
          val closed = new AtomicInteger(0)
          val parts: AsyncStream[ResponsePart] = Source.lazySource { () =>
            opened.incrementAndGet()
            Source
              .fromIterator(() =>
                Iterator[ResponsePart](
                  ResponseHead(200, Map.empty, None),
                  ResponseChunk(Bytes.utf8("hi"))
                )
              )
              .concat(Source.maybe[ResponsePart])
              .watchTermination() {
                (
                  _,
                  done
                ) =>
                  done.onComplete(_ => closed.incrementAndGet())
                  NotUsed
              }
          }.mapMaterializedValue(_ => NotUsed).toAsyncStream

          val call = RichStreamResponses.fromParts(
            () => parts,
            _ == 200,
            Some { case e: IllegalArgumentException => throw e },
            "akka-source-test"
          )

          val (fired, received) = interruptedAt(at, call.toZIO)
          received.foreach { response =>
            withClue(s"delivered at step $at, must not be prematurely closed:") {
              closed.get shouldBe 0
            }
            unsafeRun(response.body.get.toZStream.take(1).runCollect)
              .map(_.utf8String)
              .mkString shouldBe "hi"
          }
          withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
            eventually(closed.get shouldBe opened.get)
          }
          fired
        }
    }

    "deliver preflightCallMap (execStreamDownloadCall shape) or cancel the Source" in withMaterializer {
      implicit mat =>
        atEveryStep { at =>
          val opened = new AtomicInteger(0)
          val closed = new AtomicInteger(0)
          val stream: AsyncStream[Int] = Source.lazySource { () =>
            opened.incrementAndGet()
            Source.single(10).concat(Source.maybe[Int]).watchTermination() {
              (
                _,
                done
              ) =>
                done.onComplete(_ => closed.incrementAndGet())
                NotUsed
            }
          }.mapMaterializedValue(_ => NotUsed).toAsyncStream

          val call = AsyncCall.defer(
            stream.preflightCallMap[Option[AsyncStream[Int]]](s => Some(s.map(_ + 1))) {
              case _ => AsyncCall.successful(None)
            }
          )

          val (fired, received) = interruptedAt(at, call.toZIO)
          received.foreach { opt =>
            withClue(s"delivered at step $at, must not be prematurely closed:") {
              closed.get shouldBe 0
            }
            unsafeRun(opt.get.toZStream.take(1).runCollect).toList shouldBe List(11)
          }
          withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
            eventually(closed.get shouldBe opened.get)
          }
          fired
        }
    }
  }
}
