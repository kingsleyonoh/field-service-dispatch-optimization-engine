package auth

import java.time.ZoneId

final case class TenantRecord(
    id: String,
    name: String,
    legalName: String,
    fullLegalName: String,
    displayName: String,
    address: Map[String, String],
    registration: Map[String, String],
    contact: Map[String, String],
    wordmark: Option[String],
    brandColor: Option[String],
    timezone: String,
    isActive: Boolean
) {
  def identity: TenantIdentity = TenantIdentity(
    legalName = legalName,
    fullLegalName = fullLegalName,
    displayName = displayName,
    address = address,
    registration = registration,
    contact = contact,
    wordmark = wordmark,
    brandColor = brandColor,
    timezone = ZoneId.of(timezone)
  )
}

final case class AuthenticatedTenant(tenant: TenantRecord, principal: TenantPrincipal)

private[auth] final case class LoginCandidate(
    userId: String,
    tenantId: String,
    passwordHash: String,
    role: TenantRole,
    userActive: Boolean,
    tenantActive: Boolean
)
