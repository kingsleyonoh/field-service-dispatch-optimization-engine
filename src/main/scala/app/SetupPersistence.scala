package app

import app.DemoSeedData.*
import auth.Security

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID

object SetupPersistence {
  def upsertTenant(db: Connection, apiKeyPepper: String, demoApiKey: String): UUID = {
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

  def seedUsers(db: Connection, tenantId: UUID): Unit =
    roles.foreach { role =>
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

  def seedSkills(db: Connection, tenantId: UUID): Unit =
    skills.foreach { case (code, name) =>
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

  def seedTechnicians(db: Connection, tenantId: UUID): Unit =
    technicians.foreach { case (ref, name, lat, lng, minutes, overtime, status) =>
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

  def seedTechnicianSkills(db: Connection, tenantId: UUID): Unit =
    technicianSkills.foreach { case (techRef, skills) =>
      skills.foreach(skill => insertTechnicianSkill(db, tenantId, techRef, skill))
    }

  def seedJobs(db: Connection, tenantId: UUID): Unit =
    jobs.foreach { case (ref, jobType, priority, status, lat, lng, duration, sla, skills) =>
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

  def seedTravel(db: Connection, tenantId: UUID): Unit =
    travelEntries.foreach { case (origin, destination, minutes, distance) =>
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

  def seedObjectiveSettings(db: Connection, tenantId: UUID): Unit =
    execute(
      db,
      """insert into objective_settings (id, tenant_id, weights) values (?, ?, ?::jsonb)
        |on conflict (tenant_id) do update set weights = excluded.weights, updated_at = now()""".stripMargin,
      UUID.randomUUID(),
      tenantId,
      objectiveWeightsJson
    )

  private def lookupTenantId(db: Connection): Option[UUID] = {
    val statement = db.prepareStatement("select id from tenants where name = ?")
    try {
      statement.setString(1, tenantName)
      val rows = statement.executeQuery()
      if (rows.next()) Some(rows.getObject("id", classOf[UUID])) else None
    } finally statement.close()
  }

  private def insertTechnicianSkill(
      db: Connection,
      tenantId: UUID,
      techRef: String,
      skill: String
  ): Unit =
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

  private def execute(db: Connection, sql: String, params: Any*): Unit = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      val _ = statement.executeUpdate()
    } finally statement.close()
  }
}
