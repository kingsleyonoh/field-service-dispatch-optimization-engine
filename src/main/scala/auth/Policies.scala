package auth

enum DispatchResource(val wireValue: String) {
  case Jobs extends DispatchResource("jobs")
  case Technicians extends DispatchResource("technicians")
  case Plans extends DispatchResource("plans")
  case Overrides extends DispatchResource("overrides")
  case ObjectiveSettings extends DispatchResource("objective_settings")
  case AuditLogs extends DispatchResource("audit_logs")
}

enum PolicyAction(val wireValue: String) {
  case Read extends PolicyAction("read")
  case Manage extends PolicyAction("manage")
  case Approve extends PolicyAction("approve")
}

object Policies {
  val can_admin_manage_jobs = true
  val can_admin_manage_technicians = true
  val can_admin_manage_plans = true
  val can_admin_manage_overrides = true
  val can_admin_manage_objective_settings = true
  val can_admin_read_audit_logs = true

  val can_dispatcher_manage_jobs = true
  val can_dispatcher_read_technicians = true
  val can_dispatcher_manage_plans = true
  val can_dispatcher_manage_overrides = true
  val can_dispatcher_read_audit_logs = true

  val can_supervisor_read_jobs = true
  val can_supervisor_read_technicians = true
  val can_supervisor_approve_plans = true
  val can_supervisor_manage_overrides = true
  val can_supervisor_read_objective_settings = true
  val can_supervisor_read_audit_logs = true

  val can_auditor_read_jobs = true
  val can_auditor_read_technicians = true
  val can_auditor_read_plans = true
  val can_auditor_read_overrides = true
  val can_auditor_read_audit_logs = true

  def can(role: TenantRole, action: PolicyAction, resource: DispatchResource): Boolean =
    role match {
      case TenantRole.Admin =>
        resource match {
          case DispatchResource.AuditLogs =>
            action == PolicyAction.Read || action == PolicyAction.Manage
          case DispatchResource.Plans =>
            action == PolicyAction.Manage || action == PolicyAction.Read || action == PolicyAction.Approve
          case _ => action == PolicyAction.Manage || action == PolicyAction.Read
        }
      case TenantRole.Dispatcher => dispatcherCan(action, resource)
      case TenantRole.Supervisor => supervisorCan(action, resource)
      case TenantRole.Auditor    => auditorCan(action, resource)
      case TenantRole.System     => false
    }

  private def dispatcherCan(action: PolicyAction, resource: DispatchResource): Boolean =
    (action, resource) match {
      case (PolicyAction.Manage | PolicyAction.Read, DispatchResource.Jobs)      => true
      case (PolicyAction.Read, DispatchResource.Technicians)                     => true
      case (PolicyAction.Manage | PolicyAction.Read, DispatchResource.Plans)     => true
      case (PolicyAction.Manage | PolicyAction.Read, DispatchResource.Overrides) => true
      case (PolicyAction.Read, DispatchResource.AuditLogs)                       => true
      case _                                                                     => false
    }

  private def supervisorCan(action: PolicyAction, resource: DispatchResource): Boolean =
    (action, resource) match {
      case (PolicyAction.Read, DispatchResource.Jobs)                            => true
      case (PolicyAction.Read, DispatchResource.Technicians)                     => true
      case (PolicyAction.Approve | PolicyAction.Read, DispatchResource.Plans)    => true
      case (PolicyAction.Manage | PolicyAction.Read, DispatchResource.Overrides) => true
      case (PolicyAction.Read, DispatchResource.ObjectiveSettings)               => true
      case (PolicyAction.Read, DispatchResource.AuditLogs)                       => true
      case _                                                                     => false
    }

  private def auditorCan(action: PolicyAction, resource: DispatchResource): Boolean =
    action == PolicyAction.Read && Set(
      DispatchResource.Jobs,
      DispatchResource.Technicians,
      DispatchResource.Plans,
      DispatchResource.Overrides,
      DispatchResource.AuditLogs
    ).contains(resource)
}
