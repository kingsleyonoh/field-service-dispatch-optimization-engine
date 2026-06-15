# Field Service Dispatch Optimization Engine — explainable technician-to-job dispatch planning

Built by [Kingsley Onoh](https://kingsleyonoh.com) · Systems Architect

## The Problem

Field-service operators have to assign mobile technicians while juggling skills, geography, SLA clocks, travel time, overtime, and schedule churn. This engine turns that messy board into an explainable plan: why a technician was chosen, why a job was left unscheduled, and what changed after a manual override. The seeded benchmark gate covers 500 jobs across 50 technicians in under 90 seconds, with replay metrics proving the optimizer can cut travel minutes against a greedy baseline.

## Architecture

```mermaid
%%{init: {'theme':'base','themeVariables':{'primaryColor':'#3B82F6','primaryTextColor':'#F0F0F5','primaryBorderColor':'#3B82F6','lineColor':'#3B82F6','secondaryColor':'#141418','tertiaryColor':'#0D0D0F','background':'#0D0D0F','mainBkg':'#141418','nodeBorder':'#3B82F6','clusterBkg':'#0D0D0F','clusterBorder':'#33333F','titleColor':'#F0F0F5','edgeLabelBackground':'#141418'}}}%%
graph TB
    User[Dispatcher / Supervisor / Auditor]
    UI[Server-rendered Dispatch UI]
    API[Akka HTTP API]

    subgraph Core[Planning Core]
        Auth[Tenant Auth + RBAC]
        Imports[CSV Import + Validation]
        Constraints[Deterministic Constraint Builder]
        Solver[OR-Tools SolverAdapter]
        Plans[Plan, Override, Approval Services]
        Replay[Replay + Greedy Baseline]
    end

    Postgres[(PostgreSQL 16)]
    Redis[(Redis Planning Lock)]
    Integrations[Optional Hub + Workflow]

    User --> UI --> API
    API --> Auth
    API --> Imports
    API --> Plans
    API --> Replay
    Imports --> Postgres
    Plans --> Constraints --> Solver --> Plans
    Plans --> Redis
    Plans --> Postgres
    Replay --> Constraints
    Replay --> Postgres
    Plans --> Integrations
```

## Key Decisions

- I chose a vendor-neutral `SolverAdapter` over calling OR-Tools from domain code because replay, timeout handling, and deterministic fallback stay testable when the native solver is unavailable.
- I chose tenant-scoped SQL tables over shared global planning state because every API and UI path has to fail closed across operators.
- I chose persisted explanations over transient solver logs because dispatchers need to inspect rejected technicians, binding constraints, and cost components after the plan has been accepted or overridden.
- I chose Redis planning locks with a PostgreSQL advisory fallback over an in-memory mutex because a dispatch solve must stay safe across processes while still running in standalone local mode.
- I chose server-rendered operational pages over a SPA because the product is a dense internal board, and the real complexity belongs in constraints, replay, and audit history.

## Setup

### Prerequisites

- JDK 21
- sbt 1.x
- Scala 3.6.4, resolved by `build.sbt`
- Docker with Compose
- PostgreSQL 16 and Redis 7, started through `docker-compose.yml`
- Node 22 for Playwright E2E tests

### Installation

```bash
git clone https://github.com/kingsleyonoh/field-service-dispatch-optimization-engine.git
cd field-service-dispatch-optimization-engine
npm install
```

sbt downloads Scala and JVM dependencies on the first `sbt` command.

### Environment

```bash
cp .env.example .env
```

| Variable | Description |
|---|---|
| `APP_ENV` | Runtime mode, normally `development` locally. |
| `APP_BASE_URL` | Base URL used in callbacks and generated links. |
| `PORT` | HTTP port for Akka HTTP. |
| `SELF_REGISTRATION_ENABLED` | Enables `POST /api/tenants/register`. |
| `JWT_SECRET` | HMAC secret for JWT login tokens. Change outside local development. |
| `JWT_TTL_SECONDS` | Token lifetime in seconds. |
| `API_KEY_PEPPER` | Pepper used when hashing tenant API keys. Change outside local development. |
| `DATABASE_URL` | PostgreSQL JDBC URL. |
| `REDIS_URL` | Redis URL for planning-window locks. |
| `SOLVER_TIMEOUT_SECONDS` | Normal dispatch solve timeout. |
| `REPLAN_TIMEOUT_SECONDS` | Emergency replan timeout. |
| `MAX_SOLVER_JOBS` | Maximum jobs accepted by the solver path. |
| `REPLAY_MAX_DAYS` | Maximum replay window length. |
| `HIGH_COST_REPLAN_THRESHOLD` | Cost threshold that can require approval. |
| `MAX_IMPORT_ROWS` | CSV import row limit. |
| `MAX_IMPORT_BODY_BYTES` | CSV request body byte limit. |
| `NOTIFICATION_HUB_ENABLED` | Enables optional outbox publishing to Notification Hub. |
| `NOTIFICATION_HUB_URL` | Notification Hub base URL. |
| `NOTIFICATION_HUB_API_KEY` | API key for Notification Hub delivery. |
| `WORKFLOW_ENGINE_ENABLED` | Enables optional approval workflow triggers and polling. |
| `WORKFLOW_ENGINE_URL` | Workflow Automation Engine base URL. |
| `WORKFLOW_ENGINE_API_KEY` | API key for Workflow Engine calls. |
| `WORKFLOW_OVERTIME_APPROVAL_WORKFLOW_ID` | Workflow ID used for overtime/high-cost approvals. |

### Run

```bash
docker compose up -d postgres redis
sbt runMain app.Setup
sbt run
```

Open `http://localhost:8080` for the dispatch board, or use the API at `http://localhost:8080`.

## How It Works

```text
1. Register a tenant or run the seed script.
2. Import skills, technicians, jobs, and travel times as CSV.
3. Create a planning window.
4. The constraint builder freezes tenant input into a deterministic snapshot.
5. OR-Tools solves eligible technician-job assignments behind SolverAdapter.
6. The plan stores assignments, unscheduled jobs, score summaries, and explanations.
7. Dispatchers accept, reject, freeze, override, or request approval.
8. Replay compares the same snapshot against a greedy baseline and exports metrics.
```

## Usage

The fastest path is the seeded demo:

```bash
cp .env.example .env
docker compose up -d postgres redis
sbt runMain app.Setup
sbt run
```

The setup command runs migrations, creates a demo tenant, seeds roles, skills, jobs, travel data, objective weights, and prints the tenant API key once. Use that key as `X-API-Key` for API calls.

### Minimal API Journey

```bash
BASE=http://localhost:8080
API_KEY=replace-with-setup-output
```

Register a new tenant when self-registration is enabled:

```bash
curl -s -X POST "$BASE/api/tenants/register" \
  -H 'Content-Type: application/json' \
  -d '{"tenant_name":"acme-field","display_name":"Acme Field Ops","admin_name":"Ops Admin","admin_email":"admin@example.test","admin_password":"change-me-now","timezone":"UTC"}'
```

Response shape:

```json
{"tenant_id":"uuid","display_name":"Acme Field Ops","api_key":"shown-once"}
```

Import jobs with line-level validation:

```bash
curl -s -X POST "$BASE/api/imports/jobs" \
  -H "X-API-Key: $API_KEY" \
  -H 'Content-Type: text/csv' \
  --data-binary $'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-1001,repair,high,ready,51.5072,-0.1276,90,2026-06-05T15:00:00Z,electrical'
```

Response shape:

```json
{"batch_id":"uuid","kind":"jobs","status":"completed","row_count":1,"success_count":1,"error_count":0,"error_report":[]}
```

Solve a dispatch window:

```bash
curl -s -X POST "$BASE/api/plans" \
  -H "X-API-Key: $API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"planning_window_start":"2026-06-05T08:00:00Z","planning_window_end":"2026-06-05T18:00:00Z"}'
```

Response shape:

```json
{"plan_id":"uuid","status":"ready","assignment_count":12,"unscheduled_count":1,"lock_backend":"redis","standalone_mode":false,"score_summary":{},"solver_trace":{}}
```

Replay the same planning logic against the greedy baseline:

```bash
curl -s -X POST "$BASE/api/replays" \
  -H "X-API-Key: $API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"planning_window_start":"2026-06-05T08:00:00Z","planning_window_end":"2026-06-05T18:00:00Z"}'
```

Response shape includes `replay_id`, `status`, `report`, `metrics`, and an input snapshot hash used to keep baseline and optimizer comparisons honest.

### What it handles

| Concern | What the engine does |
|---|---|
| Skill safety | Missing required capability means the technician is rejected with an explanation. |
| Frozen work | Accepted or frozen assignments become hard constraints until explicitly unfrozen. |
| Travel gaps | Explicit matrix entries win; missing entries fall back to haversine estimates with warnings. |
| Audit history | Overrides, freezes, approvals, and plan decisions keep previous and new assignment state. |
| Optional integrations | Notification and Workflow failures do not block standalone dispatch planning. |

### Endpoint Reference

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health`, `/health/db`, `/health/ready`, `/metrics` | Health, readiness, and metrics. |
| `POST` | `/api/tenants/register` | Create tenant and first admin. |
| `POST` | `/api/auth/login` | Create JWT session token or browser session cookie. |
| `GET` | `/api/tenants/me` | Current tenant identity from API key or JWT. |
| `POST` | `/api/imports/{kind}` | Import `technicians`, `skills`, `technician_skills`, `jobs`, or `travel_matrix` CSV. |
| `GET` | `/api/imports/{id}` | Read import batch status and errors. |
| `GET` / `PATCH` | `/api/jobs`, `/api/jobs/{id}` | List and edit jobs. |
| `GET` / `PATCH` | `/api/technicians`, `/api/technicians/{id}` | List and edit technicians. |
| `GET` / `PATCH` | `/api/settings/objective` | Read or update objective weights. |
| `POST` / `GET` | `/api/plans` | Solve or list dispatch plans. |
| `GET` | `/api/plans/{id}` | Inspect plan assignments and explanations. |
| `POST` | `/api/plans/{id}/accept`, `/api/plans/{id}/reject` | Accept or reject a plan. |
| `POST` | `/api/assignments/{id}/override` | Override technician assignment with reason and optimistic version. |
| `POST` | `/api/assignments/{id}/freeze`, `/api/assignments/{id}/unfreeze` | Freeze or unfreeze assignment movement. |
| `POST` | `/api/approvals/{id}/decide`, `/api/approvals/{id}/callback` | Local approval and signed Workflow callback. |
| `POST` / `GET` | `/api/replays`, `/api/replays/{id}` | Run or read replay benchmarks. |
| `GET` | `/api/replays/{id}/export`, `/api/audit`, `/api/audit/export` | Download replay and audit JSON. |

## Tests

```bash
sbt test
sbt IntegrationTest/test
sbt scalafmtCheckAll
npm run test:e2e
```

## AI Integration

This project includes machine-readable context for AI tools:

| File | What it does |
|------|-------------|
| [`llms.txt`](llms.txt) | Project summary for LLMs ([llmstxt.org](https://llmstxt.org)) |
| [`openapi.yaml`](openapi.yaml) | OpenAPI 3.1 API specification |
| [`mcp.json`](mcp.json) | MCP server definition for AI IDEs |

### Cursor / Other AI IDEs

Start with `llms.txt` for a short project map, then use `openapi.yaml` for API calls.

## Deployment

`docker-compose.prod.yml` provides a production compose reference. No public live URL is advertised here because the configured app URL was not reachable during README generation.

### Production Stack

| Component | Role |
|-----------|------|
| `app` | Akka HTTP application container from `ghcr.io/kingsleyonoh/field-service-dispatch-optimization-engine:latest`. |
| `postgres` | PostgreSQL 16 data store for tenants, imports, plans, assignments, approvals, replays, and outbox events. |
| `redis` | Redis 7 lock store for planning-window solve coordination. |

### Self-Host

```bash
# Pull the image referenced by docker-compose.prod.yml
docker pull ghcr.io/kingsleyonoh/field-service-dispatch-optimization-engine:latest

# Or use the compose file
docker compose -f docker-compose.prod.yml up -d
```

Set the environment variables listed in **Setup > Environment** before starting.

---

Full case study, architectural breakdown, and engineering deep-dive at [kingsleyonoh.com/projects/explainable-dispatch-optimization-engine](https://www.kingsleyonoh.com/projects/explainable-dispatch-optimization-engine)
