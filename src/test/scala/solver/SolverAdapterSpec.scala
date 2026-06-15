package solver

import constraints.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import travel.{TravelMatrix, TravelMatrixEntry, TravelPoint, TravelSource}

import java.time.Instant

class SolverAdapterSpec extends AnyWordSpec with Matchers {
  private val window = PlanningWindow(
    start = Instant.parse("2026-06-01T08:00:00Z"),
    end = Instant.parse("2026-06-01T18:00:00Z")
  )

  private def model: ConstraintModel = ConstraintBuilder.build(
    ConstraintInput(
      planningWindow = window,
      jobs = Seq(
        ConstraintJob(
          externalRef = "JOB-1",
          jobType = JobType.Repair,
          priority = JobPriority.Normal,
          requiredSkills = Set("hvac"),
          location = TravelPoint(51.50, -0.10),
          durationMinutes = 60,
          slaDueAt = Instant.parse("2026-06-01T12:00:00Z")
        ),
        ConstraintJob(
          externalRef = "JOB-NO-TECH",
          jobType = JobType.EmergencyCallout,
          priority = JobPriority.Emergency,
          requiredSkills = Set("emergency_response"),
          location = TravelPoint(51.60, -0.10),
          durationMinutes = 30,
          slaDueAt = Instant.parse("2026-06-01T09:00:00Z")
        )
      ),
      technicians = Seq(
        ConstraintTechnician(
          "TECH-A",
          Set("hvac"),
          TravelPoint(51.51, -0.11),
          480,
          false,
          active = true
        ),
        ConstraintTechnician(
          "TECH-B",
          Set("hvac"),
          TravelPoint(51.52, -0.12),
          480,
          false,
          active = true
        )
      ),
      travelMatrix = TravelMatrix(
        Seq(
          TravelMatrixEntry(
            "TECH-A-home",
            "JOB-1",
            10,
            None,
            TravelSource.Csv,
            Instant.parse("2026-06-01T07:00:00Z")
          ),
          TravelMatrixEntry(
            "TECH-B-home",
            "JOB-1",
            30,
            None,
            TravelSource.Csv,
            Instant.parse("2026-06-01T07:00:00Z")
          )
        )
      ),
      frozenAssignments = Seq.empty,
      objectiveWeights = ObjectiveWeights.default
    )
  )

  "SolverAdapter" should {
    "return vendor-neutral deterministic assignments and score summaries" in {
      val adapter: SolverAdapter = DeterministicSolverAdapter()

      val first = adapter.solve(model, SolveOptions(timeoutSeconds = 5))
      val second = adapter.solve(model, SolveOptions(timeoutSeconds = 5))

      first.status shouldBe SolverStatus.PartiallyFeasible
      first.assignments.map(a => a.jobId -> a.technicianId) shouldBe Seq(
        StableId.job("JOB-1") -> StableId.technician("TECH-A")
      )
      first.unscheduled.map(_.jobId) should contain(StableId.job("JOB-NO-TECH"))
      first.scoreSummary.components("travel_minutes") shouldBe BigDecimal(10)
      first shouldBe second
      first.trace.vendor shouldBe "deterministic-scala"
      first.trace.details("or_tools_invoked") shouldBe "false"
    }

    "invoke Google OR-Tools for assignment selection while preserving deterministic results" in {
      val adapter: SolverAdapter = OrToolsSolverAdapter()

      val first = adapter.solve(model, SolveOptions(timeoutSeconds = 5))
      val second = adapter.solve(model, SolveOptions(timeoutSeconds = 5))

      first.status shouldBe SolverStatus.PartiallyFeasible
      first.assignments.map(a => a.jobId -> a.technicianId) shouldBe Seq(
        StableId.job("JOB-1") -> StableId.technician("TECH-A")
      )
      first.unscheduled.map(_.jobId) should contain(StableId.job("JOB-NO-TECH"))
      first.trace.vendor shouldBe "google-or-tools-cp-sat"
      first.trace.details("or_tools_invoked") shouldBe "true"
      first.trace.details("fallback_used") shouldBe "false"
      first shouldBe second
    }

    "sequence multiple jobs without exceeding technician capacity" in {
      val sequencingModel = ConstraintBuilder.build(
        ConstraintInput(
          planningWindow = window,
          jobs = Seq(
            ConstraintJob(
              "JOB-A",
              JobType.Repair,
              JobPriority.Normal,
              Set("hvac"),
              TravelPoint(51.50, -0.10),
              30,
              Instant.parse("2026-06-01T15:00:00Z")
            ),
            ConstraintJob(
              "JOB-B",
              JobType.Repair,
              JobPriority.Normal,
              Set("hvac"),
              TravelPoint(51.51, -0.10),
              30,
              Instant.parse("2026-06-01T15:00:00Z")
            ),
            ConstraintJob(
              "JOB-C",
              JobType.Repair,
              JobPriority.Normal,
              Set("hvac"),
              TravelPoint(51.52, -0.10),
              30,
              Instant.parse("2026-06-01T15:00:00Z")
            )
          ),
          technicians = Seq(
            ConstraintTechnician(
              "TECH-CAP",
              Set("hvac"),
              TravelPoint(51.49, -0.11),
              60,
              false,
              active = true
            )
          ),
          travelMatrix = TravelMatrix(Seq.empty),
          frozenAssignments = Seq.empty,
          objectiveWeights = ObjectiveWeights.default
        )
      )
      val adapter: SolverAdapter = DeterministicSolverAdapter()

      val result = adapter.solve(sequencingModel, SolveOptions(timeoutSeconds = 5))

      result.status shouldBe SolverStatus.PartiallyFeasible
      result.assignments.map(_.jobId) shouldBe Seq(StableId.job("JOB-A"), StableId.job("JOB-B"))
      result.assignments.map(_.scheduledStart) shouldBe Seq(
        window.start,
        window.start.plusSeconds(30L * 60L)
      )
      result.assignments.map(_.scheduledEnd) shouldBe Seq(
        window.start.plusSeconds(30L * 60L),
        window.start.plusSeconds(60L * 60L)
      )
      result.unscheduled.map(unscheduled =>
        unscheduled.jobId -> unscheduled.reasonCode
      ) shouldBe Seq(
        StableId.job("JOB-C") -> "capacity_exceeded"
      )
    }

    "leave infeasible jobs unscheduled instead of fabricating assignments" in {
      val adapter: SolverAdapter = DeterministicSolverAdapter()
      val infeasibleOnly = model.copy(
        jobs = model.jobs.filter(_.id == StableId.job("JOB-NO-TECH")),
        eligibility = model.eligibility.filter(_._1 == StableId.job("JOB-NO-TECH")),
        infeasibleJobs = model.infeasibleJobs.filter(_._1 == StableId.job("JOB-NO-TECH")),
        costs = model.costs.filter(_._1 == StableId.job("JOB-NO-TECH"))
      )

      val result = adapter.solve(infeasibleOnly, SolveOptions(timeoutSeconds = 5))

      result.status shouldBe SolverStatus.Infeasible
      result.assignments shouldBe empty
      result.unscheduled.map(_.reasonCode) shouldBe Seq("no_eligible_technician")
    }
  }
}
