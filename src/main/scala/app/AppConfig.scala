package app

import java.nio.file.{Path, Paths}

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
    jwtTtlSeconds: Int,
    apiKeyPepper: String,
    databaseUrl: String,
    redisUrl: String,
    solver: SolverConfig,
    imports: ImportConfig,
    notificationHub: NotificationHubConfig,
    workflowEngine: WorkflowEngineConfig
)

object AppConfig {
  import AppConfigParsing.*

  private final case class ParsedRuntime(
      port: Int,
      solver: SolverConfig,
      imports: ImportConfig,
      notificationEnabled: Boolean,
      workflowEnabled: Boolean
  )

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
      runtime <- parsedRuntime(values)
      appEnv = values.getOrElse("APP_ENV", "development")
      jwtSecret <- required(values, "JWT_SECRET")
      jwtTtlSeconds <- positiveInt(values, "JWT_TTL_SECONDS", 3600)
      apiKeyPepper <- required(values, "API_KEY_PEPPER")
      _ <- secureSecret(appEnv, "JWT_SECRET", jwtSecret)
      _ <- secureSecret(appEnv, "API_KEY_PEPPER", apiKeyPepper)
      databaseUrl <- required(values, "DATABASE_URL")
      redisUrl <- required(values, "REDIS_URL")
      _ <- requiredWhenEnabled(
        appEnv,
        runtime.notificationEnabled,
        values,
        "NOTIFICATION_HUB_API_KEY"
      )
      _ <- requiredWhenEnabled(appEnv, runtime.workflowEnabled, values, "WORKFLOW_ENGINE_API_KEY")
      notificationHub = notificationHubConfig(values, runtime.notificationEnabled)
      workflowEngine = workflowEngineConfig(values, runtime.workflowEnabled)
      _ <- validHttpUrlWhenEnabled(
        notificationHub.enabled,
        "NOTIFICATION_HUB_URL",
        notificationHub.url
      )
      _ <- validHttpUrlWhenEnabled(
        workflowEngine.enabled,
        "WORKFLOW_ENGINE_URL",
        workflowEngine.url
      )
    } yield AppConfig(
      appEnv = appEnv,
      baseUrl = values.getOrElse("APP_BASE_URL", "http://localhost:8080"),
      port = runtime.port,
      selfRegistrationEnabled = selfRegistrationEnabled(values),
      jwtSecret = jwtSecret,
      jwtTtlSeconds = jwtTtlSeconds,
      apiKeyPepper = apiKeyPepper,
      databaseUrl = databaseUrl,
      redisUrl = redisUrl,
      solver = runtime.solver,
      imports = runtime.imports,
      notificationHub = notificationHub,
      workflowEngine = workflowEngine
    )

  private def parsedRuntime(values: Map[String, String]): Either[String, ParsedRuntime] =
    for {
      port <- int(values, "PORT", 8080)
      solver <- solverConfig(values)
      imports <- importConfig(values)
      notificationEnabled <- bool(values, "NOTIFICATION_HUB_ENABLED", default = false)
      workflowEnabled <- bool(values, "WORKFLOW_ENGINE_ENABLED", default = false)
    } yield ParsedRuntime(port, solver, imports, notificationEnabled, workflowEnabled)

  private def solverConfig(values: Map[String, String]): Either[String, SolverConfig] =
    for {
      solverTimeout <- positiveInt(values, "SOLVER_TIMEOUT_SECONDS", 90)
      replanTimeout <- positiveInt(values, "REPLAN_TIMEOUT_SECONDS", 30)
      maxSolverJobs <- positiveInt(values, "MAX_SOLVER_JOBS", 500)
      replayMaxDays <- positiveInt(values, "REPLAY_MAX_DAYS", 31)
      highCostThreshold <- nonNegativeDecimal(
        values,
        "HIGH_COST_REPLAN_THRESHOLD",
        BigDecimal("100.00")
      )
    } yield SolverConfig(
      solverTimeout,
      replanTimeout,
      maxSolverJobs,
      replayMaxDays,
      highCostThreshold
    )

  private def importConfig(values: Map[String, String]): Either[String, ImportConfig] =
    for {
      maxRows <- positiveInt(values, "MAX_IMPORT_ROWS", 50000)
      maxBodyBytes <- positiveInt(values, "MAX_IMPORT_BODY_BYTES", 5242880)
    } yield ImportConfig(maxRows, maxBodyBytes)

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
}
