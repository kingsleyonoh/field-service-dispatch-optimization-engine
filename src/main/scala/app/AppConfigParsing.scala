package app

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.Try

object AppConfigParsing {
  def dotenvValues(path: Path): Either[String, Map[String, String]] =
    if (!Files.exists(path)) Right(Map.empty)
    else
      Try(Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector).toEither.left
        .map(error => s"Unable to read ${path.getFileName}: ${error.getMessage}")
        .flatMap(parseDotenvLines(path.getFileName.toString, _))

  def required(values: Map[String, String], key: String): Either[String, String] =
    values.get(key).filter(_.nonEmpty).toRight(s"Missing required environment variable $key")

  def secureSecret(appEnv: String, key: String, value: String): Either[String, Unit] =
    if (localEnv(appEnv)) Right(())
    else if (Set("change-me", "xxxxx").contains(value))
      Left(s"$key must be set to a non-placeholder value outside development/test")
    else if (value.length < 32)
      Left(s"$key must be at least 32 characters outside development/test")
    else Right(())

  def requiredWhenEnabled(
      appEnv: String,
      enabled: Boolean,
      values: Map[String, String],
      key: String
  ): Either[String, Unit] =
    if (!enabled || localEnv(appEnv) || values.get(key).exists(_.nonEmpty)) Right(())
    else Left(s"$key is required when its integration is enabled outside development/test")

  def int(values: Map[String, String], key: String, default: Int): Either[String, Int] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(_.toIntOption.toRight(s"$key must be an integer"))
      .getOrElse(Right(default))

  def positiveInt(
      values: Map[String, String],
      key: String,
      default: Int
  ): Either[String, Int] =
    int(values, key, default).flatMap { value =>
      if (value > 0) Right(value) else Left(s"$key must be positive")
    }

  def decimal(
      values: Map[String, String],
      key: String,
      default: BigDecimal
  ): Either[String, BigDecimal] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(raw => Try(BigDecimal(raw)).toEither.left.map(_ => s"$key must be a decimal"))
      .getOrElse(Right(default))

  def nonNegativeDecimal(
      values: Map[String, String],
      key: String,
      default: BigDecimal
  ): Either[String, BigDecimal] =
    decimal(values, key, default).flatMap { value =>
      if (value >= 0) Right(value) else Left(s"$key must be non-negative")
    }

  def validHttpUrlWhenEnabled(enabled: Boolean, key: String, rawUrl: String): Either[String, Unit] =
    if (!enabled) Right(())
    else
      Try(java.net.URI.create(rawUrl.trim)).toEither.left
        .map(_ => s"$key must be a valid http or https URL")
        .flatMap { uri =>
          val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
          val host = Option(uri.getHost).filter(_.nonEmpty)
          if (!Set("http", "https").contains(scheme) || host.isEmpty)
            Left(s"$key must be a valid http or https URL")
          else if (uri.getRawUserInfo != null || uri.getUserInfo != null)
            Left(s"$key must not embed credentials in URL")
          else if (uri.getRawQuery != null || uri.getRawFragment != null)
            Left(s"$key must not include query string or fragment")
          else Right(())
        }

  def bool(values: Map[String, String], key: String, default: Boolean): Either[String, Boolean] =
    values
      .get(key)
      .filter(_.nonEmpty)
      .map(_.toBooleanOption.toRight(s"$key must be true or false"))
      .getOrElse(Right(default))

  private def parseDotenvLines(
      fileName: String,
      lines: Vector[String]
  ): Either[String, Map[String, String]] =
    lines.zipWithIndex.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
      case (Left(error), _) => Left(error)
      case (Right(acc), (line, index)) =>
        parseDotenvLine(fileName, index + 1, line).map(acc ++ _)
    }

  private def parseDotenvLine(
      fileName: String,
      lineNumber: Int,
      line: String
  ): Either[String, Map[String, String]] = {
    val trimmed = line.trim
    if (trimmed.isEmpty || trimmed.startsWith("#")) Right(Map.empty)
    else parseDotenvAssignment(fileName, lineNumber, trimmed.stripPrefix("export "))
  }

  private def parseDotenvAssignment(
      fileName: String,
      lineNumber: Int,
      assignment: String
  ): Either[String, Map[String, String]] = {
    val separator = assignment.indexOf('=')
    if (separator <= 0) Left(s"$fileName:$lineNumber must be KEY=VALUE")
    else parseDotenvKeyValue(fileName, lineNumber, assignment, separator)
  }

  private def parseDotenvKeyValue(
      fileName: String,
      lineNumber: Int,
      assignment: String,
      separator: Int
  ): Either[String, Map[String, String]] = {
    val key = assignment.substring(0, separator).trim
    val rawValue = assignment.substring(separator + 1).trim
    if (!key.matches("[A-Z_][A-Z0-9_]*")) Left(s"$fileName:$lineNumber has invalid key $key")
    else Right(Map(key -> unquote(rawValue)))
  }

  private def unquote(value: String): String =
    if (value.length >= 2 && value.head == '"' && value.last == '"')
      value.substring(1, value.length - 1)
    else if (value.length >= 2 && value.head == '\'' && value.last == '\'')
      value.substring(1, value.length - 1)
    else value

  private def localEnv(appEnv: String): Boolean = Set("development", "test").contains(appEnv)
}
