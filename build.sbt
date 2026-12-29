import sbt.Keys._

ThisBuild / scalaVersion := "3.6.4"
ThisBuild / organization := "com.kingsleyonoh"
ThisBuild / version := "0.1.0-SNAPSHOT"

lazy val IntegrationTest = config("it") extend Test

lazy val root = (project in file("."))
  .configs(IntegrationTest)
  .settings(Defaults.itSettings)
  .settings(
    name := "field-service-dispatch-optimization-engine",
    semanticdbEnabled := true,
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Wunused:all",
      "-Wvalue-discard"
    ),
    libraryDependencies ++= Seq(
      ("com.typesafe.akka" %% "akka-actor-typed" % "2.6.21").cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-stream" % "2.6.21").cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-http" % "10.2.10").cross(CrossVersion.for3Use2_13),
      "com.typesafe" % "config" % "1.4.3",
      "ch.qos.logback" % "logback-classic" % "1.5.18",
      "org.postgresql" % "postgresql" % "42.7.5",
      "com.zaxxer" % "HikariCP" % "6.2.1",
      "dev.profunktor" %% "redis4cats-effects" % "1.7.2",
      "com.google.ortools" % "ortools-java" % "9.11.4210",
      "org.scalatest" %% "scalatest" % "3.2.19" % "test,it",
      "org.scalameta" %% "munit" % "1.1.0" % Test,
      ("com.typesafe.akka" %% "akka-http-testkit" % "10.2.10" % Test)
        .cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-testkit" % "2.6.21" % Test).cross(CrossVersion.for3Use2_13),
      "org.testcontainers" % "testcontainers" % "1.20.6",
      "org.testcontainers" % "postgresql" % "1.20.6"
    ),
    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-l", "integration"),
    IntegrationTest / fork := true,
    IntegrationTest / parallelExecution := false,
    Compile / run / fork := true,
    Compile / run / mainClass := Some("Main"),
    assembly / mainClass := Some("Main"),
    assembly / assemblyMergeStrategy := {
      // module-info.class is emitted by several Java 9+ dependencies with incompatible contents.
      case PathList("module-info.class") => MergeStrategy.discard
      // META-INF/versions/9/module-info.class is also duplicated across multi-release jars.
      case PathList("META-INF", "versions", "9", "module-info.class") => MergeStrategy.discard
      // META-INF/io.netty.versions.properties is duplicated by Netty modules in Akka HTTP's graph.
      case PathList("META-INF", "io.netty.versions.properties") => MergeStrategy.first
      // Protobuf source schemas are duplicated between ortools (protobuf-java) and akka-protobuf-v3.
      case PathList("google", "protobuf", xs @ _*) if xs.lastOption.exists(_.endsWith(".proto")) =>
        MergeStrategy.discard
      case path => (assembly / assemblyMergeStrategy).value(path)
    }
  )
