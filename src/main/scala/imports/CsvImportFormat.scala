package imports

object CsvImportFormat {
  def splitSkills(raw: String): Vector[String] =
    raw.split("\\|").toVector.map(_.trim).filter(_.nonEmpty)

  def errorReportJson(rawJson: String): json.JsonValue.JsArray = {
    val values = "\"((?:\\\\.|[^\"])*)\"".r
      .findAllMatchIn(Option(rawJson).getOrElse("[]"))
      .map(matchResult => unescapeJson(matchResult.group(1)))
      .toVector
    json.JsonValue.JsArray(values.map(json.JsonValue.JsString.apply))
  }

  def unescapeJson(value: String): String =
    value.replace("\\\"", "\"").replace("\\\\", "\\")

  def escapeJson(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")
}
