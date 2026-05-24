package db

import java.sql.{Connection, DriverManager, SQLException}
import java.util.UUID

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import scala.io.Source
import scala.util.Try

final class CoreSchemaPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[CoreSchemaPostgreSQLContainer](imageName)

trait CoreDispatchSchemaIntegrationSupport extends BeforeAndAfterAll with Matchers {
  this: AnyWordSpec =>

  private var container: Option[CoreSchemaPostgreSQLContainer] = None
  private var connection: Option[Connection] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (dockerIsAvailable) {
      val postgres = CoreSchemaPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      container = Some(postgres)
      connection = Some(jdbc)
      applyMigration(jdbc)
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  protected def withDb(test: Connection => Unit): Unit =
    connection match {
      case Some(db) => test(db)
      case None =>
        cancel("Docker is unavailable; PostgreSQL schema migration tests require a live database")
    }

  protected def tableColumns(db: Connection, tableName: String): Set[String] = {
    val query =
      """select column_name from information_schema.columns where table_schema = 'public' and table_name = ?"""
    val statement = db.prepareStatement(query)
    try {
      statement.setString(1, tableName)
      val results = statement.executeQuery()
      Iterator.continually(results).takeWhile(_.next()).map(_.getString("column_name")).toSet
    } finally statement.close()
  }

  protected def foreignKeys(db: Connection, tableName: String): Set[String] = {
    val query =
      """
        |select kcu.column_name, ccu.table_name as foreign_table, ccu.column_name as foreign_column
        |from information_schema.table_constraints tc
        |join information_schema.key_column_usage kcu
        |  on tc.constraint_name = kcu.constraint_name and tc.table_schema = kcu.table_schema
        |join information_schema.constraint_column_usage ccu
        |  on ccu.constraint_name = tc.constraint_name and ccu.table_schema = tc.table_schema
        |where tc.constraint_type = 'FOREIGN KEY' and tc.table_schema = 'public' and tc.table_name = ?
        |""".stripMargin
    val statement = db.prepareStatement(query)
    try {
      statement.setString(1, tableName)
      val results = statement.executeQuery()
      Iterator
        .continually(results)
        .takeWhile(_.next())
        .map(result =>
          s"${result.getString("column_name")}->${result.getString("foreign_table")}.${result.getString("foreign_column")}"
        )
        .toSet
    } finally statement.close()
  }

  protected def insertTenant(db: Connection, id: UUID, name: String, apiKeyHash: String): Unit =
    execute(
      db,
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name)
        |values (?, ?, ?, ?, ?, ?)""".stripMargin,
      id,
      name,
      apiKeyHash,
      s"$name Legal Ltd",
      s"$name Full Legal Limited",
      s"$name Dispatch"
    )

  protected def execute(db: Connection, sql: String, params: Any*): Unit = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      statement.executeUpdate()
    } finally statement.close()
  }

  protected def duplicateFailure(body: => Unit): Unit = sqlStateFailure("23505", body)
  protected def checkFailure(body: => Unit): Unit = sqlStateFailure("23514", body)
  protected def foreignKeyFailure(body: => Unit): Unit = sqlStateFailure("23503", body)

  private def applyMigration(db: Connection): Unit = {
    val migration = Source.fromFile("migrations/001_core_dispatch_schema.sql")
    try {
      val statement = db.createStatement()
      try statement.execute(migration.mkString)
      finally statement.close()
    } finally migration.close()
  }

  private def sqlStateFailure(expected: String, body: => Unit): Unit = {
    val error = intercept[SQLException](body)
    error.getSQLState shouldBe expected
  }

  private def dockerIsAvailable: Boolean =
    Try(DockerClientFactory.instance().client().pingCmd().exec()).isSuccess
}
