import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import app.{AppConfig, HealthRoutes}

import scala.concurrent.ExecutionContextExecutor
import scala.io.StdIn
import scala.util.{Failure, Success}

object Main {
  def main(args: Array[String]): Unit = {
    AppConfig.fromEnv() match {
      case Left(error) =>
        System.err.println(s"Configuration error: $error")
        sys.exit(1)
      case Right(config) =>
        given system: ActorSystem = ActorSystem("field-service-dispatch")
        given executionContext: ExecutionContextExecutor = system.dispatcher

        val binding = Http().newServerAt("0.0.0.0", config.port).bind(HealthRoutes.routes)
        binding.onComplete {
          case Success(serverBinding) =>
            val address = serverBinding.localAddress
            println(
              s"Field Service Dispatch Optimization Engine listening on ${address.getHostString}:${address.getPort}"
            )
          case Failure(exception) =>
            System.err.println(s"Failed to bind HTTP server: ${exception.getMessage}")
            system.terminate()
        }

        if (config.appEnv == "development") {
          println("Press ENTER to stop the server.")
          StdIn.readLine()
          binding.flatMap(_.unbind()).onComplete(_ => system.terminate())
        }
    }
  }
}
