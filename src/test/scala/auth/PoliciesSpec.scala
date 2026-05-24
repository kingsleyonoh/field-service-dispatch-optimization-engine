package auth

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class PoliciesSpec extends AnyWordSpec with Matchers {
  "Role-resource dispatch policies" should {
    "expose every PRD Role x Dispatch Resources symbol and allow documented access" in {
      Policies.can_admin_manage_jobs shouldBe true
      Policies.can_admin_manage_technicians shouldBe true
      Policies.can_admin_manage_plans shouldBe true
      Policies.can_admin_manage_overrides shouldBe true
      Policies.can_admin_manage_objective_settings shouldBe true
      Policies.can_admin_read_audit_logs shouldBe true

      Policies.can_dispatcher_manage_jobs shouldBe true
      Policies.can_dispatcher_read_technicians shouldBe true
      Policies.can_dispatcher_manage_plans shouldBe true
      Policies.can_dispatcher_manage_overrides shouldBe true
      Policies.can_dispatcher_read_audit_logs shouldBe true

      Policies.can_supervisor_read_jobs shouldBe true
      Policies.can_supervisor_read_technicians shouldBe true
      Policies.can_supervisor_approve_plans shouldBe true
      Policies.can_supervisor_manage_overrides shouldBe true
      Policies.can_supervisor_read_objective_settings shouldBe true
      Policies.can_supervisor_read_audit_logs shouldBe true

      Policies.can_auditor_read_jobs shouldBe true
      Policies.can_auditor_read_technicians shouldBe true
      Policies.can_auditor_read_plans shouldBe true
      Policies.can_auditor_read_overrides shouldBe true
      Policies.can_auditor_read_audit_logs shouldBe true
    }

    "fail closed for denied PRD cells and unknown roles" in {
      Policies.can(
        TenantRole.Dispatcher,
        PolicyAction.Manage,
        DispatchResource.ObjectiveSettings
      ) shouldBe false
      Policies.can(
        TenantRole.Auditor,
        PolicyAction.Manage,
        DispatchResource.ObjectiveSettings
      ) shouldBe false
      Policies.can(TenantRole.Auditor, PolicyAction.Approve, DispatchResource.Plans) shouldBe false
      Policies.can(TenantRole.System, PolicyAction.Manage, DispatchResource.Jobs) shouldBe false
    }
  }
}
