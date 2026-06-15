import app.{AppConfig, ApplicationServer}

object Main {
  def main(args: Array[String]): Unit =
    AppConfig.fromEnv() match {
      case Left(error)   => failStartup(s"Configuration error: $error")
      case Right(config) => ApplicationServer.start(config)
    }

  private def failStartup(message: String): Unit = {
    System.err.println(message)
    sys.exit(1)
  }
}
