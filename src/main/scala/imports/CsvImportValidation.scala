package imports

import java.sql.Connection
import java.util.UUID

object CsvImportValidation {
  import CsvScalarValidation.*

  private val validStatuses = Set("active", "inactive", "on_leave")
  private val validLevels = Set("basic", "certified", "expert")
  private val validJobTypes = Set("repair", "install", "inspection", "emergency_callout")
  private val validPriorities = Set("low", "normal", "high", "emergency")
  private val validJobStatuses = Set(
    "draft",
    "ready",
    "queued",
    "scheduled",
    "dispatched",
    "completed",
    "cancelled",
    "unscheduled",
    "failed"
  )
  private val validTravelSources = Set("csv", "fallback_haversine", "manual")

  def validate(
      db: Connection,
      tenantId: UUID,
      kind: String,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache] = None
  ): Either[Vector[String], Unit] =
    kind match {
      case "skills"            => validateSkill(row)
      case "technicians"       => validateTechnician(row)
      case "technician_skills" => validateTechnicianSkill(db, tenantId, row, lookupCache)
      case "jobs"              => validateJob(db, tenantId, row, lookupCache)
      case "travel_matrix"     => validateTravelMatrix(row)
      case unsupported         => Left(Vector(s"unsupported import kind $unsupported"))
    }

  private def validateSkill(row: CsvRow): Either[Vector[String], Unit] =
    requireFields(row, "code", "name")

  private def validateTechnician(row: CsvRow): Either[Vector[String], Unit] = {
    val base = requireFieldErrors(row, "external_ref", "name", "home_lat", "home_lng", "status")
    val errors = base ++ coordinateErrors(row, "home_lat", "home_lng") ++ intPositiveErrors(
      row,
      "max_daily_minutes",
      optional = true
    ) ++ enumErrors(row, "status", validStatuses) ++ booleanErrors(row, "overtime_allowed")
    errorsToEither(errors)
  }

  private def validateTechnicianSkill(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Either[Vector[String], Unit] = {
    val base = requireFieldErrors(row, "technician_external_ref", "skill_code", "level") ++
      enumErrors(row, "level", validLevels)
    errorsToEither(base ++ technicianSkillReferenceErrors(db, tenantId, row, lookupCache))
  }

  private def validateJob(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Either[Vector[String], Unit] = {
    val skills = row.value("required_skills").toVector.flatMap(CsvImportFormat.splitSkills)
    val blockingErrors =
      jobBaseErrors(row) ++ jobCapabilityErrors(row.value("job_type"), skills.toSet)
    val errors = blockingErrors ++
      Option
        .when(blockingErrors.nonEmpty)(unknownJobSkillErrors(db, tenantId, row, lookupCache))
        .toVector
        .flatten
    errorsToEither(errors)
  }

  def jobDraftErrors(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache] = None
  ): Vector[String] =
    unknownJobSkillErrors(db, tenantId, row, lookupCache)

  private def unknownJobSkillErrors(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Vector[String] =
    row
      .value("required_skills")
      .toVector
      .flatMap(CsvImportFormat.splitSkills)
      .filterNot(code =>
        lookupCache
          .map(_.skillIdsByCode.contains(code))
          .getOrElse(CsvImportPersistence.existsBy(db, tenantId, "skills", "code", code))
      )
      .map(code => s"unknown skill $code")

  private def validateTravelMatrix(row: CsvRow): Either[Vector[String], Unit] = {
    val errors =
      requireFieldErrors(row, "origin_key", "destination_key", "travel_minutes", "source") ++
        intPositiveErrors(row, "travel_minutes", optional = false) ++
        decimalNonNegativeErrors(row, "distance_km") ++
        enumErrors(row, "source", validTravelSources) ++
        instantErrorsOptional(row, "observed_at")
    errorsToEither(errors)
  }

  private def technicianSkillReferenceErrors(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Vector[String] =
    Vector(
      row
        .value("technician_external_ref")
        .filterNot(ref =>
          lookupCache
            .map(_.technicianIdsByRef.contains(ref))
            .getOrElse(
              CsvImportPersistence.existsBy(db, tenantId, "technicians", "external_ref", ref)
            )
        )
        .map(ref => s"unknown technician $ref"),
      row
        .value("skill_code")
        .filterNot(code =>
          lookupCache
            .map(_.skillIdsByCode.contains(code))
            .getOrElse(CsvImportPersistence.existsBy(db, tenantId, "skills", "code", code))
        )
        .map(code => s"unknown skill $code")
    ).flatten

  private def jobBaseErrors(row: CsvRow): Vector[String] =
    requireFieldErrors(
      row,
      "external_ref",
      "job_type",
      "priority",
      "status",
      "lat",
      "lng",
      "duration_minutes",
      "sla_due_at",
      "required_skills"
    ) ++ coordinateErrors(row, "lat", "lng") ++
      intPositiveErrors(row, "duration_minutes", optional = false) ++
      enumErrors(row, "job_type", validJobTypes) ++ enumErrors(row, "priority", validPriorities) ++
      enumErrors(row, "status", validJobStatuses) ++ instantErrors(row, "sla_due_at")

  private def jobCapabilityErrors(jobType: Option[String], skills: Set[String]): Vector[String] =
    jobType.toVector.flatMap {
      case "emergency_callout" if !skills("emergency_response") =>
        Vector("emergency_callout requires emergency_response")
      case "install" if !skills("two_person") =>
        Vector("install requires two_person")
      case other if other != "emergency_callout" && skills("emergency_response") =>
        Vector(s"$other cannot require emergency_response")
      case other if other != "install" && skills("two_person") =>
        Vector(s"$other cannot require two_person")
      case _ => Vector.empty
    }
}
