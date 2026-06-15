package imports

import java.time.Instant
import scala.util.Try

object CsvScalarValidation {
  def requireFields(row: CsvRow, fields: String*): Either[Vector[String], Unit] =
    errorsToEither(requireFieldErrors(row, fields*))

  def requireFieldErrors(row: CsvRow, fields: String*): Vector[String] =
    fields.toVector
      .filter(field => row.value(field).forall(_.trim.isEmpty))
      .map(field => s"missing $field")

  def coordinateErrors(row: CsvRow, latField: String, lngField: String): Vector[String] =
    decimalRangeError(row, latField, -90, 90) ++ decimalRangeError(row, lngField, -180, 180)

  def decimalRangeError(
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

  def intPositiveErrors(row: CsvRow, field: String, optional: Boolean): Vector[String] =
    row.value(field) match {
      case None if optional                           => Vector.empty
      case None                                       => Vector(s"missing $field")
      case Some(raw) if raw.toIntOption.exists(_ > 0) => Vector.empty
      case Some(_)                                    => Vector(s"$field must be positive")
    }

  def decimalNonNegativeErrors(row: CsvRow, field: String): Vector[String] =
    row.value(field).toVector.flatMap { raw =>
      Try(BigDecimal(raw)).toOption match {
        case Some(value) if value >= 0 => Vector.empty
        case Some(_)                   => Vector(s"$field must be non-negative")
        case None                      => Vector(s"$field must be a decimal")
      }
    }

  def instantErrors(row: CsvRow, field: String): Vector[String] =
    row
      .value(field)
      .toVector
      .filter(raw => Try(Instant.parse(raw)).isFailure)
      .map(_ => s"$field must be ISO-8601 instant")

  def instantErrorsOptional(row: CsvRow, field: String): Vector[String] = instantErrors(row, field)

  def enumErrors(row: CsvRow, field: String, valid: Set[String]): Vector[String] =
    row.value(field).toVector.filterNot(valid).map(value => s"$field has invalid value $value")

  def booleanErrors(row: CsvRow, field: String): Vector[String] =
    row
      .value(field)
      .toVector
      .filterNot(value => Set("true", "false")(value.toLowerCase))
      .map(_ => s"$field must be true or false")

  def errorsToEither(errors: Vector[String]): Either[Vector[String], Unit] =
    if (errors.isEmpty) Right(()) else Left(errors)
}
