package auth

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.ErrorResponses
import app.AppConfig
import json.{JsonValue, SnapshotCodec}

import java.sql.{Connection, ResultSet, SQLException}
import java.time.ZoneId
import java.util.UUID
import scala.util.Try

final case class TenantRecord(
    id: String,
    name: String,
    legalName: String,
    fullLegalName: String,
    displayName: String,
    contactEmail: String,
    wordmark: Option[String],
    brandColor: Option[String],
    timezone: String,
    isActive: Boolean
) {
  def identity: TenantIdentity = TenantIdentity(
    legalName = legalName,
    fullLegalName = fullLegalName,
    displayName = displayName,
    address = Map.empty,
    registration = Map.empty,
    contact = Map("email" -> contactEmail).filter(_._2.nonEmpty),
    wordmark = wordmark,
    brandColor = brandColor,
    timezone = ZoneId.of(timezone)
  )
}

final case class AuthenticatedTenant(tenant: TenantRecord, principal: TenantPrincipal)

private final case class LoginCandidate(
    userId: String,
    tenantId: String,
    passwordHash: String,
    role: TenantRole,
    userActive: Boolean,
    tenantActive: Boolean
)

class AuthRoutes(config: AppConfig, db: Connection) {
  val routes: Route =
    pathPrefix("api") {
      path("tenants" / "register") {
        post { entity(as[String]) { body => complete(register(body)) } }
      } ~
        path("auth" / "login") { post { entity(as[String]) { body => complete(login(body)) } } }
    } ~
      path("tenants" / "me") {
        get {
          optionalHeaderValueByName("X-API-Key") { apiKey =>
            optionalHeaderValueByName("Authorization") { authorization =>
              complete(resolve(apiKey, authorization).fold(identity, tenantProfile))
            }
          }
        }
      }

  private def register(body: String): HttpResponse = {
    if (!config.selfRegistrationEnabled)
      return ErrorResponses.json(
        "SELF_REGISTRATION_DISABLED",
        "Tenant self-registration is disabled",
        403
      )

    val required = Seq(
      "tenant_name",
      "legal_name",
      "full_legal_name",
      "display_name",
      "timezone",
      "contact_email",
      "admin_email",
      "admin_password",
      "admin_name"
    )
    val fields =
      required.map(key => key -> SimpleJson.field(body, key).map(_.trim).filter(_.nonEmpty)).toMap
    fields.collectFirst { case (key, None) => key } match {
      case Some(missing) =>
        ErrorResponses.json("INVALID_REGISTRATION", s"Missing required field $missing", 400)
      case None =>
        val tenantId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val apiKey = Security.newApiKey()
        val apiKeyHash = Security.apiKeyHash(apiKey, config.apiKeyPepper)
        val passwordHash = Security.passwordHash(fields("admin_password").get)
        try {
          val tenantStatement = db.prepareStatement(
            """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, contact, timezone)
              |values (?, ?, ?, ?, ?, ?, jsonb_build_object('email', ?), ?)""".stripMargin
          )
          try {
            tenantStatement.setObject(1, tenantId)
            tenantStatement.setString(2, fields("tenant_name").get)
            tenantStatement.setString(3, apiKeyHash)
            tenantStatement.setString(4, fields("legal_name").get)
            tenantStatement.setString(5, fields("full_legal_name").get)
            tenantStatement.setString(6, fields("display_name").get)
            tenantStatement.setString(7, fields("contact_email").get)
            tenantStatement.setString(8, fields("timezone").get)
            tenantStatement.executeUpdate()
          } finally tenantStatement.close()

          val userStatement = db.prepareStatement(
            "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, ?, ?, 'admin')"
          )
          try {
            userStatement.setObject(1, userId)
            userStatement.setObject(2, tenantId)
            userStatement.setString(3, fields("admin_email").get.toLowerCase)
            userStatement.setString(4, passwordHash)
            userStatement.setString(5, fields("admin_name").get)
            userStatement.executeUpdate()
          } finally userStatement.close()

          jsonResponse(
            StatusCodes.Created.intValue,
            JsonValue.obj(
              "tenant_id" -> JsonValue.JsString(tenantId.toString),
              "display_name" -> JsonValue.JsString(fields("display_name").get),
              "api_key" -> JsonValue.JsString(apiKey)
            )
          )
        } catch {
          case error: SQLException if error.getSQLState == "23505" =>
            ErrorResponses.json("TENANT_EXISTS", "Tenant name or administrator already exists", 409)
        }
    }
  }

  private def login(body: String): HttpResponse = {
    val email = SimpleJson.field(body, "email").map(_.trim.toLowerCase).getOrElse("")
    val password = SimpleJson.field(body, "password").getOrElse("")
    val tenantId = SimpleJson.field(body, "tenant_id").map(_.trim).filter(_.nonEmpty)
    val tenantName = SimpleJson.field(body, "tenant_name").map(_.trim).filter(_.nonEmpty)

    parseTenantId(tenantId).fold(
      identity,
      parsedTenantId =>
        loginCandidates(email, parsedTenantId, tenantName).fold(
          identity,
          candidates =>
            candidates match {
              case Vector() =>
                ErrorResponses.json("INVALID_CREDENTIALS", "Email or password is invalid", 401)
              case one +: Vector() => authenticateLoginCandidate(one, password)
              case _ =>
                ErrorResponses.json(
                  "TENANT_REQUIRED",
                  "tenant_id or tenant_name is required when an email belongs to multiple tenants",
                  400
                )
            }
        )
    )
  }

  private def resolve(
      apiKey: Option[String],
      authorization: Option[String]
  ): Either[HttpResponse, AuthenticatedTenant] = {
    authorization.collect {
      case value if value.startsWith("Bearer ") => value.stripPrefix("Bearer ").trim
    } match {
      case Some(token) if token.nonEmpty => resolveJwt(token)
      case _ =>
        apiKey
          .map(resolveApiKey)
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

  private def resolveJwt(token: String): Either[HttpResponse, AuthenticatedTenant] =
    Security.verifyJwt(token, config.jwtSecret) match {
      case None => Left(ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401))
      case Some(claims) => currentPrincipal(claims)
    }

  private def resolveApiKey(rawApiKey: String): Either[HttpResponse, AuthenticatedTenant] = {
    val apiHash = Security.apiKeyHash(rawApiKey, config.apiKeyPepper)
    val statement = db.prepareStatement(
      "select id, name, legal_name, full_legal_name, display_name, contact->>'email' as contact_email, wordmark, brand_color, timezone, is_active from tenants where api_key_hash = ?"
    )
    try {
      statement.setString(1, apiHash)
      val rows = statement.executeQuery()
      if (!rows.next()) Left(ErrorResponses.json("INVALID_API_KEY", "X-API-Key is invalid", 401))
      else {
        val tenant = tenantFromRow(rows)
        if (!tenant.isActive)
          Left(ErrorResponses.json("TENANT_INACTIVE", "Tenant is inactive", 403))
        else Right(AuthenticatedTenant(tenant, TenantPrincipal("api-key", TenantRole.Admin)))
      }
    } finally statement.close()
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

  private def loginCandidates(
      email: String,
      tenantId: Option[UUID],
      tenantName: Option[String]
  ): Either[HttpResponse, Vector[LoginCandidate]] = {
    val tenantFilters = Vector(
      tenantId.map(_ => "t.id = ?"),
      tenantName.map(_ => "lower(t.name) = ?")
    ).flatten
    val filterSql = ("lower(u.email) = ?" +: tenantFilters).mkString(" and ")
    val statement = db.prepareStatement(
      s"""select u.id, u.tenant_id, u.password_hash, u.role, u.is_active, t.is_active as tenant_active
         |from users u join tenants t on t.id = u.tenant_id
         |where $filterSql
         |order by u.tenant_id, u.id""".stripMargin
    )
    try {
      statement.setString(1, email)
      var index = 2
      tenantId.foreach { id =>
        statement.setObject(index, id)
        index += 1
      }
      tenantName.foreach { name =>
        statement.setString(index, name.toLowerCase)
        index += 1
      }
      val rows = statement.executeQuery()
      val candidates = Vector.newBuilder[LoginCandidate]
      while (rows.next()) candidates += loginCandidateFromRow(rows)
      Right(candidates.result())
    } finally statement.close()
  }

  private def loginCandidateFromRow(rows: ResultSet): LoginCandidate = LoginCandidate(
    userId = rows.getObject("id", classOf[UUID]).toString,
    tenantId = rows.getObject("tenant_id", classOf[UUID]).toString,
    passwordHash = rows.getString("password_hash"),
    role = TenantRole.fromString(rows.getString("role")).getOrElse(TenantRole.System),
    userActive = rows.getBoolean("is_active"),
    tenantActive = rows.getBoolean("tenant_active")
  )

  private def authenticateLoginCandidate(
      candidate: LoginCandidate,
      password: String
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
        config.jwtSecret
      )
      jsonResponse(StatusCodes.OK.intValue, JsonValue.obj("token" -> JsonValue.JsString(token)))
    }

  private def currentPrincipal(claims: JwtClaims): Either[HttpResponse, AuthenticatedTenant] =
    for {
      tenantId <- Try(UUID.fromString(claims.tenantId)).toEither.left.map(_ =>
        ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401)
      )
      userId <- Try(UUID.fromString(claims.userId)).toEither.left.map(_ =>
        ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401)
      )
      authenticated <- currentPrincipalById(tenantId, userId)
    } yield authenticated

  private def currentPrincipalById(
      tenantId: UUID,
      userId: UUID
  ): Either[HttpResponse, AuthenticatedTenant] = {
    val statement = db.prepareStatement(
      """select t.id, t.name, t.legal_name, t.full_legal_name, t.display_name,
        |t.contact->>'email' as contact_email, t.wordmark, t.brand_color, t.timezone,
        |t.is_active, u.role as user_role, u.is_active as user_active
        |from tenants t join users u on u.tenant_id = t.id
        |where t.id = ? and u.id = ?""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setObject(2, userId)
      val rows = statement.executeQuery()
      if (!rows.next())
        Left(ErrorResponses.json("INVALID_TOKEN", "JWT bearer token is invalid", 401))
      else if (!rows.getBoolean("is_active") || !rows.getBoolean("user_active"))
        Left(ErrorResponses.json("TENANT_INACTIVE", "Tenant or user is inactive", 403))
      else {
        val role = TenantRole.fromString(rows.getString("user_role")).getOrElse(TenantRole.System)
        Right(AuthenticatedTenant(tenantFromRow(rows), TenantPrincipal(userId.toString, role)))
      }
    } finally statement.close()
  }

  private def tenantFromRow(rows: ResultSet): TenantRecord = TenantRecord(
    id = rows.getObject("id", classOf[UUID]).toString,
    name = rows.getString("name"),
    legalName = rows.getString("legal_name"),
    fullLegalName = rows.getString("full_legal_name"),
    displayName = rows.getString("display_name"),
    contactEmail = Option(rows.getString("contact_email")).getOrElse(""),
    wordmark = Option(rows.getString("wordmark")),
    brandColor = Option(rows.getString("brand_color")),
    timezone = rows.getString("timezone"),
    isActive = rows.getBoolean("is_active")
  )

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

  private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
    HttpResponse(
      status = status,
      entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
    )
}

object AuthRoutes {
  def apply(config: AppConfig, db: Connection): AuthRoutes = new AuthRoutes(config, db)
}
