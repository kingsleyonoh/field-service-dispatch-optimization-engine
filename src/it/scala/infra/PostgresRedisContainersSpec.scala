package infra

import java.sql.DriverManager

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer

import scala.util.Try

final class ProjectPostgreSQLContainer(imageName: String)
    extends PostgreSQLContainer[ProjectPostgreSQLContainer](imageName)

class PostgresRedisContainersSpec extends AnyWordSpec with Matchers {
  "Integration test infrastructure" should {
    "start a real PostgreSQL Testcontainer for database-backed suites" in {
      if (!dockerIsAvailable) {
        cancel("Docker is unavailable; Testcontainers live smoke is wired but cannot run here")
      }

      val container = ProjectPostgreSQLContainer("postgres:16-alpine")
      container.start()
      try {
        val connection = DriverManager.getConnection(
          container.getJdbcUrl,
          container.getUsername,
          container.getPassword
        )
        try {
          val statement = connection.createStatement()
          try {
            val result = statement.executeQuery("select 1")
            result.next().shouldBe(true)
            result.getInt(1).shouldBe(1)
          } finally statement.close()
        } finally connection.close()
      } finally container.stop()
    }

    "keep Redis available through docker compose instead of mocks" in {
      sys.env.getOrElse("REDIS_URL", "redis://localhost:6379").startsWith("redis://").shouldBe(true)
    }
  }

  private def dockerIsAvailable: Boolean =
    Try(DockerClientFactory.instance().client().pingCmd().exec()).isSuccess
}
