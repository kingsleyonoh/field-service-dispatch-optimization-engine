package app

import db.ConnectionProvider

import java.sql.Connection
import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService, Future}

/** Dedicated bounded daemon thread pool for blocking JDBC, OR-Tools, and HTTP I/O so blocking
  * operations never run on Akka HTTP's default dispatcher.
  */
object BlockingExecutionContext {
  private val threadIndex = new AtomicInteger(1)
  private val poolSize: Int =
    math.max(4, math.min(32, Runtime.getRuntime.availableProcessors() * 2))

  private val threadFactory: ThreadFactory = (runnable: Runnable) => {
    val thread = new Thread(runnable, s"dispatch-blocking-io-${threadIndex.getAndIncrement()}")
    thread.setDaemon(true)
    thread
  }

  val ec: ExecutionContextExecutorService =
    ExecutionContext.fromExecutorService(Executors.newFixedThreadPool(poolSize, threadFactory))

  def run[A](block: => A): Future[A] = Future(block)(ec)

  def withConnection[A](provider: ConnectionProvider)(block: Connection => A): Future[A] =
    run(provider.withConnection(block))
}
