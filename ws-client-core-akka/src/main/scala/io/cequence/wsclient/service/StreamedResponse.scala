package io.cequence.wsclient.service

import akka.stream.Materializer
import akka.stream.scaladsl.Source
import akka.util.ByteString
import io.cequence.wsclient.domain.{ResponseChunk, ResponseHead, ResponsePart}
import io.cequence.wsclient.service.ws.EngineSupport
import io.cequence.wsclient.stream.SourceCompiler

import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}

/**
 * A streaming response once its status and headers arrived - what the raw and the head-first
 * streams of the Akka / Pekko engines are both made of: the head and, for an acceptable
 * status, the body as received. For any other status the head carries a bounded diagnostic of
 * the body ([[StreamErrorBody]]) and the body is empty.
 */
private[wsclient] final case class StreamedResponse(
  head: ResponseHead,
  body: Source[ByteString, Any]
) {

  /** The body - or, for a status that was not acceptable, a structured failure. */
  def bodyOrFailure(label: String): Source[ByteString, Any] =
    head.errorBody match {
      case None => body
      // never expose an error page as stream data
      case Some(errorBody) =>
        Source.failed(EngineSupport.streamStatusException(label, head.code, errorBody))
    }

  /** The head, then the body's chunks (`execStreamRichCall`). */
  def parts: Source[ResponsePart, Any] =
    parts(PartialFunction.empty)

  /**
   * The head, then the body's chunks (`execStreamRichCall`), with `bodyRecover` applied only
   * to failures of the body stream (leaving pre-head failures normalized for
   * `site.recoverErrors`).
   */
  def parts(bodyRecover: PartialFunction[Throwable, ResponsePart]): Source[ResponsePart, Any] =
    Source.single[ResponsePart](head) ++
      body
        .map(chunk => ResponseChunk(SourceCompiler.FromByteString(chunk)): ResponsePart)
        .recover(bodyRecover)
}

private[wsclient] object StreamedResponse {

  def of(
    code: Int,
    headers: Map[String, Seq[String]],
    body: Source[ByteString, Any],
    acceptable: Int => Boolean,
    errorBodyReadTimeout: FiniteDuration
  )(
    implicit materializer: Materializer,
    ec: ExecutionContext
  ): Future[StreamedResponse] =
    if (acceptable(code))
      Future.successful(StreamedResponse(ResponseHead(code, headers, None), body))
    else
      StreamErrorBody
        .read(body, errorBodyReadTimeout)
        .map(errorBody =>
          StreamedResponse(ResponseHead(code, headers, Some(errorBody)), Source.empty)
        )
}
