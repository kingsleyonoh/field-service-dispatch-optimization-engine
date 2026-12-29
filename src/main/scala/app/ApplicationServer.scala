package app

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import db.{Migrations, Pool}

import javax.sql.DataSource
import scala.concurrent.ExecutionContextExecutor
import scala.io.StdIn
import scala.util.{Failure, Success}

object ApplicationServer {
  def start(config: AppConfig): Unit = {
    given system: ActorSystem = ActorSystem("field-service-dispatch")
    given executionContext: ExecutionContextExecutor = system.dispatcher

    val dataSource = dataSourceOrExit(config)
    applyMigrationsOrExit(dataSource)
    val binding =
      Http().newServerAt("0.0.0.0", config.port).bind(AppRoutes.routes(config, dataSource))
    binding.onComplete {
      case Success(serverBinding) => logBoundAddress(serverBinding.localAddress)
      case Failure(exception)     => failBind(exception)
    }
    awaitDevelopmentShutdown(config, binding)
  }

  private def dataSourceOrExit(config: AppConfig): DataSource =
    Pool.dataSource(config) match {
      case Left(error) =>
        exitWith(s"Database configuration error: ${ErrorSanitizer.sanitizeMessage(error)}")
      case Right(pool) => pool
    }

  private def applyMigrationsOrExit(dataSource: DataSource): Unit = {
    val connection = dataSource.getConnection
    try {
      Migrations.applyAll(connection) match {
        case Left(error) =>
          exitWith(ErrorSanitizer.sanitizeMessage(error, fallback = "Database migration failed"))
        case Right(applied) =>
          println(s"Applied $applied database migration(s).")
      }
    } finally connection.close()
  }

  private def logBoundAddress(address: java.net.InetSocketAddress): Unit =
    println(
      s"Field Service Dispatch Optimization Engine listening on ${address.getHostString}:${address.getPort}"
    )

  private def failBind(exception: Throwable)(using system: ActorSystem): Unit = {
    System.err.println(
      s"Failed to bind HTTP server: ${ErrorSanitizer.sanitizeThrowable(exception)}"
    )
    val _ = system.terminate()
  }

  private def awaitDevelopmentShutdown(
      config: AppConfig,
      binding: scala.concurrent.Future[Http.ServerBinding]
  )(using system: ActorSystem, executionContext: ExecutionContextExecutor): Unit =
    if (config.appEnv == "development") {
      println("Press ENTER to stop the server.")
      StdIn.readLine()
      binding.flatMap(_.unbind()).onComplete { _ =>
        Pool.closeAll()
        system.terminate()
      }
    }

  private def exitWith(message: String): Nothing = {
    System.err.println(message)
    sys.exit(1)
  }
}
