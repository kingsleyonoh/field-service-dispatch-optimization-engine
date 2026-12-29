package app

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import org.slf4j.LoggerFactory

import java.sql.Connection

object HealthRoutes {
  private val logger = LoggerFactory.getLogger(getClass)

  val routes: Route = path("health") {
    get {
      complete(
        jsonResponse(
          "{\"status\":\"ok\",\"service\":\"field-service-dispatch-optimization-engine\"}"
        )
      )
    }
  }

  def routes(config: AppConfig, db: Connection): Route = path("health") {
    get {
      complete(
        jsonResponse(
          "{\"status\":\"ok\",\"service\":\"field-service-dispatch-optimization-engine\"}"
        )
      )
    }
  } ~ path("health" / "db") {
    get { complete(BlockingExecutionContext.run(databaseHealthResponse(db))) }
  } ~ path("health" / "ready") {
    get { complete(BlockingExecutionContext.run(readinessResponse(config, db))) }
  } ~ path("metrics") {
    get { complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, metricsText)) }
  }

  private def databaseHealthStatus(db: Connection): (Boolean, String) = {
    val statement = db.prepareStatement("select 1")
    try {
      val rows = statement.executeQuery()
      val ok = rows.next() && rows.getInt(1) == 1
      ok -> s"{\"status\":\"${if ok then "ok" else "failed"}\",\"database\":\"postgres\"}"
    } catch {
      case error: Exception =>
        logger.warn("Database health check failed: {}", ErrorSanitizer.sanitizeThrowable(error))
        false -> "{\"status\":\"failed\",\"database\":\"postgres\",\"error\":\"database_unavailable\"}"
    } finally statement.close()
  }

  private def databaseHealthResponse(db: Connection): HttpResponse = {
    val (ok, body) = databaseHealthStatus(db)
    HttpResponse(
      status = if ok then StatusCodes.OK else StatusCodes.ServiceUnavailable,
      entity = HttpEntity(ContentTypes.`application/json`, body)
    )
  }

  private def readinessResponse(config: AppConfig, db: Connection): HttpResponse = {
    val (ok, dbJson) = databaseHealthStatus(db)
    val warnings = Vector(
      Option.when(config.notificationHub.enabled)("notification_hub_unverified"),
      Option.when(config.workflowEngine.enabled)("workflow_engine_unverified")
    ).flatten
    val warningsJson = warnings.map(warning => s"\"$warning\"").mkString("[", ",", "]")
    val overallStatus = if ok then "ready" else "degraded"
    HttpResponse(
      status = if ok then StatusCodes.OK else StatusCodes.ServiceUnavailable,
      entity = HttpEntity(
        ContentTypes.`application/json`,
        s"{\"status\":\"$overallStatus\",\"database\":$dbJson,\"warnings\":$warningsJson}"
      )
    )
  }

  private val metricsText: String =
    """# HELP dispatch_solve_duration_seconds Dispatch solve duration.
      |# TYPE dispatch_solve_duration_seconds histogram
      |dispatch_solve_duration_seconds_count 0
      |# HELP dispatch_solve_status_total Dispatch solve status count.
      |# TYPE dispatch_solve_status_total counter
      |dispatch_solve_status_total{status="ready"} 0
      |dispatch_unscheduled_jobs 0
      |dispatch_sla_risk_jobs 0
      |outbox_publish_duration_seconds_count 0
      |workflow_approval_status_total{status="pending"} 0
      |replay_duration_seconds_count 0
      |""".stripMargin

  private def jsonResponse(body: String): HttpResponse =
    HttpResponse(entity = HttpEntity(ContentTypes.`application/json`, body))
}
