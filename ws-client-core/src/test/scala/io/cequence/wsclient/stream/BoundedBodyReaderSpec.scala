package io.cequence.wsclient.stream

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, Flow, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

class BoundedBodyReaderSpec extends AnyWordSpec with Matchers {

  "BoundedBodyReader.utf8" should {

    "offload timeout completion off the shared ws-client-deadlines thread" in {
      val cancelled = new CountDownLatch(1)
      val callbackThread = new AtomicReference[String]()
      val callbackDone = new CountDownLatch(1)

      val stalled = new Flow.Publisher[ByteBuffer] {
        override def subscribe(subscriber: Flow.Subscriber[_ >: ByteBuffer]): Unit =
          subscriber.onSubscribe(new Flow.Subscription {
            override def request(n: Long): Unit =
              subscriber.onNext(ByteBuffer.wrap("partial".getBytes(StandardCharsets.UTF_8)))
            override def cancel(): Unit = cancelled.countDown()
          })
      }

      val future = BoundedBodyReader.utf8(stalled, 4096, 50L)
      future.thenRun(new Runnable {
        override def run(): Unit = {
          callbackThread.set(Thread.currentThread().getName)
          callbackDone.countDown()
        }
      })

      future.get(5, TimeUnit.SECONDS) shouldBe "partial"
      cancelled.await(5, TimeUnit.SECONDS) shouldBe true
      callbackDone.await(5, TimeUnit.SECONDS) shouldBe true
      callbackThread.get() should not be "ws-client-deadlines"
    }

    "cancel the upstream subscription when the returned future is cancelled" in {
      val cancelled = new CountDownLatch(1)
      val stalled = new Flow.Publisher[ByteBuffer] {
        override def subscribe(subscriber: Flow.Subscriber[_ >: ByteBuffer]): Unit =
          subscriber.onSubscribe(new Flow.Subscription {
            override def request(n: Long): Unit = ()
            override def cancel(): Unit = cancelled.countDown()
          })
      }

      val future = BoundedBodyReader.utf8(stalled, 4096, 10000L)
      future.cancel(true) shouldBe true
      cancelled.await(5, TimeUnit.SECONDS) shouldBe true
    }

    "stop upstream once maxBytes have been read" in {
      val cancelled = new AtomicBoolean(false)
      val publisher = new Flow.Publisher[ByteBuffer] {
        override def subscribe(subscriber: Flow.Subscriber[_ >: ByteBuffer]): Unit =
          subscriber.onSubscribe(new Flow.Subscription {
            override def request(n: Long): Unit = {
              subscriber.onNext(ByteBuffer.wrap("abcdefghij".getBytes(StandardCharsets.UTF_8)))
              if (!cancelled.get())
                subscriber.onNext(ByteBuffer.wrap("more".getBytes(StandardCharsets.UTF_8)))
            }
            override def cancel(): Unit = cancelled.set(true)
          })
      }

      val future = BoundedBodyReader.utf8(publisher, 5, 5000L)
      future.get(5, TimeUnit.SECONDS) shouldBe "abcde"
      cancelled.get() shouldBe true
    }
  }
}
