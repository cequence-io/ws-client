# WS Client
[![version](https://img.shields.io/badge/version-1.4.0-green.svg)](CHANGELOG.md) [![License](https://img.shields.io/badge/License-MIT-lightgrey.svg)](https://opensource.org/licenses/MIT) [![Vulnerability scan](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml/badge.svg)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![new advisories](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Fnew-advisories.json)](docs/dependencies.md) [![last scan](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Flast-scan.json)](docs/dependencies.md)

A simple and efficient web-service client for Scala: one API to send requests to RESTful services, handle responses and manage errors - on the HTTP backend of your choice.

- **Pluggable HTTP engines** - Play WS (Akka or Pekko), pekko-http, JDK HttpClient, sttp and zio-http - picked up automatically from the classpath.
- **One engine, many sites** - an engine owns the HTTP client and its threads; the target site (base URL, auth, error recovery) rides on each call.
- **Streaming** - SSE / JSON and raw byte streams, as Akka / Pekko `Source`s, a JDK `Flow.Publisher`, or the backend-neutral `AsyncStream`.
- **Same behavior on every engine** - encoding, multipart, timeouts, typed failures, no redirects, no cookie jar.

**🔥 New in 1.2**: `AsyncStream` - one backend-neutral stream type for every engine, with native interop for Akka, Pekko, fs2 and ZIO (an engine's own `Source` comes back as itself, no bridge), binary-safe downloads on every streaming engine, a neutral `AsyncScheduler`, and Scala 3 artifacts for the Pekko modules. See [Streaming](docs/streaming.md) and the [changelog](CHANGELOG.md).

**🔐 Scanned every day**: all dependencies - including the libraries that other jars bundle under their own name, which ordinary scanners do not see - are checked daily against [OSV.dev](https://osv.dev) for known vulnerabilities, for `main` and (from 1.3.0 on) for the latest release. The result is public: see the badges above and [Security](#security-dependencies-and-vulnerability-scan-), with every accepted advisory and its reason in [Dependencies and vulnerabilities](docs/dependencies.md).

As a part of this suite we also provide the [json-repair](./json-repair/README.md) library that can be used to fix common JSON syntax errors, repair malformed JSON objects and arrays.

## Overview 🧭

![WS Client overview: your service calls the one engine contract, an HTTP backend found on the classpath executes the request, streamed responses come back as an AsyncStream](docs/images/overview.svg)

### Backends

Add the module of a backend and ask `WSClientEngineRegistry` for an engine - with several on the classpath, the highest priority wins (or name one).

| Engine id | Module | HTTP client | Scala | Streamed responses |
|---|---|---|---|---|
| `play-pekko-stream` | ws-client-play-pekko-stream | Play WS 3.x on Pekko | 2.13, 3 | yes - Pekko `Source` |
| `play-pekko` | ws-client-play-pekko | Play WS 3.x on Pekko | 2.13, 3 | - |
| `pekko-http` | ws-client-pekko-http | pekko-http | 2.13, 3 | yes - Pekko `Source` |
| `play-akka-stream` | ws-client-play-akka-stream | Play WS 2.x on Akka | 2.12, 2.13, 3 | yes - Akka `Source` |
| `play-akka` | ws-client-play-akka | Play WS 2.x on Akka | 2.12, 2.13, 3 | - |
| `zio-http` | ws-client-zio-http | zio-http + the ZIO runtime | 2.12, 2.13, 3.3+ | yes - `Flow.Publisher`, ZIO `ZStream` |
| `sttp` | ws-client-sttp | sttp client4 (any sttp `Future` backend) | 2.12, 2.13 | - |
| `jdk` | ws-client-jdk | `java.net.http.HttpClient` (JDK 11+) | 2.12, 2.13, 3 | yes - `Flow.Publisher` |

Every streaming engine also returns its streams as an `AsyncStream`. Priorities, capabilities (streamed request bodies, multipart), discovery and lifecycle: [Engines](docs/engines.md).

### Stream abstractions

| Stream type | Module | Where it comes from |
|---|---|---|
| `AsyncStream[A]` - backend-neutral (since 1.2.0) | ws-client-core | every streaming engine (`execJsonAsyncStream`, `execRawAsyncStream`); runs on plain `Future`s and converts to every type below |
| Akka `Source` | ws-client-core-akka | the Akka engines (`execJsonStream`, `execRawStream`); `.toSource` on an `AsyncStream` |
| Pekko `Source` | ws-client-core-pekko | the Pekko engines, same names |
| fs2 `Stream` | ws-client-fs2 | `.toFs2[F]` on an `AsyncStream` |
| ZIO `ZStream` | ws-client-zio | `.toZStream` on an `AsyncStream` (native on `zio-http`) |
| `Flow.Publisher` (JDK) | ws-client-core | every streaming engine (`execJsonStreamPublisher`, `execRawStreamPublisher`); `.toPublisher` |

A stream consumed in its engine's own library is that engine's own stream - nothing is bridged. Semantics, operators and interop: [Streaming](docs/streaming.md).

## Installation 🚀

The currently supported Scala versions are **2.12, 2.13** and **3** for the core and the Akka-based modules, and **2.13** and **3** for the Pekko-based modules (per module: [Compatibility and upgrading](docs/compatibility.md#scala-versions)).

**Java:** every module needs **Java 11** or newer (no Java 8). **Post-quantum encryption** needs **Java 25.0.5+** or **Java 27+**, where it is on by default (one exception: `zio-http` on netty-tcnative) - see [Post-quantum TLS](#post-quantum-tls-).

To install the library, add the following dependency to your *build.sbt*

```
"io.cequence" %% "ws-client-play-akka" % "1.4.0"     // Akka-based (Play WS 2.x)
```

or, for the Pekko flavor:

```
"io.cequence" %% "ws-client-play-pekko" % "1.4.0"    // Pekko-based (Play WS 3.x)
```

or to *pom.xml* (if you use maven)

```
<dependency>
    <groupId>io.cequence</groupId>
    <artifactId>ws-client-play-akka_2.12</artifactId>
    <version>1.4.0</version>
</dependency>
```

If you only need the core abstractions without Akka/Pekko dependencies:

```
"io.cequence" %% "ws-client-core" % "1.4.0"
```

Any other backend goes in the same way, by its module name from the table above - e.g. `ws-client-jdk` for a client without Akka, Pekko or Play WS. Use one version for all ws-client artifacts.

## Quick start 🏁

```scala
import io.cequence.wsclient.domain.{SiteBinding, WsRequestContext}
import io.cequence.wsclient.service.spi.WSClientEngineRegistry

import scala.concurrent.ExecutionContext.Implicits.global

val engine = WSClientEngineRegistry() // the engine found on the classpath

val site = SiteBinding(
  "https://api.example.com/v1",
  WsRequestContext(authHeaders = Seq("Authorization" -> "Bearer <token>"))
)

engine
  .execGETRich(site, "users", params = Seq("limit" -> Some(10)))
  .map(rich => println(rich.response.map(_.json))) // None for a status other than 200 / 201 / 202
  .andThen { case _ => engine.close() } // close an engine when done with it - it owns an HTTP client and its threads
```

A streamed response (SSE / JSON), on any engine that streams (since 1.2.0):

```scala
val streamed = WSClientEngineRegistry.outputStreamed()

streamed
  .execJsonAsyncStream(site, "events", "GET")   // AsyncStream[JsValue] - nothing is sent yet
  .map(json => (json \ "text").asOpt[String].getOrElse(""))
  .filter(_.nonEmpty)
  .runForeach(println)                          // the request is made per run
```

The same engine serves any number of sites - pass another `SiteBinding`. See [Sites and requests](docs/sites-and-requests.md).

## Good to know ⚠️

- **The Akka and Pekko flavors are mutually exclusive on one classpath** - they share package and class names, so code compiles unchanged against either. Set `ws-client.strict-classpath = true` in CI to fail on a mix.
- **The Akka flavor is kept for historical reasons.** It stays on Akka 2.6, the last Apache-2.0 line (2.6.21, no more fixes). Every later Akka release was published under the Business Source License 1.1, which requires a commercial license for production use - and every Akka release that is still maintained is under it - so ws-client does not move to them. New projects should use the Pekko flavor (`ws-client-play-pekko-stream`, `ws-client-play-pekko`, `ws-client-pekko-http` - Apache 2.0, the same ws-client class names) or an engine that needs neither: `ws-client-jdk`, `ws-client-zio-http`, `ws-client-sttp` (the only options on Scala 2.12). Details: [Akka's license and what to use instead](docs/compatibility.md#the-akka-flavor-is-kept-for-historical-reasons).
- **Use one version for all ws-client artifacts.**
- **No logging backend is shipped** (SLF4J API only). Keep `play.shaded.ahc.org.asynchttpclient.netty.handler` at `INFO` or above: at `DEBUG` Play's shaded AsyncHttpClient logs complete request headers, including `Authorization`.
- **Upgrading from ≤ 0.8.1:** `ws-client-play` / `ws-client-play-stream` were renamed to `ws-client-play-akka` / `ws-client-play-akka-stream` - exclude the old artifacts.

Details for each: [Compatibility and upgrading](docs/compatibility.md). What changed in which version, behavior changes included: [CHANGELOG.md](CHANGELOG.md).

## Post-quantum TLS 🔒

**On Java 25.0.5+ and Java 27+ every engine encrypts with a post-quantum key exchange - no ws-client setting needed.** The engines use the JDK's TLS (exceptions: `zio-http` with netty-tcnative on the classpath - see the last bullet below - and an sttp backend of your own with a TLS stack of its own), and JDK 27 - like JDK 25 from 25.0.5 (October 2026), which got it as a backport - offers the hybrid key exchange `X25519MLKEM768` (ML-KEM-768 combined with X25519, [JEP 527](https://openjdk.org/jeps/527)) first, by default; every engine negotiates it with a server that supports it (tested for each engine since 1.3.1). That protects recorded traffic against decryption by a future quantum computer ("harvest now, decrypt later"). On older Java the key exchange is classical (X25519, P-256, ...): Java 21 gets the backport in 21.0.14 (due January 2027 - check its release notes for whether it is on by default), Oracle JDK 17 in 17.0.22, OpenJDK 17 and Java 11 not at all so far.

**If your JVM already sets `jdk.tls.namedGroups`** (some hardened setups do), that list replaces the JDK's: keep `X25519MLKEM768` in it, first, and spelled right - the JDK skips a name it does not know without a word, and a list with no name it knows (a typo, `;` as separator) stops TLS on any Java (see *Only on Java 25.0.5+ / 27+* below). Since 1.3.1 ws-client logs a warning when the list holds no post-quantum hybrid on a Java that has them.

**To see what a connection negotiated**, run once with `-Djavax.net.debug=ssl:handshake` - for diagnosis only: it applies to the whole JVM and writes tens of KB to stderr per new TLS connection. The `"ServerHello"` block shows `"named group": X25519MLKEM768` (the ClientHello before it lists the hybrid too, whatever the server picks). Check with the engine you ship - see *Support can differ by address* below.

**By default the JDK falls back to weaker encryption** when a server lacks the stronger one: a classical key exchange for a server without the hybrid, TLS 1.2 (which has no hybrid) for a server without TLS 1.3. To **refuse every fallback**, start the JVM with:

```
-Djdk.tls.namedGroups=X25519MLKEM768,SecP256r1MLKEM768,SecP384r1MLKEM1024   # hybrid key exchanges only
-Djdk.tls.client.protocols=TLSv1.3                                          # no TLS 1.2
```

AES-128 stays allowed by that - the Netty-based engines (`zio-http`, the Play engines) even offer it first. It is not considered broken by quantum computers, but if you need **AES-256 only** (as CNSA 2.0 requires), disable it in a security properties file - `-Djava.security.properties=strict-tls.security`:

```
# strict-tls.security - REPLACES jdk.tls.disabledAlgorithms: copy your JDK's value from
# conf/security/java.security (JDK 27's below) and add TLS_AES_128_GCM_SHA256
jdk.tls.disabledAlgorithms=SSLv3, TLSv1, TLSv1.1, DTLSv1.0, RC4, DES, \
    MD5withRSA, DH keySize < 1024, EC keySize < 224, 3DES_EDE_CBC, anon, NULL, \
    ECDH, TLS_RSA_*, rsa_pkcs1_sha1 usage HandshakeSignature, \
    ecdsa_sha1 usage HandshakeSignature, dsa_sha1 usage HandshakeSignature, \
    TLS_AES_128_GCM_SHA256
```

Not `-Djdk.tls.client.cipherSuites`: `zio-http` and the Play engines set their own cipher list and ignore it. Each of these settings was checked on all eight engines on the JDK's TLS (JDK 27), and the strict set against real APIs.

- **Only on Java 25.0.5+ / 27+.** On an older Java the `jdk.tls.namedGroups` line names no group that Java knows, and TLS cannot start at all - as with a misspelled list on any Java: every TLS connection of the JVM fails (`IllegalArgumentException: System property jdk.tls.namedGroups(...) contains no supported named groups`, then `NoClassDefFoundError: Could not initialize class sun.security.ssl...SupportedGroups`). Nothing falls back. Since 1.3.1 every engine fails an https request at once with a `CequenceWSException` saying so ("TLS cannot start in this JVM ..."), before connecting. On Java 21+, where creating a TLS engine fails already, `jdk`, `pekko-http` and the Play engines fail http requests the same way and `sttp` cannot be created (`zio-http` still serves http, as every engine does on Java 11 / 17). Up to 1.3.0 the failure surfaced badly: as a misleading connection error, as a request that never completed, or - on `pekko-http` - as the JVM shutting down.
- **Set them when the JVM starts** - on the command line, in `JAVA_TOOL_OPTIONS`, or as sbt `javaOptions` with `fork := true`: the JDK reads them once.
- **Servers without the hybrid then fail the handshake** - in December 2026 for instance AWS Bedrock's runtime endpoints and Azure OpenAI. Check the servers you call first.
- **Support can differ by address** - one host name can lead to servers with and without the hybrid (one API's IPv4 address negotiated it, its IPv6 addresses did not). `zio-http` tries IPv6 first, the other engines IPv4: by default they can then negotiate different groups with the same host, under these settings one can fail where another works.
- **They apply to the whole JVM** - every other TLS client in it (database drivers, cloud SDKs) too. A library with a TLS stack of its own (e.g. a gRPC client on BoringSSL) follows its own defaults - some read `jdk.tls.namedGroups`.
- **Certificates** are still signed classically (RSA / ECDSA) by the servers' CAs - post-quantum certificates are up to them; nothing to configure on the client.
- **`zio-http` with netty-tcnative** on the classpath (often brought in by another dependency) runs TLS on OpenSSL / BoringSSL, not on the JDK's, on any Java: on BoringSSL it offers the hybrid first by default - on Java 11 to 21 too - on a plain OpenSSL build only classical groups. Netty reads `jdk.tls.namedGroups` (a list with no name the library knows falls back to its defaults, without failing) and `jdk.tls.client.protocols`; the security properties file does not apply (ws-client logs a warning), nor `javax.net.debug`. One catch on Java 21+: where the JDK's TLS cannot start (first bullet), Netty turns TLS 1.3 off for OpenSSL too, so `zio-http` fails https there like the other engines (since 1.3.1; before, a request could fall back to TLS 1.2).

More: [Post-quantum TLS](docs/compatibility.md#post-quantum-tls) in Compatibility and upgrading.

## Security: dependencies and vulnerability scan 🔐

<!-- dependency-matrix:start -->
<!-- generated by security/dependencies.py --write - do not edit -->

[![Vulnerability scan](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml/badge.svg)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![last scan](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Flast-scan.json)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![new advisories](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Fnew-advisories.json)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![artifacts scanned](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Fartifacts.json)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![accepted advisories](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Faccepted.json)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![latest release](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fcequence-io%2Fws-client%2Fsecurity-status%2Frelease.json)](https://github.com/cequence-io/ws-client/actions/workflows/vulnerability-scan.yml) [![advisories: OSV.dev](https://img.shields.io/badge/advisories-OSV.dev-blue)](https://osv.dev)

**The scan.** Every day (and on every dependency change) all 230 artifacts the published modules bring - transitive ones and the libraries other jars bundle under their own name (Play WS's AsyncHttpClient and Netty, Akka's and Pekko's protobuf, ...) - are checked against [OSV.dev](https://osv.dev) (GitHub advisories, CVEs), for `main` and for the latest release. The badges above show the last run. A new advisory fails the scan and opens an issue: the dependency is upgraded, or - where no fixed version can be used - the advisory is accepted with its reason.

**Accepted today:** 8 advisories, all in libraries that Play WS and Akka bundle - 8 not reachable through ws-client, 0 closed in ws-client's own code, 0 open.

**The dependencies** the modules declare on `main` (the next release), with the versions each Scala version resolves. A module brings the libraries of its own rows and of the modules it builds on; where a cell lists several versions, a module further up resolves a newer one. Per module, the full lists and every accepted advisory: [Dependencies and vulnerabilities](docs/dependencies.md).

| Library | Scala 2.12 | Scala 2.13 | Scala 3 | Declared by |
|---|---|---|---|---|
| `co.fs2:fs2-core` | 3.12.2 | 3.12.2 | 3.12.2 | fs2 |
| `com.fasterxml.jackson.core:jackson-core` | 2.22.3 | 2.22.3 | 2.22.3 | json-repair, core |
| `com.fasterxml.jackson.core:jackson-databind` | 2.22.3 | 2.22.3 | 2.22.3 | json-repair, core |
| `com.fasterxml.jackson.datatype:jackson-datatype-jdk8` | 2.22.3 | 2.22.3 | 2.22.3 | json-repair, core |
| `com.fasterxml.jackson.datatype:jackson-datatype-jsr310` | 2.22.3 | 2.22.3 | 2.22.3 | json-repair, core |
| `com.softwaremill.sttp.client4:core` | 4.0.3 | 4.0.3 | - | sttp |
| `com.typesafe.akka:akka-http` | 10.5.3 | 10.5.3 | 10.5.3 | play-akka-stream |
| `com.typesafe.akka:akka-stream` | 2.6.20 | 2.6.21 | 2.6.20 | core-akka |
| `com.typesafe.play:play-ahc-ws-standalone` | 2.1.11 | 2.2.18 | 2.2.0-M2 | play-akka |
| `com.typesafe.play:play-json` | 2.8.2 | 2.8.2 | 2.10.0-RC6 | json-repair, core |
| `com.typesafe.play:play-ws-standalone-json` | 2.1.11 | 2.2.18 | 2.2.0-M2 | play-akka |
| `com.typesafe.play:shaded-asynchttpclient` | 2.2.18 | 2.2.18 | 2.2.18 | play-akka |
| `com.typesafe.scala-logging:scala-logging` | 3.9.5 | 3.9.5 | 3.9.5 | json-repair, core |
| `com.typesafe:config` | 1.4.3 | 1.4.3 / 1.4.6 | 1.4.3 / 1.4.6 | core |
| `com.typesafe:ssl-config-core` | 0.4.3 | 0.4.3 / 0.6.1 / 0.7.1 | 0.6.1 / 0.7.1 | core-akka |
| `dev.zio:zio-http` | 3.11.6 | 3.11.6 | 3.11.6 | zio-http |
| `dev.zio:zio-interop-reactivestreams` | 2.0.2 | 2.0.2 | 2.0.2 | zio-http |
| `dev.zio:zio-streams` | 2.1.26 | 2.1.26 | 2.1.26 | zio |
| `org.apache.pekko:pekko-http` | - | 1.3.0 | 1.3.0 | pekko-http, play-pekko-stream |
| `org.apache.pekko:pekko-stream` | - | 1.6.0 | 1.6.0 | core-pekko |
| `org.bouncycastle:bcpkix-jdk18on` | 1.86 | 1.86 | 1.86 | zio-http |
| `org.bouncycastle:bcprov-jdk18on` | 1.86 | 1.86 | 1.86 | zio-http |
| `org.bouncycastle:bcutil-jdk18on` | 1.86 | 1.86 | 1.86 | zio-http |
| `org.playframework:play-ahc-ws-standalone` | - | 3.0.14 | 3.0.14 | play-pekko |
| `org.playframework:play-ws-standalone-json` | - | 3.0.14 | 3.0.14 | play-pekko |
| `org.typelevel:cats-effect` | 3.6.3 | 3.6.3 | 3.6.3 | fs2 |
| `org.scala-lang:scala-library` | 2.12.18 | 2.13.18 | 2.13.10 / 2.13.18 | every module |
| `org.scala-lang:scala3-library` | - | - | 3.2.2 / 3.3.8 | every module |

Bundled inside other jars (shaded or vendored - not visible as dependencies):

| Jar | Bundles | Bundled version |
|---|---|---|
| `com.fasterxml.jackson.core:jackson-core` | `ch.randelshofer:fastdoubleparser` | 2.0.1 |
| `com.typesafe.akka:akka-http-core` | `com.twitter:hpack` | source copy |
| `com.typesafe.akka:akka-protobuf-v3` | `com.google.protobuf:protobuf-java` | 3.16.1 |
| `com.typesafe.play:shaded-asynchttpclient` | Netty | 4.1.138.Final |
| `com.typesafe.play:shaded-asynchttpclient` | `org.asynchttpclient:async-http-client` | 2.16.1 |
| `com.typesafe.play:shaded-oauth` | `commons-codec:commons-codec` | 1.3 (Scala 2.12) |
| `com.typesafe.play:shaded-oauth` | `oauth.signpost:signpost-core` | 1.2.1.2 (Scala 2.12), 2.1.1 (Scala 2.13, 3) |
| `dev.zio:izumi-reflect-thirdparty-boopickle-shaded` | `io.suzaku:boopickle` | source copy |
| `io.netty:netty-common` | `org.jctools:jctools-core-jdk11` | 4.0.7 |
| `io.netty:netty-common` | `org.jctools:jctools-core` | 4.0.7 |
| `org.apache.pekko:pekko-http-core` | `com.twitter:hpack` | source copy |
| `org.apache.pekko:pekko-protobuf-v3` | `com.google.protobuf:protobuf-java` | 4.33.5 |
| `org.playframework:shaded-asynchttpclient` | Netty | 4.1.138.Final |
| `org.playframework:shaded-asynchttpclient` | `org.asynchttpclient:async-http-client` | 2.16.1 |
| `org.playframework:shaded-oauth` | `oauth.signpost:signpost-core` | 2.1.1 |
<!-- dependency-matrix:end -->

## Verification 🔬

The pure parts of the library and the concurrent cores of its stream layer are checked beyond
example tests, in four layers: bounded-exhaustive specs (every input of a small scope), model
checks of the real classes under the interleavings of a scenario (Lincheck), TLA+ specs of the
synchronization designs (every interleaving of a model, with seeded bugs that must be rejected)
and [Lean 4](https://lean-lang.org) proofs. The proofs are about the shipped Scala itself: a
translator reads the source and fails on anything it cannot translate, and a conformance run
executes the shipped code and the compiled Lean on the same random cases (20,000 per piece by
default, 500,000 in the audit run).

**What is proved** (headline theorems, standard axioms only; `formal/lean/check.sh`):

| Piece | Theorems | What holds |
|---|---:|---|
| Delimiter framers (`ByteFraming.delimiter`, the jdk / zio-http SSE framer) | 30 (11 of them stated twice: about the model and about the extracted code) | For every chunking of an input of at most `Int.MaxValue - 8` bytes IN TOTAL: the frames are the scaladoc's reference, except two named edges at the frame limit - proved the only differences - and no `Int` overflow, no array exception. A longer stream (a long-lived SSE connection past 2 GiB) is outside the proofs |
| Query encoding (`WireFormat.url`) | 3 | For every text: exactly RFC 3986 percent-encoding; a strict reader takes back exactly the parameters, for any base without a `#` |
| Multipart parameter encoding | 7 | For every text: the WHATWG encoding; an encoded value never leaves its parameter (a backslash in a name goes out as browsers send it, which an RFC 9110 reader takes as an escape - shown by a proved witness) |
| SSE frame parsing (`JsonStreamFrames.parseFrame`) | 2 | For every frame: exactly its scaladoc's line rules, fast path and joined-content search included (the JSON parse and its error messages are not modelled) |
| `AsyncCall` run loop (a model extracted from the Scala the tests run) | 11 | The frame-stack machine ends with the plan's meaning, for every plan, and never holds more frames than the plan's nesting depth |

**How much code that is** (generated by `formal/coverage.py`). A `✔` means the layer is about
that code. In the Lean column, `proved` is a proof about the code's own lines, `model` a proved
model that the code is compared with, `conformance` a hand-written Lean driver that is run
against the shipped code:

<!-- verification-stats:start -->
<!-- generated by formal/coverage.py --write - do not edit -->

| Shipped code | Lines | Lean | TLA+ | Lincheck | Small-scope |
|---|---:|:---:|:---:|:---:|:---:|
| Query encoding: `WireFormat.encodeQueryComponent`, `url` | 20 | proved |  |  |  |
| Multipart parameter encoding: `MultipartParams` | 8 | proved |  |  |  |
| SSE frames: `JsonStreamFrames.parseFrame` | 52 | proved |  |  |  |
| Both delimiter framers: the two `DelimiterFramer` classes | 133 | proved |  |  | ✔ |
| `ByteFraming.delimiter`, the stage that runs a framer | 21 | conformance |  |  | ✔ |
| `TransformPublisher`, the jdk / zio-http stream stage | 241 |  | ✔ | ✔ |  |
| Bridges: `CursorPublisher`, `SubscriberCursor`, `AsyncBroadcastHub`, `ZioCursor` | 789 |  | ✔ | ✔ |  |
| The neutral preflight, `NeutralRunner.startPreflight` | 45 |  | ✔ | ✔ |  |
| `AsyncCall` run loop: `CallRunner` | 577 | model | ✔ | ✔ | ✔ |
| ZIO timeout helper lifetime: `ZioCallCompiler.awaitWithin` | 16 |  | ✔ |  | ✔ |
| ZIO preflight hand-over: `ZioHandOver` | 97 |  | ✔ |  |  |
| JDK stream cancellation: `CancellableFuturePublisher`, `CancellablePublisherHandler` | 314 |  | ✔ |  |  |
| `AsyncCall` on ZIO, remaining compiler code: `ZioCallCompiler` | 283 |  |  |  | ✔ |
| Stream operators: the neutral, Akka / Pekko, fs2 and ZIO interpreters | 2,703 |  |  |  | ✔ |
| Everything else: the engines, adapters, `json-repair`, the rest of the stream layer (tests only) | 14,683 | | | | |
| **Shipped code** | **19,982** | | | | |
| **Lines the layer covers** | | 213 (1.1%) | 2,079 (10.4%) | 1,652 (8.3%) | 3,733 (18.7%) |

Of the 19,982 lines of shipped code (the handwritten `src/main` Scala and Java of every published module, comments and blank lines left out), **213 (1.1%) are proved for every input**, 577 more are the run loop of `AsyncCall`, whose model is proved and which is compared with it, and **5,299 (26.5%) are in a unit that at least one layer checks**. The Lean column counts only the lines the extractor translated: a proof is about exactly those (the framers' for inputs of at most `Int.MaxValue - 8` bytes).

Size of the checks: Lean 8,427 lines (1,840 of them generated by the extractors), 288 theorems and lemmas, 54 headline theorems; TLA+ 12 specs in 2,830 lines, 45 configurations, 51 mutants (each a seeded bug a check must reject).
<!-- verification-stats:end -->

These are not test-coverage percentages. The proofs cover the pure pieces that are self-contained
and have an exact specification; the code outside the units above (the HTTP engines, the
adapters, `json-repair`) is covered by the example-based, differential and engine-scenario tests
only. TLA+ and Lincheck say something about a class's synchronization, and a small-scope spec
compares an implementation with a model on a small scope - none of them is line coverage. What
each layer does not say is listed in [Verification](docs/verification.md#not-covered-yet).

## Documentation 📚

| Page | What it covers |
|------|----------------|
| [Engines](docs/engines.md) | The backends compared; self-discovery, config keys, typed streaming engines; ownership and `close()` |
| [Sites and requests](docs/sites-and-requests.md) | One engine for many sites, copying an engine; query encoding, cookies, redirects, headers, proxies, error recovery, rich responses, any method with any body (JSON, text, bytes), request signing |
| [Calls](docs/calls.md) | `AsyncCall` (since 1.3.0): a request as a lazy, backend-neutral value - run as a `Future` or natively as a ZIO effect (interruption aborts the request on `zio-http`); operators, timeouts, `traverse`, bridges |
| [Streaming](docs/streaming.md) | The stream types at a glance; `AsyncStream` semantics, operators and interop with Akka, Pekko, fs2 and ZIO; responses with their status and headers first; downloads; `Source`- and `Flow.Publisher`-typed streams |
| [Architecture](docs/architecture.md) | Layers, modules and their dependencies, the trait hierarchy, design rules, service adapters |
| [Compatibility and upgrading](docs/compatibility.md) | Akka vs Pekko, one version for all artifacts, the 1.0.0 artifact rename, logging, Scala and Java versions, post-quantum TLS |
| [Dependencies and vulnerabilities](docs/dependencies.md) | Every module's dependencies per Scala version, bundled libraries included; the daily vulnerability scan and the accepted advisories |
| [Verification](docs/verification.md) | Small-scope specs, model checks, TLA+ specs and Lean proofs - what they cover and what not |
| [Changelog](CHANGELOG.md) | Release notes per version, with behavior changes and upgrade notes |
| [json-repair](json-repair/README.md) | The JSON repair library |

## License ⚖️

This library is available and published as open source under the terms of the [MIT License](https://opensource.org/licenses/MIT).
