package auth

import java.time.Instant

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SecuritySpec extends AnyWordSpec with Matchers {
  "SimpleJson form parsing" should {
    "parse numeric fields from URL-encoded UI form bodies" in {
      SimpleJson.longField(
        "duration_minutes=75&max_daily_minutes=420",
        "duration_minutes"
      ) shouldBe Some(75L)
      SimpleJson.longField(
        "duration_minutes=75&max_daily_minutes=420",
        "max_daily_minutes"
      ) shouldBe Some(420L)
    }
  }

  "Security JWT handling" should {
    "include and enforce token expiry" in {
      val issuedAt = Instant.parse("2026-05-24T12:00:00Z")
      val token = Security.issueJwt(
        tenantId = "11111111-1111-1111-1111-111111111111",
        userId = "22222222-2222-2222-2222-222222222222",
        role = TenantRole.Dispatcher,
        secret = "test-secret-with-enough-entropy",
        issuedAt = issuedAt,
        ttlSeconds = 60
      )

      val validClaims = Security.verifyJwt(
        token,
        "test-secret-with-enough-entropy",
        now = issuedAt.plusSeconds(59)
      )
      validClaims.map(_.tenantId) shouldBe Some("11111111-1111-1111-1111-111111111111")
      validClaims.map(_.expiresAtEpochSeconds) shouldBe Some(
        issuedAt.plusSeconds(60).getEpochSecond
      )

      Security.verifyJwt(
        token,
        "test-secret-with-enough-entropy",
        now = issuedAt.plusSeconds(60)
      ) shouldBe None
    }
  }
}
