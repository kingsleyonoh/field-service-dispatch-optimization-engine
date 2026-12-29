package replay

import constraints.*
import solver.{
  ScoreSummary,
  SolverAssignment,
  SolverResult,
  SolverStatus,
  SolverTrace,
  SolverUnscheduled
}

object GreedyBaseline {
  def solve(model: ConstraintModel): SolverResult = {
    val orderedJobs = model.jobs.sortBy(job => (job.priority.rank, job.slaDueAt, job.id))
    val techniciansById = model.technicians.map(technician => technician.id -> technician).toMap
    val initial = GreedyState(Vector.empty, Vector.empty, Map.empty, Map.empty)
    val finalState =
      orderedJobs.foldLeft(initial)((state, job) => append(model, techniciansById, state, job))
    val status = (finalState.assignments.nonEmpty, finalState.unscheduled.nonEmpty) match {
      case (true, true)   => SolverStatus.PartiallyFeasible
      case (true, false)  => SolverStatus.Feasible
      case (false, true)  => SolverStatus.Infeasible
      case (false, false) => SolverStatus.Infeasible
    }
    val components =
      finalState.assignments.flatMap(_.costComponents).groupMapReduce(_._1)(_._2)(_ + _)
    SolverResult(
      status,
      finalState.assignments,
      finalState.unscheduled,
      ScoreSummary(components, components.values.sum),
      SolverTrace("greedy_baseline", Map("strategy" -> "priority_sla_nearest_eligible"))
    )
  }

  private final case class GreedyState(
      assignments: Vector[SolverAssignment],
      unscheduled: Vector[SolverUnscheduled],
      loadMinutes: Map[String, Int],
      availableAt: Map[String, java.time.Instant]
  )

  private def append(
      model: ConstraintModel,
      technicians: Map[String, ModeledTechnician],
      state: GreedyState,
      job: ModeledJob
  ): GreedyState = {
    val frozen = model.hardConstraints.frozenAssignments.get(job.id)
    val eligible = model.eligibility
      .get(job.id)
      .map(_.eligibleTechnicianIds)
      .getOrElse(Seq.empty)
      .filter(id => frozen.forall(_ == id))

    val ranked = eligible
      .flatMap(id =>
        technicians.get(id).flatMap(tech => model.costs(job.id).get(id).map(tech -> _))
      )
      .map { case (tech, cost) =>
        val start = state.availableAt.getOrElse(tech.id, model.planningWindow.start)
        val end = start.plusSeconds(job.durationMinutes.toLong * 60L)
        val load = state.loadMinutes.getOrElse(tech.id, 0) + job.durationMinutes
        (tech, cost, start, end, load)
      }
      .filter { case (tech, _, _, end, load) =>
        (tech.overtimeAllowed || load <= tech.maxDailyMinutes) && !end.isAfter(
          model.planningWindow.end
        )
      }
      .sortBy { case (tech, cost, _, _, _) =>
        (cost.components.getOrElse("travel_minutes", BigDecimal(0)), tech.id)
      }

    ranked.headOption match {
      case Some((tech, cost, start, end, load)) =>
        state.copy(
          assignments =
            state.assignments :+ SolverAssignment(job.id, tech.id, start, end, cost.components),
          loadMinutes = state.loadMinutes + (tech.id -> load),
          availableAt = state.availableAt + (tech.id -> end)
        )
      case None =>
        val unscheduled = model.infeasibleJobs
          .get(job.id)
          .map(job => SolverUnscheduled(job.jobId, job.reasonCode, job.details))
          .getOrElse(
            SolverUnscheduled(
              job.id,
              "no_assignment_selected",
              "no feasible greedy assignment selected"
            )
          )
        state.copy(unscheduled = state.unscheduled :+ unscheduled)
    }
  }
}
