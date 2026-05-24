package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.ErrorResponses
import app.AppConfig
import auth.{AuthRoutes, TenantRole}
import json.{JsonValue, SnapshotCodec}

import java.sql.Connection

class ImportRoutes(config: AppConfig, db: Connection) {
  private val authRoutes = AuthRoutes(config, db)

  val routes: Route = pathPrefix("api" / "imports") {
    path(Segment) { kind =>
      post {
        optionalHeaderValueByName("X-API-Key") { apiKey =>
          optionalHeaderValueByName("Authorization") { authorization =>
            entity(as[String]) { body =>
              complete(handleImport(kind, apiKey, authorization, body))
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
    if (!Set("technicians", "skills", "technician_skills", "jobs")(kind))
      ErrorResponses.json("UNKNOWN_IMPORT_KIND", s"Unsupported import kind $kind", 404)
    else
      authRoutes
        .resolve(apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (!allowed(authenticated.principal.role, kind))
              ErrorResponses.json("FORBIDDEN_IMPORT", s"Role may not import $kind", 403)
            else {
              val result = CsvImportService.importCsv(db, authenticated, kind, s"$kind.csv", body)
              jsonResponse(StatusCodes.Created.intValue, result.json)
            }
        )

  private def allowed(role: TenantRole, kind: String): Boolean = role match {
    case TenantRole.Admin      => true
    case TenantRole.Dispatcher => Set("technicians", "jobs")(kind)
    case _                     => false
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
