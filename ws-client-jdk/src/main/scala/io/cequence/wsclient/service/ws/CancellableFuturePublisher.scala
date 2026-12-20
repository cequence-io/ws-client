package io.cequence.wsclient.service.ws

import io.cequence.wsclient.stream.DeferredPublisher

import java.net.http.HttpResponse.{BodyHandler, BodyHandlers, BodySubscriber, ResponseInfo}
import java.nio.ByteBuffer
import java.util.concurrent.{
  CancellationException,
  CompletableFuture,
  CompletionException,
  CompletionStage,
  Flow
}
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
    private var demand =
      0L // requested before the publisher's subscription arrived (or queued)
    private var badRequest: Option[Long] = None // non-positive request to forward to upstream
    private var upstream: Flow.Subscription = _
    private var cancelled = false
    private var cancelSent = false
    private var done = false // a terminal signal was delivered (or claimed)
    private var drainingUpstream = false

    override def request(n: Long): Unit = {
      var invalidEarly = false
      var drain = false
      synchronized {
        if (!cancelled && !done) {
          if (n <= 0) {
            if (upstream != null) {
              if (badRequest.isEmpty) badRequest = Some(n)
              if (!drainingUpstream) { drainingUpstream = true; drain = true }
            } else {
              invalidEarly = true
              cancelled = true
              done = true
            }
          } else {
            demand = if (demand + n < 0) Long.MaxValue else demand + n
            if (upstream != null && !drainingUpstream) {
              drainingUpstream = true
              drain = true
            }
          }
        }
      }
      if (drain) drainUpstream()
      else if (invalidEarly) {
        onEarlyCancel()
        downstream.onError(
          new IllegalArgumentException(s"Non-positive request: $n (Reactive Streams rule 3.9)")
        )
      }
    }

    override def cancel(): Unit = {
      var early = false
      var drain = false
      synchronized {
        if (!cancelled) {
          cancelled = true
          demand = 0L
          badRequest = None
          if (upstream != null) {
            if (!drainingUpstream) { drainingUpstream = true; drain = true }
          } else early = true
        }
      }
      if (drain) drainUpstream()
      else if (early) onEarlyCancel()
    }

    // serializes every call to `upstream.request` / `upstream.cancel` (Reactive Streams 2.7)
    private def drainUpstream(): Unit = {
      var more = true
      while (more) {
        var sub: Flow.Subscription = null
        var doCancel = false
        var toRequest = 0L
        var bad: Option[Long] = None
        synchronized {
          sub = upstream
          if (sub == null) {
            drainingUpstream = false
            more = false
          } else if (cancelled) {
            if (!cancelSent) {
              cancelSent = true
              doCancel = true
            } else {
              drainingUpstream = false
              more = false
            }
          } else if (badRequest.isDefined) {
            bad = badRequest
            badRequest = None
            demand = 0L
          } else if (demand > 0L) {
            toRequest = demand
            demand = 0L
          } else {
            drainingUpstream = false
            more = false
          }
        }
        if (doCancel) sub.cancel()
        else if (bad.isDefined) sub.request(bad.get)
        else if (toRequest > 0L) sub.request(toRequest)
      }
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
        var cancelDuplicate = false
        var drain = false
        Relay.this.synchronized {
          if (upstream != null) cancelDuplicate = true
          else if (cancelled || done) cancelDuplicate = true
          else {
            upstream = subscription
            if ((demand > 0L || badRequest.isDefined) && !drainingUpstream) {
              drainingUpstream = true
              drain = true
            }
          }
        }
        if (cancelDuplicate) subscription.cancel()
        else if (drain) drainUpstream()
      }

      override def onNext(item: T): Unit =
        if (!Relay.this.synchronized(cancelled || done))
          downstream.onNext(item)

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

/**
 * Cancellation-aware wrapper around `BodyHandlers.ofPublisher()` for `java.net.http`.
 *
 * On Java 11 (before JDK-8245462 in Java 16), `HttpClient.sendAsync(...).cancel(true)` fails
 * the returned `CompletableFuture` without aborting the HTTP exchange; when the response head
 * arrives later, `HttpClient` still invokes `BodyHandler.apply(responseInfo)` and delivers the
 * body subscription. With plain `BodyHandlers.ofPublisher()`, that body publisher was dropped
 * unsubscribed and held the connection open until the server closed it. Even on Java 16+, a
 * cancel can race head arrival.
 *
 * Calling `cancel()` here:
 *   - before `apply`: returns a subscriber that immediately cancels the HTTP subscription upon
 *     `onSubscribe` (aborting the connection on Java 11 as soon as the head arrives);
 *   - between `apply` and `onSubscribe`: cancels the HTTP subscription immediately upon
 *     `onSubscribe` without handing it to the delegate;
 *   - after `onSubscribe`: cancels the wrapped HTTP subscription directly (serialized with any
 *     concurrent `request`, Reactive Streams rule 2.7), aborting slow error-body reads or
 *     discarded streaming responses whose body publisher was never opened.
 */
private[ws] final class CancellablePublisherHandler
    extends BodyHandler[Flow.Publisher[java.util.List[ByteBuffer]]] {

  import CancellablePublisherHandler._

  // guarded by `this`
  private var cancelled = false
  private var activeSub: SerializedSubscription = _

  override def apply(
    responseInfo: ResponseInfo
  ): BodySubscriber[Flow.Publisher[java.util.List[ByteBuffer]]] =
    if (synchronized(cancelled))
      new CancellingBodySubscriber
    else {
      val delegate = BodyHandlers.ofPublisher().apply(responseInfo)
      new BodySubscriber[Flow.Publisher[java.util.List[ByteBuffer]]] {
        override def getBody: CompletionStage[Flow.Publisher[java.util.List[ByteBuffer]]] =
          delegate.getBody

        override def onSubscribe(s: Flow.Subscription): Unit = {
          val wrapped = new SerializedSubscription(s)
          val cancelNow = CancellablePublisherHandler.this.synchronized {
            if (cancelled) true
            else {
              activeSub = wrapped
              false
            }
          }
          if (cancelNow) {
            wrapped.cancel()
            delegate.onSubscribe(NoOpSubscription)
            delegate.onError(new CancellationException("stream cancelled"))
          } else
            delegate.onSubscribe(wrapped)
        }

        override def onNext(item: java.util.List[ByteBuffer]): Unit = delegate.onNext(item)

        override def onError(throwable: Throwable): Unit = delegate.onError(throwable)

        override def onComplete(): Unit = delegate.onComplete()
      }
    }

  /**
   * Idempotent: cancels the underlying HTTP body subscription whenever it exists or arrives.
   */
  def cancel(): Unit = {
    val sub = synchronized {
      cancelled = true
      val current = activeSub
      activeSub = null
      current
    }
    if (sub != null) sub.cancel()
  }
}

private[ws] object CancellablePublisherHandler {

  private[ws] def emptyPublisher[T]: Flow.Publisher[T] = new Flow.Publisher[T] {
    override def subscribe(subscriber: Flow.Subscriber[_ >: T]): Unit = {
      subscriber.onSubscribe(new Flow.Subscription {
        override def request(n: Long): Unit = ()
        override def cancel(): Unit = ()
      })
      subscriber.onComplete()
    }
  }

  private val NoOpSubscription: Flow.Subscription = new Flow.Subscription {
    override def request(n: Long): Unit = ()
    override def cancel(): Unit = ()
  }

  private final class CancellingBodySubscriber
      extends BodySubscriber[Flow.Publisher[java.util.List[ByteBuffer]]] {
    private val body = new CompletableFuture[Flow.Publisher[java.util.List[ByteBuffer]]]()

    override def getBody: CompletionStage[Flow.Publisher[java.util.List[ByteBuffer]]] = body

    override def onSubscribe(s: Flow.Subscription): Unit =
      try s.cancel()
      finally {
        body.complete(emptyPublisher)
        ()
      }

    override def onNext(item: java.util.List[ByteBuffer]): Unit = ()

    override def onError(throwable: Throwable): Unit = {
      body.completeExceptionally(throwable)
      ()
    }

    override def onComplete(): Unit = {
      body.complete(emptyPublisher)
      ()
    }
  }

  /**
   * Serializes `request` and `cancel` calls to `target` without holding a monitor across them
   * (Reactive Streams rule 2.7). `target.cancel()` is invoked at most once and never followed
   * by `target.request`.
   */
  private[ws] final class SerializedSubscription(target: Flow.Subscription)
      extends Flow.Subscription {

    // guarded by `this`
    private var demand = 0L
    private var cancelled = false
    private var cancelSent = false
    private var draining = false

    override def request(n: Long): Unit = {
      val run = synchronized {
        if (cancelled || n <= 0L) false
        else {
          val sum = demand + n
          demand = if (sum < 0L) Long.MaxValue else sum
          if (draining) false
          else {
            draining = true
            true
          }
        }
      }
      if (run) drain()
    }

    override def cancel(): Unit = {
      val run = synchronized {
        if (cancelled) false
        else {
          cancelled = true
          demand = 0L
          if (draining) false
          else {
            draining = true
            true
          }
        }
      }
      if (run) drain()
    }

    private def drain(): Unit = {
      var more = true
      while (more) {
        var doCancel = false
        var toRequest = 0L
        synchronized {
          if (cancelled) {
            if (!cancelSent) {
              cancelSent = true
              doCancel = true
            } else {
              draining = false
              more = false
            }
          } else if (demand > 0L) {
            toRequest = demand
            demand = 0L
          } else {
            draining = false
            more = false
          }
        }
        if (doCancel) target.cancel()
        else if (toRequest > 0L) target.request(toRequest)
      }
    }
  }
}
