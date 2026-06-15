package app

import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.OperationalDataRoutes
import auth.AuthRoutes
import imports.ImportRoutes
import plans.PlanRoutes
import replay.ReplayRoutes
import ui.UiRoutes

import java.sql.Connection

object AppRoutes {
  def routes(config: AppConfig, db: Connection): Route =
    AuthRoutes(config, db).routes ~ ImportRoutes(config, db).routes ~ PlanRoutes(
      config,
      db
    ).routes ~ OperationalDataRoutes(config, db).routes ~ ReplayRoutes(
      config,
      db
    ).routes ~ HealthRoutes
      .routes(config, db) ~ UiRoutes(config, db).routes
}
