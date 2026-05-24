package app

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class AppConfigSpec extends AnyWordSpec with Matchers {
  "AppConfig" should {
    "load standalone defaults for disabled optional integrations" in {
      val configEither = AppConfig.fromMap(
        Map(
          "APP_ENV" -> "test",
          "APP_BASE_URL" -> "http://localhost:8080",
          "PORT" -> "8080",
          "SELF_REGISTRATION_ENABLED" -> "true",
          "JWT_SECRET" -> "test-jwt-secret",
          "API_KEY_PEPPER" -> "test-api-pepper",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379"
        )
      )

      configEither.isRight.shouldBe(true)
      val config = configEither.toOption.get
      config.port.shouldBe(8080)
      config.notificationHub.enabled.shouldBe(false)
      config.workflowEngine.enabled.shouldBe(false)
      config.solver.timeoutSeconds.shouldBe(90)
      config.imports.maxRows.shouldBe(50000)
      config.imports.maxBodyBytes.shouldBe(5242880)
      config.jwtTtlSeconds.shouldBe(3600)
    }

    "load configured JWT expiry" in {
      val config = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> "test-jwt-secret",
            "API_KEY_PEPPER" -> "test-api-pepper",
            "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
            "REDIS_URL" -> "redis://localhost:6379",
            "JWT_TTL_SECONDS" -> "900"
          )
        )
        .toOption
        .get

      config.jwtTtlSeconds.shouldBe(900)
    }

    "reject non-positive JWT expiry" in {
      val invalid = AppConfig.fromMap(
        Map(
          "APP_ENV" -> "test",
          "JWT_SECRET" -> "test-jwt-secret",
          "API_KEY_PEPPER" -> "test-api-pepper",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379",
          "JWT_TTL_SECONDS" -> "0"
        )
      )

      invalid.left.toOption.get.should(include("JWT_TTL_SECONDS must be positive"))
    }

    "load configured import safety limits" in {
      val config = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> "test-jwt-secret",
            "API_KEY_PEPPER" -> "test-api-pepper",
            "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
            "REDIS_URL" -> "redis://localhost:6379",
            "MAX_IMPORT_ROWS" -> "25",
            "MAX_IMPORT_BODY_BYTES" -> "4096"
          )
        )
        .toOption
        .get

      config.imports.maxRows.shouldBe(25)
      config.imports.maxBodyBytes.shouldBe(4096)
    }

    "reject invalid port values before server startup" in {
      val invalid = AppConfig.fromMap(
        Map(
          "PORT" -> "not-a-port",
          "JWT_SECRET" -> "test-jwt-secret",
          "API_KEY_PEPPER" -> "test-api-pepper",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379"
        )
      )

      invalid.left.toOption.get.contains("PORT").shouldBe(true)
    }

    "load .env.example for the documented sbt run path while allowing process overrides" in {
      val workingDirectory = Files.createTempDirectory("field-dispatch-config")
      Files.writeString(
        workingDirectory.resolve(".env.example"),
        """
          |# local development defaults
          |APP_ENV=development
          |APP_BASE_URL=http://localhost:8080
          |PORT=8080
          |SELF_REGISTRATION_ENABLED=true
          |JWT_SECRET=change-me
          |API_KEY_PEPPER=change-me
          |DATABASE_URL=jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch
          |REDIS_URL=redis://localhost:6379
          |NOTIFICATION_HUB_ENABLED=false
          |WORKFLOW_ENGINE_ENABLED=false
          |""".stripMargin,
        StandardCharsets.UTF_8
      )

      val configEither = AppConfig.fromEnvironment(
        Map("PORT" -> "18080", "JWT_SECRET" -> "runtime-secret"),
        workingDirectory
      )

      configEither.isRight.shouldBe(true)
      val config = configEither.toOption.get
      config.port.shouldBe(18080)
      config.jwtSecret.shouldBe("runtime-secret")
      config.databaseUrl.shouldBe(
        "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch"
      )
    }

    "reject malformed dotenv entries before server startup" in {
      val workingDirectory = Files.createTempDirectory("field-dispatch-bad-config")
      Files.writeString(
        workingDirectory.resolve(".env.example"),
        "JWT_SECRET\nAPI_KEY_PEPPER=change-me\nDATABASE_URL=jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch\nREDIS_URL=redis://localhost:6379\n",
        StandardCharsets.UTF_8
      )

      val invalid = AppConfig.fromEnvironment(Map.empty, workingDirectory)

      invalid.left.toOption.get.should(include(".env.example:1"))
    }

    "reject placeholder secrets outside local development and test" in {
      val invalid = AppConfig.fromMap(
        Map(
          "APP_ENV" -> "production",
          "JWT_SECRET" -> "change-me",
          "API_KEY_PEPPER" -> "change-me",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379"
        )
      )

      invalid.left.toOption.get.should(include("JWT_SECRET must be set to a non-placeholder value"))
    }

    "reject weak production JWT and API key secrets" in {
      val invalid = AppConfig.fromMap(
        Map(
          "APP_ENV" -> "production",
          "JWT_SECRET" -> "short-production-secret",
          "API_KEY_PEPPER" -> "another-short-secret",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379"
        )
      )

      invalid.left.toOption.get.should(include("JWT_SECRET must be at least 32 characters"))
    }

    "require API credentials when optional integrations are enabled outside local environments" in {
      val invalid = AppConfig.fromMap(
        Map(
          "APP_ENV" -> "production",
          "JWT_SECRET" -> "prod-jwt-secret-with-at-least-32-chars",
          "API_KEY_PEPPER" -> "prod-api-pepper-with-at-least-32-chars",
          "DATABASE_URL" -> "jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch",
          "REDIS_URL" -> "redis://localhost:6379",
          "NOTIFICATION_HUB_ENABLED" -> "true",
          "WORKFLOW_ENGINE_ENABLED" -> "true"
        )
      )

      invalid.left.toOption.get.should(include("NOTIFICATION_HUB_API_KEY is required"))
    }

    "keep the committed database URL aligned with the Docker Compose Postgres credentials" in {
      val example = Files.readString(java.nio.file.Path.of(".env.example"), StandardCharsets.UTF_8)

      example.should(
        include(
          "DATABASE_URL=jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch"
        )
      )
    }
  }
}
