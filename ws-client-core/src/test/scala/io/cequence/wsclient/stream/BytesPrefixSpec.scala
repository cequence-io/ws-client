package io.cequence.wsclient.stream

import io.cequence.wsclient.domain.RequestBody
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.Json

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

class BytesPrefixSpec extends AnyWordSpec with Matchers {

  implicit private val ec: ExecutionContext = ExecutionContext.global

  private def chunks(sizes: Int*): AsyncStream[Bytes] =
    AsyncStream.fromIterable(sizes.toList.zipWithIndex.map { case (size, i) =>
      Bytes(Array.fill(size)(i.toByte))
    })

  private def prefix(
    stream: AsyncStream[Bytes],
    max: Long
  ): (Int, Boolean) = {
    val viaFuture = Await.result(stream.runToBytesPrefix(max), 10.seconds)
    val viaCall = Await.result(stream.runToBytesPrefixCall(max).toFuture, 10.seconds)
    viaCall shouldBe viaFuture
    (viaFuture.bytes.length, viaFuture.truncated)
  }

  "runToBytesPrefix" should {

    "keep a body that fits whole, also one of exactly the limit" in {
      prefix(chunks(3, 4), 10) shouldBe ((7, false))
      prefix(chunks(3, 4), 7) shouldBe ((7, false))
      prefix(AsyncStream.empty[Bytes], 0) shouldBe ((0, false))
    }

    "cut a longer body at the limit and mark it truncated, mid-chunk too" in {
      prefix(chunks(3, 4), 6) shouldBe ((6, true))
      prefix(chunks(3, 4), 3) shouldBe ((3, true))
      prefix(chunks(3, 4), 0) shouldBe ((0, true))
      val cut = Await.result(chunks(3, 4).runToBytesPrefix(5), 10.seconds).bytes
      cut.toArray.toSeq shouldBe Seq[Byte](0, 0, 0, 1, 1)
    }

    "stop reading once over the limit" in {
      val pulled = new AtomicInteger()
      val endless = AsyncStream.fromIterator(() =>
        Iterator.continually { pulled.incrementAndGet(); Bytes(new Array[Byte](100)) }
      )
      prefix(endless, 250) shouldBe ((250, true))
      pulled.get() should be < 20
    }

    "never grow its buffer beyond the limit, and hand a full one over without a copy" in {
      // 40-byte chunks: 64 -> 100 (not 128), and 100 bytes fill it exactly
      val cut = Await.result(chunks(40, 40, 40).runToBytesPrefix(100), 10.seconds).bytes
      cut.length shouldBe 100
      cut.unsafeArray.length shouldBe 100
      val whole = Await.result(chunks(40, 40).runToBytes(80), 10.seconds)
      whole.unsafeArray.length shouldBe 80
      Bytes
        .concat(Seq(Bytes(new Array[Byte](50)), Bytes(new Array[Byte](50))))
        .unsafeArray
        .length shouldBe 100
    }

    "refuse a negative limit" in {
      an[IllegalArgumentException] should be thrownBy
        Await.result(chunks(1).runToBytesPrefix(-1), 10.seconds)
      an[IllegalArgumentException] should be thrownBy
        Await.result(chunks(1).runToBytesPrefixCall(-1).toFuture, 10.seconds)
    }
  }

  "RequestBody" should {

    "expose default content types and build jsonText as UTF-8 text" in {
      RequestBody.Text("é{}").contentType shouldBe Some("text/plain; charset=UTF-8")
      RequestBody.Json(Json.arr(1, "a")).contentType shouldBe Some("application/json")
      RequestBody.jsonText("{ }") shouldBe RequestBody.Text("{ }", "application/json")
      RequestBody.jsonText("{ }").contentType shouldBe Some("application/json")
      RequestBody.Empty.contentType shouldBe None
      RequestBody.Binary(Bytes(Array[Byte](1))).contentType shouldBe
        Some("application/octet-stream")
    }

    "share the array of bytes that span all of it, and copy a slice" in {
      val whole = Array[Byte](1, 2, 3)
      RequestBody.wholeArray(Bytes.unsafeWrap(whole)) should be theSameInstanceAs whole
      RequestBody.wholeArray(Bytes.unsafeWrap(whole).drop(1)).toSeq shouldBe Seq[Byte](2, 3)
    }
  }
}
