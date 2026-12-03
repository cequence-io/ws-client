# Compatibility and upgrading 🧩

[← back to the README](../README.md)

What may and may not share a classpath, which Scala and Java versions each module serves, and
what to check when upgrading. Per-version notes are in the [changelog](../CHANGELOG.md).

## Akka or Pekko - never both

**The Akka and Pekko flavors are mutually exclusive on one classpath.** The Pekko modules are
generated from the Akka ones and deliberately keep the same package and class names (the same
trade-off Play made between 2.9 and 3.0), so downstream code compiles unchanged against either
flavor - switch by swapping the artifact and your `Materializer` import.

| Akka flavor | Pekko flavor |
|---|---|
| ws-client-core-akka | ws-client-core-pekko |
| ws-client-play-akka | ws-client-play-pekko |
| ws-client-play-akka-stream | ws-client-play-pekko-stream |
| - | ws-client-pekko-http |

Never depend on both: which classes (implicits such as `asSafeSource` included) actually load
then depends on jar order. `WSClientEngineRegistry` detects such duplicated classes at runtime
and logs a warning naming the conflicting jars; set the config key
`ws-client.strict-classpath = true` (or `-Dws-client.strict-classpath=true`) to fail engine
resolution with an exception instead - recommended for CI.

The flavor-free modules (`ws-client-core`, `ws-client-jdk`, `ws-client-sttp`,
`ws-client-zio-http`, `ws-client-fs2`, `ws-client-zio`, `json-repair`) combine with either.

## The Akka flavor is kept for historical reasons

The Akka modules stay on **Akka 2.6** (2.6.20; 2.6.21 where Play WS 2.2.18 brings it), the last
Akka line under the **Apache License 2.0** - 2.6.21 is its final release, so it gets no more
fixes (the reason for the accepted Akka advisories in
[Dependencies and vulnerabilities](dependencies.md)). Later releases were
published under the **Business Source License 1.1** ([announced September
2022](https://akka.io/blog/why-we-are-changing-the-license-for-akka); Akka 2.7.0 and Akka HTTP
10.4.0 were the first): source-available, free for development and other non-production use,
but **production use needs a commercial license** - the additional use grant
covers only Play Framework's own use of Akka. Each release turns into Apache 2.0 three years
after it was published (its *Change Date*, [license FAQ](https://akka.io/bsl-license-faq)), so
the oldest BSL releases are Apache-licensed by now - but they get no fixes, and every release
that does is under the BSL. ws-client does not move to them; the Akka flavor exists for users
who are on it already.

`ws-client-play-akka-stream` also brings Akka HTTP 10.5.3 (10.2.10 was the last one published
under Apache 2.0). It was published under the BSL, and its license file names the Change Date
2026-10-16 - after that date the Apache License 2.0 applies to that version. Check the license
of exactly the versions you resolve.

For a new project, or to leave Akka:

- **The Pekko flavor** - `ws-client-play-pekko-stream` (SSE streaming), `ws-client-play-pekko`
  or `ws-client-pekko-http`, the three engines discovery prefers. [Apache
  Pekko](https://pekko.apache.org) is the Apache Software Foundation's Apache-2.0 fork of
  Akka 2.6 and Akka HTTP 10.2. ws-client's own classes keep their names in both flavors: swap
  the artifact, and your code's `akka.*` imports become `org.apache.pekko.*` (`Materializer`,
  `Source`, `ActorSystem`, `ByteString`, ...). Scala 2.13 and 3.3+.
- **An engine that needs neither** - `ws-client-jdk` (the JDK's `HttpClient`),
  `ws-client-zio-http` or `ws-client-sttp` (the only options on Scala 2.12, which has no Pekko
  flavor). Streams come as the backend-neutral `AsyncStream` or a `Flow.Publisher`.

## One version for all ws-client artifacts

Use one version for all ws-client artifacts on a classpath: the interop and engine modules call
core internals, so e.g. `ws-client-fs2` 1.2.0 next to `ws-client-core` 1.1.5 is not supported.

## Artifacts renamed in 1.0.0

**Upgrading from ≤ 0.8.1:** the Akka-based Play modules were renamed for symmetry with the
Pekko flavor - `ws-client-play` → `ws-client-play-akka` and `ws-client-play-stream` →
`ws-client-play-akka-stream`. The old and new artifacts contain the same packages and classes
but have different artifact ids, so dependency resolution will **not** evict the old ones - with
both on the classpath, which classes win depends on jar order, and engine discovery may not find
the `play-akka` / `play-akka-stream` providers. Make sure no transitive dependency still pulls
the old artifacts, or exclude them explicitly:

```scala
libraryDependencies += ("your" %% "dependency" % "x.y.z")
  .excludeAll(
    ExclusionRule("io.cequence", s"ws-client-play_${scalaBinaryVersion.value}"),
    ExclusionRule("io.cequence", s"ws-client-play-stream_${scalaBinaryVersion.value}")
  )
```

The `ws-client.strict-classpath` check above covers this case too.

## Logging

The library logs through the SLF4J API only and ships no logging backend - bring your own (e.g.
logback). Keep `play.shaded.ahc.org.asynchttpclient.netty.handler` at `INFO` or above: at
`DEBUG` Play's shaded AsyncHttpClient logs complete request headers, including `Authorization`.

## Scala versions

| Modules | Scala |
|---|---|
| ws-client-core, ws-client-core-akka, ws-client-play-akka, ws-client-play-akka-stream, ws-client-jdk, json-repair | 2.12, 2.13, 3 |
| ws-client-core-pekko, ws-client-play-pekko, ws-client-play-pekko-stream, ws-client-pekko-http | 2.13, 3 (3.3+) |
| ws-client-fs2, ws-client-zio | 2.12, 2.13, 3 (3.3+) |
| ws-client-zio-http | 2.12, 2.13, 3 (3.3+, since 1.3.0) |
| ws-client-sttp | 2.12, 2.13 |

The Scala 3 artifacts of the core, Akka, `jdk` and `json-repair` modules are compiled with Scala
3.2, so they serve Scala 3.2 and 3.3+ projects alike; the Pekko, `fs2` and `zio` modules - whose
own dependencies need it - build theirs with Scala 3.3 LTS, as does `zio-http` (since 1.3.0).

## Java versions

Every module needs **Java 11+** (no Java 8): ws-client's own classes target Java 11 (a release
check fails on any newer class file), and so do the dependencies' - with one exception the
engines never load (below). CI runs the tests on Java 17 and, since 1.3.1, on the newest JDK
(27); the Scala 2.13 suite was also run on Java 11 for 1.3.1. Post-quantum TLS needs Java 25.0.5+ or 27+
([below](#post-quantum-tls)).

- `ws-client-jdk` - and `ws-client-sttp` on its default backend - run on `java.net.http`, which
  needs JDK 11+.
- `ws-client-zio-http` runs on Java 11, but on Scala 2.13 and 3 its dependency tree holds
  `zio-json` 1.0.0 (via zio-http's `zio-schema-json`), compiled for Java 17: the engine never
  loads it, your own code using zio-json or zio-http's schema codecs needs Java 17.
- `ws-client-play-akka` / `ws-client-play-akka-stream` need Java 11+: on Scala 2.13 since
  1.2.0 (Play WS 2.2.18), on Scala 2.12 and Scala 3 since 1.3.0 - they now use Play WS
  2.2.18's bundled AsyncHttpClient and Netty (whose class files need Java 11) in place of the
  old ones their own Play WS versions ship.
- On the Play engines, TLS 1.3 needs JDK 11+.
- The `log` service adapter (`LogServiceAdapter`) needs Java 11+. 1.2.0 needed Java 17 for it
  by mistake (`UnsupportedClassVersionError` on Java 11) - use 1.2.1.

## Post-quantum TLS

ws-client has no TLS stack of its own: every engine (the Play engines' shaded AsyncHttpClient
and zio-http on Netty, pekko-http, `java.net.http` for jdk / sttp) uses the JDK's TLS, and none
sets the key exchange groups. So the JDK decides (one exception: with netty-tcnative on the
classpath, Netty and so `zio-http` run TLS on OpenSSL / BoringSSL instead - then the JDK's
settings below do not apply to `zio-http`):

- **JDK 27+** - and **JDK 25 from 25.0.5** (October 2026; the JEP 527 backport in OpenJDK
  25u, so every vendor's build) - offer the post-quantum hybrid key exchange **`X25519MLKEM768`** (ML-KEM-768 with
  X25519, [JEP 527](https://openjdk.org/jeps/527)) first, by default, on TLS 1.3 - and every
  engine negotiates it with a server that supports it (tested for each engine since 1.3.1,
  against a server that accepts nothing else). That protects recorded traffic against later
  decryption by a quantum computer. A server without it gets a classical group from the same
  list - nothing fails.
- **Older JDKs** offer only classical groups (X25519, P-256, ...). The backport is fixed for
  JDK 21.0.14 (OpenJDK and Oracle; due January 2027 - whether it is on by default there, its
  release notes will tell) and for Oracle JDK 17.0.22; OpenJDK 17 and JDK 11 have none so far.
- Setting **`jdk.tls.namedGroups`** replaces the JDK's list: keep `X25519MLKEM768` in it, first.
  `-Djdk.tls.namedGroups=X25519MLKEM768` alone makes the hybrid mandatory: a server without it
  then fails the handshake (on `zio-http` a `CequenceWSException` saying the connection closed
  before a response, likely a failed TLS handshake - zio-http does not pass on the TLS
  exception itself; `-Djavax.net.debug=ssl:handshake` shows it).
- **TLS 1.2** has no hybrid. Where every server you call speaks TLS 1.3,
  `-Djdk.tls.client.protocols=TLSv1.3` rules out a fallback to it.

**No fallback (strict).** What each JVM-wide setting does on the eight engines, checked on JDK 27
against servers offering only a classical group, only TLS 1.2, or only AES-128 (since 1.3.1):

| Setting | jdk, sttp, pekko-http | zio-http, the four Play engines |
|---|---|---|
| `-Djdk.tls.namedGroups=X25519MLKEM768,SecP256r1MLKEM768,SecP384r1MLKEM1024` | refuses a classical key exchange (and so TLS 1.2) | the same |
| `-Djdk.tls.client.protocols=TLSv1.3` | refuses TLS 1.2 | the same |
| `-Djdk.tls.client.cipherSuites=TLS_AES_256_GCM_SHA384,TLS_CHACHA20_POLY1305_SHA256` | refuses AES-128 | **ignored** - Netty sets its own list (AES-128 first) |
| `TLSv1.2` / `TLS_AES_128_GCM_SHA256` added to the security property `jdk.tls.disabledAlgorithms` | refuses TLS 1.2 / AES-128 | the same |

So the strict set is the first two, plus - for AES-256 only - `TLS_AES_128_GCM_SHA256` in
`jdk.tls.disabledAlgorithms`, through a file passed with `-Djava.security.properties=...` (it
replaces the property: copy the JDK's value from `conf/security/java.security` and add to it;
example in the [README](../README.md#post-quantum-tls-)). Against real APIs the strict set
kept OpenAI, Anthropic, Gemini and Bedrock's `bedrock-mantle` endpoint working and refused
Bedrock's runtime endpoint, which had no hybrid (2026-12-03). The JDK reads all of these once,
at start.

**Only on a JDK with the hybrid (25.0.5+, 27+).** On JDK 11, 17 or 21 the hybrid-only
`jdk.tls.namedGroups` names no group the JDK knows: TLS cannot start, and every TLS connection
of the JVM fails - `ExceptionInInitializerError` (`IllegalArgumentException: System property
jdk.tls.namedGroups(...) contains no supported named groups`) at the first use, then
`NoClassDefFoundError: Could not initialize class sun.security.ssl...SupportedGroups`. Since
1.3.1 the engines check once per JVM (a TLS ClientHello built in memory) and fail an https
request, call or stream at once with a `CequenceWSException` - "TLS cannot start in this JVM",
the JDK's reason and the TLS settings set - without connecting. On JDK 21 creating a TLS engine
already fails, and most HTTP libraries create one for any client or connection: there `jdk`,
`pekko-http` and the Play engines fail http requests the same way, and `sttp` fails at engine
creation; `zio-http` still serves http (on JDK 11 / 17 every engine does). CI runs every engine in a
JVM whose TLS cannot start, on JDK 11, 17, 21, 25 and 27. Up to 1.3.0 the engines reported
it badly: `pekko-http` let the error reach Pekko, whose `jvm-exit-on-fatal-error` stopped the
JVM; on JDK 21 a request on `jdk` and the Play stream engines could never complete; `jdk` on
JDK 11 / 17 reported the remote host closing the connection, before any byte was sent;
`zio-http` an empty `ClosedChannelException`.

Support is a property of each server, not of a host name: one name can lead to servers with
different TLS stacks - for instance an API whose IPv4 address negotiated the hybrid while its
IPv6 addresses did not. Which address an engine connects to first differs: `zio-http` tries
IPv6 first (Happy Eyeballs), the other engines take the JDK's order, IPv4 first unless
`-Djava.net.preferIPv6Addresses=true`. So two engines can agree on different groups with the
same host.

The setting covers the JDK's TLS only: another library in the same JVM with a TLS stack of its
own (e.g. a gRPC client on BoringSSL) follows its own defaults - some read `jdk.tls.namedGroups`.

Server certificates (RSA / ECDSA today) are checked against the JVM's trust store - moving
them to post-quantum signatures is up to the servers and their CAs.

## Binary compatibility

Releases are checked against the previous one with MiMa. The one known exception in 1.2.0:
`TransportSettings` gained a field - code compiled against 1.1.x keeps working (construction,
`copy`, accessors and pattern matches), except, on Scala 2, an explicit call of its synthetic
`unapply`, whose result is now a three-element tuple.
