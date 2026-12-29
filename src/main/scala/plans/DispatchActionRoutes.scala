package plans

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.{ErrorResponses, RequestGuards}
import app.{AppConfig, BlockingExecutionContext}
import auth.{
  AuthenticatedTenant,
  AuthRoutes,
  DispatchResource,
  Policies,
  PolicyAction,
  SimpleJson,
  TenantRole
}
import db.ConnectionProvider
import json.{JsonValue, SnapshotCodec}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{Connection, PreparedStatement, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Try

class DispatchActionRoutes(
    config: AppConfig,
    dbProvider: ConnectionProvider,
    authRoutes: AuthRoutes
) {
  def this(config: AppConfig, db: Connection, authRoutes: AuthRoutes) =
    this(config, ConnectionProvider.fromConnection(db), authRoutes)

  val routes: Route = pathPrefix("api") {
    optionalHeaderValueByName("X-API-Key") { apiKey =>
      optionalHeaderValueByName("Authorization") { authorization =>
        optionalHeaderValueByName("X-Workflow-Engine-Token") { workflowToken =>
          pathPrefix("plans" / JavaUUID) { planId =>
            path("accept") {
              post {
                RequestGuards.boundedBody()(_ =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db)
                        .handlePlanDecision(apiKey, authorization, planId, accept = true)
                    )
                  )
                )
              }
            } ~ path("reject") {
              post {
                RequestGuards.boundedBody()(_ =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db)
                        .handlePlanDecision(apiKey, authorization, planId, accept = false)
                    )
                  )
                )
              }
            }
          } ~ pathPrefix("assignments" / JavaUUID) { assignmentId =>
            path("override") {
              post {
                RequestGuards.boundedBody() { body =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db).handleOverride(apiKey, authorization, assignmentId, body)
                    )
                  )
                }
              }
            } ~ path("freeze") {
              post {
                RequestGuards.boundedBody() { body =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db).handleFreeze(apiKey, authorization, assignmentId, body)
                    )
                  )
                }
              }
            } ~ path("unfreeze") {
              post {
                RequestGuards.boundedBody() { body =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db).handleUnfreeze(apiKey, authorization, assignmentId, body)
                    )
                  )
                }
              }
            }
          } ~ pathPrefix("approvals" / JavaUUID) { approvalId =>
            path("decide") {
              post {
                RequestGuards.boundedBody() { body =>
                  complete(
                    BlockingExecutionContext.withConnection(dbProvider)(db =>
                      new Actions(db)
                        .handleApprovalDecision(apiKey, authorization, approvalId, body)
                    )
                  )
                }
              }
            } ~ path("callback") {
              post {
                RequestGuards.boundedBody() { body =>
                  validateWorkflowCallbackToken(workflowToken) match {
                    case Left(errorResponse) => complete(errorResponse)
                    case Right(_) =>
                      complete(
                        BlockingExecutionContext.withConnection(dbProvider)(db =>
                          new Actions(db).handleApprovalCallbackAuthorized(approvalId, body)
                        )
                      )
                  }
                }
              }
            }
          } ~ path("audit") {
            parameter("reason_code".?) { reasonFilter =>
              get {
                complete(
                  BlockingExecutionContext.withConnection(dbProvider)(db =>
                    new Actions(db).handleAudit(apiKey, authorization, reasonFilter)
                  )
                )
              }
            }
          }
        }
      }
    }
  }

  private def validateWorkflowCallbackToken(
      workflowToken: Option[String]
  ): Either[HttpResponse, Unit] =
    if (!config.workflowEngine.enabled)
      Left(
        ErrorResponses.json(
          "WORKFLOW_ENGINE_DISABLED",
          "Workflow engine integration is disabled",
          403
        )
      )
    else
      config.workflowEngine.apiKey.filter(_.nonEmpty) match {
        case Some(expected)
            if workflowToken.exists(token =>
              MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8)
              )
            ) =>
          Right(())
        case _ =>
          Left(
            ErrorResponses.json(
              "WORKFLOW_CALLBACK_TOKEN_REQUIRED",
              "Workflow callback requires X-Workflow-Engine-Token",
              401
            )
          )
      }

  private final class Actions(db: Connection) {
    def handlePlanDecision(
        apiKey: Option[String],
        authorization: Option[String],
        planId: UUID,
        accept: Boolean
    ): HttpResponse =
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (
              !Policies
                .can(authenticated.principal.role, PolicyAction.Manage, DispatchResource.Plans)
            ) {
              val code = if accept then "FORBIDDEN_PLAN_ACCEPT" else "FORBIDDEN_PLAN_REJECT"
              ErrorResponses.json(code, "Role may not accept or reject dispatch plans", 403)
            } else
              mutatePlanDecision(
                UUID.fromString(authenticated.tenant.id),
                planId,
                accept,
                auditUserId(authenticated)
              )
        )

    private def mutatePlanDecision(
        tenantId: UUID,
        planId: UUID,
        accept: Boolean,
        auditUser: Option[UUID]
    ): HttpResponse = {
      val current = scalarString(
        "select status from dispatch_plans where tenant_id = ? and id = ?",
        tenantId,
        planId
      )
      current match {
        case None => ErrorResponses.json("PLAN_NOT_FOUND", "Dispatch plan was not found", 404)
        case Some(status) if !Set("ready", "partially_ready").contains(status) =>
          ErrorResponses.json("PLAN_STATUS_CONFLICT", s"Plan status $status cannot be changed", 409)
        case Some(_) =>
          val newPlanStatus = if accept then "accepted" else "rejected"
          val newAssignmentStatus = if accept then "accepted" else "rejected"
          val previousAssignments =
            auditUser.map(_ => assignmentStatesForPlan(tenantId, planId)).getOrElse(Vector.empty)
          val changed = executeUpdate(
            "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and dispatch_plan_id = ? and status = 'recommended'",
            newAssignmentStatus,
            tenantId,
            planId
          )
          executeUpdate(
            "update dispatch_plans set status = ?, updated_at = now() where tenant_id = ? and id = ?",
            newPlanStatus,
            tenantId,
            planId
          )
          auditUser.foreach { userId =>
            val event = if accept then "plan_decision_accepted" else "plan_decision_rejected"
            val auditRows = previousAssignments.map { previous =>
              val updated = previous.copy(
                status = newAssignmentStatus,
                lockVersion = previous.lockVersion + 1
              )
              (previous.assignmentId, previous.json(event), updated.json(event))
            }
            insertOverridesBatch(tenantId, userId, "other", event, auditRows)
          }
          jsonResponse(
            StatusCodes.OK.intValue,
            JsonValue.obj(
              "plan_id" -> JsonValue.JsString(planId.toString),
              "status" -> JsonValue.JsString(newPlanStatus),
              (if accept then "accepted_assignments" else "rejected_assignments") -> JsonValue
                .JsNumber(changed)
            )
          )
      }
    }

    private def auditUserId(authenticated: AuthenticatedTenant): Option[UUID] =
      Option.when(isJwtUser(authenticated))(UUID.fromString(authenticated.principal.userId))

    private def assignmentStatesForPlan(
        tenantId: UUID,
        planId: UUID
    ): Vector[AssignmentAuditState] = {
      val statement = db.prepareStatement(
        """select a.id, a.dispatch_plan_id, a.job_id, a.technician_id, a.status, a.scheduled_start, a.scheduled_end,
        |a.travel_minutes, a.cost_components::text, a.explanation::text, a.lock_version,
        |j.external_ref as job_ref, t.external_ref as tech_ref
        |from assignments a join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |left join technicians t on t.tenant_id = a.tenant_id and t.id = a.technician_id
        |where a.tenant_id = ? and a.dispatch_plan_id = ? and a.status = 'recommended'
        |order by a.id""".stripMargin
      )
      try {
        statement.setObject(1, tenantId)
        statement.setObject(2, planId)
        val rows = statement.executeQuery()
        Iterator
          .continually(rows)
          .takeWhile(_.next())
          .map(assignmentAuditStateFromRow)
          .toVector
      } finally statement.close()
    }

    def handleOverride(
        apiKey: Option[String],
        authorization: Option[String],
        assignmentId: UUID,
        body: String
    ): HttpResponse =
      withAuditedMutationUser(
        apiKey,
        authorization,
        DispatchResource.Overrides,
        PolicyAction.Manage
      ) { authenticated =>
        val parsed = for {
          techRef <- requiredField(body, "technician_external_ref")
          reason <- requiredField(body, "reason_code").flatMap(validateReason)
          note <- requiredField(body, "note")
          expected <- expectedVersion(body)
        } yield (techRef, reason, note, expected)
        parsed.fold(
          message => ErrorResponses.json("INVALID_OVERRIDE_REQUEST", message, 400),
          (techRef, reason, note, expected) =>
            mutateOverride(
              UUID.fromString(authenticated.tenant.id),
              UUID.fromString(authenticated.principal.userId),
              assignmentId,
              techRef,
              reason,
              note,
              expected
            )
        )
      }

    private def mutateOverride(
        tenantId: UUID,
        userId: UUID,
        assignmentId: UUID,
        techRef: String,
        reason: String,
        note: String,
        expectedVersion: Long
    ): HttpResponse =
      assignmentState(tenantId, assignmentId) match {
        case None => ErrorResponses.json("ASSIGNMENT_NOT_FOUND", "Assignment was not found", 404)
        case Some(previous) if previous.lockVersion != expectedVersion =>
          ErrorResponses.json(
            "STALE_ASSIGNMENT_VERSION",
            "Assignment was changed by another request",
            409
          )
        case Some(previous) =>
          technicianIdByRef(tenantId, techRef) match {
            case None =>
              ErrorResponses.json("TECHNICIAN_NOT_FOUND", "Technician was not found", 404)
            case Some(newTechId) =>
              executeUpdate(
                "update assignments set technician_id = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ? and lock_version = ?",
                newTechId,
                tenantId,
                assignmentId,
                expectedVersion
              ) match {
                case 0 =>
                  ErrorResponses.json(
                    "STALE_ASSIGNMENT_VERSION",
                    "Assignment was changed by another request",
                    409
                  )
                case _ =>
                  val updated = assignmentState(tenantId, assignmentId).get
                  insertOverride(
                    tenantId,
                    assignmentId,
                    userId,
                    reason,
                    note,
                    previous.json("assignment_override"),
                    updated.json("assignment_override")
                  )
                  mutationJson(
                    assignmentId,
                    updated,
                    previous.json("assignment_override"),
                    updated.json("assignment_override")
                  )
              }
          }
      }

    def handleFreeze(
        apiKey: Option[String],
        authorization: Option[String],
        assignmentId: UUID,
        body: String
    ): HttpResponse =
      withAuditedMutationUser(apiKey, authorization, DispatchResource.Jobs, PolicyAction.Manage) {
        authenticated =>
          val parsed = for {
            freeze <- booleanField(body, "freeze").toRight("freeze is required")
            reason <- requiredField(body, "reason_code").flatMap(validateReason)
            note <- requiredField(body, "note")
            expected <- expectedVersion(body)
          } yield (freeze, reason, note, expected)
          parsed.fold(
            message => ErrorResponses.json("INVALID_FREEZE_REQUEST", message, 400),
            (freeze, reason, note, expected) =>
              mutateFreeze(
                UUID.fromString(authenticated.tenant.id),
                UUID.fromString(authenticated.principal.userId),
                assignmentId,
                freeze,
                reason,
                note,
                expected
              )
          )
      }

    def handleUnfreeze(
        apiKey: Option[String],
        authorization: Option[String],
        assignmentId: UUID,
        body: String
    ): HttpResponse =
      withAuditedMutationUser(apiKey, authorization, DispatchResource.Jobs, PolicyAction.Manage) {
        authenticated =>
          val parsed = for {
            reason <- requiredField(body, "reason_code").flatMap(validateReason)
            note <- requiredField(body, "note")
            expected <- expectedVersion(body)
          } yield (reason, note, expected)
          parsed.fold(
            message => ErrorResponses.json("INVALID_UNFREEZE_REQUEST", message, 400),
            (reason, note, expected) =>
              mutateFreeze(
                UUID.fromString(authenticated.tenant.id),
                UUID.fromString(authenticated.principal.userId),
                assignmentId,
                freeze = false,
                reason,
                note,
                expected
              )
          )
      }

    private def mutateFreeze(
        tenantId: UUID,
        userId: UUID,
        assignmentId: UUID,
        freeze: Boolean,
        reason: String,
        note: String,
        expectedVersion: Long
    ): HttpResponse =
      assignmentState(tenantId, assignmentId) match {
        case None => ErrorResponses.json("ASSIGNMENT_NOT_FOUND", "Assignment was not found", 404)
        case Some(previous) if previous.lockVersion != expectedVersion =>
          ErrorResponses.json(
            "STALE_ASSIGNMENT_VERSION",
            "Assignment was changed by another request",
            409
          )
        case Some(previous) =>
          val nextStatus = if freeze then "accepted" else "recommended"
          val updateCount = executeUpdate(
            "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ? and lock_version = ?",
            nextStatus,
            tenantId,
            assignmentId,
            expectedVersion
          )
          if updateCount == 0 then
            ErrorResponses.json(
              "STALE_ASSIGNMENT_VERSION",
              "Assignment was changed by another request",
              409
            )
          else {
            if freeze then
              executeUpdate(
                "update jobs set frozen_assignment_id = ?, updated_at = now() where tenant_id = ? and id = ?",
                assignmentId,
                tenantId,
                previous.jobId
              )
            else
              executeUpdate(
                "update jobs set frozen_assignment_id = null, updated_at = now() where tenant_id = ? and id = ?",
                tenantId,
                previous.jobId
              )
            val updated = assignmentState(tenantId, assignmentId).get
            insertOverride(
              tenantId,
              assignmentId,
              userId,
              reason,
              note,
              previous.json("assignment_freeze"),
              updated.json("assignment_freeze")
            )
            jsonResponse(
              StatusCodes.OK.intValue,
              JsonValue.JsObject(
                updated.json("assignment_freeze").fields ++ Map(
                  "frozen" -> JsonValue.JsBoolean(freeze),
                  "previous_state" -> previous.json("assignment_freeze"),
                  "new_state" -> updated.json("assignment_freeze")
                )
              )
            )
          }
      }

    def handleApprovalCallbackAuthorized(
        approvalId: UUID,
        body: String
    ): HttpResponse = {
      val decision = SimpleJson.field(body, "decision").map(_.trim).getOrElse("")
      val note = SimpleJson.field(body, "note").map(_.trim).getOrElse("")
      if (!Set("approved", "rejected").contains(decision) || note.isEmpty)
        ErrorResponses.json(
          "INVALID_APPROVAL_DECISION",
          "decision approved/rejected and note are required",
          400
        )
      else
        approvalTenant(approvalId) match {
          case None => ErrorResponses.json("APPROVAL_NOT_FOUND", "Approval was not found", 404)
          case Some(tenantId) =>
            workflowAuditUser(tenantId) match {
              case None =>
                ErrorResponses.json(
                  "WORKFLOW_CALLBACK_AUDIT_USER_REQUIRED",
                  "Workflow callback requires an active supervisor or admin audit user",
                  409
                )
              case Some(userId) => decideApproval(tenantId, userId, approvalId, decision, note)
            }
        }
    }

    def handleApprovalDecision(
        apiKey: Option[String],
        authorization: Option[String],
        approvalId: UUID,
        body: String
    ): HttpResponse =
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (
              !Policies
                .can(authenticated.principal.role, PolicyAction.Approve, DispatchResource.Plans)
            )
              ErrorResponses
                .json("FORBIDDEN_APPROVAL_DECISION", "Role may not decide approvals", 403)
            else if (!isJwtUser(authenticated))
              ErrorResponses
                .json("USER_REQUIRED_FOR_AUDIT", "Approval decisions require a user JWT", 403)
            else {
              val decision = SimpleJson.field(body, "decision").map(_.trim).getOrElse("")
              val note = SimpleJson.field(body, "note").map(_.trim).getOrElse("")
              if (!Set("approved", "rejected").contains(decision) || note.isEmpty)
                ErrorResponses.json(
                  "INVALID_APPROVAL_DECISION",
                  "decision approved/rejected and note are required",
                  400
                )
              else
                decideApproval(
                  UUID.fromString(authenticated.tenant.id),
                  UUID.fromString(authenticated.principal.userId),
                  approvalId,
                  decision,
                  note
                )
            }
        )

    private def decideApproval(
        tenantId: UUID,
        userId: UUID,
        approvalId: UUID,
        decision: String,
        note: String
    ): HttpResponse =
      approvalAssignment(tenantId, approvalId) match {
        case None => ErrorResponses.json("APPROVAL_NOT_FOUND", "Approval was not found", 404)
        case Some((assignmentId, status)) if status != "pending" =>
          ErrorResponses.json(
            "APPROVAL_STATUS_CONFLICT",
            s"Approval status $status cannot be decided",
            409
          )
        case Some((assignmentId, _)) =>
          val previous = assignmentState(tenantId, assignmentId).get
          val assignmentStatus = if decision == "approved" then "accepted" else "approval_rejected"
          executeUpdate(
            "update approvals set status = ?, response_payload = ?::jsonb, decided_at = now(), updated_at = now() where tenant_id = ? and id = ?",
            decision,
            JsonValue
              .obj("decision" -> JsonValue.JsString(decision), "note" -> JsonValue.JsString(note))
              .render,
            tenantId,
            approvalId
          )
          executeUpdate(
            "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ?",
            assignmentStatus,
            tenantId,
            assignmentId
          )
          val updated = assignmentState(tenantId, assignmentId).get
          val newState = JsonValue.JsObject(
            updated.json("approval_decided").fields + ("approval_id" -> JsonValue.JsString(
              approvalId.toString
            ))
          )
          insertOverride(
            tenantId,
            assignmentId,
            userId,
            if decision == "approved" then "overtime_approved" else "other",
            note,
            previous.json("approval_decided"),
            newState
          )
          jsonResponse(
            StatusCodes.OK.intValue,
            JsonValue.obj(
              "approval_id" -> JsonValue.JsString(approvalId.toString),
              "assignment_id" -> JsonValue.JsString(assignmentId.toString),
              "status" -> JsonValue.JsString(decision),
              "audit_event" -> JsonValue.JsString("approval_decided")
            )
          )
      }

    def handleAudit(
        apiKey: Option[String],
        authorization: Option[String],
        reasonFilter: Option[String]
    ): HttpResponse =
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (
              !Policies
                .can(authenticated.principal.role, PolicyAction.Read, DispatchResource.AuditLogs)
            )
              ErrorResponses.json("FORBIDDEN_AUDIT_READ", "Role may not read audit logs", 403)
            else auditTimeline(UUID.fromString(authenticated.tenant.id), reasonFilter)
        )

    private def auditTimeline(tenantId: UUID, reasonFilter: Option[String]): HttpResponse = {
      val trimmedReason = reasonFilter.map(_.trim).filter(_.nonEmpty)
      val statement = db.prepareStatement(
        """select o.id, o.assignment_id, o.reason_code, o.note, o.previous_state::text, o.new_state::text, o.created_at,
        |a.dispatch_plan_id from overrides o join assignments a on a.tenant_id = o.tenant_id and a.id = o.assignment_id
        |where o.tenant_id = ?""".stripMargin +
          trimmedReason.map(_ => " and o.reason_code = ?").getOrElse("") +
          " order by o.created_at desc, o.id"
      )
      try {
        statement.setObject(1, tenantId)
        trimmedReason.foreach(statement.setString(2, _))
        val rows = statement.executeQuery()
        val items = Iterator
          .continually(rows)
          .takeWhile(_.next())
          .map { row =>
            JsonValue.obj(
              "audit_id" -> JsonValue.JsString(row.getObject("id", classOf[UUID]).toString),
              "assignment_id" -> JsonValue.JsString(
                row.getObject("assignment_id", classOf[UUID]).toString
              ),
              "plan_id" -> JsonValue.JsString(
                row.getObject("dispatch_plan_id", classOf[UUID]).toString
              ),
              "reason_code" -> JsonValue.JsString(row.getString("reason_code")),
              "note" -> JsonValue.JsString(row.getString("note")),
              "previous_state" -> JsonValue.JsString(row.getString("previous_state")),
              "new_state" -> JsonValue.JsString(row.getString("new_state")),
              "created_at" -> JsonValue.JsString(row.getTimestamp("created_at").toInstant.toString)
            )
          }
          .toVector
        jsonResponse(StatusCodes.OK.intValue, JsonValue.obj("audit" -> JsonValue.arr(items*)))
      } finally statement.close()
    }

    private def withAuditedMutationUser(
        apiKey: Option[String],
        authorization: Option[String],
        resource: DispatchResource,
        action: PolicyAction
    )(f: AuthenticatedTenant => HttpResponse): HttpResponse =
      authRoutes
        .resolve(db, apiKey, authorization)
        .fold(
          identity,
          authenticated =>
            if (!Policies.can(authenticated.principal.role, action, resource))
              ErrorResponses
                .json("FORBIDDEN_ASSIGNMENT_MUTATION", "Role may not mutate assignments", 403)
            else if (!isJwtUser(authenticated))
              ErrorResponses
                .json("USER_REQUIRED_FOR_AUDIT", "Assignment mutations require a user JWT", 403)
            else f(authenticated)
        )

    private def isJwtUser(authenticated: AuthenticatedTenant): Boolean =
      Try(
        UUID.fromString(authenticated.principal.userId)
      ).isSuccess && authenticated.principal.role != TenantRole.System

    private def requiredField(body: String, key: String): Either[String, String] =
      SimpleJson.field(body, key).map(_.trim).filter(_.nonEmpty).toRight(s"$key is required")

    private def expectedVersion(body: String): Either[String, Long] =
      SimpleJson
        .longField(body, "expected_version")
        .filter(_ >= 0)
        .toRight("expected_version is required")

    private def validateReason(value: String): Either[String, String] =
      Either.cond(
        Set(
          "customer_request",
          "technician_preference",
          "local_knowledge",
          "solver_error",
          "overtime_approved",
          "other"
        ).contains(value),
        value,
        "reason_code is invalid"
      )

    private def booleanField(body: String, key: String): Option[Boolean] = {
      val pattern = ("\"" + java.util.regex.Pattern.quote(key) + """"\s*:\s*(true|false)""").r
      pattern.findFirstMatchIn(body).map(_.group(1).toBoolean)
    }

    private def assignmentState(
        tenantId: UUID,
        assignmentId: UUID
    ): Option[AssignmentAuditState] = {
      val statement = db.prepareStatement(
        """select a.id, a.dispatch_plan_id, a.job_id, a.technician_id, a.status, a.scheduled_start, a.scheduled_end,
        |a.travel_minutes, a.cost_components::text, a.explanation::text, a.lock_version,
        |j.external_ref as job_ref, t.external_ref as tech_ref
        |from assignments a join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |left join technicians t on t.tenant_id = a.tenant_id and t.id = a.technician_id
        |where a.tenant_id = ? and a.id = ?""".stripMargin
      )
      try {
        statement.setObject(1, tenantId)
        statement.setObject(2, assignmentId)
        val row = statement.executeQuery()
        Option.when(row.next())(assignmentAuditStateFromRow(row))
      } finally statement.close()
    }

    private def assignmentAuditStateFromRow(row: java.sql.ResultSet): AssignmentAuditState =
      AssignmentAuditState(
        assignmentId = row.getObject("id", classOf[UUID]),
        planId = row.getObject("dispatch_plan_id", classOf[UUID]),
        jobId = row.getObject("job_id", classOf[UUID]),
        technicianId = Option(row.getObject("technician_id", classOf[UUID])),
        jobExternalRef = row.getString("job_ref"),
        technicianExternalRef = Option(row.getString("tech_ref")),
        status = row.getString("status"),
        scheduledStart = Option(row.getTimestamp("scheduled_start")).map(_.toInstant),
        scheduledEnd = Option(row.getTimestamp("scheduled_end")).map(_.toInstant),
        travelMinutes =
          Option(row.getObject("travel_minutes")).map(_.asInstanceOf[Integer].intValue),
        costComponents = row.getString("cost_components"),
        explanation = row.getString("explanation"),
        lockVersion = row.getLong("lock_version")
      )

    private def technicianIdByRef(tenantId: UUID, ref: String): Option[UUID] = {
      val statement = db.prepareStatement(
        "select id from technicians where tenant_id = ? and external_ref = ? and status = 'active'"
      )
      try {
        statement.setObject(1, tenantId)
        statement.setString(2, ref)
        val rows = statement.executeQuery()
        Option.when(rows.next())(rows.getObject("id", classOf[UUID]))
      } finally statement.close()
    }

    private def approvalAssignment(tenantId: UUID, approvalId: UUID): Option[(UUID, String)] = {
      val statement = db.prepareStatement(
        "select assignment_id, status from approvals where tenant_id = ? and id = ?"
      )
      try {
        statement.setObject(1, tenantId)
        statement.setObject(2, approvalId)
        val rows = statement.executeQuery()
        Option.when(rows.next())(
          rows.getObject("assignment_id", classOf[UUID]) -> rows.getString("status")
        )
      } finally statement.close()
    }

    private def approvalTenant(approvalId: UUID): Option[UUID] = {
      val statement = db.prepareStatement("select tenant_id from approvals where id = ?")
      try {
        statement.setObject(1, approvalId)
        val rows = statement.executeQuery()
        Option.when(rows.next())(rows.getObject("tenant_id", classOf[UUID]))
      } finally statement.close()
    }

    private def workflowAuditUser(tenantId: UUID): Option[UUID] = {
      val statement = db.prepareStatement(
        """select id from users where tenant_id = ? and is_active = true and role in ('supervisor', 'admin')
        |order by case role when 'supervisor' then 0 else 1 end, created_at, id limit 1""".stripMargin
      )
      try {
        statement.setObject(1, tenantId)
        val rows = statement.executeQuery()
        Option.when(rows.next())(rows.getObject("id", classOf[UUID]))
      } finally statement.close()
    }

    private def insertOverridesBatch(
        tenantId: UUID,
        userId: UUID,
        reason: String,
        note: String,
        rows: Vector[(UUID, JsonValue.JsObject, JsonValue.JsObject)]
    ): Unit = {
      if (rows.isEmpty) return
      val statement = db.prepareStatement(
        "insert into overrides (id, tenant_id, assignment_id, user_id, reason_code, note, previous_state, new_state) values (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)"
      )
      try {
        rows.foreach { case (assignmentId, previous, next) =>
          bind(
            statement,
            Seq(
              UUID.randomUUID(),
              tenantId,
              assignmentId,
              userId,
              reason,
              note,
              previous.render,
              next.render
            )
          )
          statement.addBatch()
        }
        val _ = statement.executeBatch()
      } finally statement.close()
    }

    private def insertOverride(
        tenantId: UUID,
        assignmentId: UUID,
        userId: UUID,
        reason: String,
        note: String,
        previous: JsonValue.JsObject,
        next: JsonValue.JsObject
    ): Unit = {
      val _ = executeUpdate(
        "insert into overrides (id, tenant_id, assignment_id, user_id, reason_code, note, previous_state, new_state) values (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)",
        UUID.randomUUID(),
        tenantId,
        assignmentId,
        userId,
        reason,
        note,
        previous.render,
        next.render
      )
    }

    private def mutationJson(
        assignmentId: UUID,
        updated: AssignmentAuditState,
        previous: JsonValue.JsObject,
        next: JsonValue.JsObject
    ): HttpResponse =
      jsonResponse(
        StatusCodes.OK.intValue,
        JsonValue.JsObject(
          updated.json("assignment_override").fields ++ Map(
            "assignment_id" -> JsonValue.JsString(assignmentId.toString),
            "previous_state" -> previous,
            "new_state" -> next
          )
        )
      )

    private def scalarString(sql: String, first: Any, second: Any): Option[String] = {
      val statement = db.prepareStatement(sql)
      try {
        bind(statement, Seq(first, second))
        val rows = statement.executeQuery()
        Option.when(rows.next())(rows.getString(1))
      } finally statement.close()
    }

    private def executeUpdate(sql: String, params: Any*): Int = {
      val statement = db.prepareStatement(sql)
      try {
        bind(statement, params)
        statement.executeUpdate()
      } finally statement.close()
    }

    private def bind(statement: PreparedStatement, params: Seq[Any]): Unit =
      params.zipWithIndex.foreach { case (value, index) =>
        value match {
          case instant: Instant => statement.setTimestamp(index + 1, Timestamp.from(instant))
          case other            => statement.setObject(index + 1, other)
        }
      }

    private def jsonResponse(status: Int, value: JsonValue): HttpResponse =
      HttpResponse(
        status = status,
        entity = HttpEntity(ContentTypes.`application/json`, SnapshotCodec.render(value))
      )
  }
}

final case class AssignmentAuditState(
    assignmentId: UUID,
    planId: UUID,
    jobId: UUID,
    technicianId: Option[UUID],
    jobExternalRef: String,
    technicianExternalRef: Option[String],
    status: String,
    scheduledStart: Option[Instant],
    scheduledEnd: Option[Instant],
    travelMinutes: Option[Int],
    costComponents: String,
    explanation: String,
    lockVersion: Long
) {
  def json(event: String): JsonValue.JsObject = JsonValue.obj(
    "audit_event" -> JsonValue.JsString(event),
    "assignment_id" -> JsonValue.JsString(assignmentId.toString),
    "plan_id" -> JsonValue.JsString(planId.toString),
    "job_id" -> JsonValue.JsString(jobId.toString),
    "job_external_ref" -> JsonValue.JsString(jobExternalRef),
    "technician_id" -> technicianId
      .map(id => JsonValue.JsString(id.toString))
      .getOrElse(JsonValue.JsNull),
    "technician_external_ref" -> technicianExternalRef
      .map(JsonValue.JsString.apply)
      .getOrElse(JsonValue.JsNull),
    "status" -> JsonValue.JsString(status),
    "scheduled_start" -> scheduledStart
      .map(i => JsonValue.JsString(i.toString))
      .getOrElse(JsonValue.JsNull),
    "scheduled_end" -> scheduledEnd
      .map(i => JsonValue.JsString(i.toString))
      .getOrElse(JsonValue.JsNull),
    "travel_minutes" -> travelMinutes.map(m => JsonValue.JsNumber(m)).getOrElse(JsonValue.JsNull),
    "cost_components" -> JsonValue.JsString(costComponents),
    "explanation" -> JsonValue.JsString(explanation),
    "lock_version" -> JsonValue.JsNumber(lockVersion)
  )
}

object DispatchActionRoutes {
  def apply(config: AppConfig, db: Connection, authRoutes: AuthRoutes): DispatchActionRoutes =
    new DispatchActionRoutes(config, ConnectionProvider.fromConnection(db), authRoutes)

  def apply(
      config: AppConfig,
      dbProvider: ConnectionProvider,
      authRoutes: AuthRoutes
  ): DispatchActionRoutes =
    new DispatchActionRoutes(config, dbProvider, authRoutes)
}
