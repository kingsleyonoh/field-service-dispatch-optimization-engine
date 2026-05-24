package imports

import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.wordspec.AnyWordSpec

class ImportRoutesIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with ImportRoutesIntegrationSupport {
  "CSV import routes" should {
    "import technicians, skills, technician skill mappings, jobs, and travel matrices through tenant-scoped endpoints" in withRoutes {
      routes =>
        postCsv(
          routes,
          "/api/imports/skills",
          "code,name\nelectrical,Electrical\nhvac,HVAC\nemergency_response,Emergency Response\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"skills\"")
          body should include("\"success_count\":3")
        }

        postCsv(
          routes,
          "/api/imports/technicians",
          "external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-1,Aisha Khan,51.500000,-0.120000,480,true,active\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"technicians\"")
          body should include("\"success_count\":1")
        }

        postCsv(
          routes,
          "/api/imports/technician_skills",
          "technician_external_ref,skill_code,level\nTECH-1,electrical,expert\nTECH-1,hvac,certified\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"technician_skills\"")
          body should include("\"success_count\":2")
        }

        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-1,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical|hvac\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"jobs\"")
          body should include("\"success_count\":1")
        }

        countRows("skills") shouldBe 3
        countRows("technicians") shouldBe 1
        countRows("technician_skills") shouldBe 2
        postCsv(
          routes,
          "/api/imports/travel_matrix",
          "origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-1,JOB-1,22,7.50,csv,2026-05-24T09:00:00Z\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"travel_matrix\"")
          body should include("\"success_count\":1")
        }

        countRows("skills") shouldBe 3
        countRows("technicians") shouldBe 1
        countRows("technician_skills") shouldBe 2
        countRows("jobs") shouldBe 1
        countRows("travel_matrix_entries") shouldBe 1
        otherTenantRowCount("jobs") shouldBe 0
        otherTenantRowCount("travel_matrix_entries") shouldBe 0
    }

    "return tenant-scoped import status reports by id" in withRoutes { routes =>
      val batchId = postCsvReturningBatchId(
        routes,
        "/api/imports/travel_matrix",
        "origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-STATUS,JOB-STATUS,18,4.25,csv,2026-05-24T09:00:00Z\n"
      ) { body =>
        status shouldBe StatusCodes.Created
        body should include("\"kind\":\"travel_matrix\"")
      }

      Get(s"/api/imports/$batchId").withHeaders(authHeader.get) ~> routes.routes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include(s"\"batch_id\":\"$batchId\"")
        body should include("\"kind\":\"travel_matrix\"")
        body should include("\"status\":\"completed\"")
        body should include("\"row_count\":1")
      }

      val otherTenantToken = insertUserAndJwtForTenant(otherTenantId.get, "dispatcher")
      Get(s"/api/imports/$batchId").withHeaders(
        akka.http.scaladsl.model.headers.Authorization(
          akka.http.scaladsl.model.headers.OAuth2BearerToken(otherTenantToken)
        )
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.NotFound
        responseAs[String] should include("IMPORT_NOT_FOUND")
      }
    }
  }
}
