package imports

import auth.AuthenticatedTenant

import java.sql.Connection
import java.util.UUID

object CsvImportService {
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
    val rowResult = importRows(db, tenantId, kind, parsed.rows)
    val headerErrors = missingHeaderErrors(csv, parsed.header)
    val errorReport = rowResult.errorReport ++ headerErrors
    val failedRows = rowResult.failedRows + headerErrors.size
    val status = if (errorReport.isEmpty) "completed" else "completed_with_errors"

    CsvImportPersistence.insertBatch(
      db,
      batchId,
      tenantId,
      kind,
      status,
      filename,
      parsed.rows.size,
      rowResult.successRows,
      failedRows,
      errorReport
    )
    ImportResult(
      batchId,
      kind,
      status,
      parsed.rows.size,
      rowResult.successRows,
      failedRows,
      errorReport
    )
  }

  def errorReportJson(rawJson: String): json.JsonValue.JsArray =
    CsvImportFormat.errorReportJson(rawJson)

  private def importRows(
      db: Connection,
      tenantId: UUID,
      kind: String,
      rows: Vector[CsvRow]
  ): RowImportResult = {
    val errors = Vector.newBuilder[String]
    var success = 0
    var failedRows = 0
    val duplicateRows = duplicateRowErrors(kind, rows)
    val lookupCache = preloadLookupCache(db, tenantId, kind)

    rows.foreach { row =>
      duplicateRows.get(row.line) match {
        case Some(rowErrors) =>
          failedRows += 1
          errors ++= rowErrors.map(error => s"line ${row.line}: $error")
        case None =>
          validateAndUpsert(db, tenantId, kind, row, lookupCache) match {
            case Right(outcome) =>
              success += 1
              if (outcome.reportedErrors.nonEmpty) {
                failedRows += 1
                errors ++= outcome.reportedErrors.map(error => s"line ${row.line}: $error")
              }
            case Left(rowErrors) =>
              failedRows += 1
              errors ++= rowErrors.map(error => s"line ${row.line}: $error")
          }
      }
    }
    RowImportResult(success, failedRows, errors.result())
  }

  private def preloadLookupCache(
      db: Connection,
      tenantId: UUID,
      kind: String
  ): Option[ImportLookupCache] =
    kind match {
      case "jobs" =>
        Some(
          ImportLookupCache(
            skillIdsByCode = CsvImportWrites.loadIdMap(db, tenantId, "skills", "code"),
            technicianIdsByRef = Map.empty
          )
        )
      case "technician_skills" =>
        Some(
          ImportLookupCache(
            skillIdsByCode = CsvImportWrites.loadIdMap(db, tenantId, "skills", "code"),
            technicianIdsByRef =
              CsvImportWrites.loadIdMap(db, tenantId, "technicians", "external_ref")
          )
        )
      case _ => None
    }

  private def validateAndUpsert(
      db: Connection,
      tenantId: UUID,
      kind: String,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Either[Vector[String], RowUpsertOutcome] =
    CsvImportValidation
      .validate(db, tenantId, kind, row, lookupCache)
      .flatMap(_ => upsertValidatedRow(db, tenantId, kind, row, lookupCache))

  private def upsertValidatedRow(
      db: Connection,
      tenantId: UUID,
      kind: String,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache]
  ): Either[Vector[String], RowUpsertOutcome] = {
    val draftErrors =
      if (kind == "jobs") CsvImportValidation.jobDraftErrors(db, tenantId, row, lookupCache)
      else Vector.empty
    val persistedRow =
      if (draftErrors.isEmpty) row
      else
        row.copy(values =
          row.values ++ Map("status" -> "draft", "deferred_reason" -> draftErrors.mkString("; "))
        )
    CsvImportPersistence
      .upsert(db, tenantId, kind, persistedRow, lookupCache)
      .map(_ => RowUpsertOutcome(draftErrors.map(error => s"$error; job persisted as draft")))
  }

  private def missingHeaderErrors(csv: String, header: Vector[String]): Vector[String] =
    if (header.isEmpty && csv.trim.nonEmpty) Vector("line 1: CSV header is required")
    else Vector.empty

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

  private final case class RowImportResult(
      successRows: Int,
      failedRows: Int,
      errorReport: Vector[String]
  )

  private final case class RowUpsertOutcome(reportedErrors: Vector[String])
}
