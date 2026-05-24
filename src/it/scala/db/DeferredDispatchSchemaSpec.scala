package db

import java.util.UUID

import org.scalatest.wordspec.AnyWordSpec

class DeferredDispatchSchemaSpec extends AnyWordSpec with CoreDispatchSchemaIntegrationSupport {
  "Deferred dispatch schema constraints" should {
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
}
