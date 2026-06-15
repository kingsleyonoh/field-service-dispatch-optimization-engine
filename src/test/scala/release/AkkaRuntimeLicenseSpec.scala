package release

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{Files, Path}

class AkkaRuntimeLicenseSpec extends AnyWordSpec with Matchers {
  "Runtime dependencies" should {
    "use Apache-era Akka artifacts that do not require commercial license keys" in {
      val build = Files.readString(Path.of("build.sbt"))
      build should include("\"akka-actor-typed\" % \"2.6.")
      build should include("\"akka-stream\" % \"2.6.")
      build should include("\"akka-http\" % \"10.2.")
      build should not include "\"akka-actor-typed\" % \"2.8."
      build should not include "\"akka-stream\" % \"2.8."
      build should not include "\"akka-http\" % \"10.5."
      build.toLowerCase should not include "akka.license"
    }
  }
}
