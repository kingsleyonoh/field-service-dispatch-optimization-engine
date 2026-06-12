package solver

import constraints.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import travel.{TravelMatrix, TravelPoint}

import java.time.Instant

class SolverDeterminismRegressionSpec extends AnyWordSpec with Matchers {
  private val window =
    PlanningWindow(Instant.parse("2026-06-01T08:00:00Z"), Instant.parse("2026-06-01T10:00:00Z"))

  "Deterministic solver regression coverage" should {
    "preserve frozen assignments and replay reproducibility across input ordering" in {
      val frozen = FrozenAssignment(
        "JOB-FROZEN",
        "TECH-B",
        window.start,
        window.start.plusSeconds(1800),
        FrozenAssignmentStatus.Accepted
      )
      val first = build(Seq("JOB-FROZEN", "JOB-OTHER"), Seq("TECH-A", "TECH-B"), Seq(frozen))
      val second = build(Seq("JOB-OTHER", "JOB-FROZEN"), Seq("TECH-B", "TECH-A"), Seq(frozen))
      val adapter = DeterministicSolverAdapter()

      val firstResult = adapter.solve(first, SolveOptions(5))
      val secondResult = adapter.solve(second, SolveOptions(5))

      firstResult.assignments
        .map(a => a.jobId -> a.technicianId)
        .toSet shouldBe secondResult.assignments.map(a => a.jobId -> a.technicianId).toSet
      firstResult.assignments
        .find(_.jobId == StableId.job("JOB-FROZEN"))
        .map(_.technicianId) shouldBe Some(StableId.technician("TECH-B"))
      firstResult.scoreSummary shouldBe secondResult.scoreSummary
    }

    "return partial plans with stable score summaries rather than dropping infeasible work" in {
      val model = ConstraintBuilder.build(
        ConstraintInput(
          window,
          Seq(
            ConstraintJob(
              "JOB-OK",
              JobType.Repair,
              JobPriority.Normal,
              Set("hvac"),
              TravelPoint(51.5, -0.1),
              30,
              Instant.parse("2026-06-01T09:00:00Z")
            ),
            ConstraintJob(
              "JOB-BAD",
              JobType.Install,
              JobPriority.High,
              Set("solar"),
              TravelPoint(51.6, -0.2),
              30,
              Instant.parse("2026-06-01T09:00:00Z")
            )
          ),
          Seq(
            ConstraintTechnician(
              "TECH-HVAC",
              Set("hvac"),
              TravelPoint(51.5, -0.1),
              480,
              false,
              true
            )
          ),
          TravelMatrix(Seq.empty),
          Seq.empty,
          ObjectiveWeights.default
        )
      )

      val result = DeterministicSolverAdapter().solve(model, SolveOptions(5))

      result.status shouldBe SolverStatus.PartiallyFeasible
      result.assignments.map(_.jobId) shouldBe Seq(StableId.job("JOB-OK"))
      result.unscheduled.map(_.jobId) shouldBe Seq(StableId.job("JOB-BAD"))
      result.scoreSummary.components.keySet should contain("travel_minutes")
    }

    "return a deterministic timeout result when the solve budget is exhausted before work starts" in {
      val model = build(Seq("JOB-TIMEOUT"), Seq("TECH-A"), Seq.empty)

      val result = DeterministicSolverAdapter().solve(model, SolveOptions(0))

      result.status shouldBe SolverStatus.Timeout
      result.assignments shouldBe empty
      result.unscheduled.map(_.reasonCode) shouldBe Seq("solver_timeout")
      result.trace.details("timeout_triggered") shouldBe "true"
      result.scoreSummary.total shouldBe BigDecimal(0)
    }
  }

  private def build(
      jobRefs: Seq[String],
      techRefs: Seq[String],
      frozen: Seq[FrozenAssignment]
  ): ConstraintModel =
    ConstraintBuilder.build(
      ConstraintInput(
        window,
        jobRefs.map(ref =>
          ConstraintJob(
            ref,
            JobType.Repair,
            JobPriority.Normal,
            Set("hvac"),
            TravelPoint(51.5, -0.1),
            30,
            Instant.parse("2026-06-01T09:30:00Z")
          )
        ),
        techRefs.map(ref =>
          ConstraintTechnician(ref, Set("hvac"), TravelPoint(51.5, -0.1), 480, false, true)
        ),
        TravelMatrix(Seq.empty),
        frozen,
        ObjectiveWeights.default
      )
    )
}
