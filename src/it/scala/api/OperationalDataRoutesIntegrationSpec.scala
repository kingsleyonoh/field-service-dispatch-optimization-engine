package api

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppRoutes
import org.scalatest.wordspec.AnyWordSpec
import plans.{PlanRoutes, PlanRoutesIntegrationSupport}

import java.util.UUID

class OperationalDataRoutesIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {

  "Operational data routes" should {
    "list and patch tenant-scoped jobs and technicians for the operational UI" in withRoutes { _ =>
      seedDispatchDataset("2026-06-06")
      PlanRoutesIntegrationSupport.insertJob(
        connection.get,
        otherTenantId.get,
        "OTHER-JOB",
        "repair",
        "normal",
        Set.empty,
        30,
        "2026-06-06T12:00:00Z"
      )
      val routes = appRoutes
      val dispatcherToken = insertUserAndJwt("dispatcher")
      val adminToken = insertUserAndJwt("admin")
      val jobId = idFor("jobs", "JOB-HVAC-2026-06-06")
      val techId = idFor("technicians", "TECH-HVAC")

      Get("/api/jobs").withHeaders(authHeader.get) ~> routes ~> check {
        val body = responseAs[String]
        status shouldBe StatusCodes.OK
        body should include("JOB-HVAC-2026-06-06")
        body should not include "OTHER-JOB"
      }

      Patch(
        s"/api/jobs/$jobId",
        HttpEntity(
          ContentTypes.`application/json`,
          """{"status":"scheduled","duration_minutes":75,"deferred_reason":"Crew confirmed"}"""
        )
      ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes ~> check {
        val body = responseAs[String]
        status shouldBe StatusCodes.OK
        body should include("\"status\":\"scheduled\"")
        body should include("Crew confirmed")
      }

      Get("/api/technicians").withHeaders(authHeader.get) ~> routes ~> check {
        val body = responseAs[String]
        status shouldBe StatusCodes.OK
        body should include("TECH-HVAC")
        body should include("Aisha HVAC")
      }

      val _ =
        Patch(
          s"/api/technicians/$techId",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"status":"inactive","max_daily_minutes":420,"overtime_allowed":true}"""
          )
        ).withHeaders(Authorization(OAuth2BearerToken(adminToken))) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"status\":\"inactive\"")
          body should include("\"max_daily_minutes\":420")
        }
    }

    "records plan accept audit entries visible through /api/audit when a user accepts from the UI" in withRoutes {
      planRoutes =>
        seedDispatchDataset("2026-06-07")
        val planId = solvePlan(planRoutes, "2026-06-07")
        val dispatcherToken = insertUserAndJwt("dispatcher")

        Post(s"/api/plans/$planId/accept", HttpEntity(ContentTypes.`application/json`, "{}"))
          .withHeaders(
            Authorization(OAuth2BearerToken(dispatcherToken))
          ) ~> planRoutes.routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("\"status\":\"accepted\"")
        }

        val _ =
          Get("/api/audit").withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~>
            planRoutes.routes ~> check {
              val body = responseAs[String]
              status shouldBe StatusCodes.OK
              body should include("plan_decision_accepted")
              body should include(planId.toString)
              body should include("previous_state")
              body should include("new_state")
            }
    }

    "enforces dispatcher supervisor and auditor permissions for operational mutations" in withRoutes {
      _ =>
        seedDispatchDataset("2026-06-11")
        val routes = appRoutes
        val supervisorToken = insertUserAndJwt("supervisor")
        val dispatcherToken = insertUserAndJwt("dispatcher")
        val auditorToken = insertUserAndJwt("auditor")
        val jobId = idFor("jobs", "JOB-HVAC-2026-06-11")
        val techId = idFor("technicians", "TECH-HVAC")

        Get("/api/settings/objective").withHeaders(
          Authorization(OAuth2BearerToken(supervisorToken))
        ) ~>
          routes ~> check {
            status shouldBe StatusCodes.OK
            responseAs[String] should include("weights")
          }
        Patch(
          "/api/settings/objective",
          HttpEntity(ContentTypes.`application/json`, "{\"travel_minutes\":\"2.0\"}")
        )
          .withHeaders(Authorization(OAuth2BearerToken(supervisorToken))) ~> routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_OPERATIONAL_DATA")
        }

        Patch(
          s"/api/jobs/$jobId",
          HttpEntity(ContentTypes.`application/json`, "{\"duration_minutes\":70}")
        )
          .withHeaders(Authorization(OAuth2BearerToken(supervisorToken))) ~> routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_OPERATIONAL_DATA")
        }
        Patch(
          s"/api/jobs/$jobId",
          HttpEntity(ContentTypes.`application/json`, "{\"duration_minutes\":70}")
        )
          .withHeaders(Authorization(OAuth2BearerToken(auditorToken))) ~> routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_OPERATIONAL_DATA")
        }
        Patch(
          s"/api/jobs/$jobId",
          HttpEntity(ContentTypes.`application/json`, "{\"duration_minutes\":70}")
        )
          .withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("\"duration_minutes\":70")
        }

        Patch(
          s"/api/technicians/$techId",
          HttpEntity(ContentTypes.`application/json`, "{\"status\":\"inactive\"}")
        )
          .withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_OPERATIONAL_DATA")
        }
        val _ =
          Get("/api/settings/objective").withHeaders(
            Authorization(OAuth2BearerToken(auditorToken))
          ) ~>
            routes ~> check {
              status shouldBe StatusCodes.Forbidden
              responseAs[String] should include("FORBIDDEN_OPERATIONAL_DATA")
            }
    }

    "exports replay reports as tenant-scoped downloadable JSON" in withRoutes { _ =>
      seedDispatchDataset("2026-06-08")
      val routes = appRoutes
      var replayId = ""

      Post(
        "/api/replays",
        HttpEntity(
          ContentTypes.`application/json`,
          solvePayload("2026-06-08T08:00:00Z", "2026-06-08T18:00:00Z")
        )
      ).withHeaders(authHeader.get) ~> routes ~> check {
        status shouldBe StatusCodes.Created
        replayId = "\"replay_id\":\"([0-9a-f-]+)\"".r
          .findFirstMatchIn(responseAs[String])
          .get
          .group(1)
      }

      val _ =
        Get(s"/api/replays/$replayId/export").withHeaders(authHeader.get) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          header("Content-Disposition").map(_.value()) should contain(
            s"attachment; filename=\"replay-$replayId.json\""
          )
          body should include(replayId)
          body should include("metrics")
          body should include("report")
        }
    }
  }

  private def appRoutes = AppRoutes.routes(
    PlanRoutesIntegrationSupport.planConfig(container.get.getJdbcUrl),
    connection.get
  )

  private def solvePlan(routes: PlanRoutes, date: String): UUID = {
    var planId: UUID = null
    Post(
      "/api/plans",
      HttpEntity(
        ContentTypes.`application/json`,
        solvePayload(s"${date}T08:00:00Z", s"${date}T18:00:00Z")
      )
    ).withHeaders(authHeader.get) ~> routes.routes ~> check {
      status shouldBe StatusCodes.Created
      planId = UUID.fromString(
        "\"plan_id\":\"([0-9a-f-]+)\"".r.findFirstMatchIn(responseAs[String]).get.group(1)
      )
    }
    planId
  }

  private def idFor(table: String, externalRef: String): UUID = {
    val statement = connection.get.prepareStatement(
      s"select id from $table where tenant_id = ? and external_ref = ?"
    )
    try {
      statement.setObject(1, tenantId.get)
      statement.setString(2, externalRef)
      val rows = statement.executeQuery()
      rows.next() shouldBe true
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }
}
