package io.cequence.wsclient.service

import io.cequence.wsclient.domain._
import io.cequence.wsclient.stream.{AsyncCall, AsyncStream, Bytes}
import play.api.libs.json.JsValue

import java.nio.ByteBuffer
import java.util.concurrent.Flow
import scala.concurrent.Future

/**
 * Backend-agnostic output-streaming contract based on `java.util.concurrent.Flow` (Reactive
 * Streams, JDK 9+) - the family-neutral counterpart of the akka/pekko `Source`-typed
 * `WSClientOutputStreamExtraAkka`/`-Pekko`. Like every engine method, the calls are
 * site-stateless: the target service rides in the [[SiteBinding]] argument.
 *
 * Contract:
 *   - publishers are COLD: no HTTP request is fired until the first `subscribe`
 *   - publishers are SINGLE-SHOT: a second subscription is rejected with `onError` (mirroring
 *     the single-materialization semantics of the `Source`-typed API)
 *   - subscription cancellation aborts the underlying HTTP stream
 *   - `execJsonStreamPublisher` has the exact semantics of `execJsonStream`: frames are split
 *     by `framingDelimiter`, the optional `data: ` item prefix is stripped, the stream
 *     completes at the `[DONE]` sentinel, and parse/transport failures surface as `onError`
 *     carrying the Cequence exception taxonomy
 *   - `execRawStreamPublisher` delivers the response bytes chunked AS RECEIVED (no re-framing)
 *
 * Since 1.2.0 the same streams are also available as backend-neutral, COLD and RE-RUNNABLE
 * [[io.cequence.wsclient.stream.AsyncStream]]s (`execJsonAsyncStream` / `execRawAsyncStream`):
 * each run is a new request. By default they wrap the publisher methods (one factory call per
 * run); the Akka / Pekko engines return their native `Source` instead (consumed by an Akka /
 * Pekko consumer without any bridge).
 */
trait WSClientOutputStreamCore { self: WSClientEngine =>

  // narrows WSClientEngine.copy: a streaming engine copies as a streaming engine
  def copy(
    transportSettings: io.cequence.wsclient.service.spi.TransportSettings =
      this.transportSettings,
    reuseExecContext: Boolean = true
  ): WSClientEngine with WSClientOutputStreamCore

  def execJsonStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    framingDelimiter: String = JsonStreamFrames.DefaultFramingDelimiter,
    maxFrameLength: Option[Int] = None,
    stripPrefix: Option[String] = None,
    stripSuffix: Option[String] = None
  ): Flow.Publisher[JsValue]

  def execRawStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): Flow.Publisher[ByteBuffer]

  /**
   * The JSON / SSE event stream of `execJsonStreamPublisher` as a cold, re-runnable
   * [[io.cequence.wsclient.stream.AsyncStream]]: no request until a run, a new request per
   * run, cancelling a run aborts its request. A non-2xx status fails the run with a
   * [[io.cequence.wsclient.domain.CequenceWSHttpStatusException]] (since 1.2.0).
   */
  def execJsonAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    framingDelimiter: String = JsonStreamFrames.DefaultFramingDelimiter,
    maxFrameLength: Option[Int] = None,
    stripPrefix: Option[String] = None,
    stripSuffix: Option[String] = None
  ): AsyncStream[JsValue] =
    AsyncStream.fromPublisher(() =>
      execJsonStreamPublisher(
        site,
        endPoint,
        method,
        endPointParam,
        params,
        bodyParams,
        extraHeaders,
        framingDelimiter,
        maxFrameLength,
        stripPrefix,
        stripSuffix
      )
    )

  /**
   * The response bytes of `execRawStreamPublisher` (binary-safe, chunked as received) as a
   * cold, re-runnable [[io.cequence.wsclient.stream.AsyncStream]] - see
   * [[execJsonAsyncStream]] (since 1.2.0).
   */
  def execRawAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil
  ): AsyncStream[Bytes] =
    AsyncStream
      .fromPublisher(() =>
        execRawStreamPublisher(
          site,
          endPoint,
          method,
          endPointParam,
          params,
          bodyParams,
          extraHeaders
        )
      )
      // engine buffers must not be retained
      .map(Bytes.fromByteBuffer)

  /////////////////////////////////
  // STATUS, HEADERS, THEN BODY //
  /////////////////////////////////

  /**
   * A request as [[WSClientEngine.execRich]] sends it (any of GET, POST, PUT, PATCH, DELETE;
   * any [[io.cequence.wsclient.domain.RequestBody]]), whose response body is streamed (since
   * 1.4.0). Per run, the request is sent and the call completes as soon as the status and the
   * headers arrived - before any body byte is read - with a
   * [[io.cequence.wsclient.domain.RichStreamResponse]]: for a status in
   * `acceptableStatusCodes` (by default any 2xx, as on the engine's other streams) its `body`
   * is the response body as received (binary-safe), for any other its `body` is `None` and
   * `status.message` holds the start of the response body.
   *
   *   - the body is a SINGLE-RUN stream: run it to its end or cancel it
   *     ([[io.cequence.wsclient.domain.RichStreamResponse.discard]]) - an abandoned one holds
   *     its connection (see `AsyncStream.preflightCall`, whose hand-over this is)
   *   - interrupting the call before it completed aborts the request (on jdk: on Java 16+ -
   *     Java 11 aborts it once its head arrived); on zio-http the call and the body are native
   *     ZIO (`toZIO`, `toZStream`)
   *   - a failure before the head (no connection, no response head within the request timeout)
   *     goes through the site's `recoverErrors`, as for `execRich` - a recovered response is
   *     served buffered; failures of the body carry the Cequence exception taxonomy, as the
   *     engine's other streams
   *   - time: the wait for the head is bounded by the engine's request timeout; the body as on
   *     the engine's other streams (the gaps between chunks, by the read timeout). To bound
   *     the wait for the head tighter, use `timeout` with an `onLate` that discards a late
   *     response (a plain `timeout` may drop a response that arrives at the very instant of
   *     the limit, holding its request open)
   *
   * Every ws-client engine with output streaming streams it (jdk, zio-http, pekko-http, the
   * Play stream engines); an engine that does not implement [[responsePartStream]] reads the
   * response whole first (its body is then one chunk). A service on any engine has it as
   * `execStreamRichCall`.
   */
  def execStreamRichCall(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = 200 to 299
  ): AsyncCall[RichStreamResponse] =
    WSClientEngine.withRequestMethodCall(method, body) { normalized =>
      val acceptable = acceptableStatusCodes.toSet
      val owner = site.label.getOrElse(getClass.getSimpleName)

      RichStreamResponses.fromParts(
        () =>
          responsePartStream(
            site,
            normalized,
            endPoint,
            endPointParam,
            params,
            body,
            extraHeaders,
            acceptable
          ),
        acceptable,
        site.recoverErrors.map(_(s"$owner.$endPoint")),
        owner
      )(ec)
    }

  /** [[execStreamRichCall]], run (since 1.4.0). */
  def execStreamRich(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    body: RequestBody = RequestBody.Empty,
    extraHeaders: Seq[(String, String)] = Nil,
    acceptableStatusCodes: Seq[Int] = 200 to 299
  ): Future[RichStreamResponse] =
    execStreamRichCall(
      site,
      method,
      endPoint,
      endPointParam,
      params,
      body,
      extraHeaders,
      acceptableStatusCodes
    ).toFuture(ec)

  /**
   * The engine's side of [[execStreamRichCall]]: per run, the request (its method already
   * checked and upper-case), and the response as parts - its [[ResponseHead]] FIRST, as soon
   * as the status and headers arrived, then, for an `acceptable` status, the body's chunks;
   * for any other status the head carries the start of the body (at most
   * `EngineSupport.MaxErrorBodyBytes`, read within `EngineSupport.ErrorBodyReadTimeoutMs`) and
   * the stream ends. Failures carry the engine's stream taxonomy; the site's `recoverErrors`
   * is applied by [[execStreamRichCall]], not here. The default reads the response whole
   * ([[WSClientEngine.execRichCall]]) and serves its body as one chunk.
   */
  protected[wsclient] def responsePartStream(
    site: SiteBinding,
    method: String,
    endPoint: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] =
    AsyncStream.unwrapCall(
      execRichCall(
        site.copy(recoverErrors = None), // applied once, by execStreamRichCall
        method,
        endPoint,
        endPointParam,
        params,
        body,
        extraHeaders,
        RichStreamResponses.AnyStatus
      ).map(RichStreamResponses.buffered(_, acceptable))
    )
}
