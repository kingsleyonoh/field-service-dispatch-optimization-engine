package plans

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.wordspec.AnyWordSpec

class PlanRoutesIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {

  "Plan routes" should {
    "solve from imported tenant tables, persist snapshots/explanations, and queue outbox events" in withRoutes {
      routes =>
        seedDispatchDataset()
        var createdPlanId = ""

        Post("/api/plans", HttpEntity(ContentTypes.`application/json`, solvePayload()))
          .withHeaders(authHeader.get) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"partially_ready\"")
          body should include("\"assignment_count\":2")
          body should include("\"unscheduled_count\":1")
          body should include("\"lock_backend\":\"db_advisory_fallback\"")
          createdPlanId =
            "\"plan_id\":\"([0-9a-f-]+)\"".r.findFirstMatchIn(body).map(_.group(1)).get
        }

        Get("/api/plans").withHeaders(authHeader.get) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("plan-alpha Dispatch")
          body should include("partially_ready")
          body should not include "plan-beta Dispatch"
        }

        Get(s"/api/plans/$createdPlanId").withHeaders(authHeader.get) ~> routes.routes ~> check {
          val body = responseAs[String]
          status shouldBe StatusCodes.OK
          body should include("\"assignments\":")
          body should include("JOB-HVAC")
          body should include("JOB-INFEASIBLE")
          body should include("score_summary")
          body should include("rejected_technicians")
        }

        val db = connection.get
        val tenant = tenantId.get
        count(db, "dispatch_plans", tenant) shouldBe 1
        count(db, "assignments", tenant) shouldBe 3
        eventTypes(db, tenant) should contain("dispatch.partial_plan_ready")
        eventTypes(db, tenant) should contain("dispatch.sla_at_risk")
        persistedAssignmentExplanations(db, tenant).mkString("\n") should include(
          "rejected_technicians"
        )
        val _ =
          persistedAssignmentExplanations(db, tenant).mkString("\n") should include("unscheduled")
    }

    "reject cross-tenant plan access" in withRoutes { routes =>
      val otherPlan = insertOtherTenantPlan()

      val _ =
        Get(s"/api/plans/$otherPlan").withHeaders(authHeader.get) ~> routes.routes ~> check {
          status shouldBe StatusCodes.NotFound
          responseAs[String] should include("PLAN_NOT_FOUND")
        }
    }

    "enforce plan policies and validate planning windows" in withRoutes { routes =>
      val auditorToken = insertUserAndJwt("auditor")
      Post("/api/plans", HttpEntity(ContentTypes.`application/json`, solvePayload()))
        .withHeaders(Authorization(OAuth2BearerToken(auditorToken))) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("FORBIDDEN_PLAN_SOLVE")
      }

      val _ =
        Post(
          "/api/plans",
          HttpEntity(
            ContentTypes.`application/json`,
            solvePayload("2026-06-01T18:00:00Z", "2026-06-01T08:00:00Z")
          )
        )
          .withHeaders(authHeader.get) ~> routes.routes ~> check {
          status shouldBe StatusCodes.BadRequest
          responseAs[String] should include("INVALID_PLANNING_WINDOW")
        }
    }
  }

  private def count(db: java.sql.Connection, table: String, tenant: java.util.UUID): Int = {
    val statement = db.prepareStatement(s"select count(*) from $table where tenant_id = ?")
    try {
      statement.setObject(1, tenant)
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  private def eventTypes(db: java.sql.Connection, tenant: java.util.UUID): Seq[String] = {
    val statement = db.prepareStatement(
      "select event_type from outbox_events where tenant_id = ? order by event_type"
    )
    try {
      statement.setObject(1, tenant)
      val rows = statement.executeQuery()
      Iterator.continually(rows).takeWhile(_.next()).map(_.getString("event_type")).toVector
    } finally statement.close()
  }

  private def persistedAssignmentExplanations(
      db: java.sql.Connection,
      tenant: java.util.UUID
  ): Seq[String] = {
    val statement = db.prepareStatement(
      "select explanation::text from assignments where tenant_id = ? order by status, job_id"
    )
    try {
      statement.setObject(1, tenant)
      val rows = statement.executeQuery()
      Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toVector
    } finally statement.close()
  }
}
