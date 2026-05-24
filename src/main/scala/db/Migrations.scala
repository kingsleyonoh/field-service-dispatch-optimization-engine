package db

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.sql.Connection

import scala.jdk.CollectionConverters.*

object Migrations {
  def applyAll(connection: Connection): Either[String, Int] = {
    val migrationsDir = Paths.get("migrations")
    if (!Files.exists(migrationsDir)) Right(0)
    else {
      val files = Files.list(migrationsDir)
      try {
        val migrationFiles = files
          .iterator()
          .asScala
          .toVector
          .filter(path => path.getFileName.toString.endsWith(".sql"))
          .sortBy(_.getFileName.toString)
        migrationFiles.foldLeft[Either[String, Int]](Right(0)) { case (acc, path) =>
          acc.flatMap { count =>
            val sql = Files.readString(path, StandardCharsets.UTF_8)
            val statement = connection.createStatement()
            try {
              statement.execute(sql)
              Right(count + 1)
            } catch {
              case error: Exception =>
                Left(s"Failed to apply ${path.getFileName}: ${error.getMessage}")
            } finally statement.close()
          }
        }
      } finally files.close()
    }
  }
}
