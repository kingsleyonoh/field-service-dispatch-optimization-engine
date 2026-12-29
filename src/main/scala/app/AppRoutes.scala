package app

import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{OperationalDataRoutes, RequestGuards}
import auth.AuthRoutes
import db.ConnectionProvider
import imports.ImportRoutes
import plans.PlanRoutes
import replay.ReplayRoutes
import ui.UiRoutes

import java.sql.Connection
import javax.sql.DataSource

object AppRoutes {
  def routes(config: AppConfig, db: Connection): Route =
    routes(config, ConnectionProvider.fromConnection(db))

  def routes(config: AppConfig, dataSource: DataSource): Route =
    routes(config, ConnectionProvider.fromDataSource(dataSource))

  def routes(config: AppConfig, dbProvider: ConnectionProvider): Route =
    handleExceptions(RequestGuards.sanitizedExceptionHandler) {
      HealthRoutes.routes(config, dbProvider) ~
        AuthRoutes(config, dbProvider).routes ~
        ImportRoutes(config, dbProvider).routes ~
        PlanRoutes(config, dbProvider).routes ~
        OperationalDataRoutes(config, dbProvider).routes ~
        ReplayRoutes(config, dbProvider).routes ~
        UiRoutes(config, dbProvider).routes
    }
}
