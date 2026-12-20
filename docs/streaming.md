# Streaming 🌊

[← back to the README](../README.md)

Streamed responses - SSE / JSON frames and raw bytes - come in several types. This page shows
which stream abstraction you get where, then covers the backend-neutral `AsyncStream` (since
1.2.0) in depth: semantics, operators, interop with Akka, Pekko, fs2 and ZIO, and downloads.

## Stream abstractions at a glance

| Stream type | Module | You get it from | Use it when |
|---|---|---|---|
| `AsyncStream[A]`, `AsyncPipe[A, B]` | ws-client-core | `execJsonAsyncStream` / `execRawAsyncStream` on every streaming engine; services on `WSClientWithEngineAsyncStreamingBase` | your code should not pick a streaming library: runs on plain `Future`s, converts to every type below |
| Akka `Source` | ws-client-core-akka | `execJsonStream` / `execRawStream` on the Akka engines; `.toSource` on an `AsyncStream` | an Akka application; streamed request bodies (`execPOSTSource`) |
| Pekko `Source` | ws-client-core-pekko | the same names, on the Pekko engines | a Pekko application |
| fs2 `Stream[F, A]` | ws-client-fs2 | `.toFs2[F]` on an `AsyncStream` | a cats-effect / fs2 application |
| ZIO `ZStream` | ws-client-zio | `.toZStream` / `.toZByteStream` on an `AsyncStream` | a ZIO application (native on `zio-http`) |
| `java.util.concurrent.Flow.Publisher` | ws-client-core (JDK type) | `execJsonStreamPublisher` / `execRawStreamPublisher`; `.toPublisher` on an `AsyncStream` | any other Reactive Streams consumer |

An `AsyncStream` is an immutable **plan** - a leaf (where the elements come from) plus
operators. Whoever consumes it compiles the plan for its own library, so nothing is converted
element by element unless two different libraries really meet:

```mermaid
flowchart LR
    subgraph leaves["Where a stream starts"]
        eng["an engine's response<br/>(Source, ZStream or Flow.Publisher)"]
        own["your own source<br/>(collection, future, publisher,<br/>InputStream, fs2 / ZIO stream)"]
    end

    plan["AsyncStream<br/>a plan: leaf + operators<br/>(cold, re-runnable)"]

    subgraph runs["Who runs it"]
        neutral["plain Futures<br/>runForeach, runFold, ..."]
        akka["Akka / Pekko Source<br/>.toSource"]
        fs2["fs2 Stream<br/>.toFs2"]
        zio["ZIO ZStream<br/>.toZStream"]
        pub["Flow.Publisher<br/>.toPublisher"]
    end

    eng --> plan
    own --> plan
    plan --> neutral
    plan --> akka
    plan --> fs2
    plan --> zio
    plan --> pub
```

Streamed **request** bodies exist only `Source`-typed: `execPOSTSource` / `execPOSTSourceRich`
on the Akka / Pekko engines (`StreamedEngineRegistry.inputStreamed()`,
`WSClientWithEngineInputStreamingBase` for services).

## A streamed call

```mermaid
sequenceDiagram
    participant C as Consumer
    participant S as AsyncStream
    participant E as Engine
    participant H as HTTP server

    C->>S: build (map, filter, ...)
    Note over S: no I/O - the stream is cold
    C->>S: run (runForeach, toSource, ...)
    S->>E: start
    E->>H: request
    H-->>E: status and headers
    alt a non-2xx status
        E-->>C: the stream fails (CequenceWSHttpStatusException)
    else 2xx
        loop on demand
            H-->>E: bytes
            E-->>S: frame (SSE event, JSON value, Bytes)
            S-->>C: element
        end
    end
    opt the consumer stops early (cancel, take(n))
        C->>S: cancel
        S->>E: cancel
        E->>H: the request is aborted
    end
```

Every engine checks the HTTP status **before** it exposes a streamed body: a non-2xx status
fails the stream with a `CequenceWSHttpStatusException(statusCode, body)` (at most 4 KiB of the
error body are read). SSE comment lines (`:` keep-alives) and blank frames are skipped, `[DONE]`
ends the stream, and a frame longer than `maxFrameLength` fails it with a
`CequenceWSFrameTooLongException`. The frame delimiter is `\n\n` by default; servers that
terminate events with `\r\n\r\n` need the `framingDelimiter` argument.

## Status and headers first: `execStreamRichCall`

The streams above fail on a non-2xx status and never show the response headers. Some protocols
need both before the body is read: a request answered with either JSON or an event stream,
depending on the response's `Content-Type`; a session id sent back in a header (as in MCP's
Streamable HTTP); a 404 that is an answer, not a failure. `execStreamRichCall` (since 1.4.0)
sends a request as `execRich` does (any method, any `RequestBody`) and completes **as soon as
the status and headers arrived** with a `RichStreamResponse`:

- `status` and `headers` (`header(name)` / `headerValues(name)` compare names
  case-insensitively);
- `body`: for a status in `acceptableStatusCodes` (by default any 2xx, as on the streams above),
  the body as received (binary-safe); for any other, `None`, and `status.message` holds the
  start of the body, decoded as UTF-8 (at most 4 KiB, read within 10 s), where a `RichResponse`
  holds all of it.

```scala
import io.cequence.wsclient.domain.CequenceWSHttpStatusException
import io.cequence.wsclient.stream.ZioInterop._

engine
  .execStreamRichCall(site, "mcp", "POST", body = RequestBody.jsonText(request),
    extraHeaders = Seq("Accept" -> "application/json, text/event-stream"),
    acceptableStatusCodes = Seq(200, 202, 404))
  .toZIO
  .flatMap { response =>
    val session = response.header("Mcp-Session-Id")
    response.status.code match {
      case 404 =>
        ZIO.succeed(response.discard()) *> ZIO.fail(new SessionExpired(response.status))
      case 202 =>
        ZIO.succeed(response.discard()).as(Chunk.empty)
      case _ =>
        (response.header("Content-Type"), response.body) match {
          case (Some(t), Some(body)) if t.startsWith("text/event-stream") =>
            // JSON events, framed as execJsonStream frames them
            body.via(JsonStreamPipes.jsonFrames()).toZStream.runCollect
          case (_, Some(body)) =>
            body.runToBytesCall(1024 * 1024).toZIO.map(bytes => Chunk(Json.parse(bytes.toArray)))
          case (_, None) =>
            val status = response.status
            ZIO.fail(
              new CequenceWSHttpStatusException(s"HTTP ${status.code}", status.code, status.message)
            )
        }
    }
  }
```

- **The body is single-run.** Run it to its end, cancel its run, or `discard()` a body you
  will not read (it is started and cancelled at once, which aborts the request): an abandoned
  body holds its connection until the server closes it (or, on engines whose idle timer is
  already running, until that timeout fires; on `jdk` the body idle timeout starts only once
  `response.body` is read). A second run fails.
- **Cancelling** the call before the head arrived aborts the request at once on `zio-http` and
  `jdk` with Java 16+, and once the head arrives on `jdk` with Java 11 and on the Akka / Pekko
  engines. On `zio-http` the call and the body are native ZIO (`toZIO`, `toZStream`,
  `toZByteStream`: no bridge); on the Akka / Pekko engines the body is the engine's own `Source`.
- **Time:** the wait for the head is bounded by the engine's request timeout; the streamed body
  is bounded per engine - `jdk` and `zio-http` bound only the gaps between chunks
  (`readTimeout`), `pekko-http` uses Pekko's `pekko.http.client.idle-timeout` (60 s by default,
  not `readTimeout`), and the Play stream engines cap the whole exchange by `requestTimeout`
  (60 s by default) as well as `readTimeout`. To bound the wait for the head tighter on one
  call, time the call out with an `onLate` that discards a response arriving at the very
  instant of the limit (a plain `timeout` may drop it unread, holding its request open):

  ```scala
  call.timeout(10.seconds, new TimeoutException("no head"),
    onLate = _.foreach(_.discard()), onUnscheduled = _ => ())
  ```

  Bound the body's run on its own (on ZIO, e.g. `toZStream.timeoutFail(...)(d)` per event); on
  the Play stream engines a longer streamed body also needs a larger `requestTimeout`
  (`engine.copy(...)`).
- **Failures** before the head (no connection, no head within the request timeout) go through
  the site's `recoverErrors`, as for `execRich` - a recovered response comes back buffered.
  Failures of the body carry the Cequence exception taxonomy, as the engine's other streams. A
  request that cannot be built is not wrapped in `CequenceWSException`, though it is still
  offered to the site's `recoverErrors`.
- **Engines:** `jdk`, `zio-http`, `pekko-http` and the Play stream engines stream it. A service on
  `WSClientWithEngineBase` has `execStreamRichCall` / `execStreamRich` on any engine. On a
  streaming engine the request goes to the engine's stream, so the service's own `execXRich`
  overrides do not apply to it (as to the downloads). On an engine without output streaming
  (`sttp`, the Play engines without streams) it is the service's `execRichCall`, read whole: the
  body is then one chunk (still single-run), and `status.message` is bounded as above.

**At most N bytes of an untrusted body:** `body.runToBytesPrefix(maxBytes)` (or
`runToBytesPrefixCall`) collects at most `maxBytes` and marks the result `truncated` when the
body had more - the stream is cancelled then, which aborts the request. `runToBytes(maxBytes)`
fails instead.

## Backend-neutral streaming: `AsyncStream`

Since 1.2.0 every streaming engine returns its SSE / JSON and raw byte streams also as an
`AsyncStream` (`io.cequence.wsclient.stream`, in `ws-client-core` - no Akka, Pekko, fs2 or ZIO
needed), and every consumer runs it: plain `Future`s, Akka, Pekko, fs2 or ZIO.

```scala
import io.cequence.wsclient.service.spi.WSClientEngineRegistry
import io.cequence.wsclient.stream.AsyncStream

val engine = WSClientEngineRegistry.outputStreamed()   // any engine with output streaming

val texts: AsyncStream[String] =
  engine
    .execJsonAsyncStream(site, "chat/completions", "POST", bodyParams = body)
    .map(json => (json \ "text").asOpt[String].getOrElse(""))
    .filter(_.nonEmpty)

texts.runForeach(println)           // runs on the given ExecutionContext - nothing else needed
```

### Semantics

- **Cold and re-runnable:** building a stream does no I/O; each run is a new request (so a
  re-run is a new - possibly billed - call). Every thunk (`defer`, a `stateful` init, a
  publisher factory, `future`, a `concurrently` task, a blocking `open`) runs per run.
- **Per-run state:** allocate mutable state only inside `AsyncStream.defer`, a `stateful` init
  or a `statefulMapConcat` create - never when building a stream or a pipe, or every run shares
  it.
- **Back-pressured, one consumer per run;** fan-out goes through the hot `AsyncBroadcastHub`.
- **Cancellation** travels to the leaf: it aborts the HTTP request, closes an `InputStream` or a
  blocking iterator. A downstream `take(n)` cancels the upstream after the n-th element.
- **Recursive streams** (paging, polling, reconnecting) run in constant stack when the recursive
  call is in tail position - `page ++ next`, the last stream of a `flatMapConcat`, a
  `recoverWith` or `futureStream` continuation:
  `def page(i: Int): AsyncStream[Page] = AsyncStream.future(fetch(i)).flatMapConcat(p => AsyncStream.single(p) ++ page(i + 1))`.
  The neutral interpreter and fs2 run every such shape in linear time (100,000 levels in under
  2 s), Akka / Pekko `++` / `flatMapConcat` / `futureStream` recursion too. Two shapes cost time
  quadratic in the depth: `recoverWith` recursion on Akka / Pekko (10,000 levels: about 20 s)
  and `flatMapConcat` / `futureStream` recursion on ZIO (10,000 levels: about 2.5 s, 50,000:
  over a minute). Recursion that is not in tail position (an operator applied to the recursive
  call's result) nests one level per step: on the neutral interpreter a run nested deeper than
  the thread's stack fails with a `CequenceWSException`.
- **Failures** of user functions (and failed `evalMap` futures) fail the stream with that
  exception, unwrapped; there is no resume supervision. `guaranteeCase` / `onTerminate` hooks
  run exactly once per run (`Completed` / `Failed` / `Cancelled`), and a `stateful` end hook and
  a `Completed` hook finish before the completion goes downstream. A `Cancelled` hook runs after
  the upstream was told to cancel; a `Flow.Publisher` that is serving a `request` at that moment
  gets its `cancel` when that call returns, possibly after the hook ran.

### Operators

- **Transforming:** `map`, `mapConcat`, `filter`, `filterNot`, `collect`, `evalMap` (one future
  at a time), `stateful` / `statefulMapConcat`, `scan`, `fold`, `zipWithIndex`, `take`,
  `takeWhile`, `drop`, `concat` / `++`, `flatMapConcat`, `via(pipe)`, `zipVia`, `mapError`,
  `recover`, `recoverWith`, `onTerminate` / `guaranteeCase`,
  `concurrently(task, awaitCompletion)`, `preflight`.
- **Running:** `runForeach`, `runFold`, `runToSeq`, `runHead(Option)`, `runLast(Option)`,
  `runDrain`, `run(f)` (cancellable), `toPublisher`; `describe` shows the plan (never elements).
- **Pipes and framing:** `AsyncPipe[A, B]` is a reusable transformation with the same operators
  (`AsyncPipe.of[A].map(...)`); `ByteFraming.delimiter` / `lines` and
  `JsonStreamPipes.jsonFrames` frame any byte stream exactly as the engines do. Byte streams
  carry the immutable `Bytes`.

### Interop - native round trips

A stream is a plan, so a backend runs its own streams natively: an Akka engine's stream consumed
as an Akka `Source` is that engine's own `Source`, with every operator an Akka stage -
`source.toAsyncStream.toSource eq source`; likewise the `zio-http` engine's streams consumed
with `toZStream` / `toZByteStream` are its own ZIO streams. A bridge through
`java.util.concurrent.Flow` is built only at a foreign leaf (once) or a foreign native pipe
(twice).

| Library | Module | Import | To | From |
|---|---|---|---|---|
| Akka | ws-client-core-akka | `io.cequence.wsclient.stream.SourceInterop._` | `.toSource`, `.toByteStringSource`, `.toFlow` | `.toAsyncStream`, `.toAsyncByteStream`, `.toAsyncPipe` |
| Pekko | ws-client-core-pekko | the same names | the same | the same |
| fs2 | ws-client-fs2 | `io.cequence.wsclient.stream.Fs2Interop._` | `.toFs2[F]`, `.toFs2Pipe[F]` | `.toAsyncStream` (needs an `Fs2Runner`, e.g. from an `IORuntime`), `Fs2Interop.fromFs2Pipe` |
| ZIO | ws-client-zio | `io.cequence.wsclient.stream.ZioInterop._` | `.toZStream`, `.toZByteStream`, `.toZStreamFunction` | `.toAsyncStream`, `.toAsyncByteStream` (need a `Runtime`), `ZioInterop.fromZPipeline` |

Which engine's `AsyncStream` is native to which library:

| Engine | Its stream is natively | Consumed as that type | Consumed as anything else |
|---|---|---|---|
| `play-akka-stream` | an Akka `Source` | 0 bridges | 1 bridge |
| `play-pekko-stream`, `pekko-http` | a Pekko `Source` | 0 bridges | 1 bridge |
| `zio-http` | a ZIO `ZStream` | 0 bridges | 1 bridge |
| `jdk` | a `Flow.Publisher` | 0 bridges on plain `Future`s | 1 bridge |

The `Materializer` / `Fs2Runner` / `Runtime` a conversion takes is used only when the stream is
consumed outside its own library.

**Migrating 1.x code.** For 1.x code written against Akka `Source`s,
`import io.cequence.wsclient.stream.SourceConversions._` (likewise `Fs2Conversions._`,
`ZioConversions._`) adds opt-in implicit conversions - e.g.
`stream.runWith(Sink.foreach(println))` compiles unchanged; they are `implicit def`s,
warning-free under `-feature` on Scala 2 and 3.

**Counting bridges.** Count bridges in a test with
`StreamDiagnostics.counted(stream.toSource)` - scoped to the streams compiled or started inside
it.

**Differences between backends.** Three:

- On a failure, Akka's / Pekko's stages fail fast - the failure overtakes the elements a stage
  still holds (`flatMapConcat`, `evalMap`: those in flight; `mapConcat`: the rest of that
  element's output), where the neutral interpreter, fs2 and ZIO deliver them before the failure.
- fs2 / ZIO read an iterator (`fromIterator`, a `mapConcat` result) ahead of the demand - one
  element first, then chunks doubling up to 64 - where the neutral interpreter and Akka read one
  element per demand: an iterator with side effects can be advanced past an early stop there.
- On ZIO, a ZIO stream that ends with an interruption it raised itself (e.g. joining an
  interrupted fiber) stays an interruption (`recover` / `mapError` do not apply, `onTerminate`
  sees `Cancelled`), where the other backends see a failure.

A pipe turned into an Akka `Flow` (`toFlow`) reads the flow's input once: a pipe that reads its
input twice fails there.

### Services and downloads

`WSClientWithEngineAsyncStreamingBase` is the backend-neutral counterpart of
`WSClientWithEngineOutputStreamingBase` (same method names, so porting a service is a mixin
swap): `execJsonStream` / `execRawStream` return `AsyncStream`s whose non-2xx failures go
through the service's `handleErrorCodes`, and binary-safe downloads work on every streaming
engine:

- `execGETBytes` / `execPOSTBytes` collect the body (at most `maxBytes`, 256 MiB by default).
- `execGETStream` / `execPOSTStream` complete once the body started - its first chunk arrived,
  or it ended (`None` for a 404) - with a single-run stream of the body.
- On an engine whose streams are native (the Akka / Pekko engines, `zio-http`) that body stays
  the engine's own stream: the up-front status check runs inside that backend, so a download
  consumed with `toByteStringSource` / `toZByteStream` crosses no bridge.
- A service on the plain `WSClientWithEngineBase` gets the same downloads as the protected
  `execBytesDownload` / `execStreamDownload` (GET, POST, PUT, PATCH or DELETE; body parameters
  on POST / PUT / PATCH only) - on an engine without output streaming they buffer the response
  (a single-element stream).
- A collected streamed download is bounded per engine (the Play stream engines by the request
  timeout, `jdk` / `zio-http` only by the gaps between chunks): for a total bound, run the
  stream of `execStreamDownload` and cancel it on a timer.

Buffered responses are binary-safe too: `Response.bytes` is the body exactly as received, on
every engine (the text stays in `string`); `BytesBackedResponse` is the bytes-first `Response`
for your own code. `DeferredPublisher` (a cold `Flow.Publisher` that calls its factory on
subscription - single-shot: a second subscriber gets `onError(IllegalStateException)`; wrap it
in `AsyncStream.fromPublisher(() => ...)` for a re-runnable stream) is public as well.

### More building blocks

- `AsyncBroadcastHub(upstream, bufferSize, drain)` - a hot fan-out whose `source(prefix)`
  registers a consumer per run.
- `preflight` - start a run now and fail early (e.g. on a 404) before handing the stream on (a
  stream over a native Akka / Pekko or ZIO source is preflighted by that backend, on the
  source's own materializer / runtime, and stays native).
- `AsyncStream.fromInputStream` / `fromBlockingIterator` - blocking sources read on a dedicated
  pool, the same way on every backend: a cancel never waits for a stalled read, and `close()`
  follows the last read, exactly once.
- `io.cequence.wsclient.concurrent.AsyncScheduler` / `Futures.after` / `delay` / `timeout` -
  timers without an actor system (the default is in implicit scope; `ActorSchedulers._` adapts
  an Akka / Pekko scheduler, `ZioInterop.scheduler` ZIO's clock).
- `PollingHelperCore` and `ParallelServiceAdapters.parallelTakeFirst` - Akka-free polling and
  parallel calls.

### Engine resolution

`sttp`, `play-akka` and `play-pekko` have no output streaming: resolve streamed services through
`WSClientEngineRegistry.outputStreamed`, which picks the highest-priority engine that streams -
with `play-akka` and `jdk` on one classpath, streams then run on `jdk`. See
[Engines](engines.md).

## `Source`-typed streaming (Akka / Pekko)

The Akka / Pekko engines also expose their streams directly as `Source`s - the API of 1.0 / 1.1,
unchanged:

```scala
import io.cequence.wsclient.service.spi.StreamedEngineRegistry

val engine = StreamedEngineRegistry.outputStreamed()

engine
  .execJsonStream(site, "chat/completions", "POST", bodyParams = body)   // Source[JsValue, NotUsed]
  .runForeach(println)
```

Services extend `WSClientWithEngineOutputStreamingBase` (`execJsonStream` / `execRawStream`,
with non-2xx stream failures classified through the service's `handleErrorCodes`); on
engine-level calls append `.mapError(mapHttpStatusErrors)` for the same classification.

## `Flow.Publisher`-typed streaming

Every streaming engine implements `WSClientOutputStreamCore`, whose `execJsonStreamPublisher` /
`execRawStreamPublisher` return a `java.util.concurrent.Flow.Publisher` - the JDK's Reactive
Streams type, which any Reactive Streams library can consume. An `AsyncStream` becomes one with
`.toPublisher`.
