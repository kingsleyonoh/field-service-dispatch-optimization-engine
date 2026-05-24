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
  updated_at timestamptz not null default now()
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
