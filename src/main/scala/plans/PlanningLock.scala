package plans

import java.net.{InetSocketAddress, Socket, URI}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}
import java.util.UUID
import scala.util.control.NonFatal

enum PlanningLockBackend(val wireValue: String) {
  case Redis extends PlanningLockBackend("redis")
  case DbAdvisoryFallback extends PlanningLockBackend("db_advisory_fallback")
}

final case class PlanningLockOutcome(
    acquired: Boolean,
    backend: PlanningLockBackend,
    standaloneMode: Boolean,
    key: String
)

final case class PlanningLock(redisUrl: String, client: RedisLockClient = RedisSocketLockClient()) {
  def acquire(
      tenantId: String,
      planningWindowStart: Instant,
      planningWindowEnd: Instant
  ): PlanningLockOutcome = {
    val lockKey = PlanningLock.key(tenantId, planningWindowStart, planningWindowEnd)
    val ttl =
      Duration.between(planningWindowStart, planningWindowEnd).getSeconds.max(60L).min(86400L)
    client.setNxEx(redisUrl, lockKey, UUID.randomUUID().toString, ttl) match {
      case RedisSetResult.Acquired =>
        PlanningLockOutcome(true, PlanningLockBackend.Redis, standaloneMode = false, lockKey)
      case RedisSetResult.NotAcquired | RedisSetResult.Unavailable =>
        PlanningLockOutcome(
          true,
          PlanningLockBackend.DbAdvisoryFallback,
          standaloneMode = true,
          lockKey
        )
    }
  }
}

object PlanningLock {
  def redisFirst(redisUrl: String): PlanningLock = PlanningLock(redisUrl)
  def key(tenantId: String, planningWindowStart: Instant, planningWindowEnd: Instant): String =
    s"plan-lock:$tenantId:${planningWindowStart.toString}:${planningWindowEnd.toString}"
}

enum RedisSetResult {
  case Acquired, NotAcquired, Unavailable
}

trait RedisLockClient {
  def setNxEx(redisUrl: String, key: String, value: String, ttlSeconds: Long): RedisSetResult
}

final case class RedisSocketLockClient(
    connectTimeoutMillis: Int = 500,
    readTimeoutMillis: Int = 500
) extends RedisLockClient {
  override def setNxEx(
      redisUrl: String,
      key: String,
      value: String,
      ttlSeconds: Long
  ): RedisSetResult =
    try {
      val uri = URI.create(redisUrl)
      if (uri.getScheme != "redis") return RedisSetResult.Unavailable
      val socket = new Socket()
      try {
        socket.connect(
          InetSocketAddress(uri.getHost, Option(uri.getPort).filter(_ > 0).getOrElse(6379)),
          connectTimeoutMillis
        )
        socket.setSoTimeout(readTimeoutMillis)
        val out = socket.getOutputStream
        val authenticated = passwordFrom(uri).forall { password =>
          out.write(resp(Seq("AUTH", password)))
          out.flush()
          readLine(socket).startsWith("+OK")
        }
        if (!authenticated) RedisSetResult.Unavailable
        else {
          out.write(resp(Seq("SET", key, value, "NX", "EX", ttlSeconds.toString)))
          out.flush()
          readLine(socket) match {
            case line if line.startsWith("+OK") => RedisSetResult.Acquired
            case line if line.startsWith("$-1") => RedisSetResult.NotAcquired
            case _                              => RedisSetResult.Unavailable
          }
        }
      } finally socket.close()
    } catch {
      case NonFatal(_) => RedisSetResult.Unavailable
    }

  private def passwordFrom(uri: URI): Option[String] =
    Option(uri.getUserInfo)
      .flatMap { userInfo =>
        val parts = userInfo.split(":", 2)
        if (parts.length == 2) Some(parts(1)) else Some(parts(0))
      }
      .filter(_.nonEmpty)

  private def resp(parts: Seq[String]): Array[Byte] = {
    val payload = parts
      .map(part => s"$${part.getBytes(StandardCharsets.UTF_8).length}\r\n$part\r\n")
      .mkString(s"*${parts.length}\r\n", "", "")
    payload.getBytes(StandardCharsets.UTF_8)
  }

  private def readLine(socket: Socket): String = {
    val input = socket.getInputStream
    val buffer = StringBuilder()
    var previous = -1
    var current = input.read()
    while (current != -1 && !(previous == '\r' && current == '\n')) {
      buffer.append(current.toChar)
      previous = current
      current = input.read()
    }
    buffer.toString()
  }
}
