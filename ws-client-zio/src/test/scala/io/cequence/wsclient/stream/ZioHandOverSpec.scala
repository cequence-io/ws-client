package io.cequence.wsclient.stream

import io.cequence.wsclient.domain.{
  ResponseChunk,
  ResponseHead,
  ResponsePart,
  RichStreamResponse,
  RichStreamResponses
}
import io.cequence.wsclient.stream.ZioInterop._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import zio.stream.ZStream
import zio.{
  Cause,
  Fiber,
  FiberId,
  RuntimeFlag,
  RuntimeFlags,
  Supervisor,
  Unsafe,
  ZEnvironment,
  ZIO
}

import java.util.concurrent.Flow
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.ExecutionContext

/**
 * `preflightCall` interrupted at EVERY step of the calling fiber, one run per step: the stream
 * either reaches the caller's next step or is released. No race to win: a supervisor sees each
 * step before the fiber reads its messages, and interrupts it there.
 */
class ZioHandOverSpec extends AnyWordSpec with Matchers with ZioTestSupport {

  /** Interrupts `target` right before its step number `at`. */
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

  // one run of `call` wrapped in `shape`, interrupted at step `at`
  private def interruptedAtShape[T](
    at: Int,
    wrap: ZIO[Any, Throwable, T] => ZIO[Any, Throwable, Option[T]]
  )(
    call: ZIO[Any, Throwable, T]
  ): (Boolean, Option[T]) = {
    val supervisor = new InterruptAt(at)
    val received = new AtomicReference[T]()
    val caller =
      ZIO.fiberId.flatMap { id =>
        supervisor.target.set(id)
        wrap(call).map(_.foreach(received.set))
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

  // one run of `call`, interrupted at step `at`; whether the fiber got that far, and the stream
  // if the caller's next step got it
  private def interruptedAt[T](
    at: Int,
    call: ZIO[Any, Throwable, T]
  ): (Boolean, Option[T]) =
    // a `map` runs in the step that delivers the value: what it does not see was dropped
    interruptedAtShape[T](at, _.map(Some(_)))(call)

  // `ZIO.uninterruptibleMask(restore => restore(call).flatMap(...))` shape:
  // the frame after `call` re-disables interruption, and the consumer is the `flatMap`
  // inside the outer mask (so record delivery right there)
  private def interruptedAtUninterruptibleRestore[T](
    at: Int,
    call: ZIO[Any, Throwable, T]
  ): (Boolean, Option[T]) = {
    val supervisor = new InterruptAt(at)
    val received = new AtomicReference[T]()
    val caller =
      ZIO.fiberId.flatMap { id =>
        supervisor.target.set(id)
        ZIO.uninterruptibleMask(restore =>
          restore(call).flatMap(v => ZIO.succeed(received.set(v)))
        )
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

  // `call.intoPromise(p)` shape: ZIO's own uninterruptible hand-over into a Promise
  private def interruptedAtIntoPromise[T](
    at: Int,
    call: ZIO[Any, Throwable, T]
  ): (Boolean, Option[T]) = {
    val supervisor = new InterruptAt(at)
    val promise = unsafeRun(zio.Promise.make[Throwable, T])
    val caller =
      ZIO.fiberId.flatMap { id =>
        supervisor.target.set(id)
        call.intoPromise(promise)
      }
    unsafeRun(
      caller
        .withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.OpSupervision))
        .supervised(supervisor)
        .fork
        .flatMap(_.await)
    )
    val delivered = unsafeRun(promise.poll).flatMap { completed =>
      unsafeRun(completed.exit) match {
        case zio.Exit.Success(v) => Some(v)
        case _                   => None
      }
    }
    (supervisor.fired.get, delivered)
  }

  // every step in turn, until a run ends before its step; several rounds, as the first element
  // may arrive before or after the caller waits for it
  private def atEveryStep(check: Int => Boolean): Unit =
    (1 to 5).foreach { _ =>
      val steps = Iterator.from(1).takeWhile(check).size
      steps should be > 5
    }

  "AsyncStream.preflightCall on ZIO, interrupted at any step" should {

    "deliver a native stream or release it" in atEveryStep { at =>
      val opened = new AtomicInteger(0)
      val released = new AtomicInteger(0)
      val stream = ZStream
        .acquireReleaseWith(ZIO.succeed(opened.incrementAndGet()))(_ =>
          ZIO.succeed(released.incrementAndGet())
        )
        .flatMap(_ => ZStream(1, 2))
        .toAsyncStream

      val (fired, received) = interruptedAt(at, stream.preflightCall.toZIO)
      received.foreach { handedOver =>
        withClue(s"delivered at step $at, so not released:") {
          released.get shouldBe 0
        }
        unsafeRun(handedOver.toZStream.runCollect).toList shouldBe List(1, 2)
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually(released.get shouldBe opened.get)
      }
      fired
    }

    "deliver a non-ZIO stream or cancel it" in atEveryStep { at =>
      val opened = new AtomicInteger(0)
      val cancelled = new AtomicInteger(0)
      // one element, then nothing: only a cancel ends it
      val publisher = new Flow.Publisher[Int] {
        override def subscribe(subscriber: Flow.Subscriber[_ >: Int]): Unit = {
          opened.incrementAndGet()
          val sent = new AtomicBoolean(false)
          subscriber.onSubscribe(new Flow.Subscription {
            override def request(n: Long): Unit =
              if (sent.compareAndSet(false, true)) subscriber.onNext(1)
            override def cancel(): Unit = {
              cancelled.incrementAndGet()
              ()
            }
          })
        }
      }

      val (fired, received) =
        interruptedAt(at, AsyncStream.fromPublisher(() => publisher).preflightCall.toZIO)
      received.foreach { handedOver =>
        withClue(s"delivered at step $at, so not cancelled:") {
          cancelled.get shouldBe 0
        }
        unsafeRun(handedOver.toZStream.take(1).runCollect).toList shouldBe List(1)
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually((cancelled.get > 0) shouldBe (opened.get > 0))
      }
      fired
    }

    "never deliver a closed native stream under uninterruptibleMask(restore => restore(call).flatMap(...))" in atEveryStep {
      at =>
        val opened = new AtomicInteger(0)
        val released = new AtomicInteger(0)
        val stream = ZStream
          .acquireReleaseWith(ZIO.succeed(opened.incrementAndGet()))(_ =>
            ZIO.succeed(released.incrementAndGet())
          )
          .flatMap(_ => ZStream(1, 2))
          .toAsyncStream

        val (fired, received) =
          interruptedAtUninterruptibleRestore(at, stream.preflightCall.toZIO)
        received.foreach { handedOver =>
          withClue(s"delivered at step $at, so not released:") {
            released.get shouldBe 0
          }
          unsafeRun(handedOver.toZStream.runCollect).toList shouldBe List(1, 2)
        }
        withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
          eventually(released.get shouldBe opened.get)
        }
        fired
    }

    "never deliver a closed non-ZIO stream under uninterruptibleMask(restore => restore(call).flatMap(...))" in atEveryStep {
      at =>
        val opened = new AtomicInteger(0)
        val cancelled = new AtomicInteger(0)
        val publisher = new Flow.Publisher[Int] {
          override def subscribe(subscriber: Flow.Subscriber[_ >: Int]): Unit = {
            opened.incrementAndGet()
            val sent = new AtomicBoolean(false)
            subscriber.onSubscribe(new Flow.Subscription {
              override def request(n: Long): Unit =
                if (sent.compareAndSet(false, true)) subscriber.onNext(1)
              override def cancel(): Unit = {
                cancelled.incrementAndGet()
                ()
              }
            })
          }
        }

        val (fired, received) = interruptedAtUninterruptibleRestore(
          at,
          AsyncStream.fromPublisher(() => publisher).preflightCall.toZIO
        )
        received.foreach { handedOver =>
          withClue(s"delivered at step $at, so not cancelled:") {
            cancelled.get shouldBe 0
          }
          unsafeRun(handedOver.toZStream.take(1).runCollect).toList shouldBe List(1)
        }
        withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
          eventually((cancelled.get > 0) shouldBe (opened.get > 0))
        }
        fired
    }

    "never deliver a closed native stream under call.intoPromise(p)" in atEveryStep { at =>
      val opened = new AtomicInteger(0)
      val released = new AtomicInteger(0)
      val stream = ZStream
        .acquireReleaseWith(ZIO.succeed(opened.incrementAndGet()))(_ =>
          ZIO.succeed(released.incrementAndGet())
        )
        .flatMap(_ => ZStream(1, 2))
        .toAsyncStream

      val (fired, received) = interruptedAtIntoPromise(at, stream.preflightCall.toZIO)
      received.foreach { handedOver =>
        withClue(s"delivered at step $at, so not released:") {
          released.get shouldBe 0
        }
        unsafeRun(handedOver.toZStream.runCollect).toList shouldBe List(1, 2)
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually(released.get shouldBe opened.get)
      }
      fired
    }

    "never deliver a closed non-ZIO stream under call.intoPromise(p)" in atEveryStep { at =>
      val opened = new AtomicInteger(0)
      val cancelled = new AtomicInteger(0)
      val publisher = new Flow.Publisher[Int] {
        override def subscribe(subscriber: Flow.Subscriber[_ >: Int]): Unit = {
          opened.incrementAndGet()
          val sent = new AtomicBoolean(false)
          subscriber.onSubscribe(new Flow.Subscription {
            override def request(n: Long): Unit =
              if (sent.compareAndSet(false, true)) subscriber.onNext(1)
            override def cancel(): Unit = {
              cancelled.incrementAndGet()
              ()
            }
          })
        }
      }

      val (fired, received) = interruptedAtIntoPromise(
        at,
        AsyncStream.fromPublisher(() => publisher).preflightCall.toZIO
      )
      received.foreach { handedOver =>
        withClue(s"delivered at step $at, so not cancelled:") {
          cancelled.get shouldBe 0
        }
        unsafeRun(handedOver.toZStream.take(1).runCollect).toList shouldBe List(1)
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually((cancelled.get > 0) shouldBe (opened.get > 0))
      }
      fired
    }

    "deliver the stream to an uninterruptible caller, whatever is pending" in atEveryStep {
      at =>
        val released = new AtomicBoolean(false)
        val stream =
          (ZStream(1, 2) ++ ZStream.empty)
            .ensuring(ZIO.succeed(released.set(true)))
            .toAsyncStream
        val (fired, received) =
          interruptedAt(at, stream.preflightCall.toZIO.uninterruptible)
        // interrupted before the region began: there was no call
        received.foreach { handedOver =>
          unsafeRun(handedOver.toZStream.runCollect).toList shouldBe List(1, 2)
          released.get shouldBe true
        }
        fired
    }

    "never falsely discard a live stream when an unrelated FiberRef holds an interrupted Cause" in {
      val opened = new AtomicInteger(0)
      val released = new AtomicInteger(0)
      val stream = ZStream
        .acquireReleaseWith(ZIO.succeed(opened.incrementAndGet()))(_ =>
          ZIO.succeed(released.incrementAndGet())
        )
        .flatMap(_ => ZStream(1, 2))
        .toAsyncStream

      val result = unsafeRun(
        ZIO.scoped {
          for {
            userRef <- zio.FiberRef.make[Cause[Nothing]](Cause.interrupt(FiberId.None))
            handedOver <- userRef.locally(Cause.interrupt(FiberId.None))(
              stream.preflightCall.toZIO
            )
            _ <- ZIO.yieldNow
            releasedBefore = released.get()
            items <- handedOver.toZStream.runCollect
          } yield (releasedBefore, items.toList)
        }
      )
      result shouldBe ((0, List(1, 2)))
      eventually(released.get shouldBe opened.get)
    }
  }
  // a response as an engine streams it, counting its requests and their releases
  private final class Response(parts: ResponsePart*) {
    val opened = new AtomicInteger(0)
    val released = new AtomicInteger(0)

    val native: AsyncStream[ResponsePart] =
      ZStream
        .acquireReleaseWith(ZIO.succeed(opened.incrementAndGet()))(_ =>
          ZIO.succeed(released.incrementAndGet())
        )
        .flatMap(_ => ZStream.fromIterable(parts).rechunk(1))
        .toAsyncStream

    def call: AsyncCall[RichStreamResponse] =
      RichStreamResponses.fromParts(
        () => native,
        _ == 200,
        // a site with `recoverErrors`: one more operator after the hand-over
        Some { case e: IllegalArgumentException => throw e },
        "test"
      )(ExecutionContext.global)
  }

  "AsyncStream.preflightCallMap on ZIO" should {

    "deliver a mapped non-ZIO stream or cancel it, interrupted at any step" in atEveryStep {
      at =>
        val opened = new AtomicInteger(0)
        val cancelled = new AtomicInteger(0)
        // one element, then nothing: only a cancel ends it
        val publisher = new Flow.Publisher[Int] {
          override def subscribe(subscriber: Flow.Subscriber[_ >: Int]): Unit = {
            opened.incrementAndGet()
            val sent = new AtomicBoolean(false)
            subscriber.onSubscribe(new Flow.Subscription {
              override def request(n: Long): Unit =
                if (sent.compareAndSet(false, true)) subscriber.onNext(1)
              override def cancel(): Unit = {
                cancelled.incrementAndGet()
                ()
              }
            })
          }
        }
        // the shape of a service's `execStreamDownloadCall`
        val call = AsyncCall.defer(
          AsyncStream
            .fromPublisher(() => publisher)
            .preflightCallMap[Option[AsyncStream[Int]]](stream => Some(stream.map(_ + 1))) {
              case _ => AsyncCall.successful(None)
            }
        )

        val (fired, received) = interruptedAt(at, call.toZIO)
        received.foreach { handedOver =>
          withClue(s"delivered at step $at, so not cancelled:") {
            cancelled.get shouldBe 0
          }
          unsafeRun(handedOver.get.toZStream.take(1).runCollect).toList shouldBe List(2)
        }
        withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
          eventually((cancelled.get > 0) shouldBe (opened.get > 0))
        }
        fired
    }

    "recover a failure, and keep one that is not recovered" in {
      val failing =
        ZStream.fail(new IllegalStateException("before")).toAsyncStream: AsyncStream[Int]
      unsafeRun(
        failing
          .preflightCallMap(_ => "a stream") { case e: IllegalStateException =>
            AsyncCall.successful(e.getMessage)
          }
          .toZIO
      ) shouldBe "before"
      an[IllegalStateException] should be thrownBy unsafeRun(
        failing
          .preflightCallMap(_ => "a stream") { case _: IllegalArgumentException =>
            AsyncCall.successful("recovered")
          }
          .toZIO
      )
    }

    "release the stream if the function throws" in {
      val released = new AtomicInteger(0)
      val stream = (ZStream(1, 2) ++ ZStream.never)
        .ensuring(ZIO.succeed(released.incrementAndGet()))
        .toAsyncStream
      unsafeRun(
        stream
          .preflightCallMap[String](_ => throw new IllegalStateException("mapping")) {
            case e => AsyncCall.successful(e.getMessage)
          }
          .toZIO
      ) shouldBe "mapping"
      eventually(released.get shouldBe 1)
    }
  }

  "execStreamRichCall on ZIO, interrupted at any step" should {

    "deliver the response or release its request" in atEveryStep { at =>
      val response = new Response(
        ResponseHead(200, Map.empty, None),
        ResponseChunk(Bytes.utf8("a")),
        ResponseChunk(Bytes.utf8("b"))
      )
      val (fired, received) = interruptedAt(at, response.call.toZIO)
      received.foreach { delivered =>
        withClue(s"delivered at step $at, so not released:") {
          response.released.get shouldBe 0
        }
        unsafeRun(delivered.body.get.toZStream.runCollect)
          .map(_.utf8String)
          .mkString shouldBe "ab"
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually(response.released.get shouldBe response.opened.get)
      }
      fired
    }

    "release the request of a status that is not acceptable" in atEveryStep { at =>
      val response = new Response(ResponseHead(500, Map.empty, Some("broken")))
      val (fired, received) = interruptedAt(at, response.call.toZIO)
      received.foreach { delivered =>
        delivered.status.message shouldBe "broken"
        delivered.body shouldBe None
      }
      withClue(s"interrupted at step $at (delivered: ${received.isDefined}):") {
        eventually(response.released.get shouldBe response.opened.get)
      }
      fired
    }
  }
}
