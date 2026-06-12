package travel

import java.time.{Duration, Instant}
import scala.math.*

final case class TravelPoint(latitude: BigDecimal, longitude: BigDecimal)

enum TravelSource(val wireValue: String) {
  case Csv extends TravelSource("csv")
  case FallbackHaversine extends TravelSource("fallback_haversine")
  case Manual extends TravelSource("manual")
}

final case class TravelMatrixEntry(
    originKey: String,
    destinationKey: String,
    travelMinutes: Int,
    distanceKm: Option[BigDecimal],
    source: TravelSource,
    observedAt: Instant
)

final case class TravelLeg(
    originKey: String,
    destinationKey: String,
    travelMinutes: Int,
    distanceKm: Option[BigDecimal],
    source: TravelSource
)

final case class TravelWarning(
    code: String,
    message: String,
    originKey: String,
    destinationKey: String
)

final case class TravelLookupResult(leg: TravelLeg, warnings: Vector[TravelWarning])

final case class TravelMatrix(
    explicitEntries: Seq[TravelMatrixEntry],
    averageSpeedKph: BigDecimal = BigDecimal(45),
    maxEntryAge: Option[Duration] = Some(Duration.ofDays(30))
) {
  private val explicitByRoute: Map[(String, String), TravelMatrixEntry] =
    explicitEntries.map(entry => (entry.originKey, entry.destinationKey) -> entry).toMap

  def lookup(
      originKey: String,
      destinationKey: String,
      origin: TravelPoint,
      destination: TravelPoint
  ): TravelLookupResult = lookupWithAsOf(None, originKey, destinationKey, origin, destination)

  def lookupAt(
      asOf: Instant,
      originKey: String,
      destinationKey: String,
      origin: TravelPoint,
      destination: TravelPoint
  ): TravelLookupResult = lookupWithAsOf(Some(asOf), originKey, destinationKey, origin, destination)

  private def lookupWithAsOf(
      asOf: Option[Instant],
      originKey: String,
      destinationKey: String,
      origin: TravelPoint,
      destination: TravelPoint
  ): TravelLookupResult =
    explicitByRoute.get((originKey, destinationKey)) match {
      case Some(entry) =>
        TravelLookupResult(
          leg = TravelLeg(
            originKey = originKey,
            destinationKey = destinationKey,
            travelMinutes = entry.travelMinutes,
            distanceKm = entry.distanceKm,
            source = entry.source
          ),
          warnings = asOf.flatMap(staleWarning(entry, _)).toVector
        )
      case None => fallback(originKey, destinationKey, origin, destination)
    }

  private def staleWarning(entry: TravelMatrixEntry, asOf: Instant): Option[TravelWarning] =
    maxEntryAge
      .filter(age => entry.observedAt.plus(age).isBefore(asOf))
      .map(_ =>
        TravelWarning(
          code = "stale_travel_entry",
          message =
            s"Travel matrix entry ${entry.originKey} -> ${entry.destinationKey} observed at ${entry.observedAt} is stale for $asOf",
          originKey = entry.originKey,
          destinationKey = entry.destinationKey
        )
      )

  private def fallback(
      originKey: String,
      destinationKey: String,
      origin: TravelPoint,
      destination: TravelPoint
  ): TravelLookupResult = {
    val distance = haversineKm(origin, destination)
    val minutes = max(1, ceil((distance / averageSpeedKph.toDouble) * 60d).toInt)
    val roundedDistance = BigDecimal(distance).setScale(2, BigDecimal.RoundingMode.HALF_UP)
    TravelLookupResult(
      leg = TravelLeg(
        originKey = originKey,
        destinationKey = destinationKey,
        travelMinutes = minutes,
        distanceKm = Some(roundedDistance),
        source = TravelSource.FallbackHaversine
      ),
      warnings = Vector(
        TravelWarning(
          code = "fallback_haversine",
          message =
            s"No explicit travel matrix entry for $originKey -> $destinationKey; used haversine fallback",
          originKey = originKey,
          destinationKey = destinationKey
        )
      )
    )
  }

  private def haversineKm(origin: TravelPoint, destination: TravelPoint): Double = {
    val earthRadiusKm = 6371.0088d
    val lat1 = toRadians(origin.latitude.toDouble)
    val lat2 = toRadians(destination.latitude.toDouble)
    val deltaLat = toRadians(destination.latitude.toDouble - origin.latitude.toDouble)
    val deltaLng = toRadians(destination.longitude.toDouble - origin.longitude.toDouble)
    val a = pow(sin(deltaLat / 2d), 2d) + cos(lat1) * cos(lat2) * pow(sin(deltaLng / 2d), 2d)
    earthRadiusKm * 2d * atan2(sqrt(a), sqrt(1d - a))
  }
}
