package app

import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{OperationalDataRoutes, RequestGuards}
import auth.AuthRoutes
import imports.ImportRoutes
import plans.PlanRoutes
import replay.ReplayRoutes
import ui.UiRoutes

import java.sql.Connection
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

object AppRoutes {
  def routes(config: AppConfig, db: Connection): Route =
    handleExceptions(RequestGuards.sanitizedExceptionHandler) {
      AuthRoutes(config, db).routes ~ ImportRoutes(config, db).routes ~ PlanRoutes(
        config,
        db
      ).routes ~ OperationalDataRoutes(config, db).routes ~ ReplayRoutes(
        config,
        db
      ).routes ~ HealthRoutes
        .routes(config, db) ~ UiRoutes(config, db).routes
    }

  def routes(config: AppConfig, dataSource: DataSource): Route =
    handleExceptions(RequestGuards.sanitizedExceptionHandler) {
      HealthRoutes.routes ~ UiRoutes.staticRoutes ~ { ctx =>
        given ExecutionContext = BlockingExecutionContext.ec
        BlockingExecutionContext
          .run(dataSource.getConnection)
          .flatMap { connection =>
            Try(routes(config, connection)(ctx))
              .fold(Future.failed, identity)
              .andThen { case _ => val _ = Try(connection.close()) }
          }
      }
    }
}
