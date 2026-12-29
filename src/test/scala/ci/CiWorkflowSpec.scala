package ci

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.regex.Pattern

class CiWorkflowSpec extends AnyWordSpec with Matchers {
  "CI workflow" should {
    "run formatting, unit, integration, Playwright smoke, and GHCR image build gates" in {
      val workflow = Files.readString(Path.of(".github/workflows/ci.yml"), StandardCharsets.UTF_8)

      workflow.should(include("runs-on: ubuntu-24.04"))
      workflow.should(not(include("runs-on: ubuntu-latest")))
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

    "document JDBC database URLs without secret-shaped PostgreSQL credentials" in {
      val prdPath = Path.of("docs/field-service-dispatch-optimization-engine_prd.md")
      val productionCompose =
        Files.readString(Path.of("docker-compose.prod.yml"), StandardCharsets.UTF_8)
      val secretShapedPostgresUrl =
        Pattern.compile("DATABASE_URL[:=] ?postgres(ql)?://[^\\s:]+:[^@\\s]+@")

      if (Files.exists(prdPath)) {
        val prd = Files.readString(prdPath, StandardCharsets.UTF_8)
        prd.should(
          include(
            "DATABASE_URL=jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=<POSTGRES_PASSWORD>"
          )
        )
        val _ = secretShapedPostgresUrl.matcher(prd).find().shouldBe(false)
      }
      productionCompose.should(
        include(
          "DATABASE_URL: \"jdbc:postgresql://postgres:5432/field_dispatch?user=field_dispatch&password=${POSTGRES_PASSWORD}\""
        )
      )
      secretShapedPostgresUrl.matcher(productionCompose).find().shouldBe(false)
    }

    "record the Phase 0 PRD validation support sweep before close-out" in {
      val progressPath = Path.of("docs/progress.md")
      assume(Files.exists(progressPath), "docs/progress.md is gitignored in clean CI checkouts")
      val progress = Files.readString(progressPath, StandardCharsets.UTF_8)
      val phaseZero = progress
        .split("(?m)(?=^## Phase )")
        .find(_.startsWith("## Phase 0: Project Foundation"))
        .getOrElse(fail("Phase 0 block missing from progress.md"))
      val supportTitle =
        "[FIX] Phase 0: Project Foundation support — run PRD validation sweep — PRD N/A (runtime support)"

      phaseZero.should(include(s"- [x] $supportTitle"))
      phaseZero.should(include("**Support workflow:** validate-prd"))
      phaseZero.should(include("**Support scope:** Phase 0: Project Foundation"))
      phaseZero.should(
        include("**Evidence:** PRD validation sweep found no objective Phase 0 gaps")
      )
      phaseZero.indexOf(supportTitle).should(be < phaseZero.indexOf("[AUDIT] Phase 0 close-out"))
    }

    "record the Phase 0 security audit support sweep before close-out" in {
      val progressPath = Path.of("docs/progress.md")
      assume(Files.exists(progressPath), "docs/progress.md is gitignored in clean CI checkouts")
      val progress = Files.readString(progressPath, StandardCharsets.UTF_8)
      val phaseZero = progress
        .split("(?m)(?=^## Phase )")
        .find(_.startsWith("## Phase 0: Project Foundation"))
        .getOrElse(fail("Phase 0 block missing from progress.md"))
      val supportTitle =
        "[FIX] Phase 0: Project Foundation support — run security audit sweep — PRD N/A (runtime support)"

      phaseZero.should(include(s"- [x] $supportTitle"))
      phaseZero.should(include("**Support workflow:** security-audit"))
      phaseZero.should(include("**Support scope:** Phase 0: Project Foundation"))
      phaseZero.should(include("**Evidence:** Security audit sweep"))
      phaseZero.indexOf(supportTitle).should(be < phaseZero.indexOf("[AUDIT] Phase 0 close-out"))
    }

    "record the Phase 1 PRD validation support sweep before close-out" in {
      val progressPath = Path.of("docs/progress.md")
      assume(Files.exists(progressPath), "docs/progress.md is gitignored in clean CI checkouts")
      val progress = Files.readString(progressPath, StandardCharsets.UTF_8)
      val phaseOne = progress
        .split("(?m)(?=^## Phase )")
        .find(_.startsWith("## Phase 1: Tenant Foundation, Data Model, and Imports"))
        .getOrElse(fail("Phase 1 block missing from progress.md"))
      val supportTitle =
        "[FIX] Phase 1: Tenant Foundation, Data Model, and Imports support — run PRD validation sweep — PRD N/A (runtime support)"

      phaseOne.should(include(s"- [x] $supportTitle"))
      phaseOne.should(include("**Support workflow:** validate-prd"))
      phaseOne.should(
        include("**Support scope:** Phase 1: Tenant Foundation, Data Model, and Imports")
      )
      phaseOne.should(include("**Evidence:** PRD validation sweep found no objective Phase 1 gaps"))
      phaseOne.indexOf(supportTitle).should(be < phaseOne.indexOf("[AUDIT] Phase 1 close-out"))
    }

    "suppress Docker client debug headers in test logs" in {
      val logback =
        Files.readString(Path.of("src/test/resources/logback-test.xml"), StandardCharsets.UTF_8)

      logback.should(include("com.github.dockerjava"))
      logback.should(include("org.testcontainers"))
      logback.should(include("level=\"WARN\""))
    }

    "document PRD-declared CSV import schemas for every Phase 1 import kind" in {
      val importFormats =
        Files.readString(Path.of("docs/import_formats.md"), StandardCharsets.UTF_8)
      val requiredSnippets = Vector(
        "POST /api/imports/technicians",
        "external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status",
        "POST /api/imports/skills",
        "code,name",
        "POST /api/imports/technician_skills",
        "technician_external_ref,skill_code,level",
        "POST /api/imports/jobs",
        "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills",
        "POST /api/imports/travel_matrix",
        "origin_key,destination_key,travel_minutes,distance_km,source,observed_at"
      )

      requiredSnippets.foreach(snippet => importFormats.should(include(snippet)))
    }

    "keep phase close-out audit rows after all work items in that phase" in {
      val progressPath = Path.of("docs/progress.md")
      assume(Files.exists(progressPath), "docs/progress.md is gitignored in clean CI checkouts")
      val progress = Files.readString(progressPath, StandardCharsets.UTF_8)
      val phaseBlocks = progress
        .split("(?m)(?=^## Phase )")
        .filter(_.startsWith("## Phase "))

      phaseBlocks.foreach { block =>
        val lines = block.linesIterator.toVector
        val closeOutIndex =
          lines.indexWhere(line => line.matches("^- \\[.\\] \\[AUDIT\\] Phase \\d+ close-out:.*"))

        if (closeOutIndex >= 0) {
          val followingWorkItem = lines.drop(closeOutIndex + 1).find(_.startsWith("- ["))
          withClue(s"Phase close-out row must be last in its phase block: ${lines.head}") {
            followingWorkItem.shouldBe(None)
            ()
          }
        }
      }
    }
  }
}
