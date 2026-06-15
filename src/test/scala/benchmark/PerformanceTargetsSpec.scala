package benchmark

import akka.http.scaladsl.testkit.ScalatestRouteTest
import constraints.*
import imports.{CsvImportValidation, CsvParser}
import jobs.BackgroundJobs
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import solver.{DeterministicSolverAdapter, SolveOptions}
import travel.{TravelMatrix, TravelPoint}
import ui.UiRoutes

import java.sql.Connection
import java.time.Instant
import java.util.UUID

class PerformanceTargetsSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {
  "Phase 4 seeded benchmark dataset" should {
    "meet PRD 10b solve, emergency replan, board, import validation, and outbox p95 targets" in {
      val solve = timed {
        val model = ConstraintBuilder.build(seedInput(jobCount = 500, technicianCount = 50))
        DeterministicSolverAdapter().solve(model, SolveOptions(timeoutSeconds = 90))
      }
      solve.value.assignments.size should be > 0
      solve.millis should be < 90000L

      val emergencyReplan = timed {
        val model = ConstraintBuilder.build(
          seedInput(jobCount = 100, technicianCount = 20, emergencyOnly = true)
        )
        DeterministicSolverAdapter().solve(model, SolveOptions(timeoutSeconds = 30))
      }
      emergencyReplan.value.assignments.size should be > 0
      emergencyReplan.millis should be < 30000L

      val boardP95 = percentile95(
        (1 to 30).map(_ =>
          timed { Get("/") ~> UiRoutes.routes ~> check { status.intValue() } }.millis
        )
      )
      boardP95 should be < 300L

      val importValidation = timed {
        val rows = CsvParser.parse(travelMatrixCsv(50000)).rows
        rows.count(row =>
          CsvImportValidation
            .validate(null.asInstanceOf[Connection], UUID.randomUUID(), "travel_matrix", row)
            .isRight
        )
      }
      importValidation.value shouldBe 50000
      importValidation.millis should be < 120000L

      val outboxP95 = percentile95(
        (1 to 40).map(_ =>
          timed {
            BackgroundJobs.publishOutboxEvents(
              null.asInstanceOf[Connection],
              UUID.randomUUID(),
              hubEnabled = false
            )
          }.millis
        )
      )
      outboxP95 should be < 500L
    }
  }

  private final case class Timed[A](value: A, millis: Long)

  private def timed[A](block: => A): Timed[A] = {
    val start = System.nanoTime()
    val value = block
    Timed(value, (System.nanoTime() - start) / 1000000L)
  }

  private def percentile95(values: Seq[Long]): Long = {
    val sorted = values.sorted
    sorted(((sorted.size - 1) * 0.95).ceil.toInt)
  }

  private def seedInput(
      jobCount: Int,
      technicianCount: Int,
      emergencyOnly: Boolean = false
  ): ConstraintInput = {
    val start = Instant.parse("2026-06-09T08:00:00Z")
    val window = PlanningWindow(start, start.plusSeconds(24L * 60L * 60L))
    val technicians = (1 to technicianCount).map(index =>
      ConstraintTechnician(
        externalRef = f"TECH-$index%03d",
        skills = Set("hvac", "electrical", "emergency_response"),
        home = TravelPoint(51.50 + index.toDouble / 10000.0, -0.10),
        maxDailyMinutes = 24 * 60,
        overtimeAllowed = true,
        active = true
      )
    )
    val jobs = (1 to jobCount).map { index =>
      val emergency = emergencyOnly || index % 10 == 0
      ConstraintJob(
        externalRef = f"JOB-$index%05d",
        jobType = if (emergency) JobType.EmergencyCallout else JobType.Repair,
        priority = if (emergency) JobPriority.Emergency else JobPriority.Normal,
        requiredSkills = if (emergency) Set("hvac", "emergency_response") else Set("hvac"),
        location = TravelPoint(51.52 + index.toDouble / 100000.0, -0.11),
        durationMinutes = 20,
        slaDueAt = start.plusSeconds((60L + index.toLong) * 60L)
      )
    }
    ConstraintInput(
      window,
      jobs,
      technicians,
      TravelMatrix(Seq.empty),
      Seq.empty,
      ObjectiveWeights.default
    )
  }

  private def travelMatrixCsv(rows: Int): String = {
    val header = "origin_key,destination_key,travel_minutes,distance_km,source,observed_at"
    val body = (1 to rows).iterator
      .map(index => s"TECH-${index % 50}-home,JOB-$index,15,4.2,manual,2026-06-09T07:00:00Z")
      .mkString("\n")
    s"$header\n$body"
  }
}
