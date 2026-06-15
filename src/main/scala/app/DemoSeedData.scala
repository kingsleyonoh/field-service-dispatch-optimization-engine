package app

object DemoSeedData {
  val tenantName = "demo-dispatch"
  val password = "demo-password-change-me"
  val roles: Vector[String] = Vector("admin", "dispatcher", "supervisor", "auditor")

  val skills: Vector[(String, String)] = Vector(
    "electrical" -> "Electrical",
    "hvac" -> "HVAC",
    "solar" -> "Solar",
    "telecom" -> "Telecom",
    "two_person" -> "Two-person crew",
    "emergency_response" -> "Emergency response"
  )

  val technicians: Vector[(String, String, BigDecimal, BigDecimal, Int, Boolean, String)] = Vector(
    (
      "TECH-DEMO-1",
      "Aisha Khan",
      BigDecimal("51.507400"),
      BigDecimal("-0.127800"),
      480,
      true,
      "active"
    ),
    (
      "TECH-DEMO-2",
      "Mo Patel",
      BigDecimal("51.515000"),
      BigDecimal("-0.100000"),
      420,
      false,
      "active"
    ),
    (
      "TECH-DEMO-3",
      "Leah Smith",
      BigDecimal("51.490000"),
      BigDecimal("-0.080000"),
      480,
      true,
      "active"
    )
  )

  val technicianSkills: Vector[(String, Vector[String])] = Vector(
    "TECH-DEMO-1" -> Vector("electrical", "hvac", "emergency_response"),
    "TECH-DEMO-2" -> Vector("electrical", "telecom"),
    "TECH-DEMO-3" -> Vector("solar", "two_person", "electrical")
  )

  val jobs: Vector[(String, String, String, String, String, String, Int, String, String)] = Vector(
    (
      "JOB-DEMO-1",
      "repair",
      "high",
      "ready",
      "51.509000",
      "-0.118000",
      90,
      "2026-05-25T10:00:00Z",
      "[\"electrical\",\"hvac\"]"
    ),
    (
      "JOB-DEMO-2",
      "emergency_callout",
      "emergency",
      "ready",
      "51.520000",
      "-0.090000",
      60,
      "2026-05-24T14:00:00Z",
      "[\"electrical\",\"emergency_response\"]"
    ),
    (
      "JOB-DEMO-3",
      "install",
      "normal",
      "ready",
      "51.480000",
      "-0.070000",
      180,
      "2026-05-26T12:00:00Z",
      "[\"solar\",\"two_person\"]"
    ),
    (
      "JOB-DEMO-4",
      "inspection",
      "low",
      "ready",
      "51.530000",
      "-0.130000",
      45,
      "2026-05-27T09:00:00Z",
      "[\"telecom\"]"
    )
  )

  val travelEntries: Vector[(String, String, Int, BigDecimal)] = Vector(
    ("TECH-DEMO-1", "JOB-DEMO-1", 18, BigDecimal("6.40")),
    ("TECH-DEMO-1", "JOB-DEMO-2", 21, BigDecimal("8.10")),
    ("TECH-DEMO-2", "JOB-DEMO-4", 16, BigDecimal("5.20")),
    ("TECH-DEMO-3", "JOB-DEMO-3", 25, BigDecimal("9.00"))
  )

  val objectiveWeightsJson =
    "{\"sla_lateness\":100,\"emergency_lateness\":500,\"travel_minutes\":1,\"overtime_minutes\":5,\"travel_minute\":1,\"overtime_minute\":5,\"churn_move\":25}"
}
