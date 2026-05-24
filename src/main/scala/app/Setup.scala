package app

import auth.Security
import db.{Migrations, Pool}

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID

final case class SetupResult(tenantId: UUID, apiKey: String)

object Setup {
  private val tenantName = "demo-dispatch"
  private val password = "demo-password-change-me"

  def main(args: Array[String]): Unit =
    AppConfig.fromEnv() match {
      case Left(error) =>
        System.err.println(s"Configuration error: $error")
        sys.exit(1)
      case Right(config) =>
        Pool.dataSource(config) match {
          case Left(error) =>
            System.err.println(s"Database configuration error: $error")
            sys.exit(1)
          case Right(pool) =>
            val connection = pool.getConnection
            try {
              Migrations
                .applyAll(connection)
                .left
                .foreach(error => throw IllegalStateException(error))
              val result = seedDemo(connection, config.apiKeyPepper)
              println(s"Demo tenant id: ${result.tenantId}")
              println(s"Demo tenant API key (display once): ${result.apiKey}")
              println(
                "Demo users: admin@example.test, dispatcher@example.test, supervisor@example.test, auditor@example.test"
              )
            } finally connection.close()
        }
    }

  def seedDemo(db: Connection, apiKeyPepper: String): SetupResult = {
    val demoApiKey = Security.newApiKey()
    val tenantId = upsertTenant(db, apiKeyPepper, demoApiKey)
    seedUsers(db, tenantId)
    seedSkills(db, tenantId)
    seedTechnicians(db, tenantId)
    seedTechnicianSkills(db, tenantId)
    seedJobs(db, tenantId)
    seedTravel(db, tenantId)
    seedObjectiveSettings(db, tenantId)
    SetupResult(tenantId, demoApiKey)
  }

  private def upsertTenant(db: Connection, apiKeyPepper: String, demoApiKey: String): UUID = {
    val tenantId = lookupTenantId(db).getOrElse(UUID.randomUUID())
    execute(
      db,
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name, address, registration, contact, wordmark, brand_color, timezone)
        |values (?, ?, ?, 'Demo Field Service Ltd', 'Demo Field Service Limited', 'Demo Dispatch',
        |'{"line1":"1 Dispatch Yard","city":"London","country":"GB"}'::jsonb,
        |'{"company_number":"DEMO-001"}'::jsonb,
        |'{"email":"ops-demo@example.test","phone":"+44 20 0000 0000"}'::jsonb,
        |'/assets/demo-wordmark.svg', '#2454D6', 'Europe/London')
        |on conflict (name) do update set api_key_hash = excluded.api_key_hash,
        |legal_name = excluded.legal_name, full_legal_name = excluded.full_legal_name,
        |display_name = excluded.display_name, address = excluded.address, registration = excluded.registration,
        |contact = excluded.contact, wordmark = excluded.wordmark, brand_color = excluded.brand_color,
        |timezone = excluded.timezone, updated_at = now()""".stripMargin,
      tenantId,
      tenantName,
      Security.apiKeyHash(demoApiKey, apiKeyPepper)
    )
    tenantId
  }

  private def lookupTenantId(db: Connection): Option[UUID] = {
    val statement = db.prepareStatement("select id from tenants where name = ?")
    try {
      statement.setString(1, tenantName)
      val rows = statement.executeQuery()
      if (rows.next()) Some(rows.getObject("id", classOf[UUID])) else None
    } finally statement.close()
  }

  private def seedUsers(db: Connection, tenantId: UUID): Unit =
    Vector("admin", "dispatcher", "supervisor", "auditor").foreach { role =>
      execute(
        db,
        """insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, ?, ?, ?, ?)
          |on conflict (tenant_id, email) do update set role = excluded.role, name = excluded.name, updated_at = now()""".stripMargin,
        UUID.randomUUID(),
        tenantId,
        s"$role@example.test",
        Security.passwordHash(password),
        s"Demo ${role.capitalize}",
        role
      )
    }

  private def seedSkills(db: Connection, tenantId: UUID): Unit =
    Vector(
      "electrical" -> "Electrical",
      "hvac" -> "HVAC",
      "solar" -> "Solar",
      "telecom" -> "Telecom",
      "two_person" -> "Two-person crew",
      "emergency_response" -> "Emergency response"
    ).foreach { case (code, name) =>
      execute(
        db,
        """insert into skills (id, tenant_id, code, name) values (?, ?, ?, ?)
          |on conflict (tenant_id, code) do update set name = excluded.name, updated_at = now()""".stripMargin,
        UUID.randomUUID(),
        tenantId,
        code,
        name
      )
    }

  private def seedTechnicians(db: Connection, tenantId: UUID): Unit =
    Vector(
      (
        "TECH-DEMO-1",
        "Aisha Khan",
        BigDecimal("51.507400"),
        BigDecimal("-0.127800"),
        480,
        true,
        "active"
      ),
      (
        "TECH-DEMO-2",
        "Mo Patel",
        BigDecimal("51.515000"),
        BigDecimal("-0.100000"),
        420,
        false,
        "active"
      ),
      (
        "TECH-DEMO-3",
        "Leah Smith",
        BigDecimal("51.490000"),
        BigDecimal("-0.080000"),
        480,
        true,
        "active"
      )
    ).foreach { case (ref, name, lat, lng, minutes, overtime, status) =>
      execute(
        db,
        """insert into technicians (id, tenant_id, external_ref, name, home_lat, home_lng, max_daily_minutes, overtime_allowed, status)
          |values (?, ?, ?, ?, ?, ?, ?, ?, ?)
          |on conflict (tenant_id, external_ref) do update set name = excluded.name, home_lat = excluded.home_lat,
          |home_lng = excluded.home_lng, max_daily_minutes = excluded.max_daily_minutes,
          |overtime_allowed = excluded.overtime_allowed, status = excluded.status, updated_at = now()""".stripMargin,
        UUID.randomUUID(),
        tenantId,
        ref,
        name,
        lat.bigDecimal,
        lng.bigDecimal,
        minutes,
        overtime,
        status
      )
    }

  private def seedTechnicianSkills(db: Connection, tenantId: UUID): Unit = {
    val mappings = Vector(
      "TECH-DEMO-1" -> Vector("electrical", "hvac", "emergency_response"),
      "TECH-DEMO-2" -> Vector("electrical", "telecom"),
      "TECH-DEMO-3" -> Vector("solar", "two_person", "electrical")
    )
    mappings.foreach { case (techRef, skills) =>
      skills.foreach { skill =>
        execute(
          db,
          """insert into technician_skills (id, tenant_id, technician_id, skill_id, level)
            |select ?, ?, t.id, s.id, 'certified'
            |from technicians t, skills s
            |where t.tenant_id = ? and s.tenant_id = ? and t.external_ref = ? and s.code = ?
            |on conflict (tenant_id, technician_id, skill_id) do update set level = excluded.level, updated_at = now()""".stripMargin,
          UUID.randomUUID(),
          tenantId,
          tenantId,
          tenantId,
          techRef,
          skill
        )
      }
    }
  }

  private def seedJobs(db: Connection, tenantId: UUID): Unit =
    Vector(
      (
        "JOB-DEMO-1",
        "repair",
        "high",
        "ready",
        "51.509000",
        "-0.118000",
        90,
        "2026-05-25T10:00:00Z",
        "[\"electrical\",\"hvac\"]"
      ),
      (
        "JOB-DEMO-2",
        "emergency_callout",
        "emergency",
        "ready",
        "51.520000",
        "-0.090000",
        60,
        "2026-05-24T14:00:00Z",
        "[\"electrical\",\"emergency_response\"]"
      ),
      (
        "JOB-DEMO-3",
        "install",
        "normal",
        "ready",
        "51.480000",
        "-0.070000",
        180,
        "2026-05-26T12:00:00Z",
        "[\"solar\",\"two_person\"]"
      ),
      (
        "JOB-DEMO-4",
        "inspection",
        "low",
        "ready",
        "51.530000",
        "-0.130000",
        45,
        "2026-05-27T09:00:00Z",
        "[\"telecom\"]"
      )
    ).foreach { case (ref, jobType, priority, status, lat, lng, duration, sla, skills) =>
      execute(
        db,
        """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at, required_skills)
          |values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
          |on conflict (tenant_id, external_ref) do update set job_type = excluded.job_type, priority = excluded.priority,
          |status = excluded.status, lat = excluded.lat, lng = excluded.lng, duration_minutes = excluded.duration_minutes,
          |sla_due_at = excluded.sla_due_at, required_skills = excluded.required_skills, updated_at = now()""".stripMargin,
        UUID.randomUUID(),
        tenantId,
        ref,
        jobType,
        priority,
        status,
        BigDecimal(lat).bigDecimal,
        BigDecimal(lng).bigDecimal,
        duration,
        Timestamp.from(Instant.parse(sla)),
        skills
      )
    }

  private def seedTravel(db: Connection, tenantId: UUID): Unit =
    Vector(
      ("TECH-DEMO-1", "JOB-DEMO-1", 18, BigDecimal("6.40")),
      ("TECH-DEMO-1", "JOB-DEMO-2", 21, BigDecimal("8.10")),
      ("TECH-DEMO-2", "JOB-DEMO-4", 16, BigDecimal("5.20")),
      ("TECH-DEMO-3", "JOB-DEMO-3", 25, BigDecimal("9.00"))
    ).foreach { case (origin, destination, minutes, distance) =>
      execute(
        db,
        """insert into travel_matrix_entries (id, tenant_id, origin_key, destination_key, travel_minutes, distance_km, source)
          |values (?, ?, ?, ?, ?, ?, 'csv')
          |on conflict (tenant_id, origin_key, destination_key) do update set travel_minutes = excluded.travel_minutes,
          |distance_km = excluded.distance_km, source = excluded.source, updated_at = now()""".stripMargin,
        UUID.randomUUID(),
        tenantId,
        origin,
        destination,
        minutes,
        distance.bigDecimal
      )
    }

  private def seedObjectiveSettings(db: Connection, tenantId: UUID): Unit =
    execute(
      db,
      """insert into objective_settings (id, tenant_id, weights) values (?, ?, ?::jsonb)
        |on conflict (tenant_id) do update set weights = excluded.weights, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      "{\"sla_lateness\":100,\"emergency_lateness\":500,\"travel_minute\":1,\"overtime_minute\":5,\"churn_move\":25}"
    )

  private def execute(db: Connection, sql: String, params: Any*): Unit = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      val _ = statement.executeUpdate()
    } finally statement.close()
  }
}
