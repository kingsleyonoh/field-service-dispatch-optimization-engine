package json

sealed trait JsonValue {
  def render: String = SnapshotCodec.render(this)
}

object JsonValue {
  final case class JsObject(fields: Map[String, JsonValue]) extends JsonValue
  final case class JsArray(values: Vector[JsonValue]) extends JsonValue
  final case class JsString(value: String) extends JsonValue
  final case class JsNumber(value: BigDecimal) extends JsonValue
  final case class JsBoolean(value: Boolean) extends JsonValue
  case object JsNull extends JsonValue

  def obj(fields: (String, JsonValue)*): JsObject = JsObject(fields.toMap)
  def arr(values: JsonValue*): JsArray = JsArray(values.toVector)
  def str(value: String): JsString = JsString(value)
}

object SnapshotCodec {
  def render(value: JsonValue): String = value match {
    case JsonValue.JsObject(fields) =>
      fields.toVector
        .sortBy(_._1)
        .map { case (key, fieldValue) => s"${quote(key)}:${render(fieldValue)}" }
        .mkString("{", ",", "}")
    case JsonValue.JsArray(values)  => values.map(render).mkString("[", ",", "]")
    case JsonValue.JsString(value)  => quote(value)
    case JsonValue.JsNumber(value)  => value.bigDecimal.stripTrailingZeros.toPlainString
    case JsonValue.JsBoolean(value) => value.toString
    case JsonValue.JsNull           => "null"
  }

  def requireObject(value: JsonValue): Either[String, JsonValue.JsObject] = value match {
    case obj: JsonValue.JsObject => Right(obj)
    case _                       => Left("snapshot root must be a JSON object")
  }

  def stringMap(fields: Map[String, String]): JsonValue.JsObject =
    JsonValue.JsObject(fields.view.mapValues(JsonValue.JsString.apply).toMap)

  private def quote(value: String): String =
    value
      .flatMap {
        case '"'                    => "\\\""
        case '\\'                   => "\\\\"
        case '\b'                   => "\\b"
        case '\f'                   => "\\f"
        case '\n'                   => "\\n"
        case '\r'                   => "\\r"
        case '\t'                   => "\\t"
        case char if char.isControl => f"\\u${char.toInt}%04x"
        case char                   => char.toString
      }
      .prepended('"')
      .appended('"')
}
