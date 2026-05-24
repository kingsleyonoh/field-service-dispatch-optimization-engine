package ci

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class CiWorkflowSpec extends AnyWordSpec with Matchers {
  "CI workflow" should {
    "run formatting, unit, integration, Playwright smoke, and GHCR image build gates" in {
      val workflow = Files.readString(Path.of(".github/workflows/ci.yml"), StandardCharsets.UTF_8)

      workflow.should(include("sbt scalafmtCheckAll"))
      workflow.should(include("sbt test"))
      workflow.should(include("sbt IntegrationTest/test"))
      workflow.should(include("npx playwright test"))
      workflow.should(include("docker/build-push-action"))
      workflow.should(include("ghcr.io"))
    }

    "avoid hardcoded registry credentials by using GitHub token permissions" in {
      val workflow = Files.readString(Path.of(".github/workflows/ci.yml"), StandardCharsets.UTF_8)

      workflow.should(include("packages: write"))
      workflow.should(include("GITHUB_TOKEN"))
      workflow.should(not(include("password:" + " field_dispatch")))
    }

    "configure assembly merges for duplicate module metadata in the Docker image build path" in {
      val buildDefinition = Files.readString(Path.of("build.sbt"), StandardCharsets.UTF_8)

      buildDefinition.should(include("assembly / assemblyMergeStrategy"))
      buildDefinition.should(
        include("case PathList(\"module-info.class\") => MergeStrategy.discard")
      )
      buildDefinition.should(
        include("case PathList(\"META-INF\", \"versions\", \"9\", \"module-info.class\")")
      )
      buildDefinition.should(
        include("case PathList(\"META-INF\", \"io.netty.versions.properties\")")
      )
    }
  }
}
