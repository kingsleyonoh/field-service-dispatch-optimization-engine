package auth

import app.AppConfig
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.Assertions.fail
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import java.sql.{Connection, DriverManager}
import java.util.UUID
import scala.io.Source
import scala.util.Try

final class AuthPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[AuthPostgreSQLContainer](imageName)

trait AuthRoutesPostgresSupport extends BeforeAndAfterAll {
  this: AnyWordSpec with ScalatestRouteTest =>

  protected val jwtSecret = "test-jwt-secret-for-auth-routes"
  protected var connection: Option[Connection] = None
  private var container: Option[AuthPostgreSQLContainer] = None
  private var authRoutes: Option[AuthRoutes] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (AuthRoutesIntegrationSupport.dockerIsAvailable) {
      val postgres = AuthPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      AuthRoutesIntegrationSupport.applyMigration(jdbc)
      val config = AuthRoutesIntegrationSupport.authConfig(
        postgres.getJdbcUrl,
        jwtSecret,
        selfRegistration = true
      )
      container = Some(postgres)
      connection = Some(jdbc)
      authRoutes = Some(AuthRoutes(config, jdbc))
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  protected def withRoutes(test: AuthRoutes => Unit): Unit =
    authRoutes match {
      case Some(routes) => test(routes)
      case None => cancel("Docker is unavailable; auth route integration tests require PostgreSQL")
    }
}

object AuthRoutesIntegrationSupport extends Matchers {
  def authConfig(jdbcUrl: String, jwtSecret: String, selfRegistration: Boolean): AppConfig =
    AppConfig
      .fromMap(
        Map(
          "APP_ENV" -> "test",
          "JWT_SECRET" -> jwtSecret,
          "API_KEY_PEPPER" -> "test-api-key-pepper-for-auth-routes",
          "DATABASE_URL" -> jdbcUrl,
          "REDIS_URL" -> "redis://localhost:6379",
          "SELF_REGISTRATION_ENABLED" -> selfRegistration.toString
        )
      )
      .toOption
      .get

  def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess

  def applyMigration(db: Connection): Unit = {
    val migration = Source.fromFile("migrations/001_core_dispatch_schema.sql")
    try {
      val statement = db.createStatement()
      try statement.execute(migration.mkString)
      finally statement.close()
    } finally migration.close()
  }

  def extractJsonString(body: String, key: String): String = {
    val pattern = ("\\\"" + key + "\\\":\\\"([^\\\"]+)\\\"").r
    pattern.findFirstMatchIn(body).map(_.group(1)).getOrElse(fail(s"missing $key in $body"))
  }

  def storedTenantHash(connection: Connection, rawApiKey: String): Boolean = {
    val statement = connection.prepareStatement("select 1 from tenants where api_key_hash = ?")
    try {
      statement.setString(1, rawApiKey)
      val rows = statement.executeQuery()
      rows.next()
    } finally statement.close()
  }

  def insertTenantWithUser(
      connection: Connection,
      tenantName: String,
      displayName: String,
      email: String,
      password: String,
      role: String
  ): (String, String) = {
    val tenantId = UUID.randomUUID()
    val userId = UUID.randomUUID()
    val tenantStatement = connection.prepareStatement(
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, address, registration, contact, timezone)
        |values (?, ?, ?, ?, ?, ?, jsonb_build_object('line1', ?, 'city', ?, 'country', ?),
        |jsonb_build_object('company_number', ?), jsonb_build_object('email', ?, 'phone', ?), 'UTC')""".stripMargin
    )
    try {
      tenantStatement.setObject(1, tenantId)
      tenantStatement.setString(2, tenantName)
      tenantStatement.setString(3, s"hash-${UUID.randomUUID()}")
      tenantStatement.setString(4, s"$displayName Ltd")
      tenantStatement.setString(5, s"$displayName Limited")
      tenantStatement.setString(6, displayName)
      tenantStatement.setString(7, s"$displayName Yard")
      tenantStatement.setString(8, s"$displayName City")
      tenantStatement.setString(9, s"${displayName.take(2).toUpperCase}")
      tenantStatement.setString(10, s"$displayName-REG")
      tenantStatement.setString(11, s"ops-${UUID.randomUUID()}@example.test")
      tenantStatement.setString(12, s"phone-$tenantName")
      tenantStatement.executeUpdate()
    } finally tenantStatement.close()

    val userStatement = connection.prepareStatement(
      "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, ?, ?, ?)"
    )
    try {
      userStatement.setObject(1, userId)
      userStatement.setObject(2, tenantId)
      userStatement.setString(3, email)
      userStatement.setString(4, Security.passwordHash(password))
      userStatement.setString(5, s"$displayName User")
      userStatement.setString(6, role)
      userStatement.executeUpdate()
    } finally userStatement.close()
    (tenantId.toString, userId.toString)
  }

  def updateUserRole(
      connection: Connection,
      tenantId: String,
      userId: String,
      role: String
  ): Unit = {
    val statement = connection.prepareStatement(
      "update users set role = ? where tenant_id = ? and id = ?"
    )
    try {
      statement.setString(1, role)
      statement.setObject(2, UUID.fromString(tenantId))
      statement.setObject(3, UUID.fromString(userId))
      statement.executeUpdate() shouldBe 1
    } finally statement.close()
  }

  def setUserActive(
      connection: Connection,
      tenantId: String,
      userId: String,
      isActive: Boolean
  ): Unit = {
    val statement = connection.prepareStatement(
      "update users set is_active = ? where tenant_id = ? and id = ?"
    )
    try {
      statement.setBoolean(1, isActive)
      statement.setObject(2, UUID.fromString(tenantId))
      statement.setObject(3, UUID.fromString(userId))
      statement.executeUpdate() shouldBe 1
    } finally statement.close()
  }
}
