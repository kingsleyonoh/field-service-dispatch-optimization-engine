package release

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class ReleaseArtifactsSpec extends AnyWordSpec with Matchers {
  "Release artifacts" should {
    "provide Docker, GHCR, production compose, deployment docs, JSON log readiness, and benchmark report" in {
      val dockerfile = Files.readString(Path.of("Dockerfile"), StandardCharsets.UTF_8)
      val workflow = Files.readString(Path.of(".github/workflows/ci.yml"), StandardCharsets.UTF_8)
      val prodCompose = Files.readString(Path.of("docker-compose.prod.yml"), StandardCharsets.UTF_8)
      val deployment = Files.readString(Path.of("docs/deployment.md"), StandardCharsets.UTF_8)
      val benchmark = Files.readString(Path.of("docs/benchmark-report.md"), StandardCharsets.UTF_8)
      val env = Files.readString(Path.of(".env.example"), StandardCharsets.UTF_8)

      dockerfile should include("sbt assembly")
      dockerfile should include("USER")
      workflow should include("docker/build-push-action")
      workflow should include("ghcr.io")
      prodCompose should include("POSTGRES_PASSWORD")
      deployment should include("/health/ready")
      deployment should include("JSON logs")
      deployment should include("Prometheus")
      benchmark should include("SLA hit rate")
      benchmark should include("travel minutes")
      benchmark should include("optimizer improves")
      env should include("NOTIFICATION_HUB_ENABLED=false")
      env should include("WORKFLOW_ENGINE_ENABLED=false")
    }

    "keep release artifacts free of real secret-looking values" in {
      val checked = Seq("docker-compose.prod.yml", "docs/deployment.md")
        .map(path => path -> Files.readString(Path.of(path), StandardCharsets.UTF_8))

      checked.foreach { case (path, text) =>
        withClue(path) {
          text should not include "sk_live_"
          text should not include "AKIA"
          text should not include "password=field_dispatch"
        }
      }
    }
  }
}
