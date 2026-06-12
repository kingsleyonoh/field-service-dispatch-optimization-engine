package constraints

import json.JsonValue
import travel.{TravelLeg, TravelWarning}

import java.time.Duration

object ConstraintBuilder {
  def build(input: ConstraintInput): ConstraintModel = {
    val activeTechnicians = input.technicians.filter(_.active).sortBy(_.externalRef)
    val sortedJobs = input.jobs.sortBy(_.externalRef)
    val (windowFrozenAssignments, ignoredFrozenAssignments) = input.frozenAssignments.partition(
      overlapsPlanningWindow(input.planningWindow, _)
    )
    val frozenByJob = windowFrozenAssignments.map(frozen => frozen.jobExternalRef -> frozen).toMap
    val frozenHardConstraints = frozenByJob.map { case (jobExternalRef, frozen) =>
      StableId.job(jobExternalRef) -> StableId.technician(frozen.technicianExternalRef)
    }
    val ignoredFrozenConstraints = ignoredFrozenAssignments
      .map(frozen =>
        StableId.job(frozen.jobExternalRef) -> StableId.technician(frozen.technicianExternalRef)
      )
      .toMap
    val frozenLoadByTechnician = windowFrozenAssignments
      .groupMap(_.technicianExternalRef)(_.durationMinutes)
      .view
      .mapValues(_.sum)
      .toMap

    val modeledJobs = sortedJobs.map(toModeledJob)
    val modeledTechnicians = activeTechnicians.map(toModeledTechnician)
    val buildState = sortedJobs.foldLeft(BuildState.empty) { case (state, job) =>
      appendJob(input, activeTechnicians, frozenByJob, frozenLoadByTechnician, state, job)
    }

    ConstraintModel(
      planningWindow = input.planningWindow,
      jobs = modeledJobs,
      technicians = modeledTechnicians,
      eligibility = buildState.eligibility,
      hardConstraints = HardConstraints(frozenHardConstraints, ignoredFrozenConstraints),
      costs = buildState.costs,
      infeasibleJobs = buildState.infeasibleJobs,
      warnings = buildState.warnings,
      objectiveWeights = input.objectiveWeights,
      snapshot = snapshot(
        input,
        modeledJobs,
        modeledTechnicians,
        frozenHardConstraints,
        ignoredFrozenConstraints
      )
    )
  }

  private final case class BuildState(
      eligibility: Map[String, Eligibility],
      costs: Map[String, Map[String, CandidateCost]],
      infeasibleJobs: Map[String, InfeasibleJob],
      warnings: Vector[TravelWarning]
  )

  private object BuildState {
    val empty: BuildState = BuildState(Map.empty, Map.empty, Map.empty, Vector.empty)
  }

  private def appendJob(
      input: ConstraintInput,
      activeTechnicians: Seq[ConstraintTechnician],
      frozenByJob: Map[String, FrozenAssignment],
      frozenLoadByTechnician: Map[String, Int],
      state: BuildState,
      job: ConstraintJob
  ): BuildState = {
    val jobId = StableId.job(job.externalRef)
    val requiredCapabilities = capabilitiesFor(job)
    val frozen = frozenByJob.get(job.externalRef)
    val candidates = activeTechnicians.map { technician =>
      candidate(input, frozenLoadByTechnician, job, requiredCapabilities, frozen, technician)
    }
    val eligible = candidates.collect { case CandidateDecision.Eligible(technicianId, _, _) =>
      technicianId
    }.sorted
    val rejected = candidates
      .collect { case CandidateDecision.Rejected(rejection) => rejection }
      .sortBy(_.technicianId)
    val candidateCosts = candidates.collect {
      case CandidateDecision.Eligible(technicianId, cost, _) => technicianId -> cost
    }.toMap
    val infeasible = Option.when(eligible.isEmpty) {
      val details =
        if activeTechnicians.isEmpty then "zero active technicians"
        else requiredCapabilities.toVector.sorted.mkString("missing one of: ", ",", "")
      jobId -> InfeasibleJob(jobId, "no_eligible_technician", details)
    }
    val warnings = candidates
      .collect { case CandidateDecision.Eligible(_, _, warnings) => warnings }
      .flatten
      .toVector

    state.copy(
      eligibility = state.eligibility + (jobId -> Eligibility(eligible, rejected)),
      costs = state.costs + (jobId -> candidateCosts),
      infeasibleJobs = state.infeasibleJobs ++ infeasible,
      warnings = state.warnings ++ warnings
    )
  }

  private enum CandidateDecision {
    case Eligible(technicianId: String, cost: CandidateCost, warnings: Vector[TravelWarning])
    case Rejected(rejection: RejectedTechnician)
  }

  private def candidate(
      input: ConstraintInput,
      frozenLoadByTechnician: Map[String, Int],
      job: ConstraintJob,
      requiredCapabilities: Set[String],
      frozen: Option[FrozenAssignment],
      technician: ConstraintTechnician
  ): CandidateDecision = {
    val jobId = StableId.job(job.externalRef)
    val technicianId = StableId.technician(technician.externalRef)
    val missing = requiredCapabilities.diff(technician.skills)
    val frozenTechnician = frozen.map(_.technicianExternalRef)
    val totalWorkMinutes =
      job.durationMinutes + frozenLoadByTechnician.getOrElse(technician.externalRef, 0)

    if missing.nonEmpty then
      CandidateDecision.Rejected(
        RejectedTechnician(
          technicianId,
          "missing_capability",
          missing.toVector.sorted.mkString(",")
        )
      )
    else if frozenTechnician.exists(_ != technician.externalRef) then
      CandidateDecision.Rejected(
        RejectedTechnician(
          technicianId,
          "frozen_assignment",
          s"$jobId is frozen to ${frozenTechnician.get}"
        )
      )
    else if totalWorkMinutes > technician.maxDailyMinutes && !technician.overtimeAllowed then
      CandidateDecision.Rejected(
        RejectedTechnician(
          technicianId,
          "capacity_exceeded",
          s"$totalWorkMinutes > ${technician.maxDailyMinutes}"
        )
      )
    else {
      val travel = input.travelMatrix.lookupAt(
        input.planningWindow.start,
        s"${technician.externalRef}-home",
        job.externalRef,
        technician.home,
        job.location
      )
      if frozen.isEmpty && endsAfterPlanningWindow(input, job, travel.leg) then
        CandidateDecision.Rejected(
          RejectedTechnician(
            technicianId,
            "outside_planning_window",
            s"$jobId cannot finish before ${input.planningWindow.end}"
          )
        )
      else
        CandidateDecision.Eligible(
          technicianId,
          costFor(input, job, technician, travel.leg, frozen, totalWorkMinutes),
          travel.warnings
        )
    }
  }

  private def costFor(
      input: ConstraintInput,
      job: ConstraintJob,
      technician: ConstraintTechnician,
      travel: TravelLeg,
      frozen: Option[FrozenAssignment],
      totalWorkMinutes: Int
  ): CandidateCost = {
    val scheduledStart = frozen.map(_.scheduledStart).getOrElse(input.planningWindow.start)
    val scheduledEnd =
      scheduledStart.plusSeconds(((travel.travelMinutes + job.durationMinutes) * 60).toLong)
    val latenessMinutes = Duration.between(job.slaDueAt, scheduledEnd).toMinutes.toInt.max(0)
    val overtimeMinutes = (totalWorkMinutes - technician.maxDailyMinutes).max(0)
    val idleMinutes =
      Duration.between(input.planningWindow.start, scheduledStart).toMinutes.toInt.max(0)
    val components = Map(
      "travel_minutes" -> BigDecimal(travel.travelMinutes),
      "sla_lateness_minutes" -> BigDecimal(latenessMinutes),
      "overtime_minutes" -> BigDecimal(overtimeMinutes),
      "idle_minutes" -> BigDecimal(idleMinutes),
      "churn_moves" -> BigDecimal(0)
    )
    val weights = input.objectiveWeights
    val latenessWeight =
      if job.priority == JobPriority.Emergency then weights.emergencyLateness
      else weights.slaLateness
    val total = components("travel_minutes") * weights.travelMinute +
      components("sla_lateness_minutes") * latenessWeight +
      components("overtime_minutes") * weights.overtimeMinute +
      components("idle_minutes") * weights.idleMinute +
      components("churn_moves") * weights.churnMove
    CandidateCost(components, total)
  }

  private def overlapsPlanningWindow(window: PlanningWindow, frozen: FrozenAssignment): Boolean =
    frozen.scheduledStart.isBefore(window.end) && frozen.scheduledEnd.isAfter(window.start)

  private def endsAfterPlanningWindow(
      input: ConstraintInput,
      job: ConstraintJob,
      travel: TravelLeg
  ): Boolean =
    input.planningWindow.start
      .plusSeconds((travel.travelMinutes + job.durationMinutes).toLong * 60L)
      .isAfter(input.planningWindow.end)

  private def toModeledJob(job: ConstraintJob): ModeledJob =
    ModeledJob(
      id = StableId.job(job.externalRef),
      externalRef = job.externalRef,
      jobType = job.jobType,
      priority = job.priority,
      requiredCapabilities = capabilitiesFor(job),
      durationMinutes = job.durationMinutes,
      slaDueAt = job.slaDueAt
    )

  private def toModeledTechnician(technician: ConstraintTechnician): ModeledTechnician =
    ModeledTechnician(
      id = StableId.technician(technician.externalRef),
      externalRef = technician.externalRef,
      skills = technician.skills,
      maxDailyMinutes = technician.maxDailyMinutes,
      overtimeAllowed = technician.overtimeAllowed
    )

  private def capabilitiesFor(job: ConstraintJob): Set[String] =
    job.requiredSkills ++ (job.jobType match {
      case JobType.Install          => Set("two_person")
      case JobType.EmergencyCallout => Set("emergency_response")
      case JobType.Repair           => Set.empty[String]
      case JobType.Inspection       => Set.empty[String]
    })

  private def snapshot(
      input: ConstraintInput,
      jobs: Seq[ModeledJob],
      technicians: Seq[ModeledTechnician],
      frozenHardConstraints: Map[String, String],
      ignoredFrozenConstraints: Map[String, String]
  ): JsonValue.JsObject = JsonValue.obj(
    "planning_window_start" -> JsonValue.JsString(input.planningWindow.start.toString),
    "planning_window_end" -> JsonValue.JsString(input.planningWindow.end.toString),
    "jobs" -> JsonValue.arr(
      jobs.map(job =>
        JsonValue.obj(
          "id" -> JsonValue.JsString(job.id),
          "external_ref" -> JsonValue.JsString(job.externalRef),
          "job_type" -> JsonValue.JsString(job.jobType.wireValue),
          "priority" -> JsonValue.JsString(job.priority.wireValue),
          "required_capabilities" -> JsonValue.arr(
            job.requiredCapabilities.toVector.sorted.map(JsonValue.JsString.apply)*
          )
        )
      )*
    ),
    "technicians" -> JsonValue.arr(
      technicians.map(technician =>
        JsonValue.obj(
          "id" -> JsonValue.JsString(technician.id),
          "external_ref" -> JsonValue.JsString(technician.externalRef),
          "skills" -> JsonValue.arr(
            technician.skills.toVector.sorted.map(JsonValue.JsString.apply)*
          )
        )
      )*
    ),
    "frozen_assignments" -> JsonValue.obj(
      frozenHardConstraints.toVector.sortBy(_._1).map { case (jobId, technicianId) =>
        jobId -> JsonValue.JsString(technicianId)
      }*
    ),
    "ignored_frozen_assignments" -> JsonValue.obj(
      ignoredFrozenConstraints.toVector.sortBy(_._1).map { case (jobId, technicianId) =>
        jobId -> JsonValue.JsString(technicianId)
      }*
    )
  )
}
