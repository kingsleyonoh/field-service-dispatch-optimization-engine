package imports

import auth.AuthenticatedTenant
import json.JsonValue

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Try

final case class ImportResult(
    batchId: UUID,
    kind: String,
    status: String,
    rowCount: Int,
    successCount: Int,
    errorRowCount: Int,
    errorReport: Vector[String]
) {
  def errorCount: Int = errorRowCount

  def json: JsonValue.JsObject = JsonValue.obj(
    "batch_id" -> JsonValue.JsString(batchId.toString),
    "kind" -> JsonValue.JsString(kind),
    "status" -> JsonValue.JsString(status),
    "row_count" -> JsonValue.JsNumber(rowCount),
    "success_count" -> JsonValue.JsNumber(successCount),
    "error_count" -> JsonValue.JsNumber(errorCount),
    "error_report" -> JsonValue.JsArray(errorReport.map(JsonValue.JsString.apply))
  )
}

object CsvImportService {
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

  def importCsv(
      db: Connection,
      tenant: AuthenticatedTenant,
      kind: String,
      filename: String,
      csv: String
  ): ImportResult = {
    val parsed = CsvParser.parse(csv)
    val batchId = UUID.randomUUID()
    val tenantId = UUID.fromString(tenant.tenant.id)
    val errors = Vector.newBuilder[String]
    var success = 0
    var failedRows = 0

    val duplicateRows = duplicateRowErrors(kind, parsed.rows)
    parsed.rows.foreach { row =>
      duplicateRows.get(row.line) match {
        case Some(rowErrors) =>
          failedRows += 1
          errors ++= rowErrors.map(error => s"line ${row.line}: $error")
        case None =>
          validateAndUpsert(db, tenantId, kind, row) match {
            case Right(()) => success += 1
            case Left(rowErrors) =>
              failedRows += 1
              errors ++= rowErrors.map(error => s"line ${row.line}: $error")
          }
      }
    }

    if (parsed.header.isEmpty && csv.trim.nonEmpty) {
      failedRows += 1
      errors += "line 1: CSV header is required"
    }
    val errorReport = errors.result()
    val status = if (errorReport.isEmpty) "completed" else "completed_with_errors"
    insertBatch(
      db,
      batchId,
      tenantId,
      kind,
      status,
      filename,
      parsed.rows.size,
      success,
      failedRows,
      errorReport
    )
    ImportResult(batchId, kind, status, parsed.rows.size, success, failedRows, errorReport)
  }

  private def validateAndUpsert(
      db: Connection,
      tenantId: UUID,
      kind: String,
      row: CsvRow
  ): Either[Vector[String], Unit] =
    kind match {
      case "skills" => validateSkill(row).flatMap(_ => upsertSkill(db, tenantId, row))
      case "technicians" =>
        validateTechnician(row).flatMap(_ => upsertTechnician(db, tenantId, row))
      case "technician_skills" =>
        validateTechnicianSkill(db, tenantId, row).flatMap(_ =>
          upsertTechnicianSkill(db, tenantId, row)
        )
      case "jobs" => validateJob(db, tenantId, row).flatMap(_ => upsertJob(db, tenantId, row))
      case "travel_matrix" =>
        validateTravelMatrix(row).flatMap(_ => upsertTravelMatrix(db, tenantId, row))
      case unsupported => Left(Vector(s"unsupported import kind $unsupported"))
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
      row: CsvRow
  ): Either[Vector[String], Unit] = {
    val base = requireFieldErrors(row, "technician_external_ref", "skill_code", "level") ++
      enumErrors(row, "level", validLevels)
    val references = Vector(
      row
        .value("technician_external_ref")
        .filterNot(ref => existsBy(db, tenantId, "technicians", "external_ref", ref))
        .map(ref => s"unknown technician $ref"),
      row
        .value("skill_code")
        .filterNot(code => existsBy(db, tenantId, "skills", "code", code))
        .map(code => s"unknown skill $code")
    ).flatten
    errorsToEither(base ++ references)
  }

  private def validateJob(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] = {
    val base = requireFieldErrors(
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
    )
    val skills = row.value("required_skills").toVector.flatMap(splitSkills)
    val errors = base ++ coordinateErrors(row, "lat", "lng") ++
      intPositiveErrors(row, "duration_minutes", optional = false) ++
      enumErrors(row, "job_type", validJobTypes) ++ enumErrors(row, "priority", validPriorities) ++
      enumErrors(row, "status", validJobStatuses) ++ instantErrors(row, "sla_due_at") ++
      jobCapabilityErrors(row.value("job_type"), skills.toSet) ++
      skills
        .filterNot(code => existsBy(db, tenantId, "skills", "code", code))
        .map(code => s"unknown skill $code")
    errorsToEither(errors)
  }

  private def validateTravelMatrix(row: CsvRow): Either[Vector[String], Unit] = {
    val errors =
      requireFieldErrors(row, "origin_key", "destination_key", "travel_minutes", "source") ++
        intPositiveErrors(row, "travel_minutes", optional = false) ++
        decimalNonNegativeErrors(row, "distance_km") ++
        enumErrors(row, "source", validTravelSources) ++
        instantErrorsOptional(row, "observed_at")
    errorsToEither(errors)
  }

  private def upsertSkill(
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

  private def upsertTechnician(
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

  private def upsertTechnicianSkill(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] = {
    val technicianId =
      lookupId(db, tenantId, "technicians", "external_ref", row.required("technician_external_ref"))
    val skillId = lookupId(db, tenantId, "skills", "code", row.required("skill_code"))
    (technicianId, skillId) match {
      case (Some(tech), Some(skill)) =>
        execute(
          db,
          """insert into technician_skills (id, tenant_id, technician_id, skill_id, level) values (?, ?, ?, ?, ?)
            |on conflict (tenant_id, technician_id, skill_id) do update set level = excluded.level, updated_at = now()""".stripMargin,
          UUID.randomUUID(),
          tenantId,
          tech,
          skill,
          row.required("level")
        )
      case _ => Left(Vector("referenced technician or skill was not found"))
    }
  }

  private def upsertJob(
      db: Connection,
      tenantId: UUID,
      row: CsvRow
  ): Either[Vector[String], Unit] = {
    val skillsJson =
      splitSkills(row.required("required_skills")).map(escapeJson).mkString("[\"", "\",\"", "\"]")
    execute(
      db,
      """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at, required_skills)
        |values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
        |on conflict (tenant_id, external_ref) do update set job_type = excluded.job_type, priority = excluded.priority,
        |status = excluded.status, lat = excluded.lat, lng = excluded.lng, duration_minutes = excluded.duration_minutes,
        |sla_due_at = excluded.sla_due_at, required_skills = excluded.required_skills, updated_at = now()""".stripMargin,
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
      skillsJson
    )
  }

  private def upsertTravelMatrix(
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

  private def insertBatch(
      db: Connection,
      batchId: UUID,
      tenantId: UUID,
      kind: String,
      status: String,
      filename: String,
      rowCount: Int,
      successCount: Int,
      errorCount: Int,
      errorReport: Vector[String]
  ): Unit = {
    val errorsJson = errorReport.map(escapeJson).mkString("[\"", "\",\"", "\"]")
    execute(
      db,
      """insert into import_batches (id, tenant_id, kind, status, filename, row_count, success_count, error_count, error_report, payload_ref)
        |values (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)""".stripMargin,
      batchId,
      tenantId,
      kind,
      status,
      filename,
      rowCount,
      successCount,
      errorCount,
      if (errorReport.isEmpty) "[]" else errorsJson,
      filename
    ).left.foreach(error => throw IllegalStateException(error.mkString(", ")))
  }

  private def requireFields(row: CsvRow, fields: String*): Either[Vector[String], Unit] =
    errorsToEither(requireFieldErrors(row, fields*))

  private def requireFieldErrors(row: CsvRow, fields: String*): Vector[String] =
    fields.toVector
      .filter(field => row.value(field).forall(_.trim.isEmpty))
      .map(field => s"missing $field")

  private def coordinateErrors(row: CsvRow, latField: String, lngField: String): Vector[String] =
    decimalRangeError(row, latField, -90, 90) ++ decimalRangeError(row, lngField, -180, 180)

  private def decimalRangeError(
      row: CsvRow,
      field: String,
      min: BigDecimal,
      max: BigDecimal
  ): Vector[String] =
    row.value(field).toVector.flatMap { raw =>
      Try(BigDecimal(raw)).toOption match {
        case Some(value) if value >= min && value <= max => Vector.empty
        case Some(_) => Vector(s"$field must be between $min and $max")
        case None    => Vector(s"$field must be a decimal")
      }
    }

  private def intPositiveErrors(row: CsvRow, field: String, optional: Boolean): Vector[String] =
    row.value(field) match {
      case None if optional                           => Vector.empty
      case None                                       => Vector(s"missing $field")
      case Some(raw) if raw.toIntOption.exists(_ > 0) => Vector.empty
      case Some(_)                                    => Vector(s"$field must be positive")
    }

  private def decimalNonNegativeErrors(row: CsvRow, field: String): Vector[String] =
    row.value(field).toVector.flatMap { raw =>
      Try(BigDecimal(raw)).toOption match {
        case Some(value) if value >= 0 => Vector.empty
        case Some(_)                   => Vector(s"$field must be non-negative")
        case None                      => Vector(s"$field must be a decimal")
      }
    }

  private def instantErrors(row: CsvRow, field: String): Vector[String] =
    row
      .value(field)
      .toVector
      .filter(raw => Try(Instant.parse(raw)).isFailure)
      .map(_ => s"$field must be ISO-8601 instant")

  private def instantErrorsOptional(row: CsvRow, field: String): Vector[String] =
    instantErrors(row, field)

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

  private def enumErrors(row: CsvRow, field: String, valid: Set[String]): Vector[String] =
    row.value(field).toVector.filterNot(valid).map(value => s"$field has invalid value $value")

  private def booleanErrors(row: CsvRow, field: String): Vector[String] =
    row
      .value(field)
      .toVector
      .filterNot(value => Set("true", "false")(value.toLowerCase))
      .map(_ => s"$field must be true or false")

  private def errorsToEither(errors: Vector[String]): Either[Vector[String], Unit] =
    if (errors.isEmpty) Right(()) else Left(errors)

  private def existsBy(
      db: Connection,
      tenantId: UUID,
      table: String,
      column: String,
      value: String
  ): Boolean =
    lookupId(db, tenantId, table, column, value).isDefined

  private def lookupId(
      db: Connection,
      tenantId: UUID,
      table: String,
      column: String,
      value: String
  ): Option[UUID] = {
    val statement =
      db.prepareStatement(s"select id from $table where tenant_id = ? and $column = ?")
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, value)
      val rows = statement.executeQuery()
      if (rows.next()) Some(rows.getObject("id", classOf[UUID])) else None
    } finally statement.close()
  }

  private def execute(db: Connection, sql: String, params: Any*): Either[Vector[String], Unit] = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      statement.executeUpdate()
      Right(())
    } catch { case error: Exception => Left(Vector(error.getMessage)) }
    finally statement.close()
  }

  private def duplicateRowErrors(kind: String, rows: Vector[CsvRow]): Map[Int, Vector[String]] = {
    val seen = scala.collection.mutable.Set.empty[String]
    rows.flatMap { row =>
      duplicateKey(kind, row).flatMap { case (field, value) =>
        val key = s"$field:$value"
        if (seen(key)) Some(row.line -> Vector(s"duplicate $field $value in import file"))
        else {
          seen += key
          None
        }
      }
    }.toMap
  }

  private def duplicateKey(kind: String, row: CsvRow): Option[(String, String)] =
    kind match {
      case "skills"      => row.value("code").map("code" -> _)
      case "technicians" => row.value("external_ref").map("external_ref" -> _)
      case "jobs"        => row.value("external_ref").map("external_ref" -> _)
      case "travel_matrix" =>
        for {
          origin <- row.value("origin_key")
          destination <- row.value("destination_key")
        } yield "route" -> s"$origin->$destination"
      case _ => None
    }

  private def splitSkills(raw: String): Vector[String] =
    raw.split("\\|").toVector.map(_.trim).filter(_.nonEmpty)

  def errorReportJson(rawJson: String): JsonValue.JsArray = {
    val values = "\"((?:\\\\.|[^\"])*)\"".r
      .findAllMatchIn(Option(rawJson).getOrElse("[]"))
      .map(matchResult => unescapeJson(matchResult.group(1)))
      .toVector
    JsonValue.JsArray(values.map(JsonValue.JsString.apply))
  }

  private def unescapeJson(value: String): String =
    value.replace("\\\"", "\"").replace("\\\\", "\\")

  private def escapeJson(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")
}

final case class CsvRow(line: Int, values: Map[String, String]) {
  def value(field: String): Option[String] = values.get(field).map(_.trim).filter(_.nonEmpty)
  def required(field: String): String = value(field).getOrElse("")
}

object CsvParser {
  final case class ParsedCsv(header: Vector[String], rows: Vector[CsvRow])

  def parse(csv: String): ParsedCsv = {
    val lines = csv.linesIterator.toVector.filter(_.trim.nonEmpty)
    lines.headOption match {
      case None => ParsedCsv(Vector.empty, Vector.empty)
      case Some(headerLine) =>
        val header = split(headerLine).map(_.trim)
        val rows = lines.drop(1).zipWithIndex.map { case (line, index) =>
          val values = split(line)
          CsvRow(index + 2, header.zipAll(values, "", "").toMap)
        }
        ParsedCsv(header, rows)
    }
  }

  private def split(line: String): Vector[String] =
    line.split(",", -1).toVector.map(_.trim)
}
