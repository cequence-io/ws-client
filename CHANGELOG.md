# Changelog

Release notes of ws-client, newest first. **Behavior change** marks what existing code may notice.
Use one version for all ws-client artifacts on a classpath (see
[Compatibility and upgrading](docs/compatibility.md)).

## 1.4.1 (unreleased)

## 1.4.0 (2026-12-21) - any method, any body; status and headers first

**New**

- **Any method, any body:** `execRich` / `execRichCall` send a request with any of `GET`
  (without a body), `POST`, `PUT`, `PATCH` and `DELETE` and any `RequestBody` - `Json` (any
  JSON value), `Text` (a string sent as its UTF-8 bytes, unchanged: JSON rendered by another
  library, a signed payload), `Binary`, or `Empty`. A `DELETE` can carry a body, and a `PATCH`
  a JSON array. A caller's `Content-Type` wins over the body's default. On every engine and on
  `WSClientWithEngineBase` (always taking `(endPoint, method)`). On the engine,
  `execPATCHBodyRich` / `execPATCHBodyRichCall` join `execPOSTBodyRich` / `execPUTBodyRich`.
  See [Any method, any body](docs/sites-and-requests.md#any-method-any-body).
- **Status and headers first:** `execStreamRichCall` / `execStreamRich` complete as soon as
  the response head arrived, with a `RichStreamResponse` - status, headers (`header(name)`,
  case-insensitive), and the body as a single-run stream for an acceptable status (by default
  any 2xx; a 404 can be one); for any other status the start of the body is in
  `status.message`. Cancelling the call before the head aborts the request at once on
  `zio-http` and `jdk` with Java 16+, and once the head arrives on `jdk` with Java 11 and on
  the Akka / Pekko engines; on `zio-http` it is native ZIO. A failure before the head goes
  through the site's `recoverErrors`, as for `execRich`. Streamed by `jdk`, `zio-http`,
  `pekko-http` and the Play stream engines; on any other engine the response is read whole
  first. See
  [Status and headers first](docs/streaming.md#status-and-headers-first-execstreamrichcall).
- **At most N bytes:** `runToBytesPrefix(maxBytes)` / `runToBytesPrefixCall` on a byte stream
  collect at most `maxBytes` and mark the result `truncated` when there was more (the stream is
  cancelled then) - for untrusted bodies, where `runToBytes` would fail.
- `WSClientEngine.execRich` has a default for engines from elsewhere: it delegates `GET` /
  `DELETE` without a body and `POST` / `PUT` with a JSON body to the method-specific calls, and
  fails anything else as unsupported. An engine with output streaming from elsewhere serves
  `execStreamRichCall` buffered (through `execRichCall`) until it overrides the public SPI
  `protected def responsePartStream` (emitting `ResponseHead` and `ResponseChunk` elements of
  `ResponsePart`).

**Fixes**

- `sttp`: a JSON body (`execPOSTBodyRich`, `execPUTBodyRich`, `execPATCHRich`) no longer
  replaces a `Content-Type` the caller sent (e.g. `application/merge-patch+json`) - the caller's
  wins, as on the other engines.
- **Behavior change** `pekko-http`: the headers of a `RichResponse` include `Content-Type` and
  `Content-Length` (pekko-http keeps them on the entity, and also reports its default
  `Content-Type: application/octet-stream` for an untyped body and `Content-Length: 0` on a
  204).
- **Behavior change** `pekko-http`: a raw, JSON, or download stream receiving a 3xx status now
  fails with `CequenceWSHttpStatusException` (in 1.3.1 its body was streamed as data, so e.g. a
  304 completed as an empty stream).
- `zio-http`, `pekko-http` and the Play stream engines: when a stream fails with a non-2xx
  status, the exception keeps the part of the error body that arrived before the connection was
  reset (on `zio-http` also before the body stalled), as on `jdk`; before, that text was lost.
- `jdk`: cancelling a raw or JSON stream before the response head arrived aborts the request at
  once on Java 16+; before, it ran on until the head arrived (as it still does on Java 11).
  Cancelling one while the body of an error response is read aborts the request too, instead of
  up to 10 s later. An error response no longer leaves a timer behind for up to 10 s.
- `preflightCall`, and a service's streamed downloads as calls (`execStreamDownloadCall`,
  `execGETStreamCall`, `execPOSTStreamCall`), no longer leave their request open when they are
  cancelled or interrupted in the instant the first element arrives: the stream reaches the
  caller's next step or is released. On ZIO and on the `Future` interpreter, with every
  streaming engine (since 1.3.0 the stream could be lost between the two, rarely).

**Verification**

- Three new TLA+ specifications (`CallPreflightHandover`, `ZioHandOver`, `JdkStreamCancel`)
  with 9 configurations and 10 seeded-bug mutants, plus 3 new Lincheck scenarios in
  `PreflightModelCheck` and a deterministic step-by-step interruption spec for Akka/Pekko
  `SourceLeaf` on ZIO (`SourceLeafZioHandOverSpec`).

**Performance**

- `zio-http`: a body chunk reaches a non-ZIO consumer without a copy.
- `runToBytes` / `runToBytesPrefix` never grow their buffer beyond the limit, and a body that
  fills the limit exactly is not copied again.

## 1.3.1 (2026-12-04) - post-quantum TLS

**Security**

- **Post-quantum TLS:** every engine negotiates the hybrid key exchange `X25519MLKEM768`
  (ML-KEM-768 with X25519) on JDK 27+ and JDK 25.0.5+, which offer it first by default - now a
  test for each engine, run in CI on JDK 25 and 27. ws-client never sets the key exchange groups, so the JDK decides;
  on older JDKs the key exchange stays classical. See
  [Post-quantum TLS](docs/compatibility.md#post-quantum-tls).
- **A warning when a JVM setting silently keeps the key exchange classical.** When
  `jdk.tls.namedGroups` leaves out every post-quantum hybrid (`X25519MLKEM768`,
  `SecP256r1MLKEM768`, `SecP384r1MLKEM1024`) - a list that predates them, or misspells one next
  to a classical group (the JDK skips an unknown name without a word) - on a JDK that has them,
  the engines' TLS check logs a warning, once per JVM. `zio-http` on netty-tcnative (OpenSSL /
  BoringSSL, not the JDK's TLS) logs one when the security property
  `jdk.tls.disabledAlgorithms` disables a TLS 1.3 cipher suite, or TLS 1.2 while
  `jdk.tls.client.protocols` still allows it: OpenSSL does not read that property. Entries are
  read as the JDK reads them (any letter case, `TLS_AES_128_*`).
- **Play engines: an invalid request URL never enters a failure or the log.** Play WS quotes
  the whole URL - query string, so an API key passed as a parameter, included - in its "Invalid
  URL" exception. A URL without an http(s) scheme, a host or a numeric port now fails with a
  `CequenceWSException` "Invalid request URL" that gives the reason only (as on the `jdk`
  engine), on the Future, stream and call paths.

**Fixes**

- **`zio-http`: a failed TLS handshake says so.** zio-http fails a request whose connection
  closed before a response with Netty's `PrematureChannelClosureException` alone ("... likely
  caused due to a client connection misconfiguration") - also when the TLS handshake failed
  (an untrusted certificate, a host name mismatch, no protocol, cipher or key exchange in
  common): it does not pass on the handshake's own exception. The engine now fails such a
  request, call or stream with a `CequenceWSException` naming the likely cause and how to see
  the handshake (`-Djavax.net.debug=ssl:handshake`), zio-http's exception as its cause.
  **Behavior change** only if a site's `recoverErrors` matched `PrematureChannelClosureException`:
  it now sees the `CequenceWSException` - match on its cause.
- **A JVM whose TLS cannot start: every engine fails an https request at once, naming the
  cause.** A JVM-wide TLS setting can stop TLS altogether - the hybrid-only
  `jdk.tls.namedGroups` of [strict post-quantum TLS](README.md#post-quantum-tls-) does on Java
  11 / 17 / 21, a misspelled list on any Java - and the JDK then throws `ExceptionInInitializerError` / `NoClassDefFoundError`,
  errors Scala and Pekko treat as fatal. Up to 1.3.0 that surfaced badly: `pekko-http` let the
  error reach Pekko, whose `jvm-exit-on-fatal-error` stopped the JVM; a request on `jdk` (Java
  21) or a Play stream engine never completed; others reported a closed connection or an empty
  `ClosedChannelException`. Now the engines check once per JVM (a TLS ClientHello built in
  memory) and fail an https request, call or stream with a `CequenceWSException` - "TLS cannot
  start in this JVM", the JDK's reason, the TLS settings set and the Java version - before
  opening a connection. On Java 21+ creating a TLS engine fails already, and most HTTP libraries create one for any
  client or connection: there `jdk`, `pekko-http` and the Play engines fail http requests with
  the same exception (saying that http fails too, and why), and `sttp` fails at engine creation
  (`zio-http` still serves http). The failure is offered to a site's `recoverErrors` on every
  engine. Only the JDK's TLS is checked, and only where an engine uses it: not for an sttp
  backend you pass in, not for `jdk`, `sttp` and `pekko-http` when the JVM's default
  `SSLContext` comes from another TLS provider (`SSLContext.setDefault`), and for `zio-http` on
  netty-tcnative only where Netty's OpenSSL depends on the JDK's TLS (Java 21+, see below). CI
  runs every engine in a JVM whose TLS cannot start, on Java 11, 17, 21, 25 and 27.
- **Play engines: a request that cannot be built fails the returned future** (or stream) - an
  https request in such a JVM, an invalid URL, a `requestContextFn` that throws, a closed
  engine - instead of throwing at the call, past the caller's `recover`. It fails with that
  exception itself, on the stream paths too, and on the Future path a site's `recoverErrors`
  is offered it (as on the `jdk` engine). **Behavior change** for code that caught it at the
  call.
- **Play engines: no thread left behind by a client that cannot be created.** Where TLS cannot
  even create an engine (Java 21+ in such a JVM), an http request used to try to create the
  AsyncHttpClient again every time, and each failed attempt could leave a timer thread running
  (with the shaded client's `enabledProtocols` configured). Such a request now fails before
  the client is created.
- **`jdk`: a stream whose request ends in a `LinkageError` fails** (a class that cannot be
  loaded while the request is built) - with a `CequenceWSException`, as its futures do. The
  subscriber was never told.

**Docs**

- **README: Java versions and post-quantum TLS.** Java 11+ for every module, Java 25.0.5+ or 27+
  for the post-quantum key exchange; how to refuse a fallback to weaker TLS (hybrid key exchange only,
  TLS 1.3 only, AES-256 only) - which JVM settings every engine honors (checked on all eight:
  `jdk.tls.client.cipherSuites` is ignored by `zio-http` and the Play engines, the
  `jdk.tls.disabledAlgorithms` security property is not); how to see what a connection
  negotiated (`-Djavax.net.debug=ssl:handshake`, for diagnosis only).
- **Compatibility: `zio-http` on netty-tcnative.** It runs TLS on OpenSSL / BoringSSL whatever
  the Java version: on BoringSSL it offers the hybrid first on Java 11-21 too; Netty reads
  `jdk.tls.namedGroups` and `jdk.tls.client.protocols`, not the security properties file. One
  dependence on the JDK's TLS remains: on Java 21+, in a JVM whose JDK TLS cannot start, Netty
  turns TLS 1.3 off for OpenSSL as well - ws-client fails https there like every other engine,
  instead of letting a request fall back to TLS 1.2. Also: a server's hybrid support can differ
  by address, and `zio-http` connects IPv6 first.

**Build**

- The build runs on JDK 27: Scala 3.2.2 (the 3.2-line modules) cannot read JDK 27's class files
  and compiles with `-release:11` there; on JDK 17, where releases are built, nothing changes.

## 1.3.0 (2026-12-02) - native calls

**New**

- **`AsyncCall[A]`** (`io.cequence.wsclient.stream`): a lazy, backend-neutral call - the
  single-value counterpart of `AsyncStream`. Every engine method `execXRich` has a twin
  `execXRichCall` returning one, and services on `WSClientWithEngineBase` get `execXCall` /
  `execXRichCall` (running the service's own `execXRich` by default; the engine's native calls
  with `nativeCalls = true`); the `Future` methods are unchanged. Run a call with `toFuture` / `run()`
  (cancellable), or natively on ZIO with `toZIO` (ws-client-zio). Operators: `map`, `flatMap`,
  `zip`, `mapError`, `recover(With)`, `transform(With)`, `attempt`, `sleep` / `delay`,
  `timeout` (optionally keeping a late outcome), `traverse(items, parallelism)`,
  `onTerminate` / `guaranteeCase`. See [Calls](docs/calls.md).
- **zio-http: native calls.** The engine's calls are its own ZIO effects: compiled with `toZIO`
  they run in the calling fiber - FiberRefs and log annotations reach the request, no bridge -
  and interrupting the fiber (a timeout, a lost race, a client gone away) aborts the request.
  Its `Future` methods run the same effect.
- **zio-http for Scala 3** (3.3 LTS - zio-http's own Scala 3 artifacts need 3.3+).
- `CallDiagnostics.counted` counts a call's bridges (hops between an effect and a `Future`).
- **Every plain call can stay native on ZIO** (for a service that sits behind wrappers, or reads
  a stream, or downloads):
  - `ServiceWrapper.wrapCall` - the call twin of `wrap`, with a `Future`-leaf default (existing
    wrappers keep working) and native overrides in `roundRobin`, `randomOrder`, `log`,
    `preAction`, `repackExceptions`, `parallelTakeFirst` and the delegating wrappers - the
    service is applied per run.
  - `AsyncCall.firstCompletedOf(calls)` - a race; the losers are cancelled (on ZIO
    interrupted). `parallelTakeFirst`'s call twin uses it - in both variants, the Akka-free one
    and the `Materializer`-based `ServiceBaseAdaptersAkka`. A loser that completed in the same
    instant as the winner is discarded with its value: a call that yields a stream (the
    downloads) leaves it held, so race the requests that deliver heads, not those.
  - `AsyncStream.fromCall` / `unwrapCall` / `evalMapCall`, and `runFoldCall` / `runToSeqCall` /
    `runDrainCall` / `runToBytesCall` - streams and calls together, compiled natively for ZIO; on Akka / Pekko / fs2 `fromCall` runs on the `Future`
    interpreter - no bridge for a `Future` leaf. ZIO's `futureStream` now counts its `Future` as
    one bridge (diagnostics only).
  - `execGETBytesCall`, `execPOSTBytesCall`, `execGETStreamCall`, `execPOSTStreamCall` on
    `WSClientWithEngineAsyncStreamingBase` (and the protected `execBytesDownloadCall` /
    `execStreamDownloadCall` on `WSClientWithEngineBase`), built on `AsyncStream.preflightCall`:
    on zio-http the status check and the body are one effect, and interrupting the call before
    the body started aborts the request - on the Play and pekko-http engines (a native Akka /
    Pekko preflight) and on any other stream too (the neutral interpreter). Once the call
    completed, the stream is its consumer's: a call cancelled at the very instant it completes
    (a timeout firing as the first chunk arrives) may leave it unrun and held.
  See [Calls](docs/calls.md).

**Fixes**

- If a third-party `NativeCall` starts a run whose `result` accessor throws, both interpreters
  cancel that run and deliver the accessor’s exception. The Future interpreter also unwinds
  the enclosing termination hooks.
- `AsyncCall.firstCompletedOf` reads lazy contenders when the race runs. An exception while
  enumerating them is delivered through the call’s failure channel.
- `AsyncCall.traverse` evaluates each item’s callback only after admitting its child run.
  A synchronously failing item can now prevent later callbacks from starting work.
- A ZIO timeout with `onLate` now inherits the upstream fiber’s `FiberRef` updates when the
  upstream wins. Interrupting either overload during setup releases its timer and watcher.

- zio-http: **behavior change** - a throwing request-context function, or an empty JSON
  body-parameter name, now fails the `Future` an `execXRich` method returns instead of throwing
  out of the call (it is not offered to the site's `recoverErrors`). The context is still
  evaluated on the calling thread there; a call (`execXRichCall`) evaluates it per run.

- json-repair: `scalactic` (a test library) is no longer a dependency of the published
  artifact - it was declared without the test scope. **Behavior change** only if you used
  `org.scalactic` through json-repair without declaring it: add the dependency yourself.

**Security**

- **Play (Akka) engines on Scala 2.12 and Scala 3: AsyncHttpClient 2.16.1 and Netty 4.1.138**
  in place of AsyncHttpClient 2.10.5 / Netty 4.1.45 (Scala 2.12) and 2.12.3 / 4.1.60 (Scala
  3). The last Play WS for those Scala versions bundles the old ones, with dozens of
  advisories and no newer release; the bundled jar is now the one of Play WS 2.2.18
  (`shaded-asynchttpclient`, declared directly, Play WS's own excluded), as Scala 2.13 has
  had since 1.2.0. **Behavior change:** these artifacts need Java 11+ now, and the newer
  Netty parses responses more strictly (bare-LF lines, `Content-Length` with
  `Transfer-Encoding`, control characters in headers are rejected).
- A dependency matrix in the README and a daily vulnerability scan (`Vulnerability scan`
  workflow, `security/dependencies.py`): every published module's dependencies for every Scala
  version - transitive ones and the libraries other jars bundle under their own name (Play
  WS's AsyncHttpClient and Netty, Akka's and Pekko's protobuf, ...) - against OSV.dev, for
  `main` and, from this release on, for the latest release. A new advisory fails the scan and
  opens an issue; the README badges show the last run. The 8 advisories that remain (in the
  AsyncHttpClient that Play WS bundles and the protobuf that Akka bundles) are each listed
  with their reason - none is reachable through ws-client. See
  [Dependencies and vulnerabilities](docs/dependencies.md).
- New scenarios on every engine: a line break in a caller-supplied endpoint, endpoint
  parameter, query parameter or header never reaches the wire (no header or request
  injection), and a site's credentials never go on the `CONNECT` request to a proxy. Both held
  already - they are pinned now.

**Verification**

- `AsyncCall`: a small-scope spec (every plan of up to 3 operators - 698,275 of them - on both
  interpreters, against a model written from the scaladoc) and nine model-check scenarios of a
  run (`cancel()`, a timeout's timer and a failing `traverse` element racing completions, a
  race, a stream fold, `fromCall`'s cursor).
- Plan trees (`CallTreeSpec`): every `AsyncCall` plan of up to 3 operators in which a
  continuation, a recovery or a hook holds a plan of its own (895,400 of them), and 200,000
  random deep ones, on both interpreters, with the run cancelled where it first parks - against
  a model of the call and of its run loop. It found a real defect before release: on ZIO a run
  interrupted below a `timeout` ran the hooks above the timeout before the hooks below it (ZIO's
  own `timeout` interrupts its loser in the background); the timeout now waits for its upstream.
- The Lean model of the call run loop is extracted from the Scala source the tests run
  (`sbt leanExtract`), not transliterated: `machine_correct` proves, for every plan, that the
  frame-stack machine ends with the plan's meaning, and `stack_bounded` that it never holds more
  frames than the plan's nesting depth (a chain of `flatMap` continuations or a retry chain of
  any length runs on one frame). Two checks (`leanExtract --check`, `--cases`) keep the
  extraction honest.
- A model check of the neutral preflight (a cancel racing the first element holds nothing); the
  model checks are 36 scenarios now.
- Lean 4 proofs, for every input, of what four pure parts compute: both delimiter framers (they
  agree, and differ from their documented model only at the two known edges near the frame
  limit), `WireFormat.encodeQueryComponent` and `WireFormat.url` (RFC 3986), the multipart
  parameter encoding, and `JsonStreamFrames.parseFrame` - with a conformance check that runs the
  code and each model on the same random cases. All of it is EXTRACTED from the shipped Scala
  (`sbt leanExtract`), not modelled: the proofs are about a translation of the code the engines
  run, over a small library prelude checked against the JVM. The two framers' imperative loops
  are extracted too (fuel-bounded recursion) and proved equal to the models the older proofs
  are about, so every framer theorem holds for the shipped code; the stages that run them are
  two small hand-written drivers pinned to their Scala. Extracted a second time with every Java
  failure a step of `Except` (an `int` that wraps, an array access out of bounds, a rejected
  `copyOfRange`), the framers are proved free of both for any input of at most
  `Int.MaxValue - 8` bytes. See [Verification](docs/verification.md).
- A TLA+ model checks that a ZIO timeout releases both helper fibers. The traversal model now
  checks that only admitted items may evaluate the user callback. Both checks reject a seeded
  version of the original bug.
- Four more TLA+ specs - `SubscriberCursor` (the lock-free loop that serializes `request` and
  `cancel`), `AsyncBroadcastHub` (the buffer trimmed by the slowest consumer, the first
  terminal event, `shutdown()`), and the two races of an `AsyncCall` run, a timeout (the child
  run, the timer and a cancel race for one suspension; the loser's late outcome is reported
  once) and `traverse` (the first failure cancels the rest and waits for them) - each with
  seeded bugs it must reject; and a small-scope spec of the fs2 pull bridge (one outstanding
  `next()`, one cancel, whatever way a run ends).
- The README states what is proved and how much of the shipped code each verification layer is
  about (a table per unit, generated by `formal/coverage.py`).

**Docs**

- The README and [Compatibility and upgrading](docs/compatibility.md#the-akka-flavor-is-kept-for-historical-reasons)
  say why the Akka flavor stays on Akka 2.6 (the last Apache-2.0 line; later Akka releases are
  published under the Business Source License 1.1, which needs a commercial license for
  production use)
  and what to use instead: the Pekko flavor, or the jdk, zio-http or sttp engines.

## 1.2.2 (2026-11-16) - engine discovery on any thread

**Fixes**

- **Engine discovery on a thread whose context class loader cannot see ws-client.**
  `WSClientEngineRegistry` searched only the thread's context class loader. sbt's in-process
  `run` leaves its own loader on the `ExecutionContext.global` threads, so a service built
  inside a `Future` callback failed with "No WS client engine found", even with an explicit
  engine id. On a thread without a context class loader, resolution failed reading
  `ws-client.engine` (Typesafe Config's `ConfigException.BugOrBroken`). Discovery and the config
  keys now go through the context class loader when it can load ws-client's own classes, else
  through ws-client's own class loader. The Akka / Pekko engines create their owned actor
  system through the same loader: on such a thread they failed too ("No configuration setting
  found for key 'akka.loggers'"). Nothing changes on a thread whose context class loader sees
  ws-client, and the overloads taking a `ClassLoader` still search exactly that loader.

**New**

- `io.cequence.wsclient.ClassLoaders.contextOr(cls)` (ws-client-core), the rule above as public
  API: the thread's context class loader when it resolves `cls` to the same class, else the
  class loader of `cls`.
  A library on top of ws-client can load its own configuration on any thread with
  `ConfigFactory.load(ClassLoaders.contextOr(classOf[MyService]), "my-library.conf")`.

## 1.2.1 (2026-11-13) - Java 11 again, repeated headers

**Fixes**

- **Java 11:** `ws-client-core` 1.2.0 shipped one class compiled for Java 17
  (`StackWalkerUtil`, used by the `log` service adapter): on Java 11 it failed with
  `UnsupportedClassVersionError`. Java sources now target Java 11 whatever JDK builds the
  release, and a release check fails on any published class for a newer Java.
- **Repeated header names** keep every value on `zio-http` and `sttp` (only the last one was
  sent): Anthropic's one `anthropic-beta` header per beta flag lost all flags but one there.
  `zio-http` sends the values joined into one header (`, `; `; ` for `Cookie`) - its client
  keeps one header per name. `Content-Type` stays single on every engine: its last value wins,
  so a per-call value overrides the site's (**behavior change** on the Play engines, where the
  site's - the first - won up to 1.2.0). A caller's header still replaces a default the HTTP
  library sets itself (sttp's `Accept-Encoding: gzip, deflate`).
- **Failure messages no longer read "null":** `java.net.http` throws without messages (a
  refused connection, a DNS failure), and so do some Netty exceptions. Every engine now
  describes such a failure from its cause chain. On `jdk` a refused connection is still a
  `java.net.ConnectException` - now with a message ("cannot connect") and the original as its
  cause - and in a stream a `CequenceWSException` ("Cannot connect") with that cause; every
  mapped `jdk` stream failure now carries the original exception as its cause.
- **ZIO: a preflighted stream is released when its run is cancelled at once.** A preflighted
  ZIO stream (the `zio-http` engine's streams and downloads after their status check) claimed
  its single run only when the run's fiber first evaluated it: a run outside ZIO (the neutral
  runner, Akka, fs2) cancelled before that never released it - the HTTP response stayed open.
  The run is now claimed when such a consumer opens it, and released however it ends.
- **`jdk`: a URL without a valid host** (e.g. a host name with `_`) or without an `http` /
  `https` scheme fails with "Invalid request URL" without quoting it - `java.net.http`'s own
  error quoted the whole URL, query parameters (API keys) included.

**Docs**

- A refused connection is not a `CequenceWSException` on every engine (Play, `pekko-http`,
  `zio-http`, `jdk`: a `ConnectException` or a wrapper of it; `sttp`: a `CequenceWSException`) -
  the architecture and sites pages said failures were typed the same on every engine.
- `zio-http` re-encodes the sub-delimiters `! $ & ' ( ) + , ; =` inside a path segment and a
  `%20` in an endpoint's query as `+` (`wireUrl` reports what is sent) - zio-http's client has
  no way to send a path as given.
- `jdk`: a burst of many first calls to an HTTP/2 host can hit the connect timeout - until its
  first connection is up, `java.net.http` opens one per request.
- `SttpWSClientEngine` closes the sttp backend it is given (the engines-page said no explicit
  factory's engine touches its environment on `close()`).

## 1.2.0 (2026-11-12) - backend-neutral streaming

**New**

- `AsyncStream`, a stream type every streaming engine returns and every consumer runs: plain
  `Future`s, Akka, Pekko, fs2 (`ws-client-fs2`) or ZIO (`ws-client-zio`) - see
  [Streaming](docs/streaming.md). An engine's own stream comes back as itself: an Akka / Pekko
  engine's `Source`, the `zio-http` engine's `ZStream` (no bridge).
- Binary-safe `Response.bytes` on every engine, and download helpers on the service bases
  (`execGETBytes`, `execGETStream`, ...).
- `TransportSettings.httpVersion`: pins HTTP/1.1 or HTTP/2 on `jdk`; unset, the default, it
  stays `java.net.http`'s own choice as in 1.1.x (HTTP/2 where the server offers it).
- A neutral `AsyncScheduler` (timers without an actor system), `PollingHelperCore` and
  `ParallelServiceAdapters.parallelTakeFirst` in the Akka-free core.
- Scala 3 (3.3+) artifacts of the Pekko modules and `pekko-http`.
- The stream layer is verified beyond its tests: bounded-exhaustive specs, model checks, TLA+
  specs - see [Verification](docs/verification.md).

**Behavior changes**

- **JSON request bodies** on `jdk`, `sttp`, `pekko-http` and `zio-http` are rendered exactly as
  the Play engines render them (Play's `Json.toBytes`: characters outside the Basic Multilingual
  Plane, such as emoji, go out as `\uXXXX` escapes). The body bytes change for request signers;
  `engine.renderJsonBody` returns them.
- **`jdk` query parameters** are RFC 3986-encoded, like the Play engines': a space is sent as
  `%20` (was `+`).
- **Restricted headers:** `jdk` - and `sttp` on its own JDK backend - drop a header
  `java.net.http` sets itself (`Host`, `Connection`, `Content-Length`, `Expect`, `Upgrade`) with
  a one-time warning instead of failing the request.
- **Streams:** an oversized frame fails with the typed `CequenceWSFrameTooLongException` (a
  `CequenceWSException`; message unchanged); a stream's non-2xx failure is logged at DEBUG
  instead of ERROR (it still reaches the caller as `CequenceWSHttpStatusException`).

- **Play WS 2.2.18 on the Akka flavor, Scala 2.13** (`play-akka`, `play-akka-stream`; was
  2.1.11): the shaded AsyncHttpClient / Netty move from 2.10.5 / 4.1.45 to 2.16.1 / 4.1.138 -
  the line the Pekko flavor is on - and Akka to 2.6.21. **These two artifacts now need Java
  11+ on Scala 2.13.** Netty 4.1.138 parses responses more strictly (bare-LF line ends,
  `Content-Length` together with `Transfer-Encoding`, control characters in headers are
  rejected). The decompression limit is now AsyncHttpClient's own - same property
  (`play.shaded.ahc.org.asynchttpclient.maxDecompressedResponseSize`), same default. Scala 2.12
  stays on Play WS 2.1.11 and Scala 3 on 2.2.0-M2, the last releases for them.
- **Play WS no longer brings its own play-json:** the Akka-flavor Play modules excluded it under
  a name that matched nothing; they now exclude `play-json_<scala version>`, so the play-json on
  the classpath is the one `ws-client-core` declares (2.8.2 on Scala 2.12 / 2.13), unless your
  build asks for a newer one.

**Fixes**

- A deadlock of `jdk` / `zio-http` streams - a downstream cancel or request racing the next
  element or the end of the response.

**Compatibility**

- `TransportSettings` gained a field: code compiled against 1.1.x keeps working (construction,
  `copy`, accessors and pattern matches), except, on Scala 2, an explicit call of its synthetic
  `unapply`, whose result is now a three-element tuple.
- Use one version for all ws-client artifacts on a classpath: the interop modules call core
  internals.
- The Scala 2.13 artifacts are built with Scala 2.13.18 (was 2.13.11) and depend on that
  scala-library; sbt 1.10+ asks for a `scalaVersion` of at least 2.13.18 then.

## 1.1.5 (2026-11-05) - security fixes

- **Query parameters on the Play engines** (`play-akka`, `play-pekko` and their `-stream`
  variants) are now percent-encoded, as on every other engine. Before, `params` and
  `extraParams` went into the URL verbatim: a `#` cut the query off (with every parameter after
  it, extra params included), `&` and `=` split a value, and `+` read as a space.
  **Behavior change:** if you pre-encoded values for the Play engines, stop - a pre-encoded
  `a%20b` is now sent as the literal text `a%20b`. A query written into the endpoint string
  itself is still sent byte for byte.
- **Proxy `CONNECT` on the Play engines:** a proxy's non-200 reply to `CONNECT` now fails the
  request. Before, the Play engines took such a reply as the https site's own response, so the
  proxy - or anyone on the plain-HTTP hop to it - could make up an "HTTPS" response (e.g. a 202
  with any body).
- **Response-body timeouts on `jdk` and `sttp`:** `requestTimeout` now covers the response body.
  `java.net.http`'s request timeout stops at the response headers, so a server that sent the
  headers and then stalled hung the call forever (on `sttp` also holding a thread of the global
  `ExecutionContext`); it now fails with an `HttpTimeoutException` and the connection is closed.
  **Behavior change:** `jdk` streams (SSE / JSON) now fail after `readTimeout` without data
  while the consumer waits for it (default: `requestTimeout`; before, `jdk` ignored
  `readTimeout`). Time the consumer is busy does not count, so long healthy streams are
  unaffected.
- **`pekko-http`:** a response that arrives after `requestTimeout` is aborted (connection
  closed) instead of being read to its end. The per-host pool now allows 1024 connections / 2048
  open requests (pekko-http's default: 4 / 32, which queued every call to a host behind its slow
  ones), unless your configuration sets its own values. A copy of the engine on the same actor
  system shares its per-host pools.
- **`asSafe` error messages** (`JsonUtil.JsonOps`) show a compact excerpt of the mismatching
  JSON, at most 500 characters, instead of pretty-printing the whole value twice (a 643 KB
  response could exhaust a 512 MiB heap). **Behavior change:** the message is no longer wrapped
  in "Error thrown while processing a JSON".
- **json-repair:** a text that is exactly one valid JSON value is now decoded as such
  (`Json.parse`, plus the `"true"` / `"false"` / `"null"` and `convertNumbers` coercions where
  they applied before). Before, valid nested JSON went through the repair parser, where string
  content could add, replace or drop sibling members. **Behavior change:** such documents now
  decode exactly, and objects with more than 4 keys keep their key order. Malformed input
  repairs as before.

## 1.1.4 (2026-10-25) - security hardening and json-repair fixes

**Security**

- **No cookie jar on the Play engines** (`play-akka`, `play-pekko` and their `-stream`
  variants). They ran on the shaded AsyncHttpClient's builder default - ONE cookie store for the
  whole engine, shared by every `SiteBinding` - so a `Set-Cookie` that one site or tenant
  received was sent on later requests of every other `SiteBinding` with a matching host name
  (any port; on the Akka flavor also a host that a response named in its `Domain` attribute).
  Play's own client configuration disables that store; ws-client builds the AHC configuration
  itself and kept it. Now no engine stores or replays cookies (the other engines never did):
  `Set-Cookie` headers still show up in `RichResponse.headers`, and a site that needs a cookie
  sends it itself - e.g. a `Cookie` header in its `WsRequestContext`. **Behavior change** only
  for code that relied on the Play engines' implicit cookie continuity (e.g. sticky-session
  cookies): pass the cookie explicitly.
- **Redirect following is off explicitly on the Play engines.** They relied on the shaded
  AsyncHttpClient's default, which `-Dplay.shaded.ahc.org.asynchttpclient.followRedirect=true`
  flips JVM-wide - and then re-sent bodies and custom secret headers such as `X-Api-Key` (on the
  Akka flavor `Authorization` and `Cookie` too: CVE-2026-40490, CVE-2026-45300) to whatever
  origin a redirect named.
- **Bounded decompression on the Akka flavor** (`play-akka`, `play-akka-stream`: play-ws 2.1.11
  / 2.2.0-M2 with a shaded AsyncHttpClient 2.10.5 / 2.12.3, which inflates gzip / deflate
  response bodies without any limit - CVE-2026-85721; a 510 KB response exhausted a 768 MB
  heap): a response whose decompressed body exceeds 256 MiB now fails with a
  `DecompressionException` - the Pekko flavor's AsyncHttpClient 2.16.1 limit, set by the same
  property, `play.shaded.ahc.org.asynchttpclient.maxDecompressedResponseSize` (`0` or less: no
  limit). The limit counts the whole response, so a long-lived gzip / deflate-encoded SSE or
  JSON stream on `play-akka-stream` now fails once it has decompressed 256 MiB, as it already
  does on `play-pekko-stream`; raise the limit or set it to `0` for such streams.
- The Akka flavor's shaded Netty (4.1.45 / 4.1.60) still has known CVEs that a client does not
  reach (HTTP/2, SPDY, SNI, CORS and server-side decoders); the Pekko flavor's (4.1.138) has
  none.
- **Dependency updates** that clear scanner findings with no reachable vulnerability: the Scala
  2.12 artifacts move from Akka 2.6.1 to 2.6.20 (2.6.1 pulled protobuf-java 3.10.0),
  `play-akka-stream` to akka-http 10.5.3, and `zio-http` declares Bouncy Castle 1.86 directly
  (zio-http pulls 1.84 through netty-pkitesting).
- **Multipart:** a quote, CR or LF in a caller-supplied data-part name, file key or display
  file name can no longer add parameters, part headers or a content prefix to its part (on
  `pekko-http` such a name in a data part or file key dropped the part's
  `Content-Disposition`). It is now encoded as `%22`, `%0D`, `%0A` (the browser / RFC 7578
  encoding Play 2.8+ uses) on every engine, except in a display file name on `pekko-http`,
  which pekko-http renders itself, as before: `?` in place of each such character, plus the
  name RFC 5987-encoded in a `filename*` parameter. Other names go out byte-for-byte as before,
  except a data-part name that is not an HTTP token (e.g. `tags[]`), which the Play and
  in-memory bodies now quote like every other engine does.
- **`sttp`:** a failed call's exception no longer carries the request URI - sttp's own messages
  included it in full, query-parameter API keys (`extraParams`) included; refused / reset
  connections and read failures now arrive as a `CequenceWSException` (with the transport
  exception as its cause) instead of the raw `SttpClientException` - a site `recoverErrors`
  matching sttp types needs to match the Cequence type or the cause.

**Fixes**

- **File names:** a file whose display name is only dots (e.g. `...`) no longer fails the
  request with a `NoSuchElementException` (the default content-type lookup by extension), and a
  file name without a dot is no longer taken as its own extension: a file named e.g. `pdf` or
  `json` went out as `application/pdf` / `application/json`, and now gets no content type, like
  any other name without an extension (an explicit `contentType` still applies).
- **SSE framing on `jdk` / `zio-http`** costs linear time per received chunk (a chunk of many
  tiny or blank frames was quadratic: a 1 MiB chunk took about 35 s of CPU).
- **`play-akka-stream` on Scala 3 streams incrementally.** Play WS 2.2.0-M2, the last Play WS
  built for Scala 3.2, implements `stream()` as its buffered `execute()`, so an SSE / JSON
  stream delivered all of its events only once the response had ended, and cancelling the
  stream could not abort the request. The engine now takes the client's own streaming path, as
  Play WS 2.1.x and 3.x do.

**json-repair**

- Input nested deeper than the calling thread's stack (a few KB of `[`) now fails with an
  ordinary `IllegalArgumentException` instead of a `StackOverflowError`, which escaped `Try` /
  `NonFatal` recovery and left a `Future` running the repair incomplete forever (repair results
  unchanged).
- Large arrays or many concatenated top-level values repair in linear time (200,000 elements:
  minutes before, well under a second now; repair results unchanged).
- `fromFile` threw a `StringIndexOutOfBoundsException` on a file with any multibyte (non-ASCII)
  character (and with a small `chunkLength` it could garble such characters instead) - the file
  is now decoded at once, in the platform charset as before, and repaired exactly like the same
  string (`chunkLength` no longer has an effect).
- A top-level `null` after the first value (e.g. `[1] null` with `handleLiterals = true`) threw
  a `NullPointerException` - it is now kept as a value, like `true` / `false`.
- A repair no longer loops forever, allocating until the heap is exhausted, on an array value
  that consumes no input (e.g. `[{"a": {""}}, b"c": 1]`).
- Trimming trailing whitespace is linear (a run of 200,000 spaces inside a broken string took
  over a minute).
- **Escape sequences** in strings on the repair path - which valid nested JSON takes too - are
  decoded the way a JSON parser decodes them. Before, `\n`, `\t`, `\r`, `\b` and `\\` kept
  their backslash next to the decoded character (`"x\ny"` came back as `x\`, a line break, `y`;
  a trailing `\n` as a stray backslash), `\uXXXX`, `\/` and `\f` were not decoded at all, and an
  escaped quote in a single-quoted string (`'it\'s'`) kept its backslash. **Behavior change:**
  repaired strings that contain escape sequences come out different - correct now - and, because
  some repair heuristics look at the decoded text (duplicate keys inside arrays, the `"true"` /
  `"null"` coercion, empty strings), so does the shape of some broken inputs' repairs.
- **Numbers** no longer change on the repair path, which valid nested JSON takes too: an
  exponent's `+` sign ended the number there (`2.50E+3` came back as `2.5`, the rest of it as
  debris), and every number became a double or a long, so digits beyond a double's precision
  were rounded (`0.255621758985604992` came back as `0.255621758985605`), a tiny number became
  `0`, a huge one (`1e400`) failed the repair with a `NumberFormatException`, and an integer
  beyond `Long` came back as a string. Numbers now repair the way Jackson / play-json parse
  them (to play-json's 34 significant digits). **Behavior change** for `repairJsonAsValue`:
  such a number is now a `BigDecimal` - a number a `Double` / `Long` holds exactly keeps that
  type.

## 1.1.3 (2026-10-16) - SSE comment frames no longer fail a JSON stream

- Every streaming engine (`play-akka-stream`, `play-pekko-stream`, `pekko-http`, `jdk`,
  `zio-http`) now ignores SSE comment lines - lines starting with `:`, which servers send as
  keep-alives while a slow model works (OpenRouter's `: OPENROUTER PROCESSING`, OpenAI's bare
  `:`) - and blank frames. Before, a comment-only frame was parsed as JSON and failed the whole
  stream with `JSON marshaller problem - response is not a JSON`.
- Comment lines inside a `data:` event are dropped as well; the `data:` field is recognized at
  a line start only, with or without the space after the colon (a payload mentioning `data: `
  inside a string value is no longer cut there); comment lines before a raw non-`data:` payload
  are dropped; CR and CRLF line breaks inside a frame are understood; and `[DONE]` is
  recognized with surrounding whitespace.
- The frame delimiter itself is unchanged (`\n\n` by default): servers that terminate events
  with `\r\n\r\n` still need the `framingDelimiter` argument of `execJsonStream`.
- Additive API change: `JsonStreamFrames.FrameResult` gains the `Skip` case, so an exhaustive
  match on `parseFrame` results needs a `Skip` arm.

## 1.1.2 (2026-10-14) - TLS 1.3 on the Play engines; Pekko flavor on play-ws 3.0.14

- **TLS:** the Play WS engines (`play-akka`, `play-pekko` and their `-stream` variants) now
  offer the JDK's default TLS client protocols - `TLSv1.3, TLSv1.2` on JDK 11+, the same list
  the `jdk` / `sttp` engines use (`jdk.tls.client.protocols` and `jdk.tls.disabledAlgorithms`
  apply). Before, they offered the shaded AsyncHttpClient's shipped default, `TLSv1.2, TLSv1.1,
  TLSv1` (current JDKs enable only 1.2 of those), so hosts that accept only TLS 1.3 failed the
  handshake (e.g. "close_notify during handshake"). The other engines already offered TLS 1.3
  via the JDK / Netty defaults.
  - An explicitly configured AHC list stays in force:
    `-Dplay.shaded.ahc.org.asynchttpclient.enabledProtocols=...` (also the no-code fix on 1.1.1:
    `...=TLSv1.3,TLSv1.2`), or that key in an `ahc.properties` resource under
    `play/shaded/ahc/org/asynchttpclient/config/` - the only place the shaded AHC reads it from
    (a classpath-root `ahc.properties` is ignored).
  - TLS 1.3 needs JDK 11+: the Scala 2.12 / 2.13 Akka artifacts (play-ws 2.1.11, shaded Netty
    4.1.45) enable TLS 1.3 cipher suites only on Java 11+, so on Java 8 they keep negotiating
    TLS 1.2 whatever the JDK offers; on a JSSE without TLS 1.3 the engines keep working with
    what it offers, and TLS 1.0 / 1.1 are offered only where the JDK itself enables them.
- **Pekko flavor on play-ws 3.0.14**, whose shaded AsyncHttpClient 2.16.1 fixes CVE-2026-40490
  and CVE-2026-45300 (credentials / cookies re-sent on a cross-origin redirect). Neither was
  exploitable through ws-client, as no engine follows redirects, but dependency scanners flag
  the old shaded jar. Its shaded Netty (4.1.138, from 4.1.118) is also stricter: responses with
  bare-LF header lines, `Content-Length` together with `Transfer-Encoding: chunked`, or control
  characters in header values now fail instead of being tolerated. The Akka flavor stays on
  play-ws 2.1.11, the last release for Scala 2.12.
- **Security fix:** the `zio-http` engine now verifies server certificates and host names
  against the JVM's default trust store - zio-http's own client default is Netty's insecure
  trust manager, which accepted any certificate. A ZIO application running the engine on its
  own `Client` (`ZioHttpWSClientEngine(client)` / `.layer()`) must configure that client's
  `.ssl(...)` itself.

## 1.1.1 (2026-09-28) - classifying HTTP errors of streamed calls

- A streamed call's non-2xx failure is now a structured `CequenceWSHttpStatusException`
  carrying `statusCode` and `body` (its message is unchanged), and so is the default
  `handleErrorCodes` failure of non-streamed calls.
- To get your service's own classification (`handleErrorCodes`) for stream errors too - as the
  non-streamed calls always had it - either extend `WSClientWithEngineOutputStreamingBase` and
  use its service-level `execJsonStream` / `execRawStream`, or append
  `.mapError(mapHttpStatusErrors)` to engine-level `engine.execJsonStream(site, ...)` calls.

## 1.1.0 (2026-09-27)

**New:** the `ws-client-zio-http` engine (engine id `zio-http`; zio-http / Netty + the ZIO
runtime) - see [Engines](docs/engines.md).

**⚠️ Upgrading to 1.1.0 - behavior changes**

- **No logging backend is shipped anymore.** `logback-classic` used to come transitively; add
  your own SLF4J backend (e.g. logback).
- **The sttp engine no longer follows redirects** - a 3xx comes back as a non-acceptable
  status, as on every other engine.
- **Streaming calls fail on a non-2xx status**, on every engine, with a `CequenceWSException`
  (`"<service>: HTTP 401 - <start of the error body>"`) instead of feeding the error page to
  the SSE / JSON parser. At most 4 KiB of the error body are read, within 10 s (or the request
  timeout, if shorter).
- **Multipart uploads send the file's base name**, never its local path, unless a display name
  is given.
- **Repeated form keys keep every value** (URL-encoded and multipart bodies) on every engine -
  previously some engines kept only the last one.
- **`DirectWSClient`** defaults a scheme-less URL to `https://` and rejects schemes other than
  http / https.
- **Jackson 2.22** is declared directly (play-json pins 2.11.4, affected by CVE-2025-52999 and
  CVE-2020-36518): deeply nested JSON now fails with a `CequenceWSException`, and a single JSON
  string value longer than Jackson's default maximum length no longer parses.
- **JsonRepair** keeps apostrophes inside values and keys on its repair path, and no longer
  crashes on values that are a single quote character.
- Proxy URLs are no longer echoed in logs or error messages (only host and port).

## 1.0.0 (2026-07-22)

- **Pluggable engines:** the engine-discovery SPI (`WSClientEngineRegistry`), a site-stateless
  engine contract (the site rides on every call as a `SiteBinding`), and new backends next to
  Play WS on Akka - the Pekko flavor (`ws-client-play-pekko`, `ws-client-play-pekko-stream`),
  `ws-client-jdk`, `ws-client-sttp` and `ws-client-pekko-http`.
- **⚠️ Upgrading from ≤ 0.8.1 - artifact rename.** The Akka-based Play modules were renamed
  for symmetry with the Pekko flavor: `ws-client-play` → `ws-client-play-akka` and
  `ws-client-play-stream` → `ws-client-play-akka-stream`. The old and new artifacts contain the
  same packages and classes but have different artifact ids, so dependency resolution does
  **not** evict the old ones - see
  [Compatibility and upgrading](docs/compatibility.md#artifacts-renamed-in-100) for the
  exclusion rule.
