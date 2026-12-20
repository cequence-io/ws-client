package io.cequence.wsclient.stream

import io.cequence.wsclient.service.ws.EngineSupport

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CompletableFuture, Flow, ForkJoinPool, ScheduledFuture, TimeUnit}
import scala.util.control.NonFatal

private[wsclient] object BoundedBodyReader {

  /**
   * Reads at most `maxBytes` of `body` as UTF-8 and completes after `timeoutMs` at the latest,
   * with whatever arrived by then. Never fails unless cancelled by the caller - an upstream
   * error yields the bytes read so far. The upstream is cancelled as soon as enough bytes
   * arrived, the deadline passed, or the returned `CompletableFuture` is cancelled, so neither
   * a huge nor a never-ending body is buffered or waited for.
   */
  def utf8(
    body: Flow.Publisher[ByteBuffer],
    maxBytes: Int,
    timeoutMs: Long
  ): CompletableFuture[String] = {
    val bytes = new ByteArrayOutputStream()
    val result = new CompletableFuture[String]()
    val lock = new Object

    // guarded by `lock`
    var subscription: Flow.Subscription = null
    var finished = false
    var cancelSent = false
    var draining = false
    var requestPending = false

    def drainSubscription(): Unit = {
      var more = true
      while (more) {
        var doCancel = false
        var doRequest = false
        var sub: Flow.Subscription = null
        lock.synchronized {
          sub = subscription
          if (sub == null) {
            draining = false
            more = false
          } else if (finished) {
            if (!cancelSent) {
              cancelSent = true
              requestPending = false
              doCancel = true
            } else {
              draining = false
              more = false
            }
          } else if (requestPending) {
            requestPending = false
            doRequest = true
          } else {
            draining = false
            more = false
          }
        }
        if (doCancel) sub.cancel()
        else if (doRequest) sub.request(Long.MaxValue)
      }
    }

    def triggerDrain(): Unit = {
      val run = lock.synchronized {
        if (draining) false
        else {
          draining = true
          true
        }
      }
      if (run) drainSubscription()
    }

    var timer: ScheduledFuture[_] = null

    def cancelTimer(): Unit = {
      val t = lock.synchronized(timer)
      if (t != null) t.cancel(false)
    }

    def stopUpstream(): Unit = {
      lock.synchronized {
        finished = true
      }
      cancelTimer()
      triggerDrain()
    }

    def finish(): Unit = {
      val text = bytes.synchronized(new String(bytes.toByteArray, StandardCharsets.UTF_8))
      stopUpstream()
      result.complete(text)
      ()
    }

    // a caller cancelling `result` aborts the upstream body and cancels the deadline timer
    result.whenComplete {
      (
        _,
        _
      ) =>
        stopUpstream()
    }

    // Offload `finish()` off the single shared `ws-client-deadlines` timer thread so a
    // downstream `CompletableFuture` callback or `Flow.Subscriber.onError` cannot stall other
    // deadlines in the process.
    val scheduled = EngineSupport.deadlineScheduler.schedule(
      new Runnable {
        override def run(): Unit =
          try
            ForkJoinPool
              .commonPool()
              .execute(new Runnable { override def run(): Unit = finish() })
          catch { case NonFatal(_) => finish() }
      },
      math.max(timeoutMs, 0L),
      TimeUnit.MILLISECONDS
    )
    val alreadyDone = lock.synchronized {
      timer = scheduled
      finished
    }
    if (alreadyDone) scheduled.cancel(false)

    body.subscribe(new Flow.Subscriber[ByteBuffer] {
      override def onSubscribe(s: Flow.Subscription): Unit = {
        lock.synchronized {
          if (subscription == null) {
            subscription = s
            if (!finished) requestPending = true
          }
        }
        triggerDrain()
      }

      override def onNext(buffer: ByteBuffer): Unit = {
        val full = bytes.synchronized {
          val n = math.min(buffer.remaining(), maxBytes - bytes.size())
          if (n > 0) {
            val chunk = new Array[Byte](n)
            buffer.get(chunk)
            bytes.write(chunk)
          }
          bytes.size() >= maxBytes
        }
        if (full) finish()
      }

      override def onError(t: Throwable): Unit = finish()

      override def onComplete(): Unit = finish()
    })

    result
  }
}
