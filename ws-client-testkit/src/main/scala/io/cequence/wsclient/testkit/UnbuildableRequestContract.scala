package io.cequence.wsclient.testkit

import io.cequence.wsclient.domain.{
  CequenceWSException,
  RichResponse,
  SimpleRichResponse,
  SiteBinding,
  StatusData,
  WsRequestContext
}
import io.cequence.wsclient.service.{WSClientEngine, WSClientOutputStreamCore}
import play.api.libs.json.JsString

import java.util.concurrent.Flow
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success}

/**
 * How an engine fails a request it cannot build - an invalid URL, a request context that
 * throws. The returned future or stream fails (nothing is thrown at the call) with that
 * exception itself: not wrapped the way a failure of a request that was sent is. On the Future
 * path the site's `recoverErrors` is offered it. And an invalid URL - whose query may hold an
 * API key - never enters a message.
 */
object UnbuildableRequestContract {

  private val Secret = "SECRET-KEY-123"
  private val Host = "api.example.invalid"

  private final class ContextFailure extends RuntimeException("no token")

  private type Request = (String, () => Future[Any])

  /** The problems found - empty when the engine behaves. */
  def problems(engine: WSClientEngine): Seq[String] = {
    implicit val ec: ExecutionContext = ExecutionContext.global

    val secretInQuery = WsRequestContext(extraParams = Seq("api-key" -> Secret))
    val invalidUrls = Seq(
      "a URL without a scheme" -> SiteBinding(s"$Host/v1", secretInQuery),
      "a URL with another scheme" -> SiteBinding(s"ftp://$Host/v1", secretInQuery)
    ).flatMap { case (what, site) =>
      requests(engine, site).flatMap { case (path, request) =>
        failureOf(s"$what, $path", request).fold(
          problem => Some(problem),
          e =>
            if (!e.isInstanceOf[CequenceWSException] || !messages(e).head.contains(InvalidUrl))
              Some(s"$what, $path: not the '$InvalidUrl' failure - ${describe(e)}")
            else if (messages(e).exists(m => m.contains(Secret) || m.contains(Host)))
              Some(s"$what, $path: the URL is in the failure - ${describe(e)}")
            else None
        )
      }
    }

    val failure = new ContextFailure
    val throwing =
      SiteBinding("http://localhost:9", requestContextFun = Some(() => throw failure))
    val contextFailures = requests(engine, throwing).flatMap { case (path, request) =>
      failureOf(s"a request context that throws, $path", request).fold(
        problem => Some(problem),
        e =>
          if (e eq failure) None
          else
            Some(
              s"a request context that throws, $path: not the exception itself - ${describe(e)}"
            )
      )
    }

    // offered to the site's recovery, as a failure of the request itself is
    val recovering = throwing.copy(recoverErrors = Some(_ => {
      case e if e eq failure =>
        SimpleRichResponse(None, StatusData(599, "recovered"), Map.empty)
    }))
    val recovery = BrokenTlsContract.outcome("recoverErrors")(
      engine.execGETRich(recovering, "chat")
    ) match {
      case Left(problem) => Some(problem)
      case Right(Success(response: RichResponse)) if response.status.code == 599 => None
      case Right(result) =>
        Some(
          s"a request context that throws: not offered to the site's recoverErrors - $result"
        )
    }

    invalidUrls ++ contextFailures ++ recovery
  }

  private val InvalidUrl = "Invalid request URL"

  private def requests(
    engine: WSClientEngine,
    site: SiteBinding
  )(
    implicit ec: ExecutionContext
  ): Seq[Request] =
    Seq[Request](
      "GET" -> (() => engine.execGETRich(site, "chat")),
      "POST" -> (() =>
        engine.execPOSTRich(site, "chat", bodyParams = Seq("a" -> Some(JsString("b"))))
      ),
      "rich" -> (() =>
        engine.execRich(
          site,
          endPoint = "chat",
          method = "POST",
          body = io.cequence.wsclient.domain.RequestBody.Text("x")
        )
      ),
      "GET call" -> (() => engine.execGETRichCall(site, "chat").toFuture)
    ) ++ (engine match {
      case streaming: WSClientOutputStreamCore =>
        Seq[Request](
          "json stream" -> (() => streaming.execJsonAsyncStream(site, "chat", "GET").runToSeq),
          "raw stream" -> (() => streaming.execRawAsyncStream(site, "chat", "GET").runToSeq),
          "stream rich" -> (() =>
            streaming.execStreamRichCall(site, endPoint = "chat", method = "GET").toFuture
          ),
          "json publisher" -> (() =>
            subscribed(streaming.execJsonStreamPublisher(site, "chat", "GET"))
          ),
          "raw publisher" -> (() =>
            subscribed(
              streaming.execRawStreamPublisher(site, "chat", "GET", None, Nil, Nil, Nil)
            )
          )
        )
      case _ => Nil
    })

  // the failure a request ends with, or what went wrong instead
  private def failureOf(
    what: String,
    request: () => Future[Any]
  ): Either[String, Throwable] =
    BrokenTlsContract.outcome(what)(request()).flatMap {
      case Failure(e)     => Right(e)
      case Success(value) => Left(s"$what: succeeded ($value)")
    }

  private def messages(e: Throwable): Seq[String] =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(5)
      .map(t => String.valueOf(t.getMessage))
      .toSeq

  private def describe(e: Throwable): String = BrokenTlsContract.describe(e)

  // completes when the publisher does; fails with the error it signals
  private def subscribed[T](publisher: Flow.Publisher[T]): Future[Unit] = {
    val done = Promise[Unit]()
    publisher.subscribe(new Flow.Subscriber[T] {
      override def onSubscribe(subscription: Flow.Subscription): Unit =
        subscription.request(Long.MaxValue)
      override def onNext(item: T): Unit = ()
      override def onError(error: Throwable): Unit = { done.tryFailure(error); () }
      override def onComplete(): Unit = { done.trySuccess(()); () }
    })
    done.future
  }
}
