package app

import auth.Security
import db.{Migrations, Pool}

import java.sql.Connection
import java.util.UUID

final case class SetupResult(tenantId: UUID, apiKey: String)

object Setup {
  def main(args: Array[String]): Unit =
    AppConfig.fromEnv() match {
      case Left(error)   => exitWith(s"Configuration error: $error")
      case Right(config) => runSetup(config)
    }

  def seedDemo(db: Connection, apiKeyPepper: String): SetupResult = {
    val demoApiKey = Security.newApiKey()
    val tenantId = SetupPersistence.upsertTenant(db, apiKeyPepper, demoApiKey)
    SetupPersistence.seedUsers(db, tenantId)
    SetupPersistence.seedSkills(db, tenantId)
    SetupPersistence.seedTechnicians(db, tenantId)
    SetupPersistence.seedTechnicianSkills(db, tenantId)
    SetupPersistence.seedJobs(db, tenantId)
    SetupPersistence.seedTravel(db, tenantId)
    SetupPersistence.seedObjectiveSettings(db, tenantId)
    SetupResult(tenantId, demoApiKey)
  }

  private def runSetup(config: AppConfig): Unit =
    Pool.dataSource(config) match {
      case Left(error) => exitWith(s"Database configuration error: $error")
      case Right(pool) =>
        val connection = pool.getConnection
        try {
          applyMigrations(connection)
          val result = seedDemo(connection, config.apiKeyPepper)
          printSeedResult(result)
        } finally connection.close()
    }

  private def applyMigrations(connection: Connection): Unit =
    Migrations.applyAll(connection).left.foreach(error => throw IllegalStateException(error))

  private def printSeedResult(result: SetupResult): Unit = {
    println(s"Demo tenant id: ${result.tenantId}")
    println(s"Demo tenant API key (display once): ${result.apiKey}")
    println(
      "Demo users: admin@example.test, dispatcher@example.test, supervisor@example.test, auditor@example.test"
    )
  }

  private def exitWith(message: String): Nothing = {
    System.err.println(message)
    sys.exit(1)
  }
}
