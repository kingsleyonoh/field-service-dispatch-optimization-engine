package security

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.testkit.ScalatestRouteTest
import api.RequestGuards
import app.{
  AppConfig,
  AppRoutes,
  BlockingExecutionContext,
  ErrorSanitizer,
  HealthRoutes,
  WorkflowEngineConfig
}
import auth.{AuthRoutes, Security}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import jobs.BackgroundJobs
import json.SnapshotCodec
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import plans.DispatchActionRoutes
import ui.UiRoutes

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.sql.{Connection, PreparedStatement, ResultSet, SQLException}
import java.time.Duration
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.sql.DataSource
import scala.concurrent.Await
import scala.concurrent.duration.*

class SecurityAndHygieneSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {

  private def baseEnv(overrides: (String, String)*): Map[String, String] =
    Map(
      "APP_ENV" -> "test",
      "JWT_SECRET" -> "test-jwt-secret",
      "API_KEY_PEPPER" -> "test-api-pepper",
      "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
      "REDIS_URL" -> "redis://localhost:6379"
    ) ++ overrides

  "Repository secret-hygiene ignore rules" should {
    "harden .gitignore and .dockerignore against env files, credentials, and private keys" in {
      val gitignore = Files.readString(Path.of(".gitignore"), StandardCharsets.UTF_8)
      val dockerignore = Files.readString(Path.of(".dockerignore"), StandardCharsets.UTF_8)

      Seq(".env*", "!.env.example", "**/credentials.json", "**/*.key", "**/*.pem").foreach {
        pattern =>
          gitignore should include(pattern)
          dockerignore should include(pattern)
      }
    }
  }

  "AppConfig fail-closed and validation rules" should {
    "default optional ecosystem integrations strictly to false when unset or blank" in {
      val config = AppConfig
        .fromMap(
          baseEnv(
            "NOTIFICATION_HUB_ENABLED" -> "",
            "WORKFLOW_ENGINE_ENABLED" -> ""
          )
        )
        .toOption
        .get

      config.notificationHub.enabled shouldBe false
      config.workflowEngine.enabled shouldBe false
    }

    "reject non-positive solver limits and negative replan cost thresholds" in {
      AppConfig.fromMap(baseEnv("SOLVER_TIMEOUT_SECONDS" -> "0")).isLeft shouldBe true
      AppConfig.fromMap(baseEnv("REPLAN_TIMEOUT_SECONDS" -> "-5")).isLeft shouldBe true
      AppConfig.fromMap(baseEnv("MAX_SOLVER_JOBS" -> "0")).isLeft shouldBe true
      AppConfig.fromMap(baseEnv("REPLAY_MAX_DAYS" -> "-1")).isLeft shouldBe true
      AppConfig.fromMap(baseEnv("HIGH_COST_REPLAN_THRESHOLD" -> "-0.01")).isLeft shouldBe true
    }

    "reject unsafe integration URLs when integrations are enabled" in {
      val badScheme = AppConfig.fromMap(
        baseEnv(
          "NOTIFICATION_HUB_ENABLED" -> "true",
          "NOTIFICATION_HUB_URL" -> "file:///etc/passwd"
        )
      )
      badScheme.isLeft shouldBe true

      val embeddedCreds = AppConfig.fromMap(
        baseEnv(
          "WORKFLOW_ENGINE_ENABLED" -> "true",
          "WORKFLOW_ENGINE_URL" -> "https://user:secret@workflows.example.test"
        )
      )
      embeddedCreds.isLeft shouldBe true

      val emptyUserInfo = AppConfig.fromMap(
        baseEnv(
          "NOTIFICATION_HUB_ENABLED" -> "true",
          "NOTIFICATION_HUB_URL" -> "https://@hub.example.test"
        )
      )
      emptyUserInfo.isLeft shouldBe true

      val withQuery = AppConfig.fromMap(
        baseEnv(
          "NOTIFICATION_HUB_ENABLED" -> "true",
          "NOTIFICATION_HUB_URL" -> "https://hub.test?a=1"
        )
      )
      withQuery.isLeft shouldBe true

      val withFragment = AppConfig.fromMap(
        baseEnv(
          "WORKFLOW_ENGINE_ENABLED" -> "true",
          "WORKFLOW_ENGINE_URL" -> "https://workflows.test#frag"
        )
      )
      withFragment.isLeft shouldBe true
    }
  }

  "ErrorSanitizer" should {
    "redact JDBC passwords, bearer tokens, API keys, JWTs, and explicit secrets" in {
      val fakeCredUrl =
        "jdbc:postgresql://" + "user" + ":" + "supersecret" + "@db.internal:5432/app?password=pgpass123"
      val raw =
        s"Failed connecting $fakeCredUrl\n" +
          "Authorization: Bearer abcdef1234567890 token=my-secret-val fsd_abcdefghijklmnopqrstuvwxyz"
      val sanitized = ErrorSanitizer.sanitizeMessage(raw, secrets = Seq("my-secret-val"))

      sanitized should not include "supersecret"
      sanitized should not include "pgpass123"
      sanitized should not include "abcdef1234567890"
      sanitized should not include "my-secret-val"
      sanitized should not include "fsd_abcdefghijklmnopqrstuvwxyz"
      sanitized should not include "\n"
    }

    "redact passwords containing @ in URLs without corrupting JSON or query emails" in {
      val atInPassword = ErrorSanitizer.sanitizeMessage("https://user:p@ssword@host/api")
      atInPassword shouldBe "https://<redacted>@host/api"
      atInPassword should not include "p@ssword"
      atInPassword should not include "ssword"

      val jsonWithUrlAndEmail = """{"url":"https://h1","email":"alice@example.com"}"""
      ErrorSanitizer.sanitizeMessage(jsonWithUrlAndEmail) shouldBe jsonWithUrlAndEmail

      val queryEmail = ErrorSanitizer.sanitizeMessage("https://u:p@h1?email=a@b.com")
      queryEmail shouldBe "https://<redacted>@h1?email=a@b.com"
    }

    "redact JSON secrets with spaces, Basic auth, and X-API-Key headers without ReDoS" in {
      val jsonSecret =
        ErrorSanitizer.sanitizeMessage("""{"password":"secret with spaces","user":"alice"}""")
      jsonSecret should not include "secret with spaces"
      jsonSecret should include(""""password":"<redacted>"""")
      jsonSecret should include(""""user":"alice"""")

      val basicAuth = ErrorSanitizer.sanitizeMessage("Authorization: Basic dXNlcjpwYXNz")
      basicAuth should not include "dXNlcjpwYXNz"
      basicAuth should include("Authorization: Basic <redacted>")

      val standaloneBasic = ErrorSanitizer.sanitizeMessage("Failed Basic dXNlcjpwYXNz")
      standaloneBasic should not include "dXNlcjpwYXNz"

      val apiKeyHeader = ErrorSanitizer.sanitizeMessage("X-API-Key: sk_test")
      apiKeyHeader should not include "sk_test"
      apiKeyHeader should include("X-API-Key: <redacted>")

      val redosInput = "{\"password\":\"" + "\\".repeat(20000) + "unterminated-secret"
      val startedAt = System.nanoTime()
      val sanitizedRedos = ErrorSanitizer.sanitizeMessage(redosInput)
      val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
      elapsedMs should be < 1000L
      sanitizedRedos should not include "unterminated-secret"
    }

    "map SQL exceptions without exposing raw database internals" in {
      val sqlError = new SQLException(
        "ERROR: duplicate key value violates unique constraint \"jobs_pkey\" Detail: Key=(secret)",
        "23505"
      )
      val sanitized = ErrorSanitizer.sanitizeDbError(sqlError)
      sanitized shouldBe "duplicate record violates unique constraint"
      sanitized should not include "secret"
    }
  }

  "Security token and password parsing" should {
    "return None/false instead of throwing on malformed Base64url or oversized passwords" in {
      val malformedUnsigned = "header.!!!invalid-base64!!!"
      val validSig = signHmacSha256(malformedUnsigned, "secret")
      Security.verifyJwt(s"$malformedUnsigned.$validSig", "secret") shouldBe None
      Security.verifyPassword("pw", "pbkdf2_sha256$120000$!!!bad!!!$!!!bad!!!") shouldBe false
      Security.verifyPassword("x".repeat(2000), Security.passwordHash("valid")) shouldBe false
      an[IllegalArgumentException] should be thrownBy Security.passwordHash("x".repeat(1025))
    }
  }

  "BackgroundJobs outbound HTTP client hardening" should {
    "enforce connect timeout and Redirect.NEVER on the shared HttpClient" in {
      BackgroundJobs.httpClient.connectTimeout() shouldBe java.util.Optional.of(
        Duration.ofSeconds(2)
      )
      BackgroundJobs.httpClient.followRedirects() shouldBe HttpClient.Redirect.NEVER
    }

    "reject non-http(s) URLs, embedded credentials, query strings, and fragments" in {
      BackgroundJobs.validateOutboundUrl("file:///etc/hosts").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("https://admin:pass@hub.example.test").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("https://@host").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("https://hub.test?a=1").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("https://hub.test#frag").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("").isLeft shouldBe true
      BackgroundJobs.validateOutboundUrl("https://hub.example.test").isRight shouldBe true
    }

    "validate workflow/execution path segment IDs against traversal and control characters" in {
      Seq("..", ".", "../admin", "a..b", "wf/1", "wf\\1", "wf 1", "wf\n1", "", "-bad").foreach {
        badId =>
          BackgroundJobs.validatePathSegmentId(badId, "workflow_id").isLeft shouldBe true
      }
      BackgroundJobs.validatePathSegmentId("wf_1.0-ok", "workflow_id") shouldBe Right("wf_1.0-ok")

      val hits = new AtomicInteger(0)
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val port = server.getAddress.getPort
      server.createContext(
        "/",
        (exchange: HttpExchange) => {
          hits.incrementAndGet()
          exchange.sendResponseHeaders(200, -1)
          exchange.close()
        }
      )
      server.start()
      try {
        val tenantId = UUID.randomUUID()
        val approvalId = UUID.randomUUID()
        val recordedPayloads = scala.collection.mutable.ArrayBuffer.empty[String]
        val db = fakeWorkflowConnection(tenantId, approvalId, recordedPayloads)

        val traversalResult = BackgroundJobs.triggerWorkflowApprovals(
          db,
          tenantId,
          WorkflowEngineConfig(
            enabled = true,
            url = s"http://127.0.0.1:$port",
            apiKey = Some("secret-wf-key"),
            overtimeApprovalWorkflowId = Some("..")
          )
        )
        traversalResult.triggeredApprovals shouldBe empty
        traversalResult.failedApprovals shouldBe Seq(approvalId)
        hits.get() shouldBe 0
        recordedPayloads.mkString(" ") should include("invalid_workflow_id")

        val blankKeyPayloads = scala.collection.mutable.ArrayBuffer.empty[String]
        val blankKeyDb = fakeWorkflowConnection(tenantId, approvalId, blankKeyPayloads)
        val blankKeyResult = BackgroundJobs.triggerWorkflowApprovals(
          blankKeyDb,
          tenantId,
          WorkflowEngineConfig(
            enabled = true,
            url = s"http://127.0.0.1:$port",
            apiKey = Some("   "),
            overtimeApprovalWorkflowId = Some("wf-valid")
          )
        )
        blankKeyResult.triggeredApprovals shouldBe empty
        blankKeyResult.failedApprovals shouldBe Seq(approvalId)
        hits.get() shouldBe 0
        blankKeyPayloads.mkString(" ") should include("workflow_engine_not_configured")
      } finally server.stop(0)
    }

    "strictly validate JSON objects in safeJsonObjectBody so invalid JSON never hits jsonb" in {
      val invalid1 = BackgroundJobs.safeJsonObjectBody("{not valid json}")
      invalid1 should include("\"raw_truncated\"")
      SnapshotCodec.parseObject(invalid1).isRight shouldBe true

      val invalid2 = BackgroundJobs.safeJsonObjectBody("{} trailing {}")
      invalid2 should include("\"raw_truncated\"")
      SnapshotCodec.parseObject(invalid2).isRight shouldBe true

      val arrayBody = BackgroundJobs.safeJsonObjectBody("[1, 2, 3]")
      arrayBody should include("\"raw_truncated\"")
      SnapshotCodec.parseObject(arrayBody).isRight shouldBe true

      val validBody = """{"execution_id":"exec-1","status":"approved"}"""
      BackgroundJobs.safeJsonObjectBody(validBody) shouldBe validBody
    }

    "refuse large HTTP 302 redirects as redirect_not_allowed before reading the response body" in {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val port = server.getAddress.getPort
      val hugeRedirectBody = "x".repeat(80000).getBytes(StandardCharsets.UTF_8)
      server.createContext(
        "/api/events",
        (exchange: HttpExchange) => {
          exchange.getResponseHeaders.add("Location", s"http://127.0.0.1:$port/leaked")
          exchange.sendResponseHeaders(302, hugeRedirectBody.length.toLong)
          val out = exchange.getResponseBody
          try out.write(hugeRedirectBody)
          catch { case _: java.io.IOException => () }
          finally out.close()
        }
      )
      server.start()
      try {
        val tenantId = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        val recordedErrors = scala.collection.mutable.ArrayBuffer.empty[String]
        val db = fakeOutboxConnection(eventId, recordedErrors)

        val result = BackgroundJobs.publishOutboxEvents(
          db,
          tenantId,
          hubEnabled = true,
          hubUrl = s"http://127.0.0.1:$port",
          apiKey = Some("super-secret-hub-key")
        )
        result.failed shouldBe 1
        recordedErrors.mkString(" ") should include("redirect_not_allowed")
        recordedErrors.mkString(" ") should not include "response_body_too_large"
      } finally server.stop(0)
    }

    "refuse HTTP 302 redirects without forwarding X-API-Key to the redirect target" in {
      val redirectTargetHits = new AtomicInteger(0)
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val port = server.getAddress.getPort
      server.createContext(
        "/api/events",
        (exchange: HttpExchange) => {
          exchange.getResponseHeaders.add("Location", s"http://127.0.0.1:$port/leaked")
          exchange.sendResponseHeaders(302, -1)
          exchange.close()
        }
      )
      server.createContext(
        "/leaked",
        (exchange: HttpExchange) => {
          redirectTargetHits.incrementAndGet()
          exchange.sendResponseHeaders(200, -1)
          exchange.close()
        }
      )
      server.start()
      try {
        val tenantId = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        val recordedErrors = scala.collection.mutable.ArrayBuffer.empty[String]
        val db = fakeOutboxConnection(eventId, recordedErrors)

        val result = BackgroundJobs.publishOutboxEvents(
          db,
          tenantId,
          hubEnabled = true,
          hubUrl = s"http://127.0.0.1:$port",
          apiKey = Some("super-secret-hub-key")
        )

        result.sent shouldBe 0
        result.failed shouldBe 1
        redirectTargetHits.get() shouldBe 0
        recordedErrors.mkString(" ") should include("redirect_not_allowed")
        recordedErrors.mkString(" ") should not include "super-secret-hub-key"
      } finally server.stop(0)
    }

    "reject oversized upstream workflow responses instead of buffering unbounded payloads" in {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val port = server.getAddress.getPort
      val hugeBody =
        ("{\"padding\":\"" + "a".repeat(80000) + "\"}").getBytes(StandardCharsets.UTF_8)
      server.createContext(
        "/api/workflows/wf-oversized/execute",
        (exchange: HttpExchange) => {
          exchange.getResponseHeaders.add("Content-Type", "application/json")
          exchange.sendResponseHeaders(200, hugeBody.length.toLong)
          val out = exchange.getResponseBody
          try out.write(hugeBody)
          finally out.close()
        }
      )
      server.start()
      try {
        val tenantId = UUID.randomUUID()
        val approvalId = UUID.randomUUID()
        val recordedPayloads = scala.collection.mutable.ArrayBuffer.empty[String]
        val db = fakeWorkflowConnection(tenantId, approvalId, recordedPayloads)

        val result = BackgroundJobs.triggerWorkflowApprovals(
          db,
          tenantId,
          WorkflowEngineConfig(
            enabled = true,
            url = s"http://127.0.0.1:$port",
            apiKey = Some("secret-wf-key"),
            overtimeApprovalWorkflowId = Some("wf-oversized")
          )
        )

        result.triggeredApprovals shouldBe empty
        result.failedApprovals shouldBe Seq(approvalId)
        recordedPayloads.mkString(" ") should include("response_body_too_large")
        recordedPayloads.mkString(" ") should not include "secret-wf-key"
      } finally server.stop(0)
    }

    "short-circuit without touching DB or network when Workflow Engine is disabled" in {
      val result = BackgroundJobs.triggerWorkflowApprovals(
        null.asInstanceOf[Connection],
        UUID.randomUUID(),
        WorkflowEngineConfig(
          enabled = false,
          url = "http://127.0.0.1:1",
          apiKey = Some("unused"),
          overtimeApprovalWorkflowId = Some("wf-1")
        )
      )
      result.triggeredApprovals shouldBe empty
      result.failedApprovals shouldBe empty
    }
  }

  "HTTP route guards, sanitization, and fail-closed callbacks" should {
    "reject oversized request payloads with 413 JSON" in {
      val route = path("bounded") {
        post {
          RequestGuards.boundedBody(maxBytes = 16) { body =>
            complete(body)
          }
        }
      }

      Post(
        "/bounded",
        HttpEntity(ContentTypes.`application/json`, "{\"payload\":\"0123456789abcdef0123456789\"}")
      ) ~> route ~> check {
        status shouldBe StatusCodes.PayloadTooLarge
        responseAs[String] should include("REQUEST_BODY_TOO_LARGE")
      }
    }

    "return sanitized 500 JSON from global exception handler without leaking credentials" in {
      val leakedMsg =
        "jdbc:postgresql://" + "admin" + ":" + "topsecret" + "@10.0.0.5:5432/prod failed"
      val route = handleExceptions(RequestGuards.sanitizedExceptionHandler) {
        path("boom") {
          get {
            throw new RuntimeException(leakedMsg)
          }
        }
      }

      Get("/boom") ~> route ~> check {
        status shouldBe StatusCodes.InternalServerError
        val body = responseAs[String]
        body should include("INTERNAL_ERROR")
        body should not include "topsecret"
        body should not include "10.0.0.5"
      }
    }

    "sanitize database health errors and return 503 instead of leaking JDBC messages" in {
      val config = AppConfig.fromMap(baseEnv()).toOption.get
      val failingDb =
        failingConnection("FATAL: password authentication failed for user secret_user")
      val route = HealthRoutes.routes(config, failingDb)

      Get("/health/db") ~> route ~> check {
        status shouldBe StatusCodes.ServiceUnavailable
        val body = responseAs[String]
        body should include("database_unavailable")
        body should not include "secret_user"
        body should not include "password authentication"
      }

      Get("/health/ready") ~> route ~> check {
        status shouldBe StatusCodes.ServiceUnavailable
        val body = responseAs[String]
        body should include("\"status\":\"degraded\"")
        body should not include "secret_user"
      }
    }

    "fail closed on workflow approval callback when WORKFLOW_ENGINE_ENABLED is false" in {
      val config = AppConfig
        .fromMap(baseEnv("WORKFLOW_ENGINE_API_KEY" -> "configured-secret-key"))
        .toOption
        .get
      config.workflowEngine.enabled shouldBe false
      val db = failingConnection("should not query db when workflow engine is disabled")
      val routes = DispatchActionRoutes(config, db, AuthRoutes(config, db)).routes
      val approvalId = UUID.randomUUID()

      Post(
        s"/api/approvals/$approvalId/callback",
        HttpEntity(
          ContentTypes.`application/json`,
          """{"decision":"approved","note":"should fail closed"}"""
        )
      ).withHeaders(
        RawHeader("X-Workflow-Engine-Token", "configured-secret-key")
      ) ~> routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("WORKFLOW_ENGINE_DISABLED")
      }
    }

    "HTML-escape untrusted path segments in loginRequiredPage" in {
      val html = UiRoutes.loginRequiredPage("Plan Detail <script>alert(1)</script>")
      html should include("&lt;script&gt;alert(1)&lt;/script&gt;")
      html should not include "<script>alert(1)</script>"
    }

    "execute blocking tasks on dedicated dispatch-blocking-io daemon threads" in {
      val (threadName, isDaemon) = Await.result(
        BlockingExecutionContext.run {
          (Thread.currentThread().getName, Thread.currentThread().isDaemon)
        },
        2.seconds
      )
      threadName should startWith("dispatch-blocking-io-")
      isDaemon shouldBe true
    }

    "never borrow a pooled DB connection for /metrics, /health, /login, /register, 404s, or oversized POST bodies" in {
      val config = AppConfig.fromMap(baseEnv()).toOption.get
      val checkoutCount = new AtomicInteger(0)
      val countingDs =
        countingDataSource(checkoutCount, failingConnection("pool should not be hit"))
      val routes = AppRoutes.routes(config, countingDs)

      Get("/health") ~> routes ~> check {
        status shouldBe StatusCodes.OK
      }
      Get("/metrics") ~> routes ~> check {
        status shouldBe StatusCodes.OK
        responseAs[String] should include("dispatch_solve_duration_seconds")
      }
      Get("/login") ~> routes ~> check {
        status shouldBe StatusCodes.OK
      }
      Get("/register") ~> routes ~> check {
        status shouldBe StatusCodes.OK
      }
      Get("/") ~> routes ~> check {
        status shouldBe StatusCodes.OK
        responseAs[String] should include("Please log in")
      }
      Get("/favicon.ico") ~> routes ~> check {
        handled shouldBe false
      }
      Get("/does-not-exist-404") ~> routes ~> check {
        handled shouldBe false
      }
      val oversizedBody = "{\"email\":\"" + "a".repeat(70000) + "\"}"
      Post(
        "/api/auth/login",
        HttpEntity(ContentTypes.`application/json`, oversizedBody)
      ) ~> routes ~> check {
        status shouldBe StatusCodes.PayloadTooLarge
        responseAs[String] should include("REQUEST_BODY_TOO_LARGE")
      }

      checkoutCount.get() shouldBe 0
    }
  }

  private def signHmacSha256(value: String, secret: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(
        mac.doFinal(value.getBytes(StandardCharsets.UTF_8))
      )
  }

  private def countingDataSource(
      checkouts: AtomicInteger,
      delegate: Connection
  ): DataSource =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[DataSource]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "getConnection" =>
                checkouts.incrementAndGet()
                delegate
              case _ => null
            }
        }
      )
      .asInstanceOf[DataSource]

  private def failingConnection(message: String): Connection =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "prepareStatement" =>
                Proxy.newProxyInstance(
                  getClass.getClassLoader,
                  Array(classOf[PreparedStatement]),
                  new InvocationHandler {
                    override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
                      m.getName match {
                        case "close" => null
                        case _       => throw new SQLException(message)
                      }
                  }
                )
              case "close" => null
              case _       => throw new SQLException(message)
            }
        }
      )
      .asInstanceOf[Connection]

  private def fakeOutboxConnection(
      eventId: UUID,
      recordedErrors: scala.collection.mutable.ArrayBuffer[String]
  ): Connection =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "prepareStatement" =>
                val sql = args(0).asInstanceOf[String]
                if (sql.toLowerCase.startsWith("select")) fakeOutboxSelectStmt(eventId)
                else fakeRecordingUpdateStmt(recordedErrors)
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[Connection]

  private def fakeOutboxSelectStmt(eventId: UUID): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          private var emitted = false
          override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
            m.getName match {
              case "executeQuery" =>
                Proxy.newProxyInstance(
                  getClass.getClassLoader,
                  Array(classOf[ResultSet]),
                  new InvocationHandler {
                    override def invoke(rp: Any, rm: Method, ra: Array[AnyRef]): AnyRef =
                      rm.getName match {
                        case "next" =>
                          val result = !emitted
                          emitted = true
                          java.lang.Boolean.valueOf(result)
                        case "getObject" => eventId
                        case "getString" =>
                          ra(0).asInstanceOf[String] match {
                            case "event_type" => "dispatch.plan_ready"
                            case "event_id"   => "evt-1"
                            case "payload"    => "{\"ok\":true}"
                            case _            => ""
                          }
                        case _ => null
                      }
                  }
                )
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[PreparedStatement]

  private def fakeWorkflowConnection(
      tenantId: UUID,
      approvalId: UUID,
      recordedPayloads: scala.collection.mutable.ArrayBuffer[String]
  ): Connection =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "prepareStatement" =>
                val sql = args(0).asInstanceOf[String]
                if (sql.toLowerCase.startsWith("select"))
                  fakeWorkflowSelectStmt(tenantId, approvalId)
                else fakeRecordingUpdateStmt(recordedPayloads)
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[Connection]

  private def fakeWorkflowSelectStmt(tenantId: UUID, approvalId: UUID): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          private var emitted = false
          private val assignmentId = UUID.randomUUID()
          private val planId = UUID.randomUUID()
          override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
            m.getName match {
              case "executeQuery" =>
                Proxy.newProxyInstance(
                  getClass.getClassLoader,
                  Array(classOf[ResultSet]),
                  new InvocationHandler {
                    override def invoke(rp: Any, rm: Method, ra: Array[AnyRef]): AnyRef =
                      rm.getName match {
                        case "next" =>
                          val result = !emitted
                          emitted = true
                          java.lang.Boolean.valueOf(result)
                        case "getObject" =>
                          ra(0).asInstanceOf[String] match {
                            case "id"               => approvalId
                            case "tenant_id"        => tenantId
                            case "assignment_id"    => assignmentId
                            case "dispatch_plan_id" => planId
                            case _                  => approvalId
                          }
                        case "getString" =>
                          ra(0).asInstanceOf[String] match {
                            case "reason"           => "overtime"
                            case "request_payload"  => "{}"
                            case "job_external_ref" => "JOB-1"
                            case "technician_name"  => "Tech One"
                            case _                  => ""
                          }
                        case _ => null
                      }
                  }
                )
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[PreparedStatement]

  private def fakeRecordingUpdateStmt(
      recorded: scala.collection.mutable.ArrayBuffer[String]
  ): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
            m.getName match {
              case "setObject" =>
                if (a.length >= 2 && a(1) != null) recorded += a(1).toString
                null
              case "setString" =>
                if (a.length >= 2 && a(1) != null) recorded += a(1).toString
                null
              case "executeUpdate" => java.lang.Integer.valueOf(1)
              case "close"         => null
              case _               => null
            }
        }
      )
      .asInstanceOf[PreparedStatement]
}
