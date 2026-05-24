package app

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*
import scala.util.Try

final case class SolverConfig(
    timeoutSeconds: Int,
    replanTimeoutSeconds: Int,
    maxJobs: Int,
    replayMaxDays: Int,
    highCostReplanThreshold: BigDecimal
)
final case class NotificationHubConfig(enabled: Boolean, url: String, apiKey: Option[String])
final case class ImportConfig(maxRows: Int, maxBodyBytes: Int)
final case class WorkflowEngineConfig(
    enabled: Boolean,
    url: String,
    apiKey: Option[String],
    overtimeApprovalWorkflowId: Option[String]
)

final case class AppConfig(
    appEnv: String,
    baseUrl: String,
    port: Int,
    selfRegistrationEnabled: Boolean,
    jwtSecret: String,
    apiKeyPepper: String,
    databaseUrl: String,
    redisUrl: String,
    solver: SolverConfig,
    imports: ImportConfig,
    notificationHub: NotificationHubConfig,
    workflowEngine: WorkflowEngineConfig
)

object AppConfig {
  def fromEnv(): Either[String, AppConfig] = fromEnvironment(sys.env, Paths.get("."))

  def fromEnvironment(
      environment: Map[String, String],
      workingDirectory: Path
  ): Either[String, AppConfig] =
    for {
      exampleValues <- dotenvValues(workingDirectory.resolve(".env.example"))
      localValues <- dotenvValues(workingDirectory.resolve(".env"))
      config <- fromMap(exampleValues ++ localValues ++ environment)
    } yield config

  def fromMap(values: Map[String, String]): Either[String, AppConfig] =
    for {
      port <- int(values, "PORT", 8080)
      solverTimeout <- int(values, "SOLVER_TIMEOUT_SECONDS", 90)
      replanTimeout <- int(values, "REPLAN_TIMEOUT_SECONDS", 30)
      maxSolverJobs <- int(values, "MAX_SOLVER_JOBS", 500)
      replayMaxDays <- int(values, "REPLAY_MAX_DAYS", 31)
      maxImportRows <- positiveInt(values, "MAX_IMPORT_ROWS", 50000)
      maxImportBodyBytes <- positiveInt(values, "MAX_IMPORT_BODY_BYTES", 5242880)
      highCostThreshold <- decimal(values, "HIGH_COST_REPLAN_THRESHOLD", BigDecimal("100.00"))
      appEnv = values.getOrElse("APP_ENV", "development")
      jwtSecret <- required(values, "JWT_SECRET")
      apiKeyPepper <- required(values, "API_KEY_PEPPER")
      _ <- secureSecret(appEnv, "JWT_SECRET", jwtSecret)
      _ <- secureSecret(appEnv, "API_KEY_PEPPER", apiKeyPepper)
      databaseUrl <- required(values, "DATABASE_URL")
      redisUrl <- required(values, "REDIS_URL")
      notificationEnabled <- bool(values, "NOTIFICATION_HUB_ENABLED", default = false)
      workflowEnabled <- bool(values, "WORKFLOW_ENGINE_ENABLED", default = false)
      _ <- requiredWhenEnabled(appEnv, notificationEnabled, values, "NOTIFICATION_HUB_API_KEY")
      _ <- requiredWhenEnabled(appEnv, workflowEnabled, values, "WORKFLOW_ENGINE_API_KEY")
    } yield AppConfig(
      appEnv = appEnv,
      baseUrl = values.getOrElse("APP_BASE_URL", "http://localhost:8080"),
      port = port,
      selfRegistrationEnabled = selfRegistrationEnabled(values),
      jwtSecret = jwtSecret,
      apiKeyPepper = apiKeyPepper,
      databaseUrl = databaseUrl,
      redisUrl = redisUrl,
      solver = SolverConfig(
        solverTimeout,
        replanTimeout,
        maxSolverJobs,
        replayMaxDays,
        highCostThreshold
      ),
      imports = ImportConfig(maxImportRows, maxImportBodyBytes),
      notificationHub = notificationHubConfig(values, notificationEnabled),
      workflowEngine = workflowEngineConfig(values, workflowEnabled)
    )

  private def selfRegistrationEnabled(values: Map[String, String]): Boolean =
    values.get("SELF_REGISTRATION_ENABLED").forall(_.toBooleanOption.getOrElse(false))

  private def notificationHubConfig(
      values: Map[String, String],
      enabled: Boolean
  ): NotificationHubConfig =
    NotificationHubConfig(
      enabled = enabled,
      url = values.getOrElse("NOTIFICATION_HUB_URL", "http://localhost:3847"),
      apiKey = values.get("NOTIFICATION_HUB_API_KEY").filter(_.nonEmpty)
    )

  private def workflowEngineConfig(
      values: Map[String, String],
      enabled: Boolean
  ): WorkflowEngineConfig =
    WorkflowEngineConfig(
      enabled = enabled,
      url = values.getOrElse("WORKFLOW_ENGINE_URL", "https://workflows.kingsleyonoh.com"),
      apiKey = values.get("WORKFLOW_ENGINE_API_KEY").filter(_.nonEmpty),
      overtimeApprovalWorkflowId =
        values.get("WORKFLOW_OVERTIME_APPROVAL_WORKFLOW_ID").filter(_.nonEmpty)
    )

  private def dotenvValues(path: Path): Either[String, Map[String, String]] =
    if (!Files.exists(path)) Right(Map.empty)
    else
      Try(Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector).toEither.left
        .map(error => s"Unable to read ${path.getFileName}: ${error.getMessage}")
        .flatMap { lines =>
          lines.zipWithIndex.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
            case (Left(error), _) => Left(error)
            case (Right(acc), (line, index)) =>
              parseDotenvLine(path.getFileName.toString, index + 1, line).map(acc ++ _)
          }
        }

  private def parseDotenvLine(
      fileName: String,
      lineNumber: Int,
      line: String
  ): Either[String, Map[String, String]] = {
    val trimmed = line.trim
    if (trimmed.isEmpty || trimmed.startsWith("#")) Right(Map.empty)
    else {
      val withoutExport = trimmed.stripPrefix("export ")
      val separator = withoutExport.indexOf('=')
      if (separator <= 0) Left(s"$fileName:$lineNumber must be KEY=VALUE")
      else {
        val key = withoutExport.substring(0, separator).trim
        val rawValue = withoutExport.substring(separator + 1).trim
        if (!key.matches("[A-Z_][A-Z0-9_]*")) Left(s"$fileName:$lineNumber has invalid key $key")
        else Right(Map(key -> unquote(rawValue)))
      }
    }
  }

  private def unquote(value: String): String =
    if (value.length >= 2 && value.head == '"' && value.last == '"')
      value.substring(1, value.length - 1)
    else if (value.length >= 2 && value.head == '\'' && value.last == '\'')
      value.substring(1, value.length - 1)
    else value

  private def required(values: Map[String, String], key: String): Either[String, String] =
    values.get(key).filter(_.nonEmpty).toRight(s"Missing required environment variable $key")

  private def secureSecret(
      appEnv: String,
      key: String,
      value: String
  ): Either[String, Unit] = {
    if (localEnv(appEnv)) Right(())
    else if (Set("change-me", "xxxxx").contains(value))
      Left(s"$key must be set to a non-placeholder value outside development/test")
    else if (value.length < 32)
      Left(s"$key must be at least 32 characters outside development/test")
    else Right(())
  }

  private def requiredWhenEnabled(
      appEnv: String,
      enabled: Boolean,
      values: Map[String, String],
      key: String
  ): Either[String, Unit] =
    if (!enabled || localEnv(appEnv) || values.get(key).exists(_.nonEmpty)) Right(())
    else Left(s"$key is required when its integration is enabled outside development/test")

  private def localEnv(appEnv: String): Boolean = Set("development", "test").contains(appEnv)

  private def int(values: Map[String, String], key: String, default: Int): Either[String, Int] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(_.toIntOption.toRight(s"$key must be an integer"))
      .getOrElse(Right(default))

  private def positiveInt(
      values: Map[String, String],
      key: String,
      default: Int
  ): Either[String, Int] =
    int(values, key, default).flatMap { value =>
      if (value > 0) Right(value) else Left(s"$key must be positive")
    }

  private def decimal(
      values: Map[String, String],
      key: String,
      default: BigDecimal
  ): Either[String, BigDecimal] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(raw => scala.util.Try(BigDecimal(raw)).toEither.left.map(_ => s"$key must be a decimal"))
      .getOrElse(Right(default))

  private def bool(
      values: Map[String, String],
      key: String,
      default: Boolean
  ): Either[String, Boolean] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(_.toBooleanOption.toRight(s"$key must be true or false"))
      .getOrElse(Right(default))
}
