package io.cequence.wsclient.service.ws

import io.cequence.wsclient.stream.DeferredPublisher

import java.util.concurrent.{CompletableFuture, CompletionException, Flow}
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A `CompletableFuture[Flow.Publisher[T]]` as a publisher that can be cancelled BEFORE the
 * future completed: the subscriber gets its subscription at once; a cancel that comes before
 * the future's publisher was subscribed runs `onEarlyCancel` (e.g. cancelling the `sendAsync`
 * future, which aborts the exchange on Java 16+) and, should the publisher arrive anyway,
 * cancels it. Demand requested before the publisher arrived is passed on to it. A failed
 * future is delivered as `onError`. Single-shot.
 */
private[ws] final class CancellableFuturePublisher[T](
  future: CompletableFuture[Flow.Publisher[T]],
  onEarlyCancel: () => Unit
) extends Flow.Publisher[T] {

  private val subscribed = new AtomicBoolean(false)

  override def subscribe(subscriber: Flow.Subscriber[_ >: T]): Unit =
    DeferredPublisher.subscribeOnce(subscribed, subscriber) {
      val relay = new Relay(subscriber)
      // the subscription first: every other signal comes after this returned
      subscriber.onSubscribe(relay)
      future.whenComplete {
        (
          publisher,
          error
        ) =>
          if (error != null) relay.fail(unwrap(error))
          else publisher.subscribe(relay.inner)
          ()
      }
      ()
    }

  private def unwrap(e: Throwable): Throwable = e match {
    case ce: CompletionException if ce.getCause != null => ce.getCause
    case other                                          => other
  }

  private final class Relay(downstream: Flow.Subscriber[_ >: T]) extends Flow.Subscription {

    // guarded by `this`
    private var demand = 0L // requested before the publisher's subscription arrived
    private var upstream: Flow.Subscription = _
    private var cancelled = false
    private var done = false // a terminal signal was delivered (or claimed)

    override def request(n: Long): Unit = {
      var forward: Flow.Subscription = null
      var invalid = false
      synchronized {
        if (!cancelled && !done) {
          if (upstream != null) forward = upstream
          else if (n <= 0) { invalid = true; cancelled = true; done = true }
          else demand = if (demand + n < 0) Long.MaxValue else demand + n
        }
      }
      if (forward != null) forward.request(n) // the publisher handles n <= 0 (rule 3.9)
      else if (invalid) {
        onEarlyCancel()
        downstream.onError(
          new IllegalArgumentException(s"Non-positive request: $n (Reactive Streams rule 3.9)")
        )
      }
    }

    override def cancel(): Unit = {
      var forward: Flow.Subscription = null
      var early = false
      synchronized {
        if (!cancelled) {
          cancelled = true
          if (upstream != null) forward = upstream else early = true
        }
      }
      if (forward != null) forward.cancel()
      else if (early) onEarlyCancel()
    }

    def fail(error: Throwable): Unit = {
      val deliver = synchronized {
        val first = !cancelled && !done
        done = true
        first
      }
      if (deliver) downstream.onError(error)
    }

    val inner: Flow.Subscriber[T] = new Flow.Subscriber[T] {
      override def onSubscribe(subscription: Flow.Subscription): Unit = {
        var cancelNow = false
        var pending = 0L
        Relay.this.synchronized {
          if (upstream != null || cancelled || done) cancelNow = true
          else {
            upstream = subscription
            pending = demand
            demand = 0
          }
        }
        if (cancelNow) subscription.cancel()
        else if (pending > 0) subscription.request(pending)
      }

      override def onNext(item: T): Unit = downstream.onNext(item)

      override def onError(error: Throwable): Unit = fail(error)

      override def onComplete(): Unit = {
        val deliver = Relay.this.synchronized {
          val first = !cancelled && !done
          done = true
          first
        }
        if (deliver) downstream.onComplete()
      }
    }
  }
}
