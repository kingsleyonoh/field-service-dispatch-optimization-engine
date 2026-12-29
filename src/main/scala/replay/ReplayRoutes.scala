package replay

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.server.Route
import api.{ErrorResponses, RequestGuards}
import app.{AppConfig, BlockingExecutionContext}
import auth.{AuthRoutes, DispatchResource, Policies, PolicyAction, TenantRole, SimpleJson}
import constraints.PlanningWindow
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}
import plans.PlanRepository

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Try

class ReplayRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  private val authRoutes = AuthRoutes(config, dbProvider)

  val routes: Route = pathPrefix("api" / "replays") {
    optionalCookie("dispatch_session") { session =>
      optionalHeaderValueByName("X-API-Key") { apiKey =>
        optionalHeaderValueByName("Authorization") { authorization =>
          val effectiveAuthorization =
            authorization.orElse(session.map(cookie => s"Bearer ${cookie.value}"))
          pathEndOrSingleSlash {
            post {
              RequestGuards.boundedBody() { body =>
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    runReplay(db, apiKey, effectiveAuthorization, body)
                  )
                )
              }
            }
          } ~ pathPrefix(JavaUUID) { replayId =>
            pathEndOrSingleSlash {
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    getReplay(db, apiKey, effectiveAuthorization, replayId)
                  )
                )
              }
            } ~ path("export") {
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    exportReplay(db, apiKey, effectiveAuthorization, replayId)
                  )
                )
              }
            }
          }
        }
      }
    }
  }

  private def runReplay(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String],
      body: String
  ): HttpResponse = authRoutes
    .resolve(db, apiKey, authorization)
    .fold(
      identity,
      authenticated =>
        if (authenticated.principal.role != TenantRole.Admin)
          ErrorResponses
            .json("FORBIDDEN_REPLAY_RUN", "Only admins may start replay benchmarks", 403)
        else
          parseWindow(body).flatMap(window =>
            ReplayService.validateWindow(window, config.solver.replayMaxDays).map(_ => window)
          ) match {
            case Left(message) => ErrorResponses.json("INVALID_REPLAY_WINDOW", message, 400)
            case Right(window) =>
              val bundle = PlanRepository.loadInput(db, authenticated, window)
              if (bundle.input.jobs.size > config.solver.maxJobs)
                ErrorResponses.json(
                  "SOLVER_JOB_LIMIT_EXCEEDED",
                  s"Ready jobs (${bundle.input.jobs.size}) exceed maximum solver jobs (${config.solver.maxJobs})",
                  413
                )
              else {
                val report = ReplayService.compare(bundle.input, config.solver.timeoutSeconds)
                val replayId =
                  persistReplay(db, UUID.fromString(authenticated.tenant.id), window, report)
                jsonResponse(
                  StatusCodes.Created.intValue,
                  JsonValue.JsObject(
                    report.json.fields ++ Map(
                      "replay_id" -> JsonValue.JsString(replayId.toString),
                      "status" -> JsonValue.JsString("completed")
                    )
                  )
                )
              }
          }
    )

  private def getReplay(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String],
      replayId: UUID
  ): HttpResponse = authRoutes
    .resolve(db, apiKey, authorization)
    .fold(
      identity,
      authenticated =>
        if (!Policies.can(authenticated.principal.role, PolicyAction.Read, DispatchResource.Plans))
          ErrorResponses.json("FORBIDDEN_REPLAY_READ", "Role may not read replay reports", 403)
        else
          replayPayload(db, UUID.fromString(authenticated.tenant.id), replayId)
            .fold(identity, value => jsonResponse(StatusCodes.OK.intValue, value))
    )

  private def exportReplay(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String],
      replayId: UUID
  ): HttpResponse = authRoutes
    .resolve(db, apiKey, authorization)
    .fold(
      identity,
      authenticated =>
        if (!Policies.can(authenticated.principal.role, PolicyAction.Read, DispatchResource.Plans))
          ErrorResponses.json("FORBIDDEN_REPLAY_READ", "Role may not read replay reports", 403)
        else
          replayPayload(db, UUID.fromString(authenticated.tenant.id), replayId).fold(
            identity,
            value =>
              HttpResponse(
                status = StatusCodes.OK,
                headers = List(
                  RawHeader(
                    "Content-Disposition",
                    s"attachment; filename=\"replay-$replayId.json\""
                  )
                ),
                entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
              )
          )
    )

  private def parseWindow(body: String): Either[String, PlanningWindow] = for {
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
  } yield PlanningWindow(start, end)

  private def persistReplay(
      db: Connection,
      tenantId: UUID,
      window: PlanningWindow,
      report: ReplayComparisonReport
  ): UUID = {
    val replayId = UUID.randomUUID()
    val statement = db.prepareStatement(
      """insert into replay_runs (id, tenant_id, status, window_start, window_end, policy, input_snapshot, metrics)
        |values (?, ?, 'completed', ?, ?, 'optimizer', ?::jsonb, ?::jsonb)""".stripMargin
    )
    try {
      statement.setObject(1, replayId)
      statement.setObject(2, tenantId)
      statement.setTimestamp(3, Timestamp.from(window.start))
      statement.setTimestamp(4, Timestamp.from(window.end))
      statement.setString(5, report.json.render)
      statement.setString(6, report.metrics.render)
      statement.executeUpdate()
      replayId
    } finally statement.close()
  }

  private def replayPayload(
      db: Connection,
      tenantId: UUID,
      replayId: UUID
  ): Either[HttpResponse, JsonValue.JsObject] = {
    val statement = db.prepareStatement(
      """select id, status, input_snapshot::text as report, metrics::text as metrics, created_at
        |from replay_runs where tenant_id = ? and id = ?""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setObject(2, replayId)
      val rows = statement.executeQuery()
      if (!rows.next()) Left(ErrorResponses.json("REPLAY_NOT_FOUND", "Replay was not found", 404))
      else
        Right(
          JsonValue.obj(
            "replay_id" -> JsonValue.JsString(rows.getObject("id", classOf[UUID]).toString),
            "status" -> JsonValue.JsString(rows.getString("status")),
            "report" -> JsonValue.JsString(rows.getString("report")),
            "metrics" -> JsonValue.JsString(rows.getString("metrics")),
            "created_at" -> JsonValue.JsString(rows.getTimestamp("created_at").toInstant.toString)
          )
        )
    } finally statement.close()
  }

  private def jsonResponse(status: Int, value: JsonValue): HttpResponse = HttpResponse(
    status = status,
    entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
  )
}

object ReplayRoutes {
  def apply(config: AppConfig, db: Connection): ReplayRoutes =
    new ReplayRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): ReplayRoutes =
    new ReplayRoutes(config, dbProvider)
}
