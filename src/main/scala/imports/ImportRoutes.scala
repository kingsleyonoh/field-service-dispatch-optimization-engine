package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{MalformedRequestContentRejection, RejectionHandler, Route}
import api.ErrorResponses
import app.AppConfig
import auth.{AuthRoutes, DispatchResource, Policies, PolicyAction}
import json.{JsonValue, SnapshotCodec}

import java.sql.Connection
import java.util.UUID
import scala.util.Try

class ImportRoutes(config: AppConfig, db: Connection) {
  private val authRoutes = AuthRoutes(config, db)
  private val importRejectionHandler = RejectionHandler
    .newBuilder()
    .handle {
      case MalformedRequestContentRejection(message, _) if message.contains("size limit") =>
        complete(
          ErrorResponses.json(
            "IMPORT_BODY_TOO_LARGE",
            s"CSV import body exceeds maximum bytes ${config.imports.maxBodyBytes}",
            StatusCodes.ContentTooLarge.intValue
          )
        )
    }
    .result()
    .withFallback(RejectionHandler.default)

  val routes: Route = pathPrefix("api" / "imports") {
    handleRejections(importRejectionHandler) {
      path(Segment) { segment =>
        post {
          optionalHeaderValueByName("X-API-Key") { apiKey =>
            optionalHeaderValueByName("Authorization") { authorization =>
              withSizeLimit(config.imports.maxBodyBytes.toLong) {
                entity(as[String]) { body =>
                  complete(handleImport(segment, apiKey, authorization, body))
                }
              }
            }
          }
        } ~
          get {
            optionalHeaderValueByName("X-API-Key") { apiKey =>
              optionalHeaderValueByName("Authorization") { authorization =>
                complete(handleStatus(segment, apiKey, authorization))
              }
            }
          }
      }
    }
  }

  private def handleImport(
      kind: String,
      apiKey: Option[String],
      authorization: Option[String],
      body: String
  ): HttpResponse =
    if (!Set("technicians", "skills", "technician_skills", "jobs", "travel_matrix")(kind))
      ErrorResponses.json("UNKNOWN_IMPORT_KIND", s"Unsupported import kind $kind", 404)
    else
      authRoutes
        .resolve(apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (!canImport(authenticated.principal.role, kind))
              ErrorResponses.json("FORBIDDEN_IMPORT", s"Role may not import $kind", 403)
            else if (rowLimitExceeded(body))
              ErrorResponses.json(
                "IMPORT_TOO_MANY_ROWS",
                s"CSV import exceeds maximum import rows is ${config.imports.maxRows}",
                StatusCodes.ContentTooLarge.intValue
              )
            else {
              val result = CsvImportService.importCsv(db, authenticated, kind, s"$kind.csv", body)
              jsonResponse(StatusCodes.Created.intValue, result.json)
            }
        )

  private def rowLimitExceeded(body: String): Boolean =
    body.linesIterator.filter(_.trim.nonEmpty).drop(1).take(config.imports.maxRows + 1).size >
      config.imports.maxRows

  private def handleStatus(
      rawId: String,
      apiKey: Option[String],
      authorization: Option[String]
  ): HttpResponse =
    Try(UUID.fromString(rawId)).toOption match {
      case None => ErrorResponses.json("INVALID_IMPORT_ID", "Import id must be a UUID", 400)
      case Some(batchId) =>
        authRoutes
          .resolve(apiKey, authorization)
          .fold(
            identity,
            authenticated =>
              if (
                !Policies.can(
                  authenticated.principal.role,
                  PolicyAction.Read,
                  DispatchResource.AuditLogs
                )
              )
                ErrorResponses
                  .json("FORBIDDEN_IMPORT_REPORT", "Role may not view import reports", 403)
              else importReport(UUID.fromString(authenticated.tenant.id), batchId)
          )
    }

  private def importReport(tenantId: UUID, batchId: UUID): HttpResponse = {
    val statement = db.prepareStatement(
      """select id, kind, status, filename, row_count, success_count, error_count, error_report
        |from import_batches where tenant_id = ? and id = ?""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setObject(2, batchId)
      val rows = statement.executeQuery()
      if (!rows.next()) ErrorResponses.json("IMPORT_NOT_FOUND", "Import batch was not found", 404)
      else
        jsonResponse(
          StatusCodes.OK.intValue,
          JsonValue.obj(
            "batch_id" -> JsonValue.JsString(rows.getObject("id", classOf[UUID]).toString),
            "kind" -> JsonValue.JsString(rows.getString("kind")),
            "status" -> JsonValue.JsString(rows.getString("status")),
            "filename" -> JsonValue.JsString(rows.getString("filename")),
            "row_count" -> JsonValue.JsNumber(rows.getInt("row_count")),
            "success_count" -> JsonValue.JsNumber(rows.getInt("success_count")),
            "error_count" -> JsonValue.JsNumber(rows.getInt("error_count")),
            "error_report" -> CsvImportService.errorReportJson(rows.getString("error_report"))
          )
        )
    } finally statement.close()
  }

  private def canImport(role: auth.TenantRole, kind: String): Boolean =
    Policies.can(role, PolicyAction.Manage, importResource(kind))

  private def importResource(kind: String): DispatchResource = kind match {
    case "jobs"                                         => DispatchResource.Jobs
    case "technicians" | "skills" | "technician_skills" => DispatchResource.Technicians
    case "travel_matrix"                                => DispatchResource.ObjectiveSettings
  }

  private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
    HttpResponse(
      status = status,
      entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
    )
}

object ImportRoutes {
  def apply(config: AppConfig, db: Connection): ImportRoutes = new ImportRoutes(config, db)
}
