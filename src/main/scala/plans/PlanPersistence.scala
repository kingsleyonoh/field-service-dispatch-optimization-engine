package plans

import constraints.*
import json.JsonValue
import solver.*

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID

final case class PersistedPlanSummary(
    planId: UUID,
    status: String,
    assignmentCount: Int,
    unscheduledCount: Int,
    scoreSummary: JsonValue.JsObject,
    solverTrace: JsonValue.JsObject
)

object PlanPersistence {
  def persistSolvedPlan(
      db: Connection,
      tenantId: UUID,
      window: PlanningWindow,
      bundle: PlanInputBundle,
      tenantSnapshot: JsonValue.JsObject,
      model: ConstraintModel,
      result: SolverResult,
      lock: PlanningLockOutcome
  ): PersistedPlanSummary = {
    val planId = UUID.randomUUID()
    val status = statusFor(result)
    val scoreJson = PlanJson.scoreJson(result.scoreSummary)
    val traceJson = PlanJson.traceJson(result.trace, lock)
    insertPlan(
      db,
      planId,
      tenantId,
      status,
      window,
      model.snapshot,
      tenantSnapshot,
      scoreJson,
      traceJson,
      failureReasonFor(result)
    )
    insertAssignmentsBatch(db, tenantId, planId, bundle, model, result)
    insertPlanOutbox(db, tenantId, planId, status, result, tenantSnapshot)
    insertSlaRiskOutboxBatch(db, tenantId, planId, bundle, result.assignments.filter(slaRisk))
    PersistedPlanSummary(
      planId,
      status,
      result.assignments.size,
      result.unscheduled.size,
      scoreJson,
      traceJson
    )
  }

  private def insertPlan(
      db: Connection,
      planId: UUID,
      tenantId: UUID,
      status: String,
      window: PlanningWindow,
      inputSnapshot: JsonValue.JsObject,
      tenantSnapshot: JsonValue.JsObject,
      scoreSummary: JsonValue.JsObject,
      trace: JsonValue.JsObject,
      failureReason: Option[String]
  ): Unit = {
    val statement = db.prepareStatement(
      """insert into dispatch_plans (id, tenant_id, status, planning_window_start, planning_window_end,
        |input_snapshot, tenant_snapshot, objective_weights, score_summary, solver_trace, failure_reason)
        |values (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?)""".stripMargin
    )
    try {
      statement.setObject(1, planId)
      statement.setObject(2, tenantId)
      statement.setString(3, status)
      statement.setTimestamp(4, Timestamp.from(window.start))
      statement.setTimestamp(5, Timestamp.from(window.end))
      statement.setString(6, inputSnapshot.render)
      statement.setString(7, tenantSnapshot.render)
      statement.setString(8, PlanJson.weightsJson(ObjectiveWeights.default).render)
      statement.setString(9, scoreSummary.render)
      statement.setString(10, trace.render)
      failureReason.fold(statement.setString(11, null))(statement.setString(11, _))
      val _ = statement.executeUpdate()
    } finally statement.close()
  }

  private def insertAssignmentsBatch(
      db: Connection,
      tenantId: UUID,
      planId: UUID,
      bundle: PlanInputBundle,
      model: ConstraintModel,
      result: SolverResult
  ): Unit = {
    if (result.assignments.isEmpty && result.unscheduled.isEmpty) return
    val statement = db.prepareStatement(
      """insert into assignments (id, tenant_id, dispatch_plan_id, job_id, technician_id, status,
        |scheduled_start, scheduled_end, travel_minutes, cost_components, explanation)
        |values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)""".stripMargin
    )
    try {
      result.assignments.foreach { assignment =>
        val jobExternalRef = bundle.jobExternalRefsByStableId(assignment.jobId)
        val techExternalRef = bundle.technicianExternalRefsByStableId(assignment.technicianId)
        val explanation =
          PlanJson.assignmentExplanation(assignment, model, jobExternalRef, techExternalRef)
        bindAssignmentRow(
          statement,
          tenantId,
          planId,
          bundle.jobIdsByStableId(assignment.jobId),
          Some(bundle.technicianIdsByStableId(assignment.technicianId)),
          "recommended",
          Some(assignment.scheduledStart),
          Some(assignment.scheduledEnd),
          assignment.costComponents.get("travel_minutes").map(_.toInt),
          PlanJson.decimalMap(assignment.costComponents),
          explanation
        )
        statement.addBatch()
      }
      result.unscheduled.foreach { unscheduled =>
        val explanation = PlanJson.unscheduledExplanation(
          unscheduled,
          model,
          bundle.jobExternalRefsByStableId(unscheduled.jobId)
        )
        bindAssignmentRow(
          statement,
          tenantId,
          planId,
          bundle.jobIdsByStableId(unscheduled.jobId),
          None,
          "unscheduled",
          None,
          None,
          None,
          JsonValue.obj(),
          explanation
        )
        statement.addBatch()
      }
      val _ = statement.executeBatch()
    } finally statement.close()
  }

  private def bindAssignmentRow(
      statement: java.sql.PreparedStatement,
      tenantId: UUID,
      planId: UUID,
      jobId: UUID,
      technicianId: Option[UUID],
      status: String,
      start: Option[Instant],
      end: Option[Instant],
      travelMinutes: Option[Int],
      costComponents: JsonValue.JsObject,
      explanation: JsonValue.JsObject
  ): Unit = {
    statement.setObject(1, UUID.randomUUID())
    statement.setObject(2, tenantId)
    statement.setObject(3, planId)
    statement.setObject(4, jobId)
    technicianId.fold(statement.setObject(5, null))(statement.setObject(5, _))
    statement.setString(6, status)
    start.fold(statement.setTimestamp(7, null))(instant =>
      statement.setTimestamp(7, Timestamp.from(instant))
    )
    end.fold(statement.setTimestamp(8, null))(instant =>
      statement.setTimestamp(8, Timestamp.from(instant))
    )
    travelMinutes.fold(statement.setObject(9, null))(minutes => statement.setInt(9, minutes))
    statement.setString(10, costComponents.render)
    statement.setString(11, explanation.render)
  }

  private def insertPlanOutbox(
      db: Connection,
      tenantId: UUID,
      planId: UUID,
      status: String,
      result: SolverResult,
      tenantSnapshot: JsonValue.JsObject
  ): Unit = {
    val eventType =
      if status == "failed" then "dispatch.plan_failed"
      else if status == "partially_ready" then "dispatch.partial_plan_ready"
      else "dispatch.plan_ready"
    insertOutbox(
      db,
      tenantId,
      eventType,
      s"$eventType-$planId",
      JsonValue.obj(
        "tenant_id" -> JsonValue.JsString(tenantId.toString),
        "plan_id" -> JsonValue.JsString(planId.toString),
        "tenant_snapshot" -> tenantSnapshot,
        "summary" -> JsonValue.obj(
          "scheduled_jobs" -> JsonValue.JsNumber(result.assignments.size),
          "unscheduled_jobs" -> JsonValue.JsNumber(result.unscheduled.size),
          "sla_risk_count" -> JsonValue.JsNumber(result.assignments.count(slaRisk)),
          "travel_minutes" -> JsonValue.JsNumber(
            result.scoreSummary.components.getOrElse("travel_minutes", BigDecimal(0))
          )
        )
      )
    )
  }

  private def insertSlaRiskOutboxBatch(
      db: Connection,
      tenantId: UUID,
      planId: UUID,
      bundle: PlanInputBundle,
      assignments: Seq[SolverAssignment]
  ): Unit = {
    if (assignments.isEmpty) return
    val statement = db.prepareStatement(
      "insert into outbox_events (id, tenant_id, event_type, event_id, status, payload) values (?, ?, ?, ?, 'pending', ?::jsonb) on conflict (tenant_id, event_id) do nothing"
    )
    try {
      assignments.foreach { assignment =>
        val payload = JsonValue.obj(
          "tenant_id" -> JsonValue.JsString(tenantId.toString),
          "plan_id" -> JsonValue.JsString(planId.toString),
          "job_external_ref" -> JsonValue.JsString(
            bundle.jobExternalRefsByStableId(assignment.jobId)
          ),
          "sla_lateness_minutes" -> JsonValue.JsNumber(
            assignment.costComponents.getOrElse("sla_lateness_minutes", BigDecimal(0))
          )
        )
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, tenantId)
        statement.setString(3, "dispatch.sla_at_risk")
        statement.setString(4, s"dispatch.sla_at_risk-$planId-${assignment.jobId}")
        statement.setString(5, payload.render)
        statement.addBatch()
      }
      val _ = statement.executeBatch()
    } finally statement.close()
  }

  private def insertOutbox(
      db: Connection,
      tenantId: UUID,
      eventType: String,
      eventId: String,
      payload: JsonValue.JsObject
  ): Unit = {
    val statement = db.prepareStatement(
      "insert into outbox_events (id, tenant_id, event_type, event_id, status, payload) values (?, ?, ?, ?, 'pending', ?::jsonb) on conflict (tenant_id, event_id) do nothing"
    )
    try {
      statement.setObject(1, UUID.randomUUID())
      statement.setObject(2, tenantId)
      statement.setString(3, eventType)
      statement.setString(4, eventId)
      statement.setString(5, payload.render)
      val _ = statement.executeUpdate()
    } finally statement.close()
  }

  private def failureReasonFor(result: SolverResult): Option[String] =
    Option
      .when(result.status == SolverStatus.Infeasible || result.status == SolverStatus.Timeout)(
        result.unscheduled.map(u => s"${u.jobId}:${u.reasonCode}").mkString(",")
      )
      .filter(_.nonEmpty)

  private def statusFor(result: SolverResult): String = result.status match {
    case SolverStatus.Feasible          => "ready"
    case SolverStatus.PartiallyFeasible => "partially_ready"
    case SolverStatus.Infeasible        => "failed"
    case SolverStatus.Timeout => if result.assignments.nonEmpty then "partially_ready" else "failed"
  }

  private def slaRisk(assignment: SolverAssignment): Boolean =
    assignment.costComponents.getOrElse("sla_lateness_minutes", BigDecimal(0)) > 0
}
