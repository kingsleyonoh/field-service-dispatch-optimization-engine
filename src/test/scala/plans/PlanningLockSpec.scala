package plans

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.net.ServerSocket
import java.time.Instant
import scala.concurrent.{Await, Future}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*

class PlanningLockSpec extends AnyWordSpec with Matchers {
  "PlanningLock" should {

    "acquire a live Redis SET NX EX lock over the Redis wire protocol" in {
      val server = new ServerSocket(0)
      val observed = scala.concurrent.Promise[String]()
      val responder = Future {
        val socket = server.accept()
        try {
          val input = socket.getInputStream
          val buffer = new Array[Byte](1024)
          val read = input.read(buffer)
          val request = String(buffer.take(read), java.nio.charset.StandardCharsets.UTF_8)
          observed.success(request)
          socket.getOutputStream.write("+OK\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8))
          socket.getOutputStream.flush()
        } finally socket.close()
      }

      try {
        val lock = PlanningLock.redisFirst(s"redis://127.0.0.1:${server.getLocalPort}")
        val outcome = lock.acquire(
          tenantId = "tenant-a",
          planningWindowStart = Instant.parse("2026-06-01T08:00:00Z"),
          planningWindowEnd = Instant.parse("2026-06-01T18:00:00Z")
        )

        outcome.acquired shouldBe true
        outcome.backend shouldBe PlanningLockBackend.Redis
        outcome.standaloneMode shouldBe false
        val wire = Await.result(observed.future, 2.seconds)
        wire should include("SET")
        wire should include("NX")
        wire should include("EX")
        wire should include(outcome.key)
        Await.result(responder, 2.seconds)
      } finally server.close()
    }

    "fall back to DB advisory locking when the Redis lock backend is unavailable" in {
      val lock = PlanningLock.redisFirst("redis://127.0.0.1:1")

      val outcome = lock.acquire(
        tenantId = "tenant-a",
        planningWindowStart = Instant.parse("2026-06-01T08:00:00Z"),
        planningWindowEnd = Instant.parse("2026-06-01T18:00:00Z")
      )

      outcome.acquired shouldBe true
      outcome.backend shouldBe PlanningLockBackend.DbAdvisoryFallback
      outcome.standaloneMode shouldBe true
      outcome.key should include("tenant-a")
    }
  }
}
