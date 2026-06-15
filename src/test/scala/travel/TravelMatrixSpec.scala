package travel

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.{Duration, Instant}

class TravelMatrixSpec extends AnyWordSpec with Matchers {
  "TravelMatrix" should {
    "prefer explicit tenant travel entries before geographic fallback" in {
      val matrix = TravelMatrix(
        explicitEntries = Seq(
          TravelMatrixEntry(
            originKey = "TECH-A-home",
            destinationKey = "JOB-1",
            travelMinutes = 12,
            distanceKm = Some(BigDecimal("8.40")),
            source = TravelSource.Csv,
            observedAt = Instant.parse("2026-06-01T08:00:00Z")
          )
        )
      )

      val result = matrix.lookup(
        originKey = "TECH-A-home",
        destinationKey = "JOB-1",
        origin = TravelPoint(51.5074, -0.1278),
        destination = TravelPoint(55.9533, -3.1883)
      )

      result.leg.travelMinutes shouldBe 12
      result.leg.source shouldBe TravelSource.Csv
      result.leg.distanceKm shouldBe Some(BigDecimal("8.40"))
      result.warnings shouldBe empty
    }

    "emit an explicit fallback warning when no matrix entry exists" in {
      val matrix = TravelMatrix(explicitEntries = Seq.empty, averageSpeedKph = BigDecimal(60))

      val result = matrix.lookup(
        originKey = "TECH-A-home",
        destinationKey = "JOB-404",
        origin = TravelPoint(51.5074, -0.1278),
        destination = TravelPoint(51.5174, -0.1278)
      )

      result.leg.source shouldBe TravelSource.FallbackHaversine
      result.leg.travelMinutes should be > 0
      result.warnings.map(_.code) should contain("fallback_haversine")
      result.warnings.head.message should include("TECH-A-home")
      result.warnings.head.message should include("JOB-404")
    }

    "keep plain lookup clock-free unless the caller supplies an as-of instant" in {
      val matrix = TravelMatrix(
        explicitEntries = Seq(
          TravelMatrixEntry(
            originKey = "TECH-A-home",
            destinationKey = "JOB-CLOCK-FREE",
            travelMinutes = 18,
            distanceKm = Some(BigDecimal("12.30")),
            source = TravelSource.Csv,
            observedAt = Instant.parse("2026-04-01T08:00:00Z")
          )
        ),
        maxEntryAge = Some(Duration.ofDays(1))
      )

      val result = matrix.lookup(
        originKey = "TECH-A-home",
        destinationKey = "JOB-CLOCK-FREE",
        origin = TravelPoint(51.5074, -0.1278),
        destination = TravelPoint(51.5174, -0.1278)
      )

      result.leg.source shouldBe TravelSource.Csv
      result.warnings shouldBe empty
    }

    "warn when an explicit travel entry is stale without hiding the entry" in {
      val matrix = TravelMatrix(
        explicitEntries = Seq(
          TravelMatrixEntry(
            originKey = "TECH-A-home",
            destinationKey = "JOB-STALE",
            travelMinutes = 18,
            distanceKm = Some(BigDecimal("12.30")),
            source = TravelSource.Csv,
            observedAt = Instant.parse("2026-04-01T08:00:00Z")
          )
        ),
        maxEntryAge = Some(Duration.ofDays(30))
      )

      val result = matrix.lookupAt(
        asOf = Instant.parse("2026-06-01T08:00:00Z"),
        originKey = "TECH-A-home",
        destinationKey = "JOB-STALE",
        origin = TravelPoint(51.5074, -0.1278),
        destination = TravelPoint(51.5174, -0.1278)
      )

      result.leg.travelMinutes shouldBe 18
      result.leg.source shouldBe TravelSource.Csv
      result.warnings.map(_.code) should contain("stale_travel_entry")
      result.warnings.head.message should include("2026-04-01T08:00:00Z")
    }
  }
}
