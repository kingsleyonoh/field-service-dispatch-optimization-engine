package auth

import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.{PBEKeySpec, SecretKeySpec}

object Security {
  private val random = SecureRandom()
  private val encoder = Base64.getUrlEncoder.withoutPadding()
  private val decoder = Base64.getUrlDecoder

  def newApiKey(): String = {
    val bytes = Array.ofDim[Byte](32)
    random.nextBytes(bytes)
    s"fsd_${encoder.encodeToString(bytes)}"
  }

  def apiKeyHash(rawApiKey: String, pepper: String): String =
    sha256Hex(s"$pepper:$rawApiKey")

  def passwordHash(password: String): String = {
    val salt = Array.ofDim[Byte](16)
    random.nextBytes(salt)
    val encoded = pbkdf2(password, salt)
    s"pbkdf2_sha256$$120000$$${encoder.encodeToString(salt)}$$${encoder.encodeToString(encoded)}"
  }

  def verifyPassword(password: String, storedHash: String): Boolean =
    storedHash.split("\\$", -1).toList match {
      case "pbkdf2_sha256" :: iterationsRaw :: saltRaw :: hashRaw :: Nil =>
        val iterations = iterationsRaw.toIntOption.getOrElse(0)
        if (iterations != 120000) false
        else {
          val expected = decoder.decode(hashRaw)
          val actual = pbkdf2(password, decoder.decode(saltRaw))
          MessageDigest.isEqual(expected, actual)
        }
      case _ => false
    }

  def issueJwt(
      tenantId: String,
      userId: String,
      role: TenantRole,
      secret: String,
      issuedAt: Instant = Instant.now(),
      ttlSeconds: Long = 3600
  ): String = {
    val header = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}"
    val iat = issuedAt.getEpochSecond
    val exp = issuedAt.plusSeconds(ttlSeconds).getEpochSecond
    val payload =
      s"{\"tenant_id\":\"$tenantId\",\"user_id\":\"$userId\",\"role\":\"${role.wireValue}\",\"iat\":$iat,\"exp\":$exp}"
    val unsigned = s"${base64(header)}.${base64(payload)}"
    s"$unsigned.${hmac(unsigned, secret)}"
  }

  def verifyJwt(
      token: String,
      secret: String,
      now: Instant = Instant.now()
  ): Option[JwtClaims] =
    token.split("\\.").toList match {
      case header :: payload :: signature :: Nil =>
        val unsigned = s"$header.$payload"
        if (
          !MessageDigest.isEqual(
            signature.getBytes(StandardCharsets.UTF_8),
            hmac(unsigned, secret).getBytes(StandardCharsets.UTF_8)
          )
        ) None
        else {
          val json = String(decoder.decode(payload), StandardCharsets.UTF_8)
          for {
            tenantId <- SimpleJson.field(json, "tenant_id")
            userId <- SimpleJson.field(json, "user_id")
            role <- SimpleJson.field(json, "role").flatMap(TenantRole.fromString)
            issuedAt <- SimpleJson.longField(json, "iat")
            expiresAt <- SimpleJson.longField(json, "exp") if now.getEpochSecond < expiresAt
          } yield JwtClaims(tenantId, userId, role, issuedAt, expiresAt)
        }
      case _ => None
    }

  private def pbkdf2(password: String, salt: Array[Byte]): Array[Byte] = {
    val spec = PBEKeySpec(password.toCharArray, salt, 120000, 256)
    try SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded
    finally spec.clearPassword()
  }

  private def sha256Hex(value: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(value.getBytes(StandardCharsets.UTF_8))
      .map("%02x".format(_))
      .mkString

  private def base64(value: String): String =
    encoder.encodeToString(value.getBytes(StandardCharsets.UTF_8))

  private def hmac(value: String, secret: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    encoder.encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)))
  }
}

final case class JwtClaims(
    tenantId: String,
    userId: String,
    role: TenantRole,
    issuedAtEpochSeconds: Long,
    expiresAtEpochSeconds: Long
)

object SimpleJson {
  def field(body: String, key: String): Option[String] = {
    val pattern = ("\\\"" + java.util.regex.Pattern.quote(
      key
    ) + "\\\"\\s*:\\s*\\\"((?:[^\\\"\\\\]|\\\\.)*)\\\"").r
    pattern.findFirstMatchIn(body).map(m => unescape(m.group(1)))
  }

  def longField(body: String, key: String): Option[Long] = {
    val pattern = ("\\\"" + java.util.regex.Pattern.quote(key) + "\\\"\\s*:\\s*(-?\\d+)").r
    pattern.findFirstMatchIn(body).flatMap(m => m.group(1).toLongOption)
  }

  private def unescape(value: String): String =
    value
      .replace("\\\"", "\"")
      .replace("\\\\", "\\")
      .replace("\\n", "\n")
      .replace("\\r", "\r")
      .replace("\\t", "\t")
}
