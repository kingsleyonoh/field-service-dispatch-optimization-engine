package constraints

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import travel.{TravelMatrix, TravelMatrixEntry, TravelPoint, TravelSource}

import java.time.Instant

class ConstraintBuilderSpec extends AnyWordSpec with Matchers {
  private val window = PlanningWindow(
    start = Instant.parse("2026-06-01T08:00:00Z"),
    end = Instant.parse("2026-06-01T18:00:00Z")
  )
  private val defaultWeights = ObjectiveWeights.default

  private def job(
      ref: String,
      jobType: JobType,
      skills: Set[String],
      duration: Int = 60,
      due: String = "2026-06-01T12:00:00Z",
      priority: JobPriority = JobPriority.Normal
  ): ConstraintJob =
    ConstraintJob(
      ref,
      jobType,
      priority,
      skills,
      TravelPoint(51.50, -0.10),
      duration,
      Instant.parse(due)
    )

  private def tech(
      ref: String,
      skills: Set[String],
      max: Int = 480,
      overtime: Boolean = false,
      active: Boolean = true
  ): ConstraintTechnician =
    ConstraintTechnician(ref, skills, TravelPoint(51.51, -0.11), max, overtime, active)

  private def input(
      jobs: Seq[ConstraintJob],
      technicians: Seq[ConstraintTechnician],
      travel: TravelMatrix = TravelMatrix(Seq.empty),
      frozen: Seq[FrozenAssignment] = Seq.empty
  ): ConstraintInput = ConstraintInput(window, jobs, technicians, travel, frozen, defaultWeights)

  "ConstraintBuilder" should {
    "build eligibility from job type capability requirements" in {
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(job("JOB-HVAC-1", JobType.Repair, Set("hvac"))),
          technicians =
            Seq(tech("TECH-HVAC", Set("hvac")), tech("TECH-ELECTRICAL", Set("electrical")))
        )
      )
      val jobId = StableId.job("JOB-HVAC-1")

      model.eligibility(jobId).eligibleTechnicianIds shouldBe Seq(StableId.technician("TECH-HVAC"))
      model.eligibility(jobId).rejected.map(r => r.technicianId -> r.reasonCode) should contain(
        StableId.technician("TECH-ELECTRICAL") -> "missing_capability"
      )
      ConstraintRegistry.symbols should contain("job_repair_requires_hvac")
    }

    "emit unscheduled explanations when no active technician has the required capability" in {
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(
            job(
              "JOB-EMERGENCY-1",
              JobType.EmergencyCallout,
              Set("emergency_response"),
              duration = 30,
              due = "2026-06-01T09:00:00Z",
              priority = JobPriority.Emergency
            )
          ),
          technicians = Seq(tech("TECH-HVAC", Set("hvac")))
        )
      )
      val jobId = StableId.job("JOB-EMERGENCY-1")

      model.infeasibleJobs(jobId).reasonCode shouldBe "no_eligible_technician"
      model.infeasibleJobs(jobId).details should include("emergency_response")
      ConstraintRegistry.symbols should contain("job_emergency_callout_requires_emergency_response")
    }

    "respect capacity, overtime, SLA, frozen assignments, and objective cost components" in {
      val frozen = FrozenAssignment(
        jobExternalRef = "JOB-FROZEN",
        technicianExternalRef = "TECH-FROZEN",
        scheduledStart = Instant.parse("2026-06-01T08:00:00Z"),
        scheduledEnd = Instant.parse("2026-06-01T09:00:00Z"),
        status = FrozenAssignmentStatus.Accepted
      )
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(
            job(
              "JOB-FROZEN",
              JobType.Install,
              Set("hvac", "two_person"),
              duration = 120,
              due = "2026-06-01T09:00:00Z",
              priority = JobPriority.High
            )
          ),
          technicians = Seq(
            tech("TECH-FROZEN", Set("hvac", "two_person"), max = 150, overtime = true),
            tech("TECH-OTHER", Set("hvac", "two_person"))
          ),
          travel = TravelMatrix(
            Seq(
              TravelMatrixEntry(
                "TECH-FROZEN-home",
                "JOB-FROZEN",
                20,
                None,
                TravelSource.Manual,
                Instant.parse("2026-06-01T07:00:00Z")
              )
            )
          ),
          frozen = Seq(frozen)
        )
      )
      val jobId = StableId.job("JOB-FROZEN")
      val frozenTech = StableId.technician("TECH-FROZEN")

      model.eligibility(jobId).eligibleTechnicianIds shouldBe Seq(frozenTech)
      model.eligibility(jobId).rejected.map(_.reasonCode) should contain("frozen_assignment")
      model.hardConstraints.frozenAssignments(jobId) shouldBe frozenTech
      model.costs(jobId)(frozenTech).components("travel_minutes") shouldBe BigDecimal(20)
      model.costs(jobId)(frozenTech).components("overtime_minutes") shouldBe BigDecimal(30)
      model.costs(jobId)(frozenTech).components("sla_lateness_minutes") should be > BigDecimal(0)
      model.costs(jobId)(frozenTech).components("churn_moves") shouldBe BigDecimal(0)
    }

    "reject capacity overflow when overtime is not allowed" in {
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(job("JOB-CAPACITY", JobType.Repair, Set("electrical"), duration = 90)),
          technicians = Seq(tech("TECH-LIMITED", Set("electrical"), max = 60))
        )
      )
      val jobId = StableId.job("JOB-CAPACITY")

      model.eligibility(jobId).eligibleTechnicianIds.shouldBe(empty)
      model.eligibility(jobId).rejected.map(_.reasonCode).should(contain("capacity_exceeded"))
      model.infeasibleJobs(jobId).reasonCode.shouldBe("no_eligible_technician")
    }

    "reject work that cannot end inside the planning window" in {
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(job("JOB-LATE-END", JobType.Repair, Set("hvac"), duration = 601)),
          technicians = Seq(tech("TECH-HVAC", Set("hvac"), max = 900))
        )
      )
      val jobId = StableId.job("JOB-LATE-END")

      model.eligibility(jobId).eligibleTechnicianIds shouldBe empty
      model.eligibility(jobId).rejected.map(_.reasonCode) should contain("outside_planning_window")
      model.infeasibleJobs(jobId).reasonCode shouldBe "no_eligible_technician"
    }

    "fail a plan slice with an actionable reason when there are zero active technicians" in {
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(job("JOB-NO-ACTIVE", JobType.Inspection, Set("electrical"))),
          technicians = Seq(tech("TECH-INACTIVE", Set("electrical"), active = false))
        )
      )
      val jobId = StableId.job("JOB-NO-ACTIVE")

      model.technicians shouldBe empty
      model.eligibility(jobId).eligibleTechnicianIds shouldBe empty
      model.infeasibleJobs(jobId).details shouldBe "zero active technicians"
    }

    "ignore but record frozen assignments that sit wholly outside the planning window" in {
      val frozen = FrozenAssignment(
        jobExternalRef = "JOB-OUTSIDE",
        technicianExternalRef = "TECH-OLD",
        scheduledStart = Instant.parse("2026-05-31T08:00:00Z"),
        scheduledEnd = Instant.parse("2026-05-31T09:00:00Z"),
        status = FrozenAssignmentStatus.Accepted
      )
      val model = ConstraintBuilder.build(
        input(
          jobs = Seq(job("JOB-OUTSIDE", JobType.Repair, Set("hvac"))),
          technicians = Seq(tech("TECH-NEW", Set("hvac")), tech("TECH-OLD", Set("hvac"))),
          frozen = Seq(frozen)
        )
      )
      val jobId = StableId.job("JOB-OUTSIDE")

      model.hardConstraints.frozenAssignments should not contain key(jobId)
      model.hardConstraints.ignoredFrozenAssignments(jobId) shouldBe StableId.technician("TECH-OLD")
      model.eligibility(jobId).eligibleTechnicianIds should contain allOf (
        StableId.technician("TECH-NEW"),
        StableId.technician("TECH-OLD")
      )
    }

    "cover every PRD Job Type x Capability registry cell exactly" in {
      val expectedSymbols = Set(
        "job_repair_requires_electrical",
        "job_repair_requires_hvac",
        "job_repair_requires_solar",
        "job_repair_requires_telecom",
        "job_install_requires_electrical",
        "job_install_requires_hvac",
        "job_install_requires_solar",
        "job_install_requires_telecom",
        "job_install_requires_two_person",
        "job_inspection_requires_electrical",
        "job_inspection_requires_hvac",
        "job_inspection_requires_solar",
        "job_inspection_requires_telecom",
        "job_emergency_callout_requires_electrical",
        "job_emergency_callout_requires_hvac",
        "job_emergency_callout_requires_solar",
        "job_emergency_callout_requires_telecom",
        "job_emergency_callout_requires_emergency_response"
      )

      ConstraintRegistry.symbols shouldBe expectedSymbols
    }

    "emit stable deterministic IDs independent of input ordering" in {
      val jobA = job(
        "JOB-A",
        JobType.Inspection,
        Set("electrical"),
        duration = 30,
        priority = JobPriority.Low
      )
      val jobB = jobA.copy(externalRef = "JOB-B")
      val techA = tech("TECH-A", Set("electrical"))
      val techB = tech("TECH-B", Set("electrical"), active = true)
      val first = ConstraintBuilder.build(input(Seq(jobB, jobA), Seq(techB, techA)))
      val second = ConstraintBuilder.build(input(Seq(jobA, jobB), Seq(techA, techB)))

      first.jobs.map(_.id) shouldBe second.jobs.map(_.id)
      first.technicians.map(_.id) shouldBe second.technicians.map(_.id)
      first.snapshot.render shouldBe second.snapshot.render
    }
  }
}
