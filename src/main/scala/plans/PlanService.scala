package plans

import auth.AuthenticatedTenant
import constraints.*
import solver.{OrToolsSolverAdapter, SolveOptions}

import java.sql.Connection
import java.util.UUID

final case class PlanSolveResponse(summary: PersistedPlanSummary, lock: PlanningLockOutcome)

object PlanService {
  def solve(
      db: Connection,
      authenticated: AuthenticatedTenant,
      window: PlanningWindow,
      timeoutSeconds: Int,
      redisUrl: String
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
        Left(error.getMessage)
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
