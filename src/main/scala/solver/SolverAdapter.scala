package solver

import app.ErrorSanitizer
import com.google.ortools.Loader
import com.google.ortools.sat.{
  BoolVar,
  CpModel,
  CpSolver,
  CpSolverStatus,
  LinearArgument,
  LinearExpr
}
import constraints.*

import java.time.Instant
import scala.util.control.NonFatal

trait SolverAdapter {
  def solve(model: ConstraintModel, options: SolveOptions): SolverResult
}

final case class SolveOptions(timeoutSeconds: Int)

enum SolverStatus {
  case Feasible, PartiallyFeasible, Infeasible, Timeout
}

final case class SolverAssignment(
    jobId: String,
    technicianId: String,
    scheduledStart: Instant,
    scheduledEnd: Instant,
    costComponents: Map[String, BigDecimal]
)

final case class SolverUnscheduled(jobId: String, reasonCode: String, details: String)
final case class ScoreSummary(components: Map[String, BigDecimal], total: BigDecimal)
final case class SolverTrace(vendor: String, details: Map[String, String])

final case class SolverResult(
    status: SolverStatus,
    assignments: Seq[SolverAssignment],
    unscheduled: Seq[SolverUnscheduled],
    scoreSummary: ScoreSummary,
    trace: SolverTrace
)

final case class DeterministicSolverAdapter() extends SolverAdapter {
  override def solve(model: ConstraintModel, options: SolveOptions): SolverResult = {
    if (options.timeoutSeconds <= 0) return SolverScheduling.timeoutResult(model, options)

    val deadlineNanos =
      System.nanoTime() + (options.timeoutSeconds.toLong.min(86400L) * 1_000_000_000L)
    val technicianById = model.technicians.map(technician => technician.id -> technician).toMap
    val sortedJobs = model.jobs.sortBy(job => (job.priority.rank, job.externalRef))

    var state = SolverScheduling.ScheduleState.empty
    var timedOut = false
    val iterator = sortedJobs.iterator
    while (iterator.hasNext && !timedOut) {
      val job = iterator.next()
      if (System.nanoTime() - deadlineNanos > 0L) {
        timedOut = true
        val remaining = (Iterator.single(job) ++ iterator).map { skipped =>
          SolverUnscheduled(
            skipped.id,
            "solver_timeout",
            "solver timeout budget was exhausted during deterministic scheduling"
          )
        }.toVector
        state = state.copy(unscheduled = state.unscheduled ++ remaining)
      } else {
        state = SolverScheduling.appendJob(model, state, job, technicianById)
      }
    }

    SolverResult(
      status =
        if (timedOut) SolverStatus.Timeout
        else SolverScheduling.statusFor(state.assignments, state.unscheduled),
      assignments = state.assignments,
      unscheduled = state.unscheduled,
      scoreSummary = SolverScheduling.score(state.assignments),
      trace = SolverTrace(
        vendor = "deterministic-scala",
        details = Map(
          "interface" -> "solver.SolverAdapter",
          "timeout_seconds" -> options.timeoutSeconds.toString,
          "timeout_triggered" -> timedOut.toString,
          "strategy" -> "deterministic_vendor_neutral_min_cost_sequence",
          "or_tools_invoked" -> "false"
        )
      )
    )
  }
}

final case class OrToolsSolverAdapter(fallback: SolverAdapter = DeterministicSolverAdapter())
    extends SolverAdapter {
  override def solve(model: ConstraintModel, options: SolveOptions): SolverResult = {
    if (options.timeoutSeconds <= 0) return SolverScheduling.timeoutResult(model, options)

    try {
      Loader.loadNativeLibraries()
      solveWithCpSat(model, options)
    } catch {
      case error: LinkageError =>
        fallbackWithTrace(model, options, error)
      case NonFatal(error) =>
        fallbackWithTrace(model, options, error)
    }
  }

  private def fallbackWithTrace(
      model: ConstraintModel,
      options: SolveOptions,
      error: Throwable
  ): SolverResult = {
    val fallbackResult = fallback.solve(model, options)
    fallbackResult.copy(
      trace = SolverTrace(
        vendor = fallbackResult.trace.vendor,
        details = fallbackResult.trace.details ++ Map(
          "or_tools_invoked" -> "false",
          "fallback_used" -> "true",
          "fallback_reason" -> error.getClass.getSimpleName,
          "fallback_message" -> ErrorSanitizer.sanitizeThrowable(
            error,
            fallback = error.getClass.getSimpleName
          )
        )
      )
    )
  }

  private def solveWithCpSat(model: ConstraintModel, options: SolveOptions): SolverResult = {
    val cp = new CpModel()
    val sortedJobs = model.jobs.sortBy(job => (job.priority.rank, job.externalRef))
    val sortedTechnicians = model.technicians.sortBy(_.externalRef)
    val technicianById = sortedTechnicians.map(technician => technician.id -> technician).toMap
    val jobIndex = sortedJobs.zipWithIndex.map { case (job, index) => job.id -> index }.toMap
    val technicianIndex = sortedTechnicians.zipWithIndex.map { case (technician, index) =>
      technician.id -> index
    }.toMap

    val decisions = sortedJobs.flatMap { job =>
      eligibleTechnicianIds(model, job).flatMap { technicianId =>
        for {
          technician <- technicianById.get(technicianId)
          cost <- model.costs.getOrElse(job.id, Map.empty).get(technicianId)
        } yield Decision(job, technician, cost, cp.newBoolVar(s"assign_${job.id}_$technicianId"))
      }
    }

    val solveStartNanos = System.nanoTime()
    val decisionsByJob = decisions.groupBy(_.job.id)
    val decisionsByTechnician = decisions.groupBy(_.technician.id)
    sortedJobs.foreach { job =>
      val jobDecisions = decisionsByJob.getOrElse(job.id, Seq.empty)
      val vars = jobDecisions.map(_.variable)
      if (vars.nonEmpty) {
        val _ = cp.addLessOrEqual(LinearExpr.sum(linearArgs(vars)), 1)
      }
      model.hardConstraints.frozenAssignments.get(job.id).foreach { technicianId =>
        jobDecisions
          .find(_.technician.id == technicianId)
          .foreach(decision => { val _ = cp.addEquality(decision.variable, 1) })
      }
    }

    val windowMinutes = java.time.Duration
      .between(model.planningWindow.start, model.planningWindow.end)
      .toMinutes
      .toInt
      .max(0)
    sortedTechnicians.foreach { technician =>
      val techDecisions = decisionsByTechnician.getOrElse(technician.id, Seq.empty)
      if (techDecisions.nonEmpty) {
        val vars = linearArgs(techDecisions.map(_.variable))
        val durations = techDecisions.map(_.job.durationMinutes.toLong).toArray
        if (!technician.overtimeAllowed) {
          val _ = cp.addLessOrEqual(
            LinearExpr.weightedSum(vars, durations),
            technician.maxDailyMinutes.toLong
          )
        }
        val _ = cp.addLessOrEqual(LinearExpr.weightedSum(vars, durations), windowMinutes.toLong)
      }
    }

    if (decisions.nonEmpty) {
      val vars = linearArgs(decisions.map(_.variable))
      val deterministicAssignmentCount = fallback.solve(model, options).assignments.size
      if (deterministicAssignmentCount > 0) {
        val _ = cp.addGreaterOrEqual(LinearExpr.sum(vars), deterministicAssignmentCount.toLong)
      }
      val coeffs = decisions.map { decision =>
        val assignmentReward = 1_000_000L - (decision.job.priority.rank.toLong * 10_000L)
        val cost = (decision.cost.total * BigDecimal(100))
          .setScale(0, BigDecimal.RoundingMode.HALF_UP)
          .toLong
        assignmentReward - cost - jobIndex(decision.job.id).toLong * 100L -
          technicianIndex(decision.technician.id).toLong
      }.toArray
      cp.maximize(LinearExpr.weightedSum(vars, coeffs))
    }

    val elapsedSeconds = (System.nanoTime() - solveStartNanos).toDouble / 1_000_000_000.0
    val remainingSeconds = options.timeoutSeconds.toDouble - elapsedSeconds
    if (remainingSeconds <= 0.0) {
      return SolverResult(
        status = SolverStatus.Timeout,
        assignments = Seq.empty,
        unscheduled = sortedJobs.map(job =>
          SolverUnscheduled(
            job.id,
            "solver_timeout",
            "OR-Tools CP-SAT budget expired before search started"
          )
        ),
        scoreSummary = ScoreSummary(Map.empty, BigDecimal(0)),
        trace = SolverTrace(
          vendor = "google-or-tools-cp-sat",
          details = Map(
            "or_tools_invoked" -> "true",
            "fallback_used" -> "false",
            "timeout_triggered" -> "true",
            "cp_sat_status" -> "TIMEOUT_BEFORE_SEARCH"
          )
        )
      )
    }

    val solver = new CpSolver()
    solver.getParameters
      .setMaxTimeInSeconds(remainingSeconds.max(0.05))
      .setNumSearchWorkers(1)
      .setRandomSeed(42)
    val status = solver.solve(cp)

    status match {
      case CpSolverStatus.OPTIMAL | CpSolverStatus.FEASIBLE =>
        val selected = decisions.filter(decision => solver.value(decision.variable) == 1L)
        val schedule = scheduleSelected(model, selected)
        SolverResult(
          status = SolverScheduling.statusFor(schedule.assignments, schedule.unscheduled),
          assignments = schedule.assignments,
          unscheduled = schedule.unscheduled,
          scoreSummary = SolverScheduling.score(schedule.assignments),
          trace = SolverTrace(
            vendor = "google-or-tools-cp-sat",
            details = Map(
              "interface" -> "solver.SolverAdapter",
              "timeout_seconds" -> options.timeoutSeconds.toString,
              "timeout_triggered" -> "false",
              "strategy" -> "or_tools_cp_sat_assignment_selection_then_deterministic_sequence",
              "or_tools_invoked" -> "true",
              "fallback_used" -> "false",
              "cp_sat_status" -> status.toString,
              "decision_count" -> decisions.size.toString
            )
          )
        )
      case CpSolverStatus.INFEASIBLE | CpSolverStatus.MODEL_INVALID =>
        val unscheduled = sortedJobs.map(job => SolverScheduling.unscheduledFor(model, job.id))
        SolverResult(
          status = SolverStatus.Infeasible,
          assignments = Seq.empty,
          unscheduled = unscheduled,
          scoreSummary = ScoreSummary(Map.empty, BigDecimal(0)),
          trace = SolverTrace(
            vendor = "google-or-tools-cp-sat",
            details = Map(
              "or_tools_invoked" -> "true",
              "fallback_used" -> "false",
              "cp_sat_status" -> status.toString
            )
          )
        )
      case _ =>
        SolverResult(
          status = SolverStatus.Timeout,
          assignments = Seq.empty,
          unscheduled = sortedJobs.map(job =>
            SolverUnscheduled(
              job.id,
              "solver_timeout",
              "OR-Tools CP-SAT did not return a feasible assignment within the solve budget"
            )
          ),
          scoreSummary = ScoreSummary(Map.empty, BigDecimal(0)),
          trace = SolverTrace(
            vendor = "google-or-tools-cp-sat",
            details = Map(
              "or_tools_invoked" -> "true",
              "fallback_used" -> "false",
              "timeout_triggered" -> "true",
              "cp_sat_status" -> status.toString
            )
          )
        )
    }
  }

  private def linearArgs(vars: Seq[BoolVar]): Array[LinearArgument] =
    vars.map(variable => variable: LinearArgument).toArray

  private final case class Decision(
      job: ModeledJob,
      technician: ModeledTechnician,
      cost: CandidateCost,
      variable: BoolVar
  )

  private def eligibleTechnicianIds(model: ConstraintModel, job: ModeledJob): Seq[String] = {
    val frozenTechnician = model.hardConstraints.frozenAssignments.get(job.id)
    model.eligibility
      .get(job.id)
      .map(_.eligibleTechnicianIds)
      .getOrElse(Seq.empty)
      .filter(technicianId => frozenTechnician.forall(_ == technicianId))
  }

  private def scheduleSelected(
      model: ConstraintModel,
      selected: Seq[Decision]
  ): SolverScheduling.ScheduleState = {
    val selectedByJob = selected.map(decision => decision.job.id -> decision).toMap
    model.jobs
      .sortBy(job => (job.priority.rank, job.externalRef))
      .foldLeft(SolverScheduling.ScheduleState.empty) { case (state, job) =>
        selectedByJob.get(job.id) match {
          case Some(decision) =>
            SolverScheduling.appendSelected(model, state, job, decision.technician, decision.cost)
          case None =>
            state.copy(unscheduled =
              state.unscheduled :+ SolverScheduling.unscheduledFor(model, job.id)
            )
        }
      }
  }
}

object SolverScheduling {
  final case class ScheduleState(
      assignments: Vector[SolverAssignment],
      unscheduled: Vector[SolverUnscheduled],
      technicianLoadMinutes: Map[String, Int],
      technicianAvailableAt: Map[String, Instant]
  )

  object ScheduleState {
    val empty: ScheduleState = ScheduleState(Vector.empty, Vector.empty, Map.empty, Map.empty)
  }

  final case class Candidate(
      technician: ModeledTechnician,
      cost: CandidateCost,
      scheduledStart: Instant,
      scheduledEnd: Instant,
      loadAfterAssignment: Int
  )

  def timeoutResult(model: ConstraintModel, options: SolveOptions): SolverResult =
    SolverResult(
      status = SolverStatus.Timeout,
      assignments = Seq.empty,
      unscheduled = model.jobs.map(job =>
        SolverUnscheduled(
          job.id,
          "solver_timeout",
          "solver timeout budget was exhausted before deterministic scheduling started"
        )
      ),
      scoreSummary = ScoreSummary(components = Map.empty, total = BigDecimal(0)),
      trace = SolverTrace(
        vendor = "deterministic-scala",
        details = Map(
          "interface" -> "solver.SolverAdapter",
          "timeout_seconds" -> options.timeoutSeconds.toString,
          "timeout_triggered" -> "true",
          "strategy" -> "deterministic_vendor_neutral_min_cost_sequence",
          "or_tools_invoked" -> "false"
        )
      )
    )

  def appendJob(model: ConstraintModel, state: ScheduleState, job: ModeledJob): ScheduleState =
    appendJob(
      model,
      state,
      job,
      model.technicians.map(technician => technician.id -> technician).toMap
    )

  def appendJob(
      model: ConstraintModel,
      state: ScheduleState,
      job: ModeledJob,
      technicianById: Map[String, ModeledTechnician]
  ): ScheduleState = {
    val candidates = rankedCandidates(model, state, job, technicianById)
    val capacityEligible = candidates.filter(candidate =>
      fitsCapacity(candidate.technician, candidate.loadAfterAssignment)
    )
    val windowEligible =
      capacityEligible.filterNot(_.scheduledEnd.isAfter(model.planningWindow.end))

    windowEligible.headOption match {
      case Some(candidate) =>
        appendAssignment(
          state,
          job.id,
          candidate.technician.id,
          candidate.scheduledStart,
          candidate.scheduledEnd,
          candidate.cost,
          job.durationMinutes
        )
      case None =>
        val unscheduled =
          if (candidates.nonEmpty && capacityEligible.isEmpty)
            SolverUnscheduled(
              job.id,
              "capacity_exceeded",
              "all eligible technicians exceed capacity"
            )
          else if (capacityEligible.nonEmpty)
            SolverUnscheduled(
              job.id,
              "outside_planning_window",
              s"assignment would finish after ${model.planningWindow.end}"
            )
          else unscheduledFor(model, job.id)
        state.copy(unscheduled = state.unscheduled :+ unscheduled)
    }
  }

  def appendSelected(
      model: ConstraintModel,
      state: ScheduleState,
      job: ModeledJob,
      technician: ModeledTechnician,
      cost: CandidateCost
  ): ScheduleState = {
    val scheduledStart =
      state.technicianAvailableAt.getOrElse(technician.id, model.planningWindow.start)
    val scheduledEnd = scheduledStart.plusSeconds(job.durationMinutes.toLong * 60L)
    val loadAfterAssignment =
      state.technicianLoadMinutes.getOrElse(technician.id, 0) + job.durationMinutes
    if (!fitsCapacity(technician, loadAfterAssignment))
      state.copy(unscheduled =
        state.unscheduled :+ SolverUnscheduled(
          job.id,
          "capacity_exceeded",
          "selected OR-Tools assignment exceeds capacity after sequencing"
        )
      )
    else if (scheduledEnd.isAfter(model.planningWindow.end))
      state.copy(unscheduled =
        state.unscheduled :+ SolverUnscheduled(
          job.id,
          "outside_planning_window",
          s"selected OR-Tools assignment would finish after ${model.planningWindow.end}"
        )
      )
    else
      appendAssignment(
        state,
        job.id,
        technician.id,
        scheduledStart,
        scheduledEnd,
        cost,
        job.durationMinutes
      )
  }

  def unscheduledFor(model: ConstraintModel, jobId: String): SolverUnscheduled =
    model.infeasibleJobs
      .get(jobId)
      .map(infeasible => SolverUnscheduled(jobId, infeasible.reasonCode, infeasible.details))
      .getOrElse(
        SolverUnscheduled(jobId, "no_assignment_selected", "no feasible assignment selected")
      )

  def statusFor(
      assignments: Seq[SolverAssignment],
      unscheduled: Seq[SolverUnscheduled]
  ): SolverStatus =
    (assignments.nonEmpty, unscheduled.nonEmpty) match {
      case (true, true)   => SolverStatus.PartiallyFeasible
      case (true, false)  => SolverStatus.Feasible
      case (false, true)  => SolverStatus.Infeasible
      case (false, false) => SolverStatus.Infeasible
    }

  def score(assignments: Seq[SolverAssignment]): ScoreSummary = {
    val components = assignments
      .flatMap(_.costComponents)
      .groupMapReduce(_._1)(_._2)(_ + _)
    ScoreSummary(components = components, total = components.values.sum)
  }

  private def rankedCandidates(
      model: ConstraintModel,
      state: ScheduleState,
      job: ModeledJob,
      technicianById: Map[String, ModeledTechnician]
  ): Seq[Candidate] = {
    val hardFrozenTechnician = model.hardConstraints.frozenAssignments.get(job.id)
    val eligibleIds = model.eligibility
      .get(job.id)
      .map(_.eligibleTechnicianIds)
      .getOrElse(Seq.empty)
      .filter(technicianId => hardFrozenTechnician.forall(_ == technicianId))

    eligibleIds
      .flatMap { technicianId =>
        for {
          technician <- technicianById.get(technicianId)
          cost <- model.costs.getOrElse(job.id, Map.empty).get(technicianId)
        } yield {
          val scheduledStart =
            state.technicianAvailableAt.getOrElse(technician.id, model.planningWindow.start)
          val scheduledEnd = scheduledStart.plusSeconds(job.durationMinutes.toLong * 60L)
          val loadAfterAssignment =
            state.technicianLoadMinutes.getOrElse(technician.id, 0) + job.durationMinutes
          Candidate(technician, cost, scheduledStart, scheduledEnd, loadAfterAssignment)
        }
      }
      .sortBy(candidate => (candidate.cost.total, candidate.technician.id))
  }

  private def appendAssignment(
      state: ScheduleState,
      jobId: String,
      technicianId: String,
      scheduledStart: Instant,
      scheduledEnd: Instant,
      cost: CandidateCost,
      durationMinutes: Int
  ): ScheduleState = {
    val assignment = SolverAssignment(
      jobId = jobId,
      technicianId = technicianId,
      scheduledStart = scheduledStart,
      scheduledEnd = scheduledEnd,
      costComponents = cost.components
    )
    state.copy(
      assignments = state.assignments :+ assignment,
      technicianLoadMinutes = state.technicianLoadMinutes +
        (technicianId -> (state.technicianLoadMinutes
          .getOrElse(technicianId, 0) + durationMinutes)),
      technicianAvailableAt = state.technicianAvailableAt + (technicianId -> scheduledEnd)
    )
  }

  private def fitsCapacity(technician: ModeledTechnician, loadAfterAssignment: Int): Boolean =
    technician.overtimeAllowed || loadAfterAssignment <= technician.maxDailyMinutes
}
