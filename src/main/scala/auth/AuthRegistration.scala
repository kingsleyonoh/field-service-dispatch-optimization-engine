package auth

import akka.http.scaladsl.model.{HttpResponse, StatusCodes}
import api.ErrorResponses
import app.AppConfig
import json.JsonValue

import java.sql.{Connection, SQLException}
import java.time.ZoneId
import java.util.UUID
import scala.util.Try

private[auth] object AuthRegistration {
  private val requiredFields = Seq(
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

  def register(
      db: Connection,
      config: AppConfig,
      body: String,
      jsonResponse: (Int, JsonValue) => HttpResponse
  ): HttpResponse = {
    if (!config.selfRegistrationEnabled)
      return ErrorResponses.json(
        "SELF_REGISTRATION_DISABLED",
        "Tenant self-registration is disabled",
        403
      )

    val fields = registrationFields(body)
    fields.collectFirst { case (key, None) => key } match {
      case Some(missing) =>
        ErrorResponses.json("INVALID_REGISTRATION", s"Missing required field $missing", 400)
      case None =>
        val timezone = fields("timezone").get
        val password = fields("admin_password").get
        if (password.length > Security.MaxPasswordLength)
          ErrorResponses.json(
            "INVALID_REGISTRATION",
            s"admin_password must not exceed ${Security.MaxPasswordLength} characters",
            400
          )
        else if (Try(ZoneId.of(timezone)).isFailure)
          ErrorResponses.json("INVALID_REGISTRATION", "timezone must be a valid IANA zone ID", 400)
        else createTenantAndAdmin(db, config, fields, jsonResponse)
    }
  }

  private def registrationFields(body: String): Map[String, Option[String]] = {
    val supplied = requiredFields
      .map(key => key -> SimpleJson.field(body, key).map(_.trim).filter(_.nonEmpty))
      .toMap
    val displayName = supplied("display_name").orElse(supplied("tenant_name"))
    supplied ++ Map(
      "legal_name" -> supplied("legal_name").orElse(displayName.map(name => s"$name Ltd")),
      "full_legal_name" -> supplied("full_legal_name").orElse(
        displayName.map(name => s"$name Limited")
      ),
      "contact_email" -> supplied("contact_email").orElse(supplied("admin_email")),
      "timezone" -> supplied("timezone").orElse(Some("UTC"))
    )
  }

  private def createTenantAndAdmin(
      db: Connection,
      config: AppConfig,
      fields: Map[String, Option[String]],
      jsonResponse: (Int, JsonValue) => HttpResponse
  ): HttpResponse = {
    val tenantId = UUID.randomUUID()
    val userId = UUID.randomUUID()
    val apiKey = Security.newApiKey()
    val apiKeyHash = Security.apiKeyHash(apiKey, config.apiKeyPepper)
    val passwordHash = Security.passwordHash(fields("admin_password").get)
    val previousAutoCommit = db.getAutoCommit
    try {
      db.setAutoCommit(false)
      insertTenant(db, tenantId, apiKeyHash, fields)
      insertAdminUser(db, userId, tenantId, passwordHash, fields)
      db.commit()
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
        Try(db.rollback())
        ErrorResponses.json("TENANT_EXISTS", "Tenant name or administrator already exists", 409)
      case error: Exception =>
        Try(db.rollback())
        throw error
    } finally db.setAutoCommit(previousAutoCommit)
  }

  private def insertTenant(
      db: Connection,
      tenantId: UUID,
      apiKeyHash: String,
      fields: Map[String, Option[String]]
  ): Unit = {
    val statement = db.prepareStatement(
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, contact, timezone)
        |values (?, ?, ?, ?, ?, ?, jsonb_build_object('email', ?), ?)""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, fields("tenant_name").get)
      statement.setString(3, apiKeyHash)
      statement.setString(4, fields("legal_name").get)
      statement.setString(5, fields("full_legal_name").get)
      statement.setString(6, fields("display_name").get)
      statement.setString(7, fields("contact_email").get)
      statement.setString(8, fields("timezone").get)
      val _ = statement.executeUpdate()
    } finally statement.close()
  }

  private def insertAdminUser(
      db: Connection,
      userId: UUID,
      tenantId: UUID,
      passwordHash: String,
      fields: Map[String, Option[String]]
  ): Unit = {
    val statement = db.prepareStatement(
      "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, ?, ?, 'admin')"
    )
    try {
      statement.setObject(1, userId)
      statement.setObject(2, tenantId)
      statement.setString(3, fields("admin_email").get.toLowerCase)
      statement.setString(4, passwordHash)
      statement.setString(5, fields("admin_name").get)
      val _ = statement.executeUpdate()
    } finally statement.close()
  }
}
