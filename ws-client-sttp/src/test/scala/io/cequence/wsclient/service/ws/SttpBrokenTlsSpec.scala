package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain.SiteBinding
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.testkit.BrokenTlsContract
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.capabilities.Effect
import sttp.client4.{Backend, GenericRequest, Response}
import sttp.client4.testing.BackendStub
import sttp.monad.MonadError

import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

// the build runs this spec in a JVM of its own, whose TLS cannot start (brokenTlsJvm) - in
// any other JVM it fails, saying so
class SttpBrokenTlsSpec extends AnyWordSpec with Matchers {

  "The sttp engine, in a JVM whose TLS cannot start," should {
    "fail https requests at once, naming the cause - never hang or stop the JVM" in {
      BrokenTlsContract.problems("sttp") shouldBe empty
    }

    // a backend of the caller's brings its own HTTP client and TLS (Netty on OpenSSL, OkHttp on
    // Conscrypt, a stub): the JDK's TLS is not its concern - up to 1.3.0 such a request was
    // simply sent
    "hand an https request to a backend of the caller's all the same" in {
      assert(BrokenTlsContract.tlsCannotStart, BrokenTlsContract.runSeparately)
      implicit val ec: ExecutionContext = ExecutionContext.global

      val sent = new AtomicInteger
      val stub = BackendStub.asynchronousFuture.whenAnyRequest
        .thenRespondAdjust(new ByteArrayInputStream("ok".getBytes("UTF-8")))
      val backend: Backend[Future] = new Backend[Future] {
        override def send[T](request: GenericRequest[T, Any with Effect[Future]])
          : Future[Response[T]] = {
          sent.incrementAndGet()
          stub.send(request)
        }
        override def close(): Future[Unit] = stub.close()
        override def monad: MonadError[Future] = stub.monad
      }

      val engine = SttpWSClientEngine(TransportSettings())(backend, ec)
      try {
        val response =
          Await.result(
            engine.execGETRich(SiteBinding("https://example.invalid"), "x"),
            20.seconds
          )
        response.status.code shouldBe 200
        sent.get shouldBe 1
      } finally engine.close()
    }
  }
}
