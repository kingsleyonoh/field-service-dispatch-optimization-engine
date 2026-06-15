package frontend

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class ProductDesignBaselineSpec extends AnyWordSpec with Matchers {
  "Frontend product and design baseline" should {
    "document the Twirl and HTMX operational UI intent from the PRD" in {
      val product = Files.readString(Path.of("PRODUCT.md"), StandardCharsets.UTF_8)

      product.should(include("Dispatchers"))
      product.should(include("explainable operational decision engine"))
      product.should(include("Twirl"))
      product.should(include("HTMX"))
      product.should(include("No native mobile app"))
    }

    "document accessibility, responsive behavior, and required state coverage" in {
      val design = Files.readString(Path.of("DESIGN.md"), StandardCharsets.UTF_8)

      Seq(
        "loading",
        "empty",
        "infeasible",
        "partial",
        "accepted",
        "stale-travel",
        "validation-error",
        "permission-denied",
        "integration-disabled"
      ).foreach(state => design.should(include(state)))
      design.should(include("visible focus"))
      design.should(include("ARIA"))
      design.should(include("Mobile"))
      design.should(include("reduced-motion"))
    }
  }
}
