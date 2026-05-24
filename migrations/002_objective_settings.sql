create table if not exists objective_settings (
  id uuid primary key,
  tenant_id uuid not null references tenants(id),
  weights jsonb not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (tenant_id),
  unique (tenant_id, id)
);

create index if not exists idx_objective_settings_tenant on objective_settings (tenant_id);
