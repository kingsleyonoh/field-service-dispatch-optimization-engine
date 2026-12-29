package jobs

import app.{ErrorSanitizer, WorkflowEngineConfig}
import json.{JsonValue, SnapshotCodec}

import java.io.{ByteArrayOutputStream, InputStream}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse as JHttpResponse}
import java.nio.charset.StandardCharsets
import java.sql.{Connection, Timestamp}
import java.time.{Duration, Instant}
import java.util.UUID
import scala.util.Try

final case class OutboxPublishResult(sent: Int, failed: Int, deadLettered: Int)
final case class SlaRiskScanResult(createdEvents: Int)
final case class StalePlanCheckResult(stalePlans: Seq[UUID])
final case class WorkflowTriggerResult(triggeredApprovals: Seq[UUID], failedApprovals: Seq[UUID])
final case class WorkflowPollResult(
    localFallbackApprovals: Seq[UUID],
    updatedApprovals: Seq[UUID] = Seq.empty
)

object BackgroundJobs {
  private val ConnectTimeout = Duration.ofSeconds(2)
  private val RequestTimeout = Duration.ofSeconds(5)
  private val MaxResponseBytes = 64 * 1024
  private val SafePathIdPattern =
    java.util.regex.Pattern.compile("\\A[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\z")

  val httpClient: HttpClient = HttpClient
    .newBuilder()
    .connectTimeout(ConnectTimeout)
    .followRedirects(HttpClient.Redirect.NEVER)
    .build()

  def validateOutboundUrl(rawUrl: String): Either[String, URI] = {
    val trimmed = Option(rawUrl).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) Left("outbound_url_missing")
    else
      Try(URI.create(trimmed)).toEither.left
        .map(_ => "invalid_outbound_url")
        .flatMap { uri =>
          val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
          val host = Option(uri.getHost).filter(_.nonEmpty)
          if (!Set("http", "https").contains(scheme) || host.isEmpty) Left("invalid_outbound_url")
          else if (uri.getRawUserInfo != null || uri.getUserInfo != null)
            Left("outbound_url_credentials_forbidden")
          else if (uri.getRawQuery != null || uri.getRawFragment != null)
            Left("outbound_url_query_or_fragment_forbidden")
          else Right(uri)
        }
  }

  def validatePathSegmentId(value: String, fieldName: String = "id"): Either[String, String] = {
    val raw = Option(value).getOrElse("")
    if (
      raw.isEmpty ||
      raw == "." ||
      raw == ".." ||
      raw.contains("..") ||
      raw.contains('/') ||
      raw.contains('\\') ||
      raw.exists(ch => ch <= 0x1f || ch == 0x7f || ch.isWhitespace) ||
      !SafePathIdPattern.matcher(raw).matches()
    ) Left(s"invalid_$fieldName")
    else Right(raw)
  }

  def publishOutboxEvents(
      db: Connection,
      tenantId: UUID,
      hubEnabled: Boolean,
      hubUrl: String = "",
      apiKey: Option[String] = None
  ): OutboxPublishResult = {
    if (!hubEnabled) return OutboxPublishResult(0, 0, 0)
    if (!hubUrl.isBlank && apiKey.exists(value => !value.isBlank))
      return publishHealthyOutbox(db, tenantId, hubUrl, apiKey.get)
    val deadLettered = update(
      db,
      """update outbox_events set status = 'dead_lettered', updated_at = now()
        |where tenant_id = ? and status in ('pending','failed') and attempts >= 3""".stripMargin,
      tenantId
    )
    val failed = update(
      db,
      """update outbox_events set status = 'failed', attempts = attempts + 1,
        |next_attempt_at = now() + interval '1 minute',
        |last_error = coalesce(last_error, 'notification_hub_unverified'), updated_at = now()
        |where tenant_id = ? and status = 'pending'""".stripMargin,
      tenantId
    )
    OutboxPublishResult(0, failed, deadLettered)
  }

  private final case class OutboxRow(id: UUID, eventType: String, eventId: String, payload: String)

  private def publishHealthyOutbox(
      db: Connection,
      tenantId: UUID,
      hubUrl: String,
      apiKey: String
  ): OutboxPublishResult = {
    var sent = 0
    var failed = 0
    var deadLettered = 0
    pendingOutboxRows(db, tenantId).foreach { row =>
      postOutboxEvent(hubUrl, apiKey, row) match {
        case Right(_) =>
          sent += update(
            db,
            "update outbox_events set status = 'sent', updated_at = now() where tenant_id = ? and id = ?",
            tenantId,
            row.id
          )
        case Left(error) if Option(error).exists(_.startsWith("4")) =>
          deadLettered += update(
            db,
            """update outbox_events set status = 'dead_lettered', attempts = attempts + 1,
              |last_error = ?, updated_at = now() where tenant_id = ? and id = ?""".stripMargin,
            ErrorSanitizer.sanitizeMessage(error, Seq(apiKey), "http_client_error"),
            tenantId,
            row.id
          )
        case Left(error) =>
          failed += update(
            db,
            """update outbox_events set status = 'failed', attempts = attempts + 1,
              |next_attempt_at = now() + interval '1 minute', last_error = ?, updated_at = now()
              |where tenant_id = ? and id = ?""".stripMargin,
            ErrorSanitizer.sanitizeMessage(error, Seq(apiKey), "outbox_delivery_failed"),
            tenantId,
            row.id
          )
      }
    }
    OutboxPublishResult(sent, failed, deadLettered)
  }

  private def pendingOutboxRows(db: Connection, tenantId: UUID): Seq[OutboxRow] = {
    val statement = db.prepareStatement(
      """select id, event_type, event_id, payload::text as payload from outbox_events
        |where tenant_id = ? and status = 'pending' and (next_attempt_at is null or next_attempt_at <= now())
        |order by created_at, id limit 100""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          OutboxRow(
            row.getObject("id", classOf[UUID]),
            row.getString("event_type"),
            row.getString("event_id"),
            row.getString("payload")
          )
        )
        .toVector
    } finally statement.close()
  }

  private def postOutboxEvent(
      hubUrl: String,
      apiKey: String,
      row: OutboxRow
  ): Either[String, Unit] =
    validateOutboundUrl(hubUrl).flatMap { baseUri =>
      val targetUri = URI.create(s"${baseUri.toString.stripSuffix("/")}/api/events")
      val body = s"""{"event_type":"${escapeJson(row.eventType)}","event_id":"${escapeJson(
          row.eventId
        )}","payload":${row.payload}}"""
      val request = HttpRequest
        .newBuilder(targetUri)
        .timeout(RequestTimeout)
        .header("Content-Type", "application/json")
        .header("X-API-Key", apiKey)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build()
      sendBounded(request, Seq(apiKey)).flatMap { case (statusCode, _) =>
        if (statusCode / 100 == 2) Right(())
        else if (statusCode / 100 == 3) Left("redirect_not_allowed")
        else Left(statusCode.toString)
      }
    }

  def scanSlaRisk(db: Connection, tenantId: UUID, now: Instant): SlaRiskScanResult = {
    val statement = db.prepareStatement(
      """insert into outbox_events (id, tenant_id, event_type, event_id, status, payload)
        |select gen_random_uuid(), j.tenant_id, 'dispatch.sla_at_risk', 'dispatch.sla_risk_scan-' || j.id::text,
        |'pending', jsonb_build_object('tenant_id', j.tenant_id::text, 'job_id', j.id::text,
        |'job_external_ref', j.external_ref, 'sla_due_at', j.sla_due_at::text)
        |from jobs j where j.tenant_id = ? and j.status = 'ready' and j.sla_due_at <= ?
        |on conflict (tenant_id, event_id) do nothing""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      statement.setTimestamp(2, Timestamp.from(now.plusSeconds(30L * 60L)))
      SlaRiskScanResult(statement.executeUpdate())
    } finally statement.close()
  }

  def checkStalePlans(db: Connection, tenantId: UUID): StalePlanCheckResult = {
    val statement = db.prepareStatement(
      """select distinct p.id from dispatch_plans p
        |join assignments a on a.tenant_id = p.tenant_id and a.dispatch_plan_id = p.id
        |join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |where p.tenant_id = ? and p.status in ('ready','partially_ready') and j.updated_at > p.updated_at
        |order by p.id""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      StalePlanCheckResult(
        Iterator
          .continually(rows)
          .takeWhile(_.next())
          .map(_.getObject("id", classOf[UUID]))
          .toVector
      )
    } finally statement.close()
  }

  def triggerWorkflowApprovals(
      db: Connection,
      tenantId: UUID,
      config: WorkflowEngineConfig
  ): WorkflowTriggerResult = {
    if (!config.enabled) return WorkflowTriggerResult(Seq.empty, Seq.empty)
    val workflowId = config.overtimeApprovalWorkflowId.getOrElse("")
    if (workflowId.isBlank || config.apiKey.forall(_.isBlank)) {
      val failed = pendingWorkflowTriggerRows(db, tenantId).map(_.approvalId)
      failed.foreach(id => markWorkflowFallback(db, tenantId, id, "workflow_engine_not_configured"))
      return WorkflowTriggerResult(Seq.empty, failed)
    }

    val triggered = Vector.newBuilder[UUID]
    val failed = Vector.newBuilder[UUID]
    pendingWorkflowTriggerRows(db, tenantId).foreach { row =>
      triggerOne(config, workflowId, row) match {
        case Right((executionId, body)) =>
          update(
            db,
            """update approvals set workflow_execution_id = ?, response_payload = ?::jsonb, updated_at = now()
              |where tenant_id = ? and id = ?""".stripMargin,
            executionId,
            body,
            tenantId,
            row.approvalId
          )
          triggered += row.approvalId
        case Left(error) =>
          markWorkflowFallback(db, tenantId, row.approvalId, error)
          failed += row.approvalId
      }
    }
    WorkflowTriggerResult(triggered.result(), failed.result())
  }

  def pollWorkflowApprovals(
      db: Connection,
      tenantId: UUID,
      workflowEnabled: Boolean,
      workflowUrl: String = "",
      apiKey: Option[String] = None
  ): WorkflowPollResult = {
    if (!workflowEnabled) {
      val ids = pendingWorkflowApprovalIds(db, tenantId)
      update(
        db,
        """update approvals set status = 'local_only_failed_to_send', updated_at = now()
          |where tenant_id = ? and status = 'pending' and workflow_execution_id is not null""".stripMargin,
        tenantId
      )
      return WorkflowPollResult(ids)
    }

    val updated = Vector.newBuilder[UUID]
    val fallback = Vector.newBuilder[UUID]
    pendingWorkflowStatusRows(db, tenantId).foreach { row =>
      pollOne(workflowUrl, apiKey, row.executionId) match {
        case Right((decision, body)) =>
          decision match {
            case Some("approved") | Some("rejected") =>
              val finalDecision = decision.get
              updateApprovalFromWorkflow(db, tenantId, row, finalDecision, body)
              updated += row.approvalId
            case _ => ()
          }
        case Left(error) =>
          markWorkflowFallback(db, tenantId, row.approvalId, error)
          fallback += row.approvalId
      }
    }
    WorkflowPollResult(fallback.result(), updated.result())
  }

  private final case class WorkflowTriggerRow(
      approvalId: UUID,
      tenantId: UUID,
      assignmentId: UUID,
      planId: UUID,
      reason: String,
      requestPayload: String,
      jobExternalRef: String,
      technicianName: Option[String]
  )

  private final case class WorkflowStatusRow(
      approvalId: UUID,
      assignmentId: UUID,
      executionId: String
  )

  private def pendingWorkflowTriggerRows(
      db: Connection,
      tenantId: UUID
  ): Seq[WorkflowTriggerRow] = {
    val statement = db.prepareStatement(
      """select ap.id, ap.tenant_id, ap.assignment_id, ap.reason, ap.request_payload::text as request_payload,
        |a.dispatch_plan_id, j.external_ref as job_external_ref, t.name as technician_name
        |from approvals ap
        |join assignments a on a.tenant_id = ap.tenant_id and a.id = ap.assignment_id
        |join jobs j on j.tenant_id = a.tenant_id and j.id = a.job_id
        |left join technicians t on t.tenant_id = a.tenant_id and t.id = a.technician_id
        |where ap.tenant_id = ? and ap.status = 'pending' and ap.workflow_execution_id is null
        |order by ap.created_at, ap.id""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          WorkflowTriggerRow(
            row.getObject("id", classOf[UUID]),
            row.getObject("tenant_id", classOf[UUID]),
            row.getObject("assignment_id", classOf[UUID]),
            row.getObject("dispatch_plan_id", classOf[UUID]),
            row.getString("reason"),
            row.getString("request_payload"),
            row.getString("job_external_ref"),
            Option(row.getString("technician_name"))
          )
        )
        .toVector
    } finally statement.close()
  }

  private def triggerOne(
      config: WorkflowEngineConfig,
      workflowId: String,
      row: WorkflowTriggerRow
  ): Either[String, (String, String)] =
    for {
      secret <- config.apiKey
        .map(_.trim)
        .filter(_.nonEmpty)
        .toRight("workflow_engine_not_configured")
      validWorkflowId <- validatePathSegmentId(workflowId, "workflow_id")
      baseUri <- validateOutboundUrl(config.url)
      result <- {
        val targetUri = URI.create(
          s"${baseUri.toString.stripSuffix("/")}/api/workflows/${encodePath(validWorkflowId)}/execute"
        )
        val request = HttpRequest
          .newBuilder(targetUri)
          .timeout(RequestTimeout)
          .header("Content-Type", "application/json")
          .header("X-API-Key", secret)
          .POST(HttpRequest.BodyPublishers.ofString(triggerPayload(row)))
          .build()
        sendBounded(request, Seq(secret)).flatMap { case (statusCode, body) =>
          if (statusCode / 100 == 2) {
            extractJsonString(body, "execution_id")
              .orElse(extractJsonString(body, "id"))
              .toRight("workflow response missing execution_id")
              .map(executionId => executionId -> safeJsonObjectBody(body))
          } else if (statusCode / 100 == 3) Left("workflow redirect_not_allowed")
          else Left(s"workflow trigger failed with $statusCode")
        }
      }
    } yield result

  private def pendingWorkflowStatusRows(db: Connection, tenantId: UUID): Seq[WorkflowStatusRow] = {
    val statement = db.prepareStatement(
      """select id, assignment_id, workflow_execution_id from approvals
        |where tenant_id = ? and status = 'pending' and workflow_execution_id is not null
        |order by updated_at, id""".stripMargin
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator
        .continually(rows)
        .takeWhile(_.next())
        .map(row =>
          WorkflowStatusRow(
            row.getObject("id", classOf[UUID]),
            row.getObject("assignment_id", classOf[UUID]),
            row.getString("workflow_execution_id")
          )
        )
        .toVector
    } finally statement.close()
  }

  private def pollOne(
      workflowUrl: String,
      apiKey: Option[String],
      executionId: String
  ): Either[String, (Option[String], String)] =
    for {
      secret <- apiKey
        .map(_.trim)
        .filter(_.nonEmpty)
        .filter(_ => !workflowUrl.isBlank)
        .toRight("workflow_engine_not_configured")
      validExecutionId <- validatePathSegmentId(executionId, "execution_id")
      baseUri <- validateOutboundUrl(workflowUrl)
      result <- {
        val targetUri =
          URI.create(
            s"${baseUri.toString.stripSuffix("/")}/api/executions/${encodePath(validExecutionId)}"
          )
        val request = HttpRequest
          .newBuilder(targetUri)
          .timeout(RequestTimeout)
          .header("X-API-Key", secret)
          .GET()
          .build()
        sendBounded(request, Seq(secret)).flatMap { case (statusCode, body) =>
          if (statusCode / 100 == 2) {
            val decision = extractJsonString(body, "decision")
              .orElse(extractJsonString(body, "status"))
              .filter(Set("approved", "rejected").contains)
            Right(decision -> safeJsonObjectBody(body))
          } else if (statusCode / 100 == 3) Left("workflow redirect_not_allowed")
          else Left(s"workflow status failed with $statusCode")
        }
      }
    } yield result

  private def updateApprovalFromWorkflow(
      db: Connection,
      tenantId: UUID,
      row: WorkflowStatusRow,
      decision: String,
      body: String
  ): Unit = {
    update(
      db,
      """update approvals set status = ?, response_payload = ?::jsonb, decided_at = now(), updated_at = now()
        |where tenant_id = ? and id = ?""".stripMargin,
      decision,
      body,
      tenantId,
      row.approvalId
    )
    val _ = update(
      db,
      """update assignments set status = ?, lock_version = lock_version + 1, updated_at = now()
        |where tenant_id = ? and id = ?""".stripMargin,
      if (decision == "approved") "accepted" else "approval_rejected",
      tenantId,
      row.assignmentId
    )
  }

  private def pendingWorkflowApprovalIds(db: Connection, tenantId: UUID): Seq[UUID] = {
    val statement = db.prepareStatement(
      "select id from approvals where tenant_id = ? and status = 'pending' and workflow_execution_id is not null order by id"
    )
    try {
      statement.setObject(1, tenantId)
      val rows = statement.executeQuery()
      Iterator.continually(rows).takeWhile(_.next()).map(_.getObject("id", classOf[UUID])).toVector
    } finally statement.close()
  }

  private def markWorkflowFallback(
      db: Connection,
      tenantId: UUID,
      approvalId: UUID,
      error: String
  ): Unit = {
    val sanitized = ErrorSanitizer.sanitizeMessage(error, fallback = "workflow_request_failed")
    val payload = SnapshotCodec.render(JsonValue.obj("error" -> JsonValue.JsString(sanitized)))
    val _ = update(
      db,
      """update approvals set status = 'local_only_failed_to_send',
        |response_payload = ?::jsonb, updated_at = now() where tenant_id = ? and id = ?""".stripMargin,
      payload,
      tenantId,
      approvalId
    )
  }

  private def sendBounded(
      request: HttpRequest,
      secrets: Seq[String]
  ): Either[String, (Int, String)] =
    Try {
      val response = httpClient.send(request, JHttpResponse.BodyHandlers.ofInputStream())
      val statusCode = response.statusCode()
      if (statusCode / 100 == 3) {
        val _ = Try(response.body().close())
        (statusCode, Right(""))
      } else {
        val body = readBoundedBody(response.body())
        (statusCode, body)
      }
    }.toEither.left
      .map(err => ErrorSanitizer.sanitizeThrowable(err, secrets, "http_request_failed"))
      .flatMap {
        case (statusCode, Right(body)) => Right((statusCode, body))
        case (_, Left(sizeError))      => Left(sizeError)
      }

  private def readBoundedBody(stream: InputStream): Either[String, String] =
    try {
      val out = new ByteArrayOutputStream()
      val buffer = new Array[Byte](4096)
      var total = 0
      var read = stream.read(buffer)
      while (read != -1) {
        total += read
        if (total > MaxResponseBytes) return Left("response_body_too_large")
        out.write(buffer, 0, read)
        read = stream.read(buffer)
      }
      Right(new String(out.toByteArray, StandardCharsets.UTF_8))
    } finally stream.close()

  def safeJsonObjectBody(body: String): String = {
    val trimmed = Option(body).map(_.trim).getOrElse("")
    SnapshotCodec.parseObject(trimmed) match {
      case Right(_) => trimmed
      case Left(_) =>
        SnapshotCodec.render(
          JsonValue.obj(
            "raw_truncated" -> JsonValue.JsString(
              ErrorSanitizer.sanitizeMessage(trimmed, fallback = "")
            )
          )
        )
    }
  }

  private def triggerPayload(row: WorkflowTriggerRow): String = {
    val technicianName = row.technicianName.getOrElse("")
    s"""{"trigger_data":{"approval_id":"${row.approvalId}","tenant_id":"${row.tenantId}","assignment_id":"${row.assignmentId}","plan_id":"${row.planId}","reason":"${escapeJson(
        row.reason
      )}","job_external_ref":"${escapeJson(row.jobExternalRef)}","technician_name":"${escapeJson(
        technicianName
      )}","request_payload":${row.requestPayload}}}"""
  }

  private def update(db: Connection, sql: String, params: Any*): Int = {
    val statement = db.prepareStatement(sql)
    try {
      params.zipWithIndex.foreach { case (value, index) => statement.setObject(index + 1, value) }
      statement.executeUpdate()
    } finally statement.close()
  }

  private def extractJsonString(body: String, key: String): Option[String] = {
    val pattern =
      ("\\\"" + java.util.regex.Pattern.quote(key) + "\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").r
    pattern.findFirstMatchIn(body).map(_.group(1))
  }

  private def encodePath(value: String): String =
    java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)

  private def escapeJson(value: String): String =
    Option(value)
      .getOrElse("")
      .flatMap {
        case '"'                    => "\\\""
        case '\\'                   => "\\\\"
        case '\b'                   => "\\b"
        case '\f'                   => "\\f"
        case '\n'                   => "\\n"
        case '\r'                   => "\\r"
        case '\t'                   => "\\t"
        case char if char.isControl => f"\\u${char.toInt}%04x"
        case char                   => char.toString
      }
}
