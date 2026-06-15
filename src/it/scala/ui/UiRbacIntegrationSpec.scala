package ui

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.{Cookie, HttpCookiePair}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppRoutes
import org.scalatest.wordspec.AnyWordSpec
import plans.{PlanRoutesIntegrationSupport}

import java.util.UUID

class UiRbacIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {
  "Authenticated UI RBAC" should {
    "hide unauthorized settings/job mutation controls and enforce UI POST policies" in withRoutes {
      _ =>
        seedDispatchDataset("2026-06-10")
        val routes = appRoutes
        val supervisorToken = insertUserAndJwt("supervisor")
        val dispatcherToken = insertUserAndJwt("dispatcher")
        val auditorToken = insertUserAndJwt("auditor")
        val adminToken = insertUserAndJwt("admin")
        val jobId = idFor("jobs", "JOB-HVAC-2026-06-10")
        val originalDuration = scalar("select duration_minutes::text from jobs where id = ?", jobId)

        val _ = Get("/settings").withHeaders(session(supervisorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Objective settings are read-only for your role")
          body should not include "Save objective weights"
        }
        Get("/settings").withHeaders(session(dispatcherToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Role may not read objective settings")
          body should not include "Save objective weights"
        }
        Get("/settings").withHeaders(session(auditorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Role may not read objective settings")
          body should not include "Save objective weights"
        }
        Get("/settings").withHeaders(session(adminToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Save objective weights")
        }

        Post(
          "/ui/settings/objective",
          HttpEntity(
            ContentTypes.`application/x-www-form-urlencoded`,
            "travel_minutes=9.9&overtime_minutes=9.9&sla_lateness=9.9"
          )
        ).withHeaders(session(supervisorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Role may not edit objective settings")
        }
        scalar(
          "select weights::text from objective_settings where tenant_id = ?",
          tenantId.get
        ) should not include "9.9"

        Get("/jobs").withHeaders(session(supervisorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Jobs are read-only for your role")
          body should not include "Save job JOB-HVAC-2026-06-10"
        }
        Get("/jobs").withHeaders(session(auditorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Jobs are read-only for your role")
          body should not include "Save job JOB-HVAC-2026-06-10"
        }
        Get("/jobs").withHeaders(session(dispatcherToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Save job JOB-HVAC-2026-06-10")
        }

        Post(
          s"/ui/jobs/$jobId",
          HttpEntity(
            ContentTypes.`application/x-www-form-urlencoded`,
            "duration_minutes=999&status=scheduled"
          )
        ).withHeaders(session(supervisorToken)) ~> routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("Role may not edit jobs")
        }
        val _ = scalar(
          "select duration_minutes::text from jobs where id = ?",
          jobId
        ) shouldBe originalDuration
    }

    "render approval decision controls only for pending approvals" in withRoutes { _ =>
      seedDispatchDataset("2026-06-11")
      val routes = appRoutes
      val adminToken = insertUserAndJwt("admin")
      val pendingApprovalId = insertApprovalWithStatus("pending")
      val approvedApprovalId = insertApprovalWithStatus("approved")

      val _ = Get("/approvals").withHeaders(session(adminToken)) ~> routes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        val pendingRow = tableRowFor(body, pendingApprovalId)
        val approvedRow = tableRowFor(body, approvedApprovalId)
        pendingRow should include("Approve locally")
        pendingRow should include("Reject locally")
        approvedRow should include("approved")
        approvedRow should not include "Approve locally"
        approvedRow should not include "Reject locally"
        approvedRow should include("Approval already approved")
      }
    }

    "render legacy numeric objective weights read-only for supervisors" in withRoutes { _ =>
      seedDispatchDataset("2026-06-12")
      val routes = appRoutes
      val supervisorToken = insertUserAndJwt("supervisor")
      upsertObjectiveSettings(
        """{"sla_lateness":100,"emergency_lateness":500,"travel_minute":1,"overtime_minute":5,"churn_move":25}"""
      )

      val _ = Get("/settings").withHeaders(session(supervisorToken)) ~> routes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("Objective settings are read-only for your role")
        body should include("<dt>Travel weight</dt><dd>1</dd>")
        body should include("<dt>Overtime weight</dt><dd>5</dd>")
        body should include("<dt>SLA weight</dt><dd>100</dd>")
        body should not include "<dt>SLA weight</dt><dd>travel_minute</dd>"
        body should not include "Save objective weights"
      }
    }
  }

  private def appRoutes = AppRoutes.routes(
    PlanRoutesIntegrationSupport.planConfig(container.get.getJdbcUrl),
    connection.get
  )

  private def session(token: String): Cookie = Cookie(HttpCookiePair("dispatch_session", token))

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

  private def insertApprovalWithStatus(status: String): UUID = {
    val planId = UUID.randomUUID()
    val assignmentId = UUID.randomUUID()
    val approvalId = UUID.randomUUID()
    PlanRoutesIntegrationSupport.insertPlan(connection.get, tenantId.get, planId)
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into assignments (id, tenant_id, dispatch_plan_id, job_id, technician_id, status, scheduled_start, scheduled_end, travel_minutes, cost_components, explanation)
        |values (?, ?, ?, ?, ?, 'approval_pending', now(), now() + interval '1 hour', 10, '{}'::jsonb, '{}'::jsonb)""".stripMargin,
      assignmentId,
      tenantId.get,
      planId,
      idFor("jobs", "JOB-HVAC-2026-06-11"),
      idFor("technicians", "TECH-HVAC")
    )
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into approvals (id, tenant_id, assignment_id, status, reason, request_payload)
        |values (?, ?, ?, ?, 'manual_override', jsonb_build_object('source', 'ui-test'))""".stripMargin,
      approvalId,
      tenantId.get,
      assignmentId,
      status
    )
    approvalId
  }

  private def upsertObjectiveSettings(weightsJson: String): Unit =
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into objective_settings (id, tenant_id, weights) values (?, ?, ?::jsonb)
        |on conflict (tenant_id) do update set weights = excluded.weights, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId.get,
      weightsJson
    )

  private def tableRowFor(body: String, id: UUID): String = {
    val start = body.indexOf(id.toString)
    start should be >= 0
    val end = body.indexOf("</tr>", start)
    end should be >= 0
    body.substring(start, end)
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
