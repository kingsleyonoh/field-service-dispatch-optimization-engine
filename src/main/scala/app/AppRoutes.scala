package app

import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import auth.AuthRoutes

import java.sql.Connection

object AppRoutes {
  def routes(config: AppConfig, db: Connection): Route =
    AuthRoutes(config, db).routes ~ HealthRoutes.routes
}
