package foundation

import api.ErrorResponses
import app.AppConfig
import auth.{TenantContext, TenantIdentity, TenantPrincipal, TenantRole}
import db.Pool
import json.{JsonValue, SnapshotCodec}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import time.TenantClock

import java.time.{Clock, Instant, ZoneId}

class FoundationHelpersSpec extends AnyWordSpec with Matchers {
  "TenantContext" should {
    "expose complete tenant identity snapshots without leaking another tenant" in {
      val acme = TenantContext(
        tenantId = "tenant-acme",
        principal = TenantPrincipal("user-1", TenantRole.Dispatcher),
        identity = TenantIdentity(
          legalName = "Acme Field Ops Ltd",
          fullLegalName = "Acme Field Operations Limited",
          displayName = "Acme Dispatch",
          address = Map("line1" -> "10 King Street", "country" -> "GB"),
          registration = Map("license" -> "UK-FS-100"),
          contact = Map("email" -> "ops@acme-dispatch.example", "phone" -> "+44 20 0000 1000"),
          wordmark = Some("/brand/acme.svg"),
          brandColor = Some("#0f766e"),
          timezone = ZoneId.of("Europe/London")
        )
      )
      val globex = TenantContext(
        tenantId = "tenant-globex",
        principal = TenantPrincipal("user-2", TenantRole.Admin),
        identity = TenantIdentity(
          legalName = "Globex Sørvis AS",
          fullLegalName = "Globex Field Sørvis Aksjeselskap",
          displayName = "Globex Nordic Dispatch",
          address = Map("line1" -> "Fjordgata 42", "country" -> "NO"),
          registration = Map("license" -> "NO-FS-ø-42"),
          contact = Map("email" -> "vakt@globex.example", "phone" -> "+47 22 00 00 42"),
          wordmark = Some("/brand/globex.svg"),
          brandColor = Some("#1d4ed8"),
          timezone = ZoneId.of("Europe/Oslo")
        )
      )

      acme.tenantSnapshot.fields("legal_name").shouldBe(JsonValue.JsString("Acme Field Ops Ltd"))
      acme.tenantSnapshot.render.should(include("Europe/London"))
      acme.tenantSnapshot.render.should(not(include("Globex Sørvis AS")))
      globex.tenantSnapshot.render.should(include("Globex Sørvis AS"))
      globex.tenantSnapshot.render.should(not(include("Acme Field Ops Ltd")))
    }

    "reject unsupported role values instead of granting access" in {
      TenantRole.fromString("dispatcher").shouldBe(Some(TenantRole.Dispatcher))
      TenantRole.fromString("owner").shouldBe(None)
    }
  }

  "TenantClock" should {
    "return tenant-local instants from the shared clock source" in {
      val fixed = Clock.fixed(Instant.parse("2026-01-15T12:00:00Z"), ZoneId.of("UTC"))
      val context = TenantContext.system(
        "tenant-time",
        TenantIdentity.minimal(
          legalName = "Time Tenant Ltd",
          displayName = "Time Tenant",
          timezone = ZoneId.of("America/New_York")
        )
      )

      val clock = TenantClock(fixed)

      clock.now(context).toLocalTime.toString.shouldBe("07:00")
      clock.zoneFor(context).shouldBe(ZoneId.of("America/New_York"))
    }
  }

  "SnapshotCodec" should {
    "render deterministic JSON with escaped tenant identity values" in {
      val rendered = SnapshotCodec.render(
        JsonValue.obj(
          "tenant_id" -> JsonValue.JsString("tenant-acme"),
          "display_name" -> JsonValue.JsString("Acme \"Dispatch\""),
          "skills" -> JsonValue.arr(JsonValue.JsString("hvac"), JsonValue.JsString("electrical"))
        )
      )

      rendered.shouldBe(
        "{\"display_name\":\"Acme \\\"Dispatch\\\"\",\"skills\":[\"hvac\",\"electrical\"],\"tenant_id\":\"tenant-acme\"}"
      )
    }

    "reject non-object snapshot roots so arrays cannot masquerade as plan snapshots" in {
      SnapshotCodec
        .requireObject(JsonValue.arr(JsonValue.JsString("not-a-snapshot")))
        .left
        .toOption
        .get
        .should(include("snapshot root must be a JSON object"))
    }
  }

  "ErrorResponses" should {
    "return a consistent JSON error response" in {
      val response =
        ErrorResponses.json("TENANT_REQUIRED", "Tenant context is required", status = 403)

      response.status.intValue().shouldBe(403)
      response.entity.contentType.mediaType.value.shouldBe("application/json")
      response.entity.toString.should(include("HttpEntity.Strict"))
    }

    "reject invalid status codes before emitting misleading responses" in {
      an[IllegalArgumentException].shouldBe(thrownBy {
        ErrorResponses.json("BAD", "bad", status = 99)
      })
    }
  }

  "Pool" should {
    "create a Hikari config from AppConfig without opening connections during construction" in {
      val appConfig = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> "test-jwt-secret",
            "API_KEY_PEPPER" -> "test-api-pepper",
            "DATABASE_URL" -> "jdbc:postgresql://localhost:5432/field_dispatch?user=field_dispatch&password=field_dispatch",
            "REDIS_URL" -> "redis://localhost:6379"
          )
        )
        .toOption
        .get

      val hikari = Pool.hikariConfig(appConfig, poolName = "foundation-spec")

      hikari.getJdbcUrl.shouldBe(appConfig.databaseUrl)
      hikari.getPoolName.shouldBe("foundation-spec")
      hikari.getMaximumPoolSize.shouldBe(10)
    }

    "reject non-JDBC database URLs so production does not silently create a broken pool" in {
      val invalidConfig = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> "test-jwt-secret",
            "API_KEY_PEPPER" -> "test-api-pepper",
            "DATABASE_URL" -> "not-a-jdbc-postgres-url",
            "REDIS_URL" -> "redis://localhost:6379"
          )
        )
        .toOption
        .get

      Pool
        .validated(invalidConfig)
        .left
        .toOption
        .get
        .should(include("DATABASE_URL must be a JDBC URL"))
    }
  }
}
