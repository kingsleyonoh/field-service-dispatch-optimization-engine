package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.wordspec.AnyWordSpec

class ImportRoutesValidationIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with ImportRoutesIntegrationSupport {
  "CSV import validation" should {
    "store row-level errors without importing bad rows or cross-tenant skill mappings" in withRoutes {
      routes =>
        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-BAD,emergency_callout,emergency,ready,91.0,-0.10,0,not-a-time,electrical|unknown_skill\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("\"error_count\":1")
          body should include("line 2")
          body should include("lat must be between -90 and 90")
          body should include("duration_minutes must be positive")
          body should include("sla_due_at must be ISO-8601 instant")
          body should include("unknown skill unknown_skill")
          body should include("emergency_callout requires emergency_response")
        }
        countRowsByRef("jobs", "JOB-BAD") shouldBe 0

        postCsv(routes, "/api/imports/skills", "code,name\nelectrical,Electrical\n") { _ =>
          status shouldBe StatusCodes.Created
        }
        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-INSTALL-MISSING-CREW,install,high,ready,51.510000,-0.110000,90,2026-05-25T10:00:00Z,electrical\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("install requires two_person")
        }
        countRowsByRef("jobs", "JOB-INSTALL-MISSING-CREW") shouldBe 0

        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-DRAFT-UNKNOWN-SKILL,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical|solar_roof\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("\"success_count\":1")
          body should include("\"error_count\":1")
          body should include("line 2: unknown skill solar_roof; job persisted as draft")
        }
        countRowsByRef("jobs", "JOB-DRAFT-UNKNOWN-SKILL") shouldBe 1
        jobStringField("JOB-DRAFT-UNKNOWN-SKILL", "status") shouldBe "draft"
        jobStringField("JOB-DRAFT-UNKNOWN-SKILL", "deferred_reason") should include(
          "unknown skill solar_roof"
        )

        postCsv(
          routes,
          "/api/imports/technician_skills",
          "technician_external_ref,skill_code,level\nTECH-OTHER,electrical,expert\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("unknown technician TECH-OTHER")
        }

        postCsv(
          routes,
          "/api/imports/travel_matrix",
          "origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-1,,0,-1.0,bad_source,not-a-time\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("missing destination_key")
          body should include("travel_minutes must be positive")
          body should include("distance_km must be non-negative")
          body should include("source has invalid value bad_source")
          body should include("observed_at must be ISO-8601 instant")
        }
    }

    "reports duplicate references within a file without writing duplicate rows" in withRoutes {
      routes =>
        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-DUP,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical\nJOB-DUP,repair,high,ready,51.520000,-0.120000,45,2026-05-25T11:00:00Z,electrical\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("line 3: duplicate external_ref JOB-DUP in import file")
        }
        countRowsByRef("jobs", "JOB-DUP") shouldBe 1
    }

    "reject import bodies and CSV files above configured safety limits" in withRoutes { _ =>
      val rowLimitedRoutes =
        ImportRoutes(configWithImportLimits(maxRows = 1, maxBodyBytes = 4096), connection.get)
      postCsv(
        rowLimitedRoutes,
        "/api/imports/skills",
        "code,name\nlimit_one,Limit One\nlimit_two,Limit Two\n"
      ) { body =>
        status shouldBe StatusCodes.ContentTooLarge
        body should include("IMPORT_TOO_MANY_ROWS")
        body should include("maximum import rows is 1")
      }
      countRowsByCode("skills", "limit_two") shouldBe 0

      val bodyLimitedRoutes =
        ImportRoutes(configWithImportLimits(maxRows = 50, maxBodyBytes = 32), connection.get)
      Post(
        "/api/imports/skills",
        HttpEntity(ContentTypes.`text/csv(UTF-8)`, "code,name\noversized,Oversized Body\n")
      ).withHeaders(authHeader.get) ~> bodyLimitedRoutes.routes ~> check {
        status shouldBe StatusCodes.ContentTooLarge
      }
      countRowsByCode("skills", "oversized") shouldBe 0
    }
  }
}
