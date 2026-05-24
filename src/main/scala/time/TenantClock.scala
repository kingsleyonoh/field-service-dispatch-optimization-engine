package time

import auth.TenantContext

import java.time.{Clock, ZonedDateTime, ZoneId}

final class TenantClock private (clock: Clock) {
  def now(context: TenantContext): ZonedDateTime =
    ZonedDateTime.now(clock).withZoneSameInstant(zoneFor(context))

  def zoneFor(context: TenantContext): ZoneId = context.identity.timezone
}

object TenantClock {
  def apply(clock: Clock = Clock.systemUTC()): TenantClock = new TenantClock(clock)
}
