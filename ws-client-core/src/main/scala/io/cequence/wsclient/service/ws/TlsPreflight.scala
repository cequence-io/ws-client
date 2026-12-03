package io.cequence.wsclient.service.ws

import io.cequence.wsclient.domain.CequenceWSException

import java.nio.ByteBuffer
import javax.net.ssl.{KeyManager, SSLContext, TrustManager}
import scala.util.control.NonFatal

/**
 * Whether TLS can start in this JVM at all. A JVM-wide TLS setting can stop it altogether -
 * e.g. `jdk.tls.namedGroups` naming only key exchange groups this Java lacks (the post-quantum
 * hybrid-only setting on Java 11 / 17 / 21): the JDK then fails every handshake with an
 * `ExceptionInInitializerError`, later a `NoClassDefFoundError` - errors that Scala's
 * `NonFatal` and Pekko treat as fatal (a promise never completed, a callback thread killed;
 * Pekko's `jvm-exit-on-fatal-error` stops the JVM), or that an HTTP library reports as a
 * closed connection. The engines check before an https request and fail it with a
 * [[CequenceWSException]] naming the cause. Only such an error counts: an exception building
 * the check's ClientHello is left to the requests' own handshakes. An engine whose TLS is not
 * the JDK's (zio-http on OpenSSL) does not check.
 */
private[wsclient] object TlsPreflight {

  // why TLS cannot start, and whether it failed creating a TLS engine already (Java 21 reads the
  // key exchange groups there; 11 / 17 only for the handshake)
  private final case class Failure(
    cause: Throwable,
    creatingEngine: Boolean
  )

  // once per JVM: the JDK reads its TLS settings once, and a failed class initialization stays
  // failed - the answer cannot change
  private lazy val failure: Option[Failure] = {
    var engineCreated = false
    try {
      // a context of its own, without key or trust managers: no key store or trust store is
      // read, and the JVM-wide default context stays untouched
      val context = SSLContext.getInstance("TLS")
      context.init(Array.empty[KeyManager], Array.empty[TrustManager], null)
      val engine = context.createSSLEngine("tls-preflight.invalid", 443)
      engineCreated = true
      engine.setUseClientMode(true)
      // the first handshake message (ClientHello), into memory - building it reads the JVM's
      // TLS settings (protocols, cipher suites, key exchange groups)
      engine.wrap(
        ByteBuffer.allocate(0),
        ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      )
      engine.closeOutbound()
      None
    } catch {
      // the JVM-wide failure: a TLS class whose initialization failed
      case e: LinkageError => Some(Failure(e, !engineCreated))
      // an exception is not that - e.g. no protocol enabled, or a provider particular about this
      // throwaway context: a request's own handshake reports what applies to it
      case NonFatal(_) => None
    }
  }

  private val tlsSettings = Seq(
    "jdk.tls.namedGroups",
    "jdk.tls.client.protocols",
    "jdk.tls.client.cipherSuites",
    "java.security.properties"
  )

  private def isHttps(url: String): Boolean = url.regionMatches(true, 0, "https:", 0, 6)

  /**
   * The failure of a request to `url` when it is an https URL and TLS cannot start in this
   * JVM.
   */
  def failureFor(url: String): Option[CequenceWSException] =
    if (isHttps(url)) failure.map(f => exception(f.cause)) else None

  /**
   * As [[failureFor]], for an HTTP library that creates a TLS engine for every connection,
   * http included (pekko-http: on a dispatcher thread, so the JDK's error would reach Pekko):
   * any request fails when TLS cannot start even that far in this JVM.
   */
  def failureForEveryConnection(
    url: String,
    library: String
  ): Option[CequenceWSException] =
    failure match {
      case Some(f) if f.creatingEngine && !isHttps(url) =>
        Some(
          exception(
            f.cause,
            s"and $library sets up TLS for every connection, so no request can be made"
          )
        )
      case _ => failureFor(url)
    }

  /** Throws [[failureFor]]'s exception, if any. */
  def check(url: String): Unit = failureFor(url).foreach(e => throw e)

  /**
   * For a `LinkageError` thrown while creating an HTTP client or sending a request (either may
   * initialize TLS - java.net.http's `HttpClient` does on creation on Java 21): the TLS
   * explanation when TLS cannot start, else the error wrapped - either way an exception the
   * caller's future or stream fails with, not a fatal error that would escape it.
   */
  def linkageFailure(
    doing: String,
    e: LinkageError
  ): CequenceWSException =
    failure match {
      case Some(f) => exception(f.cause)
      case None => new CequenceWSException(s"Cannot $doing: ${ThrowableUtil.describe(e)}.", e)
    }

  // a class whose initialization failed before fails with a NoClassDefFoundError, caused by a
  // record of the first failure: "Exception <class>: <message> [in thread "<name>"]"
  private val FirstFailure = """(?s)Exception [\w.$]+: (.*) \[in thread ".*"\]""".r

  private def exception(
    cause: Throwable,
    consequence: String = "so no https request can be made"
  ): CequenceWSException = {
    // the deepest message: the JDK's IllegalArgumentException names the setting and its value
    // ("System property jdk.tls.namedGroups(...) contains no supported named groups")
    val reason = ThrowableUtil
      .causeChain(cause)
      .map(_.getMessage)
      .filter(message => message != null && message.trim.nonEmpty)
      .toSeq
      .lastOption
      .map {
        case FirstFailure(message) => message
        case message               => message
      }
      .getOrElse(ThrowableUtil.describe(cause))
    val set = tlsSettings.flatMap(key => sys.props.get(key).map(value => s"$key=$value"))
    new CequenceWSException(
      s"TLS cannot start in this JVM, $consequence: $reason. A JVM-wide TLS " +
        "setting is the likely cause" + (if (set.isEmpty) ""
                                         else set.mkString(" (", ", ", ")")) +
        " - e.g. jdk.tls.namedGroups naming only key exchange groups this Java lacks (the " +
        "post-quantum X25519MLKEM768 needs Java 25.0.5+ or 27+).",
      cause
    )
  }
}
