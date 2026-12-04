package io.cequence.wsclient.service.ws

import com.typesafe.scalalogging.Logger
import io.cequence.wsclient.domain.CequenceWSException
import org.slf4j.LoggerFactory

import java.nio.ByteBuffer
import java.security.Security
import java.util.regex.Pattern
import javax.net.ssl.{KeyManager, SSLContext, SSLEngine, SSLParameters, TrustManager}
import scala.util.control.NonFatal

/**
 * Whether TLS can start in this JVM at all. A JVM-wide TLS setting can stop it altogether -
 * `jdk.tls.namedGroups` naming no key exchange group this Java knows: the post-quantum
 * hybrid-only setting on Java 11 / 17 / 21, or a misspelled list on any Java. The JDK then
 * fails every handshake with an `ExceptionInInitializerError`, later a `NoClassDefFoundError`:
 * errors that Scala's `NonFatal` and Pekko treat as fatal (a promise never completed, a
 * callback thread killed; Pekko's `jvm-exit-on-fatal-error` stops the JVM), or that an HTTP
 * library reports as a closed connection. The engines check before an https request and fail
 * it with a [[CequenceWSException]] naming the cause. Only such an error counts: an exception
 * building the check's ClientHello is left to the requests' own handshakes.
 *
 * The check runs on a TLS context of its own, from the JVM's first TLS provider - what Netty
 * connects with (zio-http, the Play engines). java.net.http and pekko-http connect with the
 * JVM's default context, which an application may have replaced by another provider's
 * (`SSLContext.setDefault`): the failure does not concern that one, so those engines pass
 * `defaultContext = true`. An engine whose TLS is not the JDK's does not check at all
 * (zio-http on OpenSSL, sttp on a backend of the caller's).
 *
 * Where TLS starts, the check also warns once when `jdk.tls.namedGroups` leaves out every
 * post-quantum hybrid on a Java that has one - the key exchange then stays classical,
 * silently.
 */
private[wsclient] object TlsPreflight {

  private val logger = Logger(LoggerFactory.getLogger(getClass))

  // why TLS cannot start, and whether it failed creating a TLS engine already (Java 21 and
  // newer read the key exchange groups there; 11 / 17 only for the handshake)
  private final case class Failure(
    cause: Throwable,
    creatingEngine: Boolean
  )

  // once per JVM: the JDK reads its TLS settings once, and a failed class initialization stays
  // failed - the answer cannot change
  private lazy val failure: Option[Failure] = {
    var engineCreated = false
    var working: Option[(SSLContext, ByteBuffer)] = None
    val failed =
      try {
        // a context of its own, without key or trust managers: no key store or trust store is
        // read, and the JVM-wide default context stays untouched
        val context = SSLContext.getInstance("TLS")
        context.init(Array.empty[KeyManager], Array.empty[TrustManager], null)
        val engine = newEngine(context)
        engineCreated = true
        // the first handshake message (ClientHello), into memory - building it reads the JVM's
        // TLS settings (protocols, cipher suites, key exchange groups)
        working = Some((context, clientHello(engine)))
        None
      } catch {
        // the JVM-wide failure: a TLS class whose initialization failed
        case e: LinkageError => Some(Failure(e, !engineCreated))
        // an exception is not that - e.g. no protocol enabled, or a provider particular about
        // this throwaway context: a request's own handshake reports what applies to it
        case NonFatal(_) => None
      }
    working.foreach { case (context, hello) =>
      noHybridWarning(
        sys.props.get("jdk.tls.namedGroups"),
        supportedGroups(hello),
        knowsHybrid(context)
      ).foreach(message => logger.warn(message))
    }
    failed
  }

  // whether the JVM's default TLS context comes from the provider the check ran on. Asked only
  // once TLS failed (reading the default context initializes it - as the engines' HTTP clients
  // then do anyway); unknown counts as the same
  private lazy val defaultContextChecked: Boolean =
    try
      SSLContext.getDefault.getProvider.getName ==
        SSLContext.getInstance("TLS").getProvider.getName
    catch {
      case NonFatal(_) | _: LinkageError => true
    }

  // the failure as it concerns an engine: one on the JVM's default context only when that
  // context is the checked provider's
  private def failureOn(defaultContext: Boolean): Option[Failure] =
    failure.filter(_ => !defaultContext || defaultContextChecked)

  private def newEngine(context: SSLContext): SSLEngine = {
    val engine = context.createSSLEngine("tls-preflight.invalid", 443)
    engine.setUseClientMode(true)
    engine
  }

  // the engine's ClientHello record, ready to read
  private def clientHello(engine: SSLEngine): ByteBuffer = {
    val record = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
    engine.wrap(ByteBuffer.allocate(0), record)
    engine.closeOutbound()
    record.flip()
    record
  }

  // the post-quantum hybrid key exchange the JDK offers by default (ML-KEM-768 with X25519), as
  // TLS numbers it - and all three the JDK has: SecP256r1MLKEM768, it, SecP384r1MLKEM1024
  private val X25519MLKEM768 = 0x11ec
  private val Hybrids = Set(0x11eb, X25519MLKEM768, 0x11ed)

  // whether this Java has the hybrid: a ClientHello limited to it offers it. Limiting an
  // engine's groups (SSLParameters.setNamedGroups) needs Java 20+ - older ones have no hybrid
  private[ws] def knowsHybrid(context: SSLContext): Boolean =
    try {
      val engine = newEngine(context)
      val parameters = engine.getSSLParameters
      classOf[SSLParameters]
        .getMethod("setNamedGroups", classOf[Array[String]])
        .invoke(parameters, Array[AnyRef](Array("X25519MLKEM768")): _*)
      engine.setSSLParameters(parameters)
      supportedGroups(clientHello(engine)).contains(X25519MLKEM768)
    } catch {
      case NonFatal(_) => false
    }

  /**
   * The warning when `jdk.tls.namedGroups` is set, a ClientHello offers no post-quantum hybrid
   * (any of the three counts - a list may prefer the ML-KEM-1024 one), and this Java has one -
   * the setting predates the hybrids, or misspells one next to a classical group (the JDK
   * skips an unknown name without a word).
   */
  private[ws] def noHybridWarning(
    namedGroups: Option[String],
    offered: Seq[Int],
    javaHasHybrid: => Boolean
  ): Option[String] =
    namedGroups.filter(_ => offered.nonEmpty && !offered.exists(Hybrids)).collect {
      case setting if javaHasHybrid =>
        s"jdk.tls.namedGroups=$setting leaves out every post-quantum hybrid key exchange this " +
          s"Java ($javaVersion) has: connections on the JDK's TLS use a classical key " +
          "exchange. Add X25519MLKEM768 to the list, first, spelled so."
    }

  /**
   * The key exchange groups a ClientHello record offers (its `supported_groups` extension, RFC
   * 8446 4.2.7), as TLS numbers them - empty when the record cannot be read.
   */
  private[ws] def supportedGroups(record: ByteBuffer): Seq[Int] =
    try {
      val in = record.duplicate()
      def u8(): Int = in.get() & 0xff
      def u16(): Int = in.getShort() & 0xffff
      def skip(count: Int): Unit = { in.position(in.position() + count); () }

      if (u8() != 22) Nil // not a handshake record
      else {
        skip(4) // record version and length
        if (u8() != 1) Nil // not a ClientHello
        else {
          skip(3 + 2 + 32) // length, legacy version, random
          skip(u8()) // session id
          skip(u16()) // cipher suites
          skip(u8()) // compression methods
          val extensionsEnd = in.position() + u16()
          var groups: Seq[Int] = Nil
          while (groups.isEmpty && in.position() + 4 <= extensionsEnd) {
            val extension = u16()
            val length = u16()
            if (extension == 10) groups = Vector.fill(u16() / 2)(u16())
            else skip(length)
          }
          groups
        }
      }
    } catch {
      case NonFatal(_) => Nil
    }

  // entries of the security property jdk.tls.disabledAlgorithms that a TLS stack other than
  // the JDK's still offers - none of them in the JDK's own value: the AES-256-only setup
  private val Tls12 = "TLSv1.2"
  private val NotOnOtherTls =
    Seq(
      Tls12,
      "TLS_AES_128_GCM_SHA256",
      "TLS_AES_256_GCM_SHA384",
      "TLS_CHACHA20_POLY1305_SHA256"
    )

  // whether an entry of jdk.tls.disabledAlgorithms disables the protocol or cipher suite
  // `name`, read as the JDK reads it: any letter case, and '*' as a wildcard in a cipher suite
  // entry (one starting with "TLS_" - the JDK's own value has TLS_RSA_*)
  private def disables(
    entry: String,
    name: String
  ): Boolean =
    if (entry.contains("*"))
      entry.startsWith("TLS_") &&
      name.matches(entry.split("\\*", -1).map(Pattern.quote).mkString(".*"))
    else entry.equalsIgnoreCase(name)

  /**
   * The warning for an engine running TLS on a stack other than the JDK's (`provider`, e.g.
   * BoringSSL through Netty), when `jdk.tls.disabledAlgorithms` disables TLS 1.2 or a TLS 1.3
   * cipher suite: that stack does not read the property. Netty's OpenSSL does read
   * `jdk.tls.namedGroups` and `jdk.tls.client.protocols` - so TLS 1.2 is not named when the
   * latter already leaves it out.
   */
  def notOnOtherTls(
    library: String,
    provider: String,
    disabledAlgorithms: Option[String] = Option(
      Security.getProperty("jdk.tls.disabledAlgorithms")
    ),
    clientProtocols: Option[String] = sys.props.get("jdk.tls.client.protocols")
  ): Option[String] = {
    val entries =
      disabledAlgorithms.toSeq.flatMap(_.split(',')).map(_.trim.takeWhile(!_.isWhitespace))
    // Netty offers the protocols jdk.tls.client.protocols lists, when it is set
    val offered = clientProtocols.map(_.split(',').map(_.trim).filter(_.nonEmpty).toSeq)
    val tls12Offered =
      offered.forall(protocols => protocols.isEmpty || protocols.contains(Tls12))
    val ignored = NotOnOtherTls.filter(name =>
      entries.exists(disables(_, name)) && (name != Tls12 || tls12Offered)
    )
    if (ignored.isEmpty) None
    else
      Some(
        s"$library runs TLS on $provider (netty-tcnative is on the classpath), not on the " +
          "JDK's: the security property jdk.tls.disabledAlgorithms does not apply to it, so " +
          s"it still allows ${ignored.mkString(", ")}" +
          (if (ignored.contains(Tls12))
             " (-Djdk.tls.client.protocols=TLSv1.3 does rule out TLS 1.2 there)."
           else ".")
      )
  }

  private val tlsSettings = Seq(
    "jdk.tls.namedGroups",
    "jdk.tls.client.protocols",
    "jdk.tls.client.cipherSuites",
    "java.security.properties"
  )

  private def javaVersion: String = sys.props.getOrElse("java.version", "?")

  private def isHttps(url: String): Boolean = url.regionMatches(true, 0, "https:", 0, 6)

  /**
   * The failure of a request to `url` when it is an https URL and TLS cannot start in this
   * JVM. `defaultContext`: the engine connects with the JVM's default TLS context
   * (java.net.http, pekko-http), not one of its own from the first TLS provider (Netty).
   */
  def failureFor(
    url: String,
    defaultContext: Boolean
  ): Option[CequenceWSException] =
    if (isHttps(url)) failureOn(defaultContext).map(f => exception(f.cause)) else None

  /**
   * As [[failureFor]], for an HTTP library that needs TLS for an http request too: any request
   * fails where TLS cannot even create an engine (Java 21+). `why` says what the library needs
   * it for - pekko-http creates a TLS engine for every connection (on a dispatcher thread, so
   * the JDK's error would reach Pekko), Play WS's HTTP client sets TLS up when it is created
   * (and every failed creation leaves a timer thread behind).
   */
  def failureForAnyRequest(
    url: String,
    defaultContext: Boolean,
    why: String
  ): Option[CequenceWSException] =
    failureOn(defaultContext) match {
      case Some(f) if f.creatingEngine && !isHttps(url) =>
        Some(exception(f.cause, s"and $why, so no request can be made"))
      case _ => failureFor(url, defaultContext)
    }

  /** Throws [[failureFor]]'s exception, if any. */
  def check(
    url: String,
    defaultContext: Boolean
  ): Unit = failureFor(url, defaultContext).foreach(e => throw e)

  /**
   * For a `LinkageError` thrown while creating an HTTP client or sending a request (either may
   * initialize TLS - java.net.http's `HttpClient` does on creation on Java 21+): the TLS
   * explanation when TLS cannot start, else the error wrapped - either way an exception the
   * caller's future or stream fails with, not a fatal error that would escape it. Where TLS
   * cannot even create an engine (Java 21+) the text says that http fails too: `doing` (e.g.
   * "create the HTTP client") is what failed then, whatever the request.
   */
  def linkageFailure(
    doing: String,
    e: LinkageError
  ): CequenceWSException =
    failure match {
      case Some(f) if f.creatingEngine =>
        exception(
          f.cause,
          s"so the engine could not $doing and no request can be made, http included"
        )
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
        s" - e.g. jdk.tls.namedGroups naming no group this Java ($javaVersion) knows: a " +
        "misspelled name, a separator other than a comma, or only post-quantum groups on a " +
        "Java without them (X25519MLKEM768 is in Java 27+ and 25.0.5+; for older versions " +
        "see \"Post-quantum TLS\" in the ws-client README).",
      cause
    )
  }
}
