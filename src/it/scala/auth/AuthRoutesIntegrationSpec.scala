package auth

import akka.http.scaladsl.model.{ContentTypes, FormData, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import AuthRoutesIntegrationSupport.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import java.util.UUID

class AuthRoutesIntegrationSpec
    extends AnyWordSpec
    with Matchers
    with ScalatestRouteTest
    with AuthRoutesPostgresSupport {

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
          storedTenantHash(connection.get, apiKey) shouldBe false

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

    "support browser form registration and login with a session cookie" in withRoutes { routes =>
      val suffix = UUID.randomUUID()
      val email = s"browser-admin-$suffix@dispatch.example"
      Post(
        "/api/tenants/register",
        FormData(
          Map(
            "tenant_name" -> s"browser-$suffix",
            "display_name" -> "Browser Dispatch",
            "admin_name" -> "Browser Admin",
            "admin_email" -> email,
            "admin_password" -> "correct horse battery staple",
            "timezone" -> "Europe/London"
          )
        ).toEntity
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Created
        val body = responseAs[String]
        body should include("Tenant registered")
        body should include("Browser Dispatch")
        body should include("api_key")
      }

      Post(
        "/api/auth/login",
        FormData(
          Map(
            "email" -> email,
            "password" -> "correct horse battery staple",
            "tenant_name" -> s"browser-$suffix"
          )
        ).toEntity
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.SeeOther
        header("Set-Cookie").map(_.value) shouldBe defined
        header("Set-Cookie").get.value should include("dispatch_session=")
        header("Location").map(_.value) shouldBe Some("/")
      }
    }

    "reject disabled registration, duplicate tenants, bad login, and missing tenant credentials" in withRoutes {
      routes =>
        val disabledConfig = authConfig(
          "jdbc:postgresql://unused/unused",
          jwtSecret,
          selfRegistration = false
        )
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
  }
}
