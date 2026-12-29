package app

import java.sql.SQLException
import java.util.regex.Pattern

object ErrorSanitizer {
  private val MaxLength = 240

  private val SensitiveKeyNames =
    "(?:password|passwd|secret|token|api[_-]?key|x-api-key|authorization|pepper)"
  private val UnquotedSensitiveKeyNames =
    "(?:password|passwd|secret|token|api[_-]?key|x-api-key|pepper)"

  private val SensitivePatterns: Vector[(Pattern, String)] = Vector(
    Pattern.compile(
      """(?i)((?:jdbc:[a-z0-9+.-]+://|(?:postgres(?:ql)?|redis|https?)://))([^\s/?#"',;}\])<>]+)@"""
    ) -> "$1<redacted>@",
    Pattern.compile(
      s"""(?i)(["']?$SensitiveKeyNames["']?\\s*[:=]\\s*)"[^"\\\\]*+(?:\\\\.[^"\\\\]*+)*+""""
    ) -> "$1\"<redacted>\"",
    Pattern.compile(
      s"""(?i)(["']?$SensitiveKeyNames["']?\\s*[:=]\\s*)'[^'\\\\]*+(?:\\\\.[^'\\\\]*+)*+'"""
    ) -> "$1'<redacted>'",
    Pattern.compile(
      s"""(?i)(["']?$SensitiveKeyNames["']?\\s*[:=]\\s*)"(?!<redacted>")[^"\\r\\n]*+"""
    ) -> "$1\"<redacted>\"",
    Pattern.compile(
      s"""(?i)(["']?$SensitiveKeyNames["']?\\s*[:=]\\s*)'(?!<redacted>')[^'\\r\\n]*+"""
    ) -> "$1'<redacted>'",
    Pattern.compile(
      """(?i)(["']?authorization["']?\s*[:=]\s*(?:(?:bearer|basic)\s+)?)(?!["']?<redacted>["']?)[^\s&;,"'}\]]++"""
    ) -> "$1<redacted>",
    Pattern.compile(
      s"""(?i)(["']?$UnquotedSensitiveKeyNames["']?\\s*[:=]\\s*)(?!["']?<redacted>["']?)[^\\s&;,"'}\\]]++"""
    ) -> "$1<redacted>",
    Pattern.compile("""(?i)\b((?:bearer|basic)\s+)[A-Za-z0-9._+/=-]{8,}""") -> "$1<redacted>",
    Pattern.compile("\\bfsd_[A-Za-z0-9_-]{12,}\\b") -> "<redacted-api-key>",
    Pattern.compile("\\b(?:sk|pk)_(?:live|test)_[A-Za-z0-9_-]{12,}\\b") -> "<redacted-key>",
    Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b") ->
      "<redacted-jwt>"
  )

  def sanitizeMessage(
      raw: String,
      secrets: Seq[String] = Seq.empty,
      fallback: String = "internal_error"
  ): String = {
    val base = Option(raw).map(_.trim).filter(_.nonEmpty).getOrElse(fallback)
    val withoutExplicitSecrets = secrets
      .filter(secret => secret != null && secret.nonEmpty)
      .foldLeft(base)((acc, secret) => acc.replace(secret, "<redacted>"))
    val redacted = SensitivePatterns.foldLeft(withoutExplicitSecrets) {
      case (acc, (pattern, replacement)) => pattern.matcher(acc).replaceAll(replacement)
    }
    val singleLine = redacted.replaceAll("[\\r\\n\\t\\p{Cntrl}]+", " ").trim
    if (singleLine.isEmpty) fallback
    else if (singleLine.length > MaxLength) singleLine.substring(0, MaxLength)
    else singleLine
  }

  def sanitizeThrowable(
      error: Throwable,
      secrets: Seq[String] = Seq.empty,
      fallback: String = "internal_error"
  ): String = {
    val className =
      Option(error).map(_.getClass.getSimpleName).filter(_.nonEmpty).getOrElse(fallback)
    val rawMessage = Option(error).flatMap(e => Option(e.getMessage))
    rawMessage match {
      case Some(msg) if msg.nonEmpty => sanitizeMessage(msg, secrets, className)
      case _                         => sanitizeMessage(className, secrets, fallback)
    }
  }

  def sanitizeDbError(error: Throwable): String = error match {
    case sql: SQLException =>
      Option(sql.getSQLState).getOrElse("") match {
        case "23505" => "duplicate record violates unique constraint"
        case "23503" => "referenced record does not exist"
        case "23502" => "required column value is missing"
        case "22P02" => "invalid input syntax"
        case "22001" => "value exceeds maximum column length"
        case "23514" => "value violates domain check constraint"
        case _       => "database persistence error"
      }
    case _ => "database persistence error"
  }
}
