package io.cequence.wsclient.service.ws

import org.scalatest.LoneElement
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.{CompletableFuture, Flow}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

class CancellableFuturePublisherSpec extends AnyWordSpec with Matchers with LoneElement {

  // an upstream publisher driven by the test
  private class Upstream extends Flow.Publisher[Int] {
    var subscriber: Flow.Subscriber[_ >: Int] = _
    var requested = 0L
    var cancelled = false

    override def subscribe(s: Flow.Subscriber[_ >: Int]): Unit = {
      subscriber = s
      s.onSubscribe(new Flow.Subscription {
        override def request(n: Long): Unit = requested += n
        override def cancel(): Unit = cancelled = true
      })
    }
  }

  private class Recorder extends Flow.Subscriber[Int] {
    val signals = mutable.Buffer.empty[String]
    var subscription: Flow.Subscription = _

    override def onSubscribe(s: Flow.Subscription): Unit = subscription = s
    override def onNext(item: Int): Unit = signals += s"next $item"
    override def onError(e: Throwable): Unit = signals += s"error ${e.getMessage}"
    override def onComplete(): Unit = signals += "complete"
  }

  private def setUp() = {
    val future = new CompletableFuture[Flow.Publisher[Int]]()
    val earlyCancels = new AtomicInteger()
    val recorder = new Recorder
    new CancellableFuturePublisher[Int](future, () => { earlyCancels.incrementAndGet(); () })
      .subscribe(recorder)
    (future, earlyCancels, recorder)
  }

  "CancellableFuturePublisher" should {

    "subscribe at once and pass demand requested before the publisher arrived on to it" in {
      val (future, _, recorder) = setUp()
      recorder.subscription should not be null
      recorder.subscription.request(3)

      val upstream = new Upstream
      future.complete(upstream)
      upstream.requested shouldBe 3
      recorder.subscription.request(2)
      upstream.requested shouldBe 5

      upstream.subscriber.onNext(1)
      upstream.subscriber.onComplete()
      recorder.signals shouldBe Seq("next 1", "complete")
    }

    "run onEarlyCancel on a cancel before the publisher arrived, and cancel it on arrival" in {
      val (future, earlyCancels, recorder) = setUp()
      recorder.subscription.request(1)
      recorder.subscription.cancel()
      recorder.subscription.cancel()
      earlyCancels.get() shouldBe 1

      val upstream = new Upstream
      future.complete(upstream)
      upstream.cancelled shouldBe true
      upstream.requested shouldBe 0
      recorder.signals shouldBe empty
    }

    "cancel the publisher, not the future, once it arrived" in {
      val (future, earlyCancels, recorder) = setUp()
      val upstream = new Upstream
      future.complete(upstream)
      recorder.subscription.cancel()
      upstream.cancelled shouldBe true
      earlyCancels.get() shouldBe 0
    }

    "deliver a failed future as onError, and nothing after a cancel" in {
      val (future, _, recorder) = setUp()
      future.completeExceptionally(new RuntimeException("refused"))
      recorder.signals shouldBe Seq("error refused")

      val (cancelledFuture, _, cancelledRecorder) = setUp()
      cancelledRecorder.subscription.cancel()
      cancelledFuture.completeExceptionally(new RuntimeException("refused"))
      cancelledRecorder.signals shouldBe empty
    }

    "fail a non-positive request before the publisher arrived" in {
      val (future, earlyCancels, recorder) = setUp()
      recorder.subscription.request(0)
      recorder.signals.loneElement should startWith("error Non-positive request")
      earlyCancels.get() shouldBe 1

      val upstream = new Upstream
      future.complete(upstream)
      upstream.cancelled shouldBe true
    }

    "refuse a second subscriber" in {
      val future = CompletableFuture.completedFuture[Flow.Publisher[Int]](new Upstream)
      val publisher = new CancellableFuturePublisher[Int](future, () => ())
      publisher.subscribe(new Recorder)
      val second = new Recorder
      publisher.subscribe(second)
      second.signals.loneElement should startWith("error")
    }

    "suppress stray onNext signals after cancel" in {
      val (future, _, recorder) = setUp()
      val upstream = new Upstream
      future.complete(upstream)
      recorder.subscription.request(2)
      upstream.subscriber.onNext(1)
      recorder.subscription.cancel()
      upstream.subscriber.onNext(2)
      recorder.signals shouldBe Seq("next 1")
    }
  }
}
