package app

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route

import java.sql.Connection

object HealthRoutes {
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
    get { complete(jsonResponse(databaseHealth(db))) }
  } ~ path("health" / "ready") {
    get { complete(jsonResponse(readiness(config, db))) }
  } ~ path("metrics") {
    get { complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, metricsText)) }
  }

  private def databaseHealth(db: Connection): String = {
    val statement = db.prepareStatement("select 1")
    try {
      val rows = statement.executeQuery()
      val ok = rows.next() && rows.getInt(1) == 1
      s"{\"status\":\"${if ok then "ok" else "failed"}\",\"database\":\"postgres\"}"
    } catch {
      case error: Exception =>
        s"{\"status\":\"failed\",\"database\":\"postgres\",\"error\":\"${escape(error.getMessage)}\"}"
    } finally statement.close()
  }

  private def readiness(config: AppConfig, db: Connection): String = {
    val dbJson = databaseHealth(db)
    val warnings = Vector(
      Option.when(config.notificationHub.enabled)("notification_hub_unverified"),
      Option.when(config.workflowEngine.enabled)("workflow_engine_unverified")
    ).flatten
    val warningsJson = warnings.map(warning => s"\"$warning\"").mkString("[", ",", "]")
    s"{\"status\":\"ready\",\"database\":$dbJson,\"warnings\":$warningsJson}"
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

  private def escape(value: String): String =
    Option(value).getOrElse("").replace("\\", "\\\\").replace("\"", "\\\"")
}
