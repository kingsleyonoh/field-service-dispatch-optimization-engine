package app

import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class HealthRoutesSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {
  "Health routes" should {
    "return process health JSON from the real route" in {
      Get("/health") ~> HealthRoutes.routes ~> check {
        status.shouldBe(StatusCodes.OK)
        contentType.mediaType.value.shouldBe("application/json")
        responseAs[String].contains("\"status\":\"ok\"").shouldBe(true)
      }
    }

    "reject unknown paths instead of silently succeeding" in {
      Get("/unknown") ~> HealthRoutes.routes ~> check {
        handled.shouldBe(false)
      }
    }
  }
}
