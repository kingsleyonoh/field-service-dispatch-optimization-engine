package db

import app.AppConfig
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

import scala.collection.concurrent.TrieMap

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
