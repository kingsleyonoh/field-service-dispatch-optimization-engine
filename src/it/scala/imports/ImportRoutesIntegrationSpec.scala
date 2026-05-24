package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppConfig
import auth.Security
import db.Migrations
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import java.sql.{Connection, DriverManager}
import java.util.UUID
import scala.util.Try

final class ImportPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[ImportPostgreSQLContainer](imageName)

class ImportRoutesIntegrationSpec
    extends AnyWordSpec
    with Matchers
    with ScalatestRouteTest
    with BeforeAndAfterAll {
  private var container: Option[ImportPostgreSQLContainer] = None
  private var connection: Option[Connection] = None
  private var routesUnderTest: Option[ImportRoutes] = None
  private var authHeader: Option[RawHeader] = None
  private var otherTenantId: Option[UUID] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (dockerIsAvailable) {
      val postgres = ImportPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      Migrations.applyAll(jdbc).left.foreach(fail(_))
      val config = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> "test-jwt-secret-for-import-routes",
            "API_KEY_PEPPER" -> "test-api-key-pepper-for-import-routes",
            "DATABASE_URL" -> postgres.getJdbcUrl,
            "REDIS_URL" -> "redis://localhost:6379",
            "SELF_REGISTRATION_ENABLED" -> "true"
          )
        )
        .toOption
        .get
      val apiKey = "fsd_import_test_key"
      val tenantId = insertTenant(jdbc, "import-alpha", apiKey, config.apiKeyPepper)
      otherTenantId = Some(insertTenant(jdbc, "import-beta", "fsd_other_key", config.apiKeyPepper))
      container = Some(postgres)
      connection = Some(jdbc)
      routesUnderTest = Some(ImportRoutes(config, jdbc))
      authHeader = Some(RawHeader("X-API-Key", apiKey))
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  "CSV import routes" should {
    "import technicians, skills, technician skill mappings, and jobs through tenant-scoped endpoints" in withRoutes {
      routes =>
        postCsv(
          routes,
          "/api/imports/skills",
          "code,name\nelectrical,Electrical\nhvac,HVAC\nemergency_response,Emergency Response\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"skills\"")
          body should include("\"success_count\":3")
        }

        postCsv(
          routes,
          "/api/imports/technicians",
          "external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-1,Aisha Khan,51.500000,-0.120000,480,true,active\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"technicians\"")
          body should include("\"success_count\":1")
        }

        postCsv(
          routes,
          "/api/imports/technician_skills",
          "technician_external_ref,skill_code,level\nTECH-1,electrical,expert\nTECH-1,hvac,certified\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"technician_skills\"")
          body should include("\"success_count\":2")
        }

        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-1,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical|hvac\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"kind\":\"jobs\"")
          body should include("\"success_count\":1")
        }

        countRows("skills") shouldBe 3
        countRows("technicians") shouldBe 1
        countRows("technician_skills") shouldBe 2
        countRows("jobs") shouldBe 1
        otherTenantRowCount("jobs") shouldBe 0
    }

    "store row-level errors without importing bad rows or cross-tenant skill mappings" in withRoutes {
      routes =>
        postCsv(
          routes,
          "/api/imports/jobs",
          "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-BAD,emergency_callout,emergency,ready,91.0,-0.10,0,not-a-time,electrical|unknown_skill\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("\"error_count\":1")
          body should include("line 2")
          body should include("lat must be between -90 and 90")
          body should include("duration_minutes must be positive")
          body should include("sla_due_at must be ISO-8601 instant")
          body should include("unknown skill unknown_skill")
        }
        countRowsByRef("jobs", "JOB-BAD") shouldBe 0

        postCsv(
          routes,
          "/api/imports/technician_skills",
          "technician_external_ref,skill_code,level\nTECH-OTHER,electrical,expert\n"
        ) { body =>
          status shouldBe StatusCodes.Created
          body should include("\"status\":\"completed_with_errors\"")
          body should include("unknown technician TECH-OTHER")
        }
    }

    "reject unauthenticated imports and role-disallowed skills import" in withRoutes { routes =>
      Post(
        "/api/imports/technicians",
        HttpEntity(ContentTypes.`text/csv(UTF-8)`, "external_ref,name\nTECH-X,X\n")
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Unauthorized
        responseAs[String] should include("TENANT_CREDENTIALS_REQUIRED")
      }

      val dispatcherToken = insertUserAndJwt("dispatcher")
      Post(
        "/api/imports/skills",
        HttpEntity(ContentTypes.`text/csv(UTF-8)`, "code,name\nsolar,Solar\n")
      ).withHeaders(
        akka.http.scaladsl.model.headers.Authorization(
          akka.http.scaladsl.model.headers.OAuth2BearerToken(dispatcherToken)
        )
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("FORBIDDEN_IMPORT")
      }
    }
  }

  private def withRoutes(test: ImportRoutes => Unit): Unit =
    routesUnderTest match {
      case Some(routes) => test(routes)
      case None =>
        cancel("Docker is unavailable; import route integration tests require PostgreSQL")
    }

  private def postCsv(routes: ImportRoutes, path: String, csv: String)(
      assertion: String => Unit
  ): Unit =
    Post(path, HttpEntity(ContentTypes.`text/csv(UTF-8)`, csv)).withHeaders(authHeader.get) ~>
      routes.routes ~> check(assertion(responseAs[String]))

  private def insertTenant(db: Connection, name: String, apiKey: String, pepper: String): UUID = {
    val tenantId = UUID.randomUUID()
    val statement = db.prepareStatement(
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, contact, timezone)
        |values (?, ?, ?, ?, ?, ?, '{"email":"ops@example.test"}'::jsonb, 'UTC')""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, name)
      statement.setString(3, Security.apiKeyHash(apiKey, pepper))
      statement.setString(4, s"$name Legal")
      statement.setString(5, s"$name Legal Limited")
      statement.setString(6, s"$name Dispatch")
      statement.executeUpdate()
    } finally statement.close()
    tenantId
  }

  private def insertUserAndJwt(role: String): String = {
    val tenantId = currentTenantId()
    val userId = UUID.randomUUID()
    val statement = connection.get.prepareStatement(
      "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, 'hash', 'Import User', ?)"
    )
    try {
      statement.setObject(1, userId)
      statement.setObject(2, tenantId)
      statement.setString(3, s"$role-${UUID.randomUUID()}@example.test")
      statement.setString(4, role)
      statement.executeUpdate()
    } finally statement.close()
    Security.issueJwt(
      tenantId.toString,
      userId.toString,
      auth.TenantRole.fromString(role).get,
      "test-jwt-secret-for-import-routes"
    )
  }

  private def currentTenantId(): UUID = {
    val statement =
      connection.get.prepareStatement("select id from tenants where name = 'import-alpha'")
    try {
      val rows = statement.executeQuery()
      rows.next() shouldBe true
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }

  private def countRows(table: String): Int = {
    val statement =
      connection.get.prepareStatement(s"select count(*) from $table where tenant_id = ?")
    try {
      statement.setObject(1, currentTenantId())
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  private def otherTenantRowCount(table: String): Int = {
    val statement =
      connection.get.prepareStatement(s"select count(*) from $table where tenant_id = ?")
    try {
      statement.setObject(1, otherTenantId.get)
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  private def countRowsByRef(table: String, externalRef: String): Int = {
    val statement = connection.get.prepareStatement(
      s"select count(*) from $table where tenant_id = ? and external_ref = ?"
    )
    try {
      statement.setObject(1, currentTenantId())
      statement.setString(2, externalRef)
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  private def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess
}
