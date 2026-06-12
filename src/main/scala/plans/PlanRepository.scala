package plans

import auth.AuthenticatedTenant
import constraints.*
import json.JsonValue
import travel.{TravelMatrix, TravelMatrixEntry, TravelPoint, TravelSource}

import java.sql.Connection
import java.util.UUID

final case class PlanInputBundle(
    input: ConstraintInput,
    jobIdsByStableId: Map[String, UUID],
    technicianIdsByStableId: Map[String, UUID],
    jobExternalRefsByStableId: Map[String, String],
    technicianExternalRefsByStableId: Map[String, String]
)

object PlanRepository {
  def loadInput(
      db: Connection,
      authenticated: AuthenticatedTenant,
      window: PlanningWindow
  ): PlanInputBundle = {
    val tenantId = UUID.fromString(authenticated.tenant.id)
    val jobs = loadJobs(db, tenantId)
    val technicians = loadTechnicians(db, tenantId)
    val travel = loadTravel(db, tenantId)
    val frozen = loadFrozenAssignments(db, tenantId)
    val weights = ObjectiveWeights.default
    PlanInputBundle(
      input = ConstraintInput(
        window,
        jobs.map(_._2),
        technicians.map(_._2),
        TravelMatrix(travel),
        frozen,
        weights
      ),
      jobIdsByStableId = jobs.map { case (id, job) => StableId.job(job.externalRef) -> id }.toMap,
      technicianIdsByStableId = technicians.map { case (id, tech) =>
        StableId.technician(tech.externalRef) -> id
      }.toMap,
      jobExternalRefsByStableId = jobs.map { case (_, job) =>
        StableId.job(job.externalRef) -> job.externalRef
      }.toMap,
      technicianExternalRefsByStableId = technicians.map { case (_, tech) =>
        StableId.technician(tech.externalRef) -> tech.externalRef
      }.toMap
    )
  }

  def tenantSnapshot(authenticated: AuthenticatedTenant): JsonValue.JsObject = JsonValue.JsObject(
    authenticated.tenant.identity.snapshot.fields +
      ("tenant_id" -> JsonValue.JsString(authenticated.tenant.id)) +
      ("name" -> JsonValue.JsString(authenticated.tenant.name))
  )

  private def loadJobs(db: Connection, tenantId: UUID): Seq[(UUID, ConstraintJob)] = {
    val statement = db.prepareStatement(
      """select id, external_ref, job_type, priority, lat, lng, duration_minutes, sla_due_at, required_skills::text as skills
        |from jobs where tenant_id = ? and status = 'ready' order by external_ref""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          row.getObject("id", classOf[UUID]) -> ConstraintJob(
            externalRef = row.getString("external_ref"),
            jobType = jobType(row.getString("job_type")),
            priority = priority(row.getString("priority")),
            requiredSkills = jsonArrayStrings(row.getString("skills")),
            location = TravelPoint(
              BigDecimal(row.getBigDecimal("lat")),
              BigDecimal(row.getBigDecimal("lng"))
            ),
            durationMinutes = row.getInt("duration_minutes"),
            slaDueAt = row.getTimestamp("sla_due_at").toInstant
          )
        )
        .toVector
    } finally statement.close()
  }

  private def loadTechnicians(db: Connection, tenantId: UUID): Seq[(UUID, ConstraintTechnician)] = {
    val statement = db.prepareStatement(
      """select t.id, t.external_ref, t.home_lat, t.home_lng, t.max_daily_minutes, t.overtime_allowed, t.status,
        |coalesce(string_agg(s.code, ',' order by s.code) filter (where s.code is not null), '') as skills
        |from technicians t
        |left join technician_skills ts on ts.tenant_id = t.tenant_id and ts.technician_id = t.id
        |left join skills s on s.tenant_id = ts.tenant_id and s.id = ts.skill_id
        |where t.tenant_id = ?
        |group by t.id, t.external_ref, t.home_lat, t.home_lng, t.max_daily_minutes, t.overtime_allowed, t.status
        |order by t.external_ref""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          row.getObject("id", classOf[UUID]) -> ConstraintTechnician(
            externalRef = row.getString("external_ref"),
            skills = row.getString("skills").split(',').filter(_.nonEmpty).toSet,
            home = TravelPoint(
              BigDecimal(row.getBigDecimal("home_lat")),
              BigDecimal(row.getBigDecimal("home_lng"))
            ),
            maxDailyMinutes = row.getInt("max_daily_minutes"),
            overtimeAllowed = row.getBoolean("overtime_allowed"),
            active = row.getString("status") == "active"
          )
        )
        .toVector
    } finally statement.close()
  }

  private def loadTravel(db: Connection, tenantId: UUID): Seq[TravelMatrixEntry] = {
    val statement = db.prepareStatement(
      """select origin_key, destination_key, travel_minutes, distance_km, source, observed_at
        |from travel_matrix_entries where tenant_id = ? order by origin_key, destination_key""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          TravelMatrixEntry(
            originKey = row.getString("origin_key"),
            destinationKey = row.getString("destination_key"),
            travelMinutes = row.getInt("travel_minutes"),
            distanceKm = Option(row.getBigDecimal("distance_km")).map(BigDecimal(_)),
            source = travelSource(row.getString("source")),
            observedAt = row.getTimestamp("observed_at").toInstant
          )
        )
        .toVector
    } finally statement.close()
  }

  private def loadFrozenAssignments(db: Connection, tenantId: UUID): Seq[FrozenAssignment] = {
    val statement = db.prepareStatement(
      """select j.external_ref as job_ref, t.external_ref as tech_ref, a.scheduled_start, a.scheduled_end, a.status
        |from assignments a
        |join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |join technicians t on t.tenant_id = a.tenant_id and t.id = a.technician_id
        |where a.tenant_id = ? and a.status in ('accepted', 'completed')
        |and a.scheduled_start is not null and a.scheduled_end is not null""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          FrozenAssignment(
            row.getString("job_ref"),
            row.getString("tech_ref"),
            row.getTimestamp("scheduled_start").toInstant,
            row.getTimestamp("scheduled_end").toInstant,
            if row.getString("status") == "completed" then FrozenAssignmentStatus.Completed
            else FrozenAssignmentStatus.Accepted
          )
        )
        .toVector
    } finally statement.close()
  }

  private def jsonArrayStrings(json: String): Set[String] = {
    val pattern = "\"((?:\\.|[^\"])*)\"".r
    pattern.findAllMatchIn(Option(json).getOrElse("[]")).map(_.group(1).replace("\\\"", "\"")).toSet
  }

  private def jobType(value: String): JobType = JobType.values.find(_.wireValue == value).get
  private def priority(value: String): JobPriority =
    JobPriority.values.find(_.wireValue == value).get
  private def travelSource(value: String): TravelSource =
    TravelSource.values.find(_.wireValue == value).getOrElse(TravelSource.Manual)
}
