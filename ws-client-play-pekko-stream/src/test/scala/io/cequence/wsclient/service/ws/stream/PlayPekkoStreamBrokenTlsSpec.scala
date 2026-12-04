package io.cequence.wsclient.service.ws.stream

import io.cequence.wsclient.testkit.BrokenTlsContract
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

// the build runs this spec in a JVM of its own, whose TLS cannot start (brokenTlsJvm) - in
// any other JVM it fails, saying so
class PlayPekkoStreamBrokenTlsSpec extends AnyWordSpec with Matchers {

  "The play-pekko-stream engine, in a JVM whose TLS cannot start," should {
    "fail https requests at once, naming the cause - never hang or stop the JVM" in {
      BrokenTlsContract.problems("play-pekko-stream") shouldBe empty
    }
  }
}
