package imports

import java.sql.Connection
import java.util.UUID

object CsvImportBatchPersistence {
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
  ): Unit = {
    val errorsJson = errorReport.map(CsvImportFormat.escapeJson).mkString("[\"", "\",\"", "\"]")
    CsvImportWrites
      .execute(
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
      )
      .left
      .foreach(error => throw IllegalStateException(error.mkString(", ")))
  }
}
