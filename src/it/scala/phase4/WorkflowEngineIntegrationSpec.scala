package phase4

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.WorkflowEngineConfig
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import jobs.BackgroundJobs
import org.scalatest.wordspec.AnyWordSpec
import plans.{PlanRoutes, PlanRoutesIntegrationSupport}

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID

class WorkflowEngineIntegrationSpec
    extends AnyWordSpec
    with ScalatestRouteTest
    with PlanRoutesIntegrationSupport {

  "Workflow Engine optional adapter" should {
    "trigger enabled manual approval workflows against a local fake server and poll approved status" in withRoutes {
      routes =>
        seedDispatchDataset("2026-06-08")
        val planId = solvePlan(routes, "2026-06-08")
        val assignmentId = assignmentIdFor(planId, "JOB-SLA-RISK-2026-06-08")
        val approvalId = insertPendingApproval(assignmentId)

        withWorkflowServer { server =>
          val config = WorkflowEngineConfig(
            enabled = true,
            url = s"http://127.0.0.1:${server.port}",
            apiKey = Some("local-workflow-test-key"),
            overtimeApprovalWorkflowId = Some("wf-overtime-approval")
          )

          val trigger =
            BackgroundJobs.triggerWorkflowApprovals(connection.get, tenantId.get, config)
          trigger.triggeredApprovals should contain(approvalId)
          trigger.failedApprovals shouldBe empty
          server.lastTriggerPath shouldBe "/api/workflows/wf-overtime-approval/execute"
          server.lastApiKey shouldBe "local-workflow-test-key"
          server.lastTriggerBody should include("trigger_data")
          server.lastTriggerBody should include(approvalId.toString)
          server.lastTriggerBody should include(assignmentId.toString)

          scalar("select workflow_execution_id from approvals where id = ?", approvalId) shouldBe
            "exec-local-1"

          val poll = BackgroundJobs.pollWorkflowApprovals(
            connection.get,
            tenantId.get,
            workflowEnabled = true,
            workflowUrl = config.url,
            apiKey = config.apiKey
          )
          poll.updatedApprovals should contain(approvalId)
          poll.localFallbackApprovals shouldBe empty

          scalar("select status from approvals where id = ?", approvalId) shouldBe "approved"
          val assignmentStatus = scalar("select status from assignments where id = ?", assignmentId)
          assignmentStatus shouldBe "accepted"
          ()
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

  private def insertPendingApproval(assignmentId: UUID): UUID = {
    val approvalId = UUID.randomUUID()
    PlanRoutesIntegrationSupport.execute(
      connection.get,
      """insert into approvals (id, tenant_id, assignment_id, status, reason, request_payload)
        |values (?, ?, ?, 'pending', 'overtime', jsonb_build_object('source', 'workflow-test'))""".stripMargin,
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

  private def withWorkflowServer(test: WorkflowServer => Unit): Unit = {
    val server = new WorkflowServer()
    try {
      server.start()
      test(server)
    } finally server.stop()
  }

  private final class WorkflowServer {
    private val http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    @volatile var lastTriggerPath: String = ""
    @volatile var lastTriggerBody: String = ""
    @volatile var lastApiKey: String = ""

    def port: Int = http.getAddress.getPort

    def start(): Unit = {
      http.createContext(
        "/api/workflows/wf-overtime-approval/execute",
        (exchange: HttpExchange) => handleTrigger(exchange)
      )
      http.createContext(
        "/api/executions/exec-local-1",
        (exchange: HttpExchange) => handleStatus(exchange)
      )
      http.start()
    }

    def stop(): Unit = http.stop(0)

    private def handleTrigger(exchange: HttpExchange): Unit = {
      lastTriggerPath = exchange.getRequestURI.getPath
      lastApiKey = exchange.getRequestHeaders.getFirst("X-API-Key")
      lastTriggerBody = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      respond(exchange, 202, "{\"execution_id\":\"exec-local-1\",\"status\":\"accepted\"}")
    }

    private def handleStatus(exchange: HttpExchange): Unit =
      respond(
        exchange,
        200,
        "{\"execution_id\":\"exec-local-1\",\"status\":\"approved\",\"decision\":\"approved\",\"note\":\"Workflow approved\"}"
      )

    private def respond(exchange: HttpExchange, status: Int, body: String): Unit = {
      val bytes = body.getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(status, bytes.length.toLong)
      val response = exchange.getResponseBody
      try response.write(bytes)
      finally response.close()
    }
  }
}
