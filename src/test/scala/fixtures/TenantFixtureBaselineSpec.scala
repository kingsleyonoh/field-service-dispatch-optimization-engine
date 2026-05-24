package fixtures

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class TenantFixtureBaselineSpec extends AnyWordSpec with Matchers {
  private val tenantFixture = Path.of("tests/fixtures/tenants.json")
  private val importFixtures = Seq(
    Path.of("tests/fixtures/imports/skills.csv"),
    Path.of("tests/fixtures/imports/technicians.csv"),
    Path.of("tests/fixtures/imports/jobs.csv"),
    Path.of("tests/fixtures/imports/travel_matrix.csv")
  )

  "Tenant fixture baseline" should {
    "define two tenants with distinct identity, contact, color, and timezone values" in {
      val json = Files.readString(tenantFixture, StandardCharsets.UTF_8)

      json.should(include("tenant_acme"))
      json.should(include("tenant_globex"))
      json.should(include("Acme Field Ops Ltd"))
      json.should(include("Globex Sørvis AS"))
      json.should(include("Europe/London"))
      json.should(include("Europe/Oslo"))
      json.should(include("#0f766e"))
      json.should(include("#1d4ed8"))
      json.should(include("ops@acme-dispatch.example"))
      json.should(include("vakt@globex.example"))
    }

    "keep tenant identities isolated across import fixture rows" in {
      importFixtures.foreach { path =>
        val csv = Files.readString(path, StandardCharsets.UTF_8)
        withClue(path.toString) {
          csv.lines().toArray.toSeq.head.toString.split(',').head.shouldBe("tenant_slug")
          csv.should(include("tenant_acme"))
          csv.should(include("tenant_globex"))
        }
      }
    }

    "include an intentionally invalid cross-tenant import fixture for future fail-closed tests" in {
      val csv = Files.readString(
        Path.of("tests/fixtures/imports/cross_tenant_jobs.csv"),
        StandardCharsets.UTF_8
      )

      csv.lines().toArray.toSeq.head.toString.should(include("referenced_tenant_slug"))
      csv.should(include("tenant_acme,tenant_globex"))
    }
  }
}
