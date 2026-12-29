package solver

import auth.{AuthenticatedTenant, TenantPrincipal, TenantRecord, TenantRole}
import constraints.*
import imports.{CsvImportValidation, CsvRow, ImportLookupCache}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import plans.PlanService
import replay.GreedyBaseline
import travel.{TravelMatrix, TravelPoint}

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.math.BigDecimal as JBigDecimal
import java.sql.{Connection, PreparedStatement, ResultSet, Timestamp}
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class SolverPerformanceAndLimitsSpec extends AnyWordSpec with Matchers {
  private val window = PlanningWindow(
    start = Instant.parse("2026-06-15T08:00:00Z"),
    end = Instant.parse("2026-06-15T18:00:00Z")
  )

  "OR-Tools and deterministic solver hardening" should {
    "solve 100 jobs across 20 technicians deterministically with pre-grouped constraints" in {
      val technicians = (1 to 20).map(i =>
        ConstraintTechnician(
          externalRef = f"TECH-$i%03d",
          skills = Set("hvac", "electrical"),
          home = TravelPoint(51.50 + i * 0.001, -0.10),
          maxDailyMinutes = 480,
          overtimeAllowed = false,
          active = true
        )
      )
      val jobs = (1 to 100).map(i =>
        ConstraintJob(
          externalRef = f"JOB-$i%04d",
          jobType = JobType.Repair,
          priority = if (i % 5 == 0) JobPriority.High else JobPriority.Normal,
          requiredSkills = Set("hvac"),
          location = TravelPoint(51.51 + i * 0.0005, -0.11),
          durationMinutes = 30,
          slaDueAt = window.start.plusSeconds((120L + i.toLong) * 60L)
        )
      )
      val frozen = Seq(
        FrozenAssignment(
          jobExternalRef = "JOB-0001",
          technicianExternalRef = "TECH-007",
          scheduledStart = window.start,
          scheduledEnd = window.start.plusSeconds(1800),
          status = FrozenAssignmentStatus.Accepted
        )
      )
      val model = ConstraintBuilder.build(
        ConstraintInput(
          window,
          jobs,
          technicians,
          TravelMatrix(Seq.empty),
          frozen,
          ObjectiveWeights.default
        )
      )

      val first = OrToolsSolverAdapter().solve(model, SolveOptions(timeoutSeconds = 10))
      val second = OrToolsSolverAdapter().solve(model, SolveOptions(timeoutSeconds = 10))

      first shouldBe second
      first.status shouldBe SolverStatus.Feasible
      first.assignments.size shouldBe 100
      first.assignments
        .find(_.jobId == StableId.job("JOB-0001"))
        .map(_.technicianId) shouldBe Some(StableId.technician("TECH-007"))

      val greedy = GreedyBaseline.solve(model)
      greedy.assignments.size shouldBe 100
    }

    "return timeout immediately when solve budget is non-positive" in {
      val model = ConstraintBuilder.build(
        ConstraintInput(
          window,
          Seq(
            ConstraintJob(
              "JOB-1",
              JobType.Repair,
              JobPriority.Normal,
              Set("hvac"),
              TravelPoint(51.5, -0.1),
              30,
              window.end
            )
          ),
          Seq(
            ConstraintTechnician("TECH-1", Set("hvac"), TravelPoint(51.5, -0.1), 480, false, true)
          ),
          TravelMatrix(Seq.empty),
          Seq.empty,
          ObjectiveWeights.default
        )
      )

      val result = OrToolsSolverAdapter().solve(model, SolveOptions(timeoutSeconds = 0))
      result.status shouldBe SolverStatus.Timeout
      result.assignments shouldBe empty
    }
  }

  "PlanService maxJobs guard" should {
    "reject ready job counts exceeding maxJobs and roll back cleanly before solving" in {
      val tenantId = UUID.randomUUID()
      val rolledBack = new AtomicBoolean(false)
      val db = fakePlanConnection(jobCount = 5, rolledBack = rolledBack)
      val authenticated = AuthenticatedTenant(
        TenantRecord(
          id = tenantId.toString,
          name = "limit-tenant",
          legalName = "Limit Ltd",
          fullLegalName = "Limit Limited",
          displayName = "Limit",
          address = Map.empty,
          registration = Map.empty,
          contact = Map.empty,
          wordmark = None,
          brandColor = None,
          timezone = "UTC",
          isActive = true
        ),
        TenantPrincipal("api-key", TenantRole.Admin)
      )

      val outcome = PlanService.solve(
        db = db,
        authenticated = authenticated,
        window = window,
        timeoutSeconds = 5,
        redisUrl = "redis://127.0.0.1:1",
        maxJobs = 3
      )

      outcome.isLeft shouldBe true
      outcome.left.toOption.get should include("SOLVER_JOB_LIMIT_EXCEEDED")
      rolledBack.get() shouldBe true
    }
  }

  "CsvImportValidation preloaded lookup cache" should {
    "validate job skills and technician_skills references without per-row DB queries" in {
      val cache = Some(
        ImportLookupCache(
          skillIdsByCode = Map("hvac" -> UUID.randomUUID(), "electrical" -> UUID.randomUUID()),
          technicianIdsByRef = Map("TECH-1" -> UUID.randomUUID())
        )
      )
      val validTechSkill = CsvRow(
        2,
        Map("technician_external_ref" -> "TECH-1", "skill_code" -> "hvac", "level" -> "certified")
      )
      val missingTechSkill = CsvRow(
        3,
        Map(
          "technician_external_ref" -> "TECH-404",
          "skill_code" -> "solar",
          "level" -> "certified"
        )
      )
      val jobRow = CsvRow(
        4,
        Map(
          "external_ref" -> "JOB-1",
          "job_type" -> "repair",
          "priority" -> "normal",
          "status" -> "ready",
          "lat" -> "51.5",
          "lng" -> "-0.1",
          "duration_minutes" -> "60",
          "sla_due_at" -> "2026-06-15T12:00:00Z",
          "required_skills" -> "hvac|unknown_skill"
        )
      )

      CsvImportValidation
        .validate(
          null.asInstanceOf[Connection],
          UUID.randomUUID(),
          "technician_skills",
          validTechSkill,
          cache
        )
        .isRight shouldBe true

      val badResult = CsvImportValidation.validate(
        null.asInstanceOf[Connection],
        UUID.randomUUID(),
        "technician_skills",
        missingTechSkill,
        cache
      )
      badResult.left.toOption.get should contain("unknown technician TECH-404")
      badResult.left.toOption.get should contain("unknown skill solar")

      val draftErrors = CsvImportValidation.jobDraftErrors(
        null.asInstanceOf[Connection],
        UUID.randomUUID(),
        jobRow,
        cache
      )
      draftErrors shouldBe Vector("unknown skill unknown_skill")
    }
  }

  private def fakePlanConnection(jobCount: Int, rolledBack: AtomicBoolean): Connection =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          private var autoCommit = true
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "getAutoCommit" => java.lang.Boolean.valueOf(autoCommit)
              case "setAutoCommit" =>
                autoCommit = args(0).asInstanceOf[java.lang.Boolean].booleanValue()
                null
              case "rollback" =>
                rolledBack.set(true)
                null
              case "prepareStatement" =>
                val sql = args(0).asInstanceOf[String].toLowerCase
                if (sql.contains("from jobs")) fakeJobsStatement(jobCount)
                else fakeEmptyStatement()
              case _ => null
            }
        }
      )
      .asInstanceOf[Connection]

  private def fakeJobsStatement(jobCount: Int): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
            m.getName match {
              case "executeQuery" =>
                var index = 0
                Proxy.newProxyInstance(
                  getClass.getClassLoader,
                  Array(classOf[ResultSet]),
                  new InvocationHandler {
                    override def invoke(rp: Any, rm: Method, ra: Array[AnyRef]): AnyRef =
                      rm.getName match {
                        case "next" =>
                          val hasNext = index < jobCount
                          if (hasNext) index += 1
                          java.lang.Boolean.valueOf(hasNext)
                        case "getObject" => UUID.randomUUID()
                        case "getString" =>
                          ra(0).asInstanceOf[String] match {
                            case "external_ref" => s"JOB-$index"
                            case "job_type"     => "repair"
                            case "priority"     => "normal"
                            case "skills"       => "[\"hvac\"]"
                            case _              => ""
                          }
                        case "getBigDecimal" => new JBigDecimal("51.5")
                        case "getInt"        => java.lang.Integer.valueOf(30)
                        case "getTimestamp"  => Timestamp.from(window.end)
                        case _               => null
                      }
                  }
                )
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[PreparedStatement]

  private def fakeEmptyStatement(): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          override def invoke(p: Any, m: Method, a: Array[AnyRef]): AnyRef =
            m.getName match {
              case "execute" => java.lang.Boolean.TRUE
              case "executeQuery" =>
                Proxy.newProxyInstance(
                  getClass.getClassLoader,
                  Array(classOf[ResultSet]),
                  new InvocationHandler {
                    override def invoke(rp: Any, rm: Method, ra: Array[AnyRef]): AnyRef =
                      rm.getName match {
                        case "next" => java.lang.Boolean.FALSE
                        case _      => null
                      }
                  }
                )
              case "close" => null
              case _       => null
            }
        }
      )
      .asInstanceOf[PreparedStatement]
}
