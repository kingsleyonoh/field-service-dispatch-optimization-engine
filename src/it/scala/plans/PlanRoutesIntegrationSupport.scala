package plans

import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.testkit.ScalatestRouteTest
import app.AppConfig
import auth.{Security, TenantRole}
import db.Migrations
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import java.sql.{Connection, DriverManager, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Try

final class PlanPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[PlanPostgreSQLContainer](imageName)

trait PlanRoutesIntegrationSupport extends BeforeAndAfterAll with Matchers {
  this: AnyWordSpec & ScalatestRouteTest =>
  protected val apiKey = "fsd_plan_test_key"
  protected var container: Option[PlanPostgreSQLContainer] = None
  protected var connection: Option[Connection] = None
  protected var routesUnderTest: Option[PlanRoutes] = None
  protected var authHeader: Option[RawHeader] = None
  protected var tenantId: Option[UUID] = None
  protected var otherTenantId: Option[UUID] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (PlanRoutesIntegrationSupport.dockerIsAvailable) {
      val postgres = PlanPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      Migrations.applyAll(jdbc).left.foreach(fail(_))
      val config = PlanRoutesIntegrationSupport.planConfig(postgres.getJdbcUrl)
      tenantId = Some(
        PlanRoutesIntegrationSupport.insertTenant(jdbc, "plan-alpha", apiKey, config.apiKeyPepper)
      )
      otherTenantId = Some(
        PlanRoutesIntegrationSupport.insertTenant(
          jdbc,
          "plan-beta",
          "fsd_other_plan_key",
          config.apiKeyPepper
        )
      )
      container = Some(postgres)
      connection = Some(jdbc)
      routesUnderTest = Some(PlanRoutes(config, jdbc))
      authHeader = Some(RawHeader("X-API-Key", apiKey))
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  protected def withRoutes(test: PlanRoutes => Unit): Unit = routesUnderTest match {
    case Some(routes) => test(routes)
    case None => cancel("Docker is unavailable; plan route integration tests require PostgreSQL")
  }

  protected def solvePayload(
      start: String = "2026-06-01T08:00:00Z",
      end: String = "2026-06-01T18:00:00Z"
  ): String =
    s"""{"planning_window_start":"$start","planning_window_end":"$end"}"""

  protected def seedDispatchDataset(date: String = "2026-06-01"): Unit = {
    val db = connection.get
    val tid = tenantId.get
    PlanRoutesIntegrationSupport.insertSkill(db, tid, "hvac", "HVAC")
    PlanRoutesIntegrationSupport.insertSkill(db, tid, "electrical", "Electrical")
    PlanRoutesIntegrationSupport.insertSkill(db, tid, "emergency_response", "Emergency Response")
    PlanRoutesIntegrationSupport.insertTechnician(
      db,
      tid,
      "TECH-HVAC",
      "Aisha HVAC",
      Set("hvac", "electrical"),
      480
    )
    PlanRoutesIntegrationSupport.insertTechnician(
      db,
      tid,
      "TECH-EMERGENCY",
      "Ben Emergency",
      Set("hvac", "electrical", "emergency_response"),
      240
    )
    PlanRoutesIntegrationSupport.insertJob(
      db,
      tid,
      s"JOB-HVAC-$date",
      "repair",
      "normal",
      Set("hvac"),
      60,
      s"${date}T12:00:00Z"
    )
    PlanRoutesIntegrationSupport.insertJob(
      db,
      tid,
      s"JOB-INFEASIBLE-$date",
      "install",
      "high",
      Set("solar"),
      90,
      s"${date}T10:00:00Z"
    )
    PlanRoutesIntegrationSupport.insertJob(
      db,
      tid,
      s"JOB-SLA-RISK-$date",
      "emergency_callout",
      "emergency",
      Set("hvac", "emergency_response"),
      120,
      s"${date}T08:30:00Z"
    )
    PlanRoutesIntegrationSupport.insertTravel(db, tid, "TECH-HVAC-home", s"JOB-HVAC-$date", 10)
    PlanRoutesIntegrationSupport.insertTravel(
      db,
      tid,
      "TECH-EMERGENCY-home",
      s"JOB-SLA-RISK-$date",
      5
    )
    PlanRoutesIntegrationSupport.insertObjectiveSettings(db, tid)
  }

  protected def insertOtherTenantPlan(): UUID = {
    val id = UUID.randomUUID()
    PlanRoutesIntegrationSupport.insertPlan(connection.get, otherTenantId.get, id)
    id
  }

  protected def insertUserAndJwt(role: String): String = {
    val userId = UUID.randomUUID()
    PlanRoutesIntegrationSupport.insertUser(connection.get, tenantId.get, userId, role)
    Security.issueJwt(
      tenantId.get.toString,
      userId.toString,
      TenantRole.fromString(role).get,
      "test-jwt-secret-for-plan-routes"
    )
  }
}

object PlanRoutesIntegrationSupport {
  def planConfig(jdbcUrl: String): AppConfig = AppConfig
    .fromMap(
      Map(
        "APP_ENV" -> "test",
        "JWT_SECRET" -> "test-jwt-secret-for-plan-routes",
        "API_KEY_PEPPER" -> "test-api-key-pepper-for-plan-routes",
        "DATABASE_URL" -> jdbcUrl,
        "REDIS_URL" -> "redis://127.0.0.1:1",
        "SELF_REGISTRATION_ENABLED" -> "true",
        "SOLVER_TIMEOUT_SECONDS" -> "7",
        "WORKFLOW_ENGINE_API_KEY" -> "local-workflow-test-key"
      )
    )
    .toOption
    .get

  def dockerIsAvailable: Boolean = Try(
    DockerClientFactory.instance().client().pingCmd().exec()
  ).isSuccess

  def insertTenant(db: Connection, name: String, rawApiKey: String, pepper: String): UUID = {
    val id = UUID.randomUUID()
    execute(
      db,
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, contact, timezone)
      |values (?, ?, ?, ?, ?, ?, jsonb_build_object('email', ?), 'UTC')""".stripMargin,
      id,
      name,
      Security.apiKeyHash(rawApiKey, pepper),
      s"$name Legal",
      s"$name Legal Limited",
      s"$name Dispatch",
      s"ops@$name.example.test"
    )
    id
  }

  def insertUser(db: Connection, tenantId: UUID, userId: UUID, role: String): Unit = execute(
    db,
    "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, 'hash', 'Plan User', ?)",
    userId,
    tenantId,
    s"$role-${UUID.randomUUID()}@example.test",
    role
  )

  def insertSkill(db: Connection, tenantId: UUID, code: String, name: String): Unit = execute(
    db,
    "insert into skills (id, tenant_id, code, name) values (?, ?, ?, ?) on conflict (tenant_id, code) do nothing",
    UUID.randomUUID(),
    tenantId,
    code,
    name
  )

  def insertTechnician(
      db: Connection,
      tenantId: UUID,
      ref: String,
      name: String,
      skills: Set[String],
      maxDailyMinutes: Int
  ): Unit = {
    val techId = UUID.randomUUID()
    execute(
      db,
      "insert into technicians (id, tenant_id, external_ref, name, home_lat, home_lng, max_daily_minutes, overtime_allowed, status) values (?, ?, ?, ?, 51.500000, -0.100000, ?, false, 'active') on conflict (tenant_id, external_ref) do nothing",
      techId,
      tenantId,
      ref,
      name,
      maxDailyMinutes
    )
    val persistedTechId = lookupTechnician(db, tenantId, ref)
    skills.foreach { code =>
      execute(
        db,
        "insert into technician_skills (id, tenant_id, technician_id, skill_id, level) values (?, ?, ?, ?, 'certified') on conflict (tenant_id, technician_id, skill_id) do nothing",
        UUID.randomUUID(),
        tenantId,
        persistedTechId,
        lookupSkill(db, tenantId, code)
      )
    }
  }

  def insertJob(
      db: Connection,
      tenantId: UUID,
      ref: String,
      jobType: String,
      priority: String,
      requiredSkills: Set[String],
      durationMinutes: Int,
      sla: String
  ): Unit = {
    val skillsJson = requiredSkills.toVector.sorted.mkString("[\"", "\",\"", "\"]")
    execute(
      db,
      """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at, required_skills)
      |values (?, ?, ?, ?, ?, 'ready', 51.510000, -0.110000, ?, ?, ?::jsonb)
      |on conflict (tenant_id, external_ref) do nothing""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      ref,
      jobType,
      priority,
      durationMinutes,
      Timestamp.from(Instant.parse(sla)),
      skillsJson
    )
  }

  def insertTravel(
      db: Connection,
      tenantId: UUID,
      origin: String,
      destination: String,
      minutes: Int
  ): Unit = execute(
    db,
    "insert into travel_matrix_entries (id, tenant_id, origin_key, destination_key, travel_minutes, source, observed_at) values (?, ?, ?, ?, ?, 'manual', ?)",
    UUID.randomUUID(),
    tenantId,
    origin,
    destination,
    minutes,
    Timestamp.from(Instant.parse("2026-06-01T07:00:00Z"))
  )

  def insertObjectiveSettings(db: Connection, tenantId: UUID): Unit = execute(
    db,
    "insert into objective_settings (id, tenant_id, weights) values (?, ?, '{}'::jsonb) on conflict (tenant_id) do nothing",
    UUID.randomUUID(),
    tenantId
  )

  def insertPlan(db: Connection, tenantId: UUID, planId: UUID): Unit = execute(
    db,
    "insert into dispatch_plans (id, tenant_id, status, planning_window_start, planning_window_end, input_snapshot, tenant_snapshot, objective_weights) values (?, ?, 'ready', now(), now() + interval '1 hour', '{}'::jsonb, '{}'::jsonb, '{}'::jsonb)",
    planId,
    tenantId
  )

  private def lookupTechnician(db: Connection, tenantId: UUID, ref: String): UUID = {
    val statement =
      db.prepareStatement("select id from technicians where tenant_id = ? and external_ref = ?")
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, ref)
      val rows = statement.executeQuery()
      if (!rows.next()) throw IllegalStateException(s"missing technician $ref")
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }

  private def lookupSkill(db: Connection, tenantId: UUID, code: String): UUID = {
    val statement = db.prepareStatement("select id from skills where tenant_id = ? and code = ?")
    try {
      statement.setObject(1, tenantId)
      statement.setString(2, code)
      val rows = statement.executeQuery()
      if (!rows.next()) throw IllegalStateException(s"missing skill $code")
      rows.getObject("id", classOf[UUID])
    } finally statement.close()
  }

  def execute(db: Connection, sql: String, params: Any*): Unit = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      val _ = statement.executeUpdate()
    } finally statement.close()
  }
}
