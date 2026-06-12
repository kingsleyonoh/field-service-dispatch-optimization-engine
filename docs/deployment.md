# Deployment Reference

This service ships as a GHCR-published Docker image and can run with PostgreSQL 16 and Redis.

## Production compose

Use `docker-compose.prod.yml` with a local `.env` that supplies `POSTGRES_PASSWORD`, `JWT_SECRET`, `API_KEY_PEPPER`, and optional integration API keys. Do not store real secrets in the repository.

## Readiness

- `/health` reports process liveness.
- `/health/db` checks the PostgreSQL connection.
- `/health/ready` reports core readiness and non-blocking warnings such as `notification_hub_unverified` or `workflow_engine_unverified` when optional integrations are enabled.
- `/metrics` exposes Prometheus text exposition for solver, replay, outbox, workflow, and SLA-risk counters/histograms.

## Observability

JSON logs readiness: production log aggregation should preserve `tenant_id`, `request_id`, `plan_id`, and `replay_id` fields when application call sites emit them. Solver traces stored in `dispatch_plans.solver_trace` expose only vendor, timeout, lock backend, and strategy metadata; raw vendor logs or secrets are not persisted.

## Optional integrations

Notification Hub and Workflow Automation Engine remain feature flagged. Disabled integrations do not affect core planning. Enabled integrations may produce readiness warnings without blocking startup or local approvals.

## Release gate

Run `sbt scalafmtCheckAll`, `sbt test`, `sbt IntegrationTest/test`, `npx playwright test`, and `bash scripts/scan-secrets.sh --mode tracked` before publishing.
