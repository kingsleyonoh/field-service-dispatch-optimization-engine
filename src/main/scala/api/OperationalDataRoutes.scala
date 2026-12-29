package api

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import app.{AppConfig, BlockingExecutionContext}
import auth.{AuthRoutes, DispatchResource, Policies, PolicyAction, SimpleJson}
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}

import java.sql.{Connection, ResultSet, SQLException}
import java.util.UUID

class OperationalDataRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  private val authRoutes = AuthRoutes(config, dbProvider)

  val routes: Route = pathPrefix("api") {
    optionalCookie("dispatch_session") { session =>
      optionalHeaderValueByName("X-API-Key") { apiKey =>
        optionalHeaderValueByName("Authorization") { authorization =>
          val effectiveAuthorization =
            authorization.orElse(session.map(cookie => s"Bearer ${cookie.value}"))
          pathPrefix("jobs") {
            pathEndOrSingleSlash {
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    new Operations(db).listJobs(apiKey, effectiveAuthorization)
                  )
                )
              }
            } ~
              path(JavaUUID) { jobId =>
                patch {
                  RequestGuards.boundedBody() { body =>
                    complete(
                      BlockingExecutionContext.withConnection(dbProvider)(db =>
                        new Operations(db).patchJob(apiKey, effectiveAuthorization, jobId, body)
                      )
                    )
                  }
                }
              }
          } ~ pathPrefix("technicians") {
            pathEndOrSingleSlash {
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    new Operations(db).listTechnicians(apiKey, effectiveAuthorization)
                  )
                )
              }
            } ~
              path(JavaUUID) { technicianId =>
                patch {
                  RequestGuards.boundedBody() { body =>
                    complete(
                      BlockingExecutionContext.withConnection(dbProvider)(db =>
                        new Operations(db)
                          .patchTechnician(apiKey, effectiveAuthorization, technicianId, body)
                      )
                    )
                  }
                }
              }
          } ~ path("settings" / "objective") {
            get {
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  new Operations(db).readObjectiveSettings(apiKey, effectiveAuthorization)
                )
              )
            } ~
              patch {
                RequestGuards.boundedBody() { body =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Operations(db)
                        .patchObjectiveSettings(apiKey, effectiveAuthorization, body)
                    )
                  )
                }
              }
          } ~ path("audit" / "export") {
            parameter("reason_code".?) { reasonFilter =>
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    new Operations(db).exportAudit(apiKey, effectiveAuthorization, reasonFilter)
                  )
                )
              }
            }
          }
        }
      }
    }
  }

  private final class Operations(db: Connection) {
    def listJobs(apiKey: Option[String], authorization: Option[String]): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Read, DispatchResource.Jobs) { tenantId =>
        queryJson(
          """select id, external_ref, job_type, priority, status, duration_minutes, sla_due_at,
          |required_skills::text, deferred_reason, frozen_assignment_id::text, updated_at
          |from jobs where tenant_id = ? order by sla_due_at, external_ref""".stripMargin,
          tenantId,
          rows =>
            JsonValue.obj(
              "jobs" -> JsonValue.arr(
                Iterator.continually(rows).takeWhile(_.next()).map(jobJson).toVector*
              )
            )
        )
      }

    def patchJob(
        apiKey: Option[String],
        authorization: Option[String],
        jobId: UUID,
        body: String
    ): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Manage, DispatchResource.Jobs) { tenantId =>
        val status = SimpleJson.field(body, "status").map(_.trim).filter(_.nonEmpty)
        val duration = SimpleJson.longField(body, "duration_minutes").map(_.toInt).filter(_ > 0)
        val deferredReason = SimpleJson.field(body, "deferred_reason").map(_.trim)
        status.filterNot(validJobStatus) match {
          case Some(_) => ErrorResponses.json("INVALID_JOB_STATUS", "Job status is invalid", 400)
          case None =>
            val updated = executeUpdate(
              """update jobs set status = coalesce(?, status), duration_minutes = coalesce(?, duration_minutes),
              |deferred_reason = coalesce(?, deferred_reason), updated_at = now() where tenant_id = ? and id = ?""".stripMargin,
              status.orNull,
              duration.map(Int.box).orNull,
              deferredReason.orNull,
              tenantId,
              jobId
            )
            if (updated == 0) ErrorResponses.json("JOB_NOT_FOUND", "Job was not found", 404)
            else oneJob(tenantId, jobId)
        }
      }

    def listTechnicians(apiKey: Option[String], authorization: Option[String]): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Read, DispatchResource.Technicians) {
        tenantId =>
          queryJson(
            technicianSelect("where t.tenant_id = ?"),
            tenantId,
            rows =>
              JsonValue.obj(
                "technicians" -> JsonValue.arr(
                  Iterator.continually(rows).takeWhile(_.next()).map(technicianJson).toVector*
                )
              )
          )
      }

    def patchTechnician(
        apiKey: Option[String],
        authorization: Option[String],
        technicianId: UUID,
        body: String
    ): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Manage, DispatchResource.Technicians) {
        tenantId =>
          val status = SimpleJson.field(body, "status").map(_.trim).filter(_.nonEmpty)
          val minutes = SimpleJson.longField(body, "max_daily_minutes").map(_.toInt).filter(_ > 0)
          val overtime = booleanField(body, "overtime_allowed")
          status.filterNot(validTechnicianStatus) match {
            case Some(_) =>
              ErrorResponses.json("INVALID_TECHNICIAN_STATUS", "Technician status is invalid", 400)
            case None =>
              val updated = executeUpdate(
                """update technicians set status = coalesce(?, status), max_daily_minutes = coalesce(?, max_daily_minutes),
              |overtime_allowed = coalesce(?, overtime_allowed), updated_at = now() where tenant_id = ? and id = ?""".stripMargin,
                status.orNull,
                minutes.map(Int.box).orNull,
                overtime.map(Boolean.box).orNull,
                tenantId,
                technicianId
              )
              if (updated == 0)
                ErrorResponses.json("TECHNICIAN_NOT_FOUND", "Technician was not found", 404)
              else oneTechnician(tenantId, technicianId)
          }
      }

    def readObjectiveSettings(
        apiKey: Option[String],
        authorization: Option[String]
    ): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Read, DispatchResource.ObjectiveSettings) {
        tenantId =>
          queryJson(
            "select weights::text from objective_settings where tenant_id = ?",
            tenantId,
            rows => {
              val weights = if (rows.next()) rows.getString(1) else "{}"
              JsonValue.obj("weights" -> JsonValue.JsString(weights))
            }
          )
      }

    def patchObjectiveSettings(
        apiKey: Option[String],
        authorization: Option[String],
        body: String
    ): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Manage, DispatchResource.ObjectiveSettings) {
        tenantId =>
          val weights = if (body.trim.nonEmpty) body.trim else "{}"
          if (!weights.startsWith("{") || !weights.endsWith("}"))
            ErrorResponses.json(
              "INVALID_OBJECTIVE_SETTINGS",
              "Objective settings payload must be a JSON object",
              400
            )
          else
            try {
              val _ = executeUpdate(
                """insert into objective_settings (id, tenant_id, weights) values (?, ?, ?::jsonb)
              |on conflict (tenant_id) do update set weights = excluded.weights, updated_at = now()""".stripMargin,
                UUID.randomUUID(),
                tenantId,
                weights
              )
              jsonResponse(
                StatusCodes.OK.intValue,
                JsonValue.obj("weights" -> JsonValue.JsString(weights))
              )
            } catch {
              case error: SQLException if error.getSQLState == "22P02" =>
                ErrorResponses.json(
                  "INVALID_OBJECTIVE_SETTINGS",
                  "Objective settings payload must be valid JSON",
                  400
                )
            }
      }

    def exportAudit(
        apiKey: Option[String],
        authorization: Option[String],
        reasonFilter: Option[String]
    ): HttpResponse =
      withPolicy(apiKey, authorization, PolicyAction.Read, DispatchResource.AuditLogs) { tenantId =>
        val trimmedReason = reasonFilter.map(_.trim).filter(_.nonEmpty)
        val sql =
          """select o.id, o.assignment_id, o.reason_code, o.note, o.previous_state::text, o.new_state::text, o.created_at,
          |a.dispatch_plan_id from overrides o join assignments a on a.tenant_id = o.tenant_id and a.id = o.assignment_id
          |where o.tenant_id = ?""".stripMargin +
            trimmedReason.map(_ => " and o.reason_code = ?").getOrElse("") +
            " order by o.created_at desc, o.id"
        val statement = db.prepareStatement(sql)
        try {
          statement.setObject(1, tenantId)
          trimmedReason.foreach(statement.setString(2, _))
          val rows = statement.executeQuery()
          val payload = JsonValue.obj(
            "audit" -> JsonValue.arr(
              Iterator.continually(rows).takeWhile(_.next()).map(auditJson).toVector*
            ),
            "filter" -> trimmedReason.map(JsonValue.JsString.apply).getOrElse(JsonValue.JsNull)
          )
          HttpResponse(
            status = StatusCodes.OK,
            headers =
              List(RawHeader("Content-Disposition", "attachment; filename=\"audit-export.json\"")),
            entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(payload))
          )
        } finally statement.close()
      }

    private def oneJob(tenantId: UUID, jobId: UUID): HttpResponse = queryOne(
      """select id, external_ref, job_type, priority, status, duration_minutes, sla_due_at,
      |required_skills::text, deferred_reason, frozen_assignment_id::text, updated_at from jobs where tenant_id = ? and id = ?""".stripMargin,
      tenantId,
      jobId,
      jobJson,
      "JOB_NOT_FOUND",
      "Job was not found"
    )

    private def oneTechnician(tenantId: UUID, technicianId: UUID): HttpResponse = queryOne(
      technicianSelect("where t.tenant_id = ? and t.id = ?"),
      tenantId,
      technicianId,
      technicianJson,
      "TECHNICIAN_NOT_FOUND",
      "Technician was not found"
    )

    private def technicianSelect(where: String): String =
      s"""select t.id, t.external_ref, t.name, t.status, t.max_daily_minutes, t.overtime_allowed,
       |coalesce(jsonb_agg(s.code order by s.code) filter (where s.code is not null), '[]'::jsonb)::text as skills,
       |t.updated_at from technicians t
       |left join technician_skills ts on ts.tenant_id = t.tenant_id and ts.technician_id = t.id
       |left join skills s on s.tenant_id = ts.tenant_id and s.id = ts.skill_id
  
       |$where
       |group by t.id, t.external_ref, t.name, t.status, t.max_daily_minutes, t.overtime_allowed, t.updated_at
       |order by t.external_ref""".stripMargin

    private def withPolicy(
        apiKey: Option[String],
        authorization: Option[String],
        action: PolicyAction,
        resource: DispatchResource
    )(f: UUID => HttpResponse): HttpResponse =
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (!Policies.can(authenticated.principal.role, action, resource))
              ErrorResponses.json(
                "FORBIDDEN_OPERATIONAL_DATA",
                s"Role may not ${action.wireValue} ${resource.wireValue}",
                403
              )
            else f(UUID.fromString(authenticated.tenant.id))
        )

    private def queryJson(
        sql: String,
        tenantId: UUID,
        build: ResultSet => JsonValue
    ): HttpResponse = {
      val statement = db.prepareStatement(sql)
      try {
        statement.setObject(1, tenantId)
        val rows = statement.executeQuery()
        jsonResponse(StatusCodes.OK.intValue, build(rows))
      } finally statement.close()
    }

    private def queryOne(
        sql: String,
        tenantId: UUID,
        id: UUID,
        build: ResultSet => JsonValue,
        code: String,
        message: String
    ): HttpResponse = {
      val statement = db.prepareStatement(sql)
      try {
        statement.setObject(1, tenantId)
        statement.setObject(2, id)
        val rows = statement.executeQuery()
        if (!rows.next()) ErrorResponses.json(code, message, 404)
        else jsonResponse(StatusCodes.OK.intValue, build(rows))
      } finally statement.close()
    }

    private def jobJson(row: ResultSet): JsonValue.JsObject = JsonValue.obj(
      "job_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
      "external_ref" -> JsonValue.JsString(row.getString("external_ref")),
      "job_type" -> JsonValue.JsString(row.getString("job_type")),
      "priority" -> JsonValue.JsString(row.getString("priority")),
      "status" -> JsonValue.JsString(row.getString("status")),
      "duration_minutes" -> JsonValue.JsNumber(row.getInt("duration_minutes")),
      "sla_due_at" -> JsonValue.JsString(row.getTimestamp("sla_due_at").toInstant.toString),
      "required_skills" -> JsonValue.JsString(row.getString("required_skills")),
      "deferred_reason" -> Option(row.getString("deferred_reason"))
        .map(JsonValue.JsString.apply)
        .getOrElse(JsonValue.JsNull),
      "frozen_assignment_id" -> Option(row.getString("frozen_assignment_id"))
        .map(JsonValue.JsString.apply)
        .getOrElse(JsonValue.JsNull),
      "updated_at" -> JsonValue.JsString(row.getTimestamp("updated_at").toInstant.toString)
    )

    private def technicianJson(row: ResultSet): JsonValue.JsObject = JsonValue.obj(
      "technician_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
      "external_ref" -> JsonValue.JsString(row.getString("external_ref")),
      "name" -> JsonValue.JsString(row.getString("name")),
      "status" -> JsonValue.JsString(row.getString("status")),
      "max_daily_minutes" -> JsonValue.JsNumber(row.getInt("max_daily_minutes")),
      "overtime_allowed" -> JsonValue.JsBoolean(row.getBoolean("overtime_allowed")),
      "skills" -> JsonValue.JsString(row.getString("skills")),
      "updated_at" -> JsonValue.JsString(row.getTimestamp("updated_at").toInstant.toString)
    )

    private def auditJson(row: ResultSet): JsonValue.JsObject = JsonValue.obj(
      "audit_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
      "assignment_id" -> JsonValue.JsString(row.getObject("assignment_id", classOf[UUID]).toString),
      "plan_id" -> JsonValue.JsString(row.getObject("dispatch_plan_id", classOf[UUID]).toString),
      "reason_code" -> JsonValue.JsString(row.getString("reason_code")),
      "note" -> JsonValue.JsString(row.getString("note")),
      "previous_state" -> JsonValue.JsString(row.getString("previous_state")),
      "new_state" -> JsonValue.JsString(row.getString("new_state")),
      "created_at" -> JsonValue.JsString(row.getTimestamp("created_at").toInstant.toString)
    )

    private def validJobStatus(value: String): Boolean =
      Set(
        "draft",
        "ready",
        "queued",
        "scheduled",
        "dispatched",
        "completed",
        "cancelled",
        "unscheduled",
        "failed"
      )(value)

    private def validTechnicianStatus(value: String): Boolean =
      Set("active", "inactive", "on_leave")(value)

    private def booleanField(body: String, key: String): Option[Boolean] = {
      val marker = "\"" + key + "\""
      val keyIndex = body.indexOf(marker)
      val colonIndex = if (keyIndex < 0) -1 else body.indexOf(':', keyIndex + marker.length)
      if (colonIndex < 0) None
      else {
        val tail = body.substring(colonIndex + 1).trim
        if (tail.startsWith("true")) Some(true)
        else if (tail.startsWith("false")) Some(false)
        else None
      }
    }

    private def executeUpdate(sql: String, params: Any*): Int = {
      val statement = db.prepareStatement(sql)
      try {
        params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
        statement.executeUpdate()
      } finally statement.close()
    }

    private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
      HttpResponse(
        status = status,
        entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
      )
  }
}

object OperationalDataRoutes {
  def apply(config: AppConfig, db: Connection): OperationalDataRoutes =
    new OperationalDataRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): OperationalDataRoutes =
    new OperationalDataRoutes(config, dbProvider)
}
