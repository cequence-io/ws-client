package io.cequence.wsclient.domain

import io.cequence.wsclient.service.ws.EngineSupport
import io.cequence.wsclient.stream.impl.NeutralRunner
import io.cequence.wsclient.stream.{AsyncCall, AsyncStream, Bytes}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

/**
 * A response whose body is streamed (since 1.4.0): the status and headers as they arrived,
 * before any body byte is read - the streaming counterpart of [[RichResponse]], from
 * `execStreamRichCall`.
 *
 *   - a status among the call's acceptable status codes: `body` is the response body, as
 *     received (binary-safe), and `status.message` is empty
 *   - any other status: `body` is `None` and `status.message` holds the start of the response
 *     body, decoded as UTF-8 (at most 4 KiB; on a streaming engine read within 10 s) - where a
 *     [[RichResponse]] holds the whole of it
 *
 * The body is a SINGLE-RUN stream: a second run fails. On an engine with output streaming it
 * holds its connection until it is run to its end or cancelled - [[discard]] releases a body
 * that will not be read; an abandoned one holds the connection until the server or an idle
 * timeout closes it. (On an engine without output streaming the body was read whole before the
 * call completed.)
 */
trait RichStreamResponse {

  def status: StatusData

  def headers: Map[String, Seq[String]]

  def body: Option[AsyncStream[Bytes]]

  /**
   * Releases a body that will not be read: its run is started and cancelled at once, which
   * aborts the request (the connection is not reused). Nothing for no body, or a body that was
   * run already.
   */
  def discard(
  )(
    implicit ec: ExecutionContext
  ): Unit =
    body.foreach(_.run(_ => ()).cancel())

  /** The first value of the header `name`, which is compared case-insensitively. */
  def header(name: String): Option[String] =
    headerValues(name).headOption

  /** All values of the header `name`, which is compared case-insensitively. */
  def headerValues(name: String): Seq[String] =
    headers.collect {
      case (key, values) if key.equalsIgnoreCase(name) => values
    }.flatten.toSeq
}

private[wsclient] final case class SimpleRichStreamResponse(
  status: StatusData,
  headers: Map[String, Seq[String]],
  body: Option[AsyncStream[Bytes]]
) extends RichStreamResponse

/**
 * What an engine's response stream delivers for `execStreamRichCall` (since 1.4.0): the
 * [[ResponseHead]] first (as soon as the status and headers arrived), then - for an acceptable
 * status - the body's chunks as [[ResponseChunk]]s.
 */
sealed trait ResponsePart

/**
 * The response head emitted first by `WSClientOutputStreamCore.responsePartStream` (since
 * 1.4.0).
 *
 * @param errorBody
 *   for a status that is not acceptable: the start of the body (at most 4 KiB; the stream then
 *   ends)
 */
final case class ResponseHead(
  code: Int,
  headers: Map[String, Seq[String]],
  errorBody: Option[String]
) extends ResponsePart

/** A body chunk emitted after [[ResponseHead]] for an acceptable status (since 1.4.0). */
final case class ResponseChunk(bytes: Bytes) extends ResponsePart

private[wsclient] object RichStreamResponses {

  // every status: a buffered request that reads the body whatever the status
  val AnyStatus: Seq[Int] = 100 to 599

  /**
   * Per run: `parts()` preflighted - the call completes with the response once its head
   * arrived. For a status that is not acceptable the stream (which ended with its head) is run
   * out, releasing what it held. The response is built where the stream is handed over
   * (`preflightCallMap`): a call interrupted at that instant drops no open request. A failure
   * before the head goes through `recover`, if given (as the site's `recoverErrors` for
   * `execRich`); the recovered response is served buffered.
   */
  def fromParts(
    parts: () => AsyncStream[ResponsePart],
    acceptable: Int => Boolean,
    recover: Option[PartialFunction[Throwable, RichResponse]],
    owner: String
  )(
    implicit ec: ExecutionContext
  ): AsyncCall[RichStreamResponse] = {
    // the recovery is a part of the hand-over too: an operator after it could drop the body
    val recovery: PartialFunction[Throwable, AsyncCall[RichStreamResponse]] =
      recover.fold(PartialFunction.empty[Throwable, AsyncCall[RichStreamResponse]])(pf => {
        case e if pf.isDefinedAt(e) =>
          Try(pf(e)) match {
            case Success(recovered) =>
              fromParts(() => buffered(recovered, acceptable), acceptable, None, owner)
            case Failure(failure) => AsyncCall.failed[RichStreamResponse](failure)
          }
      })

    AsyncCall.defer {
      // per run: the head the run's stream delivered first
      val head = new AtomicReference[ResponseHead]()

      AsyncStream
        .orFailed(parts())
        .map {
          case first: ResponseHead =>
            head.compareAndSet(null, first)
            first
          case chunk => chunk
        }
        .preflightCallMap[RichStreamResponse] { preflighted =>
          Option(head.get()) match {
            case Some(ResponseHead(code, headers, None)) =>
              SimpleRichStreamResponse(
                StatusData(code, ""),
                headers,
                Some(preflighted.collect { case ResponseChunk(bytes) => bytes })
              )
            case Some(ResponseHead(code, headers, Some(errorBody))) =>
              // the stream ended with its head: release what it held natively where possible
              // (no neutral-EC hop for ZIO / Akka / Pekko leaves)
              NeutralRunner.discardPreflighted(preflighted)(ec)
              SimpleRichStreamResponse(StatusData(code, errorBody), headers, None)
            case None =>
              // an engine that broke the contract: release the run, fail the call
              NeutralRunner.discardPreflighted(preflighted)(ec)
              throw new CequenceWSException(s"$owner: a response stream without its head.")
          }
        }(recovery)
    }
  }

  /**
   * A response read whole (requested with [[AnyStatus]]) as parts: its head, then - for an
   * acceptable status - its body as one chunk; for any other status the head carries the start
   * of the body, as an engine's own stream does.
   */
  def buffered(
    response: RichResponse,
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] = {
    val code = response.status.code
    val body = response.response.map(_.bytes)

    if (acceptable(code))
      AsyncStream.fromIterable(
        ResponseHead(code, response.headers, None) ::
          body.filter(_.nonEmpty).map(ResponseChunk(_)).toList
      )
    else
      AsyncStream.single(
        ResponseHead(
          code,
          response.headers,
          Some(
            body
              .getOrElse(Bytes.utf8(response.status.message))
              .take(EngineSupport.MaxErrorBodyBytes)
              .utf8String
          )
        )
      )
  }
}
