create table if not exists tenants (
  id uuid primary key,
  name text not null,
  api_key_hash text not null unique,
  legal_name text not null,
  full_legal_name text not null,
  display_name text not null,
  address jsonb not null default '{}'::jsonb,
  registration jsonb not null default '{}'::jsonb,
  contact jsonb not null default '{}'::jsonb,
  wordmark text null,
  brand_color text null,
  timezone text not null default 'UTC',
  is_active boolean not null default true,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (name)
);

create index if not exists idx_tenants_is_active on tenants (is_active);

create table if not exists users (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  email text not null,
  password_hash text not null,
  name text not null,
  role text not null check (role in ('admin', 'dispatcher', 'supervisor', 'auditor')),
  is_active boolean not null default true,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, email)
);

create index if not exists idx_users_tenant_role on users (tenant_id, role);
create index if not exists idx_users_tenant_is_active on users (tenant_id, is_active);

create table if not exists technicians (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  external_ref text not null,
  name text not null,
  home_lat numeric(9,6) not null,
  home_lng numeric(9,6) not null,
  max_daily_minutes integer not null default 480,
  overtime_allowed boolean not null default false,
  status text not null check (status in ('active', 'inactive', 'on_leave')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, external_ref)
);

create index if not exists idx_technicians_tenant_status on technicians (tenant_id, status);

create table if not exists skills (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  code text not null,
  name text not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, code)
);

create table if not exists technician_skills (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  technician_id uuid not null,
  skill_id uuid not null,
  level text not null check (level in ('basic', 'certified', 'expert')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, technician_id, skill_id),
  foreign key (tenant_id, technician_id) references technicians(tenant_id, id),
  foreign key (tenant_id, skill_id) references skills(tenant_id, id)
);

create index if not exists idx_technician_skills_tenant_skill on technician_skills (tenant_id, skill_id);

create table if not exists jobs (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  external_ref text not null,
  job_type text not null check (job_type in ('repair', 'install', 'inspection', 'emergency_callout')),
  priority text not null check (priority in ('low', 'normal', 'high', 'emergency')),
  status text not null check (status in ('draft', 'ready', 'queued', 'scheduled', 'dispatched', 'completed', 'cancelled', 'unscheduled', 'failed')),
  lat numeric(9,6) not null,
  lng numeric(9,6) not null,
  duration_minutes integer not null,
  sla_due_at timestamptz not null,
  required_skills jsonb not null default '[]'::jsonb,
  frozen_assignment_id uuid null,
  deferred_reason text null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, external_ref)
);

create index if not exists idx_jobs_tenant_status on jobs (tenant_id, status);
create index if not exists idx_jobs_tenant_sla_due_at on jobs (tenant_id, sla_due_at);
create index if not exists idx_jobs_tenant_job_type on jobs (tenant_id, job_type);

create table if not exists travel_matrix_entries (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  origin_key text not null,
  destination_key text not null,
  travel_minutes integer not null,
  distance_km numeric(10,2) null,
  source text not null check (source in ('csv', 'fallback_haversine', 'manual')),
  observed_at timestamptz not null default now(),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, origin_key, destination_key)
);

create index if not exists idx_travel_matrix_entries_tenant_source on travel_matrix_entries (tenant_id, source);

create table if not exists import_batches (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  kind text not null check (kind in ('technicians', 'skills', 'technician_skills', 'jobs', 'travel_matrix')),
  status text not null check (status in ('queued', 'processing', 'completed', 'completed_with_errors', 'failed')),
  filename text not null,
  row_count integer not null default 0,
  success_count integer not null default 0,
  error_count integer not null default 0,
  error_report jsonb not null default '[]'::jsonb,
  payload_ref text null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id)
);

create index if not exists idx_import_batches_tenant_status on import_batches (tenant_id, status);
create index if not exists idx_import_batches_tenant_kind on import_batches (tenant_id, kind);

create table if not exists dispatch_plans (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  status text not null check (status in ('queued', 'solving', 'ready', 'partially_ready', 'accepted', 'rejected', 'failed', 'cancelled')),
  planning_window_start timestamptz not null,
  planning_window_end timestamptz not null,
  input_snapshot jsonb not null,
  tenant_snapshot jsonb not null,
  objective_weights jsonb not null,
  score_summary jsonb not null default '{}'::jsonb,
  solver_trace jsonb not null default '{}'::jsonb,
  failure_reason text null,
  requested_integrations jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id)
);

create index if not exists idx_dispatch_plans_tenant_status on dispatch_plans (tenant_id, status);
create index if not exists idx_dispatch_plans_tenant_window on dispatch_plans (tenant_id, planning_window_start, planning_window_end);

create table if not exists assignments (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  dispatch_plan_id uuid not null,
  job_id uuid not null,
  technician_id uuid null,
  status text not null check (status in ('recommended', 'accepted', 'rejected', 'dispatched', 'completed', 'cancelled', 'unscheduled', 'approval_pending', 'approval_rejected')),
  scheduled_start timestamptz null,
  scheduled_end timestamptz null,
  travel_minutes integer null,
  cost_components jsonb not null default '{}'::jsonb,
  explanation jsonb not null default '{}'::jsonb,
  lock_version integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, dispatch_plan_id, job_id),
  foreign key (tenant_id, dispatch_plan_id) references dispatch_plans(tenant_id, id),
  foreign key (tenant_id, job_id) references jobs(tenant_id, id),
  foreign key (tenant_id, technician_id) references technicians(tenant_id, id)
);

create index if not exists idx_assignments_tenant_plan on assignments (tenant_id, dispatch_plan_id);
create index if not exists idx_assignments_tenant_technician_start on assignments (tenant_id, technician_id, scheduled_start);

create table if not exists overrides (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  assignment_id uuid not null,
  user_id uuid not null,
  reason_code text not null check (reason_code in ('customer_request', 'technician_preference', 'local_knowledge', 'solver_error', 'overtime_approved', 'other')),
  note text not null,
  previous_state jsonb not null,
  new_state jsonb not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  foreign key (tenant_id, assignment_id) references assignments(tenant_id, id),
  foreign key (tenant_id, user_id) references users(tenant_id, id)
);

create index if not exists idx_overrides_tenant_assignment on overrides (tenant_id, assignment_id);
create index if not exists idx_overrides_tenant_user_created on overrides (tenant_id, user_id, created_at);

create table if not exists approvals (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  assignment_id uuid not null,
  status text not null check (status in ('not_required', 'pending', 'approved', 'rejected', 'expired', 'local_only_failed_to_send')),
  reason text not null check (reason in ('overtime', 'high_cost_replan', 'manual_override')),
  workflow_execution_id text null,
  request_payload jsonb not null,
  response_payload jsonb null,
  requested_at timestamptz not null default now(),
  decided_at timestamptz null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  foreign key (tenant_id, assignment_id) references assignments(tenant_id, id)
);

create index if not exists idx_approvals_tenant_assignment on approvals (tenant_id, assignment_id);
create index if not exists idx_approvals_tenant_status on approvals (tenant_id, status);

create table if not exists replay_runs (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  status text not null check (status in ('queued', 'running', 'completed', 'failed', 'cancelled')),
  window_start timestamptz not null,
  window_end timestamptz not null,
  policy text not null check (policy in ('greedy_baseline', 'optimizer', 'optimizer_without_churn_penalty')),
  input_snapshot jsonb not null,
  metrics jsonb not null default '{}'::jsonb,
  failure_reason text null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id)
);

create index if not exists idx_replay_runs_tenant_status on replay_runs (tenant_id, status);
create index if not exists idx_replay_runs_tenant_window on replay_runs (tenant_id, window_start, window_end);

create table if not exists outbox_events (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  event_type text not null,
  event_id text not null,
  status text not null check (status in ('pending', 'sent', 'failed', 'dead_lettered')),
  payload jsonb not null,
  attempts integer not null default 0,
  next_attempt_at timestamptz null,
  last_error text null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id, id),
  unique (tenant_id, event_id)
);

create index if not exists idx_outbox_events_tenant_status_next_attempt on outbox_events (tenant_id, status, next_attempt_at);
