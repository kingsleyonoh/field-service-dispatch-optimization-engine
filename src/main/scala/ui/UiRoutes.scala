package ui

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes, Uri}
import akka.http.scaladsl.model.headers.{HttpCookiePair, Location}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import api.RequestGuards
import app.{AppConfig, BlockingExecutionContext}
import auth.{AuthenticatedTenant, AuthRoutes, Policies, PolicyAction, DispatchResource, SimpleJson}
import constraints.PlanningWindow
import db.ConnectionProvider
import imports.CsvImportService
import json.JsonValue
import plans.{PlanRepository, PlanService}
import replay.ReplayService

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Try

class UiRoutes(config: AppConfig, dbProvider: ConnectionProvider) {
  def this(config: AppConfig, db: Connection) = this(config, ConnectionProvider.fromConnection(db))

  private val authRoutes = AuthRoutes(config, dbProvider)

  def routes: Route = UiRoutes.staticRoutes ~ pageRoutes ~ mutationRoutes

  private val pageRoutes: Route =
    optionalCookie("dispatch_session") { session =>
      pathEndOrSingleSlash {
        get {
          parameter("notice".?) { notice =>
            withUiPage(session, "Dispatch Board")((ui, user) => ui.board(user, notice))
          }
        }
      } ~
        path("jobs") {
          get {
            parameter("notice".?) { notice =>
              withUiPage(session, "Jobs")((ui, user) => ui.jobsPage(user, notice))
            }
          }
        } ~
        path("technicians") {
          get {
            parameter("notice".?) { notice =>
              withUiPage(session, "Technicians")((ui, user) => ui.techniciansPage(user, notice))
            }
          }
        } ~
        path("plans" / Segment) { segment =>
          get {
            parameter("notice".?) { notice =>
              val loginTitle = s"Plan Detail $segment"
              session match {
                case None => complete(html(UiRoutes.loginRequiredPage(loginTitle)))
                case Some(cookie) =>
                  onSuccess(
                    BlockingExecutionContext.withConnection(dbProvider) { db =>
                      authRoutes.resolve(db, None, Some(s"Bearer ${cookie.value}")) match {
                        case Right(user) =>
                          Try(UUID.fromString(segment)).toOption.map { id =>
                            html(new UiSession(db).planPage(user, id, notice))
                          }
                        case Left(_) =>
                          Some(html(UiRoutes.loginRequiredPage(loginTitle)))
                      }
                    }
                  ) {
                    case Some(response) => complete(response)
                    case None           => reject
                  }
              }
            }
          }
        } ~
        path("audit") {
          get {
            parameters("notice".?, "reason_code".?) { (notice, reasonFilter) =>
              withUiPage(session, "Audit Log")((ui, user) =>
                ui.auditPage(user, notice, reasonFilter)
              )
            }
          }
        } ~
        path("approvals") {
          get {
            parameter("notice".?) { notice =>
              withUiPage(session, "Approval Queue")((ui, user) => ui.approvalsPage(user, notice))
            }
          }
        } ~
        path("settings") {
          get {
            parameter("notice".?) { notice =>
              withUiPage(session, "Settings")((ui, user) => ui.settingsPage(user, notice))
            }
          }
        } ~
        path("replay") {
          get {
            parameter("notice".?) { notice =>
              withUiPage(session, "Replay Benchmarks")((ui, user) => ui.replayPage(user, notice))
            }
          }
        }
    }

  private val mutationRoutes: Route =
    pathPrefix("ui") {
      optionalCookie("dispatch_session") { session =>
        path("imports" / Segment) { kind =>
          post {
            RequestGuards.boundedBody(
              config.imports.maxBodyBytes.toLong,
              code = "IMPORT_BODY_TOO_LARGE",
              subject = "CSV import"
            ) { body =>
              withUiSession(session)((ui, user) => ui.handleUiImport(user, kind, body))
            }
          }
        } ~
          path("plans" / "solve") {
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleSolve(user, body))
              }
            }
          } ~
          path("plans" / JavaUUID / "accept") { id =>
            post {
              withUiSession(session)((ui, user) => ui.handlePlanDecision(user, id, accept = true))
            }
          } ~
          path("plans" / JavaUUID / "reject") { id =>
            post {
              withUiSession(session)((ui, user) => ui.handlePlanDecision(user, id, accept = false))
            }
          } ~
          path("jobs" / JavaUUID) { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleJobEdit(user, id, body))
              }
            }
          } ~
          path("technicians" / JavaUUID) { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleTechnicianEdit(user, id, body))
              }
            }
          } ~
          path("replays") {
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleReplay(user, body))
              }
            }
          } ~
          path("settings" / "objective") {
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleSettings(user, body))
              }
            }
          } ~
          path("assignments" / JavaUUID / "override") { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleAssignmentOverride(user, id, body))
              }
            }
          } ~
          path("assignments" / JavaUUID / "freeze") { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleAssignmentFreeze(user, id, body))
              }
            }
          } ~
          path("assignments" / JavaUUID / "approval") { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleApprovalRequest(user, id, body))
              }
            }
          } ~
          path("approvals" / JavaUUID / "decide") { id =>
            post {
              RequestGuards.boundedBody() { body =>
                withUiSession(session)((ui, user) => ui.handleApprovalDecision(user, id, body))
              }
            }
          }
      }
    }

  private def withUiPage(
      session: Option[HttpCookiePair],
      loginTitle: String
  )(render: (UiSession, AuthenticatedTenant) => String): Route =
    session match {
      case None => complete(html(UiRoutes.loginRequiredPage(loginTitle)))
      case Some(cookie) =>
        complete(
          BlockingExecutionContext.withConnection(dbProvider) { db =>
            authRoutes.resolve(db, None, Some(s"Bearer ${cookie.value}")) match {
              case Right(user) => html(render(new UiSession(db), user))
              case Left(_)     => html(UiRoutes.loginRequiredPage(loginTitle))
            }
          }
        )
    }

  private def withUiSession(
      session: Option[HttpCookiePair]
  )(action: (UiSession, AuthenticatedTenant) => HttpResponse): Route =
    session match {
      case None => reject
      case Some(cookie) =>
        onSuccess(
          BlockingExecutionContext.withConnection(dbProvider) { db =>
            authRoutes
              .resolve(db, None, Some(s"Bearer ${cookie.value}"))
              .toOption
              .map(user => action(new UiSession(db), user))
          }
        ) {
          case Some(response) => complete(response)
          case None           => reject
        }
    }

  private def html(body: String): HttpResponse = HttpResponse(
    status = StatusCodes.OK,
    entity = HttpEntity(ContentTypes.`text/html(UTF-8)`, body)
  )

  private final class UiSession(db: Connection) {
    def handleUiImport(
        user: AuthenticatedTenant,
        kind: String,
        body: String
    ): HttpResponse = {
      if (!Set("technicians", "skills", "technician_skills", "jobs", "travel_matrix")(kind))
        return html(jobsPage(user, Some(s"Unsupported import kind $kind")))
      val targetResource =
        if Set("technicians", "skills", "technician_skills")(kind) then DispatchResource.Technicians
        else DispatchResource.Jobs
      if (!Policies.can(user.principal.role, PolicyAction.Manage, targetResource))
        return html(
          if targetResource == DispatchResource.Technicians then
            techniciansPage(user, Some("Role may not import technicians or skills"))
          else jobsPage(user, Some("Role may not import jobs or travel matrix"))
        )
      val csv = SimpleJson.field(body, "csv").getOrElse("")
      val rowCountExceeded =
        csv.linesIterator.filter(_.trim.nonEmpty).drop(1).take(config.imports.maxRows + 1).size >
          config.imports.maxRows
      if (rowCountExceeded)
        return html(
          if targetResource == DispatchResource.Technicians then
            techniciansPage(
              user,
              Some(s"CSV import exceeds maximum import rows ${config.imports.maxRows}")
            )
          else
            jobsPage(
              user,
              Some(s"CSV import exceeds maximum import rows ${config.imports.maxRows}")
            )
        )
      val result = CsvImportService.importCsv(db, user, kind, s"ui-$kind.csv", csv)
      val target =
        if Set("technicians", "skills", "technician_skills")(kind) then "/technicians" else "/jobs"
      redirect(
        s"$target?notice=${url(s"Imported $kind: ${result.successCount} ok, ${result.errorCount} errors")}"
      )
    }

    def handleSolve(user: AuthenticatedTenant, body: String): HttpResponse =
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Plans))
        html(board(user, Some("Role may not run dispatch plans")))
      else
        parseWindow(body).fold(
          message => html(board(user, Some(message))),
          window =>
            PlanService
              .solve(
                db,
                user,
                window,
                config.solver.timeoutSeconds,
                config.redisUrl,
                config.solver.maxJobs
              )
              .fold(
                message => html(board(user, Some(message))),
                solved => redirect(s"/plans/${solved.summary.planId}")
              )
        )

    def handlePlanDecision(
        user: AuthenticatedTenant,
        planId: UUID,
        accept: Boolean
    ): HttpResponse = {
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Plans))
        return html(planPage(user, planId, Some("Role may not accept or reject dispatch plans")))
      val tenantId = UUID.fromString(user.tenant.id)
      val status = if accept then "accepted" else "rejected"
      val assignments = assignmentStates(tenantId, planId)
      execute(
        "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and dispatch_plan_id = ? and status = 'recommended'",
        status,
        tenantId,
        planId
      )
      execute(
        "update dispatch_plans set status = ?, updated_at = now() where tenant_id = ? and id = ?",
        status,
        tenantId,
        planId
      )
      val auditNote = if accept then "plan_decision_accepted" else "plan_decision_rejected"
      val auditRows = assignments.map { previous =>
        val updated = previous.copy(status = status, lockVersion = previous.lockVersion + 1)
        (previous.id, previous.json(status), updated.json(status))
      }
      insertAuditBatch(tenantId, UUID.fromString(user.principal.userId), auditNote, auditRows)
      redirect(s"/plans/$planId?notice=${url(s"Plan $status")}")
    }

    def handleJobEdit(user: AuthenticatedTenant, id: UUID, body: String): HttpResponse = {
      val tenantId = UUID.fromString(user.tenant.id)
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Jobs))
        return html(jobsPage(user, Some("Role may not edit jobs")))
      execute(
        "update jobs set status = coalesce(?, status), duration_minutes = coalesce(?, duration_minutes), deferred_reason = coalesce(?, deferred_reason), updated_at = now() where tenant_id = ? and id = ?",
        SimpleJson.field(body, "status").orNull,
        SimpleJson.longField(body, "duration_minutes").map(_.toInt).map(Int.box).orNull,
        SimpleJson.field(body, "deferred_reason").orNull,
        tenantId,
        id
      )
      redirect("/jobs?notice=Job%20updated")
    }

    def handleTechnicianEdit(
        user: AuthenticatedTenant,
        id: UUID,
        body: String
    ): HttpResponse = {
      val tenantId = UUID.fromString(user.tenant.id)
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Technicians))
        return html(techniciansPage(user, Some("Role may not edit technicians")))
      execute(
        "update technicians set status = coalesce(?, status), max_daily_minutes = coalesce(?, max_daily_minutes), updated_at = now() where tenant_id = ? and id = ?",
        SimpleJson.field(body, "status").orNull,
        SimpleJson.longField(body, "max_daily_minutes").map(_.toInt).map(Int.box).orNull,
        tenantId,
        id
      )
      redirect("/technicians?notice=Technician%20updated")
    }

    def handleReplay(user: AuthenticatedTenant, body: String): HttpResponse =
      if (
        !Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.ObjectiveSettings)
      )
        html(replayPage(user, Some("Role may not run replay benchmarks")))
      else
        parseWindow(body)
          .flatMap(window =>
            ReplayService.validateWindow(window, config.solver.replayMaxDays).map(_ => window)
          )
          .fold(
            message => html(replayPage(user, Some(message))),
            window => {
              val bundle = PlanRepository.loadInput(db, user, window)
              if (bundle.input.jobs.size > config.solver.maxJobs)
                html(
                  replayPage(
                    user,
                    Some(
                      s"Ready jobs (${bundle.input.jobs.size}) exceed maximum solver jobs (${config.solver.maxJobs})"
                    )
                  )
                )
              else {
                val report = ReplayService.compare(bundle.input, config.solver.timeoutSeconds)
                val replayId = UUID.randomUUID()
                execute(
                  "insert into replay_runs (id, tenant_id, status, window_start, window_end, policy, input_snapshot, metrics) values (?, ?, 'completed', ?, ?, 'optimizer', ?::jsonb, ?::jsonb)",
                  replayId,
                  UUID.fromString(user.tenant.id),
                  Timestamp.from(window.start),
                  Timestamp.from(window.end),
                  report.json.render,
                  report.metrics.render
                )
                redirect(s"/replay?notice=${url(s"Replay $replayId completed")}")
              }
            }
          )

    def handleSettings(user: AuthenticatedTenant, body: String): HttpResponse = {
      if (
        !Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.ObjectiveSettings)
      )
        return html(settingsPage(user, Some("Role may not edit objective settings")))
      val tenantId = UUID.fromString(user.tenant.id)
      val weights = JsonValue
        .obj(
          "travel_minutes" -> JsonValue.JsString(
            SimpleJson.field(body, "travel_minutes").getOrElse("1.0")
          ),
          "overtime_minutes" -> JsonValue.JsString(
            SimpleJson.field(body, "overtime_minutes").getOrElse("1.0")
          ),
          "sla_lateness" -> JsonValue.JsString(
            SimpleJson.field(body, "sla_lateness").getOrElse("1.0")
          )
        )
        .render
      execute(
        "insert into objective_settings (id, tenant_id, weights) values (?, ?, ?::jsonb) on conflict (tenant_id) do update set weights = excluded.weights, updated_at = now()",
        UUID.randomUUID(),
        tenantId,
        weights
      )
      redirect("/settings?notice=Objective%20weights%20updated")
    }

    def handleAssignmentOverride(
        user: AuthenticatedTenant,
        id: UUID,
        body: String
    ): HttpResponse = {
      val tenantId = UUID.fromString(user.tenant.id)
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Overrides))
        return redirect("/?notice=Role%20may%20not%20override%20assignments")
      assignmentState(tenantId, id) match {
        case None => redirect("/?notice=Assignment%20not%20found")
        case Some(previous) =>
          val expected =
            SimpleJson.longField(body, "expected_version").getOrElse(previous.lockVersion)
          if (expected != previous.lockVersion)
            redirect(s"/plans/${previous.planId}?notice=Assignment%20version%20changed")
          else {
            val technicianRef =
              SimpleJson.field(body, "technician_external_ref").map(_.trim).getOrElse("")
            technicianIdByRef(tenantId, technicianRef) match {
              case None => redirect(s"/plans/${previous.planId}?notice=Technician%20not%20found")
              case Some(technicianId) =>
                execute(
                  "update assignments set technician_id = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ? and lock_version = ?",
                  technicianId,
                  tenantId,
                  id,
                  previous.lockVersion
                )
                val updated = assignmentState(tenantId, id).get
                insertAudit(
                  tenantId,
                  id,
                  UUID.fromString(user.principal.userId),
                  SimpleJson
                    .field(body, "note")
                    .filter(_.nonEmpty)
                    .getOrElse("Assignment override saved"),
                  previous.json("assignment_override"),
                  updated.json("assignment_override"),
                  SimpleJson.field(body, "reason_code").getOrElse("local_knowledge")
                )
                redirect(s"/plans/${previous.planId}?notice=Assignment%20override%20saved")
            }
          }
      }
    }

    def handleAssignmentFreeze(
        user: AuthenticatedTenant,
        id: UUID,
        body: String
    ): HttpResponse = {
      val tenantId = UUID.fromString(user.tenant.id)
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Jobs))
        return redirect("/?notice=Role%20may%20not%20freeze%20assignments")
      assignmentState(tenantId, id) match {
        case None => redirect("/?notice=Assignment%20not%20found")
        case Some(previous) =>
          val freeze = SimpleJson.field(body, "freeze").exists(_ == "true")
          val expected =
            SimpleJson.longField(body, "expected_version").getOrElse(previous.lockVersion)
          if (expected != previous.lockVersion)
            redirect(s"/plans/${previous.planId}?notice=Assignment%20version%20changed")
          else {
            val nextStatus = if freeze then "accepted" else "recommended"
            execute(
              "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ? and lock_version = ?",
              nextStatus,
              tenantId,
              id,
              previous.lockVersion
            )
            if freeze then
              execute(
                "update jobs set frozen_assignment_id = ?, updated_at = now() where tenant_id = ? and id = ?",
                id,
                tenantId,
                previous.jobId
              )
            else
              execute(
                "update jobs set frozen_assignment_id = null, updated_at = now() where tenant_id = ? and id = ?",
                tenantId,
                previous.jobId
              )
            val updated = assignmentState(tenantId, id).get
            insertAudit(
              tenantId,
              id,
              UUID.fromString(user.principal.userId),
              SimpleJson
                .field(body, "note")
                .filter(_.nonEmpty)
                .getOrElse(if freeze then "Assignment frozen" else "Assignment unfrozen"),
              previous.json("assignment_freeze"),
              updated.json("assignment_freeze"),
              SimpleJson.field(body, "reason_code").getOrElse("local_knowledge")
            )
            redirect(s"/plans/${previous.planId}?notice=${url(
                if freeze then "Assignment frozen" else "Assignment unfrozen"
              )}")
          }
      }
    }

    def handleApprovalRequest(
        user: AuthenticatedTenant,
        id: UUID,
        body: String
    ): HttpResponse = {
      if (!Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Overrides))
        return redirect("/?notice=Role%20may%20not%20request%20assignment%20approvals")
      val tenantId = UUID.fromString(user.tenant.id)
      assignmentState(tenantId, id) match {
        case None => redirect("/?notice=Assignment%20not%20found")
        case Some(previous) =>
          val approvalId = UUID.randomUUID()
          val note =
            SimpleJson.field(body, "note").filter(_.nonEmpty).getOrElse("Manual approval requested")
          execute(
            "insert into approvals (id, tenant_id, assignment_id, status, reason, request_payload) values (?, ?, ?, 'pending', 'manual_override', ?::jsonb)",
            approvalId,
            tenantId,
            id,
            JsonValue
              .obj("note" -> JsonValue.JsString(note), "source" -> JsonValue.JsString("ui"))
              .render
          )
          execute(
            "update assignments set status = 'approval_pending', lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ?",
            tenantId,
            id
          )
          val updated = assignmentState(tenantId, id).get
          insertAudit(
            tenantId,
            id,
            UUID.fromString(user.principal.userId),
            note,
            previous.json("approval_requested"),
            JsonValue.JsObject(
              updated.json("approval_requested").fields + ("approval_id" -> JsonValue.JsString(
                approvalId.toString
              ))
            )
          )
          redirect(s"/plans/${previous.planId}?notice=Approval%20requested")
      }
    }

    def handleApprovalDecision(
        user: AuthenticatedTenant,
        id: UUID,
        body: String
    ): HttpResponse = {
      val decision = SimpleJson.field(body, "decision").getOrElse("approved")
      val note =
        SimpleJson.field(body, "note").filter(_.nonEmpty).getOrElse("Local approval decision")
      val tenantId = UUID.fromString(user.tenant.id)
      if (!Policies.can(user.principal.role, PolicyAction.Approve, DispatchResource.Plans))
        return html(approvalsPage(user, Some("Role may not decide approvals")))
      approvalAssignment(tenantId, id) match {
        case None => redirect("/approvals?notice=Approval%20not%20found")
        case Some((assignmentId, status)) if status != "pending" =>
          redirect(s"/approvals?notice=${url(s"Approval $status cannot be decided")}")
        case Some((assignmentId, _)) =>
          val previous = assignmentState(tenantId, assignmentId).get
          val assignmentStatus = if decision == "approved" then "accepted" else "approval_rejected"
          execute(
            "update approvals set status = ?, response_payload = ?::jsonb, decided_at = now(), updated_at = now() where tenant_id = ? and id = ?",
            decision,
            JsonValue
              .obj("decision" -> JsonValue.JsString(decision), "note" -> JsonValue.JsString(note))
              .render,
            tenantId,
            id
          )
          execute(
            "update assignments set status = ?, lock_version = lock_version + 1, updated_at = now() where tenant_id = ? and id = ?",
            assignmentStatus,
            tenantId,
            assignmentId
          )
          val updated = assignmentState(tenantId, assignmentId).get
          insertAudit(
            tenantId,
            assignmentId,
            UUID.fromString(user.principal.userId),
            note,
            previous.json("approval_decided"),
            JsonValue.JsObject(
              updated.json("approval_decided").fields + ("approval_id" -> JsonValue.JsString(
                id.toString
              ))
            )
          )
          redirect(s"/approvals?notice=${url(s"Approval $decision")}")
      }
    }

    private def parseWindow(body: String): Either[String, PlanningWindow] =
      for {
        startRaw <- SimpleJson
          .field(body, "planning_window_start")
          .toRight("planning_window_start required")
        endRaw <- SimpleJson
          .field(body, "planning_window_end")
          .toRight("planning_window_end required")
        start <- scala.util
          .Try(Instant.parse(startRaw))
          .toEither
          .left
          .map(_ => "planning_window_start invalid")
        end <- scala.util
          .Try(Instant.parse(endRaw))
          .toEither
          .left
          .map(_ => "planning_window_end invalid")
      } yield PlanningWindow(start, end)

    def board(user: AuthenticatedTenant, error: Option[String] = None): String =
      layout(user, "Dispatch Board", error) {
        val solveControl =
          if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Plans) then
            """<form method="post" action="/ui/plans/solve" class="actions"><label>Start <input name="planning_window_start" value="2026-06-05T08:00:00Z" required></label><label>End <input name="planning_window_end" value="2026-06-05T18:00:00Z" required></label><button accesskey="1">Run solve</button></form>"""
          else
            "<p class='badge' data-state='permission-denied'>Dispatch planning is read-only for your role.</p>"
        s"""<p aria-live="polite" role="status">Tenant ${esc(
            user.tenant.displayName
          )} operational board with real plans, jobs, and technicians.</p>${UiRoutes.stateBadges}
    $solveControl
    ${plansTable(user)}${jobsSummary(user)}"""
      }

    def jobsPage(user: AuthenticatedTenant, error: Option[String]): String =
      layout(user, "Jobs", error) {
        val controls =
          if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Jobs) then
            importForm(
              "jobs",
              "Import jobs",
              "external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-A,repair,high,ready,51.510000,-0.110000,60,2026-06-05T12:00:00Z,hvac"
            ) + importForm(
              "travel_matrix",
              "Import travel matrix",
              "origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-A-home,JOB-A,12,4.0,csv,2026-06-05T08:00:00Z"
            )
          else
            "<p class='badge' data-state='permission-denied'>Jobs are read-only for your role.</p>"
        s"""<p role="status" aria-live="polite">Import and edit tenant-scoped work.</p>$controls${jobsTable(
            user
          )}"""
      }

    def techniciansPage(user: AuthenticatedTenant, error: Option[String]): String =
      layout(user, "Technicians", error) {
        val controls =
          if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Technicians)
          then
            importForm(
              "skills",
              "Import skills",
              "code,name\nhvac,HVAC\nemergency_response,Emergency Response"
            ) + importForm(
              "technicians",
              "Import technicians",
              "external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-A,Aisha Khan,51.500000,-0.120000,480,true,active"
            ) + importForm(
              "technician_skills",
              "Import technician skills",
              "technician_external_ref,skill_code,level\nTECH-A,hvac,certified"
            )
          else
            "<p class='badge' data-state='permission-denied'>Technicians are read-only for your role.</p>"
        s"""<p role="status" aria-live="polite">Import skills, technicians, and capability mappings.</p>$controls${techniciansTable(
            user
          )}"""
      }

    def planPage(user: AuthenticatedTenant, planId: UUID, error: Option[String]): String =
      layout(user, s"Plan Detail $planId", error) {
        val detail = planDetailRows(user, UUID.fromString(user.tenant.id), planId)
        val planControls =
          if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Plans) then
            s"""<form method="post" action="/ui/plans/$planId/accept"><button accesskey="1">Accept plan</button></form><form method="post" action="/ui/plans/$planId/reject"><button accesskey="2">Reject plan</button></form><form method="post" action="/ui/plans/solve"><input type="hidden" name="planning_window_start" value="2026-06-05T08:00:00Z"><input type="hidden" name="planning_window_end" value="2026-06-05T18:00:00Z"><button>Emergency replan</button></form>"""
          else
            "<span class='badge' data-state='permission-denied'>Plan decisions are read-only for your role.</span>"
        s"""<div class="actions">$planControls<a class="button" href="/api/audit/export">Export audit packet</a></div><table><caption>Assignments with explanations and rejected alternatives</caption><thead><tr><th>Job</th><th>Technician</th><th>Status</th><th>Version</th><th>Explanation</th><th>Controls</th></tr></thead><tbody>$detail</tbody></table>"""
      }

    def auditPage(
        user: AuthenticatedTenant,
        notice: Option[String],
        reasonFilter: Option[String]
    ): String = layout(user, "Audit Log", notice) {
      val selected = reasonFilter.map(esc).getOrElse("")
      val exportHref = reasonFilter
        .filter(_.nonEmpty)
        .map(value => s"/api/audit/export?reason_code=${url(value)}")
        .getOrElse("/api/audit/export")
      s"""<p>Immutable before/after timeline.</p><form method="get" action="/audit" class="actions"><label>Filter reason<select name="reason_code"><option value="">All reasons</option><option value="local_knowledge" ${
          if selected == "local_knowledge" then "selected" else ""
        }>local_knowledge</option><option value="overtime_approved" ${
          if selected == "overtime_approved" then "selected" else ""
        }>overtime_approved</option><option value="other" ${
          if selected == "other" then "selected" else ""
        }>other</option></select></label><button>Apply audit filter</button></form><a class="button" href="$exportHref" accesskey="1">Export filtered audit packet</a>${auditTable(
          UUID.fromString(user.tenant.id),
          reasonFilter
        )}"""
    }

    def approvalsPage(user: AuthenticatedTenant, error: Option[String]): String =
      layout(user, "Approval Queue", error) {
        approvalsTable(
          UUID.fromString(user.tenant.id),
          user
        ) + "<p class='badge' data-state='integration-disabled'>Workflow Engine disabled; local decisions are available.</p>"
      }

    def settingsPage(user: AuthenticatedTenant, error: Option[String]): String =
      layout(user, "Settings", error) {
        if (
          !Policies.can(user.principal.role, PolicyAction.Read, DispatchResource.ObjectiveSettings)
        )
          """<p class="badge" data-state="permission-denied">Role may not read objective settings.</p>"""
        else {
          val weights = objectiveWeights(UUID.fromString(user.tenant.id))
          val travel = esc(weights.getOrElse("travel_minutes", "1.0"))
          val overtime = esc(weights.getOrElse("overtime_minutes", "1.0"))
          val sla = esc(weights.getOrElse("sla_lateness", "1.0"))
          val objectiveControls =
            if Policies.can(
                user.principal.role,
                PolicyAction.Manage,
                DispatchResource.ObjectiveSettings
              )
            then
              s"""<form method="post" action="/ui/settings/objective" class="actions"><label>Travel weight <input name="travel_minutes" value="$travel"></label><label>Overtime weight <input name="overtime_minutes" value="$overtime"></label><label>SLA weight <input name="sla_lateness" value="$sla"></label><button accesskey="1">Save objective weights</button></form>"""
            else
              s"""<p class="badge" data-state="permission-denied">Objective settings are read-only for your role.</p><dl><dt>Travel weight</dt><dd>$travel</dd><dt>Overtime weight</dt><dd>$overtime</dd><dt>SLA weight</dt><dd>$sla</dd></dl>"""
          objectiveControls + """<p class="badge" data-state="integration-disabled">Notification Hub disabled</p><p class="badge" data-state="integration-disabled">Workflow Engine disabled</p>"""
        }
      }

    def replayPage(user: AuthenticatedTenant, error: Option[String]): String =
      layout(user, "Replay Benchmarks", error) {
        """<form method="post" action="/ui/replays" class="actions"><label>Start <input name="planning_window_start" value="2026-06-05T08:00:00Z"></label><label>End <input name="planning_window_end" value="2026-06-05T18:00:00Z"></label><button accesskey="1">Run replay</button></form>""" + replayTable(
          UUID.fromString(user.tenant.id)
        )
      }

    private def layout(user: AuthenticatedTenant, title: String, error: Option[String])(
        content: => String
    ): String =
      UiRoutes.chromeStart +
        s"""<div class="shell">${UiRoutes.nav}<main class="content" tabindex="-1"><h1>${esc(
            title
          )}</h1><p><strong>${esc(
            user.tenant.displayName
          )}</strong> � role ${user.principal.role.wireValue}</p>${error
            .map(e =>
              s"""<p class="badge" data-state="validation-error" role="status" aria-live="polite">${esc(
                  e
                )}</p>"""
            )
            .getOrElse("")}$content</main></div>""" +
        UiRoutes.chromeEnd

    private def importForm(kind: String, label: String, sample: String): String =
      s"""<form method="post" action="/ui/imports/$kind"><label>$label CSV<textarea name="csv" rows="4">${esc(
          sample
        )}</textarea></label><button accesskey="2">$label</button></form>"""

    private def plansTable(user: AuthenticatedTenant): String = {
      val st = db.prepareStatement(
        "select id, status, planning_window_start, planning_window_end from dispatch_plans where tenant_id = ? order by created_at desc limit 5"
      )
      try {
        st.setObject(1, UUID.fromString(user.tenant.id)); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map(r =>
            s"<tr><th><a href='/plans/${r.getObject("id", classOf[UUID])}'>${r.getObject("id", classOf[UUID])}</a></th><td>${esc(r.getString("status"))}</td><td>${r.getTimestamp("planning_window_start").toInstant} → ${r.getTimestamp("planning_window_end").toInstant}</td></tr>"
          )
          .mkString;
        s"<table><caption>Dispatch plans</caption><thead><tr><th>Plan</th><th>Status</th><th>Window</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private def jobsSummary(user: AuthenticatedTenant): String = s"<h2>Jobs</h2>${jobsTable(user)}"
    private def jobsTable(user: AuthenticatedTenant): String = {
      val st = db.prepareStatement(
        "select id, external_ref, job_type, priority, status, duration_minutes, sla_due_at from jobs where tenant_id = ? order by sla_due_at, external_ref"
      )
      try {
        st.setObject(1, UUID.fromString(user.tenant.id)); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map { r =>
            val ref = esc(r.getString("external_ref"))
            val status = esc(r.getString("status"))
            val editCell =
              if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Jobs) then
                s"<form method='post' action='/ui/jobs/${r.getObject("id", classOf[UUID])}'><label>Duration minutes for $ref<input name='duration_minutes' value='${r.getInt("duration_minutes")}' inputmode='numeric'></label><label>Status for $ref<select name='status'><option>$status</option><option>ready</option><option>scheduled</option><option>cancelled</option></select></label><button>Save job $ref</button></form>"
              else "<span class='badge' data-state='permission-denied'>Read-only job</span>"
            s"<tr><th>$ref</th><td>${esc(r.getString("job_type"))}</td><td>${esc(r.getString("priority"))}</td><td>$status</td><td>${r.getInt("duration_minutes")}</td><td>$editCell</td></tr>"
          }
          .mkString;
        s"<table><caption>Tenant jobs</caption><thead><tr><th>Job</th><th>Type</th><th>Priority</th><th>Status</th><th>Duration</th><th>Edit</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private def techniciansTable(user: AuthenticatedTenant): String = {
      val st = db.prepareStatement(
        "select id, external_ref, name, status, max_daily_minutes, overtime_allowed from technicians where tenant_id = ? order by external_ref"
      )
      try {
        st.setObject(1, UUID.fromString(user.tenant.id)); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map { r =>
            val ref = esc(r.getString("external_ref"))
            val status = esc(r.getString("status"))
            val editCell =
              if Policies.can(
                  user.principal.role,
                  PolicyAction.Manage,
                  DispatchResource.Technicians
                )
              then
                s"<form method='post' action='/ui/technicians/${r.getObject("id", classOf[UUID])}'><label>Capacity minutes for $ref<input name='max_daily_minutes' value='${r.getInt("max_daily_minutes")}' inputmode='numeric'></label><label>Status for $ref<select name='status'><option>$status</option><option>active</option><option>inactive</option><option>on_leave</option></select></label><button>Save technician $ref</button></form>"
              else "<span class='badge' data-state='permission-denied'>Read-only technician</span>"
            s"<tr><th>$ref</th><td>${esc(r.getString("name"))}</td><td>$status</td><td>${r.getInt("max_daily_minutes")}</td><td>$editCell</td></tr>"
          }
          .mkString;
        s"<table><caption>Technicians</caption><thead><tr><th>Ref</th><th>Name</th><th>Status</th><th>Capacity</th><th>Edit</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private def planDetailRows(user: AuthenticatedTenant, tenantId: UUID, planId: UUID): String = {
      val st = db.prepareStatement(
        """select a.id, a.status, a.lock_version, a.explanation::text, j.external_ref as job_ref, t.external_ref as tech_ref
        |from assignments a join jobs j on j.tenant_id=a.tenant_id and j.id=a.job_id
        |left join technicians t on t.tenant_id=a.tenant_id and t.id=a.technician_id
        |where a.tenant_id=? and a.dispatch_plan_id=? order by j.external_ref""".stripMargin
      )
      try {
        st.setObject(1, tenantId); st.setObject(2, planId); val rs = st.executeQuery();
        Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map { r =>
            val assignmentId = r.getObject("id", classOf[UUID])
            val jobRef = esc(r.getString("job_ref"))
            val status = esc(r.getString("status"))
            val lockVersion = r.getLong("lock_version")
            val freeze = r.getString("status") != "accepted"
            val freezeLabel =
              if freeze then s"Freeze assignment $jobRef" else s"Unfreeze assignment $jobRef"
            val freezeNotice =
              if freeze then "Freeze for emergency replan" else "Release frozen assignment"
            val overrideControl =
              if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Overrides)
              then
                s"<form method='post' action='/ui/assignments/$assignmentId/override'><input type='hidden' name='expected_version' value='$lockVersion'><input type='hidden' name='reason_code' value='local_knowledge'><label>Override technician for $jobRef<input name='technician_external_ref' value=''></label><label>Override note for $jobRef<input name='note' value='Local knowledge override'></label><button>Override assignment $jobRef</button></form><form method='post' action='/ui/assignments/$assignmentId/approval'><input type='hidden' name='reason' value='manual_override'><label>Approval request note for $jobRef<input name='note' value='Manual high-cost override approval'></label><button>Request approval $jobRef</button></form>"
              else ""
            val freezeControl =
              if Policies.can(user.principal.role, PolicyAction.Manage, DispatchResource.Jobs) then
                s"<form method='post' action='/ui/assignments/$assignmentId/freeze'><input type='hidden' name='freeze' value='$freeze'><input type='hidden' name='expected_version' value='$lockVersion'><input type='hidden' name='reason_code' value='local_knowledge'><input type='hidden' name='note' value='$freezeNotice'><button>$freezeLabel</button></form>"
              else ""
            val assignmentControls =
              if (overrideControl + freezeControl).nonEmpty then overrideControl + freezeControl
              else
                "<span class='badge' data-state='permission-denied'>Assignment controls unavailable for your role.</span>"
            s"""<tr><th>$jobRef</th><td>${esc(
                Option(r.getString("tech_ref")).getOrElse("Unscheduled")
              )}</td><td>$status</td><td>$lockVersion</td><td><pre>${esc(
                r.getString("explanation")
              )}</pre></td><td>$assignmentControls</td></tr>"""
          }
          .mkString
      } finally st.close()
    }

    private def auditTable(tenantId: UUID, reasonFilter: Option[String]): String = {
      val filtered = reasonFilter.map(_.trim).filter(_.nonEmpty)
      val st = db.prepareStatement(
        """select o.reason_code, o.note, o.previous_state::text, o.new_state::text, o.created_at from overrides o where o.tenant_id=?""" +
          filtered.map(_ => " and o.reason_code = ?").getOrElse("") + " order by o.created_at desc"
      )
      try {
        st.setObject(1, tenantId); filtered.foreach(st.setString(2, _)); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map(r =>
            s"<tr><th>${esc(r.getString("note"))}</th><td>${esc(r.getString("reason_code"))}</td><td><pre>${esc(r.getString("previous_state"))}</pre></td><td><pre>${esc(r.getString("new_state"))}</pre></td></tr>"
          )
          .mkString;
        s"<table><caption>Before/after timeline</caption><thead><tr><th>Event</th><th>Reason</th><th>previous_state</th><th>new_state</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private def approvalsTable(tenantId: UUID, user: AuthenticatedTenant): String = {
      val st = db.prepareStatement(
        "select ap.id, ap.status, ap.reason, a.dispatch_plan_id from approvals ap join assignments a on a.tenant_id=ap.tenant_id and a.id=ap.assignment_id where ap.tenant_id=? order by ap.created_at desc"
      )
      try {
        st.setObject(1, tenantId); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map { r =>
            val approvalId = r.getObject("id", classOf[UUID])
            val approvalStatus = r.getString("status")
            val decisionCell =
              if Policies.can(user.principal.role, PolicyAction.Approve, DispatchResource.Plans) &&
                approvalStatus == "pending"
              then
                s"<form method='post' action='/ui/approvals/$approvalId/decide'><label>Approval decision note for $approvalId<input name='note' value='Approved locally'></label><button name='decision' value='approved'>Approve locally</button><button name='decision' value='rejected'>Reject locally</button></form>"
              else if Policies.can(
                  user.principal.role,
                  PolicyAction.Approve,
                  DispatchResource.Plans
                )
              then
                s"<span class='badge' data-state='accepted'>Approval already ${esc(approvalStatus)}</span>"
              else
                "<span class='badge' data-state='permission-denied'>Role may not decide approvals</span>"
            s"<tr><th>$approvalId</th><td>${esc(approvalStatus)}</td><td>${esc(r.getString("reason"))}</td><td>$decisionCell</td></tr>"
          }
          .mkString;
        s"<table><caption>Approval queue</caption><thead><tr><th>Approval</th><th>Status</th><th>Reason</th><th>Decision</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private def replayTable(tenantId: UUID): String = {
      val st = db.prepareStatement(
        "select id, status, metrics::text, created_at from replay_runs where tenant_id=? order by created_at desc"
      )
      try {
        st.setObject(1, tenantId); val rs = st.executeQuery();
        val rows = Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map { r =>
            val replayId = r.getObject("id", classOf[UUID])
            s"<tr><th>$replayId</th><td>${esc(r.getString("status"))}</td><td><pre>${esc(r.getString("metrics"))}</pre></td><td><a class='button' href='/api/replays/$replayId/export'>Download replay $replayId</a></td></tr>"
          }
          .mkString;
        s"<table><caption>Replay benchmark history</caption><thead><tr><th>Replay</th><th>Status</th><th>Metrics</th><th>Download</th></tr></thead><tbody>$rows</tbody></table>"
      } finally st.close()
    }

    private final case class AssignmentState(
        id: UUID,
        planId: UUID,
        jobId: UUID,
        status: String,
        lockVersion: Long,
        technicianRef: Option[String]
    ) {
      def json(event: String): JsonValue.JsObject = JsonValue.obj(
        "audit_event" -> JsonValue.JsString(event),
        "assignment_id" -> JsonValue.JsString(id.toString),
        "plan_id" -> JsonValue.JsString(planId.toString),
        "status" -> JsonValue.JsString(status),
        "lock_version" -> JsonValue.JsNumber(lockVersion),
        "technician_external_ref" -> technicianRef
          .map(JsonValue.JsString.apply)
          .getOrElse(JsonValue.JsNull)
      )
    }
    private def assignmentStates(tenantId: UUID, planId: UUID): Vector[AssignmentState] = {
      val st = db.prepareStatement(
        """select a.id, a.dispatch_plan_id, a.job_id, a.status, a.lock_version, t.external_ref as tech_ref
        |from assignments a left join technicians t on t.tenant_id=a.tenant_id and t.id=a.technician_id
        |where a.tenant_id=? and a.dispatch_plan_id=? and a.status='recommended'""".stripMargin
      );
      try {
        st.setObject(1, tenantId); st.setObject(2, planId); val rs = st.executeQuery();
        Iterator
          .continually(rs)
          .takeWhile(_.next())
          .map(assignmentFromRow)
          .toVector
      } finally st.close()
    }
    private def assignmentState(tenantId: UUID, id: UUID): Option[AssignmentState] = {
      val st = db.prepareStatement(
        """select a.id, a.dispatch_plan_id, a.job_id, a.status, a.lock_version, t.external_ref as tech_ref
        |from assignments a left join technicians t on t.tenant_id=a.tenant_id and t.id=a.technician_id
        |where a.tenant_id=? and a.id=?""".stripMargin
      );
      try {
        st.setObject(1, tenantId); st.setObject(2, id); val rs = st.executeQuery();
        Option.when(rs.next())(assignmentFromRow(rs))
      } finally st.close()
    }
    private def assignmentFromRow(rs: java.sql.ResultSet): AssignmentState = AssignmentState(
      rs.getObject("id", classOf[UUID]),
      rs.getObject("dispatch_plan_id", classOf[UUID]),
      rs.getObject("job_id", classOf[UUID]),
      rs.getString("status"),
      rs.getLong("lock_version"),
      Option(rs.getString("tech_ref"))
    )

    private def technicianIdByRef(tenantId: UUID, ref: String): Option[UUID] = {
      val st =
        db.prepareStatement("select id from technicians where tenant_id=? and external_ref=?")
      try {
        st.setObject(1, tenantId); st.setString(2, ref); val rs = st.executeQuery()
        Option.when(rs.next())(rs.getObject("id", classOf[UUID]))
      } finally st.close()
    }

    private def approvalAssignment(tenantId: UUID, approvalId: UUID): Option[(UUID, String)] = {
      val st =
        db.prepareStatement(
          "select assignment_id, status from approvals where tenant_id=? and id=?"
        )
      try {
        st.setObject(1, tenantId); st.setObject(2, approvalId); val rs = st.executeQuery()
        Option.when(rs.next())(
          rs.getObject("assignment_id", classOf[UUID]) -> rs.getString("status")
        )
      } finally st.close()
    }

    private def objectiveWeights(tenantId: UUID): Map[String, String] = {
      val st = db.prepareStatement("select weights::text from objective_settings where tenant_id=?")
      try {
        st.setObject(1, tenantId); val rs = st.executeQuery()
        if rs.next() then {
          val rawWeights = rs.getString(1)
          Vector(
            "travel_minutes" -> Vector("travel_minutes", "travel_minute"),
            "overtime_minutes" -> Vector("overtime_minutes", "overtime_minute"),
            "sla_lateness" -> Vector("sla_lateness")
          ).flatMap { case (canonical, keys) =>
            keys.iterator
              .flatMap(key => jsonScalarField(rawWeights, key))
              .toSeq
              .headOption
              .map(canonical -> _)
          }.toMap
        } else Map.empty
      } finally st.close()
    }

    private def jsonScalarField(body: String, key: String): Option[String] = {
      val marker = s"\"$key\""
      val keyIndex = body.indexOf(marker)
      val colonIndex = if keyIndex < 0 then -1 else body.indexOf(':', keyIndex + marker.length)
      if colonIndex < 0 then None
      else {
        var index = colonIndex + 1
        while index < body.length && body.charAt(index).isWhitespace do index += 1
        if index >= body.length then None
        else if body.charAt(index) == '"' then {
          val start = index + 1
          var cursor = start
          var escaped = false
          var done = false
          while cursor < body.length && !done do {
            val char = body.charAt(cursor)
            if escaped then escaped = false
            else if char == '\\' then escaped = true
            else if char == '"' then done = true
            cursor += 1
          }
          Option.when(done)(body.substring(start, cursor - 1))
        } else {
          val start = index
          while index < body.length && "-+.0123456789".contains(body.charAt(index)) do index += 1
          Option.when(index > start)(body.substring(start, index))
        }
      }
    }
    private def insertAuditBatch(
        tenantId: UUID,
        userId: UUID,
        note: String,
        rows: Vector[(UUID, JsonValue.JsObject, JsonValue.JsObject)],
        reasonCode: String = "other"
    ): Unit = {
      if (rows.isEmpty) return
      val st = db.prepareStatement(
        "insert into overrides (id, tenant_id, assignment_id, user_id, reason_code, note, previous_state, new_state) values (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)"
      )
      try {
        rows.foreach { case (assignmentId, previous, next) =>
          st.setObject(1, UUID.randomUUID())
          st.setObject(2, tenantId)
          st.setObject(3, assignmentId)
          st.setObject(4, userId)
          st.setString(5, reasonCode)
          st.setString(6, note)
          st.setString(7, previous.render)
          st.setString(8, next.render)
          st.addBatch()
        }
        val _ = st.executeBatch()
      } finally st.close()
    }

    private def insertAudit(
        tenantId: UUID,
        assignmentId: UUID,
        userId: UUID,
        note: String,
        previous: JsonValue.JsObject,
        next: JsonValue.JsObject,
        reasonCode: String = "other"
    ): Unit = execute(
      "insert into overrides (id, tenant_id, assignment_id, user_id, reason_code, note, previous_state, new_state) values (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)",
      UUID.randomUUID(),
      tenantId,
      assignmentId,
      userId,
      reasonCode,
      note,
      previous.render,
      next.render
    )
    private def execute(sql: String, params: Any*): Unit = {
      val st = db.prepareStatement(sql)
      try {
        params.zipWithIndex.foreach { case (v, i) => st.setObject(i + 1, v) }
        val _ = st.executeUpdate()
      } finally st.close()
    }
    private def redirect(to: String): HttpResponse =
      HttpResponse(status = StatusCodes.SeeOther, headers = List(Location(Uri(to))))
    private def url(value: String): String =
      java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
    private def esc(value: String): String =
      value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
  }
}

object UiRoutes {
  def apply(config: AppConfig, db: Connection): UiRoutes =
    new UiRoutes(config, ConnectionProvider.fromConnection(db))

  def apply(config: AppConfig, dbProvider: ConnectionProvider): UiRoutes =
    new UiRoutes(config, dbProvider)

  val staticRoutes: Route = path("login") { get { complete(html(loginPage)) } } ~
    path("register") { get { complete(html(registerPage)) } }

  val previewRoutes: Route = staticRoutes ~ pathEndOrSingleSlash {
    get { complete(html(screen("Dispatch Board", "Run solve", "Accept plan", "Emergency replan"))) }
  } ~
    path("jobs") {
      get { complete(html(screen("Jobs", "Import jobs", "Edit job", "Freeze", "Unfreeze"))) }
    } ~
    path("technicians") {
      get {
        complete(
          html(
            screen("Technicians", "Import technicians", "Edit capacity", "Activate", "Deactivate")
          )
        )
      }
    } ~
    path("plans" / Segment) { id =>
      get {
        complete(
          html(screen(s"Plan Detail $id", "Accept", "Reject", "Override", "Export audit packet"))
        )
      }
    } ~
    path("replay") { get { complete(html(replayScreen)) } } ~
    path("approvals") {
      get {
        complete(
          html(
            screen(
              "Approval Queue",
              "Approve locally",
              "Reject locally",
              "Workflow Engine disabled"
            )
          )
        )
      }
    } ~
    path("settings") {
      get {
        complete(
          html(
            screen(
              "Settings",
              "Objective weights",
              "Notification Hub disabled",
              "Workflow Engine disabled"
            )
          )
        )
      }
    } ~
    path("audit") {
      get { complete(html(screen("Audit Log", "Filter", "Export", "Before/after timeline"))) }
    }

  val routes: Route = previewRoutes

  private def html(body: String): HttpResponse = HttpResponse(
    status = StatusCodes.OK,
    entity = HttpEntity(ContentTypes.`text/html(UTF-8)`, body)
  )
  val chromeStart =
    """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Field Dispatch Control</title><style>:root{--ink:#07120f;--paper:#f4f1e8;--panel:#fffaf0;--rail:#173f35;--accent:#c98210;--good:#146b4a;--bad:#9d2c21;--line:#c8bfa8;--focus:#005fcc}*{box-sizing:border-box}body{margin:0;background:var(--paper);color:var(--ink);font-family:Georgia,'Times New Roman',serif}a,button,input,select,textarea{font:inherit}textarea,input,select{display:block;width:100%;margin:.25rem 0 .75rem;padding:.45rem;border:1px solid var(--line);background:#fff}a:focus,button:focus,input:focus,select:focus,textarea:focus{outline:3px solid var(--focus);outline-offset:3px}.shell{display:grid;grid-template-columns:minmax(12rem,18rem) 1fr;min-height:100vh}.rail{background:var(--rail);color:#fff;padding:1.25rem}.rail a{display:block;color:#fff;padding:.55rem 0}.brand{font-size:1.4rem;letter-spacing:.04em;text-transform:uppercase}.content{padding:clamp(1rem,4vw,3rem)}.status-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(10rem,1fr));gap:.75rem;margin:1rem 0}.badge{border:1px solid var(--line);background:var(--panel);padding:.65rem;margin:.5rem 0}.badge[data-state=accepted]{border-left:6px solid var(--good)}.badge[data-state=infeasible],.badge[data-state=validation-error],.badge[data-state=permission-denied]{border-left:6px solid var(--bad)}.badge[data-state=partial],.badge[data-state=stale-travel],.badge[data-state=integration-disabled]{border-left:6px solid var(--accent)}table{width:100%;border-collapse:collapse;background:var(--panel);margin:1rem 0}th,td{border:1px solid var(--line);padding:.7rem;text-align:left;vertical-align:top}pre{white-space:pre-wrap;max-width:40rem}th{background:#e8dfcb}.actions{display:flex;flex-wrap:wrap;gap:.6rem;margin:1rem 0;align-items:end}.actions label{display:block;flex:1 1 14rem;min-width:12rem}.actions button,.actions .button{flex:0 0 auto}button,.button{border:2px solid var(--ink);background:var(--accent);color:#111;padding:.55rem .8rem;text-decoration:none;min-height:44px;min-width:44px}input,select,textarea{min-height:44px}.rail a{min-height:44px;display:flex;align-items:center}@media(max-width:720px){.shell{grid-template-columns:1fr}.content{padding:1rem}.actions{display:grid;grid-template-columns:1fr}.actions label,.actions button,.actions .button{width:100%;min-width:0}table{font-size:.92rem;display:block;overflow-x:visible}thead{display:none}tbody,tr,th,td{display:block;width:100%}tr{margin:0 0 1rem;border:1px solid var(--line)}th,td{border-width:0 0 1px 0}pre{max-width:100%}}</style></head><body>"""
  val nav =
    """<aside class="rail"><div class="brand">Field Dispatch Control</div><p>Operational dispatch engine</p><nav aria-label="Primary"><a href="/">Board</a><a href="/jobs">Jobs</a><a href="/technicians">Technicians</a><a href="/replay">Replay</a><a href="/approvals">Approvals</a><a href="/settings">Settings</a><a href="/audit">Audit</a></nav></aside>"""
  val chromeEnd = "</body></html>"

  private def loginPage: String =
    chromeStart + """<main class="content"><h1>Field Dispatch Control</h1><p id="login-help">Log in with your tenant user credentials to inspect dispatch plans and audit trails.</p><form method="post" action="/api/auth/login" aria-describedby="login-help"><label for="email">Email</label><input id="email" name="email" type="email" autocomplete="email" required><label for="password">Password</label><input id="password" name="password" type="password" autocomplete="current-password" required><label for="tenant_name">Tenant name</label><input id="tenant_name" name="tenant_name" type="text"><button accesskey="l">Log in</button></form><a href="/register">Register tenant</a></main>""" + chromeEnd
  private def registerPage: String =
    chromeStart + """<main class="content"><h1>Register tenant</h1><p>Self-registration follows SELF_REGISTRATION_ENABLED and displays the API key once.</p><form method="post" action="/api/tenants/register"><label for="tenant_name">Tenant name</label><input id="tenant_name" name="tenant_name" required><label for="display_name">Display name</label><input id="display_name" name="display_name" required><label for="admin_name">Admin name</label><input id="admin_name" name="admin_name" required><label for="admin_email">Admin email</label><input id="admin_email" name="admin_email" type="email" required><label for="admin_password">Admin password</label><input id="admin_password" name="admin_password" type="password" required><label for="timezone">Timezone</label><input id="timezone" name="timezone" value="UTC" required><button accesskey="r">Register tenant</button></form></main>""" + chromeEnd
  def loginRequiredPage(title: String): String = {
    val safeTitle = escapeHtml(title)
    chromeStart +
      s"""<div class="shell">$nav<main class="content"><h1>$safeTitle</h1><p class="badge" data-state="permission-denied">Please log in to use tenant-scoped operational controls.</p><a class="button" href="/login">Log in</a><table><caption>$safeTitle locked until authentication</caption><tbody><tr><th>Permission</th><td>Required</td></tr></tbody></table></main></div>""" +
      chromeEnd
  }

  private def escapeHtml(value: String): String =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

  private def replayScreen: String =
    chromeStart +
      s"""<div class="shell">$nav<main class="content"><h1>Replay Benchmarks</h1><p aria-live="polite" role="status">Replay deterministic baseline comparisons against frozen dispatch inputs.</p><section class="status-grid">$stateBadges</section><div class="actions"><button accesskey="1">Run replay</button><a class="button" href="/api/replays">Replay API</a></div><table><caption>Replay benchmark history</caption><tbody><tr><th>Latest</th><td>ready</td></tr></tbody></table></main></div>""" + chromeEnd

  private def screen(title: String, actions: String*): String = {
    val buttons = actions.zipWithIndex.map { case (label, i) =>
      s"""<button accesskey="${i + 1}">$label</button>"""
    }.mkString
    chromeStart +
      s"""<div class="shell">$nav<main class="content"><h1>$title</h1><p aria-live="polite" role="status">Solver progress: loading, deterministic, tenant-scoped.</p><section class="status-grid">$stateBadges</section><div class="actions">$buttons</div><table><caption>$title tenant-scoped operational records</caption><tbody><tr><th>Plan</th><td>partial</td><td>Eligible/rejected alternatives and cost components stay visible.</td></tr></tbody></table></main></div>""" + chromeEnd
  }

  val stateBadges: String = Seq(
    "loading",
    "empty",
    "infeasible",
    "partial",
    "accepted",
    "stale-travel",
    "validation-error",
    "permission-denied",
    "integration-disabled"
  ).map(state =>
    s"""<div class="badge" data-state="$state"><strong>$state</strong><br>State is explicit and screen-reader visible.</div>"""
  ).mkString

}
