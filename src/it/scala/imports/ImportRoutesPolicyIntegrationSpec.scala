package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.wordspec.AnyWordSpec

import java.util.UUID

class ImportRoutesPolicyIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with ImportRoutesIntegrationSupport {
  "CSV import authorization" should {
    "enforce the policy matrix for import mutations before service logic" in withRoutes { routes =>
      val suffix = UUID.randomUUID().toString.take(8)
      val dispatcherToken = insertUserAndJwt("dispatcher")
      val supervisorToken = insertUserAndJwt("supervisor")
      val auditorToken = insertUserAndJwt("auditor")

      postCsv(
        routes,
        "/api/imports/skills",
        s"code,name\npolicy_electrical_$suffix,Policy Electrical $suffix\n"
      ) { _ => status shouldBe StatusCodes.Created }

      postCsvWithBearer(
        routes,
        "/api/imports/jobs",
        s"external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-POLICY-$suffix,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,policy_electrical_$suffix\n",
        dispatcherToken
      ) { body =>
        status shouldBe StatusCodes.Created
        body should include("\"kind\":\"jobs\"")
      }

      postCsvWithBearer(
        routes,
        "/api/imports/technicians",
        s"external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-POLICY-$suffix,Policy Technician,51.500000,-0.120000,480,true,active\n",
        dispatcherToken
      ) { body =>
        status shouldBe StatusCodes.Forbidden
        body should include("FORBIDDEN_IMPORT")
      }

      postCsvWithBearer(
        routes,
        "/api/imports/jobs",
        s"external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-SUPERVISOR-$suffix,repair,high,ready,51.520000,-0.120000,45,2026-05-25T11:00:00Z,policy_electrical_$suffix\n",
        supervisorToken
      ) { body =>
        status shouldBe StatusCodes.Forbidden
        body should include("FORBIDDEN_IMPORT")
      }

      postCsvWithBearer(
        routes,
        "/api/imports/jobs",
        s"external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-AUDITOR-$suffix,repair,high,ready,51.530000,-0.130000,45,2026-05-25T12:00:00Z,policy_electrical_$suffix\n",
        auditorToken
      ) { body =>
        status shouldBe StatusCodes.Forbidden
        body should include("FORBIDDEN_IMPORT")
      }
    }

    "reject unauthenticated imports and role-disallowed skills import" in withRoutes { routes =>
      Post(
        "/api/imports/technicians",
        HttpEntity(ContentTypes.`text/csv(UTF-8)`, "external_ref,name\nTECH-X,X\n")
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Unauthorized
        responseAs[String] should include("TENANT_CREDENTIALS_REQUIRED")
      }

      val dispatcherToken = insertUserAndJwt("dispatcher")
      Post(
        "/api/imports/skills",
        HttpEntity(ContentTypes.`text/csv(UTF-8)`, "code,name\nsolar,Solar\n")
      ).withHeaders(
        akka.http.scaladsl.model.headers.Authorization(
          akka.http.scaladsl.model.headers.OAuth2BearerToken(dispatcherToken)
        )
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("FORBIDDEN_IMPORT")
      }
    }
  }
}
