package imports

import app.ErrorSanitizer

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID

object CsvImportWrites {
  def upsertSkill(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] =
    execute(
      db,
      """insert into skills (id, tenant_id, code, name) values (?, ?, ?, ?)
        |on conflict (tenant_id, code) do update set name = excluded.name, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      row.required("code"),
      row.required("name")
    )

  def upsertTechnician(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] =
    execute(
      db,
      """insert into technicians (id, tenant_id, external_ref, name, home_lat, home_lng, max_daily_minutes, overtime_allowed, status)
        |values (?, ?, ?, ?, ?, ?, ?, ?, ?)
        |on conflict (tenant_id, external_ref) do update set name = excluded.name, home_lat = excluded.home_lat,
        |home_lng = excluded.home_lng, max_daily_minutes = excluded.max_daily_minutes,
        |overtime_allowed = excluded.overtime_allowed, status = excluded.status, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      row.required("external_ref"),
      row.required("name"),
      BigDecimal(row.required("home_lat")).bigDecimal,
      BigDecimal(row.required("home_lng")).bigDecimal,
      row.value("max_daily_minutes").flatMap(_.toIntOption).getOrElse(480),
      row.value("overtime_allowed").exists(_.equalsIgnoreCase("true")),
      row.required("status")
    )

  def upsertTechnicianSkill(
      db: Connection,
      tenantId: UUID,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache] = None
  ): Either[Vector[String], Unit] = {
    val techRef = row.required("technician_external_ref")
    val skillCode = row.required("skill_code")
    val technicianId = lookupCache
      .map(_.technicianIdsByRef.get(techRef))
      .getOrElse(lookupId(db, tenantId, "technicians", "external_ref", techRef))
    val skillId = lookupCache
      .map(_.skillIdsByCode.get(skillCode))
      .getOrElse(lookupId(db, tenantId, "skills", "code", skillCode))
    (technicianId, skillId) match {
      case (Some(tech), Some(skill)) => insertTechnicianSkill(db, tenantId, tech, skill, row)
      case _                         => Left(Vector("referenced technician or skill was not found"))
    }
  }

  def upsertJob(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] = {
    val skillsJson = CsvImportFormat
      .splitSkills(row.required("required_skills"))
      .map(CsvImportFormat.escapeJson)
      .mkString("[\"", "\",\"", "\"]")
    execute(
      db,
      """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at, required_skills, deferred_reason)
        |values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
        |on conflict (tenant_id, external_ref) do update set job_type = excluded.job_type, priority = excluded.priority,
        |status = excluded.status, lat = excluded.lat, lng = excluded.lng, duration_minutes = excluded.duration_minutes,
        |sla_due_at = excluded.sla_due_at, required_skills = excluded.required_skills,
        |deferred_reason = excluded.deferred_reason, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      row.required("external_ref"),
      row.required("job_type"),
      row.required("priority"),
      row.required("status"),
      BigDecimal(row.required("lat")).bigDecimal,
      BigDecimal(row.required("lng")).bigDecimal,
      row.required("duration_minutes").toInt,
      Timestamp.from(Instant.parse(row.required("sla_due_at"))),
      skillsJson,
      row.value("deferred_reason").orNull
    )
  }

  def upsertTravelMatrix(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] =
    execute(
      db,
      """insert into travel_matrix_entries (id, tenant_id, origin_key, destination_key, travel_minutes, distance_km, source, observed_at)
        |values (?, ?, ?, ?, ?, ?, ?, ?)
        |on conflict (tenant_id, origin_key, destination_key) do update set travel_minutes = excluded.travel_minutes,
        |distance_km = excluded.distance_km, source = excluded.source, observed_at = excluded.observed_at, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      row.required("origin_key"),
      row.required("destination_key"),
      row.required("travel_minutes").toInt,
      row.value("distance_km").map(value => BigDecimal(value).bigDecimal).orNull,
      row.required("source"),
      row
        .value("observed_at")
        .map(value => Timestamp.from(Instant.parse(value)))
        .getOrElse(Timestamp.from(Instant.now()))
    )

  def loadIdMap(
      db: Connection,
      tenantId: UUID,
      table: String,
      column: String
  ): Map[String, UUID] = {
    require(
      (table == "skills" && column == "code") || (table == "technicians" && column == "external_ref"),
      s"unsupported lookup table/column: $table.$column"
    )
    val statement = db.prepareStatement(s"select $column, id from $table where tenant_id = ?")
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      val builder = Map.newBuilder[String, UUID]
      while (rows.next()) {
        builder += rows.getString(1) -> rows.getObject("id", classOf[UUID])
      }
      builder.result()
    } finally statement.close()
  }

  def lookupId(
      db: Connection,
      tenantId: UUID,
      table: String,
      column: String,
      value: String
  ): Option[UUID] = {
    require(
      (table == "skills" && column == "code") || (table == "technicians" && column == "external_ref"),
      s"unsupported lookup table/column: $table.$column"
    )
    val statement =
      db.prepareStatement(s"select id from $table where tenant_id = ? and $column = ?")
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, value)
      val rows = statement.executeQuery()
      if (rows.next()) Some(rows.getObject("id", classOf[UUID])) else None
    } finally statement.close()
  }

  def execute(db: Connection, sql: String, params: Any*): Either[Vector[String], Unit] = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      val _ = statement.executeUpdate()
      Right(())
    } catch { case error: Exception => Left(Vector(ErrorSanitizer.sanitizeDbError(error))) }
    finally statement.close()
  }

  private def insertTechnicianSkill(
      db: Connection,
      tenantId: UUID,
      technicianId: UUID,
      skillId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] =
    execute(
      db,
      """insert into technician_skills (id, tenant_id, technician_id, skill_id, level) values (?, ?, ?, ?, ?)
        |on conflict (tenant_id, technician_id, skill_id) do update set level = excluded.level, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      technicianId,
      skillId,
      row.required("level")
    )
}
