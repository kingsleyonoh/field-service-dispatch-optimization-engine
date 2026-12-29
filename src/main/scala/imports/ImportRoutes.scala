package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{ErrorResponses, RequestGuards}
import app.{AppConfig, BlockingExecutionContext}
import auth.{AuthRoutes, DispatchResource, Policies, PolicyAction}
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}

import java.sql.Connection
import java.util.UUID
import scala.util.Try

class ImportRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  private val authRoutes = AuthRoutes(config, dbProvider)

  val routes: Route = pathPrefix("api" / "imports") {
    path(Segment) { segment =>
      post {
        optionalHeaderValueByName("X-API-Key") { apiKey =>
          optionalHeaderValueByName("Authorization") { authorization =>
            RequestGuards.boundedBody(
              config.imports.maxBodyBytes.toLong,
              code = "IMPORT_BODY_TOO_LARGE",
              subject = "CSV import"
            ) { body =>
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  handleImport(db, segment, apiKey, authorization, body)
                )
              )
            }
          }
        }
      } ~
        get {
          optionalHeaderValueByName("X-API-Key") { apiKey =>
            optionalHeaderValueByName("Authorization") { authorization =>
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  handleStatus(db, segment, apiKey, authorization)
                )
              )
            }
          }
        }
    }
  }

  private def handleImport(
      db: Connection,
      kind: String,
      apiKey: Option[String],
      authorization: Option[String],
      body: String
  ): HttpResponse =
    if (!Set("technicians", "skills", "technician_skills", "jobs", "travel_matrix")(kind))
      ErrorResponses.json("UNKNOWN_IMPORT_KIND", s"Unsupported import kind $kind", 404)
    else
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (!canImport(authenticated.principal.role, kind))
              ErrorResponses.json("FORBIDDEN_IMPORT", s"Role may not import $kind", 403)
            else if (rowLimitExceeded(body))
              ErrorResponses.json(
                "IMPORT_TOO_MANY_ROWS",
                s"CSV import exceeds maximum import rows is ${config.imports.maxRows}",
                413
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
      db: Connection,
      rawId: String,
      apiKey: Option[String],
      authorization: Option[String]
  ): HttpResponse =
    Try(UUID.fromString(rawId)).toOption match {
      case None => ErrorResponses.json("INVALID_IMPORT_ID", "Import id must be a UUID", 400)
      case Some(batchId) =>
        authRoutes
          .resolve(db, apiKey, authorization)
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
              else importReport(db, UUID.fromString(authenticated.tenant.id), batchId)
          )
    }

  private def importReport(db: Connection, tenantId: UUID, batchId: UUID): HttpResponse = {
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
  def apply(config: AppConfig, db: Connection): ImportRoutes =
    new ImportRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): ImportRoutes =
    new ImportRoutes(config, dbProvider)
}
