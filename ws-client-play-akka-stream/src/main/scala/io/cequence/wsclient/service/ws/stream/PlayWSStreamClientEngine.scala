package io.cequence.wsclient.service.ws.stream

import akka.NotUsed
import akka.actor.ActorSystem
import akka.http.scaladsl.unmarshalling.{Unmarshal, Unmarshaller}
import akka.stream.Materializer
import akka.stream.scaladsl.{Flow, Framing, Source}
import akka.util.ByteString
import io.cequence.wsclient.domain.{
  CequenceWSException,
  RequestBody,
  ResponsePart,
  SiteBinding
}
import io.cequence.wsclient.service.{
  JsonStreamFrames,
  SourcePublishersAkka,
  StreamFailures,
  StreamedBody,
  StreamedResponse,
  WSClientOutputStreamExtraAkka
}
import io.cequence.wsclient.service.spi.TransportSettings
import io.cequence.wsclient.service.ws.{EngineSupport, PlayWSClientEngine}
import io.cequence.wsclient.stream.{AsyncStream, Bytes, SourceInterop}
import org.slf4j.LoggerFactory
import play.api.libs.json.JsValue
import play.api.libs.ws.JsonBodyWritables._
import play.api.libs.ws.StandaloneWSRequest

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * The Play WS (Akka) streaming flavor of the site-stateless engine - a strict superset of
 * [[PlayWSClientEngine]] that additionally supports SSE/JSON response streaming
 * (`execJsonStream`) and raw byte streaming (`execRawStream`). Every call takes a
 * [[SiteBinding]] first, so ONE engine instance (one client, one connection pool) serves any
 * number of sites/providers.
 *
 * @since Feb
 *   2023
 */
class PlayWSStreamClientEngine(
  transportSettings: TransportSettings = TransportSettings(),
  ownedSystem: Option[ActorSystem] = None,
  newExecEnv: Option[() => ActorSystem] = None
)(
  implicit materializer: Materializer,
  ec: ExecutionContext
) extends PlayWSClientEngine(transportSettings, ownedSystem, newExecEnv)
    with WSClientOutputStreamExtraAkka {

  private val logger = LoggerFactory.getLogger("PlayWSStreamClientEngine")

  // narrows PlayWSClientEngine.copy: a Source-typed streaming engine copies as one (see
  // `WSClientEngine.copy` for the full contract - reuse vs. own-execution-environment copies)
  override def copy(
    transportSettings: TransportSettings = this.transportSettings,
    reuseExecContext: Boolean = true
  ): PlayWSStreamClientEngine =
    if (reuseExecContext)
      new PlayWSStreamClientEngine(transportSettings, ownedSystem = None, newExecEnv)(
        materializer,
        ec
      )
    else {
      val mkSystem = newExecEnv.getOrElse(
        throw new CequenceWSException(
          "This engine's execution environment was caller-supplied - create a new engine " +
            "via the explicit factory or the discovery registry."
        )
      )
      val system = mkSystem()

      new PlayWSStreamClientEngine(transportSettings, ownedSystem = Some(system), newExecEnv)(
        Materializer(system),
        system.dispatcher
      )
    }

  protected val defaultMaxFrameLength = JsonStreamFrames.DefaultMaxFrameLength

  // frame semantics (data:-prefix, [DONE], strip, error mapping) live in the shared,
  // backend-agnostic JsonStreamFrames - this marshaller only adapts them to akka-http.
  // The [DONE] sentinel stays a STRUCTURAL FrameResult (never a JsValue element), so a
  // legitimate JSON-string payload "[DONE]" cannot be mistaken for it.
  private def frameMarshaller(
    stripPrefix: Option[String],
    stripSuffix: Option[String]
  ): Unmarshaller[ByteString, JsonStreamFrames.FrameResult] =
    Unmarshaller.strict[ByteString, JsonStreamFrames.FrameResult] { byteString =>
      val string = byteString.utf8String

      JsonStreamFrames.parseFrame(string, stripPrefix, stripSuffix)
    }

  override def execJsonStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String] = None,
    params: Seq[(String, Option[Any])] = Nil,
    bodyParams: Seq[(String, Option[JsValue])] = Nil,
    extraHeaders: Seq[(String, String)] = Nil,
    framingDelimiter: String = "\n\n",
    maxFrameLength: Option[Int] = None,
    stripPrefix: Option[String] = None,
    stripSuffix: Option[String] = None
  ): Source[JsValue, NotUsed] = failingSource {
    implicit val unmarshaller =
      frameMarshaller(stripPrefix = stripPrefix, stripSuffix = stripSuffix)

    execFramedStream[JsonStreamFrames.FrameResult](
      site,
      endPoint,
      method,
      endPointParam,
      params,
      bodyParams,
      extraHeaders,
      Framing.delimiter(
        ByteString(framingDelimiter),
        maxFrameLength.getOrElse(defaultMaxFrameLength),
        allowTruncation = true
      )
    ).mapError(
      typedFrameTooLong(site, endPoint, maxFrameLength.getOrElse(defaultMaxFrameLength))
    ).recover(handleException(site, endPoint))
      // take until the end of stream marked with the structural [DONE] sentinel
      .takeWhile(_ != JsonStreamFrames.EndOfStream)
      .collect { case JsonStreamFrames.JsonFrame(json) => json }
  }

  protected def handleException[T](
    site: SiteBinding,
    endPoint: String
  ): PartialFunction[Throwable, T] =
    StreamFailures.handle(serviceAndEndpoint(site, Some(endPoint)), logger)

  // an oversized frame fails with the typed exception (since 1.2.0; the message is unchanged)
  private def typedFrameTooLong(
    site: SiteBinding,
    endPoint: String,
    maxFrameLength: Int
  ): PartialFunction[Throwable, Throwable] =
    StreamFailures.frameTooLong(serviceAndEndpoint(site, Some(endPoint)), maxFrameLength)

  // backend-neutral streams as NATIVE leaves (since 1.2.0): an Akka consumer gets this engine's
  // own Source back - no bridge; any other consumer runs it on this engine's materializer. The
  // request fires per run (`lazySource`), not when the method is called
  override def execJsonAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)],
    framingDelimiter: String,
    maxFrameLength: Option[Int],
    stripPrefix: Option[String],
    stripSuffix: Option[String]
  ): AsyncStream[JsValue] =
    SourceInterop.engineLeaf(
      Source
        .lazySource(() =>
          execJsonStream(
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
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

  override def execRawAsyncStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): AsyncStream[Bytes] =
    SourceInterop.byteStringEngineLeaf(
      Source
        .lazySource(() =>
          failingSource(
            rawStream(
              site,
              endPoint,
              method,
              endPointParam,
              params,
              bodyParams,
              extraHeaders
            )
              // the Cequence taxonomy, as on the publisher path
              .recover(handleException[ByteString](site, endPoint))
          )
        )
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

  protected def execFramedStream[T](
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)],
    framing: Flow[ByteString, ByteString, NotUsed]
  )(
    implicit um: Unmarshaller[ByteString, T],
    materializer: Materializer
  ): Source[T, NotUsed] =
    rawStream(
      site,
      endPoint,
      method,
      endPointParam,
      params,
      bodyParams,
      extraHeaders
    ).via(framing).mapAsync(1)(bytes => Unmarshal(bytes).to[T]) // unmarshal one by one

  override def execJsonStreamPublisher(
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
  ): java.util.concurrent.Flow.Publisher[JsValue] =
    SourcePublishersAkka.deferred(
      execJsonStream(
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

  override def execRawStreamPublisher(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): java.util.concurrent.Flow.Publisher[java.nio.ByteBuffer] =
    SourcePublishersAkka.deferred(
      failingSource(
        rawStream(site, endPoint, method, endPointParam, params, bodyParams, extraHeaders)
          // normalize transport failures to the Cequence taxonomy on the PUBLISHER path only,
          // matching the jdk engine (the Source-typed execRawStream keeps its raw errors)
          .recover(handleException(site, endPoint))
          .map(_.asByteBuffer)
      )
    )

  // a request that cannot be built (an https request in a JVM whose TLS cannot start, a
  // request context that throws, a closed engine) fails the stream instead of throwing at the
  // call - with that exception itself: this wraps a whole stream, OUTSIDE its
  // `recover(handleException)`, which is for the failures of a request that was sent (it logs
  // at ERROR and rethrows as a CequenceWSException)
  private def failingSource[T](body: => Source[T, NotUsed]): Source[T, NotUsed] =
    try body
    catch { case NonFatal(e) => Source.failed(e) }

  override def execRawStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): Source[ByteString, NotUsed] =
    failingSource(
      rawStream(site, endPoint, method, endPointParam, params, bodyParams, extraHeaders)
    )

  // the response's head first, then its body (`execStreamRichCall`), as a NATIVE leaf: the
  // request is sent per run, its body never exposed before the status was checked; a run that
  // ends before the head arrived aborts the request (`StreamedBody`), as on the raw stream.
  // Pre-head failures use `defaultRecoverErrors` (matching `execRich` so `site.recoverErrors`
  // sees the same exception without premature ERROR logging); body failures use `handleException`
  override protected def responsePartStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    body: RequestBody,
    extraHeaders: Seq[(String, String)],
    acceptable: Int => Boolean
  ): AsyncStream[ResponsePart] =
    SourceInterop.engineLeaf[ResponsePart](
      Source
        .lazySource(() =>
          failingSource {
            val request = withRequestBody(
              getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders),
              body
            )
            val headRecover =
              PlayWSClientEngine.defaultRecoverErrors(
                serviceAndEndpoint(site, Some(endPoint))
              )

            StreamedBody.of[ResponsePart](
              streamedResponse(request.withMethod(method), acceptable).recover {
                case e if headRecover.isDefinedAt(e) => headRecover(e); throw e
              }.map(_.parts(handleException[ResponsePart](site, endPoint)))
            )
          }
        )
        .mapMaterializedValue(_ => NotUsed)
    )(materializer)

  // the raw stream; THROWS when the request cannot be built (see failingSource)
  private def rawStream(
    site: SiteBinding,
    endPoint: String,
    method: String,
    endPointParam: Option[String],
    params: Seq[(String, Option[Any])],
    bodyParams: Seq[(String, Option[JsValue])],
    extraHeaders: Seq[(String, String)]
  ): Source[ByteString, NotUsed] = {
    val prefix = serviceAndEndpoint(site, Some(endPoint))
    val request =
      getWSRequestOptional(site, Some(endPoint), endPointParam, params, extraHeaders)

    val requestWithBody =
      if (bodyParams.nonEmpty) request.withBody(toJsBodyObject(bodyParams)) else request

    // a non-2xx status fails the stream with a bounded diagnostic
    val source =
      streamedResponse(requestWithBody.withMethod(method), _ / 100 == 2)
        .map(_.bodyOrFailure(prefix))

    // a run that ends before the response head arrived still aborts the request
    // (`StreamedBody`). A failure is logged once, by its kind (`StreamFailures.log`: a non-2xx
    // status at DEBUG, anything else at ERROR) - no `.log` stage: it would log every body chunk
    // at DEBUG
    StreamedBody.of(source).recover { case e: Throwable =>
      StreamFailures.log(
        logger,
        s"$prefix: execStreamRequestAux failed: ${e.getMessage}.",
        e
      )
      throw e
    }
  }

  // a streaming request's response, once its status and headers arrived (the raw and the
  // head-first streams)
  private def streamedResponse(
    request: StandaloneWSRequest,
    acceptable: Int => Boolean
  ): Future[StreamedResponse] =
    PlayWSStreaming
      .stream(request)
      .flatMap(response =>
        StreamedResponse.of(
          response.status,
          response.headers.map { case (name, values) => name -> values.toSeq },
          response.bodyAsSource,
          acceptable,
          EngineSupport.ErrorBodyReadTimeoutMs.millis
        )
      )
}

object PlayWSStreamClientEngine {

  def apply(
    transportSettings: TransportSettings = TransportSettings()
  )(
    implicit materializer: Materializer,
    ec: ExecutionContext
  ): PlayWSStreamClientEngine = new PlayWSStreamClientEngine(transportSettings)
}
