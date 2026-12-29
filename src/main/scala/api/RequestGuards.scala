package api

import akka.http.scaladsl.model.{EntityStreamSizeException, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{
  Directive1,
  ExceptionHandler,
  MalformedRequestContentRejection,
  RejectionHandler
}
import app.ErrorSanitizer
import org.slf4j.LoggerFactory

import scala.util.control.NonFatal

object RequestGuards {
  private val logger = LoggerFactory.getLogger(getClass)

  val DefaultJsonBodyLimitBytes: Long = 64L * 1024L

  def sizeLimitRejectionHandler(
      maxBytes: Long,
      code: String = "REQUEST_BODY_TOO_LARGE",
      subject: String = "Request"
  ): RejectionHandler =
    RejectionHandler
      .newBuilder()
      .handle {
        case MalformedRequestContentRejection(message, _)
            if message != null && message.contains("size limit") =>
          complete(
            ErrorResponses.json(
              code,
              s"$subject body exceeds maximum bytes $maxBytes",
              StatusCodes.PayloadTooLarge.intValue
            )
          )
      }
      .result()
      .withFallback(RejectionHandler.default)

  def sizeLimitExceptionHandler(
      maxBytes: Long,
      code: String = "REQUEST_BODY_TOO_LARGE",
      subject: String = "Request"
  ): ExceptionHandler =
    ExceptionHandler { case _: EntityStreamSizeException =>
      complete(
        ErrorResponses.json(
          code,
          s"$subject body exceeds maximum bytes $maxBytes",
          StatusCodes.PayloadTooLarge.intValue
        )
      )
    }

  def boundedBody(
      maxBytes: Long = DefaultJsonBodyLimitBytes,
      code: String = "REQUEST_BODY_TOO_LARGE",
      subject: String = "Request"
  ): Directive1[String] =
    handleExceptions(sizeLimitExceptionHandler(maxBytes, code, subject)) &
      handleRejections(sizeLimitRejectionHandler(maxBytes, code, subject)) &
      withSizeLimit(maxBytes) &
      entity(as[String])

  val sanitizedExceptionHandler: ExceptionHandler = ExceptionHandler {
    case _: EntityStreamSizeException =>
      complete(
        ErrorResponses.json(
          "REQUEST_BODY_TOO_LARGE",
          "Request body exceeds maximum allowed size",
          StatusCodes.PayloadTooLarge.intValue
        )
      )
    case NonFatal(error) =>
      logger.error(
        "Unhandled route exception: {}",
        ErrorSanitizer.sanitizeThrowable(error)
      )
      complete(
        ErrorResponses.json(
          "INTERNAL_ERROR",
          "An internal server error occurred",
          StatusCodes.InternalServerError.intValue
        )
      )
  }
}
