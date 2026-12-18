package io.cequence.wsclient.stream

import zio._

/**
 * Hands a value that holds a resource (a preflighted stream: its request) over to the calling
 * fiber - or discards it, if the fiber is interrupted first.
 *
 * `ZIO.uninterruptibleMask(...)` alone loses such a value: an interrupt that arrives while the
 * region runs is applied where the region ends, where ZIO replaces the region's SUCCESS with
 * the interruption - past every `onInterrupt` / `onExit` inside it (one around it only moves
 * the problem to its own region's end).
 *
 * So the region's last step, one `ZIO.succeed`, looks whether an interrupt is pending. The
 * fiber reads its messages between steps only, and goes from a `ZIO.succeed` through the end
 * of the region into the caller's continuation within one step: what is seen there is what the
 * end of the region applies.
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
            runtime <- ZIO.runtime[Any]
            fiber <- currentFiber
            outcome <- acquired
            // nothing may follow this step in the region but pure `map`s
            handedOver <- ZIO.succeed {
              val (result, discarded) = outcome
              if (fiber.exists(interruptPending))
                Unsafe.unsafe { implicit unsafe =>
                  runtime.unsafe.fork(discarded)
                }
              result
            }
          } yield handedOver
      }
    }

  // ZIO has no public accessor of the running fiber but this one, behind its runtime flag
  private val currentFiber: UIO[Option[Fiber.Runtime[_, _]]] =
    ZIO
      .succeed(Unsafe.unsafe(implicit unsafe => Fiber.currentFiber()))
      .withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.CurrentFiber))
      .map(_.collect { case fiber: Fiber.Runtime[_, _] => fiber })

  // called by the fiber itself. ZIO keeps the pending interruption in a FiberRef of its own (a
  // `Cause`, empty until then), which it does not publish: found by its value. An interrupted
  // THREAD counts too, as ZIO turns it into an interruption at the same place
  private def interruptPending(fiber: Fiber.Runtime[_, _]): Boolean =
    Thread.currentThread().isInterrupted || {
      val refs = Unsafe.unsafe(implicit unsafe => fiber.unsafe.getFiberRefs())
      refs.fiberRefs.exists(ref =>
        refs.get(ref).exists {
          case cause: Cause[_] => cause.isInterrupted
          case _               => false
        }
      )
    }
}
