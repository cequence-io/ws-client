package io.cequence.wsclient.service.ws

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.Flow
import scala.collection.mutable

class HeadFirstPublisherSpec extends AnyWordSpec with Matchers {

  // a body publisher driven by the test: what was requested, whether it was cancelled
  private class Body extends Flow.Publisher[Int] {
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

  // records signals; checks they never nest
  private final class Recorder(onNextRequest: Option[Long] = None)
      extends Flow.Subscriber[String] {
    val signals = mutable.Buffer.empty[String]
    var subscription: Flow.Subscription = _
    private var inHead = false
    var nestedInHead = false // a signal while the head was being delivered

    private def signal(s: String)(after: => Unit): Unit = {
      if (inHead) nestedInHead = true
      signals += s
      if (s == "head") inHead = true
      try after
      finally if (s == "head") inHead = false
    }

    override def onSubscribe(s: Flow.Subscription): Unit = subscription = s
    override def onNext(item: String): Unit =
      signal(item)(onNextRequest.foreach(n => subscription.request(n)))
    override def onError(e: Throwable): Unit = signal(s"error ${e.getMessage}")(())
    override def onComplete(): Unit = signal("complete")(())
  }

  private def publisher(body: Body) = new HeadFirstPublisher[String, Int](
    "head",
    body,
    i => s"chunk $i"
  )

  "HeadFirstPublisher" should {

    "subscribe the body at once, but request none of it before the head" in {
      val body = new Body
      val recorder = new Recorder
      publisher(body).subscribe(recorder)
      body.subscriber should not be null
      body.requested shouldBe 0

      recorder.subscription.request(1)
      recorder.signals shouldBe Seq("head")
      body.requested shouldBe 0

      recorder.subscription.request(2)
      body.requested shouldBe 2
      body.subscriber.onNext(1)
      body.subscriber.onNext(2)
      body.subscriber.onComplete()
      recorder.signals shouldBe Seq("head", "chunk 1", "chunk 2", "complete")
    }

    "pass the rest of the first demand on after the head" in {
      val body = new Body
      val recorder = new Recorder
      publisher(body).subscribe(recorder)
      recorder.subscription.request(5)
      recorder.signals shouldBe Seq("head")
      body.requested shouldBe 4
    }

    "deliver an end that came without demand only after the head" in {
      val completed = new Body
      val recorder = new Recorder
      publisher(completed).subscribe(recorder)
      completed.subscriber.onComplete()
      recorder.signals shouldBe empty
      recorder.subscription.request(1)
      recorder.signals shouldBe Seq("head", "complete")

      val failed = new Body
      val failure = new Recorder
      publisher(failed).subscribe(failure)
      failed.subscriber.onError(new RuntimeException("reset"))
      failure.subscription.request(1)
      failure.signals shouldBe Seq("head", "error reset")
    }

    "never nest a body element in the head's delivery (a re-entrant request)" in {
      val body = new Body {
        // delivers synchronously on demand
        override def subscribe(s: Flow.Subscriber[_ >: Int]): Unit = {
          subscriber = s
          s.onSubscribe(new Flow.Subscription {
            private var next = 0
            override def request(n: Long): Unit = {
              requested += n
              var i = 0L
              while (i < n && next < 3) { next += 1; s.onNext(next); i += 1 }
              if (next == 3) s.onComplete()
            }
            override def cancel(): Unit = cancelled = true
          })
        }
      }
      val recorder = new Recorder(onNextRequest = Some(1))
      publisher(body).subscribe(recorder)
      recorder.subscription.request(1)
      recorder.signals shouldBe Seq("head", "chunk 1", "chunk 2", "chunk 3", "complete")
      recorder.nestedInHead shouldBe false
    }

    "cancel the body on a cancel, before or after the head" in {
      val before = new Body
      val early = new Recorder
      publisher(before).subscribe(early)
      early.subscription.cancel()
      before.cancelled shouldBe true
      early.subscription.request(1)
      early.signals shouldBe empty

      val after = new Body
      val late = new Recorder
      publisher(after).subscribe(late)
      late.subscription.request(1)
      late.subscription.cancel()
      after.cancelled shouldBe true
      late.signals shouldBe Seq("head")
    }

    "cancel a body whose subscription arrives after the cancel" in {
      final class PendingBody extends Body {
        var pending: Flow.Subscriber[_ >: Int] = _
        override def subscribe(s: Flow.Subscriber[_ >: Int]): Unit = pending = s
      }
      val body = new PendingBody
      val recorder = new Recorder
      publisher(body).subscribe(recorder)
      recorder.subscription.cancel()
      var cancelled = false
      body.pending.onSubscribe(new Flow.Subscription {
        override def request(n: Long): Unit = ()
        override def cancel(): Unit = cancelled = true
      })
      cancelled shouldBe true
    }

    "refuse a second subscriber" in {
      val p = publisher(new Body)
      p.subscribe(new Recorder)
      val second = new Recorder
      p.subscribe(second)
      second.signals.head should startWith("error")
    }
  }
}
