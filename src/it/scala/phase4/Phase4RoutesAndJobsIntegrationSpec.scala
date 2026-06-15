package phase4

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppRoutes
import jobs.BackgroundJobs
import org.scalatest.wordspec.AnyWordSpec
import plans.{PlanRoutes, PlanRoutesIntegrationSupport}

import java.time.Instant
import java.util.UUID

class Phase4RoutesAndJobsIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {

  "Phase 4 routes and jobs" should {
    "run replay through API, persist the shared snapshot report, and keep it tenant scoped" in withRoutes {
      _ =>
        seedDispatchDataset("2026-06-05")
        val route =
          AppRoutes.routes(PlanRoutesIntegrationSupport.planConfig("jdbc:unused"), connection.get)
        var replayId = ""

        Post(
          "/api/replays",
          HttpEntity(
            ContentTypes.`application/json`,
            solvePayload("2026-06-05T08:00:00Z", "2026-06-05T18:00:00Z")
          )
        ).withHeaders(authHeader.get) ~> route ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed\"")
          body should include("greedy_baseline")
          body should include("optimizer")
          body should include("input_snapshot_hash")
          replayId = "\"replay_id\":\"([0-9a-f-]+)\"".r.findFirstMatchIn(body).map(_.group(1)).get
        }

        Get(s"/api/replays/$replayId").withHeaders(authHeader.get) ~> route ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("travel_minutes_delta")
        }

        val auditorToken = insertUserAndJwt("auditor")
        val _ =
          Post("/api/replays", HttpEntity(ContentTypes.`application/json`, solvePayload()))
            .withHeaders(Authorization(OAuth2BearerToken(auditorToken))) ~> route ~> check {
            status shouldBe StatusCodes.Forbidden
            responseAs[String] should include("FORBIDDEN_REPLAY_RUN")
          }
    }

    "publish outbox retries without blocking accepted plans and dead-letter repeated auth failures" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-06")
        val planId = solvePlan(routes, "2026-06-06")
        PlanRoutesIntegrationSupport.execute(
          connection.get,
          "update outbox_events set attempts = 3, last_error = '401 unauthorized' where tenant_id = ?",
          tenantId.get
        )

        val result =
          BackgroundJobs.publishOutboxEvents(connection.get, tenantId.get, hubEnabled = true)

        result.deadLettered should be >= 1
        val _ =
          Post(s"/api/plans/$planId/accept", HttpEntity(ContentTypes.`application/json`, "{}"))
            .withHeaders(authHeader.get) ~> routes.routes ~> check {
            status shouldBe StatusCodes.OK
            responseAs[String] should include("accepted")
          }
    }

    "scan SLA risk, mark stale plans, and poll workflow statuses without external services" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-07")
        val planId = solvePlan(routes, "2026-06-07")
        val assignmentId = assignmentIdFor(planId, "JOB-SLA-RISK-2026-06-07")
        val approvalId = insertWorkflowApproval(assignmentId)
        PlanRoutesIntegrationSupport.execute(
          connection.get,
          "update jobs set updated_at = now() + interval '1 hour' where tenant_id = ? and external_ref = ?",
          tenantId.get,
          "JOB-HVAC-2026-06-07"
        )

        val sla = BackgroundJobs.scanSlaRisk(
          connection.get,
          tenantId.get,
          Instant.parse("2026-06-07T08:20:00Z")
        )
        val stale = BackgroundJobs.checkStalePlans(connection.get, tenantId.get)
        val workflow = BackgroundJobs.pollWorkflowApprovals(
          connection.get,
          tenantId.get,
          workflowEnabled = false
        )

        sla.createdEvents should be >= 1
        stale.stalePlans should contain(planId)
        val _ = workflow.localFallbackApprovals should contain(approvalId)
    }

    "expose health, db readiness, metrics, and optional integration readiness warnings" in withRoutes {
      _ =>
        val route = AppRoutes.routes(
          PlanRoutesIntegrationSupport
            .planConfig("jdbc:unused")
            .copy(
              notificationHub =
                app.NotificationHubConfig(true, "http://localhost:1", Some("test-key"))
            ),
          connection.get
        )

        Get("/health/db") ~> route ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("database")
        }
        Get("/health/ready") ~> route ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("warnings")
          responseAs[String] should include("notification_hub_unverified")
        }
        val _ =
          Get("/metrics") ~> route ~> check {
            status shouldBe StatusCodes.OK
            responseAs[String] should include("dispatch_solve_duration_seconds")
            responseAs[String] should include("replay_duration_seconds")
          }
    }
  }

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

  private def assignmentIdFor(planId: UUID, jobRef: String): UUID = {
    val statement = connection.get.prepareStatement(
      """select a.id from assignments a join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |where a.dispatch_plan_id = ? and j.external_ref = ?""".stripMargin
    )
    try {
      statement.setObject(1, planId)
      statement.setString(2, jobRef)
      val rows = statement.executeQuery()
      rows.next() shouldBe true
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }

  private def insertWorkflowApproval(assignmentId: UUID): UUID = {
    val approvalId = UUID.randomUUID()
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into approvals (id, tenant_id, assignment_id, status, reason, workflow_execution_id, request_payload)
        |values (?, ?, ?, 'pending', 'overtime', 'wf-test-1', jsonb_build_object('source', 'phase4'))""".stripMargin,
      approvalId,
      tenantId.get,
      assignmentId
    )
    approvalId
  }
}
