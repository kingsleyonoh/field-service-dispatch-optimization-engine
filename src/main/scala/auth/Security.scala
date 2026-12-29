package auth

import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.{PBEKeySpec, SecretKeySpec}
import scala.util.Try

object Security {
  val MaxPasswordLength = 1024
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
    require(
      password != null && password.length <= MaxPasswordLength,
      s"Password length must not exceed $MaxPasswordLength characters"
    )
    val salt = Array.ofDim[Byte](16)
    random.nextBytes(salt)
    val encoded = pbkdf2(password, salt)
    s"pbkdf2_sha256$$120000$$${encoder.encodeToString(salt)}$$${encoder.encodeToString(encoded)}"
  }

  def verifyPassword(password: String, storedHash: String): Boolean =
    if (password == null || password.length > MaxPasswordLength || storedHash == null) false
    else
      storedHash.split("\\$", -1).toList match {
        case "pbkdf2_sha256" :: iterationsRaw :: saltRaw :: hashRaw :: Nil =>
          val iterations = iterationsRaw.toIntOption.getOrElse(0)
          if (iterations != 120000) false
          else
            (for {
              expected <- Try(decoder.decode(hashRaw)).toOption
              salt <- Try(decoder.decode(saltRaw)).toOption
            } yield MessageDigest.isEqual(expected, pbkdf2(password, salt))).getOrElse(false)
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
          Try(String(decoder.decode(payload), StandardCharsets.UTF_8)).toOption.flatMap { json =>
            for {
              tenantId <- SimpleJson.field(json, "tenant_id")
              userId <- SimpleJson.field(json, "user_id")
              role <- SimpleJson.field(json, "role").flatMap(TenantRole.fromString)
              issuedAt <- SimpleJson.longField(json, "iat")
              expiresAt <- SimpleJson.longField(json, "exp") if now.getEpochSecond < expiresAt
            } yield JwtClaims(tenantId, userId, role, issuedAt, expiresAt)
          }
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
  def field(body: String, key: String): Option[String] =
    jsonField(body, key).orElse(formField(body, key))

  private def jsonField(body: String, key: String): Option[String] = {
    val marker = "\"" + key + "\""
    val keyIndex = body.indexOf(marker)
    if (keyIndex < 0) None
    else {
      val colonIndex = body.indexOf(':', keyIndex + marker.length)
      val quoteIndex = if (colonIndex < 0) -1 else body.indexOf('"', colonIndex + 1)
      if (quoteIndex < 0) None
      else {
        val value = StringBuilder()
        var index = quoteIndex + 1
        var escaped = false
        var done = false
        while (index < body.length && !done) {
          val char = body.charAt(index)
          if (escaped) {
            value.append(92.toChar).append(char)
            escaped = false
          } else if (char == 92.toChar) escaped = true
          else if (char == '"') done = true
          else value.append(char)
          index += 1
        }
        Option.when(done)(unescape(value.toString))
      }
    }
  }

  private def formField(body: String, key: String): Option[String] =
    body
      .split("&")
      .toVector
      .flatMap { pair =>
        pair.split("=", 2).toList match {
          case rawKey :: rawValue :: Nil => Some(decode(rawKey) -> decode(rawValue))
          case rawKey :: Nil             => Some(decode(rawKey) -> "")
          case _                         => None
        }
      }
      .collectFirst { case (`key`, value) => value }

  private def decode(value: String): String =
    java.net.URLDecoder.decode(value, StandardCharsets.UTF_8)

  def longField(body: String, key: String): Option[Long] =
    formField(body, key)
      .flatMap(_.toLongOption)
      .orElse {
        val marker = "\"" + key + "\""
        val keyIndex = body.indexOf(marker)
        val colonIndex = if (keyIndex < 0) -1 else body.indexOf(':', keyIndex + marker.length)
        if (colonIndex < 0) None
        else {
          val numeric = body
            .substring(colonIndex + 1)
            .trim
            .takeWhile(char => char == '-' || char.isDigit)
          numeric.toLongOption
        }
      }

  private def unescape(value: String): String =
    value
      .replace("\\\"", "\"")
      .replace("\\\\", "\\")
      .replace("\\n", "\n")
      .replace("\\r", "\r")
      .replace("\\t", "\t")
}
