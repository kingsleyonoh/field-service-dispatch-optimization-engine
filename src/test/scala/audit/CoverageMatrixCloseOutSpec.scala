package audit

import auth.{DispatchResource, Policies, PolicyAction, TenantRole}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class CoverageMatrixCloseOutSpec extends AnyWordSpec with Matchers {
  "Coverage matrix close-out" should {
    "prove Role x Dispatch Resources policy cells match API and UI affordance surfaces" in {
      val expected = Map(
        TenantRole.Admin -> Map(
          DispatchResource.Jobs -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.Technicians -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.Plans -> Set(
            PolicyAction.Read,
            PolicyAction.Manage,
            PolicyAction.Approve
          ),
          DispatchResource.Overrides -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.ObjectiveSettings -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.AuditLogs -> Set(PolicyAction.Read, PolicyAction.Manage)
        ),
        TenantRole.Dispatcher -> Map(
          DispatchResource.Jobs -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.Technicians -> Set(PolicyAction.Read),
          DispatchResource.Plans -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.Overrides -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.ObjectiveSettings -> Set.empty,
          DispatchResource.AuditLogs -> Set(PolicyAction.Read)
        ),
        TenantRole.Supervisor -> Map(
          DispatchResource.Jobs -> Set(PolicyAction.Read),
          DispatchResource.Technicians -> Set(PolicyAction.Read),
          DispatchResource.Plans -> Set(PolicyAction.Read, PolicyAction.Approve),
          DispatchResource.Overrides -> Set(PolicyAction.Read, PolicyAction.Manage),
          DispatchResource.ObjectiveSettings -> Set(PolicyAction.Read),
          DispatchResource.AuditLogs -> Set(PolicyAction.Read)
        ),
        TenantRole.Auditor -> Map(
          DispatchResource.Jobs -> Set(PolicyAction.Read),
          DispatchResource.Technicians -> Set(PolicyAction.Read),
          DispatchResource.Plans -> Set(PolicyAction.Read),
          DispatchResource.Overrides -> Set(PolicyAction.Read),
          DispatchResource.ObjectiveSettings -> Set.empty,
          DispatchResource.AuditLogs -> Set(PolicyAction.Read)
        )
      )

      expected.foreach { case (role, resources) =>
        resources.foreach { case (resource, allowed) =>
          PolicyAction.values.foreach { action =>
            withClue(s"$role $action $resource") {
              Policies.can(role, action, resource) shouldBe allowed(action)
            }
          }
        }
      }

      val ui = read("src/main/scala/ui/UiRoutes.scala")
      Seq("Jobs", "Technicians", "Plan Detail", "Approval Queue", "Settings", "Audit Log")
        .foreach(label => ui should include(label))
      val routes = read("src/main/scala/plans/DispatchActionRoutes.scala")
      Seq("accept", "reject", "override", "freeze", "approvals", "audit")
        .foreach(path => routes should include(path))
    }
  }

  private def read(path: String): String =
    Files.readString(Path.of(path), StandardCharsets.UTF_8)
}
