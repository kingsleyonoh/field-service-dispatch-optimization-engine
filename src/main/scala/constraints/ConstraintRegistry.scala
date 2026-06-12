package constraints

object ConstraintRegistry {
  val job_repair_requires_electrical = "job_repair_requires_electrical"
  val job_repair_requires_hvac = "job_repair_requires_hvac"
  val job_repair_requires_solar = "job_repair_requires_solar"
  val job_repair_requires_telecom = "job_repair_requires_telecom"

  val job_install_requires_electrical = "job_install_requires_electrical"
  val job_install_requires_hvac = "job_install_requires_hvac"
  val job_install_requires_solar = "job_install_requires_solar"
  val job_install_requires_telecom = "job_install_requires_telecom"
  val job_install_requires_two_person = "job_install_requires_two_person"

  val job_inspection_requires_electrical = "job_inspection_requires_electrical"
  val job_inspection_requires_hvac = "job_inspection_requires_hvac"
  val job_inspection_requires_solar = "job_inspection_requires_solar"
  val job_inspection_requires_telecom = "job_inspection_requires_telecom"

  val job_emergency_callout_requires_electrical = "job_emergency_callout_requires_electrical"
  val job_emergency_callout_requires_hvac = "job_emergency_callout_requires_hvac"
  val job_emergency_callout_requires_solar = "job_emergency_callout_requires_solar"
  val job_emergency_callout_requires_telecom = "job_emergency_callout_requires_telecom"
  val job_emergency_callout_requires_emergency_response =
    "job_emergency_callout_requires_emergency_response"

  val symbols: Set[String] = Set(
    job_repair_requires_electrical,
    job_repair_requires_hvac,
    job_repair_requires_solar,
    job_repair_requires_telecom,
    job_install_requires_electrical,
    job_install_requires_hvac,
    job_install_requires_solar,
    job_install_requires_telecom,
    job_install_requires_two_person,
    job_inspection_requires_electrical,
    job_inspection_requires_hvac,
    job_inspection_requires_solar,
    job_inspection_requires_telecom,
    job_emergency_callout_requires_electrical,
    job_emergency_callout_requires_hvac,
    job_emergency_callout_requires_solar,
    job_emergency_callout_requires_telecom,
    job_emergency_callout_requires_emergency_response
  )
}
