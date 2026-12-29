package db

import app.AppConfig
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

import java.sql.Connection
import javax.sql.DataSource
import scala.collection.concurrent.TrieMap
import scala.util.Try

trait ConnectionProvider {
  def withConnection[A](block: Connection => A): A
}

object ConnectionProvider {
  def fromConnection(db: Connection): ConnectionProvider = new ConnectionProvider {
    override def withConnection[A](block: Connection => A): A = block(db)
  }

  def fromDataSource(dataSource: DataSource): ConnectionProvider = new ConnectionProvider {
    override def withConnection[A](block: Connection => A): A = {
      val connection = dataSource.getConnection()
      try block(connection)
      finally { val _ = Try(connection.close()) }
    }
  }
}

object Pool {
  private val cachedPools = TrieMap.empty[String, HikariDataSource]

  def hikariConfig(config: AppConfig, poolName: String = "field-dispatch-db"): HikariConfig = {
    val hikari = HikariConfig()
    hikari.setJdbcUrl(config.databaseUrl)
    hikari.setPoolName(poolName)
    hikari.setMaximumPoolSize(10)
    hikari.setMinimumIdle(1)
    hikari.setConnectionTimeout(10000)
    hikari.setValidationTimeout(5000)
    hikari.setLeakDetectionThreshold(30000)
    hikari
  }

  def validated(config: AppConfig): Either[String, HikariConfig] =
    if (config.databaseUrl.startsWith("jdbc:postgresql://")) Right(hikariConfig(config))
    else Left("DATABASE_URL must be a JDBC URL beginning with jdbc:postgresql://")

  def dataSource(config: AppConfig): Either[String, HikariDataSource] =
    validated(config).map { hikari =>
      cachedPools.getOrElseUpdate(config.databaseUrl, HikariDataSource(hikari))
    }

  def closeAll(): Unit =
    cachedPools.values.foreach(_.close())
}
