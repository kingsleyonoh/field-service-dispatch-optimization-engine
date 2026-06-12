package replay

import constraints.*
import json.JsonValue
import solver.{DeterministicSolverAdapter, SolveOptions, SolverAssignment, SolverResult}

import java.security.MessageDigest
import java.time.Duration

final case class ReplayPolicyResult(
    policy: String,
    inputSnapshotHash: String,
    assignments: Seq[SolverAssignment],
    slaHitRate: BigDecimal,
    travelMinutes: BigDecimal,
    overtimeMinutes: BigDecimal,
    churnCount: BigDecimal,
    unscheduledJobs: Int,
    solveDurationMs: Long
)

final case class ReplayComparisonReport(
    inputSnapshotHash: String,
    baseline: ReplayPolicyResult,
    optimizer: ReplayPolicyResult,
    metrics: JsonValue.JsObject,
    json: JsonValue.JsObject
)

object ReplayService {
  def validateWindow(window: PlanningWindow, maxDays: Int): Either[String, Unit] = {
    val days = Duration.between(window.start, window.end).toDays
    if (!window.start.isBefore(window.end)) Left("INVALID_REPLAY_WINDOW: start must be before end")
    else if (days > maxDays)
      Left(s"REPLAY_WINDOW_TOO_LARGE: replay windows may not exceed $maxDays days")
    else Right(())
  }

  def compare(input: ConstraintInput, timeoutSeconds: Int): ReplayComparisonReport = {
    val model = ConstraintBuilder.build(input)
    val snapshotHash = sha256(model.snapshot.render)
    val baselineStart = System.nanoTime()
    val baselineResult = GreedyBaseline.solve(model)
    val baseline = policyResult(
      "greedy_baseline",
      snapshotHash,
      model,
      baselineResult,
      elapsedMs(baselineStart)
    )
    val optimizerStart = System.nanoTime()
    val optimizerResult = DeterministicSolverAdapter().solve(model, SolveOptions(timeoutSeconds))
    val optimizer = policyResult(
      "optimizer",
      snapshotHash,
      model,
      optimizerResult,
      elapsedMs(optimizerStart)
    )
    val metrics = comparisonMetrics(baseline, optimizer)
    ReplayComparisonReport(
      snapshotHash,
      baseline,
      optimizer,
      metrics,
      JsonValue.obj(
        "input_snapshot_hash" -> JsonValue.JsString(snapshotHash),
        "baseline" -> policyJson(baseline),
        "optimizer" -> policyJson(optimizer),
        "metrics" -> metrics
      )
    )
  }

  private def policyResult(
      policy: String,
      snapshotHash: String,
      model: ConstraintModel,
      result: SolverResult,
      solveDurationMs: Long
  ): ReplayPolicyResult = {
    val jobsById = model.jobs.map(job => job.id -> job).toMap
    val totalJobs = model.jobs.size.max(1)
    val slaHits = result.assignments.count(assignment =>
      jobsById.get(assignment.jobId).exists(job => !assignment.scheduledEnd.isAfter(job.slaDueAt))
    )
    ReplayPolicyResult(
      policy,
      snapshotHash,
      result.assignments,
      BigDecimal(slaHits) / BigDecimal(totalJobs),
      sum(result.assignments, "travel_minutes"),
      sum(result.assignments, "overtime_minutes"),
      sum(result.assignments, "churn_moves"),
      result.unscheduled.size,
      solveDurationMs
    )
  }

  private def comparisonMetrics(
      baseline: ReplayPolicyResult,
      optimizer: ReplayPolicyResult
  ): JsonValue.JsObject = JsonValue.obj(
    "sla_hit_rate_delta" -> JsonValue.JsNumber(optimizer.slaHitRate - baseline.slaHitRate),
    "travel_minutes_delta" -> JsonValue.JsNumber(optimizer.travelMinutes - baseline.travelMinutes),
    "overtime_minutes_delta" -> JsonValue.JsNumber(
      optimizer.overtimeMinutes - baseline.overtimeMinutes
    ),
    "churn_count_delta" -> JsonValue.JsNumber(optimizer.churnCount - baseline.churnCount),
    "unscheduled_jobs_delta" -> JsonValue.JsNumber(
      optimizer.unscheduledJobs - baseline.unscheduledJobs
    ),
    "solve_duration_ms" -> JsonValue.JsNumber(optimizer.solveDurationMs)
  )

  private def policyJson(result: ReplayPolicyResult): JsonValue.JsObject = JsonValue.obj(
    "policy" -> JsonValue.JsString(result.policy),
    "input_snapshot_hash" -> JsonValue.JsString(result.inputSnapshotHash),
    "sla_hit_rate" -> JsonValue.JsNumber(result.slaHitRate),
    "travel_minutes" -> JsonValue.JsNumber(result.travelMinutes),
    "overtime_minutes" -> JsonValue.JsNumber(result.overtimeMinutes),
    "churn_count" -> JsonValue.JsNumber(result.churnCount),
    "unscheduled_jobs" -> JsonValue.JsNumber(result.unscheduledJobs),
    "solve_duration_ms" -> JsonValue.JsNumber(result.solveDurationMs),
    "assignments" -> JsonValue.arr(
      result.assignments.map(assignment =>
        JsonValue.obj(
          "job_id" -> JsonValue.JsString(assignment.jobId),
          "technician_id" -> JsonValue.JsString(assignment.technicianId),
          "scheduled_start" -> JsonValue.JsString(assignment.scheduledStart.toString),
          "scheduled_end" -> JsonValue.JsString(assignment.scheduledEnd.toString)
        )
      )*
    )
  )

  private def sum(assignments: Seq[SolverAssignment], key: String): BigDecimal =
    assignments.flatMap(_.costComponents.get(key)).sum

  private def elapsedMs(startNanos: Long): Long =
    ((System.nanoTime() - startNanos) / 1000000L).max(0L)

  private def sha256(value: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map("%02x".format(_))
      .mkString
}
