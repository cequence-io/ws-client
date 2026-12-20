package external.engine

import io.cequence.wsclient.domain._
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.service.ws.FilePart
import io.cequence.wsclient.service.{WSClientEngine, WSClientOutputStreamCore}
import io.cequence.wsclient.stream.{AsyncStream, Bytes}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.JsValue

import java.io.File
import java.net.ConnectException
import java.nio.ByteBuffer
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * Verifies that an engine defined OUTSIDE `package io.cequence.wsclient` can implement
 * `WSClientOutputStreamCore.responsePartStream` using the public `ResponsePart` /
 * `ResponseHead` / `ResponseChunk` API.
 */
class OutsideEngineResponsePartStreamSpec extends AnyWordSpec with Matchers {

  implicit private val ec: ExecutionContext = ExecutionContext.global

  private final class CustomExternalEngine(
    val bodyCancelled: AtomicBoolean = new AtomicBoolean(false)
  ) extends WSClientEngine
      with WSClientOutputStreamCore {

    override protected implicit val ec: ExecutionContext = ExecutionContext.global

    override protected def responsePartStream(
      site: SiteBinding,
      endPoint: String,
      method: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      body: RequestBody,
      extraHeaders: Seq[(String, String)],
      acceptable: Int => Boolean
    ): AsyncStream[ResponsePart] =
      endPoint match {
        case "ok" =>
          AsyncStream.fromIterable[ResponsePart](
            List(
              ResponseHead(200, Map("Content-Type" -> Seq("text/plain")), None),
              ResponseChunk(Bytes.utf8("hello ")),
              ResponseChunk(Bytes.utf8("outside"))
            )
          )
        case "error" =>
          val code = 503
          if (acceptable(code))
            AsyncStream.fromIterable[ResponsePart](
              List(
                ResponseHead(code, Map("Retry-After" -> Seq("5")), None),
                ResponseChunk(Bytes.utf8("body"))
              )
            )
          else
            AsyncStream.single[ResponsePart](
              ResponseHead(code, Map("Retry-After" -> Seq("5")), Some("overloaded"))
            )
        case "discardable" =>
          AsyncStream
            .single[ResponsePart](ResponseHead(200, Map.empty, None))
            .concat(
              AsyncStream
                .fromIterable(1 to 1000)
                .map(_ => ResponseChunk(Bytes.utf8("x" * 1024)): ResponsePart)
            )
            .onTerminate(_ => bodyCancelled.set(true))
        case "refused" =>
          AsyncStream.failed[ResponsePart](new ConnectException("Connection refused"))
        case other =>
          AsyncStream.failed[ResponsePart](new IllegalArgumentException(s"unknown: $other"))
      }

    // unused engine methods
    override def execGETRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPOSTRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[JsValue])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPOSTBodyRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      body: JsValue,
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def transportSettings: TransportSettings = TransportSettings()

    override def copy(
      transportSettings: TransportSettings,
      reuseExecContext: Boolean
    ): WSClientEngine with WSClientOutputStreamCore =
      new CustomExternalEngine(bodyCancelled)

    override def execPOSTMultipartRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      fileParams: Seq[(String, File, Option[String])],
      bodyParams: Seq[(String, Option[Any])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int],
      useInMemoryBody: Boolean
    )(
      implicit filePartToContent: FilePart => String
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPUTMultipartRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      fileParams: Seq[(String, File, Option[String])],
      bodyParams: Seq[(String, Option[Any])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int],
      useInMemoryBody: Boolean
    )(
      implicit filePartToContent: FilePart => String
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPUTFileRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      urlParams: Seq[(String, Option[Any])],
      file: File,
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPOSTURLEncodedRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[Any])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPOSTFileRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      urlParams: Seq[(String, Option[Any])],
      file: File,
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execDELETERich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPATCHRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[JsValue])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPUTRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[JsValue])],
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execPUTBodyRich(
      site: SiteBinding,
      endPoint: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      body: JsValue,
      extraHeaders: Seq[(String, String)],
      acceptableStatusCodes: Seq[Int]
    ): Future[RichResponse] = Future.failed(new UnsupportedOperationException)

    override def execJsonStreamPublisher(
      site: SiteBinding,
      endPoint: String,
      method: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[JsValue])],
      extraHeaders: Seq[(String, String)],
      framingDelimiter: String,
      maxFrameLength: Option[Int],
      stripPrefix: Option[String],
      stripSuffix: Option[String]
    ): Flow.Publisher[JsValue] = throw new UnsupportedOperationException

    override def execRawStreamPublisher(
      site: SiteBinding,
      endPoint: String,
      method: String,
      endPointParam: Option[String],
      params: Seq[(String, Option[Any])],
      bodyParams: Seq[(String, Option[JsValue])],
      extraHeaders: Seq[(String, String)]
    ): Flow.Publisher[ByteBuffer] = throw new UnsupportedOperationException

    override def close(): Unit = ()
  }

  "an engine outside io.cequence.wsclient implementing responsePartStream" should {

    "stream acceptable responses, surface error bodies, discard bodies, and run site.recoverErrors" in {
      val engine = new CustomExternalEngine
      val site = SiteBinding("http://example.invalid")

      val ok = Await.result(
        engine.execStreamRichCall(site, endPoint = "ok", method = "GET").toFuture,
        10.seconds
      )
      ok.status.code shouldBe 200
      ok.header("content-type") shouldBe Some("text/plain")
      Await.result(ok.body.get.runToBytes(), 10.seconds).utf8String shouldBe "hello outside"

      val err =
        Await.result(
          engine.execStreamRichCall(site, endPoint = "error", method = "GET").toFuture,
          10.seconds
        )
      err.status.code shouldBe 503
      err.status.message shouldBe "overloaded"
      err.body shouldBe None
      err.header("retry-after") shouldBe Some("5")

      val disc = Await.result(
        engine.execStreamRichCall(site, endPoint = "discardable", method = "GET").toFuture,
        10.seconds
      )
      disc.discard()
      val deadline = System.currentTimeMillis() + 5000
      while (!engine.bodyCancelled.get() && System.currentTimeMillis() < deadline)
        Thread.sleep(10)
      engine.bodyCancelled.get() shouldBe true

      val recovering = site.copy(recoverErrors = Some(_ => { case _: ConnectException =>
        SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
      }))
      val rec = Await.result(
        engine.execStreamRichCall(recovering, endPoint = "refused", method = "GET").toFuture,
        10.seconds
      )
      rec.status.code shouldBe 599
      rec.status.message shouldBe "recovered"
      rec.body shouldBe None
    }
  }
}
