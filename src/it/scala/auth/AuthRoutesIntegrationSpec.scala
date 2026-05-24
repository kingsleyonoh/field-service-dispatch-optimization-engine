package auth

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppConfig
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

class AuthRoutesIntegrationSpec
    extends AnyWordSpec
    with Matchers
    with ScalatestRouteTest
    with BeforeAndAfterAll {
  private val jwtSecret = "test-jwt-secret-for-auth-routes"
  private var container: Option[AuthPostgreSQLContainer] = None
  private var connection: Option[Connection] = None
  private var authRoutes: Option[AuthRoutes] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (dockerIsAvailable) {
      val postgres = AuthPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      applyMigration(jdbc)
      val config = AppConfig
        .fromMap(
          Map(
            "APP_ENV" -> "test",
            "JWT_SECRET" -> jwtSecret,
            "API_KEY_PEPPER" -> "test-api-key-pepper-for-auth-routes",
            "DATABASE_URL" -> postgres.getJdbcUrl,
            "REDIS_URL" -> "redis://localhost:6379",
            "SELF_REGISTRATION_ENABLED" -> "true"
          )
        )
        .toOption
        .get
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

  "Tenant registration, login, and tenant resolution routes" should {
    "register a tenant, display the raw API key once, hash stored secrets, login, and resolve /tenants/me with JWT and API key" in withRoutes {
      routes =>
        val email = s"admin-${UUID.randomUUID()}@dispatch.example"
        val registrationJson = s"""{
        "tenant_name":"alpha-${UUID.randomUUID()}",
        "legal_name":"Alpha Field Ops Ltd",
        "full_legal_name":"Alpha Field Operations Limited",
        "display_name":"Alpha Dispatch",
        "timezone":"Europe/London",
        "contact_email":"ops-alpha@example.test",
        "admin_email":"$email",
        "admin_password":"correct horse battery staple",
        "admin_name":"Alpha Admin"
      }"""

        Post(
          "/api/tenants/register",
          HttpEntity(ContentTypes.`application/json`, registrationJson)
        ) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Created
          val body = responseAs[String]
          body should include("\"api_key\":")
          body should include("\"tenant_id\":")
          body should include("Alpha Dispatch")
          val apiKey = extractJsonString(body, "api_key")
          apiKey should startWith("fsd_")
          storedTenantHash(apiKey) shouldBe false

          Post(
            "/api/auth/login",
            HttpEntity(
              ContentTypes.`application/json`,
              s"""{"email":"$email","password":"correct horse battery staple"}"""
            )
          ) ~> routes.routes ~> check {
            status shouldBe StatusCodes.OK
            val loginBody = responseAs[String]
            val jwt = extractJsonString(loginBody, "token")
            jwt.split("\\.").length shouldBe 3

            Get("/tenants/me").withHeaders(
              akka.http.scaladsl.model.headers
                .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(jwt))
            ) ~> routes.routes ~> check {
              status shouldBe StatusCodes.OK
              val meBody = responseAs[String]
              meBody should include("Alpha Field Ops Ltd")
              meBody should include("Europe/London")
              meBody should not include "correct horse battery staple"
              meBody should not include apiKey
            }
          }

          Get("/tenants/me").withHeaders(
            akka.http.scaladsl.model.headers.RawHeader("X-API-Key", apiKey)
          ) ~> routes.routes ~> check {
            status shouldBe StatusCodes.OK
            responseAs[String] should include("Alpha Dispatch")
          }
        }
    }

    "reject disabled registration, duplicate tenants, bad login, and missing tenant credentials" in withRoutes {
      routes =>
        val disabledConfig = AppConfig
          .fromMap(
            Map(
              "APP_ENV" -> "test",
              "JWT_SECRET" -> jwtSecret,
              "API_KEY_PEPPER" -> "test-api-key-pepper-for-auth-routes",
              "DATABASE_URL" -> "jdbc:postgresql://unused/unused",
              "REDIS_URL" -> "redis://localhost:6379",
              "SELF_REGISTRATION_ENABLED" -> "false"
            )
          )
          .toOption
          .get
        val disabledRoutes = AuthRoutes(disabledConfig, connection.get)
        Post(
          "/api/tenants/register",
          HttpEntity(ContentTypes.`application/json`, "{}")
        ) ~> disabledRoutes.routes ~> check {
          status shouldBe StatusCodes.Forbidden
          responseAs[String] should include("SELF_REGISTRATION_DISABLED")
        }

        val tenantName = s"duplicate-${UUID.randomUUID()}"
        val body =
          s"""{"tenant_name":"$tenantName","legal_name":"Dup Ltd","full_legal_name":"Duplicate Limited","display_name":"Dup Dispatch","timezone":"UTC","contact_email":"dup@example.test","admin_email":"dup-${UUID
              .randomUUID()}@example.test","admin_password":"correct horse battery staple","admin_name":"Dup Admin"}"""
        Post(
          "/api/tenants/register",
          HttpEntity(ContentTypes.`application/json`, body)
        ) ~> routes.routes ~> check { status shouldBe StatusCodes.Created }
        Post(
          "/api/tenants/register",
          HttpEntity(ContentTypes.`application/json`, body.replace("Dup Admin", "Dup Admin Two"))
        ) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Conflict
          responseAs[String] should include("TENANT_EXISTS")
        }

        Post(
          "/api/auth/login",
          HttpEntity(
            ContentTypes.`application/json`,
            "{\"email\":\"missing@example.test\",\"password\":\"wrong\"}"
          )
        ) ~> routes.routes ~> check {
          status shouldBe StatusCodes.Unauthorized
          responseAs[String] should include("INVALID_CREDENTIALS")
        }

        Get("/tenants/me") ~> routes.routes ~> check {
          status shouldBe StatusCodes.Unauthorized
          responseAs[String] should include("TENANT_CREDENTIALS_REQUIRED")
        }
    }

    "reject tenant-ambiguous login and resolve explicit tenant login deterministically" in withRoutes {
      routes =>
        val sharedEmail = s"shared-${UUID.randomUUID()}@example.test"
        val password = "correct horse battery staple"
        val firstTenantName = s"ambiguous-a-${UUID.randomUUID()}"
        val secondTenantName = s"ambiguous-b-${UUID.randomUUID()}"
        insertTenantWithUser(firstTenantName, "Ambiguous A", sharedEmail, password, "dispatcher")
        insertTenantWithUser(secondTenantName, "Ambiguous B", sharedEmail, password, "supervisor")

        Post(
          "/api/auth/login",
          HttpEntity(
            ContentTypes.`application/json`,
            s"""{"email":"$sharedEmail","password":"$password"}"""
          )
        ) ~> routes.routes ~> check {
          status shouldBe StatusCodes.BadRequest
          responseAs[String] should include("TENANT_REQUIRED")
        }

        Post(
          "/api/auth/login",
          HttpEntity(
            ContentTypes.`application/json`,
            s"""{"tenant_name":"$secondTenantName","email":"$sharedEmail","password":"$password"}"""
          )
        ) ~> routes.routes ~> check {
          status shouldBe StatusCodes.OK
          val jwt = extractJsonString(responseAs[String], "token")

          Get("/tenants/me").withHeaders(
            akka.http.scaladsl.model.headers
              .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(jwt))
          ) ~> routes.routes ~> check {
            status shouldBe StatusCodes.OK
            val body = responseAs[String]
            body should include("Ambiguous B")
            body should include("\"role\":\"supervisor\"")
          }
        }
    }

    "resolves JWT principals against the current active user row" in withRoutes { routes =>
      val email = s"current-user-${UUID.randomUUID()}@example.test"
      val (tenantId, userId) = insertTenantWithUser(
        s"current-user-${UUID.randomUUID()}",
        "Current User Tenant",
        email,
        "correct horse battery staple",
        "dispatcher"
      )
      val staleJwt = Security.issueJwt(tenantId, userId, TenantRole.Dispatcher, jwtSecret)

      updateUserRole(tenantId, userId, "supervisor")
      Get("/tenants/me").withHeaders(
        akka.http.scaladsl.model.headers
          .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(staleJwt))
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("\"role\":\"supervisor\"")
        body should not include "\"role\":\"dispatcher\""
      }

      setUserActive(tenantId, userId, isActive = false)
      Get("/tenants/me").withHeaders(
        akka.http.scaladsl.model.headers
          .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(staleJwt))
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("TENANT_INACTIVE")
      }
    }
  }

  private def withRoutes(test: AuthRoutes => Unit): Unit =
    authRoutes match {
      case Some(routes) => test(routes)
      case None => cancel("Docker is unavailable; auth route integration tests require PostgreSQL")
    }

  private def applyMigration(db: Connection): Unit = {
    val migration = Source.fromFile("migrations/001_core_dispatch_schema.sql")
    try {
      val statement = db.createStatement()
      try statement.execute(migration.mkString)
      finally statement.close()
    } finally migration.close()
  }

  private def extractJsonString(body: String, key: String): String = {
    val pattern = ("\\\"" + key + "\\\":\\\"([^\\\"]+)\\\"").r
    pattern.findFirstMatchIn(body).map(_.group(1)).getOrElse(fail(s"missing $key in $body"))
  }

  private def storedTenantHash(rawApiKey: String): Boolean = {
    val statement = connection.get.prepareStatement("select 1 from tenants where api_key_hash = ?")
    try {
      statement.setString(1, rawApiKey)
      val rows = statement.executeQuery()
      rows.next()
    } finally statement.close()
  }

  private def insertTenantWithUser(
      tenantName: String,
      displayName: String,
      email: String,
      password: String,
      role: String
  ): (String, String) = {
    val tenantId = UUID.randomUUID()
    val userId = UUID.randomUUID()
    val tenantStatement = connection.get.prepareStatement(
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, contact, timezone)
        |values (?, ?, ?, ?, ?, ?, jsonb_build_object('email', ?), 'UTC')""".stripMargin
    )
    try {
      tenantStatement.setObject(1, tenantId)
      tenantStatement.setString(2, tenantName)
      tenantStatement.setString(3, s"hash-${UUID.randomUUID()}")
      tenantStatement.setString(4, s"$displayName Ltd")
      tenantStatement.setString(5, s"$displayName Limited")
      tenantStatement.setString(6, displayName)
      tenantStatement.setString(7, s"ops-${UUID.randomUUID()}@example.test")
      tenantStatement.executeUpdate()
    } finally tenantStatement.close()

    val userStatement = connection.get.prepareStatement(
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

  private def updateUserRole(tenantId: String, userId: String, role: String): Unit = {
    val statement = connection.get.prepareStatement(
      "update users set role = ? where tenant_id = ? and id = ?"
    )
    try {
      statement.setString(1, role)
      statement.setObject(2, UUID.fromString(tenantId))
      statement.setObject(3, UUID.fromString(userId))
      statement.executeUpdate() shouldBe 1
    } finally statement.close()
  }

  private def setUserActive(tenantId: String, userId: String, isActive: Boolean): Unit = {
    val statement = connection.get.prepareStatement(
      "update users set is_active = ? where tenant_id = ? and id = ?"
    )
    try {
      statement.setBoolean(1, isActive)
      statement.setObject(2, UUID.fromString(tenantId))
      statement.setObject(3, UUID.fromString(userId))
      statement.executeUpdate() shouldBe 1
    } finally statement.close()
  }

  private def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess
}
