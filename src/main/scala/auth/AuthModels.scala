package auth

import java.time.ZoneId

final case class TenantRecord(
    id: String,
    name: String,
    legalName: String,
    fullLegalName: String,
    displayName: String,
    contactEmail: String,
    wordmark: Option[String],
    brandColor: Option[String],
    timezone: String,
    isActive: Boolean
) {
  def identity: TenantIdentity = TenantIdentity(
    legalName = legalName,
    fullLegalName = fullLegalName,
    displayName = displayName,
    address = Map.empty,
    registration = Map.empty,
    contact = Map("email" -> contactEmail).filter(_._2.nonEmpty),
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
