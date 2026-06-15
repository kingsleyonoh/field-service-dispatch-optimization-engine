package frontend

import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import ui.UiRoutes

class UiRoutesSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {
  "UI routes" should {
    "render public login and register screens with accessible forms" in {
      Get("/login") ~> UiRoutes.staticRoutes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("Field Dispatch Control")
        body should include("<label for=\"email\"")
        body should include("aria-describedby=\"login-help\"")
      }

      Get("/register") ~> UiRoutes.staticRoutes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("Register tenant")
        body should include("<label for=\"tenant_name\"")
        body should include("SELF_REGISTRATION_ENABLED")
      }
    }

    "render every Phase 3 operational screen with semantic states and keyboard affordances" in {
      val routes = UiRoutes.previewRoutes
      val paths =
        Seq(
          "/",
          "/jobs",
          "/technicians",
          "/plans/preview",
          "/replay",
          "/approvals",
          "/settings",
          "/audit"
        )
      paths.foreach { path =>
        Get(path) ~> routes ~> check {
          status shouldBe StatusCodes.OK
          val body = responseAs[String]
          body should include("<main")
          body should include("<table")
          body should include("aria-live=\"polite\"")
          body should include("data-state=\"loading\"")
          body should include("data-state=\"empty\"")
          body should include("data-state=\"infeasible\"")
          body should include("data-state=\"partial\"")
          body should include("data-state=\"accepted\"")
          body should include("data-state=\"stale-travel\"")
          body should include("data-state=\"validation-error\"")
          body should include("data-state=\"permission-denied\"")
          body should include("data-state=\"integration-disabled\"")
          body should include("accesskey=")
        }
      }
    }

    "render replay UI route and primary navigation affordance" in {
      Get("/replay") ~> UiRoutes.previewRoutes ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("Replay Benchmarks")
        body should include("Run replay")
        body should include("Replay API")
        body should include("href=\"/replay\"")
      }
    }
  }
}
