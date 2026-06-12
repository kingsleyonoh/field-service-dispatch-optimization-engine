package replay

import constraints.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import travel.{TravelMatrix, TravelMatrixEntry, TravelPoint, TravelSource}

import java.time.Instant

class ReplayServiceSpec extends AnyWordSpec with Matchers {
  private val window = PlanningWindow(
    Instant.parse("2026-06-01T08:00:00Z"),
    Instant.parse("2026-06-01T18:00:00Z")
  )

  private def job(
      ref: String,
      priority: JobPriority,
      sla: String,
      lat: BigDecimal = BigDecimal("51.50")
  ): ConstraintJob = ConstraintJob(
    ref,
    JobType.Repair,
    priority,
    Set("hvac"),
    TravelPoint(lat, BigDecimal("-0.10")),
    120,
    Instant.parse(sla)
  )

  private def tech(ref: String): ConstraintTechnician = ConstraintTechnician(
    ref,
    Set("hvac"),
    TravelPoint(BigDecimal("51.50"), BigDecimal("-0.10")),
    480,
    overtimeAllowed = false,
    active = true
  )

  "ReplayService" should {
    "compare optimizer and greedy baseline from the same deterministic snapshot" in {
      val input = ConstraintInput(
        window,
        Seq(
          job("JOB-LOW-FAR", JobPriority.Low, "2026-06-01T17:00:00Z"),
          job("JOB-EMERGENCY-NEAR", JobPriority.Emergency, "2026-06-01T09:00:00Z")
        ),
        Seq(tech("TECH-A"), tech("TECH-B")),
        TravelMatrix(
          Seq(
            TravelMatrixEntry(
              "TECH-A-home",
              "JOB-LOW-FAR",
              5,
              None,
              TravelSource.Manual,
              window.start
            ),
            TravelMatrixEntry(
              "TECH-B-home",
              "JOB-LOW-FAR",
              90,
              None,
              TravelSource.Manual,
              window.start
            ),
            TravelMatrixEntry(
              "TECH-A-home",
              "JOB-EMERGENCY-NEAR",
              90,
              None,
              TravelSource.Manual,
              window.start
            ),
            TravelMatrixEntry(
              "TECH-B-home",
              "JOB-EMERGENCY-NEAR",
              5,
              None,
              TravelSource.Manual,
              window.start
            )
          )
        ),
        Seq.empty,
        ObjectiveWeights.default
      )

      val report = ReplayService.compare(input, timeoutSeconds = 5)

      report.inputSnapshotHash should not be empty
      report.baseline.inputSnapshotHash shouldBe report.optimizer.inputSnapshotHash
      report.metrics.fields.keySet should contain allOf (
        "sla_hit_rate_delta",
        "travel_minutes_delta",
        "overtime_minutes_delta",
        "churn_count_delta",
        "unscheduled_jobs_delta",
        "solve_duration_ms"
      )
      report.json.render should include("greedy_baseline")
      report.json.render should include("optimizer")
    }

    "reject replay windows that exceed the configured maximum days" in {
      val tooLong = PlanningWindow(
        Instant.parse("2026-06-01T00:00:00Z"),
        Instant.parse("2026-07-10T00:00:00Z")
      )

      ReplayService.validateWindow(tooLong, maxDays = 31).swap.toOption.get should include(
        "REPLAY_WINDOW_TOO_LARGE"
      )
    }
  }
}
