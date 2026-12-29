package auth

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes, Uri}
import akka.http.scaladsl.model.headers.{HttpCookie, Location, `Set-Cookie`}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{ErrorResponses, RequestGuards}
import app.{AppConfig, BlockingExecutionContext}
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}

import java.sql.Connection
import java.util.UUID
import scala.util.Try

class AuthRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  val routes: Route =
    pathPrefix("api") {
      path("tenants" / "register") {
        post {
          RequestGuards.boundedBody() { body =>
            complete(BlockingExecutionContext.withConnection(dbProvider)(register(_, body)))
          }
        }
      } ~
        path("auth" / "login") {
          post {
            RequestGuards.boundedBody() { body =>
              complete(BlockingExecutionContext.withConnection(dbProvider)(login(_, body)))
            }
          }
        }
    } ~
      path("tenants" / "me") {
        get {
          optionalHeaderValueByName("X-API-Key") { apiKey =>
            optionalHeaderValueByName("Authorization") { authorization =>
              complete(
                BlockingExecutionContext.withConnection(dbProvider)(db =>
                  resolve(db, apiKey, authorization).fold(identity, tenantProfile)
                )
              )
            }
          }
        }
      }

  private def register(db: Connection, body: String): HttpResponse =
    if (isFormBody(body)) AuthRegistration.register(db, config, body, htmlRegistrationResponse)
    else AuthRegistration.register(db, config, body, jsonResponse)

  private def login(db: Connection, body: String): HttpResponse = {
    val email = SimpleJson.field(body, "email").map(_.trim.toLowerCase).getOrElse("")
    val password = SimpleJson.field(body, "password").getOrElse("")
    val tenantId = SimpleJson.field(body, "tenant_id").map(_.trim).filter(_.nonEmpty)
    val tenantName = SimpleJson.field(body, "tenant_name").map(_.trim).filter(_.nonEmpty)

    parseTenantId(tenantId).fold(
      identity,
      parsedTenantId =>
        AuthSql
          .loginCandidates(db, email, parsedTenantId, tenantName)
          .fold(
            identity,
            candidates => authenticateLogin(candidates, password, isFormBody(body))
          )
    )
  }

  private def authenticateLogin(
      candidates: Vector[LoginCandidate],
      password: String,
      formLogin: Boolean
  ): HttpResponse =
    candidates match {
      case Vector() =>
        ErrorResponses.json("INVALID_CREDENTIALS", "Email or password is invalid", 401)
      case one +: Vector() => authenticateLoginCandidate(one, password, formLogin)
      case _ =>
        ErrorResponses.json(
          "TENANT_REQUIRED",
          "tenant_id or tenant_name is required when an email belongs to multiple tenants",
          400
        )
    }

  def resolve(
      apiKey: Option[String],
      authorization: Option[String]
  ): Either[HttpResponse, AuthenticatedTenant] =
    dbProvider.withConnection(resolve(_, apiKey, authorization))

  def resolve(
      db: Connection,
      apiKey: Option[String],
      authorization: Option[String]
  ): Either[HttpResponse, AuthenticatedTenant] = {
    authorization.collect {
      case value if value.startsWith("Bearer ") => value.stripPrefix("Bearer ").trim
    } match {
      case Some(token) if token.nonEmpty => resolveJwt(db, token)
      case _ =>
        apiKey
          .map(AuthSql.resolveApiKey(db, config, _))
          .getOrElse(
            Left(
              ErrorResponses.json(
                "TENANT_CREDENTIALS_REQUIRED",
                "JWT bearer token or X-API-Key is required",
                401
              )
            )
          )
    }
  }

  private def resolveJwt(
      db: Connection,
      token: String
  ): Either[HttpResponse, AuthenticatedTenant] =
    Security.verifyJwt(token, config.jwtSecret) match {
      case None => Left(ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401))
      case Some(claims) => currentPrincipal(db, claims)
    }

  private def parseTenantId(rawTenantId: Option[String]): Either[HttpResponse, Option[UUID]] =
    rawTenantId
      .map(raw =>
        Try(UUID.fromString(raw)).toEither
          .map(Some(_))
          .left
          .map(_ => ErrorResponses.json("INVALID_TENANT", "tenant_id must be a UUID", 400))
      )
      .getOrElse(Right(None))

  private def authenticateLoginCandidate(
      candidate: LoginCandidate,
      password: String,
      formLogin: Boolean
  ): HttpResponse =
    if (!candidate.userActive || !candidate.tenantActive)
      ErrorResponses.json("TENANT_INACTIVE", "Tenant or user is inactive", 403)
    else if (!Security.verifyPassword(password, candidate.passwordHash))
      ErrorResponses.json("INVALID_CREDENTIALS", "Email or password is invalid", 401)
    else {
      val token = Security.issueJwt(
        candidate.tenantId,
        candidate.userId,
        candidate.role,
        config.jwtSecret,
        ttlSeconds = config.jwtTtlSeconds.toLong
      )
      if (formLogin) sessionRedirect(token)
      else
        jsonResponse(StatusCodes.OK.intValue, JsonValue.obj("token" -> JsonValue.JsString(token)))
    }

  private def currentPrincipal(
      db: Connection,
      claims: JwtClaims
  ): Either[HttpResponse, AuthenticatedTenant] =
    for {
      tenantId <- Try(UUID.fromString(claims.tenantId)).toEither.left.map(_ =>
        ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401)
      )
      userId <- Try(UUID.fromString(claims.userId)).toEither.left.map(_ =>
        ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401)
      )
      authenticated <- AuthSql.currentPrincipalById(db, tenantId, userId)
    } yield authenticated

  private def tenantProfile(authenticated: AuthenticatedTenant): HttpResponse = {
    val tenant = authenticated.tenant
    val snapshot = tenant.identity.snapshot
    jsonResponse(
      StatusCodes.OK.intValue,
      JsonValue.JsObject(
        snapshot.fields ++ Map(
          "tenant_id" -> JsonValue.JsString(tenant.id),
          "name" -> JsonValue.JsString(tenant.name),
          "role" -> JsonValue.JsString(authenticated.principal.role.wireValue)
        )
      )
    )
  }

  private def isFormBody(body: String): Boolean =
    body.contains("=") && !body.trim.startsWith("{")

  private def sessionRedirect(token: String): HttpResponse =
    HttpResponse(
      status = StatusCodes.SeeOther,
      headers = List(
        Location(Uri("/")),
        `Set-Cookie`(
          HttpCookie(
            name = "dispatch_session",
            value = token,
            path = Some("/"),
            secure = config.baseUrl.toLowerCase.startsWith("https://"),
            httpOnly = true,
            extension = Some("SameSite=Lax")
          )
        )
      )
    )

  private def htmlRegistrationResponse(status: Int, value: JsonValue): HttpResponse =
    HttpResponse(
      status = status,
      entity = HttpEntity(
        ContentTypes.`text/html(UTF-8)`,
        s"""<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Tenant registered</title></head><body><main><h1>Tenant registered</h1><p>${escapeHtml(
            SnapshotCodec.render(value)
          )}</p><p><a href="/login">Continue to login</a></p></main></body></html>"""
      )
    )

  private def escapeHtml(value: String): String =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

  private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
    HttpResponse(
      status = status,
      entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
    )
}

object AuthRoutes {
  def apply(config: AppConfig, db: Connection): AuthRoutes =
    new AuthRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): AuthRoutes =
    new AuthRoutes(config, dbProvider)
}
