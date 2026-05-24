package auth

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import AuthRoutesIntegrationSupport.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import java.util.UUID

class AuthPrincipalResolutionIntegrationSpec
    extends AnyWordSpec
    with Matchers
    with ScalatestRouteTest
    with AuthRoutesPostgresSupport {

  "Auth principal resolution" should {
    "reject tenant-ambiguous login and resolve explicit tenant login deterministically" in withRoutes {
      routes =>
        val sharedEmail = s"shared-${UUID.randomUUID()}@example.test"
        val password = "correct horse battery staple"
        val firstTenantName = s"ambiguous-a-${UUID.randomUUID()}"
        val secondTenantName = s"ambiguous-b-${UUID.randomUUID()}"
        insertTenantWithUser(
          connection.get,
          firstTenantName,
          "Ambiguous A",
          sharedEmail,
          password,
          "dispatcher"
        )
        insertTenantWithUser(
          connection.get,
          secondTenantName,
          "Ambiguous B",
          sharedEmail,
          password,
          "supervisor"
        )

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
        connection.get,
        s"current-user-${UUID.randomUUID()}",
        "Current User Tenant",
        email,
        "correct horse battery staple",
        "dispatcher"
      )
      val staleJwt = Security.issueJwt(tenantId, userId, TenantRole.Dispatcher, jwtSecret)

      updateUserRole(connection.get, tenantId, userId, "supervisor")
      Get("/tenants/me").withHeaders(
        akka.http.scaladsl.model.headers
          .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(staleJwt))
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("\"role\":\"supervisor\"")
        body should not include "\"role\":\"dispatcher\""
      }

      setUserActive(connection.get, tenantId, userId, isActive = false)
      Get("/tenants/me").withHeaders(
        akka.http.scaladsl.model.headers
          .Authorization(akka.http.scaladsl.model.headers.OAuth2BearerToken(staleJwt))
      ) ~> routes.routes ~> check {
        status shouldBe StatusCodes.Forbidden
        responseAs[String] should include("TENANT_INACTIVE")
      }
    }
  }
}
