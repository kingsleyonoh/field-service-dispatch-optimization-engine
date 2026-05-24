package api

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCode, StatusCodes}
import json.{JsonValue, SnapshotCodec}

object ErrorResponses {
  def json(code: String, message: String, status: Int): HttpResponse = {
    require(
      status >= 400 && status <= 599,
      s"error response status must be 4xx or 5xx, got $status"
    )
    val statusCode = StatusCode.int2StatusCode(status)
    HttpResponse(
      status = statusCode,
      entity = HttpEntity(
        ContentTypes.`application/json`,
        SnapshotCodec.render(
          JsonValue.obj(
            "error" -> JsonValue.obj(
              "code" -> JsonValue.JsString(code),
              "message" -> JsonValue.JsString(message)
            )
          )
        )
      )
    )
  }

  val tenantRequired: HttpResponse = json(
    code = "TENANT_REQUIRED",
    message = "Tenant context is required before dispatch service logic runs",
    status = StatusCodes.Forbidden.intValue
  )
}
