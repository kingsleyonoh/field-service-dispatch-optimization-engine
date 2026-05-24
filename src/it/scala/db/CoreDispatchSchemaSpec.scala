package db

import java.util.UUID

import org.scalatest.wordspec.AnyWordSpec

class CoreDispatchSchemaSpec extends AnyWordSpec with CoreDispatchSchemaIntegrationSupport {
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
  }
}
