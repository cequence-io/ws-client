# Contributor guide

## Project Overview

**WS Client** is a generic WebServices client library for Scala: one site-stateless engine contract with pluggable, classpath-discovered HTTP backends (Play WS on Akka or Pekko, pekko-http, JDK HttpClient, sttp, zio-http). The library enables type-safe HTTP requests with support for multiple Scala versions (2.12, 2.13, and 3).

The project includes:
- Core WS client interfaces and abstractions (Akka-free), including an engine-discovery SPI
- Akka-based streaming extensions (optional)
- Pekko-based mirror modules (source-generated from the Akka ones at build time)
- Play WS backend implementations (Play WS 2.x/Akka and Play WS 3.x/Pekko)
- Additional backends: pekko-http, JDK HttpClient, sttp, zio-http (ZIO runtime)
- Streaming support for large payloads
- A backend-neutral stream type (`AsyncStream`, since 1.2.0) with native Akka / Pekko / fs2 / ZIO interop
- JSON repair utility for fixing malformed JSON from LLMs

Current version: 1.4.0-SNAPSHOT (latest release: 1.3.1)

## Build Commands

The project uses **SBT** as the build tool.

### Core Commands
- `sbt compile` - Compile all modules
- `sbt test` - Run all tests
- `sbt +compile` - Cross-compile for all Scala versions (2.12, 2.13, 3.2)
- `sbt +test` - Cross-test for all Scala versions

### Module-Specific Commands
- `sbt ws-client-core/compile` - Compile core module only
- `sbt ws-client-core-akka/compile` - Compile Akka extensions
- `sbt ws-client-play-akka/compile` - Compile Play WS implementation
- `sbt ws-client-play-akka-stream/compile` - Compile streaming support
- `sbt ws-client-core-pekko/compile` - Compile Pekko extensions (generated)
- `sbt ws-client-play-pekko/compile` - Compile Play WS 3.x / Pekko implementation (generated)
- `sbt ws-client-play-pekko-stream/compile` - Compile Pekko streaming support (generated)
- `sbt json-repair/compile` - Compile JSON repair module
- `sbt json-repair/test` - Run JSON repair tests

### Code Quality
- `sbt scalafmt` - Format code with scalafmt
- `sbt scalafmtCheck` - Check code formatting
- `sbt scalafix` - Run scalafix
- `sbt coverage test coverageReport` - Generate test coverage report

### Publishing
- `sbt publishLocal` - Publish to local ivy repository
- `sbt publishSigned` - Publish signed artifacts to Sonatype

## Architecture

### Module Structure

The project is organized into 16 SBT modules (11 handwritten + 3 Pekko mirrors + the test-only
testkit and verification modules):

1. **ws-client-core** - Core abstractions and interfaces (Akka-free)
   - No concrete HTTP implementation, no Akka dependency
   - Defines `WSClient`, `WSClientEngine`, and `WSClientBase` traits
   - Contains domain models (`Response`, `RichResponse`, `WsRequestContext`, `CequenceWSException`)
   - Provides service adapters (logging, retries, round-robin)
   - The backend-neutral stream layer (since 1.2.0, package `io.cequence.wsclient.stream`):
     `AsyncStream`, `AsyncPipe`, `Bytes`, `AsyncBroadcastHub`, `ByteFraming`, `JsonStreamPipes`,
     `StreamDiagnostics`; the single-value call type `AsyncCall` (since 1.3.0: `NativeCall`,
     `CallRun`, `CallDiagnostics`; AST + visitor in `stream/impl/CallNodes`, the `Future`
     interpreter `CallRunner`); internals in `stream/impl` (the AST `Nodes`, the `StreamCompiler`
     visitor, the neutral pull interpreter `NeutralCompiler` / `NeutralRunner`, the RS bridges
     `CursorPublisher` / `SubscriberCursor`); timers in `io.cequence.wsclient.concurrent`
     (`AsyncScheduler` - default in implicit scope - and `Futures`). The service base
     `WSClientWithEngineAsyncStreamingBase` (streams + binary downloads - its public
     `execGETBytes` / `execGETStream` ... delegate to the protected `execBytesDownload` /
     `execStreamDownload` of `WSClientWithEngineBase`, which buffer on non-streaming engines),
     the public `DeferredPublisher`, `PollingHelperCore`,
     `ParallelServiceAdapters`, `WireFormat`

2. **ws-client-core-akka** - Akka-based streaming extensions
   - Depends on `ws-client-core` + Akka Streams
   - Adds `StreamedResponse` (extends `Response` with `source: Source[ByteString, _]`)
   - Adds `WSClientInputStreamExtraAkka` (Pekko twin: `WSClientInputStreamExtraPekko`) - mixin for input stream POST methods (`execPOSTSource*`)
   - Adds `WSClientOutputStreamExtraAkka` (Pekko twin: `WSClientOutputStreamExtraPekko`) - trait for SSE/JSON streaming (`execJsonStream`, `execRawStream`)
   - Provides `StreamResponseImplicits` for `asSafeSource` on `Response`/`RichResponse`
   - Contains `PollingHelper`, `ParallelTakeFirstAdapter`, `ServiceBaseAdaptersAkka`
   - The Akka interop of `AsyncStream` (since 1.2.0, package `io.cequence.wsclient.stream`):
     `SourceCompiler` (every node natively; the custom stages in `stream/stages`),
     `SourceLeaf` / `FlowPipe`, `SourceInterop`, the opt-in `SourceConversions`, and
     `concurrent.ActorSchedulers`. New file and class names here must not contain "Akka" (the
     generator renames paths); public names are flavor-neutral, so downstream code compiles
     against either flavor

3. **ws-client-play-akka** - Play WS backend implementation (named `ws-client-play` before 1.0.0)
   - Depends on `ws-client-core-akka`
   - Implements `PlayWSClientEngine` using Play WS standalone client
   - Handles HTTP methods: GET, POST, DELETE, PATCH, PUT
   - Supports multiple content types: JSON, multipart/form-data, URL-encoded, file uploads, streaming
   - Default timeouts (for unset `Timeouts` fields): 60 s request/read, 5 s connect, 60 s pooled-connection-idle
     (the jdk/sttp engines default the request timeout to 120 s)
   - TLS (since 1.1.2): offers the JDK's default CLIENT protocols (`TLSv1.3, TLSv1.2` on JDK
     11+ - the list `java.net.http` / the jdk and sttp engines use; honors
     `jdk.tls.client.protocols` / `jdk.tls.disabledAlgorithms`, never names a protocol the JSSE
     lacks) in place of the shaded AHC's shipped default `TLSv1.2/1.1/1` (the JDK disables 1.1/1,
     so TLS-1.3-only hosts failed the handshake). Exactly that shipped default is replaced
     (`PlayWSClientEngine.tlsProtocols`); an explicitly configured AHC list stays in force -
     `-Dplay.shaded.ahc.org.asynchttpclient.enabledProtocols=...` set to anything, or that key
     in `play/shaded/ahc/org/asynchttpclient/config/ahc.properties` (the shaded AHC does NOT read
     a classpath-root `ahc.properties`). The JDK list comes from a throwaway `SSLContext`, never
     `SSLContext.getDefault` (that would initialize and freeze the JVM-wide default context);
     if the JDK yields none, AHC's own list stays. TLS 1.3 needs JDK 11+ (which the Play
     modules need anyway, see the shaded jar below). Covered end-to-end by the Play provider specs (`TestServers.withTlsServer`,
     `withTrustingEngine`); `ws-client-play-akka` / `-pekko` / `-zio-http` fork their tests
     because those point the JVM-global default trust store at a test cert
   - Redirects are off explicitly (`.setFollowRedirect(false)`): the AHC builder's default comes
     from the JVM-wide property `play.shaded.ahc.org.asynchttpclient.followRedirect`. Response
     decompression: AHC < 2.16.1 (what play-ws 2.1.11 / 2.2.0-M2 ship - up to 1.2.2 the Akka
     flavor on Scala 2.12 / 3; since 1.3.0 only a consumer who pins the old shaded jar)
     inflates gzip /
     deflate bodies without any limit (CVE-2026-85721), so `PlayWSClientEngine.boundedInflater`
     replaces AHC's `inflater` handler with AHC 2.16.1's own design (`maxDecompressedResponseSize`
     property, default 256 MiB, 0 or less = no limit - keep AHC's `> 0` guard;
     `DecompressionException`, rest of the body dropped; counted per response, so a long
     compressed stream fails too). It is installed only when the shaded AHC lacks the limit (no
     `getMaxDecompressedResponseSize` on `AsyncHttpClientConfig`), so the Pekko flavor - and,
     since 1.2.0, the Akka flavor on Scala 2.13 (play-ws 2.2.18) - keeps AHC's own. The provider specs cover both (redirect with the property set; a gzip bomb under
     a lowered limit, and with 0 / -1)
   - The shaded jar (since 1.3.0): Play WS ships AsyncHttpClient + Netty relocated in a plain
     Java jar of its own, `com.typesafe.play:shaded-asynchttpclient`. The last Play WS for
     Scala 2.12 (2.1.11) and for Scala 3.2 (2.2.0-M2) bring AHC 2.10.5 / Netty 4.1.45 and AHC
     2.12.3 / Netty 4.1.60 (about 50 advisories; 2.12 has no newer Play WS, Scala 3 needs 3.3+
     for one). So on those two Scala versions `playWsDependencies` EXCLUDES Play WS's own
     shaded jar and declares the one of Play WS 2.2.18 (AHC 2.16.1 / Netty 4.1.138) directly -
     in the POM too, so a consumer gets exactly one. play-ahc-ws-standalone 2.1.11 / 2.2.0-M2
     run on it unchanged: the whole Play provider suites pass on 2.12 / 2.13 / 3 (that is the
     compatibility evidence - re-run them, from a CLEAN build, on any change here: sbt's cached
     resolution of the dependent stream module kept the old jar next to the new one). Its
     class files need Java 11, so both Akka Play modules need Java 11+ on every Scala version.
     Netty 4.1.138 parses responses more strictly than 4.1.45 / 4.1.60 did (bare-LF lines,
     CL + TE, control characters in headers are rejected). The legacy code paths (bounded
     inflater) stay for a consumer who pins the old jar
   - play-json comes from core only: `typesafePlayWS` excludes Play WS's own play-json by its
     suffixed artifact name (`play-json_2.13` - a bare `play-json` matches nothing, as up to
     1.1.5), so play-ws 2.2.18 links against core's play-json 2.8.2. Do not bump play-json to
     2.10.x on 2.12 / 2.13 with it (Java 11, MiMa problems, NoSuchMethodError for users pinning
     2.8)

   - Scala 3 trap: with `play.api.libs.ws.JsonBodyReadables._` in scope, a bare
     `rawResponse.body` with no expected type resolves to `body[JsValue]` on Scala 3 (to the
     `String` one on Scala 2) - give it an expected type (`PlayWsResponse.string`)

4. **ws-client-play-akka-stream** - Streaming extensions (named `ws-client-play-stream` before 1.0.0)
   - Depends on `ws-client-core-akka` and `ws-client-play-akka`
   - Adds `PlayWSStreamClientEngine` for Server-Sent Events (SSE)
   - Uses Akka HTTP for JSON streaming over WebSockets
   - Streaming frame limit: 20,000 bytes (defaultMaxFrameLength)
   - Scala 3: Play WS 2.2.0-M2 implements `stream()` as the buffered `execute()` (the whole body
     as one element once the response ended; cancelling cannot abort the request), so
     `PlayWSStreaming` (in `src/main/scala-3`) calls the client's package-private streaming path
     instead, through `play.api.libs.ws.ahc.StreamedExecution` - what `stream()` does in Play WS
     2.1.x / 3.x (minus request filters, which the engine never sets). The `scala-2` twin calls
     `stream()`. Covered by the stream spec (first event before the body ends; the cancelled
     stream aborts the request)

5. **json-repair** - JSON repair utility
   - Independent module for fixing malformed JSON
   - Port of Python json_repair library
   - Main API: `JsonRepair.repair(String)`, `JsonRepair.loads(String)`, `JsonRepair.fromFile(File)`
   - 140+ tests ported from original Python library

6. **ws-client-jdk / ws-client-sttp / ws-client-pekko-http / ws-client-zio-http** - additional backends
   - `ws-client-jdk`: Akka/Pekko/Play-WS-free engine on the JDK 11+ `java.net.http.HttpClient`
     (depends only on ws-client-core - i.e. play-json, Jackson, Typesafe config, scala-logging;
     Scala 2.12/2.13/3.2). Multipart is materialized in memory
     via `MultipartBodyBuilder` (core); output (SSE) streaming via the backend-agnostic
     `WSClientOutputStreamCore` (`Flow.Publisher`) contract; no input streaming.
   - `ws-client-sttp`: engine over sttp client4 `core` (Scala 2.12/2.13; sttp4's Scala 3 needs
     3.3+). The provider uses sttp's JDK-based `HttpClientFutureBackend`; a custom sttp backend
     can be passed to `SttpWSClientEngine.apply`. The engine owns and closes its backend.
   - `ws-client-pekko-http`: direct pekko-http client engine (depends on ws-client-core-pekko;
     Scala 2.13 / 3.3). Supports input streaming (`execPOSTSource`) and native output (SSE) streaming.
     No Play WS / shaded AHC.
   - `ws-client-zio-http`: engine on the zio-http (Netty) client + ZIO runtime (depends on
     ws-client-core and, since 1.2.0, ws-client-zio; Scala 2.12/2.13 and, since 1.3.0, 3.3 -
     zio-http's Scala 3 artifacts need 3.3+). Its calls (`execXRichCall`, since 1.3.0) are
     native ZIO leaves (`ZioInterop.engineCall`) over ONE request effect (`request`) that its
     `Future` methods run too - everything per run (request context, body), the request timeout
     and the site's `recoverErrors` inside the effect. Output (SSE) streaming via `WSClientOutputStreamCore` (publisher path:
     ZStream bridged with zio-interop-reactivestreams + `FlowAdapters`, then the jdk engine's
     framing pipeline; `execJsonAsyncStream` / `execRawAsyncStream` are native ZIO leaves over the
     same body stream - `bodyChunks`); the stream status is checked before
     any byte is exposed. Discovery-created engines own a Netty driver + client (`close()`
     releases both); `copy(reuseExecContext = true)` shares the driver. `ZioHttpWSClientEngine(client)`
     / `.layer()` run on a caller-owned `Client` (never closed). Owned engines run Netty on
     DAEMON threads: zio-http has no public hook for that, so `ZioHttpWSClientEngine.DaemonDriver`
     reaches the package-private `NettyClientDriver` / `NettyRuntime` constructors REFLECTIVELY
     (a zio-http upgrade cannot break compilation) and falls back to the stock non-daemon driver
     with a warning if the lookup fails - re-check it on zio-http upgrades (the spec asserts the
     daemon driver is in use). With a proxy, zio-http still resolves the TARGET host via local
     DNS. TLS (since 1.1.2): `clientConfig` sets `ClientSSLConfig.FromSystemTrustStore` - never
     drop it: zio-http's own default (`ClientSSLConfig.Default`) is Netty's INSECURE trust
     manager (no certificate chain, no host name verification). Caller-owned clients
     (`apply(client)` / `layer()`) bring their own `.ssl`. The spec covers both (untrusted cert
     rejected; trusted cert negotiates TLS 1.3 / 1.2). A failed handshake reaches the engine as
     Netty's `PrematureChannelClosureException` only (zio-http fails the request on the
     channel's close; Netty merely logs the SSL exception at the pipeline's tail): since 1.3.1
     `closedBeforeResponse` turns it into a `CequenceWSException` naming the likely TLS cause,
     on the request / call path (before the site's recovery) and the stream path alike.
     Address order: zio-http's Happy Eyeballs tries IPv6 first, the JDK-based engines IPv4 -
     a host whose IPv4 and IPv6 servers differ (e.g. in post-quantum support) can negotiate
     differently on zio-http.
   - All four use `StringBackedResponse` / `SimpleRichResponse` from core (no streaming source
     on responses) and the shared `EngineSupport` scaffolding (core, `private[wsclient]`).

7. **ws-client-core-pekko / ws-client-play-pekko / ws-client-play-pekko-stream** - Pekko mirrors
   - Sources are GENERATED at build time by `project/PekkoGenerator.scala` from the corresponding
     Akka modules (`akka.*` → `org.apache.pekko.*` rewrite). NEVER edit files under
     `target/**/src_managed` - edit the Akka module sources instead; the Pekko flavor follows.
   - Handwritten exceptions: `PlayPekkoWSClientEngineProvider.scala`,
     `PlayPekkoStreamWSClientEngineProvider.scala` and their `META-INF/services` resources (the
     generator skips `*EngineProvider.scala` files because engine ids/priorities differ), plus the
     test specs of the play-pekko / play-pekko-stream modules - the generator mirrors Compile
     sources only there, so those Pekko modules have their own handwritten specs.
   - `ws-client-play-pekko` uses `org.playframework` play-ws 3.x (its play-json 3.x dependency is
     excluded - core's `com.typesafe.play` play-json is used instead);
     `ws-client-play-pekko-stream` uses pekko-http.
   - Cross-built for Scala 2.13 and 3.3 (since 1.2.0; play-ws 3.x and Pekko need 3.3+). The
     generator mirrors `src/<config>/scala` plus the `scala-2` variants, whatever Scala version
     the Akka module is at: Play WS 3.x behaves like Play WS 2.1.x on every Scala version (the
     Akka module's `scala-3` sources work around Play WS 2.2.0-M2). `ws-client-core-pekko` also
     runs core-akka's specs, generated (`PekkoGenerator.testGeneratorSettings`)
   - IMPORTANT: generated Pekko classes share fully qualified names with the Akka ones by design,
     so the Akka and Pekko flavors are mutually exclusive on one classpath (downstream code compiles
     unchanged against either). Avoid `akka.`-package references in strings/comments in the Akka
     modules - the generator rewrites `akka.` package references everywhere and fails the build if
     any survive.

8. **ws-client-testkit** - test-only fixtures (never published): embedded echo / SSE / proxy-stub
   / protocol-restricted TLS servers and a tunnelling CONNECT proxy (`TestServers`), the shared
   engine scenarios (`cookieIsolation`, `multipartInjection`, `queryEncoding`,
   `proxyConnectReply`, `connectTunnel`, `connectRequestHead`, `lineBreakInjection`,
   `stalledBody`, `asyncStreamContract`, `callTwins`), and a generic
   `LatchedSubscriber` for `Flow` publishers; engine modules depend on it `% Test`. Core's test
   classpath is NOT shared via `test->test` - its dummy engine providers would leak into every
   engine's discovery tests.

9. **ws-client-fs2 / ws-client-zio** - `AsyncStream` interop (since 1.2.0; Scala 2.12 / 2.13 /
   3.3): `Fs2Compiler` / `Fs2Interop` / `Fs2Conversions` (fs2 3.12, cats-effect 3.6; `Fs2Runner`
   for the fallback) and `ZioCompiler` / `ZioInterop` / `ZioConversions` (zio-streams 2.1.26 -
   the zio-http engine's ZIO; hand-written pull bridges over the neutral cursors, no
   zio-interop-reactivestreams). ws-client-zio also compiles `AsyncCall` (since 1.3.0):
   `ZioCallCompiler` (`call.toZIO`), the native leaf `ZioCall` (`task.toAsyncCall`)

10. **ws-client-verification** - verification of the stream layer beyond the per-module specs
    (never published; Scala 2.13 only - the one version on which the neutral interpreter and the
    Akka, fs2 and ZIO compilers meet; the jdk and zio-http engines are test dependencies, for
    `CallBridgesSpec`). See "Verification" under Testing.

### Key Architectural Patterns

#### Trait-Based Abstraction
The library uses a layered trait hierarchy:
```
WSClientBase (basic request handling)
  ↓
WSClient (HTTP method definitions with PEP/PT type parameters)
  ↓
WSClientEngine (site-stateless engine contract: transportSettings + copy; every call takes a SiteBinding)
  ↓
PlayWSClientEngine (concrete Play WS implementation, mixes in WSClientInputStreamExtraAkka)
```

Streaming is added via optional mixin traits in `ws-client-core-akka`:
- `WSClientInputStreamExtraAkka` (generated Pekko twin: `WSClientInputStreamExtraPekko`) - adds `execPOSTSource`/`execPOSTSourceRich` to `WSClient`
- `WSClientOutputStreamExtraAkka` (generated Pekko twin: `WSClientOutputStreamExtraPekko`) - adds `execJsonStream`/`execRawStream`; extends the backend-agnostic `WSClientOutputStreamCore` (core), whose `Flow.Publisher`-typed `execJsonStreamPublisher`/`execRawStreamPublisher` every streaming engine also implements
- `WSClientWithEngineInputStreamingBase` - delegates input stream methods to engine
- `WSClientWithEngineOutputStreamingBase` - service-level `execJsonStream`/`execRawStream`
  delegating to the engine, with non-2xx stream failures classified through the service's
  `handleErrorCodes` (`mapHttpStatusErrors`)

Type parameters `PEP` (endpoint) and `PT` (parameter type) allow subclasses to define their own endpoint and parameter types (commonly enums).

#### Engine Self-Discovery (ServiceLoader SPI)
Backends register a `WSClientEngineProvider` (in `io.cequence.wsclient.service.spi`, ws-client-core)
via `java.util.ServiceLoader` (`META-INF/services` resource per backend module). `WSClientEngineRegistry`
resolves a provider in this order: explicit engine id → config key `ws-client.engine` (system property
`-Dws-client.engine=...` takes precedence per Typesafe Config semantics) → auto-selection (single
provider, else highest `priority`; ties and an empty classpath throw `CequenceWSException`).

```scala
import io.cequence.wsclient.service.spi.{TransportSettings, WSClientEngineRegistry}

val engine = WSClientEngineRegistry() // site-stateless: the target site rides on each call as a SiteBinding
```

Class loader (since 1.2.2): the registry overloads without a `ClassLoader` go through
`io.cequence.wsclient.ClassLoaders.contextOr(classOf[WSClientEngineProvider])` (core; public API
since 1.2.2, for libraries on top of ws-client that load their own configuration) - the
thread's context class loader when it resolves that class to the same `Class`, else ws-client's
own loader - for ServiceLoader AND the config keys (`ConfigFactory.load(loader)`:
`ConfigFactory.load()` reads only the context class loader and throws `BugOrBroken` on a thread
without one). Up to 1.2.1 only the context class loader: sbt's in-process `run` leaves sbt's own
loader on `ExecutionContext.global` threads, where nothing was found (explicit ids included).
Deliberately not a union of both loaders, and a context class loader that sees ws-client is
never bypassed (backends may sit in a child loader; the registry spec pins it). The five
Akka / Pekko providers build their owned system with `ConfigFactory.load(classLoader)` AND
`ActorSystem(name, config, classLoader)` from `ClassLoaders.contextOr(getClass)`: with the config
alone the system still loads its classes through the context class loader
(`ClassNotFoundException` for its logging filter). Covered on every engine by
`TestServers.foreignContextClassLoader` (a foreign and a null context class loader:
discovery + GET). The overloads taking a `ClassLoader` search exactly that one - the specs fake
classpaths with them.

Engine ids (by auto-selection priority): `play-pekko-stream` (21), `play-pekko` (20),
`pekko-http` (15), `play-akka-stream` (11), `play-akka` (10), `zio-http` (7), `sttp` (5),
`jdk` (0). Engines that stream only through the Flow-typed `WSClientOutputStreamCore` (zio-http,
jdk) rank below every akka/pekko engine: the flavored `StreamedEngineRegistry` casts to the
Source-typed traits and must never auto-select them over a Source-typed engine. The stream
engines are strict supersets of their base engines. Discovered engines own their execution
environment - actor system or sttp backend (`close()` releases it, idempotent). Callers who want
to supply their own `Materializer`/`ExecutionContext`/backend should keep using the explicit
factories (`PlayWSClientEngine.apply`, `PlayWSStreamClientEngine.apply`, `JdkWSClientEngine.apply`,
`SttpWSClientEngine.apply`, `PekkoHttpWSClientEngine.apply`, `ZioHttpWSClientEngine.apply` /
`.layer`).

For typed streaming engines use `StreamedEngineRegistry` (ws-client-core-akka / -pekko, package
`io.cequence.wsclient.service.spi`): `outputStreamed(settings, engineId)` returns
`WSClientEngine with WSClientOutputStreamExtraAkka` (Pekko: `...ExtraPekko`; SSE via `execJsonStream`), `inputStreamed(...)`
returns `WSClientEngine with WSClientInputStreamExtraAkka` (`execPOSTSource`). The Akka-free core additionally offers `WSClientEngineRegistry.outputStreamed`, returning the backend-agnostic `WSClientEngine with WSClientOutputStreamCore` (`Flow.Publisher`-typed - works with Core-only engines like `jdk`, no akka/pekko needed). Both filter providers
by `EngineCapability.OutputStreaming`/`InputStreaming` using the same resolution order as
`WSClientEngineRegistry` (which also exposes the capability-filtered `provider(engineId,
requiredCapabilities, classLoader)` overload). `pekko-http` implements output streaming natively;
`ws-client-play-akka-stream`/`-pekko-stream` register the stream engines as providers.

**Owned-system lifecycle:** every discovery-created akka/pekko-based engine eagerly creates a dedicated ActorSystem whose threads are DAEMON (`akka/pekko.daemonic = on` override, with the application's config as fallback) - a leaked engine cannot block JVM exit, but `engine.close()` remains the correct way to release it (terminates the client AND the system). To share a caller-owned ActorSystem across engines instead, use the direct constructors (`PlayWSClientEngine(...)`, `PlayWSStreamClientEngine(...)`, `PekkoHttpWSClientEngine(...)`) - engines built that way never touch your system on close().

#### Service Adapters
The library provides composable service adapters in `io.cequence.wsclient.service.adapter`:
- `LogServiceAdapter` - Request/response logging
- `RoundRobinAdapter` - Load balancing across multiple services
- `RandomOrderAdapter` - Random service selection
- `ParallelTakeFirstAdapter` - Parallel execution, returns first response (in `ws-client-core-akka`)
- `PreServiceAdapter` - Execute action before each request
- `RepackExceptionsAdapter` - Transform exceptions

Use `ServiceBaseAdapters` for core adapters, mix in `ServiceBaseAdaptersAkka` for `parallelTakeFirst`.

#### Rich Response Pattern
All HTTP methods have two variants:
- `execGET()` - Returns `Future[Response]`, throws on error
- `execGETRich()` - Returns `Future[RichResponse]`, includes status/headers even on failure

This allows callers to handle non-2xx responses gracefully without exceptions.

#### Response Types
- `Response` - base trait with `json`, `string` and (since 1.2.0) `bytes` (in `ws-client-core`).
  `BytesBackedResponse` is a plain final class (companion `apply`), not a case class - public
  1.2.0 types that may grow must not be case classes (MiMa freezes apply / copy / unapply).
  `TextAndBytesResponse` extends `StringBackedResponse`: every buffered non-Play body is still
  a StringBackedResponse, as in 1.1.x.
  `bytes` is the body exactly as received on every engine; its trait default (UTF-8 of `string`)
  is only for foreign implementations. The non-Play engines build buffered bodies through core
  `ResponseBodies`: decoded once; a UTF-8 body without U+FFFD keeps only the text
  (`StringBackedResponse` - re-encoding reproduces the bytes exactly), any other body keeps the
  raw bytes too (`TextAndBytesResponse`) - never hold every body twice. `BytesBackedResponse`
  (public) is the bytes-first `Response` for callers
- `StreamedResponse extends Response` - adds `source: Source[ByteString, _]` (in `ws-client-core-akka`)
- `PlayWsResponse extends StreamedResponse` - concrete implementation backed by Play WS

#### Request Context
`WsRequestContext` carries per-request data only:
- Authentication headers (`authHeaders`)
- Extra query parameters (`extraParams`)

Client-level settings (timeouts, proxy) live in `TransportSettings` instead. Use
`SiteBinding.requestContextFun` to re-evaluate the context on every request (e.g. token refresh).

### Cross-Version Compatibility

The build manages different dependency versions for Scala 2.12, 2.13, and 3.2:
- Play JSON: 2.8.2 (Scala 2.12/2.13), 2.10.0-RC6 (Scala 3.2)
- Akka Stream: 2.6.20, on Scala 2.13 2.6.21 (what play-ws 2.2.18 brings; not 2.6.1 on Scala 2.12: its akka-protobuf-v3 POM pulls protobuf-java
  3.10.0); Akka HTTP 10.5.3 (ws-client-play-akka-stream only; published under BUSL-1.1, but its
  license file's Change Date, 2026-10-16, has passed - Apache 2.0 applies to that version now).
  The Akka flavor is kept for historical reasons: it stays on Akka 2.6 (the last Apache-2.0
  line, 2.6.21 final) and never moves to Akka 2.7+ / Akka HTTP 10.4+ (published under BUSL-1.1,
  a commercial license for production use; each release turns Apache 2.0 three years after it
  was published, but every maintained release is BUSL); users are pointed to the Pekko flavor or the jdk / zio-http /
  sttp engines (`docs/compatibility.md`, "The Akka flavor is kept for historical reasons")
- Play WS (Akka): 2.1.11 (Scala 2.12), 2.2.18 (Scala 2.13, since 1.2.0), 2.2.0-M2 (Scala
  3.2) - all three on the shaded AsyncHttpClient / Netty jar of 2.2.18 since 1.3.0 (Java 11+)
- Scala 2.13.18 (play-ws 2.2.18 depends on that scala-library; SIP-51). `semanticdbVersion` is
  pinned in build.sbt: semanticdb-scalac is published per Scala patch version, so a Scala bump
  needs a semanticdb version that has it (for 2.12 AND 2.13)
- Play WS (Pekko, `org.playframework`): 3.0.14 (shaded AHC 2.16.1 / Netty 4.1.138 - stricter HTTP response parsing than 3.0.7's 4.1.118: bare-LF lines, CL + TE, control chars in headers are rejected); Pekko Stream: 1.6.0; Pekko HTTP: 1.3.0 (Scala 2.13 / 3.3)

Scala 3 requires manual cross-version suffix handling (e.g., `akka-stream_2.13` for Scala 3).

Cross-building is per-project: the Pekko modules (and `ws-client-pekko-http`) declare
`crossScalaVersions := pekkoScalaVersions` (2.13 and 3.3), fs2 / zio 2.12 / 2.13 / 3.3,
`ws-client-zio-http` 2.12 / 2.13 / 3.3 (since 1.3.0), `ws-client-sttp` 2.12 / 2.13; the rest
build for 2.12 / 2.13 / 3.2.
Version-dependent dependency settings must be `Def.setting`s reading the project-level
`scalaVersion` (NOT `inThisBuild` settingKeys) - with heterogeneous crossScalaVersions, `+` switches
Scala per project and an `inThisBuild` lookup sees the stale default version.

Two Scala 3 lines (since 1.2.0): the `_3` artifacts of core, core-akka, json-repair, jdk and
play-akka(-stream) are compiled with 3.2.2 (TASTy 28.2 - they serve 3.2 and 3.3+ users); the
Pekko modules, fs2, zio and (since 1.3.0) zio-http with 3.3.8 (`scala33`). An sbt project dependency needs one Scala line
on both sides, so core and the testkit ALSO build with 3.3.8 - in-build only
(`publishedExceptOnScala33`: never published, or `ws-client-core_3` would be published twice).
A plain `+publishSigned` does the right thing. Guards (`project/ReleaseChecks.scala`):
`tastyCheck` fails a publishable Scala 3 jar of the wrong line; `tastyCheckStaged [dir]` checks
every `_3` jar of a staged release (default `target/sonatype-staging/<version>`) - run it before
`sonatypeBundleRelease`. `classVersionCheck` / `classVersionCheckStaged [dir]` (since 1.2.1) fail
on any published class whose class file targets a Java newer than 11 (major > 55): 1.2.0 was
built on JDK 17 and shipped core's one Java class (`StackWalkerUtil`, Java 9+ API, used by
`LogServiceAdapter`) for Java 17 - `javacOptions ++= Seq("--release", "11")` (build.sbt,
`inThisBuild`) pins it; Scala classes target Java 8. Run both staged checks before
`sonatypeBundleRelease`. MiMa's previous artifacts are the exact 1.3.1 module x Scala matrix
(`publishedInPrevious`); the 3.2 line (`scala32Line`) is a fixed set.

## Testing

- Test files are located in `*/src/test/scala/`
- Primary test suite: `json-repair/src/test/scala/io/cequence/jsonrepair/JsonRepairSpec.scala`
- Engine discovery tests: `WSClientEngineRegistrySpec` (ws-client-core, uses dummy providers
  registered in test resources) and `Play{Akka,Pekko}WSClientEngineProviderSpec` (real GET against
  an embedded `com.sun.net.httpserver.HttpServer`, close idempotency)
- Run `sbt test` for all tests or `sbt <module>/test` for specific module
- Note: `sbt ws-client-play-akka/test` also runs core and json-repair tests (aggregation)
- Test logging: logback is a `% Test` dependency of every module with tests (`testLoggingSettings`
  in build.sbt), configured by the shared `test-resources/logback-test.xml`
- CI: `.github/workflows/ci.yml` runs `sbt +scalafmtCheckAll scalafmtSbtCheck` (with `+` since
  1.3.0: a `scala-3` source directory is checked only under Scala 3), `sbt +test`,
  `sbt +mimaReportBinaryIssues` (against 1.3.1, see `project/ReleaseChecks.scala`) and
  `sbt +tastyCheck +classVersionCheck` on Java 17 (releases are built on 17 too): nothing but
  `classVersionCheck` catches a class Java 11 cannot load. A second job (`newest-jdk`, since
  1.3.1) runs `sbt +Test/compile` and `sbt test` (Scala 2.13) on JDK 25 (the LTS) and the newest
  JDK, 27 - both offer the post-quantum key exchange, so its tests run there. On them the
  3.2-line modules compile with `-release:11` (`project/Scala32OnNewerJdk.scala`: Scala 3.2.2
  cannot read the class files of JDK 27's own library; on JDK 17 the flag is not added, so
  release artifacts are unchanged)
- Post-quantum TLS (since 1.3.1): every engine spec has "negotiate the post-quantum hybrid key
  exchange (X25519MLKEM768)" - `TestServers.keyExchangeProbe` sends one GET to a TLS 1.3
  server that accepts only that group, with a never-trusted self-signed certificate; the
  verdict is the server picking its certificate, which the JDK does only once it agreed on a
  group (an alert from the client is not reliable - it may close before the server reads it).
  The jdk spec's control checks the probe both ways (a default `java.net.http` client passes, an
  `SSLSocket` restricted to `x25519, secp256r1` gets "No common named group" - not an
  `HttpClient` with those `sslParameters`: on JDK 25 java.net.http drops their named groups).
  Skipped on a JDK without the group (JDK 25.0.5+ and 27+ have it; 17 and 21 do not yet). The
  TLS test servers' key manager wraps the JDK's: it must forward the
  `SSLEngine` twins too (`chooseEngineServerAlias` - `HttpsServer` runs an SSLEngine;
  `X509ExtendedKeyManager`'s default returns null, i.e. no certificate). `TlsAttempt` counts
  the server's certificate picks, and every "reject" test asserts at least one - so a
  server-side handshake failure cannot pass as the client rejecting the certificate
- A JVM whose TLS cannot start (since 1.3.1): a JVM-wide setting can stop TLS altogether (the
  hybrid-only `jdk.tls.namedGroups` on Java 11 / 17 / 21, a misspelled list on any Java), and
  the JDK then throws
  `ExceptionInInitializerError` / `NoClassDefFoundError` - fatal to Scala's `NonFatal` (a
  promise never completed) and to Pekko (`jvm-exit-on-fatal-error` stops the JVM).
  `TlsPreflight` (core) builds a ClientHello in memory once per JVM; every engine calls it
  before an https request (jdk / Play: request builder; sttp / pekko-http: before the send;
  zio-http: `buildRequest`) and fails the request, call or stream with a `CequenceWSException`
  naming the cause - pekko-http never gets the request. `TlsPreflight.linkageFailure` turns a
  `LinkageError` from creating an HTTP client (java.net.http's and AHC's need a TLS engine on
  Java 21+, where creating one fails already) into the same exception, whose text then says
  that http fails too. Where no TLS engine can be created, `failureForAnyRequest` fails http
  requests before the library is asked: pekko-http's pool creates a TLS engine for every
  connection (`TLSPlacebo`, on a dispatcher thread), and the Play engines' AsyncHttpClient
  cannot be created - each failed creation leaves a timer thread behind, so it is never tried.
  The check concerns the JDK's TLS only, on a context of its own from the first TLS provider
  (what Netty connects with: zio-http, Play). java.net.http and pekko-http connect with the
  JVM's default `SSLContext`: jdk, sttp and pekko-http pass `defaultContext = true`, and the
  failure is skipped when that context is another provider's (`SSLContext.setDefault`). Not
  checked at all: an sttp backend of the caller's (`ownJdkBackend` is false), and zio-http on
  netty-tcnative - except where Netty's OpenSSL depends on the JDK's TLS
  (`ZioHttpWSClientEngine.checksJdkTls`: on Java 21+ Netty turns TLS 1.3 off when the JDK's
  TLS cannot answer whether it exists). The failure is offered to the site's `recoverErrors`
  on every engine. Each engine module's `*BrokenTlsSpec` runs `BrokenTlsContract` (testkit) in
  a JVM of its own, started with `-Djdk.tls.namedGroups=ws-client-no-such-group` (a group no
  JDK has - TLS cannot start on any Java): https GET / POST / call / stream fail within 20 s,
  naming the cause, without opening a connection, and a site's `recoverErrors` gets the
  failure; engine creation and http are held to the documented outcome per engine and Java
  (Java 11 / 17: every engine is created and serves http; Java 21+: sttp cannot be created,
  http fails as clearly on jdk / pekko-http / Play, zio-http serves it) - change the contract
  with the docs. The build's `brokenTlsJvm` setting puts the spec in that JVM (its own
  `testGrouping` group); run anywhere else the spec FAILS, saying so (the contract tests TLS
  itself, so the group name lives in build.sbt only).
  `-Dwsclient.brokenTls.javaHome=<JDK home>` runs that JVM
  on another Java: the CI job `broken-tls` does on 11 and 21 (`sbt +test` covers 17,
  `newest-jdk` 25 and 27). Where TLS starts, `TlsPreflight` reads the `supported_groups` of its
  ClientHello and warns once when `jdk.tls.namedGroups` leaves out every post-quantum hybrid
  (0x11eb / 0x11ec / 0x11ed) on a JDK that has `X25519MLKEM768` (`knowsHybrid`: a ClientHello
  limited to it via `SSLParameters.setNamedGroups`, Java 20+); zio-http on netty-tcnative
  warns (`TlsPreflight.notOnOtherTls`) when `jdk.tls.disabledAlgorithms` disables what
  OpenSSL still offers - entries read as the JDK reads them (any case, `TLS_..._*`), TLS 1.2
  only while `jdk.tls.client.protocols` allows it. `TlsPreflightSpec` covers both; the
  warnings, the default-context case (Conscrypt) and zio-http on netty-tcnative were checked by
  hand on JDK 17 / 21 / 25.0.5 / 27 (netty-tcnative-boringssl-static, not a test dependency)
- The forked test JVMs of core, core-akka and core-pekko run in `target/`: TestNG (the Reactive
  Streams TCK suites) writes report files into the working directory

### Verification (since 1.2.0)

Four layers beyond the example-based and random specs:

- **Small-scope (bounded-exhaustive) specs** - ordinary tests, part of `sbt test`. EVERY input in
  a small scope against a list model written from the scaladoc alone:
  `FramingSmallScopeSpec` (core: every string x every chunking x frame limits, for
  `ByteFraming.delimiter` and the engines' `DelimiterFramer`; its two allowed divergences are
  named in `classify` and pinned by a test that fails once they are fixed) and
  `OperatorSmallScopeSpec` (ws-client-verification: every operator pipeline up to a depth, with
  failures injected at every user function, on the neutral interpreter and the Akka, fs2 and ZIO
  compilers; neutral / fs2 / ZIO must match the model exactly, Akka may only differ by
  `FailedFast`) and `CallSmallScopeSpec` (ws-client-verification, since 1.3.0: every
  `AsyncCall` plan up to a depth over 25 leaves and 30 operators - a throw injected at every
  kind of user function - on the `Future` interpreter and the ZIO compiler; the model is the
  outcome plus what the hooks saw, no sanctioned difference; `-Dwsclient.verify.calls.depth`,
  default 3 - 698,275 plans per interpreter, 30 s) and `Fs2PullBridgeSpec` (ws-client-fs2, an
  ordinary test, since 1.3.0: every scripted cursor of up to 4 steps - immediate or late
  elements, end, failure - under every way a run can end: complete, `take(k)`, an interrupt;
  the bridge keeps at most ONE `next()` outstanding, cancels the cursor exactly once - none if
  the run never opened it - pulls nothing after the cancel and delivers the script's elements in
  order; shown to fail on a planted second pending `next()` and on a missing cancel). Scopes: `-Dwsclient.verify.framing.maxLength` (default 5; audited at 6) and
  `-Dwsclient.verify.operators.depth` (default 2; audited at 3, about 2 minutes). build.sbt's
  `verifyKnobs` forwards every `-Dwsclient.verify.*` into the forked JVMs.
- **Lincheck model checks** - `sbt modelCheck` (a forked main in ws-client-verification, NOT part
  of `test`; about 7 minutes at the default 1000 interleavings per scenario,
  `-Dwsclient.verify.modelcheck.invocations` / `.only` / `.traceLines`): the real classes -
  `TransformPublisher`, `CursorPublisher`, `SubscriberCursor`, `AsyncBroadcastHub`, `ZioCursor`,
  `CallFiber` (a run of an `AsyncCall`, since 1.3.0) -
  under the interleavings of each scenario's threads. A scenario builds everything inside its
  body (`ThreadPerTask` as the ec, so tasks are interleaved too) and checks with `ensure`; a
  failure prints the interleaving and writes it whole to
  `ws-client-verification/target/model-check/<scenario>.trace`. Lincheck notes: a suite whose
  code legitimately loops long needs a `loopBound` (the ZIO suite: a fiber is an interpreter
  loop, and Lincheck's default bound of 50 reports it as "Concurrent test has hung") - set
  through Lincheck's Kotlin-`internal` settings entry point (`ModelChecks.check`), to be
  re-checked on a Lincheck upgrade; the `ArrayIndexOutOfBoundsException` stack traces (ASM, one
  ZIO class stays uninstrumented) and `[WARN] Failed to get object field offset` lines it
  prints are noise.
- **TLA+ specs** - `formal/tla` (PlusCal; `check.sh` runs TLC over every spec, config and
  mutant and compares each outcome with the expected one; the tools jar is fetched, not
  committed): the designs of `ZioCursor`, the `CursorPublisher` drain loop, two chained
  `TransformPublisher`s and the preflight's hand-over (`PreflightHandover`: its config
  `PreflightHandoverWindow` EXPECTS a violation - the documented window of a stream handed
  over as its caller cancelled), and (since 1.3.0) `SubscriberCursor` (the work-in-progress loop
  that serializes `request` / `cancel`, the `delivering` window), `BroadcastHub` (the ring buffer
  trimmed by the slowest consumer, registration, the first terminal event, `shutdown()`,
  `cancel()`, the refill pull) and the two races of an `AsyncCall` run - `CallTimeout` (the
  child run, the timer and a cancel of the parent race for ONE suspension; the loser's late
  outcome is reported once) and `CallTraverse` (at most `Parallelism` children, the first failure
  cancels and waits for the rest, a cancel of the parent) - each label one atomic step of the
  implementation. A change to one of those classes' synchronization changes its spec first; a new
  invariant gets a mutant that violates it. A check marked `slow` in the table of `check.sh` (a
  minute or more) runs only with `--slow` or by name. Two modelling rules the hub taught: a
  process switched off by its constant is an EMPTY process set (`\in IF WithCancel THEN {..}
  ELSE {}`) - a process idling at its end multiplied the states ninefold - and local bookkeeping
  (a loop test, a choice) shares the step of the next shared access (1.7 million states became
  104,000); TLC's SYMMETRY is unsound once a process singles out one consumer (the cancelling
  config of two consumers has none). A counterexample is first read as a fact about the model: the
  hub's first cancel deadlock was the spec cancelling a consumer before it was registered.
  See `formal/tla/README.md`.
- **Extracted Lean model of the call run loop** (since 1.3.0) - `CallModel.scala`
  (ws-client-verification, a small Scala subset: plans as first-order data, `denote`, the
  frame-stack machine `step`) is used twice: `CallTreeSpec` (plan TREES - an operator's function
  returns plans of its own - and a cancellation at the first `Gate`, on the `Future` interpreter
  and the ZIO compiler, against `denote` and the machine; exhaustive to depth 2 by default,
  `-Dwsclient.verify.calltrees.depth=3` = 895,400 plans, `.random` / `.seed` for the deep
  sample - 200,000 on the audit run) and `sbt leanExtract` (scalameta parses the file and
  translates it construct by construct into `formal/lean/WsClientProofs/Calls/Model.lean`;
  nothing outside the subset is accepted). `Calls/Proofs.lean`: `machine_correct`, for EVERY
  plan; `Calls/StackProofs.lean`: `stack_bounded` - at most `depth p` frames (the operators
  nested on the way to the leaf; continuations add nothing, so `flatMap` / `recoverWith` loops
  run on one frame: `chainRight_constant_stack`, `retryChain_constant_stack`). Guards: `sbt "leanExtract --check"` (the generated file is current) and `sbt
  "leanExtract --cases 3000"` (translation validation: the generated Lean evaluated against
  the Scala model). A change to `CallModel.scala` = `sbt leanExtract` + `lake build` in the
  same commit; the spec `hooksOk` precondition (no Gate in a hook) is for the tests only, the
  theorem needs none. Both guards were first shown to fail on a planted bug. The plan trees
  found the ZIO `timeout` ordering defect (see the AsyncCall bullet below)
- **Lean proofs** (since 1.3.0) - `formal/lean` (Lean 4.24.0, no dependencies; `check.sh` builds
  every proof and fails on `sorry` or a non-standard axiom - `Axioms.lean` lists the headline
  theorems): four pure parts - both delimiter framers, `WireFormat.encodeQueryComponent` /
  `url`, `MultipartParams`, `JsonStreamFrames.parseFrame` up to the `Json.parse` - proved
  against specs written from the scaladoc / RFC alone, for EVERY input, and ALL of them about
  the shipped Scala: `sbt leanExtract` (`ProductionExtract` for the pure objects,
  `ClassExtract` for the two imperative framer classes; scalameta) translates the named members
  into `WireFormat/Extracted.lean`, `Multipart/Extracted.lean`, `SseFrames/Extracted.lean`,
  `Framing/ByteFramingExtracted.lean`, `Framing/EngineFramerExtracted.lean` (the Scala quoted
  above each definition; a construct outside the subset fails the extraction). Trusted: the
  library prelude (`Scala.lean`, `Java.lean`, `JavaString.lean`, `WireFormat/JdkUrlEncoder.lean`
  - written from the library's docs, run against the JVM by the `lib` conformance target), the
  translators (a mistranslation breaks a proof or the end-to-end conformance), and the decisions
  named in the generated files: `Json.parse` is the free constructor `JsValue.parsed`, a `try`
  whose handlers all rethrow is its body, an `Any` is its `toString` text, `Int` / `Long` are
  Lean's unbounded `Int`, a `Bytes` / `ByteBuffer` is its content, an array read out of bounds
  is `none`, a thrown exception is its class (messages are not modelled). A new Java / Scala
  library call in extracted code needs a prelude function, an entry in `ProductionExtract.method`
  / `.static`, and a `lib` case. The framers' loops: each method takes `fuel` (a `while` is a
  recursive def over a step counter, `Failure.outOfFuel` when it runs out - the extraction decides
  nothing about termination); `Framing/ByteFramingRefinement.lean` / `EngineFramerRefinement.lean`
  prove the extracted code equal to the hand-written `*Model.lean` the older proofs
  (`ByteFramingProof`, `EngineFramerProof`, `Theorems`) are about, function by function, and
  `Framing/ExtractedTheorems.lean` restates the headline theorems about the extracted code
  (plus `*_never_outOfFuel`: the stage's `fuelFor` is enough). CHECKED mode (since 1.3.0): each
  framer is extracted a second time with every Java failure a step of `Except` - every `Int` /
  `Long` operation (`i32` / `i64`: `intOverflow` where Java wraps), array read, `copyOf` /
  `copyOfRange`, `arraycopy`, `new Array` and array `++` (`ByteFramingChecked`,
  `EngineFramerChecked`; operands are hoisted before their use, a `&&` / `||` keeps its
  short-circuit) - and `ByteFramingSafety` / `EngineFramerSafety` prove it EQUAL to the unchecked
  code under the invariant `Ranges` (offsets ordered and non-negative, lengths at most
  `Int.MaxValue - 8`) and the input bound: `byteRunC_eq` / `engineRunC_eq` - no overflow and no
  array exception for any input of at most `Int.MaxValue - 8` bytes, so every unchecked theorem
  holds for the Java code. The prelude's checked operations (`Java.readChecked`,
  `copyOfRangeChecked`, ... `Scala.int32?`) run against the JVM in the `lib` conformance target;
  its first run found the JDK's check order (`copyOfRange` reports `from > to` before a bad
  `from`). What stays hand-written is what RUNS the framers: `Framing/ExtractedDrivers.lean` (`ByteFraming.delimiter`'s stage, the
  engines' `TransformPublisher`), PINNED to its Scala (`formal/lean/pins.txt`, a hash of each
  member's tokens; `leanExtract --check` fails on a change - re-read the driver, then
  `leanExtract --pin`). `sbt leanConformance` (a forked main in ws-client-verification, NOT part
  of `test`; `-Dwsclient.verify.lean.cases` / `.seed` / `.only` / `.exe`) runs the shipped code
  and the extracted Lean on the same random cases: 20,000 per target by default (framing, url,
  multipart, frame, lib), outputs identical. The framing target runs the shipped STAGES, not
  just their framers: `ByteFraming.delimiter` on the neutral interpreter, Akka, fs2 and ZIO
  (neutral is the reference, fs2 / ZIO must be identical, Akka identical or - on a failure - a
  prefix with the same ending: its stages fail fast) and the engines' framer inside a real
  `TransformPublisher` with a collecting `Flow.Subscriber` - so the two hand-written drivers are
  checked against the shipped stage code too. A change to an extracted method = `sbt leanExtract`
  + `lake build` in the same commit (a framer change that alters behavior fails the refinement
  proofs: update the model and proofs); to a pinned driver member = driver + `--pin`. See
  `formal/lean/README.md`.

CI runs the last three in a job of their own (`verification`; first run on GitHub 2026-11-11:
13 minutes on the hosted runner, tools-jar download included). The `test` job takes about 20
minutes there; tests whose run time depends on the shared `ExecutionContext.global` need
generous timeouts (the fs2 100,000-element concat run: 1 s locally, over 15 s on the runner).

#### State of the formalization (2026-11-27) - continue from here

The README's "Verification" section holds the proved statements and a generated table of how
many shipped lines each layer is about (`formal/coverage.py`, standard library only: units are
files or members found by regex - a unit that moves makes it fail, update its row; `--write`
regenerates the block between the `verification-stats` markers, never edit it by hand; a plain
run checks it and is NOT in CI - every edit of a listed unit changes a line count, so
regenerate before a release or after a change to the verified units). The numbers live in the
README block only - never copy them into another file (they drift). A unit is found by its
first line: a unit that grows, or a member added to a class row (the framers), is counted
without notice - re-read the rows when the verified code changes.

Last full run (20 cores, JDK 17), everything passes: small-scope specs at the default scopes
(framing about 130,000 cases, 5 s; operators 38,740 pipelines per backend, 20 s) and at the
audit scopes (framing length 6: about 590,000 cases; operators depth 3: 364,164 pipelines per
backend, 2 minutes - manual, not in CI); calls 698,275 plans per interpreter (30 s);
Lincheck 36 scenarios x 1000 interleavings (the 25 of 1.2.x: 398 s; the 9 of a call's run: 87
s; the 2 of the neutral preflight: 7 s);
TLC 36 configurations + 41 mutants, about 10 minutes, 18 with `--slow` (state counts in
`formal/tla/README.md`); the fs2 pull bridge small-scope spec 3 s;
Lean (2026-11-27): 54 headline theorems, standard axioms only, build from scratch 30 s; the
conformance check 5 targets x 500,000 cases (framing 313 s - four backends and the engines' stage -, url 17 s, frame 10 s, multipart 6 s,
lib 3 s), the default 5 x 20,000 about 50 s; `leanExtract --check` covers the call model, the
five extracted pieces and the two pins; the call plan trees: 895,400 plans of depth 3 +
200,000 random deep ones per interpreter and for the machine, 76 s.

Coverage per subject (`-` = nothing):

| Subject | Small-scope | Lincheck (scenarios) | TLA+ | Lean (proof + conformance) |
|---|---|---|---|---|
| `ByteFraming.delimiter`, `DelimiterFramer` | `FramingSmallScopeSpec` (2 pinned edges) | - | - | both = `chunkSpec`; the 2 edges are the only differences from the model; EXTRACTED from the shipped Scala and proved equal to the model, loops never out of fuel; extracted again with every Java failure a step of `Except`: no `int` overflow, no array exception (`byteRunC_eq`, `engineRunC_eq`) |
| operators on neutral / Akka / fs2 / ZIO | `OperatorSmallScopeSpec` (20 sources, 44 operators) | - | - | - |
| `TransformPublisher` (two chained) | - | 5 | `TransformChain`: 4 configs + `Legacy`, 3 mutants | - |
| `CursorPublisher` | - | 4 x sync / async cursor, + 1 with `SubscriberCursor` | `CursorDrain`: 2 configs, 4 mutants | - |
| `SubscriberCursor` | - | 2 x sync / async cursor, + the one above | `SubscriberCursor`: 6 configs, 7 mutants | - |
| `AsyncBroadcastHub` | - | 5 | `BroadcastHub`: 11 configs (3 slow), 8 mutants | - |
| `ZioCursor` | - | 2 (loop bound 100,000) | `ZioCursor`: 1 config, 2 mutants | - |
| the fs2 pull bridge (`Fs2Compiler.cursorStream`) | `Fs2PullBridgeSpec` (every scripted cursor of up to 4 steps x full / `take(k)` / interrupt; planted bugs fail it) | - | - | - |
| `AsyncCall` (`CallFiber`, `ZioCallCompiler`) | `CallSmallScopeSpec` (25 leaves, 30 operators, 2 interpreters); `CallTreeSpec` (plan trees + a cancel at the first gate, 2 interpreters + the machine) | 9 (cancel / timer / traverse failure vs completion and vs a parent cancel; a race; a stream fold; `fromCall`'s cursor) | `CallTimeout` (the timeout race, 3 configs, 6 mutants), `CallTraverse` (4 configs, 7 mutants), `ZioTimeoutWait` (2 configs, 2 mutants) | `machine_correct`: the run loop's frame-stack machine ends with `denote`, for every plan, and `stack_bounded`: never more frames than the plan's nesting depth - the model EXTRACTED from the Scala the tests run |
| the neutral preflight (`NeutralRunner.startPreflight`) | - | 2 (a cancel racing the first element / the start: nothing held) | `PreflightHandover`: 2 configs (1 expected violation: the documented window), 2 mutants | - |
| `WireFormat.encodeQueryComponent` / `url` | - | - | - | = RFC 3986 for every text; a strict reader takes back the params (base without `#`); EXTRACTED from the shipped Scala |
| `MultipartParams` | - | - | - | = WHATWG encoding; a value never leaves its parameter; backslash vs RFC 9110 shown; EXTRACTED from the shipped Scala |
| `JsonStreamFrames.parseFrame` | - | - | - | = the line rules (fast path, joined-content search) for field prefixes without CR / LF / leading `:`; EXTRACTED from the shipped Scala |

What a pass does NOT say (the known gaps, most valuable first):

1. The operator spec observes only elements + end (`Completed` / `Failed`): not cancellation
   from outside, not how often termination hooks run, not demand (read-ahead), not timing. Its
   scope has no `via(pipe)` / `zipVia`, `concurrently`, `preflight`, `guaranteeCase`, hub or
   publisher leaf. Next: a second observation - (elements, end, hook calls) under a cancel
   after k elements - on the same scope.
2. The hub and the cursor specs are small: `BroadcastHub` has at most 2 consumers and 4
   elements (a two-slot buffer only in `BroadcastHubBuffer`, slow), `SubscriberCursor` 3 - 6
   elements; the configurations that add an outside `shutdown()` / `cancel()` to TWO consumers
   are `slow` (2.9 and 2.2 million states - no SYMMETRY since 2026-11-30: it is unsafe with the
   liveness property) and have one `next()` per consumer, a single consumer has two. Their
   liveness is `AllDone` + deadlock freedom, with weak fairness of every process. Steps merged
   or left out, from the 2026-11-30 review (each a place a race could hide): `SubscriberCursor`
   D3 reads `cancelPending` and takes `pendingRequests` in one step, and a throwing `request`,
   a rejecting `ec` and `failBeforeSubscription` are not modelled; the hub's PU2 folds
   `Cursors.pull` into the locked step and Q5 runs the refill inline; `CallTimeout` D1 merges
   the child's cancel check with `LateScope.enter` and models one Future and one scope;
   `CallTraverse` does not model `f` running for a launch that is then refused. Review
   history: the first `CallTraverse` assumed "the children ended" on the cancel path instead
   of checking it, which hid a real defect (fixed, `CallTraverseM6`); `check.sh` reported a
   mutant whose patch no longer applied as passing (fixed: it fails, and an `invariant:<Name>`
   outcome names the invariant).
3. Nothing ties a TLA+ label to the code but review, and Lincheck checks no liveness. Each
   spec'd class has model-check scenarios for the same races - keep that pairing for every new
   spec (a spec without a model check of the real class, or the reverse, is half a result).
4. The Lean proofs are about the shipped code through the extractors and a library prelude: what
   stays on trust is the prelude (checked against the JVM by sampling), the translators (their
   output is checked end to end by sampling, and a mistranslation that changes a modelled
   property fails a proof), the decisions named in the generated files, and the hand-written
   stage drivers of the framers (`ExtractedDrivers.lean`, pinned: a change fails the pin check,
   the link is sampled by the conformance check). The pins are `ByteFraming.delimiter` and
   `TransformPublisher` only: how each backend runs a `stateful` node and the engines'
   transformer plumbing are unpinned (conformance sampling only). `parseFrame`'s JSON parse and its error
   mapping are not modelled; Java strings with unpaired surrogates are outside the text
   models. The framers' `Int` arithmetic and array accesses are proved safe (the checked
   extraction) for inputs of at most `Int.MaxValue - 8` bytes IN TOTAL - and every framer
   theorem takes that bound: a long-lived stream past 2 GiB is outside the proofs, although
   both framers compact their buffer (proving the bound on the buffered bytes instead is
   open). `Bytes` is modelled as its content (offset 0): `arraycopy`'s source bounds for a
   sliced chunk are not checked. The pure pieces work on texts
   and need no arithmetic bound; `concatChecked`'s overflow branch (two arrays beyond
   `Int.MaxValue` together) is untestable - the allocation fails first. A multipart name with a backslash goes out as it is (as browsers
   send it), which an RFC 9110 quoted-string reader takes as an escape (proved witnesses in
   `Multipart/Proofs.lean`) - a behavior decision, left open.
5. `AsyncCall`: the linear small-scope spec observes outcome + hook calls only; `CallTreeSpec`
   adds trees and ONE cancellation (the run parked at its first gate) - no cancel racing a
   step, no timing, no `traverse` / race / stream in the trees. Its model-check scenarios are 8
   races of one run and its streams (the timer one found the lost late outcome before
   release); `CallTimeout` and `CallTraverse` (TLA+) specify the suspension hand-over
   (`Racing` / `ChildEnded` / `TimedOut`, the `LateScope`, a cancel before the suspension
   exists), the loser's late outcome and the traversal, with mutants. There is no Lean model of
   the concurrent parts (the sequential fragment and one cancel are proved), and the specs do
   not model the cancellation of a child that is itself a stream or a nested timeout. The
   hand-over of a preflight's stream as its call is cancelled has specs of its own (since 1.4.0:
   `CallPreflightHandover`, `ZioHandOver`).
6. Not modelled or model-checked: the fs2 pull bridge is covered by its small-scope spec only
   (the bridge is sequential - at most one outstanding `next()` by construction - and its
   cancel is the neutral cursor's), the blocking cursor (reads on the pool vs cancel vs
   `close()` exactly once), the Akka / Pekko stages (`NestedStreamsLogic`, `CursorSourceStage` - actor-confined, but their async
   callbacks are not), `StreamedBody.of`, and the jdk engine's `IdleTimeoutPublisher` /
   `DeadlineBodySubscriber` / `BoundedBodyReader`.
7. The framing spec's two pinned edges are real divergences from the scaladoc model, allowed
   in `classify` - and, by the Lean proof, the only ones. Fixing both framers together (then
   dropping the allowance, and the margin hypothesis of the Lean theorems) is open.
8. Scopes: TLC configurations are 2 - 3 elements / calls per thread (the largest, 4 million
   states, takes two minutes); Lincheck's 1000 interleavings per scenario is a sample, not a
   bound (the two historical bugs - the 1.1.5 transform deadlock, the hub's shutdown race -
   showed within 10 s).

Conventions when adding to a layer: a small-scope model is written from the scaladoc / RFC
text ALONE, never from the code, and every allowed divergence is named in the spec and pinned
by a test that fails once it is fixed; a Lincheck scenario is first shown to FAIL on the bug it
is for (revert the fix locally, or run it against the last release jar); a TLA+ invariant gets
a mutant, and an invariant TLC rejects is first read as a fact about the class (see
`CancelCompletes` in the README) before the spec is weakened; never put an exact state count
of a counterexample run into a doc (it varies per run); a Lean spec is written from the
scaladoc / RFC alone, extracted code is the shipped Scala (`leanExtract`; a hand-written part
that mirrors Scala - the framers' stage drivers - follows it line by line and is pinned), every
model and extraction gets a conformance
target that is first shown to fail on a bug planted in the Scala code, and a divergence from
the spec is a theorem (proved the only one, or shown by a computed witness).

## Dependencies and vulnerability scan (since 1.3.0)

- `sbt +dependencyExport` (`project/DependencyReport.scala`) writes every PUBLISHED module's
  resolved runtime dependencies per Scala binary version to `target/dependency-report/`;
  `security/dependencies.py` (Python 3, standard library only) reads them, adds what jars
  BUNDLE under their own name, renders the README section (between the `dependency-matrix`
  markers: badges, summary, matrix) and `docs/dependencies.md`, and queries OSV.dev. Plain run
  = the check; `--write` regenerates; `--offline` skips the scan; `--reports DIR --no-tables`
  scans another tree's export (a release); `--badges DIR` writes the badge files. Exit codes:
  1 an advisory that is not accepted, 2 the repository needs an update (tables, a stale
  accepted entry, a bundling jar without a rule), 3 the scan could not run (OSV.dev, retried).
- Bundled libraries: Play WS's shaded AsyncHttpClient + Netty are read from the jar
  (`ahc-version.properties` / `io.netty.versions.properties`, the Netty artifacts from the
  relocated packages), embedded `META-INF/maven` metadata too; everything else is a `BUNDLES`
  rule per carrier VERSION in the script, taken from the carrier's build (Akka / Pekko
  `protobufJavaVersion`, play-ws `oauth`, jackson-core's shaded fastdoubleparser; a vendored
  source copy has version None - listed, unscannable). The check is FAIL-CLOSED: a jar with
  classes under `shaded` / `shadow` / `relocated` / `repackaged` / `thirdparty` / `vendor` /
  `protobufv3` and no rule fails it (that is how jackson-core and pekko-http-core were found)
  - a dependency upgrade that brings a new carrier version needs its rule looked up. Never
  guess a bundled version: Akka 2.6.20 shades protobuf-java 3.16.1, not what memory says.
- OSV names: an advisory for a Scala library is filed per Scala suffix, not always for all
  (akka-http-core 10.2.6: 2 under `_2.13`, 1 unsuffixed, 0 under `_3`) - the script queries
  every variant (`query_names`) and follows `next_page_token`.
- The `Vulnerability scan` workflow: daily (cron), and on pushes to main / pull requests that
  touch the build, the script, the README or docs/dependencies.md. It scans main and - from
  1.3.0 on, when a release carries the export task - the latest release tag (what users
  install; against main's accepted list). Only exit code 1 opens or updates the issue
  "Vulnerability scan: new advisories" (never in a pull request). On main it force-pushes the
  badge files to the orphan branch `security-status` (the README badges are shields.io
  endpoint badges reading them; they show "resource not found" until the first run on main).
  Scheduled workflows pause after 60 days without repository activity.
- A new advisory: upgrade the dependency first. Accept only when no usable fixed version
  exists, with a `status` - `unreachable` (the vulnerable code is never used: say why, and
  name the test that pins it where a test can - "the engine opens no WebSocket" has none),
  `mitigated` (closed in ws-client's own code), `residual` (NOT
  closed: what it takes, and the way out) - never accept on the advisory's title alone: read
  it, check the code path, and where it could reach a client, test it (`TestServers`
  `lineBreakInjection`, `connectRequestHead` came from that triage). An entry covers exactly
  its artifact, versions and ids.
- After ANY dependency change (a version, a new module, a Scala version): `sbt
  +dependencyExport`, then `security/dependencies.py --write`, and commit README.md and
  docs/dependencies.md with it - the workflow fails otherwise.
- State 2026-11-20: 230 artifacts; 8 advisories accepted, all unreachable: 4 in AsyncHttpClient
  2.16.1 (the newest 2.x, shaded by Play WS 2.2.18 / 3.0.14; fixed only in the 3.x line Play WS
  cannot use - cookie store, WebSocket, `Realm` logins: all unused) and 4 in Akka's shaded
  protobuf-java 3.16.1 (no remoting). Up to 2026-11-19 there were 56: the Akka flavor on Scala
  2.12 / 3 ran on Play WS's old shaded AHC / Netty - replaced by the 2.2.18 jar (the maintainer's
  decision: upgrade the bundled jar, do not work around an advisory in code - a start-up
  guard for the one residual advisory was rejected in favor of it).

## Documentation layout

- `README.md` is the landing page only: overview chart, the backends and stream-abstractions
  tables, installation, quick start, the short "Good to know" list, the generated dependency
  matrix with the vulnerability-scan badge (the user asked for it there, 2026-11-19 - never
  edit it by hand; the scan badges in the top badge row and the "Scanned every day" line
  below the feature list point to it), the "Post-quantum TLS" section (asked for there,
  2026-12-03: the Java versions, the strict no-fallback settings and what to know before
  setting them - `docs/compatibility.md#post-quantum-tls` stays the complete reference, so
  whatever the README says about it is there too) and the Documentation table.
  Its badge and dependency snippets stay at the RELEASED version until the next one is on Maven
  Central.
- Topic pages live in `docs/` (`engines.md`, `sites-and-requests.md`, `streaming.md`,
  `calls.md`, `architecture.md`, `compatibility.md`, `verification.md`, the generated
  `dependencies.md`): a new behavior or caveat goes to
  its topic page, never back into the README. Every page opens with a title, the back link to
  the README and a lead paragraph.
- Release notes go to the root `CHANGELOG.md` (newest first; behavior changes and upgrade notes
  per version), not into the README.
- Charts are Mermaid blocks (GitHub renders them): quote every node / edge label, and re-check
  that a changed block still parses.
- The README's overview chart is an image, `docs/images/overview.svg` (hand-written SVG on its
  own white card, so it reads in dark mode; GitHub's Mermaid widget was too heavy for the
  landing page) - edit the SVG and look at a rendering of it.

## Key Dependencies

- Play JSON - JSON serialization/deserialization
- Play WS Standalone - HTTP client
- Akka Streams - Reactive stream processing (in `ws-client-core-akka` and downstream)
- Akka HTTP - WebSocket and SSE support (streaming module)
- scala-logging - Logging via the SLF4J API only. No logging BACKEND is published (logback is
  test-scope): a backend would hijack the host's logging, and logback's no-config default is
  DEBUG, under which Play's shaded AHC logs complete request headers incl. `Authorization`
- Jackson - declared directly in core and json-repair (overriding the 2.11.4 that play-json pins)
  so consumers resolve a patched line; its `StreamReadConstraints` bound nesting depth and
  string/number length on every parse
- Bouncy Castle (ws-client-zio-http) - declared directly at 1.86 like Jackson: zio-http's
  compile dependency netty-pkitesting pulls 1.84 (CVE-2026-8763, CVE-2026-13506 - the client
  never uses it); bcprov / bcpkix / bcutil must share one version
- ScalaTest - Testing framework (test scope)

## Common Development Patterns

### Creating a WS Client
```scala
import io.cequence.wsclient.domain.{SiteBinding, WsRequestContext}
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.service.ws.PlayWSClientEngine
import akka.stream.Materializer
import scala.concurrent.ExecutionContext

implicit val materializer: Materializer = ???
implicit val ec: ExecutionContext = ???

// site-stateless engine on a caller-owned environment (or use WSClientEngineRegistry() for discovery)
val engine = PlayWSClientEngine(TransportSettings())

// the site rides on every call
val site = SiteBinding("https://api.example.com", WsRequestContext())
```

### Making Requests
Engine-level calls are `*Rich` and take the `SiteBinding` first:

```scala
// Simple GET
engine.execGETRich(site, endPoint = "users", params = Seq("id" -> Some(123)))

// POST with JSON body
engine.execPOSTRich(
  site,
  endPoint = "users",
  bodyParams = Seq("name" -> Some(Json.toJson("John")))
)

// Rich response with error handling
engine.execGETRich(
  site,
  endPoint = "users",
  acceptableStatusCodes = Seq(200, 404)
).map { response =>
  response.response match {
    case Some(resp) => // Success
    case None => // Handle non-acceptable status
  }
}
```

Services extending `WSClientWithEngineBase` hold their `SiteBinding` once and expose the
site-less, endpoint-first variants (`execGET`, `execGETRich`, ...) shown in the Rich Response
Pattern section.

### Using Service Adapters
Service adapters are applied via the `ServiceBaseAdapters` trait pattern. Extend your service with this trait and compose adapters:

```scala
// Round-robin across multiple backends
val service = roundRobin(service1, service2, service3)

// Add logging
val loggedService = log(service, "MyService")
```

## Scala Style - Pragmatic Principles

Readable, pragmatic Scala: plain OO (traits, classes, encapsulation) where it models the problem,
plain FP (immutable data, pure functions, `Option` / `Either` / `Try`, collection combinators) where
it reads well. Every abstraction must pay for itself - no monoid / type-class towers, no
tagless-final `F[_]`, no transformer stacks, no symbolic operators. Project rules above and below
win where they are more specific.

**Design**
- Least power: a plain method or function, then a case class, a sealed trait, a class, a trait
  hierarchy - an implicit or type class last. Generalize only for a second real use.
- Decompose by the axis of change: a closed set of alternatives is a sealed trait matched
  exhaustively (no `case _` on our own sealed types); an open set of implementations (engines,
  providers, adapters) is a trait with dynamic dispatch / SPI discovery.
- Small single-concern traits, concrete classes at the leaves, composition and constructor
  parameters over inheritance and cake wiring; abstract members are `def`s.
- Immutable data, pure decision logic (parsing, framing, encoding, error classification); I/O,
  clocks, logging and mutation at the edges. Mutable state is private and its owning thread or
  lock is stated. While-loops / arrays / `null` only on inherently hot paths (framers, cursors),
  encapsulated and commented.
- Data: `final case class` for plain data; a plain final class with a companion `apply` for
  public types that may grow (MiMa); `Option`, never null fields; covariant producer types.
- Reuse before writing: core helpers first (`EngineSupport`, `WireFormat`, `MultipartParams`,
  `JsonStreamFrames`, ...); logic a second engine needs moves to core as `private[wsclient]`.

**Library API** - everything public is a MiMa obligation after a release
- Smallest surface: helpers `private` / `private[wsclient]`; explicit result types on public /
  protected members and implicits; public parameter names are API.
- Never change a published signature in place: add an overload / forwarder (TransportSettings
  shows the shim for a case-class field); MiMa against the previous release decides. A method
  added to a published TRAIT must not call `super.method(...)`: the compiler puts a synthetic
  abstract super accessor on the trait, which classes compiled against the previous release
  do not implement (MiMa: `ReversedMissingMethodProblem`) - spell the default out instead.
- Scaladoc opens with a one-sentence summary; extension points state implementer obligations
  (thread safety, ownership / `close()`, call-once). Comments say why, not what.

**Errors and concurrency**
- `Option` for absence, `Either` / a small sealed result for outcomes callers branch on, a failed
  `Future` with a `CequenceWSException` subclass for transport / HTTP failures; no sentinels.
- A `Future`-returning method never throws synchronously (`Future.failed`, or build the request
  inside the future).
- Catch `NonFatal(e)` or specific types - `case e: Throwable` only to rethrow unchanged.
  `Option(javaValue)`, never `Some(javaValue)`; no unguarded `.get` / `.head` / `.reduce`.
- Take an implicit `ExecutionContext` (never `global` in library code); never block in a future or
  callback (`blocking {}` or a dedicated pool); `Await` only in tests. A `Promise` only to bridge
  callback / Reactive Streams APIs. Deadlines with `System.nanoTime`.
- One synchronization strategy per piece of state; never call foreign code (user functions,
  subscribers, subscriptions) while holding a lock.
- Implicits only for ambient context (`ExecutionContext`, `Materializer`, `AsyncScheduler`);
  domain values (`SiteBinding`, `TransportSettings`) stay explicit; implicit conversions only in
  opt-in objects imported by name (`SourceConversions`).

**Code shape**
- Expressions over statements; a combinator chain of more than about 3 steps gets a named
  intermediate; `for` for nested flatMaps; a plain `match` / local loop over a clever fold.
- No `return` inside a lambda or callback; `@tailrec` on intended tail recursion.
- Shared sources stay Scala-2 syntax Scala 3 accepts (no `given` / `using` / `enum` /
  `extension`); version-specific code lives in `scala-2` / `scala-3` dirs.
- Naming: no `get` prefix; `()` on side-effecting zero-arg methods; words, not symbols; public
  names must not clash with Akka / Pekko / ZIO / fs2 names a user imports next to ours.
- Tests: intercept the most specific exception; synchronize with latches / bounded waits (a sleep
  only to open a race window); behavior every engine shares is one testkit scenario.

Distilled (2026-11) from the Scala Style Guide, the Scala 3 Book, "Binary Compatibility for
Library Authors", Effective Scala, the Databricks Scala Style Guide, Li Haoyi's "Strategic Scala
Style" and Odersky's "Lean Scala".

## Important Notes

- The library uses Play JSON (`JsValue`) as the JSON representation
- All async operations return `Future[T]`
- `ws-client-core` has zero Akka dependencies; all Akka types are in `ws-client-core-akka`
- Engines are SITE-STATELESS: `TransportSettings(timeouts, proxyURL)` is client-level (per
  engine); everything site-specific rides in the per-call `SiteBinding(coreUrl,
  requestContext, recoverErrors, requestContextFun, label)`. `WsRequestContext` carries only
  per-request data (authHeaders, extraParams). Timeouts are deliberately NOT overridable per
  site - engines stay fully stateless (no per-config client caches); a service needing
  different timeouts uses its own engine - cheaply, via `engine.copy(transportSettings,
  reuseExecContext = true)`: the copy builds its own HTTP client but reuses the original's
  actor system/materializer/EC (close the env-owning original after its copies);
  `reuseExecContext = false` spins up an owned daemon system (discovery-created engines only). Engines resolve `Timeouts` per field (missing
  fields fall back to defaults - a partially-specified `Timeouts` never disables the request
  timeout)
- Query-param encoding contract: every engine takes raw keys and values (`params` and
  `WsRequestContext.extraParams`) and percent-encodes them - the Play engines since 1.1.5
  (`PlayWSClientEngine.encodeQueryComponent`, RFC 3986: `%20` for a space), the jdk engine
  RFC 3986 too since 1.2.0 (`WireFormat.url`; form encoding, `+`, up to 1.1.5). Up to 1.1.4 the Play engines passed them verbatim: a `#`
  cut the query off (for example, in the ID `doc#0`), `&` / `=` split a
  value. A query written into the endpoint string is not a parameter - the caller encodes it.
  The Play engines send it byte for byte, which preserves the query in a signed request; sttp / pekko-http / zio-http
  re-encode it (`a%2Fb%20c` goes out as `a/b+c`, zio-http `a%2Fb+c` - pre-existing). zio-http
  also re-encodes the PATH: `URL.decode` stores decoded segments and zio-http's Netty encoder
  (`URL.encodeHttpPath`) re-encodes each one, keeping only unreserved, `*`, `:`, `@` - every
  sub-delim (`!$&'()+,;=`) goes out %-encoded; zio-http 3.11.6 has no public way to send a raw
  path (documented, `wireUrl` reports it). Covered
  on every engine by the shared testkit scenario `TestServers.queryEncoding`; the Play specs
  pin the endpoint query's bytes
- `TransportSettings.proxyURL` ("host:port" or "scheme://host:port", port required; only
  host + port are used - always a plain HTTP proxy, scheme / credentials / path ignored) is
  honored by the Play/jdk/sttp/zio-http engines (zio-http tunnels via CONNECT but resolves the
  target host through local DNS); pekko-http warns and ignores it (CONNECT-only proxy
  support). A proxy is a property of the shared client - all engines bound to one transport
  share it
- `SiteBinding.recoverErrors` is composed with the engine's default normalization via
  `SiteBinding.resolveRecoverErrors` (on every creation path) - user recovery sees Cequence
  exceptions for recognized transport failures (portable across engines)
- `SiteBinding.requestContextFun` re-evaluates the request context per request on every
  engine (token refresh etc.); engines read the context exclusively via
  `site.requestContextFn` - exactly ONCE per request, so its headers and query params come
  from the same evaluation. Client-level settings (connect timeout, proxy; all timeouts on
  Play) are captured once at construction/first use
- Streaming: every engine checks the HTTP status BEFORE exposing a streamed body - a non-2xx
  status fails the stream with a `CequenceWSHttpStatusException` - a `CequenceWSException`
  subclass (`EngineSupport.streamErrorMessage`,
  "<svc>: HTTP <status> - <start of body>"), reading at most `EngineSupport.MaxErrorBodyBytes`
  (4 KiB) of the error body within 10 s or the request timeout (core `BoundedBodyReader` for
  `Flow` bodies, core-akka `StreamErrorBody` for `Source` bodies). The failure is a
  structured `CequenceWSHttpStatusException(statusCode, body)` (message unchanged since 1.1.0);
  services classify it with their own `handleErrorCodes` via `WSClientBase.mapHttpStatusErrors`
  - automatically in the service-level `execJsonStream` / `execRawStream` of
  `WSClientWithEngineOutputStreamingBase` (core-akka, generated to core-pekko), or with
  `.mapError(mapHttpStatusErrors)` on engine-level calls. The default `handleErrorCodes` of
  non-streamed calls throws the same structured exception. The akka/pekko `handleException`
  (shared core-akka `StreamFailures`, used by the Play stream and pekko-http engines) passes
  library exceptions through unwrapped. SSE comment lines (keep-alives such as
  `: processing` or a bare `:`) and blank frames are ignored by the
  shared `JsonStreamFrames.parseFrame` (result `Skip`, since 1.1.3 - a comment-only frame used to
  fail the stream as non-JSON) on every engine. An SSE event is a frame with a line STARTING with
  `data:` (with or without the space after the colon; never matched mid-line): its comment lines
  are dropped, CR / CRLF line breaks are normalized, the payload is everything after the prefix;
  a frame without such a line is a raw payload (array framing) parsed as is after its
  leading comment lines; `[DONE]` is matched after trim. Still
  frame-level, not a full SSE parser: multi-line `data:` events are not joined, field lines after
  the data line are not dropped, and the frame delimiter stays `\n\n` by default (servers that
  terminate events with `\r\n\r\n` need `framingDelimiter = "\r\n\r\n"`)
- Repeated header NAMES keep every value on every engine (since 1.2.1; covered by
  `TestServers.repeatedHeaders`): sttp adds each repeat with `DuplicateHeaderBehavior.Add` (its
  default `header(k, v)` REPLACES), zio-http joins them into one field (`joinRepeated`: `, `,
  `; ` for Cookie - its Netty conversion `set`s every name but a few response headers). Up to
  1.2.0 both sent only the last value for repeated feature-flag headers. EXCEPT
  Content-Type, single-valued: last value wins on every engine (jdk `setHeader`, pekko-http
  `.lastOption`, sttp Replace - its JDK backend sends only the FIRST Content-Type -, zio-http
  `joinRepeated`, Play keeps only the last before `addHttpHeaders` - Play WS uses the FIRST, so
  up to 1.2.0 the site's won there), so a per-call value overrides the site's; and a name's FIRST caller value
  replaces a library default (sttp's basicRequest `Accept-Encoding: gzip, deflate`). Covered by
  `TestServers.headerOverrides`. A joined `Authorization` (zio-http) vs two lines elsewhere:
  both as given - not normalized
- Failure messages describe message-less exceptions from the cause chain on every engine
  (`ThrowableUtil.describe`, since 1.2.1: jdk, zio-http, Play, pekko-http, core-akka
  `StreamFailures`; sttp applies it to the transport cause below its wrapper - never to the
  wrapper, whose message carries the URI). java.net.http's `ConnectException` /
  `UnresolvedAddressException` have no message (jdk said "null" up to 1.2.0). A refused
  connection is NOT uniform: Play / pekko-http / zio-http / jdk fail with a `ConnectException`
  (or a wrapper) - jdk re-throws a described `ConnectException` with the original as cause, so
  a site's `recoverErrors` matching `ConnectException` keeps working (do not normalize it into
  a `CequenceWSException` without a typed subclass for every engine) - sttp with a
  `CequenceWSException`; jdk streams with a `CequenceWSException` ("Cannot connect", cause set).
  `TestServers.connectionFailures` checks the messages and the unknown-host type
- jdk `requestUri` rejects a URI without a host (a `_` in the host name makes it registry-based)
  or without an http / https scheme BEFORE `HttpRequest.newBuilder`, whose own
  IllegalArgumentException quotes the whole URL ("unsupported URI <url>", query params
  included)
- Form fields: repeated keys keep every value on every engine (`EngineSupport.groupValues`,
  never `.toMap`); multipart files go out under their BASE name (`FilePart.filenameAux`) unless
  a display name is given. Caller-supplied `Content-Disposition` values (data-part names, file
  keys, file names) are encoded by core `MultipartParams` (`"` / CR / LF -> `%22` / `%0D` /
  `%0A`, since 1.1.4) on every engine: the hand-built bodies (`MultipartBodyBuilder`,
  `PlayWSMultipartWritable`) via `FilePart.name` / `filenamePart` / `dataPartName`; the native
  sttp / zio-http / pekko-http renderers get `MultipartParams.escape`d names (none of them
  escapes CR / LF; pekko-http drops the header instead). The one exception: pekko-http FILE
  names go out raw - pekko-http renders them itself, `?` per unsafe character plus an RFC 5987
  `filename*` (so servers see a different file name there than on the other engines). A
  data-part name that is a token stays unquoted (bytes as before). Covered on every engine by
  `TestServers.multipartInjection`. `FilePart.extension` (the default content-type lookup) is
  the part after the last dot - empty for a name without a dot (`split('.').last` made such a
  name its own extension: a file named `pdf` went out as `application/pdf`), after a trailing
  dot, and for a name of only dots (`.last` threw there)
- A remote value never enters a message whole: `JsonUtil.JsonOps.asSafe` renders a mismatching
  JSON only as `jsonExcerpt` (compact, at most 500 chars, nesting below 16 levels elided) and
  once (its own `CequenceWSException` is not re-wrapped). Up to 1.1.4 it pretty-printed the
  whole value twice - text growing with size x depth: a 643 KB response exhausted a 512 MiB
  heap. Never interpolate `Json.prettyPrint` / `Json.stringify` of a whole remote value
- Timeouts bound the response BODY on every engine: java.net.http's `HttpRequest.timeout` stops
  at the response headers, so the jdk engine wraps `ofString` in `DeadlineBodySubscriber`
  (the rest of the `requestTimeout` budget; cancels the body subscription - which closes the
  connection - and fails with `HttpTimeoutException`) and bounds streams with
  `IdleTimeoutPublisher` (`readTimeout`, default `requestTimeout`; counts only while the
  subscriber has demand, so slow consumers and long healthy SSE streams are fine); the sttp
  engine reads the body itself (`asStringWithDeadline`: closes the stream at the deadline, the
  read marked `blocking`). Up to 1.1.4 a body that stalled after the headers hung jdk / sttp
  calls forever (sttp also parked a global-EC thread). Shared daemon timer:
  `EngineSupport.deadlineScheduler`. Covered on every engine by `TestServers.stalledBody`
  (pekko-http: the stream part is not checked - pekko's own client idle-timeout, 60 s, bounds
  it, not `readTimeout`)
- pekko-http: a response that arrives after `requestTimeout` is ABORTED (entity cancelled,
  connection closed), not drained (up to 1.1.4 `discardBytes` read a late SSE generation to
  its end, holding the pool slot). The per-host pool is sized for a shared multi-site engine
  (`PekkoHttpWSClientEngine.sizedForApiUse`: max-connections 1024 / max-open-requests 2048,
  each only while still at pekko-http's reference default - pekko's 4 let one site's slow
  calls queue every other site). Residual, by pekko-http's design: a request still queued for
  a connection (beyond max-connections in flight to one host) cannot be withdrawn and is sent
  after its caller timed out. Same-system copies share per-host pools (keyed by host +
  settings)
- A proxy's non-200 reply to CONNECT fails the request on the Play engines
  (`PlayWSClientEngine.ConnectReplyGuard`, added to every AHC channel by `channelInitializer`
  together with the bounded inflater - both flavors). Only a 200 establishes a tunnel; up to
  1.1.4 any other reply was taken as the https site's own response (a forged 202 + body
  accepted as success). Covered by `TestServers.proxyConnectReply` (Play, jdk, sttp, zio-http)
  and `connectTunnel` (Play: a real 200 tunnel to the TLS test server)
- Failure messages never carry the request URL (query params may hold API keys). sttp's
  `SttpClientException` text includes the full URI, so `SttpWSClientEngine.defaultRecoverErrors`
  describes a failure by the transport cause below the sttp wrapper and maps every remaining
  sttp failure to `CequenceWSException` - never put `e.getMessage` of a request-describing
  exception into a message. The jdk engine reports an invalid request URL as a
  `CequenceWSException` with only the reason and the position (`requestUri`: `URI.create`'s
  message quotes the whole URL), as a failed future - a request that cannot be built (an
  invalid URL, a throwing request-context function) never throws out of the call. The Play
  engines do the same (`requestFor`: Play WS's "Invalid URL <url>" is replaced, not kept as
  the cause; a scheme other than http(s) is refused there too, before the send would quote
  it). On jdk and Play such a failure is the exception itself on every path - on the Play
  stream engines `failingSource` wraps a whole stream OUTSIDE its `recover(handleException)`,
  which would log it at ERROR and rethrow it as a `CequenceWSException` - and on the Future
  path it is offered to the site's `recoverErrors`. `UnbuildableRequestContract` (testkit)
  holds the four Play engines to it
- `StreamTransformers.DelimiterFramer` (jdk / zio-http SSE framing) tracks frames by offset and
  compacts its buffer once per chunk - keep it linear per chunk (`DelimiterFramerSpec` diffs it
  against the 1.1.2 implementation)
- No engine follows redirects (sttp disables its follow-by-default per request, the Play engines
  set `setFollowRedirect(false)` - the shaded AHC's default is a JVM-wide property) - a 3xx comes
  back as a non-acceptable status. Following redirects would re-send bodies and custom secret
  headers (e.g. `X-Api-Key`) to whatever origin the `Location` names
- No engine keeps a cookie jar (since 1.1.4): `Set-Cookie` is surfaced in `RichResponse.headers`
  but never stored or replayed - a jar is per-engine state shared by every `SiteBinding`. Keep
  `.setCookieStore(null)` in `PlayWSClientEngine.client`: the shaded AHC builder defaults to ONE
  engine-wide `ThreadSafeCookieStore` (Play's own `AhcConfigBuilder` disables it, but the engine
  builds its AHC config directly), which replayed one site's / tenant's cookies on every other
  `SiteBinding` (AHC 2.1.11 even honored a foreign `Domain` attribute). Covered on every engine by
  the shared testkit scenario `TestServers.cookieIsolation`
- Public names of the stream layer must not clash with Akka / Pekko / ZIO / fs2 names a user
  imports next to ours (wildcard imports): `AsyncBroadcastHub`, `AsyncScheduler`,
  `AsyncCancellable`, `ByteFraming` (not `BroadcastHub`, `Scheduler`, `Cancellable`,
  `Framing`) - renamed before the 1.2.0 release. Bridge diagnostics are scoped only (`StreamDiagnostics.counted`); there is no
  JVM-wide counter
- Restricted headers (since 1.2.0): `java.net.http` throws for headers it sets itself (`Host`,
  `Connection`, ...). The jdk engine and the sttp engine ON ITS OWN JDK BACKEND
  (its `ownJdkBackend` constructor flag: a caller-supplied sttp backend is never filtered) drop
  them with a one-time warning via `JdkRestrictedHeaders` (core, `private[wsclient]`) - only a
  header java.net.http derives itself (host, connection, content-length, expect, upgrade) AND
  the running JDK refuses (a throwaway `HttpRequest.Builder.header` probe, cached per name, so
  `-Djdk.httpclient.allowRestrictedHeaders` and `conf/net.properties` decide). Any other
  refusal still fails the call: JDK 11 before 11.0.14 also refuses `Referer`, `Origin`, ... -
  dropping those would silently break e.g. referrer-restricted API keys. It is loaded only by those two engines: core also runs on Java 8. Covered
  on every engine by `TestServers.restrictedHeaders` (and binary-safe `bytes` by
  `TestServers.bufferedBytes`)
- Stream HTTP-status failures (`CequenceWSHttpStatusException`) are logged at DEBUG, any other
  stream failure at ERROR (`StreamFailures.log`, Play stream + pekko-http; jdk / zio-http log
  none): the status is the caller's to handle (the download helpers map a 404 to `None`), and
  it still reaches the caller as the exception
- `DirectWSClient` defaults a scheme-less URL to `https://` and rejects schemes other than
  http/https; plain HTTP needs an explicit `http://`
- Artifact rename hazard: the pre-1.0 `ws-client-play` / `ws-client-play-stream` artifacts and
  their ≥ 1.0.0 successors `ws-client-play-akka` / `ws-client-play-akka-stream` share FQCNs
  but not artifact ids, so there is no eviction - old + new on one classpath means
  jar-order-dependent shadowing (`docs/compatibility.md` documents exclusion rules). `WSClientEngineRegistry`
  probes marker classes via `ClassLoader.getResources` on first use and logs a warning naming
  the conflicting jars (covers akka+pekko mixing and old+renamed coexistence); with the config
  key `ws-client.strict-classpath = true` (or the same system property) it throws a
  `CequenceWSException` instead, on every lookup - recommended for CI
- JSON repair is procedural (faithful port from Python) and may not be idiomatic Scala. Its
  repair path deliberately coerces the strings "true"/"false"/"null" to typed values - desired
  behavior, keep it (do not make it opt-in). `loads` / `repair` / `repairJson` decode a text
  that is exactly ONE valid JSON value (Jackson streaming check `isSingleJsonValue`: one value,
  then only whitespace) with `Json.parse` - up to 1.1.4 the brace-count heuristic
  (`isConcatenatedJsonString`) sent almost every valid NESTED document to the repair parser,
  where string content could add, replace or drop sibling members (a value ending in an
  escaped backslash) and `[ ]` / `{ }` swallowed the members after them. For such a text the
  heuristic flags, only the repair path's leaf coercions are kept (`coerceStringLeaves`:
  "true"/"false"/"null", `convertNumbers`) - never `convertToJsValue` on a strict value (it
  strips quote characters that are content); flat valid text gets `Json.parse` as before. Every
  other input takes the path it always took (malformed -> repair parser, `{..}{..}` -> array);
  `fromFile` / `repairJsonAsValue` are unaffected. The routing differential (2026-11-05): 20,000
  generated valid + mutated inputs x 11 entry-point variants on 2.12 and 2.13 - every difference
  a single valid value whose new result is `Json.parse` + the coercions, malformed input
  identical. On the repair path (malformed input) key order beyond 4 keys is lost (the parser
  accumulates into a plain `Map`) - deliberately left so; the repair path must not otherwise
  alter content: apostrophes are preserved. `JsonParser` is a large, fragile port: keep
  changes there minimal (prefer fixes in `JsonRepair.convertToJsValue`), and verify any change
  differentially against the previous version - thousands of generated valid + mutated inputs
  through every entry point (`repairJson`, `loads` flag variants, `repairJsonAsValue`,
  `fromFile`) on 2.12 and 2.13, every output difference explained. Arrays and concatenated
  top-level values accumulate with `::` plus one `reverse` (never `:+` - it copies the list per
  element, quadratic; `::` also keeps the recursive `parseArray` frame as small as before,
  which a `ListBuffer` did not). The public entry points run inside `withStackGuard`: input
  nested deeper than the thread's stack fails with an ordinary `IllegalArgumentException`
  instead of a `StackOverflowError` (which escapes `NonFatal` and leaves a `Future`
  incomplete). No depth limit by design - a limit would change results for deep input that
  repairs today on a large stack. `fromFile` parses exactly the characters the string entry
  points parse: `StringFileWrapper` decodes the whole file once (platform charset), by character
  (it used to index byte chunks by byte offset - multibyte files crashed); a differential check
  of `fromFile(skipJsonParse = true)` against `loads(content, skipJsonParse = true)` must match
  100%. Every parser loop must consume input per iteration: `parseArray` steps past a value that
  consumed none (as `parse()` does at the top level) - the context stack is known to leak (a
  `{""}` key without a value, the duplicate-key break leave `ObjectKey` behind; deliberately
  left so, the leak shapes many repairs), and under it `parseString` can return without
  consuming, which used to loop forever while the array grew. The right-trim (Python's
  `rstrip`) is the precompiled `(?<!\s)\s+$` - never `replaceAll("\\s+$")`, quadratic on a long
  interior whitespace run. Escape sequences decode like a JSON parser's (the decoded character
  replaces the backslash, `\uXXXX` included) EXCEPT `\"`, which keeps its backslash for
  `convertToJsValue` to unescape (it strips the quotes around a value, so a decoded
  `\"quoted\"` would lose them); a newline that came from an escape is content, not trimmed.
  Valid JSON now decodes exactly like Jackson (plus the leaf coercions) whatever its strings
  hold - the Jackson oracle must stay at 100%. In test sources, no backslash-u in any
  literal or comment: Scala 2.12's lexer decodes (or rejects) it everywhere, even in
  triple-quoted strings - build it as `"\\u" + hex`. Tips for the differential check: run it as a
  standalone JVM (sbt's 1 GB heap OOMs on a looping input), with a per-call timeout and
  `-XX:-OmitStackTraceInFastThrow` (hot NPEs otherwise lose their message), and compare
  exception classes, not messages. Numbers are a `Double` / `Long` only where that holds the literal exactly, else
  a `BigDecimal` of play-json's precision (DECIMAL128): a double rounded digits beyond its
  precision, flushed tiny numbers to 0 and huge ones to Infinity (a NumberFormatException in
  `JsNumber`), and an integer beyond Long came back as a string; `repairJsonAsValue` returns that
  `BigDecimal`. A literal longer than 1000 characters (Jackson's limit) never becomes one -
  `BigDecimal` parsing is superlinear - and stays text where a double cannot hold it. An
  exponent's `+` belongs to the number (Python's NUMBER_CHARS lacks it: `2.50E+3` came back as
  `2.5`); a `+` no digit follows still ends the number before its `e`. A second differential
  oracle - valid nested number-heavy JSON (signed / unsigned exponents, values beyond a double
  or a Long, long decimals) repairs exactly like Jackson / play-json parses it - must stay at
  100% (it was 27%)
- `AsyncStream` (since 1.2.0) is an initial encoding: an immutable AST of 20 private nodes
  (`stream/impl/Nodes.scala` - 9 leaves, 11 operators unary on their upstream; second branches
  are lazy children compiled at run time) dispatched through the `StreamCompiler` visitor, so a
  compiler that misses a node does not compile. Rules for every compiler (neutral, Akka/Pekko,
  fs2, ZIO): compiling is pure - no user thunk runs at compile time, only per run; the spine is
  walked iteratively (`StreamCompiler.compile`); a compiler returns its OWN native leaf as is
  (`src.toAsyncStream.toSource eq src`) and bridges only at a foreign leaf (1) or a foreign
  native pipe (2), counting each in its `BridgeCounter` (captured when a compilation / run
  starts: `StreamDiagnostics.counted` scopes it; lazy children inherit it - the Akka/fs2/ZIO
  compiler instance carries it, a neutral run carries it in its `RunContext`). A visitor
  method added after 1.2.0 needs a default (a new OPERATOR: the node as a neutral `NativePipe`
  via `viaNative`; a new LEAF: a neutral `NativeStream` via `native`, or `fromCursor`), so
  interop jars built before a NEW visitor method keep working - nothing more: the interop
  modules use other `private[wsclient]` core internals, so all ws-client artifacts must share
  one version (the README and `docs/compatibility.md` say so). Semantics are pinned by
  differential specs (native vs neutral: core-akka/-pekko `SourceDifferentialSpec`, the fs2 and
  ZIO specs; exhaustively in a small scope by `OperatorSmallScopeSpec`) - sanctioned
  differences: on a failure Akka's / Pekko's stages fail fast - a failure overtakes elements a
  stage still holds (`flatMapConcat`, `mapAsync`: in flight; `mapConcat`: the rest of the
  element's iterable - and so whatever those would have become downstream), where the neutral
  interpreter, fs2 and ZIO deliver them first; and below an early stop a native upstream's
  completion can race the cancel (an extra end hook); fs2 / ZIO read an iterator (an `emits`
  leaf, an element stage's emitted iterable) ahead of the demand - the first chunk is one
  element, then doubling up to 64 (`MaxOutputChunk`; the head of a slow iterator is not held
  back for a whole chunk, and a throwing read emits the elements read before it) - where
  neutral / Akka read one per demand. A blocking source (`fromInputStream`,
  `fromBlockingIterator`) is ONE implementation on every backend - the neutral blocking cursor
  (Akka / Pekko: `CursorSourceStage`; not a bridge): reads on the blocking pool, a cancel never
  waits for a stalled read, `close()` follows the last read exactly once, and a throwing
  `close()` is logged, never a stream failure. fs2 / ZIO element stages process
  chunks element by element (a throw emits the prefix first) and drain an emitted iterable
  lazily - never `out ++= emit` (an infinite `LazyList` must stay back-pressured); ZIO user
  functions run under `ZIO.attempt` (failures, not defects), and a native ZIO leaf's defect is
  a failure for recover / mapError / onTerminate (`ZioCompiler.failureOf`); waits on user
  futures are cancelable (fs2 `fromFutureCancelable`), termination hooks are awaited. The
  Akka / Pekko sequencing nodes - concat (`ConcatQueueStage`) and flatMapConcat
  (`FlatMapConcatStage`) - share `NestedStreamsLogic`: streams that follow one another run in
  ONE stage however they nest (a chain of frames, one per flatMapConcat; a concat is unrolled
  into its frame's queue of thunks, a defer / future stream resolved in place), so a recursive
  stream (paging, polling) runs at a constant depth and in constant memory - compiled to the
  built-in operators every level nests a stage, quadratic in the depth. Nothing runs ahead of
  the demand (a thunk, a function or an outer element only when the downstream pulls after the
  previous stream ended - never Akka's own flatMapConcat over the thunks, it opens the next
  inner source early); the stage completes as soon as nothing is left, demand or not. Residual
  (measured 2026-11-11, 10,000 / 50,000 / 100,000 levels; neutral and fs2 run every shape in
  linear time, at most 2 s for 100,000): recursion through `recoverWith` still nests a stage
  per level on Akka / Pekko - quadratic (10,000 levels: 22 s); ZIO nests a channel per level of
  `flatMapConcat` / `futureStream` recursion (zio-streams' own concatMap) - quadratic too
  (10,000: 2.5 s, 50,000: 70 s), `recoverWith` recursion is linear there. A streamed
  response body that arrives with the response head goes through `StreamedBody.of` (core-akka):
  a run that ended before the head arrived still runs-and-cancels the late source, which
  aborts the request (`Source.futureSource` alone never reads it; pinned on every streaming
  engine by the contract's `cancelBeforeHeadAbortedRequest`). `toFlow`'s fallback input (a
  `prefixAndTail(0)` tail) has no subscription timeout and is cancelled when the pipe's output
  ends unopened or the pipe's function throws; it can be consumed once. Akka / Pekko stages
  that outlive their upstream (a pending hook / task) guard `onPull` with `isClosed(in)`.
  Akka's publisher input buffer (`fromPublisher`'s `bufferSize`) is preallocated: capped at
  `SourceCompiler.MaxInputBuffer` (4096). Every publisher into fs2 goes through the pull bridge
  `Fs2Compiler.cursorStream` over a neutral cursor (`SubscriberCursor`) - never
  `fs2.interop.flow.fromPublisher`, whose subscriber holds elements back until a chunk is full
  (SSE in bursts; a stalled stream withheld events). `ZioCursor` runs a stream on ONE fiber for
  the whole run (a fiber per pull took the children forked by that pull with it): `next()` hands
  the fiber the demand for one chunk through an atomic state (Idle / Demand / Parked / Closed)
  and a promise (`asked`); `cancel()` completes the outstanding `next()` with `None` at once and
  interrupts the fiber - the scope closes once a pull in flight has finished; the stream's end
  or failure is signalled after the scope closed. Its design is the TLA+ spec
  `formal/tla/ZioCursor.tla` - change the spec with the class. ZIO keeps an interruption an
  interruption (`failureOf`), where the cursor bridge sees a leaf's self-raised interruption as
  a failure (sanctioned)
- The neutral interpreter (`NeutralCompiler`) is pull-based: at most one outstanding
  `Cursor.next()`, `cancel()` may race it (the pending future completes with `None`). Foreign
  completions re-enter the run's `ec`; internal continuations use the `Trampoline`. Consecutive
  map / mapConcat / stateful nodes fuse into one cursor (`FusedCursor` - keep its scan linear:
  after feeding stage i+1 continue at i+1, never restart from the top); consecutive concats fuse
  and a next stream that is itself a concat is flattened (constant stack for `def loop =
  single(1) ++ loop`). Recursion in TAIL position through `flatMapConcat`, `recoverWith` and
  `futureStream` runs at a constant depth too: a cursor that only passes its calls on says so
  (`Cursor.forwardsTo`) and its holder skips it (`Cursors.resolve`); a `flatMapConcat` whose
  upstream is known to have ended (`Cursor.exhausted` - asked only of strict collections, never
  of a lazy one) continues in place with an inner stream that is itself a `flatMapConcat`.
  Recursion NOT in tail position (an operator applied to the recursive call's result) nests a
  cursor per level: deeper than the thread's stack, `Cursors.pull` fails the run with an
  ordinary exception (a `StackOverflowError` is not `NonFatal` and would leave the run's future
  incomplete). `concurrently` fails the stream as soon as its task HAS failed (read from the
  future itself - a task that threw or was returned failed is not missed behind a synchronous
  upstream). `AsyncBroadcastHub`: the first terminal event decides - an upstream result that
  arrives after `shutdown()` (a failure racing it included) changes nothing. `CursorPublisher` pulls one result ahead of demand (RS 1.4: a failure
  is signalled without demand); a `request` from outside its drain loop drains on the run's
  `ec` (pulling runs the run's user functions - never on a subscriber's / IO thread), and the
  loop yields `ec` every 1024 synchronous results (an ec that rejects: the loop continues
  inline, iteratively - never recurse); the start task holds the loop while `onSubscribe` runs
  (rule 1.3: a request from inside it only registers). A cursor that hands a promise to `ec`
  (`SubscriberCursor`, the hub consumer) keeps it reachable for `cancel()` (`delivering`), so
  a cancel in that window still completes the outstanding `next()` with `None`
- `AsyncCall` (since 1.3.0) is the single-value twin of `AsyncStream`: an initial encoding (9
  leaves, 6 operators unary on their upstream - `stream/impl/CallNodes.scala`; the calls user
  functions return are lazy children compiled per run), a `CallCompiler` visitor for backends
  (`ZioCallCompiler`), and the `Future` interpreter `CallRunner` - a run loop with an explicit
  continuation stack: stack-safe at any depth (100k flatMaps, 200k-deep `flatMap` recursion are
  pinned). A run suspends at an asynchronous step and is resumed exactly once - by the step's
  completion or by `cancel()` (a `Suspension`'s CAS) - always through `ec.execute`, so user
  functions never run on an IO thread and the frame stack needs no lock (a timer's task only
  claims its race and hands over to `ec`; a timeout's `error` thunk is evaluated in the loop).
  The loop matches the two SEALED node sets (`stepLeaf` / `stepOp`), so a new node does not
  compile until handled. Cancel semantics on the `Future` interpreter: stop at the next step;
  a native leaf in flight is cancelled (a ZIO leaf interrupted - the zio-http request aborted;
  NOT waited for: a third-party `cancel()` may be a no-op), a `Future` in flight is abandoned
  (runs on); child RUNS are waited for - a cancel across a `timeout` / `traverse`, and a
  failed `traverse`, go on only once the cancelled children ended, hooks included; a
  termination hook runs as an uncancellable child run, outside the late scopes (and only once
  the run reached its node - a cancel before that runs no hook, as on ZIO). `timeout` races a
  child run against a timer. Without `onLate` the loser is cancelled. With `onLate` the
  decision is `LateScope`'s (shared by both interpreters): every `Future` leaf below ENTERS
  the scope before it creates its `Future` (and is refused once the scope is locked), and the
  timer LOCKS only an idle scope - so a loser with a `Future` in flight anywhere inside it is
  left to finish (remaining steps included) and reported, any other is stopped and can start
  no request any more; a loser that still ended with an outcome of its own (not the
  interpreter's `RunCancelled`) is reported too. The same on ZIO (`ZioCallCompiler.timeout`:
  the upstream on a daemon fiber, the scopes in a `FiberRef`) - interrupting a fiber would only
  abandon a `ZIO.fromFuture`. Without `onLate` too the upstream has a fiber of its own, which an
  interrupt and a passing limit WAIT for: ZIO's own `timeout` interrupts its loser in the
  background, so the hooks below an interrupted timeout ran AFTER the outer ones (the plan trees
  of `CallTreeSpec` found it). A downstream retry engine's failover listener depends on the
  late outcome; the model check found two ways to lose it. A timer the scheduler refuses leaves
  the call unlimited (`onUnscheduled`, else a warning). `traverse` fails fast and cancels the
  running children. On ZIO: time is ZIO's `Clock` (the implicit `AsyncScheduler` is
  neutral-only), user functions under `ZIO.attempt`, a native leaf's defect is a failure for
  recover / transform / hooks (`ZioCompiler.failureOf`), an interruption never reaches
  recover / transform / attempt. A zio-http call interrupted BEFORE its request was written
  sends nothing (no abort for a server to see): a test of "interruption aborts the request"
  waits until the server has the request (the zio-http spec's `EndlessBody`), never a fixed
  sleep. Bridges (`CallDiagnostics.counted`, the same counter as
  streams): a `Future` leaf on ZIO = 1, a foreign native leaf = 1, an Akka / Pekko preflight = 1
  on ZIO and 0 on the `Future` interpreter, own leaves 0 - pinned per
  engine kind by `CallBridgesSpec` (verification: zio-http, and jdk for the `Future`-based
  ones) and the zio-http spec. The engine twins
  `execXRichCall` default to `AsyncCall.future(execXRich(...))`, so an engine (or a downstream
  wrapper) that overrides `execXRich` stays correct; a service on `WSClientWithEngineBase`
  likewise runs its own `execXRich` for its calls unless it sets `nativeCalls = true` (then
  `AsyncCall.defer(engine.execXRichCall(site, ...))` - never make native delegation the
  default again: it silently bypassed a service's `execXRich` override). zio-http: both paths
  run `send`; the Future methods evaluate the request context and body parameters at the call
  on the CALLING thread (as every other engine - a context function may read a ThreadLocal),
  the calls per run; a failure there is not offered to `recoverErrors`; every engine runs the testkit scenario
  `TestServers.callTwins` (same request, response, status handling, failures as the Rich
  method; nothing sent while building)
- Calls and streams together (since 1.3.0; the user asked for every plain call to stay native
  on ZIO): `AsyncCall.firstCompletedOf` has NO node of its own - it is a `traverse` (parallelism =
  the number of calls) whose every element "fails" with its own outcome (a private stack-less
  `FirstOutcome`), so the first outcome decides and the traversal cancels the rest on both
  interpreters; a Future-leaf loser runs on. `AsyncStream.fromCall` is a leaf (`FromCall`,
  visitor `fromCall` with a default over `fromCursor` - `CallCursor`, the neutral run; ZIO
  overrides it with `ZStream.fromZIO`); `unwrapCall` and `evalMapCall` are `flatMapConcat` over
  it, not nodes of their own (no default is possible for an operator without an `ec`).
  `CallCursor.cancel()` ends the outstanding `next()` BEFORE it cancels the call - the run's
  own cancellation must not reach `next()` as a failure (a model check found it). A stream's
  fold as a call is the call leaf `RunStream` (visitor `runStream`, default a `Future` run of
  the neutral interpreter; `CallRunner` runs it as a cancellable suspension over
  `NeutralRunner.startFold`; ZIO runs the compiled ZIO stream with `runFoldZIO`). `zero` is
  by-name: per run. `preflightCall` is cancellable before it completed (the
  request is aborted) and has two implementations. A ZIO leaf's is a `ZioCall` over
  `ZioBridges.preflightTask` (the same `preflightFiber` as the Future version on a daemon
  fiber, awaited by the calling fiber; an interrupt interrupts that fiber - the scope closes -
  and a run delivered in the same instant is released, `PreflightedRun.abandon`; a fiber that
  ended without delivering fails the call). Any other stream's is the call leaf `RunPreflight`:
  `NeutralRunner.startPreflightFor` starts an Akka / Pekko leaf's own preflight
  (`FuturePreflight`, `SourceCompiler.startPreflight`: a `KillSwitches.single` before
  `prefixAndTail(1)`, a `decided` CAS between result and cancel) or the neutral one
  (`startPreflight`: a cancel before its queued body ran sends no request; a cancel racing the
  first element cancels the cursor).
  The hand-over loses no stream (since 1.4.0): one that arrives as its call is cancelled is
  released with `NeutralRunner.discardPreflighted`. `CallRunner` does it where the cancel had
  claimed the suspension, where `ec` rejects the continuation and where `f` throws
  (`PreflightMapFrame`). On ZIO `ZioHandOver` does: the last step of its uninterruptible region
  is ONE `ZIO.succeed` that looks for a pending interrupt. Keep the `.map(identity)` after that
  region: without it ZIO skips the interrupt at the region's end if the caller's next frame is
  uninterruptible again (`restore(call)` in an `uninterruptibleMask`, `intoPromise`), and the
  caller gets a stream that was released (`ZioHandOverSpec` interrupts at every step). `f` and
  the recovery are part of the hand-over (`preflightCallMap`): an operator after it is a step of
  its own, where an interrupt drops the value. What a COMPLETED call returned is not released: a
  `firstCompletedOf` loser that completed together with the winner, a call that completed as its
  `timeout` fired (`onLate` gets that one). `fromCall` starts with the first demand on Akka /
  Pekko, fs2 and ZIO, and as the neutral run opens, just before its first pull.
  The fiber's pulls use `ZIO.interruptible`, not `restore`: a fiber forked inside an
  uninterruptible region INHERITS it (the first version hung on `fiber.interrupt`). The
  service download twins (`execBytesDownloadCall`, `execStreamDownloadCall`) go straight to
  the engine like the Future ones. `ServiceWrapper.wrapCall` (default: a Future leaf over
  `wrap`) is applied per run by every adapter; `LogServiceAdapter` reads the function name
  where `wrapCall` is invoked and drops a trailing `Call`
- Never call an upstream `Flow.Subscription` while holding a lock the upstream's thread may
  need: `TransformPublisher` (jdk / zio-http streams) delivers downstream signals under its
  monitor, so its upstream `request` / `cancel` calls are only recorded and issued by one
  serializing loop (`flushUpstream`, RS 2.7) - skipped while `Thread.holdsLock(this)` (a cancel
  a downstream issues from inside our signal, e.g. at `[DONE]`), so the thread's outermost frame
  issues them after releasing the monitor; every entry point flushes after its synchronized
  block. Nothing may unwind through that loop: downstream signals go through `signal` (a
  throwing subscriber counts as a cancel, rule 2.13) and a throwing upstream `request` fails
  the stream (3.16) - an escaped exception would leave the loop's counter up and swallow every
  later cancel. Up to 1.1.5 it cancelled under the monitor (a downstream
  `take(1)` racing the next element deadlocked two chained transforms), and requested under it
  (a request racing the upstream's completion - fixed in 1.2.0); `SubscriberCursor` serializes
  its subscription calls with a lock-free work-in-progress loop for the same reason
- Wire format (since 1.2.0): every engine sends JSON bodies as `WireFormat.jsonBody` (Play WS's
  `Json.toBytes` rendering: non-BMP characters such as emoji escaped as `\uXXXX`) and reports
  it via `WSClientEngine.renderJsonBody`; `wireUrl` is the exact URL an engine sends (Play / jdk:
  the shared `WireFormat.url`; sttp / pekko-http / zio-http: their library's rendering, built by
  the same helper the request uses) - request signers (SigV4) depend on both. The testkit
  contract (`asyncStreamContract`) pins them on every streaming engine
- `TransportSettings.httpVersion` (since 1.2.0; honored by jdk) was added with a 1.1.x
  binary-compatibility shim: the explicit companion extends `AbstractFunction2` and keeps the
  2-arg `apply`, the class a 2-arg constructor and `copy`. MiMa does not report the changed
  generic signature of the synthetic `unapply` (Tuple3): Scala 2 code compiled against 1.1.x
  that calls it explicitly would fail with a ClassCastException (pattern matches use the
  accessors; on Scala 3 the synthetic `unapply` returns the instance - unchanged)
- The typed `CequenceWSFrameTooLongException(message, maxFrameLength)` (since 1.2.0) is what
  every engine fails an oversized frame with: the core framer (jdk, zio-http, `ByteFraming`)
  throws it, the Akka / Pekko engines map Akka's `FramingException` to it
  (`StreamFailures.frameTooLong`); the message is unchanged
- The Akka / Pekko stream engines return their `execJsonAsyncStream` / `execRawAsyncStream` as
  native leaves (`SourceInterop.engineLeaf` over `Source.lazySource` - Play and pekko-http fire
  the request when `execJsonStream` is CALLED, the neutral stream must be cold). zio-http
  returns native ZIO leaves (`ZioInterop.byteChunkEngineLeaf` over `ZStream.suspend` - the
  request context and request are evaluated per run; the JSON stream is that leaf +
  `JsonStreamPipes.jsonFrames`, compiled natively): `toZStream` / `toZByteStream` cost 0 bridges,
  a neutral run 1 per stream. `preflight` (the 404 check of `execStreamDownload`) keeps such
  a stream native: a native leaf that mixes in the core hook `NativePreflight`
  (`private[wsclient]`; `SourceLeaf`, `ZioLeaf` - not fs2, which takes the neutral preflight)
  preflights the WHOLE stream with its backend's compiler, on the leaf's own materializer /
  runtime (the caller's `ec` is not used), and returns a native single-run leaf - a download's
  plan is `native(<backend>) -> mapError`, 0 bridges for a native consumer (pinned per engine:
  the contract's `downloadPlan`, the provider specs). Akka / Pekko: `prefixAndTail(1)` +
  `Sink.head`; the tail has NO subscription timeout (the caller may hold the stream for any
  time - with the default 5 s cancel mode the held run would be torn down) and the replay
  claims its single run in `Source.fromMaterializer` - at materialization, not on first demand
  (a `lazySource` there would leak the held request when a run is cancelled before it pulls).
  ZIO: the stream's `toPull` in a `Scope` of its own, closed with the run's exit (or at once
  when the stream is empty / failed); the future fails with the stream's own exception
  (`start.either` - no fiber-trace suppressed exception attached). Its single run is claimed by
  whichever starts first (`ZioBridges.PreflightedRun`): a native ZIO consumer when its run
  evaluates the stream, any other consumer in `ZioLeaf.openPublisher()` - called as the neutral
  runner / Akka / fs2 open the run - and released after that run's `ZioCursor` fiber ended
  (also one interrupted before it started) or, for a subscription that ended before its run was
  opened, through `Opener.unopened()` (core `CursorPublisher` calls it; since 1.2.1). Up to 1.2.0
  the claim was lazy on every path: a run cancelled before its fiber evaluated the stream held
  the zio-http response open forever (`ZioInteropSpec` "cancelled at once" pins it). An unrun preflighted stream
  holds its request open, as on the neutral path. `toZByteStream` peepholes the `Mapped(ZioLeaf, FromChunk)` shape
  back to the chunk stream (as `toByteStringSource` does for Akka). jdk inherits the
  publisher-wrapping defaults of `WSClientOutputStreamCore`
