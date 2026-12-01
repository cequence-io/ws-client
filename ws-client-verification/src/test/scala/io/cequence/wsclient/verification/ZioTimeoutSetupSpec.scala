package io.cequence.wsclient.verification

import io.cequence.wsclient.stream.ZioInterop._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import zio.{Cause, Exit, Fiber, Runtime, Supervisor, Trace, UIO, Unsafe, ZEnvironment, ZIO}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

class ZioTimeoutSetupSpec extends AnyWordSpec with Matchers {

  private implicit val runtime: Runtime[Any] = Runtime.default

  private def unsafeRun[A](effect: UIO[A]): A =
    Unsafe.unsafe(implicit unsafe =>
      Await.result(runtime.unsafe.runToFuture(effect), 10.seconds)
    )

  "A ZIO timeout" should {
    "release every timeout fiber when interrupted at each fork during setup" in {
      for {
        withLate <- List(false, true)
        interruptAt <- 1 to 3 // upstream, timer, watcher
      } withClue(s"withLate=$withLate interruptAt=$interruptAt: ") {
        val children = new ConcurrentLinkedQueue[Fiber.Runtime[Any, Any]]()
        val supervisor = new Supervisor[Unit] {
          override def value(
            implicit trace: Trace
          ): UIO[Unit] = ZIO.unit
          override def onStart[R, E, A](
            environment: ZEnvironment[R],
            effect: ZIO[R, E, A],
            parent: Option[Fiber.Runtime[Any, Any]],
            fiber: Fiber.Runtime[E, A]
          )(
            implicit unsafe: Unsafe
          ): Unit = {
            children.add(fiber)
            if (children.size == interruptAt)
              parent.foreach(_.unsafe.interrupt(Cause.interrupt(fiber.id)))
          }
          override def onEnd[R, E, A](
            exit: Exit[E, A],
            fiber: Fiber.Runtime[E, A]
          )(
            implicit unsafe: Unsafe
          ): Unit = ()
        }
        val call = ZIO.never.toAsyncCall
        val timed =
          if (withLate)
            call.timeout(1.hour, new RuntimeException("limit"), _ => (), _ => ())
          else call.timeout(1.hour)
        val exit = unsafeRun(timed.toZIO.supervised(supervisor).fork.flatMap(_.await))
        exit.isInterrupted shouldBe true
        children.size should be >= interruptAt
        children.asScala.foreach(child => unsafeRun(child.poll).isDefined shouldBe true)
      }
    }
  }
}
