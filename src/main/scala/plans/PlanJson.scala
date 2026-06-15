package plans

import constraints.*
import json.JsonValue
import solver.*
import travel.TravelWarning
import java.util.UUID

object PlanJson {
  def weightsJson(weights: ObjectiveWeights): JsonValue.JsObject = JsonValue.obj(
    "sla_lateness" -> JsonValue.JsNumber(weights.slaLateness),
    "emergency_lateness" -> JsonValue.JsNumber(weights.emergencyLateness),
    "travel_minute" -> JsonValue.JsNumber(weights.travelMinute),
    "overtime_minute" -> JsonValue.JsNumber(weights.overtimeMinute),
    "idle_minute" -> JsonValue.JsNumber(weights.idleMinute),
    "churn_move" -> JsonValue.JsNumber(weights.churnMove)
  )

  def scoreJson(score: ScoreSummary): JsonValue.JsObject = JsonValue.obj(
    "components" -> decimalMap(score.components),
    "total" -> JsonValue.JsNumber(score.total)
  )

  def traceJson(trace: SolverTrace, lock: PlanningLockOutcome): JsonValue.JsObject = JsonValue.obj(
    "vendor" -> JsonValue.JsString(trace.vendor),
    "details" -> stringMap(
      trace.details ++ Map(
        "lock_backend" -> lock.backend.wireValue,
        "standalone_mode" -> lock.standaloneMode.toString
      )
    )
  )

  def assignmentExplanation(
      assignment: SolverAssignment,
      model: ConstraintModel,
      jobExternalRef: String,
      technicianExternalRef: String
  ): JsonValue.JsObject = {
    val eligibility = model.eligibility.get(assignment.jobId)
    JsonValue.obj(
      "kind" -> JsonValue.JsString("assigned"),
      "job_external_ref" -> JsonValue.JsString(jobExternalRef),
      "technician_external_ref" -> JsonValue.JsString(technicianExternalRef),
      "eligible_technicians" -> JsonValue.arr(
        eligibility.toSeq.flatMap(_.eligibleTechnicianIds).sorted.map(JsonValue.JsString.apply)*
      ),
      "rejected_technicians" -> rejectedJson(eligibility.toSeq.flatMap(_.rejected)),
      "binding_constraints" -> bindingConstraints(model, assignment.jobId),
      "objective_cost_components" -> decimalMap(assignment.costComponents),
      "tradeoffs" -> JsonValue.arr(JsonValue.JsString("deterministic_min_cost_candidate"))
    )
  }

  def unscheduledExplanation(
      unscheduled: SolverUnscheduled,
      model: ConstraintModel,
      jobExternalRef: String
  ): JsonValue.JsObject = {
    val eligibility = model.eligibility.get(unscheduled.jobId)
    JsonValue.obj(
      "kind" -> JsonValue.JsString("unscheduled"),
      "job_external_ref" -> JsonValue.JsString(jobExternalRef),
      "reason_code" -> JsonValue.JsString(unscheduled.reasonCode),
      "details" -> JsonValue.JsString(unscheduled.details),
      "eligible_technicians" -> JsonValue.arr(
        eligibility.toSeq.flatMap(_.eligibleTechnicianIds).sorted.map(JsonValue.JsString.apply)*
      ),
      "rejected_technicians" -> rejectedJson(eligibility.toSeq.flatMap(_.rejected)),
      "binding_constraints" -> bindingConstraints(model, unscheduled.jobId),
      "objective_cost_components" -> JsonValue.obj()
    )
  }

  def warningsJson(warnings: Seq[TravelWarning]): JsonValue.JsArray = JsonValue.arr(
    warnings.map(warning =>
      JsonValue.obj(
        "code" -> JsonValue.JsString(warning.code),
        "message" -> JsonValue.JsString(warning.message),
        "origin_key" -> JsonValue.JsString(warning.originKey),
        "destination_key" -> JsonValue.JsString(warning.destinationKey)
      )
    )*
  )

  def decimalMap(values: Map[String, BigDecimal]): JsonValue.JsObject = JsonValue.JsObject(
    values.view.mapValues(JsonValue.JsNumber.apply).toMap
  )

  def stringMap(values: Map[String, String]): JsonValue.JsObject = JsonValue.JsObject(
    values.view.mapValues(JsonValue.JsString.apply).toMap
  )

  def uuid(value: String): UUID = UUID.fromString(value)

  private def rejectedJson(rejected: Seq[RejectedTechnician]): JsonValue.JsArray = JsonValue.arr(
    rejected
      .sortBy(_.technicianId)
      .map(rejection =>
        JsonValue.obj(
          "technician_id" -> JsonValue.JsString(rejection.technicianId),
          "reason_code" -> JsonValue.JsString(rejection.reasonCode),
          "details" -> JsonValue.JsString(rejection.details)
        )
      )*
  )

  private def bindingConstraints(model: ConstraintModel, jobId: String): JsonValue.JsObject = {
    val frozen = model.hardConstraints.frozenAssignments.get(jobId)
    JsonValue.obj(
      "frozen_assignment" -> frozen.map(JsonValue.JsString.apply).getOrElse(JsonValue.JsNull)
    )
  }
}
