package app

import db.Migrations
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import java.sql.{Connection, DriverManager}
import scala.util.Try

final class SetupPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[SetupPostgreSQLContainer](imageName)

class SetupIntegrationSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  private var container: Option[SetupPostgreSQLContainer] = None
  private var connection: Option[Connection] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (dockerIsAvailable) {
      val postgres = SetupPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      Migrations.applyAll(jdbc).left.foreach(fail(_))
      container = Some(postgres)
      connection = Some(jdbc)
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  "First-run setup seed" should {
    "create complete demo tenant data and remain idempotent on rerun" in withDb { db =>
      val first = Setup.seedDemo(db, "test-api-key-pepper-for-setup")
      val second = Setup.seedDemo(db, "test-api-key-pepper-for-setup")

      first.apiKey should startWith("fsd_")
      second.apiKey should startWith("fsd_")
      scalar("select count(*) from tenants where name = 'demo-dispatch'") shouldBe 1
      scalar(
        "select count(*) from users where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) shouldBe 4
      scalar(
        "select count(*) from skills where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) shouldBe 6
      scalar(
        "select count(*) from technicians where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) shouldBe 3
      scalar(
        "select count(*) from technician_skills where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) should be >= 6
      scalar(
        "select count(*) from jobs where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) shouldBe 4
      scalar(
        "select count(*) from travel_matrix_entries where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) should be >= 4
      scalar(
        "select count(*) from objective_settings where tenant_id = (select id from tenants where name = 'demo-dispatch')"
      ) shouldBe 1
      tenantIdentityField("legal_name") shouldBe "Demo Field Service Ltd"
      tenantIdentityField("timezone") shouldBe "Europe/London"
    }
  }

  private def withDb(test: Connection => Unit): Unit =
    connection match {
      case Some(db) => test(db)
      case None     => cancel("Docker is unavailable; setup integration tests require PostgreSQL")
    }

  private def scalar(sql: String): Int = {
    val statement = connection.get.prepareStatement(sql)
    try {
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  private def tenantIdentityField(column: String): String = {
    val statement =
      connection.get.prepareStatement(s"select $column from tenants where name = 'demo-dispatch'")
    try {
      val rows = statement.executeQuery()
      rows.next()
      rows.getString(1)
    } finally statement.close()
  }

  private def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess
}
