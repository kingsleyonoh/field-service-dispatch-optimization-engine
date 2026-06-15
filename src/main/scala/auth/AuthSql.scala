package auth

import akka.http.scaladsl.model.HttpResponse
import api.ErrorResponses
import app.AppConfig

import java.sql.{Connection, ResultSet}
import java.util.UUID

private[auth] object AuthSql {
  def resolveApiKey(
      db: Connection,
      config: AppConfig,
      rawApiKey: String
  ): Either[HttpResponse, AuthenticatedTenant] = {
    val apiHash = Security.apiKeyHash(rawApiKey, config.apiKeyPepper)
    val statement = db.prepareStatement(
      """select id, name, legal_name, full_legal_name, display_name, address::text as address_json,
        |registration::text as registration_json, contact::text as contact_json, wordmark, brand_color,
        |timezone, is_active from tenants where api_key_hash = ?""".stripMargin
    )
    try {
      statement.setString(1, apiHash)
      val rows = statement.executeQuery()
      if (!rows.next()) Left(ErrorResponses.json("INVALID_API_KEY", "X-API-Key is invalid", 401))
      else activeApiKeyTenant(rows)
    } finally statement.close()
  }

  def loginCandidates(
      db: Connection,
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
      bindLoginFilter(statement, email, tenantId, tenantName)
      val rows = statement.executeQuery()
      val candidates = Vector.newBuilder[LoginCandidate]
      while (rows.next()) candidates += loginCandidateFromRow(rows)
      Right(candidates.result())
    } finally statement.close()
  }

  def currentPrincipalById(
      db: Connection,
      tenantId: UUID,
      userId: UUID
  ): Either[HttpResponse, AuthenticatedTenant] = {
    val statement = db.prepareStatement(
      """select t.id, t.name, t.legal_name, t.full_legal_name, t.display_name,
        |t.address::text as address_json, t.registration::text as registration_json,
        |t.contact::text as contact_json, t.wordmark, t.brand_color, t.timezone,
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
      else activeJwtTenant(rows, userId)
    } finally statement.close()
  }

  private def activeApiKeyTenant(rows: ResultSet): Either[HttpResponse, AuthenticatedTenant] = {
    val tenant = tenantFromRow(rows)
    if (!tenant.isActive)
      Left(ErrorResponses.json("TENANT_INACTIVE", "Tenant is inactive", 403))
    else Right(AuthenticatedTenant(tenant, TenantPrincipal("api-key", TenantRole.Admin)))
  }

  private def activeJwtTenant(
      rows: ResultSet,
      userId: UUID
  ): Either[HttpResponse, AuthenticatedTenant] =
    if (!rows.getBoolean("is_active") || !rows.getBoolean("user_active"))
      Left(ErrorResponses.json("TENANT_INACTIVE", "Tenant or user is inactive", 403))
    else {
      val role = TenantRole.fromString(rows.getString("user_role")).getOrElse(TenantRole.System)
      Right(AuthenticatedTenant(tenantFromRow(rows), TenantPrincipal(userId.toString, role)))
    }

  private def bindLoginFilter(
      statement: java.sql.PreparedStatement,
      email: String,
      tenantId: Option[UUID],
      tenantName: Option[String]
  ): Unit = {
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
  }

  private def loginCandidateFromRow(rows: ResultSet): LoginCandidate = LoginCandidate(
    userId = rows.getObject("id", classOf[UUID]).toString,
    tenantId = rows.getObject("tenant_id", classOf[UUID]).toString,
    passwordHash = rows.getString("password_hash"),
    role = TenantRole.fromString(rows.getString("role")).getOrElse(TenantRole.System),
    userActive = rows.getBoolean("is_active"),
    tenantActive = rows.getBoolean("tenant_active")
  )

  private def tenantFromRow(rows: ResultSet): TenantRecord = TenantRecord(
    id = rows.getObject("id", classOf[UUID]).toString,
    name = rows.getString("name"),
    legalName = rows.getString("legal_name"),
    fullLegalName = rows.getString("full_legal_name"),
    displayName = rows.getString("display_name"),
    address = jsonTextMap(rows.getString("address_json")),
    registration = jsonTextMap(rows.getString("registration_json")),
    contact = jsonTextMap(rows.getString("contact_json")),
    wordmark = Option(rows.getString("wordmark")),
    brandColor = Option(rows.getString("brand_color")),
    timezone = rows.getString("timezone"),
    isActive = rows.getBoolean("is_active")
  )

  private def jsonTextMap(json: String): Map[String, String] = {
    val stringField = "\"((?:\\\\.|[^\"])*)\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"".r
    stringField
      .findAllMatchIn(Option(json).getOrElse("{}"))
      .map(matchResult => unescapeJson(matchResult.group(1)) -> unescapeJson(matchResult.group(2)))
      .toMap
  }

  private def unescapeJson(value: String): String =
    value.replace("\\\"", "\"").replace("\\\\", "\\")
}
