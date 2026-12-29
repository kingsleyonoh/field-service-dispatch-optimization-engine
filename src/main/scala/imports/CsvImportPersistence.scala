package imports

import java.sql.Connection
import java.util.UUID

final case class ImportLookupCache(
    skillIdsByCode: Map[String, UUID],
    technicianIdsByRef: Map[String, UUID]
)

object CsvImportPersistence {
  def upsert(
      db: Connection,
      tenantId: UUID,
      kind: String,
      row: CsvRow,
      lookupCache: Option[ImportLookupCache] = None
  ): Either[Vector[String], Unit] =
    kind match {
      case "skills"      => CsvImportWrites.upsertSkill(db, tenantId, row)
      case "technicians" => CsvImportWrites.upsertTechnician(db, tenantId, row)
      case "technician_skills" =>
        CsvImportWrites.upsertTechnicianSkill(db, tenantId, row, lookupCache)
      case "jobs"          => CsvImportWrites.upsertJob(db, tenantId, row)
      case "travel_matrix" => CsvImportWrites.upsertTravelMatrix(db, tenantId, row)
      case unsupported     => Left(Vector(s"unsupported import kind $unsupported"))
    }

  def insertBatch(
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
  ): Unit =
    CsvImportBatchPersistence.insertBatch(
      db,
      batchId,
      tenantId,
      kind,
      status,
      filename,
      rowCount,
      successCount,
      errorCount,
      errorReport
    )

  def existsBy(
      db: Connection,
      tenantId: UUID,
      table: String,
      column: String,
      value: String
  ): Boolean =
    CsvImportWrites.lookupId(db, tenantId, table, column, value).isDefined
}
