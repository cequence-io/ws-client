package io.cequence.wsclient.service

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Await
import scala.concurrent.duration._

class StreamErrorBodySpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {

  private val system = ActorSystem("stream-error-body-spec")
  implicit private val mat: Materializer = Materializer(system)
  implicit private val ec: scala.concurrent.ExecutionContext = system.dispatcher

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    ()
  }

  "StreamErrorBody.read" should {

    "keep partial bytes received before an upstream error or reset" in {
      val failing = Source(List(1, 2, 3)).map {
        case 1 => ByteString("part-1 ")
        case 2 => ByteString("part-2")
        case _ => throw new java.io.IOException("Connection reset by peer")
      }
      Await.result(
        StreamErrorBody.read(failing, 5.seconds),
        10.seconds
      ) shouldBe "part-1 part-2"
    }

    "keep partial bytes received before the deadline when the body stalls" in {
      val stalling = Source.single(ByteString("before-stall")).concat(Source.never)
      Await.result(
        StreamErrorBody.read(stalling, 200.millis),
        10.seconds
      ) shouldBe "before-stall"
    }
  }
}
