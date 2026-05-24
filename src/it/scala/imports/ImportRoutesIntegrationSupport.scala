package imports

import akka.http.scaladsl.model.{ContentTypes, HttpEntity}
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppConfig
import auth.Security
import db.Migrations
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.containers.PostgreSQLContainer

import java.sql.{Connection, DriverManager}
import java.util.UUID

final class ImportPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[ImportPostgreSQLContainer](imageName)

trait ImportRoutesIntegrationSupport extends BeforeAndAfterAll with Matchers {
  this: AnyWordSpec with ScalatestRouteTest =>

  protected var container: Option[ImportPostgreSQLContainer] = None
  protected var connection: Option[Connection] = None
  protected var routesUnderTest: Option[ImportRoutes] = None
  protected var authHeader: Option[RawHeader] = None
  protected var otherTenantId: Option[UUID] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (ImportRoutesSupportSql.dockerIsAvailable) {
      val postgres = ImportPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      Migrations.applyAll(jdbc).left.foreach(fail(_))
      val config = ImportRoutesSupportSql.importConfig(postgres.getJdbcUrl)
      val apiKey = "fsd_import_test_key"
      val tenantId =
        ImportRoutesSupportSql.insertTenant(jdbc, "import-alpha", apiKey, config.apiKeyPepper)
      otherTenantId = Some(
        ImportRoutesSupportSql.insertTenant(
          jdbc,
          "import-beta",
          "fsd_other_key",
          config.apiKeyPepper
        )
      )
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

  protected def withRoutes(test: ImportRoutes => Unit): Unit =
    routesUnderTest match {
      case Some(routes) => test(routes)
      case None =>
        cancel("Docker is unavailable; import route integration tests require PostgreSQL")
    }

  protected def postCsv(routes: ImportRoutes, path: String, csv: String)(
      assertion: String => Unit
  ): Unit =
    Post(path, HttpEntity(ContentTypes.`text/csv(UTF-8)`, csv)).withHeaders(authHeader.get) ~>
      routes.routes ~> check(assertion(responseAs[String]))

  protected def postCsvWithBearer(routes: ImportRoutes, path: String, csv: String, token: String)(
      assertion: String => Unit
  ): Unit =
    Post(path, HttpEntity(ContentTypes.`text/csv(UTF-8)`, csv)).withHeaders(
      akka.http.scaladsl.model.headers.Authorization(
        akka.http.scaladsl.model.headers.OAuth2BearerToken(token)
      )
    ) ~> routes.routes ~> check(assertion(responseAs[String]))

  protected def postCsvReturningBatchId(routes: ImportRoutes, path: String, csv: String)(
      assertion: String => Unit
  ): String = {
    var responseBody = ""
    Post(path, HttpEntity(ContentTypes.`text/csv(UTF-8)`, csv)).withHeaders(authHeader.get) ~>
      routes.routes ~> check {
        responseBody = responseAs[String]
        assertion(responseBody)
      }
    "\"batch_id\":\"([0-9a-f-]+)\"".r.findFirstMatchIn(responseBody).map(_.group(1)).get
  }

  protected def configWithImportLimits(maxRows: Int, maxBodyBytes: Int): AppConfig =
    ImportRoutesSupportSql.importConfig(
      container.get.getJdbcUrl,
      Map(
        "MAX_IMPORT_ROWS" -> maxRows.toString,
        "MAX_IMPORT_BODY_BYTES" -> maxBodyBytes.toString
      )
    )

  protected def insertUserAndJwt(role: String): String =
    insertUserAndJwtForTenant(currentTenantId(), role)

  protected def insertUserAndJwtForTenant(tenantId: UUID, role: String): String = {
    val userId = UUID.randomUUID()
    ImportRoutesSupportSql.insertUser(connection.get, tenantId, userId, role)
    Security.issueJwt(
      tenantId.toString,
      userId.toString,
      auth.TenantRole.fromString(role).get,
      "test-jwt-secret-for-import-routes"
    )
  }

  protected def countRows(table: String): Int = tenantCount(
    s"select count(*) from $table where tenant_id = ?"
  )

  protected def otherTenantRowCount(table: String): Int =
    ImportRoutesSupportSql.tenantCount(
      connection.get,
      otherTenantId.get,
      s"select count(*) from $table where tenant_id = ?"
    )

  protected def countRowsByRef(table: String, externalRef: String): Int =
    tenantCount(
      s"select count(*) from $table where tenant_id = ? and external_ref = ?",
      externalRef
    )

  protected def countRowsByCode(table: String, code: String): Int =
    tenantCount(s"select count(*) from $table where tenant_id = ? and code = ?", code)

  protected def jobStringField(externalRef: String, column: String): String = {
    val statement = connection.get.prepareStatement(
      s"select $column from jobs where tenant_id = ? and external_ref = ?"
    )
    try {
      statement.setObject(1, currentTenantId())
      statement.setString(2, externalRef)
      val rows = statement.executeQuery()
      if (rows.next()) rows.getString(1) else ""
    } finally statement.close()
  }

  private def currentTenantId(): UUID = ImportRoutesSupportSql.currentTenantId(connection.get)

  private def tenantCount(query: String, secondParam: String = ""): Int =
    ImportRoutesSupportSql.tenantCount(connection.get, currentTenantId(), query, secondParam)
}
