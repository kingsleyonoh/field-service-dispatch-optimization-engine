package plans

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{ErrorResponses, RequestGuards}
import app.{AppConfig, BlockingExecutionContext}
import auth.{AuthRoutes, DispatchResource, Policies, PolicyAction, SimpleJson}
import constraints.PlanningWindow
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scala.util.Try

class PlanRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  private val authRoutes = AuthRoutes(config, dbProvider)

  val routes: Route = pathPrefix("api" / "plans") {
    optionalHeaderValueByName("X-API-Key") { apiKey =>
      optionalHeaderValueByName("Authorization") { authorization =>
        pathEndOrSingleSlash {
          post {
            RequestGuards.boundedBody() { body =>
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  handleSolve(db, apiKey, authorization, body)
                )
              )
            }
          } ~
            get {
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  handleList(db, apiKey, authorization)
                )
              )
            }
        } ~
          path(JavaUUID) { planId =>
            get {
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  handleDetail(db, apiKey, authorization, planId)
                )
              )
            }
          }
      }
    }
  } ~ DispatchActionRoutes(config, dbProvider, authRoutes).routes

  private def handleSolve(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String],
      body: String
  ): HttpResponse =
    authRoutes
      .resolve(db, apiKey, authorization)
      .fold(
        identity,
        authenticated =>
          if (
            !Policies.can(authenticated.principal.role, PolicyAction.Manage, DispatchResource.Plans)
          )
            ErrorResponses.json("FORBIDDEN_PLAN_SOLVE", "Role may not solve dispatch plans", 403)
          else
            parseWindow(body).fold(
              message => ErrorResponses.json("INVALID_PLANNING_WINDOW", message, 400),
              window =>
                PlanService
                  .solve(
                    db,
                    authenticated,
                    window,
                    config.solver.timeoutSeconds,
                    config.redisUrl,
                    config.solver.maxJobs
                  )
                  .fold(
                    {
                      case message if message.startsWith("SOLVER_JOB_LIMIT_EXCEEDED") =>
                        ErrorResponses.json("SOLVER_JOB_LIMIT_EXCEEDED", message, 413)
                      case _ =>
                        ErrorResponses.json(
                          "PLAN_SOLVE_FAILED",
                          "Dispatch plan solve failed due to an internal error",
                          500
                        )
                    },
                    response => jsonResponse(StatusCodes.Created.intValue, solveJson(response))
                  )
            )
      )

  private def handleList(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String]
  ): HttpResponse =
    authRoutes
      .resolve(db, apiKey, authorization)
      .fold(
        identity,
        authenticated =>
          if (
            !Policies.can(authenticated.principal.role, PolicyAction.Read, DispatchResource.Plans)
          )
            ErrorResponses.json("FORBIDDEN_PLAN_READ", "Role may not read dispatch plans", 403)
          else
            jsonResponse(
              StatusCodes.OK.intValue,
              listPlans(db, UUID.fromString(authenticated.tenant.id))
            )
      )

  private def handleDetail(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String],
      planId: UUID
  ): HttpResponse =
    authRoutes
      .resolve(db, apiKey, authorization)
      .fold(
        identity,
        authenticated =>
          if (
            !Policies.can(authenticated.principal.role, PolicyAction.Read, DispatchResource.Plans)
          )
            ErrorResponses.json("FORBIDDEN_PLAN_READ", "Role may not read dispatch plans", 403)
          else detailPlan(db, UUID.fromString(authenticated.tenant.id), planId)
      )

  private def parseWindow(body: String): Either[String, PlanningWindow] =
    for {
      startRaw <- SimpleJson
        .field(body, "planning_window_start")
        .toRight("planning_window_start is required")
      endRaw <- SimpleJson
        .field(body, "planning_window_end")
        .toRight("planning_window_end is required")
      start <- Try(Instant.parse(startRaw)).toEither.left.map(_ =>
        "planning_window_start must be an ISO instant"
      )
      end <- Try(Instant.parse(endRaw)).toEither.left.map(_ =>
        "planning_window_end must be an ISO instant"
      )
      window <- Either.cond(
        start.isBefore(end),
        PlanningWindow(start, end),
        "planning_window_start must be before planning_window_end"
      )
    } yield window

  private def solveJson(response: PlanSolveResponse): JsonValue.JsObject = JsonValue.obj(
    "plan_id" -> JsonValue.JsString(response.summary.planId.toString),
    "status" -> JsonValue.JsString(response.summary.status),
    "assignment_count" -> JsonValue.JsNumber(response.summary.assignmentCount),
    "unscheduled_count" -> JsonValue.JsNumber(response.summary.unscheduledCount),
    "lock_backend" -> JsonValue.JsString(response.lock.backend.wireValue),
    "standalone_mode" -> JsonValue.JsBoolean(response.lock.standaloneMode),
    "score_summary" -> response.summary.scoreSummary,
    "solver_trace" -> response.summary.solverTrace
  )

  private def listPlans(db: Connection, tenantId: UUID): JsonValue.JsObject = {
    val statement = db.prepareStatement(
      """select id, status, planning_window_start, planning_window_end, tenant_snapshot::text as tenant_snapshot,
        |score_summary::text as score_summary, created_at from dispatch_plans where tenant_id = ? order by created_at desc""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      JsonValue.obj(
        "plans" -> JsonValue.arr(
          Iterator
            .continually(rows)
            .takeWhile(_.next())
            .map(row =>
              JsonValue.obj(
                "plan_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
                "status" -> JsonValue.JsString(row.getString("status")),
                "planning_window_start" -> JsonValue.JsString(
                  row.getTimestamp("planning_window_start").toInstant.toString
                ),
                "planning_window_end" -> JsonValue.JsString(
                  row.getTimestamp("planning_window_end").toInstant.toString
                ),
                "tenant_snapshot" -> JsonValue.JsString(row.getString("tenant_snapshot")),
                "score_summary" -> JsonValue.JsString(row.getString("score_summary"))
              )
            )
            .toVector*
        )
      )
    } finally statement.close()
  }

  private def detailPlan(db: Connection, tenantId: UUID, planId: UUID): HttpResponse =
    planHeader(db, tenantId, planId) match {
      case None => ErrorResponses.json("PLAN_NOT_FOUND", "Dispatch plan was not found", 404)
      case Some(header) =>
        jsonResponse(
          StatusCodes.OK.intValue,
          JsonValue.JsObject(
            header.fields + ("assignments" -> assignmentsJson(db, tenantId, planId))
          )
        )
    }

  private def planHeader(
      db: Connection,
      tenantId: UUID,
      planId: UUID
  ): Option[JsonValue.JsObject] = {
    val statement = db.prepareStatement(
      "select id, status, score_summary::text as score_summary, solver_trace::text as solver_trace from dispatch_plans where tenant_id = ? and id = ?"
    )
    try {
      statement.setObject(1, tenantId)
      statement.setObject(2, planId)
      val row = statement.executeQuery()
      Option.when(row.next())(
        JsonValue.obj(
          "plan_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
          "status" -> JsonValue.JsString(row.getString("status")),
          "score_summary" -> JsonValue.JsString(row.getString("score_summary")),
          "solver_trace" -> JsonValue.JsString(row.getString("solver_trace"))
        )
      )
    } finally statement.close()
  }

  private def assignmentsJson(db: Connection, tenantId: UUID, planId: UUID): JsonValue.JsArray = {
    val statement = db.prepareStatement(
      """select a.id, a.status, a.lock_version, a.explanation::text as explanation, j.external_ref as job_ref, t.external_ref as tech_ref
        |from assignments a join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |left join technicians t on t.tenant_id = a.tenant_id and t.id = a.technician_id
        |where a.tenant_id = ? and a.dispatch_plan_id = ? order by j.external_ref""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setObject(2, planId)
      val rows = statement.executeQuery()
      JsonValue.arr(
        Iterator
          .continually(rows)
          .takeWhile(_.next())
          .map(row =>
            JsonValue.obj(
              "assignment_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
              "job_external_ref" -> JsonValue.JsString(row.getString("job_ref")),
              "lock_version" -> JsonValue.JsNumber(row.getLong("lock_version")),
              "technician_external_ref" -> Option(row.getString("tech_ref"))
                .map(JsonValue.JsString.apply)
                .getOrElse(JsonValue.JsNull),
              "status" -> JsonValue.JsString(row.getString("status")),
              "explanation" -> JsonValue.JsString(row.getString("explanation"))
            )
          )
          .toVector*
      )
    } finally statement.close()
  }

  private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
    HttpResponse(
      status = status,
      entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
    )
}

object PlanRoutes {
  def apply(config: AppConfig, db: Connection): PlanRoutes =
    new PlanRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): PlanRoutes =
    new PlanRoutes(config, dbProvider)
}
