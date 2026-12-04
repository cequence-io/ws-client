package io.cequence.wsclient.service.ws

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.ByteBuffer
import javax.net.ssl.{KeyManager, SSLContext, TrustManager}

class TlsPreflightSpec extends AnyWordSpec with Matchers {

  private val X25519 = 0x001d
  private val Hybrid = 0x11ec // X25519MLKEM768

  private val version = Runtime.version()

  // the JDKs that offer the hybrid first by default (a later backport may add more - so only
  // ever checked one way)
  private val defaultHasHybrid =
    version.feature() >= 27 || (version.feature() == 25 && version.update() >= 5)

  private def context() = {
    val context = SSLContext.getInstance("TLS")
    context.init(Array.empty[KeyManager], Array.empty[TrustManager], null)
    context
  }

  private def clientHello(): ByteBuffer = {
    val engine = context().createSSLEngine("spec.invalid", 443)
    engine.setUseClientMode(true)
    val record = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
    engine.wrap(ByteBuffer.allocate(0), record)
    record.flip()
    record
  }

  "TlsPreflight.supportedGroups" should {

    "read the key exchange groups of this JDK's ClientHello" in {
      val groups = TlsPreflight.supportedGroups(clientHello())
      groups should contain(X25519)
      if (defaultHasHybrid) groups.headOption shouldBe Some(Hybrid)
    }

    "leave the record readable for others" in {
      val record = clientHello()
      val position = record.position()
      TlsPreflight.supportedGroups(record)
      record.position() shouldBe position
    }

    "give nothing for what is not a whole ClientHello" in {
      TlsPreflight.supportedGroups(ByteBuffer.allocate(0)) shouldBe empty
      TlsPreflight.supportedGroups(ByteBuffer.wrap(Array[Byte](22, 3, 1))) shouldBe empty
      val hello = clientHello()
      TlsPreflight.supportedGroups(
        ByteBuffer.wrap(hello.array(), 0, 60) // cut off before the extensions
      ) shouldBe empty
      TlsPreflight.supportedGroups(ByteBuffer.wrap(Array.fill[Byte](200)(23))) shouldBe empty
    }
  }

  "TlsPreflight.knowsHybrid" should {

    "tell whether this Java has the hybrid" in {
      val knows = TlsPreflight.knowsHybrid(context())
      if (version.feature() < 20) knows shouldBe false // no SSLParameters.setNamedGroups
      if (defaultHasHybrid) knows shouldBe true
    }
  }

  "TlsPreflight.noHybridWarning" should {

    val classical = Seq(X25519, 0x0017)

    "warn when jdk.tls.namedGroups leaves out every hybrid on a Java that has one" in {
      val warning = TlsPreflight.noHybridWarning(Some("x25519,secp256r1"), classical, true)
      warning.get should include(
        "jdk.tls.namedGroups=x25519,secp256r1 leaves out every post-quantum hybrid"
      )
      warning.get should include("Add X25519MLKEM768 to the list")
    }

    // SecP256r1MLKEM768 (0x11eb) and SecP384r1MLKEM1024 (0x11ed) are hybrids as well - a list
    // may hold only the ML-KEM-1024 one
    "not warn for a list with another post-quantum hybrid" in {
      def never: Boolean = throw new AssertionError("not to be asked")
      TlsPreflight.noHybridWarning(
        Some("SecP384r1MLKEM1024"),
        Seq(0x11ed),
        never
      ) shouldBe None
      TlsPreflight.noHybridWarning(
        Some("SecP256r1MLKEM768,secp256r1"),
        Seq(0x11eb, 0x0017),
        never
      ) shouldBe None
    }

    "not warn without the setting, with the hybrid offered, or on a Java without it" in {
      def never: Boolean = throw new AssertionError("not to be asked")
      TlsPreflight.noHybridWarning(None, classical, never) shouldBe None
      TlsPreflight.noHybridWarning(
        Some("X25519MLKEM768,x25519"),
        Hybrid +: classical,
        never
      ) shouldBe
        None
      TlsPreflight.noHybridWarning(
        Some("x25519"),
        Nil,
        never
      ) shouldBe None // unread ClientHello
      TlsPreflight.noHybridWarning(Some("x25519"), classical, false) shouldBe None
    }
  }

  "TlsPreflight, in a JVM whose TLS starts," should {

    "fail no request" in {
      for (defaultContext <- Seq(true, false)) {
        TlsPreflight.failureFor("https://localhost", defaultContext) shouldBe None
        TlsPreflight.failureForAnyRequest(
          "http://localhost",
          defaultContext,
          "x"
        ) shouldBe None
      }
    }

    "wrap a LinkageError of another origin, saying what failed" in {
      val failure =
        TlsPreflight.linkageFailure("create the HTTP client", new NoClassDefFoundError("a/B"))
      failure.getMessage should startWith("Cannot create the HTTP client: ")
      failure.getCause shouldBe a[NoClassDefFoundError]
    }
  }

  "TlsPreflight.notOnOtherTls" should {

    // JDK 27's own value
    val jdkDefault =
      "SSLv3, TLSv1, TLSv1.1, DTLSv1.0, RC4, DES, MD5withRSA, DH keySize < 1024, " +
        "EC keySize < 224, 3DES_EDE_CBC, anon, NULL, ECDH, TLS_RSA_*, " +
        "rsa_pkcs1_sha1 usage HandshakeSignature, ecdsa_sha1 usage HandshakeSignature, " +
        "dsa_sha1 usage HandshakeSignature"

    "warn when jdk.tls.disabledAlgorithms disables what another TLS stack still offers" in {
      val warning = TlsPreflight.notOnOtherTls(
        "zio-http",
        "BoringSSL",
        Some(jdkDefault + ", TLS_AES_128_GCM_SHA256, TLSv1.2")
      )
      warning.get should include("zio-http runs TLS on BoringSSL")
      warning.get should include("it still allows TLSv1.2, TLS_AES_128_GCM_SHA256 (")
    }

    // the JDK reads an entry in any letter case, and '*' in a cipher suite entry as a wildcard
    "read an entry as the JDK does: any letter case, a wildcard in a cipher suite" in {
      def ignored(entries: String): String =
        TlsPreflight.notOnOtherTls("zio-http", "BoringSSL", Some(entries)).getOrElse("")

      ignored("tlsv1.2") should include("it still allows TLSv1.2 (")
      ignored("tls_aes_128_gcm_sha256") should endWith(
        "it still allows TLS_AES_128_GCM_SHA256."
      )
      ignored("SSLv3, TLS_AES_128_*") should endWith("it still allows TLS_AES_128_GCM_SHA256.")
      ignored("TLS_AES_*") should endWith(
        "it still allows TLS_AES_128_GCM_SHA256, TLS_AES_256_GCM_SHA384."
      )
      ignored("TLS_*_SHA256") should endWith(
        "it still allows TLS_AES_128_GCM_SHA256, TLS_CHACHA20_POLY1305_SHA256."
      )
      // not a cipher suite entry: the JDK takes no wildcard there
      ignored("TLSv1.*") shouldBe ""
      ignored("*_GCM_SHA256") shouldBe ""
    }

    // Netty's OpenSSL offers the protocols jdk.tls.client.protocols lists, when it is set
    "not name TLS 1.2 when jdk.tls.client.protocols already leaves it out" in {
      def warning(
        disabled: String,
        protocols: Option[String]
      ): Option[String] =
        TlsPreflight.notOnOtherTls("zio-http", "BoringSSL", Some(disabled), protocols)

      warning("TLSv1.2", Some("TLSv1.3")) shouldBe None
      warning("TLSv1.2", Some("TLSv1.3, TLSv1.2")).get should include("still allows TLSv1.2 (")
      warning("TLSv1.2", None).get should include(
        "(-Djdk.tls.client.protocols=TLSv1.3 does rule out TLS 1.2 there)."
      )
      // the hint is about TLS 1.2 only
      val suiteOnly = warning("TLSv1.2, TLS_AES_128_GCM_SHA256", Some("TLSv1.3")).get
      suiteOnly should endWith("it still allows TLS_AES_128_GCM_SHA256.")
    }

    "not warn for the JDK's own value, or without the property" in {
      TlsPreflight.notOnOtherTls("zio-http", "BoringSSL", Some(jdkDefault)) shouldBe None
      TlsPreflight.notOnOtherTls("zio-http", "BoringSSL", None) shouldBe None
    }
  }
}
