package plans

import app.ErrorSanitizer
import auth.AuthenticatedTenant
import constraints.*
import org.slf4j.LoggerFactory
import solver.{OrToolsSolverAdapter, SolveOptions}

import java.sql.Connection
import java.util.UUID

final case class PlanSolveResponse(summary: PersistedPlanSummary, lock: PlanningLockOutcome)

object PlanService {
  private val logger = LoggerFactory.getLogger(getClass)

  def solve(
      db: Connection,
      authenticated: AuthenticatedTenant,
      window: PlanningWindow,
      timeoutSeconds: Int,
      redisUrl: String,
      maxJobs: Int = 500
  ): Either[String, PlanSolveResponse] = {
    if (!window.start.isBefore(window.end))
      return Left("planning_window_start must be before planning_window_end")
    val tenantId = UUID.fromString(authenticated.tenant.id)
    val lock = PlanningLock
      .redisFirst(redisUrl)
      .acquire(authenticated.tenant.id, window.start, window.end)
    val previousAutoCommit = db.getAutoCommit
    try {
      db.setAutoCommit(false)
      if (lock.backend == PlanningLockBackend.DbAdvisoryFallback)
        acquireDbAdvisoryLock(db, lock.key)
      val bundle = PlanRepository.loadInput(db, authenticated, window)
      if (bundle.input.jobs.size > maxJobs) {
        db.rollback()
        return Left(
          s"SOLVER_JOB_LIMIT_EXCEEDED: Ready jobs (${bundle.input.jobs.size}) exceed maximum solver jobs ($maxJobs)"
        )
      }
      val model = ConstraintBuilder.build(bundle.input)
      val result = OrToolsSolverAdapter().solve(model, SolveOptions(timeoutSeconds))
      val persisted = PlanPersistence.persistSolvedPlan(
        db,
        tenantId,
        window,
        bundle,
        PlanRepository.tenantSnapshot(authenticated),
        model,
        result,
        lock
      )
      db.commit()
      Right(PlanSolveResponse(persisted, lock))
    } catch {
      case error: Exception =>
        db.rollback()
        logger.error(
          "Plan solve failed for tenant {}: {}",
          tenantId,
          ErrorSanitizer.sanitizeThrowable(error)
        )
        Left("Dispatch plan solve failed due to an internal error")
    } finally db.setAutoCommit(previousAutoCommit)
  }

  private def acquireDbAdvisoryLock(db: Connection, key: String): Unit = {
    val statement = db.prepareStatement("select pg_advisory_xact_lock(hashtext(?))")
    try {
      statement.setString(1, key)
      val _ = statement.execute()
    } finally statement.close()
  }
}
