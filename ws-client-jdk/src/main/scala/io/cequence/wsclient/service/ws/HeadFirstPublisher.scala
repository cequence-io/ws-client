package io.cequence.wsclient.service.ws

import io.cequence.wsclient.stream.DeferredPublisher

import java.util.concurrent.Flow

/**
 * `head`, then the elements of `body`, mapped with `f` - the publisher of a response whose
 * head is delivered before any body element (`execStreamRichCall`). Single-shot, like `body`.
 *
 * The body is subscribed AT ONCE (java.net.http holds a connection whose body publisher is
 * never subscribed), but nothing of it is requested before the head was delivered: the head
 * takes one unit of the first demand, the rest of it - and all later demand - goes to the
 * body. Its completion or failure, which may come without any demand, waits for the head.
 * Signals are serialized: the head is delivered outside the lock, and no body demand is passed
 * on while it is being delivered (so no body element can overtake or nest in it). A cancel -
 * also before the body's subscription arrived - cancels the body.
 */
private[ws] final class HeadFirstPublisher[T, U](
  head: T,
  body: Flow.Publisher[U],
  f: U => T
) extends Flow.Publisher[T] {

  private val subscribed = new java.util.concurrent.atomic.AtomicBoolean(false)

  override def subscribe(downstream: Flow.Subscriber[_ >: T]): Unit =
    DeferredPublisher.subscribeOnce(subscribed, downstream) {
      val relay = new Relay(downstream)
      downstream.onSubscribe(relay)
      body.subscribe(relay)
    }

  private final class Relay(downstream: Flow.Subscriber[_ >: T])
      extends Flow.Subscription
      with Flow.Subscriber[U] {

    // all guarded by `this`
    private var upstream: Flow.Subscription = _
    private var headDone = false
    private var deliveringHead = false
    private var pendingDemand = 0L // body demand not passed on yet
    private var terminal: Option[Option[Throwable]] = None // a body end waiting for the head
    private var cancelled = false
    private var finished = false

    override def request(n: Long): Unit =
      if (n <= 0) {
        cancel()
        signalError(new IllegalArgumentException(s"non-positive request: $n"))
      } else {
        val deliverHead = synchronized {
          if (cancelled || finished) false
          else if (!headDone && !deliveringHead) {
            deliveringHead = true
            pendingDemand = add(pendingDemand, n - 1)
            true
          } else {
            // the head is out, or being delivered: demand for the body
            pendingDemand = add(pendingDemand, n)
            false
          }
        }
        if (deliverHead) {
          downstream.onNext(head)
          afterHead()
        } else
          passOnDemand()
      }

    // the head is out: a buffered end follows it, or the pending demand goes to the body
    private def afterHead(): Unit = {
      val end = synchronized {
        deliveringHead = false
        headDone = true
        if (cancelled) None
        else {
          val buffered = terminal
          if (buffered.isDefined) finished = true
          buffered
        }
      }
      end match {
        case Some(None)        => downstream.onComplete()
        case Some(Some(error)) => downstream.onError(error)
        case None              => passOnDemand()
      }
    }

    private def passOnDemand(): Unit = {
      val (subscription, demand) = synchronized {
        if (headDone && !cancelled && !finished && upstream != null && pendingDemand > 0) {
          val demand = pendingDemand
          pendingDemand = 0
          (upstream, demand)
        } else (null, 0L)
      }
      if (subscription != null) subscription.request(demand)
    }

    override def cancel(): Unit = {
      val subscription = synchronized {
        cancelled = true
        upstream
      }
      if (subscription != null) subscription.cancel()
    }

    override def onSubscribe(subscription: Flow.Subscription): Unit = {
      val cancelNow = synchronized {
        if (upstream != null) true
        else {
          upstream = subscription
          cancelled
        }
      }
      if (cancelNow) subscription.cancel() else passOnDemand()
    }

    override def onNext(item: U): Unit =
      if (!synchronized(cancelled || finished))
        downstream.onNext(f(item))

    override def onError(error: Throwable): Unit = end(Some(error))

    override def onComplete(): Unit = end(None)

    private def end(error: Option[Throwable]): Unit = {
      val now = synchronized {
        if (cancelled || finished) false
        else if (!headDone) {
          terminal = Some(error)
          false
        } else {
          finished = true
          true
        }
      }
      if (now) error.fold(downstream.onComplete())(downstream.onError)
    }

    private def signalError(error: Throwable): Unit = {
      val now = synchronized {
        val first = !finished
        finished = true
        first
      }
      if (now) downstream.onError(error)
    }

    private def add(
      a: Long,
      b: Long
    ): Long = {
      val sum = a + b
      if (sum < 0) Long.MaxValue else sum
    }
  }
}

private[ws] object HeadFirstPublisher {

  /** A publisher that completes at once. */
  def empty[T]: Flow.Publisher[T] = new Flow.Publisher[T] {
    override def subscribe(subscriber: Flow.Subscriber[_ >: T]): Unit = {
      subscriber.onSubscribe(new Flow.Subscription {
        override def request(n: Long): Unit = ()
        override def cancel(): Unit = ()
      })
      subscriber.onComplete()
    }
  }
}
