# CSV Import Formats

Phase 1 CSV imports are tenant-scoped and available through authenticated `POST /api/imports/{kind}` endpoints. Requests may use a tenant `X-API-Key` or a JWT bearer token. Valid rows are imported and invalid rows are reported in the import batch `error_report`; one bad row must not roll back unrelated valid rows.

Configuration defaults:

- `MAX_IMPORT_ROWS=50000`
- `MAX_IMPORT_BODY_BYTES=5242880`
- `AUTO_CREATE_SKILLS=false` — unknown job skills are not silently created; affected jobs are persisted as `draft` with `deferred_reason` and row-level import errors.

## `POST /api/imports/technicians`

Header:

```csv
external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status
```

Rules:

- `external_ref`, `name`, `home_lat`, `home_lng`, and `status` are required.
- `home_lat` must be between `-90` and `90`; `home_lng` must be between `-180` and `180`.
- `max_daily_minutes` is optional and must be positive when present.
- `overtime_allowed` is optional boolean text.
- `status` must be one of `active`, `inactive`, or `on_leave`.
- Duplicate `external_ref` values in the same file are reported; existing tenant rows are upserted by `(tenant_id, external_ref)`.

## `POST /api/imports/skills`

Header:

```csv
code,name
```

Rules:

- `code` and `name` are required.
- Existing tenant rows are upserted by `(tenant_id, code)`.

## `POST /api/imports/technician_skills`

Header:

```csv
technician_external_ref,skill_code,level
```

Rules:

- `technician_external_ref`, `skill_code`, and `level` are required.
- `technician_external_ref` must resolve to a technician owned by the authenticated tenant.
- `skill_code` must resolve to a skill owned by the authenticated tenant.
- `level` must be one of `basic`, `certified`, or `expert`.
- Cross-tenant references fail closed.

## `POST /api/imports/jobs`

Header:

```csv
external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills
```

Rules:

- All header fields are required.
- `lat` must be between `-90` and `90`; `lng` must be between `-180` and `180`.
- `duration_minutes` must be positive.
- `sla_due_at` must be an ISO-8601 instant.
- `job_type` must be one of `repair`, `install`, `inspection`, or `emergency_callout`.
- `priority` must be one of `low`, `normal`, `high`, or `emergency`.
- `status` must be one of `draft`, `ready`, `queued`, `scheduled`, `dispatched`, `completed`, `cancelled`, `unscheduled`, or `failed`.
- `required_skills` is a pipe-separated list such as `electrical|hvac`; unknown tenant skills keep the job out of scheduling by persisting it as `draft` with `deferred_reason`.
- `emergency_callout` rows must include `emergency_response` and non-emergency rows may not require `emergency_response`.
- `install` rows must include `two_person` and non-install rows may not require `two_person`.
- Duplicate `external_ref` values in the same file are reported; existing tenant rows are upserted by `(tenant_id, external_ref)`.

## `POST /api/imports/travel_matrix`

Header:

```csv
origin_key,destination_key,travel_minutes,distance_km,source,observed_at
```

Rules:

- `origin_key`, `destination_key`, `travel_minutes`, and `source` are required.
- `travel_minutes` must be positive.
- `distance_km` is optional and must be non-negative when present.
- `source` must be one of `csv`, `fallback_haversine`, or `manual`.
- `observed_at` is optional and must be an ISO-8601 instant when present.
- Duplicate `origin_key` → `destination_key` routes in the same file are reported; existing tenant rows are upserted by `(tenant_id, origin_key, destination_key)`.
