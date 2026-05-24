package db

import java.sql.{Connection, DriverManager, SQLException}
import java.util.UUID

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import scala.io.Source
import scala.util.Try

final class CoreSchemaPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[CoreSchemaPostgreSQLContainer](imageName)

class CoreDispatchSchemaSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  private var container: Option[CoreSchemaPostgreSQLContainer] = None
  private var connection: Option[Connection] = None

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (dockerIsAvailable) {
      val postgres = CoreSchemaPostgreSQLContainer("postgres:16-alpine")
      postgres.start()
      val jdbc =
        DriverManager.getConnection(postgres.getJdbcUrl, postgres.getUsername, postgres.getPassword)
      container = Some(postgres)
      connection = Some(jdbc)
      applyMigration(jdbc)
    }
  }

  override protected def afterAll(): Unit = {
    connection.foreach(_.close())
    container.foreach(_.stop())
    super.afterAll()
  }

  "Core dispatch schema migrations" should {
    "create tenant-rooted operational tables with required tenant identity and dispatch columns" in withDb {
      db =>
        tableColumns(db, "tenants") should contain allOf (
          "id",
          "name",
          "api_key_hash",
          "legal_name",
          "full_legal_name",
          "display_name",
          "address",
          "registration",
          "contact",
          "wordmark",
          "brand_color",
          "timezone",
          "is_active",
          "created_at",
          "updated_at"
        )

        Seq(
          "users",
          "technicians",
          "skills",
          "technician_skills",
          "jobs",
          "travel_matrix_entries",
          "import_batches",
          "dispatch_plans",
          "assignments",
          "overrides",
          "approvals",
          "replay_runs",
          "outbox_events"
        ).foreach { table =>
          tableColumns(db, table) should contain("tenant_id")
          foreignKeys(db, table) should contain("tenant_id->tenants.id")
        }

        tableColumns(db, "jobs") should contain allOf (
          "job_type",
          "priority",
          "status",
          "required_skills",
          "frozen_assignment_id",
          "deferred_reason"
        )
        tableColumns(db, "travel_matrix_entries") should contain allOf (
          "origin_key",
          "destination_key",
          "source"
        )
        tableColumns(db, "dispatch_plans") should contain allOf (
          "input_snapshot",
          "tenant_snapshot",
          "objective_weights",
          "solver_trace",
          "requested_integrations"
        )
        tableColumns(db, "assignments") should contain allOf (
          "dispatch_plan_id",
          "job_id",
          "technician_id",
          "cost_components",
          "explanation"
        )
        tableColumns(db, "approvals") should contain allOf ("request_payload", "response_payload")
        tableColumns(db, "outbox_events") should contain allOf ("event_id", "payload", "attempts")
    }

    "enforce tenant-scoped uniqueness and enum constraints for core data" in withDb { db =>
      val tenantA = UUID.randomUUID()
      val tenantB = UUID.randomUUID()
      insertTenant(db, tenantA, "alpha", "hash-alpha")
      insertTenant(db, tenantB, "beta", "hash-beta")

      execute(
        db,
        """insert into users (id, tenant_id, email, password_hash, name, role)
          |values (?, ?, 'dispatcher@example.test', 'hash', 'Dispatcher', 'dispatcher')""".stripMargin,
        UUID.randomUUID(),
        tenantA
      )
      execute(
        db,
        """insert into users (id, tenant_id, email, password_hash, name, role)
          |values (?, ?, 'dispatcher@example.test', 'hash', 'Other Dispatcher', 'dispatcher')""".stripMargin,
        UUID.randomUUID(),
        tenantB
      )

      duplicateFailure {
        execute(
          db,
          """insert into users (id, tenant_id, email, password_hash, name, role)
            |values (?, ?, 'dispatcher@example.test', 'hash', 'Duplicate', 'dispatcher')""".stripMargin,
          UUID.randomUUID(),
          tenantA
        )
      }

      checkFailure {
        execute(
          db,
          """insert into users (id, tenant_id, email, password_hash, name, role)
            |values (?, ?, 'bad-role@example.test', 'hash', 'Bad Role', 'owner')""".stripMargin,
          UUID.randomUUID(),
          tenantA
        )
      }
    }

    "fail closed on cross-tenant technician skill mappings and invalid job/travel enums" in withDb {
      db =>
        val tenantA = UUID.randomUUID()
        val tenantB = UUID.randomUUID()
        val technicianId = UUID.randomUUID()
        val skillId = UUID.randomUUID()
        insertTenant(db, tenantA, "tenant-a", "hash-a")
        insertTenant(db, tenantB, "tenant-b", "hash-b")
        execute(
          db,
          "insert into technicians (id, tenant_id, external_ref, name, home_lat, home_lng, status) values (?, ?, 'tech-1', 'Tech One', 51.500000, -0.120000, 'active')",
          technicianId,
          tenantA
        )
        execute(
          db,
          "insert into skills (id, tenant_id, code, name) values (?, ?, 'hvac', 'HVAC')",
          skillId,
          tenantB
        )

        foreignKeyFailure {
          execute(
            db,
            "insert into technician_skills (id, tenant_id, technician_id, skill_id, level) values (?, ?, ?, ?, 'certified')",
            UUID.randomUUID(),
            tenantA,
            technicianId,
            skillId
          )
        }

        checkFailure {
          execute(
            db,
            """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at)
            |values (?, ?, 'job-1', 'repair', 'urgent', 'ready', 51.510000, -0.110000, 60, now())""".stripMargin,
            UUID.randomUUID(),
            tenantA
          )
        }

        checkFailure {
          execute(
            db,
            """insert into travel_matrix_entries (id, tenant_id, origin_key, destination_key, travel_minutes, source)
            |values (?, ?, 'tech:1', 'job:1', 15, 'telepathy')""".stripMargin,
            UUID.randomUUID(),
            tenantA
          )
        }
    }

    "enforce deferred dispatch schema constraints and same-tenant relationships" in withDb { db =>
      val tenantA = UUID.randomUUID()
      val tenantB = UUID.randomUUID()
      val userId = UUID.randomUUID()
      val planId = UUID.randomUUID()
      val jobId = UUID.randomUUID()
      val assignmentId = UUID.randomUUID()
      insertTenant(db, tenantA, "dispatch-a", "dispatch-hash-a")
      insertTenant(db, tenantB, "dispatch-b", "dispatch-hash-b")
      execute(
        db,
        "insert into users (id, tenant_id, email, password_hash, name, role) values (?, ?, 'admin@dispatch-a.test', 'hash', 'Admin', 'admin')",
        userId,
        tenantA
      )
      execute(
        db,
        """insert into jobs (id, tenant_id, external_ref, job_type, priority, status, lat, lng, duration_minutes, sla_due_at)
          |values (?, ?, 'job-deferred', 'repair', 'normal', 'ready', 51.510000, -0.110000, 60, now())""".stripMargin,
        jobId,
        tenantA
      )
      execute(
        db,
        """insert into dispatch_plans (id, tenant_id, status, planning_window_start, planning_window_end, input_snapshot, tenant_snapshot, objective_weights)
          |values (?, ?, 'queued', now(), now() + interval '1 hour', '{}'::jsonb, '{}'::jsonb, '{}'::jsonb)""".stripMargin,
        planId,
        tenantA
      )
      execute(
        db,
        "insert into assignments (id, tenant_id, dispatch_plan_id, job_id, status) values (?, ?, ?, ?, 'recommended')",
        assignmentId,
        tenantA,
        planId,
        jobId
      )
      execute(
        db,
        "insert into overrides (id, tenant_id, assignment_id, user_id, reason_code, note, previous_state, new_state) values (?, ?, ?, ?, 'local_knowledge', 'Known access issue', '{}'::jsonb, '{}'::jsonb)",
        UUID.randomUUID(),
        tenantA,
        assignmentId,
        userId
      )
      execute(
        db,
        "insert into approvals (id, tenant_id, assignment_id, status, reason, request_payload) values (?, ?, ?, 'pending', 'overtime', '{}'::jsonb)",
        UUID.randomUUID(),
        tenantA,
        assignmentId
      )
      execute(
        db,
        "insert into replay_runs (id, tenant_id, status, window_start, window_end, policy, input_snapshot) values (?, ?, 'queued', now(), now() + interval '1 hour', 'greedy_baseline', '{}'::jsonb)",
        UUID.randomUUID(),
        tenantA
      )
      execute(
        db,
        "insert into outbox_events (id, tenant_id, event_type, event_id, status, payload) values (?, ?, 'dispatch.plan_ready', 'evt-1', 'pending', '{}'::jsonb)",
        UUID.randomUUID(),
        tenantA
      )

      foreignKeyFailure {
        execute(
          db,
          "insert into assignments (id, tenant_id, dispatch_plan_id, job_id, status) values (?, ?, ?, ?, 'recommended')",
          UUID.randomUUID(),
          tenantB,
          planId,
          jobId
        )
      }
      duplicateFailure {
        execute(
          db,
          "insert into outbox_events (id, tenant_id, event_type, event_id, status, payload) values (?, ?, 'dispatch.plan_ready', 'evt-1', 'pending', '{}'::jsonb)",
          UUID.randomUUID(),
          tenantA
        )
      }
      checkFailure {
        execute(
          db,
          "insert into import_batches (id, tenant_id, kind, status, filename) values (?, ?, 'customers', 'queued', 'bad.csv')",
          UUID.randomUUID(),
          tenantA
        )
      }
    }
  }

  private def withDb(test: Connection => Unit): Unit =
    connection match {
      case Some(db) => test(db)
      case None =>
        cancel("Docker is unavailable; PostgreSQL schema migration tests require a live database")
    }

  private def applyMigration(db: Connection): Unit = {
    val migration = Source.fromFile("migrations/001_core_dispatch_schema.sql")
    try {
      val statement = db.createStatement()
      try statement.execute(migration.mkString)
      finally statement.close()
    } finally migration.close()
  }

  private def tableColumns(db: Connection, tableName: String): Set[String] = {
    val query =
      """select column_name from information_schema.columns where table_schema = 'public' and table_name = ?"""
    val statement = db.prepareStatement(query)
    try {
      statement.setString(1, tableName)
      val results = statement.executeQuery()
      Iterator.continually(results).takeWhile(_.next()).map(_.getString("column_name")).toSet
    } finally statement.close()
  }

  private def foreignKeys(db: Connection, tableName: String): Set[String] = {
    val query =
      """
        |select kcu.column_name, ccu.table_name as foreign_table, ccu.column_name as foreign_column
        |from information_schema.table_constraints tc
        |join information_schema.key_column_usage kcu
        |  on tc.constraint_name = kcu.constraint_name and tc.table_schema = kcu.table_schema
        |join information_schema.constraint_column_usage ccu
        |  on ccu.constraint_name = tc.constraint_name and ccu.table_schema = tc.table_schema
        |where tc.constraint_type = 'FOREIGN KEY' and tc.table_schema = 'public' and tc.table_name = ?
        |""".stripMargin
    val statement = db.prepareStatement(query)
    try {
      statement.setString(1, tableName)
      val results = statement.executeQuery()
      Iterator
        .continually(results)
        .takeWhile(_.next())
        .map(result =>
          s"${result.getString("column_name")}->${result.getString("foreign_table")}.${result.getString("foreign_column")}"
        )
        .toSet
    } finally statement.close()
  }

  private def insertTenant(db: Connection, id: UUID, name: String, apiKeyHash: String): Unit =
    execute(
      db,
      """insert into tenants (id, name, api_key_hash, legal_name, full_legal_name, display_name)
        |values (?, ?, ?, ?, ?, ?)""".stripMargin,
      id,
      name,
      apiKeyHash,
      s"$name Legal Ltd",
      s"$name Full Legal Limited",
      s"$name Dispatch"
    )

  private def execute(db: Connection, sql: String, params: Any*): Unit = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      statement.executeUpdate()
    } finally statement.close()
  }

  private def duplicateFailure(body: => Unit): Unit =
    sqlStateFailure("23505", body)

  private def checkFailure(body: => Unit): Unit =
    sqlStateFailure("23514", body)

  private def foreignKeyFailure(body: => Unit): Unit =
    sqlStateFailure("23503", body)

  private def sqlStateFailure(expected: String, body: => Unit): Unit = {
    val error = intercept[SQLException](body)
    error.getSQLState shouldBe expected
  }

  private def dockerIsAvailable: Boolean =
    Try(DockerClientFactory.instance().client().pingCmd().exec()).isSuccess
}
