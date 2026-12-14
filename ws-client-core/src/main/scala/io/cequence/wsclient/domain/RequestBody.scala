package io.cequence.wsclient.domain

import io.cequence.wsclient.stream.Bytes
import play.api.libs.json.JsValue

/**
 * The body of a request sent with `execRich` / `execRichCall` / `execStreamRichCall` (since
 * 1.4.0). Each kind has a default `Content-Type`; a `Content-Type` the caller sends (in the
 * site's auth headers or the call's extra headers) wins over it, as for every other body.
 *
 *   - [[RequestBody.Empty]]: no body (and no `Content-Type`)
 *   - [[RequestBody.Json]]: a play-json value, rendered as every other JSON body
 *     (`WSClientEngine.renderJsonBody`); `application/json`
 *   - [[RequestBody.Text]]: a string, sent as its UTF-8 bytes, unchanged - e.g. JSON rendered
 *     by another library, or a payload whose exact bytes were signed (for another charset use
 *     [[RequestBody.Binary]])
 *   - [[RequestBody.Binary]]: bytes, sent unchanged
 */
sealed abstract class RequestBody extends Product with Serializable {

  /** The bytes sent. */
  def bytes: Bytes

  /** The `Content-Type` sent unless the caller sends one; `None` for no body. */
  def contentType: Option[String]
}

object RequestBody {

  case object Empty extends RequestBody {
    override def bytes: Bytes = Bytes.empty
    override def contentType: Option[String] = None
  }

  final case class Json(value: JsValue) extends RequestBody {
    // as `WSClientEngine.renderJsonBody` renders it
    override def bytes: Bytes =
      Bytes.unsafeWrap(io.cequence.wsclient.service.ws.WireFormat.jsonBodyBytes(value))
    override def contentType: Option[String] = Some(JsonContentType)
  }

  final case class Text(
    content: String,
    mediaType: String = TextContentType
  ) extends RequestBody {
    override def bytes: Bytes = Bytes.utf8(content)
    override def contentType: Option[String] = Some(mediaType)
  }

  final case class Binary(
    data: Bytes,
    mediaType: String = BinaryContentType
  ) extends RequestBody {
    override def bytes: Bytes = data
    override def contentType: Option[String] = Some(mediaType)
  }

  val JsonContentType: String = "application/json"
  val TextContentType: String = "text/plain; charset=UTF-8"
  val BinaryContentType: String = "application/octet-stream"

  /** JSON text rendered elsewhere (e.g. by zio-json), sent byte for byte. */
  def jsonText(json: String): RequestBody = Text(json, JsonContentType)

  /** `bytes` as an array: their own array when they span all of it, else a copy. */
  private[wsclient] def wholeArray(bytes: Bytes): Array[Byte] =
    if (bytes.unsafeOffset == 0 && bytes.length == bytes.unsafeArray.length) bytes.unsafeArray
    else bytes.toArray
}
