package constraints

import json.JsonValue
import travel.{TravelMatrix, TravelPoint, TravelWarning}

import java.time.Instant

object StableId {
  def job(externalRef: String): String = s"job:$externalRef"
  def technician(externalRef: String): String = s"tech:$externalRef"
}

enum JobType(val wireValue: String) {
  case Repair extends JobType("repair")
  case Install extends JobType("install")
  case Inspection extends JobType("inspection")
  case EmergencyCallout extends JobType("emergency_callout")
}

enum JobPriority(val wireValue: String, val rank: Int) {
  case Emergency extends JobPriority("emergency", 0)
  case High extends JobPriority("high", 1)
  case Normal extends JobPriority("normal", 2)
  case Low extends JobPriority("low", 3)
}

enum FrozenAssignmentStatus(val wireValue: String) {
  case Accepted extends FrozenAssignmentStatus("accepted")
  case Completed extends FrozenAssignmentStatus("completed")
  case Frozen extends FrozenAssignmentStatus("frozen")
}

final case class PlanningWindow(start: Instant, end: Instant)

final case class ConstraintJob(
    externalRef: String,
    jobType: JobType,
    priority: JobPriority,
    requiredSkills: Set[String],
    location: TravelPoint,
    durationMinutes: Int,
    slaDueAt: Instant
)

final case class ConstraintTechnician(
    externalRef: String,
    skills: Set[String],
    home: TravelPoint,
    maxDailyMinutes: Int,
    overtimeAllowed: Boolean,
    active: Boolean
)

final case class FrozenAssignment(
    jobExternalRef: String,
    technicianExternalRef: String,
    scheduledStart: Instant,
    scheduledEnd: Instant,
    status: FrozenAssignmentStatus
) {
  def durationMinutes: Int =
    java.time.Duration.between(scheduledStart, scheduledEnd).toMinutes.toInt.max(0)
}

final case class ObjectiveWeights(
    slaLateness: BigDecimal,
    emergencyLateness: BigDecimal,
    travelMinute: BigDecimal,
    overtimeMinute: BigDecimal,
    idleMinute: BigDecimal,
    churnMove: BigDecimal
)

object ObjectiveWeights {
  val default: ObjectiveWeights = ObjectiveWeights(
    slaLateness = BigDecimal(100),
    emergencyLateness = BigDecimal(500),
    travelMinute = BigDecimal(1),
    overtimeMinute = BigDecimal(5),
    idleMinute = BigDecimal(1),
    churnMove = BigDecimal(25)
  )
}

final case class ConstraintInput(
    planningWindow: PlanningWindow,
    jobs: Seq[ConstraintJob],
    technicians: Seq[ConstraintTechnician],
    travelMatrix: TravelMatrix,
    frozenAssignments: Seq[FrozenAssignment],
    objectiveWeights: ObjectiveWeights
)

final case class ModeledJob(
    id: String,
    externalRef: String,
    jobType: JobType,
    priority: JobPriority,
    requiredCapabilities: Set[String],
    durationMinutes: Int,
    slaDueAt: Instant
)

final case class ModeledTechnician(
    id: String,
    externalRef: String,
    skills: Set[String],
    maxDailyMinutes: Int,
    overtimeAllowed: Boolean
)

final case class RejectedTechnician(technicianId: String, reasonCode: String, details: String)
final case class Eligibility(eligibleTechnicianIds: Seq[String], rejected: Seq[RejectedTechnician])
final case class InfeasibleJob(jobId: String, reasonCode: String, details: String)
final case class HardConstraints(
    frozenAssignments: Map[String, String],
    ignoredFrozenAssignments: Map[String, String] = Map.empty
)
final case class CandidateCost(components: Map[String, BigDecimal], total: BigDecimal)

final case class ConstraintModel(
    planningWindow: PlanningWindow,
    jobs: Seq[ModeledJob],
    technicians: Seq[ModeledTechnician],
    eligibility: Map[String, Eligibility],
    hardConstraints: HardConstraints,
    costs: Map[String, Map[String, CandidateCost]],
    infeasibleJobs: Map[String, InfeasibleJob],
    warnings: Seq[TravelWarning],
    objectiveWeights: ObjectiveWeights,
    snapshot: JsonValue.JsObject
)
