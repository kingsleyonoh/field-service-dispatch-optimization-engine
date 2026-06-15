package imports

import json.JsonValue

import java.util.UUID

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
