package io.cequence.wsclient.stream

import zio._

import java.util.concurrent.atomic.AtomicReference

/**
 * Hands a value that holds a resource (a preflighted stream: its request) over to the calling
 * fiber - or discards it, if the fiber is interrupted first.
 *
 * `ZIO.uninterruptibleMask(...)` alone loses such a value: an interrupt that arrives while the
 * region runs is applied where the region ends, where ZIO replaces the region's SUCCESS with
 * the interruption - past every `onInterrupt` / `onExit` inside it (one around it only moves
 * the problem to its own region's end).
 *
 * So the region's last step, one `ZIO.succeed`, looks whether an interrupt is pending on ZIO's
 * own internal `interruptedCause` `FiberRef` (discovered once by a throwaway fiber interrupted
 * with its own unique `FiberId`, so unrelated application `FiberRef`s holding a `Cause` can
 * never cause a false discard). The fiber reads its messages between steps only, and goes from
 * a `ZIO.succeed` through the end of the region into the caller's continuation within one
 * step: what is seen there is what the end of the region applies.
 *
 * Not covered, as the value is the caller's by then: an interrupt after that step - also one
 * that arrives as the fiber ends with the value (see `AsyncStream.preflightCall`).
 */
private[wsclient] object ZioHandOver {

  /**
   * `acquire` in an uninterruptible region (it gets the region's `restore`, and releases what
   * it holds if it is interrupted or fails itself). The result is `f` of its value, or
   * `recover` of a failure - of `acquire` or `f` - which runs as interruptible as the caller.
   * Both belong to the region: an operator after it is one more step, where an interrupt drops
   * the value (`catchAllCause` too, which has a step for a success).
   *
   * `discard` gets a value whose result nobody gets: on a fiber of its own for an interrupted
   * hand-over, or in the region if `f` throws. A result of `recover` holds nothing.
   */
  def apply[A, B](
    acquire: ZIO.InterruptibilityRestorer => Task[A]
  )(
    f: A => B,
    recover: Cause[Throwable] => Task[B]
  )(
    discard: A => UIO[Any]
  ): Task[B] =
    ZIO.checkInterruptible { caller =>
      ZIO.uninterruptibleMask { restore =>
        // the result, and what to do if nobody gets it
        val acquired: Task[(B, UIO[Any])] =
          acquire(restore)
            .flatMap(value =>
              ZIO
                .attempt(f(value))
                .onError(_ => discard(value))
                // suspended: merely building a discard may claim the value
                .map((_, ZIO.suspendSucceed(discard(value))))
            )
            .catchAllCause(cause => restore(recover(cause)).map((_, ZIO.unit)))

        // an uninterruptible caller gets the result whatever is pending
        if (caller.isUninterruptible) acquired.map(_._1)
        else
          for {
            causeRef <- resolveInterruptedCauseRef
            runtime <- ZIO.runtime[Any]
            fiber <- currentFiber
            outcome <- acquired
            // nothing may follow this step in the region but pure `map`s
            handedOver <- ZIO.succeed {
              val (result, discarded) = outcome
              if (fiber.exists(interruptPending(_, causeRef)))
                Unsafe.unsafe { implicit unsafe =>
                  runtime.unsafe.fork(discarded)
                }
              result
            }
          } yield handedOver
      }
        // ZIO 2's `FiberRuntime.ignoreFlagsUpdate` skips applying a pending interrupt at a
        // region's exit when the caller's next stack frame disables interruption again (e.g.
        // `ZIO.uninterruptibleMask(restore => restore(call).flatMap(...))` or
        // `call.intoPromise(p)`). A pure `map` frame after the region guarantees ZIO exits the
        // region and applies any pending interrupt before handing the value on.
        .map(identity)
    }

  // ZIO has no public accessor of the running fiber but this one, behind its runtime flag
  private val currentFiber: UIO[Option[Fiber.Runtime[_, _]]] =
    ZIO
      .succeed(Unsafe.unsafe(implicit unsafe => Fiber.currentFiber()))
      .withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.CurrentFiber))
      .map(_.collect { case fiber: Fiber.Runtime[_, _] => fiber })

  // cached reference to ZIO's own singleton `FiberRef.interruptedCause`
  private val cachedInterruptedCauseRef =
    new AtomicReference[Option[FiberRef[Cause[Nothing]]]](None)

  // discovers ZIO's internal `FiberRef.interruptedCause` once without reflection or
  // `zio.internal` imports: interrupts a throwaway uninterruptible fiber with its own unique
  // `FiberId`, forces an inbox drain (`ZIO.yieldNow`), and selects the unique `FiberRef` whose
  // value contains that `FiberId` as an interruptor
  private val resolveInterruptedCauseRef: UIO[Option[FiberRef[Cause[Nothing]]]] =
    ZIO.suspendSucceed {
      cachedInterruptedCauseRef.get() match {
        case some @ Some(_) => ZIO.succeed(some)
        case None =>
          (for {
            entered <- Promise.make[Nothing, Unit]
            release <- Promise.make[Nothing, Unit]
            captured <- Promise.make[Nothing, FiberRefs]
            child <- ZIO
              .uninterruptible(
                entered.succeed(()) *>
                  release.await *>
                  ZIO.yieldNow *>
                  ZIO.getFiberRefs.flatMap(captured.succeed)
              )
              .forkDaemon
            _ <- entered.await
            _ <- ZIO.succeed(
              Unsafe.unsafe { implicit unsafe =>
                child.unsafe.interrupt(Cause.interrupt(child.id))
              }
            )
            _ <- release.succeed(())
            refs <- captured.await
            _ <- child.await
            found = refs.fiberRefs.collectFirst {
              case ref if refs.get(ref).exists {
                    case cause: Cause[_] => cause.interruptors.contains(child.id)
                    case _               => false
                  } =>
                ref.asInstanceOf[FiberRef[Cause[Nothing]]]
            }
          } yield {
            if (found.isDefined) cachedInterruptedCauseRef.compareAndSet(None, found)
            found
          }).uninterruptible
      }
    }

  // called by the fiber itself. Checks only ZIO's own `interruptedCause` FiberRef (never
  // arbitrary user FiberRefs) and the thread interrupt flag, which ZIO turns into an
  // interruption at the exact same boundary. Note: explicitly copying an interrupted fiber's
  // `FiberRefs` onto an uninterrupted fiber via `ZIO.setFiberRefs` copies ZIO's own
  // `interruptedCause` ref too, which is treated as a pending interrupt.
  private def interruptPending(
    fiber: Fiber.Runtime[_, _],
    causeRef: Option[FiberRef[Cause[Nothing]]]
  ): Boolean =
    Thread.currentThread().isInterrupted || causeRef.exists { ref =>
      val refs = Unsafe.unsafe(implicit unsafe => fiber.unsafe.getFiberRefs())
      refs.get(ref).exists(_.isInterrupted)
    }
}
