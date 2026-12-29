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

import scala.util.Try

object SnapshotCodec {
  private val MaxJsonDepth = 64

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

  def parse(raw: String): Either[String, JsonValue] =
    if (raw == null) Left("JSON input is null")
    else new StrictJsonParser(raw).parseRoot()

  def parseObject(raw: String): Either[String, JsonValue.JsObject] =
    parse(raw).flatMap(requireObject)

  def requireObject(value: JsonValue): Either[String, JsonValue.JsObject] = value match {
    case obj: JsonValue.JsObject => Right(obj)
    case _                       => Left("snapshot root must be a JSON object")
  }

  def stringMap(fields: Map[String, String]): JsonValue.JsObject =
    JsonValue.JsObject(fields.view.mapValues(JsonValue.JsString.apply).toMap)

  private final class StrictJsonParser(input: String) {
    private var pos: Int = 0
    private val len: Int = input.length

    def parseRoot(): Either[String, JsonValue] = {
      skipWhitespace()
      if (pos >= len) Left("Empty JSON input")
      else
        parseValue(0).flatMap { value =>
          skipWhitespace()
          if (pos != len) Left(s"Unexpected trailing characters at index $pos")
          else Right(value)
        }
    }

    private def parseValue(depth: Int): Either[String, JsonValue] = {
      if (depth > MaxJsonDepth) return Left("JSON nesting depth exceeded")
      skipWhitespace()
      if (pos >= len) Left("Unexpected end of JSON input")
      else
        input.charAt(pos) match {
          case '{' => parseObject(depth + 1)
          case '[' => parseArray(depth + 1)
          case '"' => parseString().map(JsonValue.JsString.apply)
          case 't' => parseLiteral("true", JsonValue.JsBoolean(true))
          case 'f' => parseLiteral("false", JsonValue.JsBoolean(false))
          case 'n' => parseLiteral("null", JsonValue.JsNull)
          case c if c == '-' || (c >= '0' && c <= '9') => parseNumber()
          case other => Left(s"Unexpected character '$other' at index $pos")
        }
    }

    private def parseObject(depth: Int): Either[String, JsonValue.JsObject] = {
      pos += 1 // consume '{'
      skipWhitespace()
      if (pos < len && input.charAt(pos) == '}') {
        pos += 1
        return Right(JsonValue.JsObject(Map.empty))
      }
      val fields = Map.newBuilder[String, JsonValue]
      var done = false
      while (!done) {
        skipWhitespace()
        if (pos >= len || input.charAt(pos) != '"')
          return Left(s"Expected object key string at index $pos")
        val key = parseString() match {
          case Right(k)  => k
          case Left(err) => return Left(err)
        }
        skipWhitespace()
        if (pos >= len || input.charAt(pos) != ':')
          return Left(s"Expected ':' after object key at index $pos")
        pos += 1
        val value = parseValue(depth) match {
          case Right(v)  => v
          case Left(err) => return Left(err)
        }
        fields += (key -> value)
        skipWhitespace()
        if (pos >= len) return Left("Unterminated JSON object")
        input.charAt(pos) match {
          case ',' => pos += 1
          case '}' =>
            pos += 1
            done = true
          case other => return Left(s"Expected ',' or '}' in object at index $pos, found '$other'")
        }
      }
      Right(JsonValue.JsObject(fields.result()))
    }

    private def parseArray(depth: Int): Either[String, JsonValue.JsArray] = {
      pos += 1 // consume '['
      skipWhitespace()
      if (pos < len && input.charAt(pos) == ']') {
        pos += 1
        return Right(JsonValue.JsArray(Vector.empty))
      }
      val values = Vector.newBuilder[JsonValue]
      var done = false
      while (!done) {
        val value = parseValue(depth) match {
          case Right(v)  => v
          case Left(err) => return Left(err)
        }
        values += value
        skipWhitespace()
        if (pos >= len) return Left("Unterminated JSON array")
        input.charAt(pos) match {
          case ',' => pos += 1
          case ']' =>
            pos += 1
            done = true
          case other => return Left(s"Expected ',' or ']' in array at index $pos, found '$other'")
        }
      }
      Right(JsonValue.JsArray(values.result()))
    }

    private def parseString(): Either[String, String] = {
      pos += 1 // consume opening '"'
      val out = new StringBuilder()
      while (pos < len) {
        val ch = input.charAt(pos)
        pos += 1
        if (ch == '"') return Right(out.toString)
        else if (ch == '\\') {
          if (pos >= len) return Left("Unterminated escape sequence in JSON string")
          val esc = input.charAt(pos)
          pos += 1
          esc match {
            case '"'  => out.append('"')
            case '\\' => out.append('\\')
            case '/'  => out.append('/')
            case 'b'  => out.append('\b')
            case 'f'  => out.append('\f')
            case 'n'  => out.append('\n')
            case 'r'  => out.append('\r')
            case 't'  => out.append('\t')
            case 'u' =>
              parseHex4() match {
                case Left(err) => return Left(err)
                case Right(codeUnit) =>
                  if (codeUnit == 0)
                    return Left("NUL character escape (\\u0000) is not valid for PostgreSQL jsonb")
                  if (Character.isHighSurrogate(codeUnit)) {
                    if (pos + 6 > len || input.charAt(pos) != '\\' || input.charAt(pos + 1) != 'u')
                      return Left("Unpaired high surrogate in JSON string")
                    pos += 2
                    parseHex4() match {
                      case Left(err) => return Left(err)
                      case Right(low) if Character.isLowSurrogate(low) =>
                        val _ = out.append(codeUnit).append(low)
                      case Right(_) =>
                        return Left("Invalid low surrogate in JSON string")
                    }
                  } else if (Character.isLowSurrogate(codeUnit)) {
                    return Left("Unpaired low surrogate in JSON string")
                  } else {
                    out.append(codeUnit)
                  }
              }
            case other => return Left(s"Invalid escape sequence '\\$other' in JSON string")
          }
        } else if (ch < 0x20) {
          return Left(s"Unescaped control character in JSON string at index ${pos - 1}")
        } else {
          out.append(ch)
        }
      }
      Left("Unterminated JSON string")
    }

    private def parseHex4(): Either[String, Char] = {
      if (pos + 4 > len) return Left("Truncated unicode escape in JSON string")
      var value = 0
      var i = 0
      while (i < 4) {
        val digit = Character.digit(input.charAt(pos + i), 16)
        if (digit < 0) return Left(s"Invalid hex digit in unicode escape at index ${pos + i}")
        value = (value << 4) | digit
        i += 1
      }
      pos += 4
      Right(value.toChar)
    }

    private def parseLiteral(expected: String, result: JsonValue): Either[String, JsonValue] =
      if (input.regionMatches(pos, expected, 0, expected.length)) {
        pos += expected.length
        Right(result)
      } else Left(s"Invalid JSON token at index $pos")

    private def parseNumber(): Either[String, JsonValue.JsNumber] = {
      val start = pos
      if (pos < len && input.charAt(pos) == '-') pos += 1
      if (pos >= len) return Left("Invalid JSON number")
      val firstDigit = input.charAt(pos)
      if (firstDigit == '0') {
        pos += 1
      } else if (firstDigit >= '1' && firstDigit <= '9') {
        pos += 1
        while (pos < len && isDigit(input.charAt(pos))) pos += 1
      } else {
        return Left(s"Invalid JSON number at index $pos")
      }
      if (pos < len && input.charAt(pos) == '.') {
        pos += 1
        val fracStart = pos
        while (pos < len && isDigit(input.charAt(pos))) pos += 1
        if (pos == fracStart) return Left(s"Invalid JSON fractional number at index $pos")
      }
      if (pos < len && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
        pos += 1
        if (pos < len && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) pos += 1
        val expStart = pos
        while (pos < len && isDigit(input.charAt(pos))) pos += 1
        if (pos == expStart) return Left(s"Invalid JSON exponent at index $pos")
      }
      val slice = input.substring(start, pos)
      Try(BigDecimal(slice)).toEither.left
        .map(_ => s"Out-of-range JSON number '$slice'")
        .map(JsonValue.JsNumber.apply)
    }

    private def skipWhitespace(): Unit =
      while (pos < len && isJsonWhitespace(input.charAt(pos))) pos += 1

    private def isJsonWhitespace(ch: Char): Boolean =
      ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

    private def isDigit(ch: Char): Boolean = ch >= '0' && ch <= '9'
  }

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
