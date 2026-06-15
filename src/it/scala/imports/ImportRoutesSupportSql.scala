package imports

import app.AppConfig
import auth.Security
import org.testcontainers.DockerClientFactory

import java.sql.Connection
import java.util.UUID
import scala.util.Try

object ImportRoutesSupportSql {
  def importConfig(jdbcUrl: String, extra: Map[String, String] = Map.empty): AppConfig =
    AppConfig
      .fromMap(
        Map(
          "APP_ENV" -> "test",
          "JWT_SECRET" -> "test-jwt-secret-for-import-routes",
          "API_KEY_PEPPER" -> "test-api-key-pepper-for-import-routes",
          "DATABASE_URL" -> jdbcUrl,
          "REDIS_URL" -> "redis://localhost:6379",
          "SELF_REGISTRATION_ENABLED" -> "true"
        ) ++ extra
      )
      .toOption
      .get

  def insertTenant(db: Connection, name: String, apiKey: String, pepper: String): UUID = {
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

  def insertUser(connection: Connection, tenantId: UUID, userId: UUID, role: String): Unit = {
    val statement = connection.prepareStatement(
      "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, 'hash', 'Import User', ?)"
    )
    try {
      statement.setObject(1, userId)
      statement.setObject(2, tenantId)
      statement.setString(3, s"$role-${UUID.randomUUID()}@example.test")
      statement.setString(4, role)
      statement.executeUpdate()
    } finally statement.close()
  }

  def currentTenantId(connection: Connection): UUID = {
    val statement =
      connection.prepareStatement("select id from tenants where name = 'import-alpha'")
    try {
      val rows = statement.executeQuery()
      if (!rows.next()) throw IllegalStateException("missing import-alpha tenant")
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }

  def tenantCount(
      connection: Connection,
      tenantId: UUID,
      query: String,
      secondParam: String = ""
  ): Int = {
    val statement = connection.prepareStatement(query)
    try {
      statement.setObject(1, tenantId)
      if (secondParam.nonEmpty) statement.setString(2, secondParam)
      val rows = statement.executeQuery()
      rows.next()
      rows.getInt(1)
    } finally statement.close()
  }

  def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess
}
