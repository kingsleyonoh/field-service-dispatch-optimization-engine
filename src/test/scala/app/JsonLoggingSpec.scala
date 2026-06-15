package app

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.Level
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.joran.spi.JoranException
import ch.qos.logback.classic.joran.JoranConfigurator
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.slf4j.MDC

import java.net.URL
import scala.jdk.CollectionConverters.*

class JsonLoggingSpec extends AnyWordSpec with Matchers {
  "production logback config" should {
    "emit JSON log records with tenant/request/plan/replay MDC fields" in {
      val resource = Option(getClass.getClassLoader.getResource("logback.xml"))
        .getOrElse(fail("logback.xml production config is missing"))
      val context = new LoggerContext()
      configure(context, resource)

      val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
      val appender = root.getAppender("STDOUT").asInstanceOf[ConsoleAppender[LoggingEvent]]
      val encoder = appender.getEncoder.asInstanceOf[PatternLayoutEncoder]
      val pattern = encoder.getPattern
      pattern should include("%X{tenant_id")
      pattern should include("%X{request_id")
      pattern should include("%X{plan_id")
      pattern should include("%X{replay_id")

      MDC.put("tenant_id", "tenant-123")
      MDC.put("request_id", "req-456")
      MDC.put("plan_id", "plan-789")
      MDC.put("replay_id", "replay-abc")
      try {
        val event = new LoggingEvent()
        event.setLoggerName("app.JsonLoggingSpec")
        event.setLevel(Level.INFO)
        event.setMessage("solver completed")
        event.setTimeStamp(InstantForLog.fixedEpochMillis)
        event.setMDCPropertyMap(MDC.getCopyOfContextMap.asScala.toMap.asJava)

        val layout = new ch.qos.logback.classic.PatternLayout()
        layout.setContext(context)
        layout.setPattern(pattern)
        layout.start()
        val rendered = layout.doLayout(event)

        rendered.trim should startWith("{")
        rendered should include("\"tenant_id\":\"tenant-123\"")
        rendered should include("\"request_id\":\"req-456\"")
        rendered should include("\"plan_id\":\"plan-789\"")
        rendered should include("\"replay_id\":\"replay-abc\"")
      } finally MDC.clear()
    }
  }

  private def configure(context: LoggerContext, resource: URL): Unit = {
    val configurator = new JoranConfigurator()
    configurator.setContext(context)
    context.reset()
    try configurator.doConfigure(resource)
    catch { case error: JoranException => fail(error) }
  }
}

private object InstantForLog {
  val fixedEpochMillis: Long = 1780300800000L
}
