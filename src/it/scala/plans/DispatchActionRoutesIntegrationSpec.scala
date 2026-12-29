package plans

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken, RawHeader}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.wordspec.AnyWordSpec

import java.util.UUID

class DispatchActionRoutesIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {

  "Dispatch action routes" should {
    "accept plans tenant-safely and reject stale status mutations" in withRoutes { routes =>
      seedDispatchDataset("2026-06-02")
      val planId = solvePlan(routes, "2026-06-02")

      Post(s"/api/plans/$planId/accept", HttpEntity(ContentTypes.`application/json`, "{}"))
        .withHeaders(authHeader.get) ~> routes.routes ~> check {
        val body = responseAs[String]
        status shouldBe StatusCodes.OK
        body should include("\"status\":\"accepted\"")
        body should include("\"accepted_assignments\":2")
      }

      scalar("select status from dispatch_plans where id = ?", planId) shouldBe "accepted"
      scalar(
        "select count(*)::text from assignments where dispatch_plan_id = ? and status = 'accepted'",
        planId
      ) shouldBe "2"

      Post(s"/api/plans/$planId/reject", HttpEntity(ContentTypes.`application/json`, "{}"))
        .withHeaders(authHeader.get) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Conflict
        responseAs[String] should include("PLAN_STATUS_CONFLICT")
      }

      val auditorToken = insertUserAndJwt("auditor")
      val _ =
        Post(s"/api/plans/$planId/accept", HttpEntity(ContentTypes.`application/json`, "{}"))
          .withHeaders(Authorization(OAuth2BearerToken(auditorToken))) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_PLAN_ACCEPT")
        }
    }

    "override and freeze assignments with optimistic concurrency and immutable audit rows" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-03")
        val planId = solvePlan(routes, "2026-06-03")
        val assignmentId = assignmentIdFor(planId, "JOB-HVAC-2026-06-03")
        val dispatcherToken = insertUserAndJwt("dispatcher")
        PlanRoutesIntegrationSupport.insertTechnician(
          connection.get,
          tenantId.get,
          "TECH-OVERRIDE",
          "Cleo Override",
          Set("hvac", "electrical"),
          480
        )

        val overridePayload =
          """{"technician_external_ref":"TECH-OVERRIDE","reason_code":"local_knowledge","note":"Cleo is already parked nearby","expected_version":0}"""
        Post(
          s"/api/assignments/$assignmentId/override",
          HttpEntity(ContentTypes.`application/json`, overridePayload)
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"lock_version\":1")
          body should include("TECH-OVERRIDE")
          body should include("previous_state")
          body should include("new_state")
        }

        scalar("select lock_version::text from assignments where id = ?", assignmentId) shouldBe "1"
        val _ = scalar(
          "select count(*)::text from overrides where assignment_id = ?",
          assignmentId
        ) shouldBe "1"

        Post(
          s"/api/assignments/$assignmentId/override",
          HttpEntity(ContentTypes.`application/json`, overridePayload)
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Conflict
          responseAs[String] should include("STALE_ASSIGNMENT_VERSION")
        }

        val freezePayload =
          """{"freeze":true,"reason_code":"local_knowledge","note":"Freeze accepted work for emergency replan","expected_version":1}"""
        Post(
          s"/api/assignments/$assignmentId/freeze",
          HttpEntity(ContentTypes.`application/json`, freezePayload)
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"frozen\":true")
          body should include("\"lock_version\":2")
        }

        scalar("select status from assignments where id = ?", assignmentId) shouldBe "accepted"
        scalar(
          "select frozen_assignment_id::text from jobs where external_ref = ?",
          "JOB-HVAC-2026-06-03"
        ) shouldBe assignmentId.toString
        scalar(
          "select count(*)::text from overrides where assignment_id = ?",
          assignmentId
        ) shouldBe "2"

        val unfreezePayload =
          """{"reason_code":"local_knowledge","note":"Explicit unfreeze after emergency cleared","expected_version":2}"""
        Post(
          s"/api/assignments/$assignmentId/unfreeze",
          HttpEntity(ContentTypes.`application/json`, unfreezePayload)
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"frozen\":false")
          body should include("\"lock_version\":3")
        }

        scalar("select status from assignments where id = ?", assignmentId) shouldBe "recommended"
        val _ = scalar(
          "select coalesce(frozen_assignment_id::text, '') from jobs where external_ref = ?",
          "JOB-HVAC-2026-06-03"
        ) shouldBe ""
    }

    "decide local approvals and expose a tenant-scoped filtered audit timeline" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-04")
        val planId = solvePlan(routes, "2026-06-04")
        val assignmentId = assignmentIdFor(planId, "JOB-SLA-RISK-2026-06-04")
        val approvalId = insertApproval(assignmentId)
        val supervisorToken = insertUserAndJwt("supervisor")
        val dispatcherToken = insertUserAndJwt("dispatcher")

        Post(
          s"/api/approvals/$approvalId/decide",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"decision":"approved","note":"Supervisor approved overtime locally"}"""
          )
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("FORBIDDEN_APPROVAL_DECISION")
        }

        val overridePayload =
          """{"technician_external_ref":"TECH-HVAC","reason_code":"local_knowledge","note":"Local knowledge row must be excluded by overtime filter","expected_version":0}"""
        Post(
          s"/api/assignments/$assignmentId/override",
          HttpEntity(ContentTypes.`application/json`, overridePayload)
        ).withHeaders(Authorization(OAuth2BearerToken(dispatcherToken))) ~> routes.routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("TECH-HVAC")
        }

        Post(
          s"/api/approvals/$approvalId/decide",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"decision":"approved","note":"Supervisor approved overtime locally"}"""
          )
        ).withHeaders(Authorization(OAuth2BearerToken(supervisorToken))) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"status\":\"approved\"")
          body should include("approval_decided")
        }

        scalar("select status from approvals where id = ?", approvalId) shouldBe "approved"
        scalar("select status from assignments where id = ?", assignmentId) shouldBe "accepted"

        Get("/api/audit").withHeaders(
          Authorization(OAuth2BearerToken(supervisorToken))
        ) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include(approvalId.toString)
          body should include(assignmentId.toString)
          body should include("approval_decided")
          body should include("previous_state")
          body should include("new_state")
        }

        val _ =
          Get("/api/audit?reason_code=overtime_approved").withHeaders(
            Authorization(OAuth2BearerToken(supervisorToken))
          ) ~> routes.routes ~> check {
            val body = responseAs[String]
            status shouldBe StatusCodes.OK
            body should include("overtime_approved")
            body should include("Supervisor approved overtime locally")
            body should not include "Local knowledge row must be excluded by overtime filter"
          }
    }

    "accept only signed approval callback decisions and audit the resulting assignment update" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-09")
        val planId = solvePlan(routes, "2026-06-09")
        val assignmentId = assignmentIdFor(planId, "JOB-SLA-RISK-2026-06-09")
        val approvalId = insertApproval(assignmentId)
        val supervisorToken = insertUserAndJwt("supervisor")

        Post(
          s"/api/approvals/$approvalId/callback",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"decision":"rejected","note":"Disabled workflow engine must fail closed"}"""
          )
        ).withHeaders(RawHeader("X-Workflow-Engine-Token", "local-workflow-test-key")) ~>
          routes.routes ~> check {
            status shouldBe StatusCodes.Forbidden
            responseAs[String] should include("WORKFLOW_ENGINE_DISABLED")
          }

        val enabledConfig = PlanRoutesIntegrationSupport
          .planConfig(container.get.getJdbcUrl)
          .copy(workflowEngine =
            PlanRoutesIntegrationSupport
              .planConfig(container.get.getJdbcUrl)
              .workflowEngine
              .copy(enabled = true)
          )
        val enabledRoutes = PlanRoutes(enabledConfig, connection.get)

        Post(
          s"/api/approvals/$approvalId/callback",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"decision":"rejected","note":"JWT-only misuse should not decide callback"}"""
          )
        ).withHeaders(
          Authorization(OAuth2BearerToken(supervisorToken))
        ) ~> enabledRoutes.routes ~> check {
          status shouldBe StatusCodes.Unauthorized
          responseAs[String] should include("WORKFLOW_CALLBACK_TOKEN_REQUIRED")
        }

        Post(
          s"/api/approvals/$approvalId/callback",
          HttpEntity(
            ContentTypes.`application/json`,
            """{"decision":"rejected","note":"Workflow callback rejected unsafe overtime"}"""
          )
        ).withHeaders(RawHeader("X-Workflow-Engine-Token", "local-workflow-test-key")) ~>
          enabledRoutes.routes ~> check {
            val body = responseAs[String]
            status shouldBe StatusCodes.OK
            body should include("\"status\":\"rejected\"")
            body should include("approval_decided")
          }

        scalar("select status from approvals where id = ?", approvalId) shouldBe "rejected"
        scalar(
          "select status from assignments where id = ?",
          assignmentId
        ) shouldBe "approval_rejected"
        val _ = scalar(
          "select count(*)::text from overrides where assignment_id = ?",
          assignmentId
        ) shouldBe "1"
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

  private def insertApproval(assignmentId: UUID): UUID = {
    val approvalId = UUID.randomUUID()
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into approvals (id, tenant_id, assignment_id, status, reason, request_payload)
        |values (?, ?, ?, 'pending', 'overtime', jsonb_build_object('source', 'test'))""".stripMargin,
      approvalId,
      tenantId.get,
      assignmentId
    )
    approvalId
  }

  private def scalar(sql: String, param: Any): String = {
    val statement = connection.get.prepareStatement(sql)
    try {
      statement.setObject(1, param)
      val rows = statement.executeQuery()
      rows.next() shouldBe true
      rows.getString(1)
    } finally statement.close()
  }
}
