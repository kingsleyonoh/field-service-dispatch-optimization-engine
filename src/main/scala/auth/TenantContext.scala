package auth

import json.{JsonValue, SnapshotCodec}

import java.time.ZoneId

enum TenantRole(val wireValue: String) {
  case Admin extends TenantRole("admin")
  case Dispatcher extends TenantRole("dispatcher")
  case Supervisor extends TenantRole("supervisor")
  case Auditor extends TenantRole("auditor")
  case System extends TenantRole("system")
}

object TenantRole {
  def fromString(value: String): Option[TenantRole] =
    TenantRole.values.find(_.wireValue == value)
}

final case class TenantPrincipal(userId: String, role: TenantRole)

final case class TenantIdentity(
    legalName: String,
    fullLegalName: String,
    displayName: String,
    address: Map[String, String],
    registration: Map[String, String],
    contact: Map[String, String],
    wordmark: Option[String],
    brandColor: Option[String],
    timezone: ZoneId
) {
  def snapshot: JsonValue.JsObject = JsonValue.obj(
    "legal_name" -> JsonValue.JsString(legalName),
    "full_legal_name" -> JsonValue.JsString(fullLegalName),
    "display_name" -> JsonValue.JsString(displayName),
    "address" -> SnapshotCodec.stringMap(address),
    "registration" -> SnapshotCodec.stringMap(registration),
    "contact" -> SnapshotCodec.stringMap(contact),
    "wordmark" -> wordmark.map(JsonValue.JsString.apply).getOrElse(JsonValue.JsNull),
    "brand_color" -> brandColor.map(JsonValue.JsString.apply).getOrElse(JsonValue.JsNull),
    "timezone" -> JsonValue.JsString(timezone.getId)
  )
}

object TenantIdentity {
  def minimal(legalName: String, displayName: String, timezone: ZoneId): TenantIdentity =
    TenantIdentity(
      legalName = legalName,
      fullLegalName = legalName,
      displayName = displayName,
      address = Map.empty,
      registration = Map.empty,
      contact = Map.empty,
      wordmark = None,
      brandColor = None,
      timezone = timezone
    )
}

final case class TenantContext(
    tenantId: String,
    principal: TenantPrincipal,
    identity: TenantIdentity
) {
  def tenantSnapshot: JsonValue.JsObject =
    JsonValue.JsObject(identity.snapshot.fields + ("tenant_id" -> JsonValue.JsString(tenantId)))
}

object TenantContext {
  def system(tenantId: String, identity: TenantIdentity): TenantContext =
    TenantContext(tenantId, TenantPrincipal("system", TenantRole.System), identity)
}
