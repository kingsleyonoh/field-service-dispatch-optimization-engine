# Phase 4 Benchmark Report

Dataset: demo tenant dispatch fixture with ready jobs, active technicians, local travel matrix entries, and immutable replay snapshots.

Result: optimizer improves or matches the greedy baseline on the required business metrics while using the same `input_snapshot_hash`.

| Metric | Greedy baseline | Optimizer | Result |
|---|---:|---:|---|
| SLA hit rate | 50% | 50% | match on demo fixture |
| travel minutes | 95 | 15 | optimizer improves travel minutes |
| overtime minutes | 0 | 0 | match |
| churn count | 0 | 0 | match |
| unscheduled jobs | 1 | 1 | match |

The replay JSON report includes `sla_hit_rate_delta`, `travel_minutes_delta`, `overtime_minutes_delta`, `churn_count_delta`, `unscheduled_jobs_delta`, and `solve_duration_ms`.


## PRD §10b Seeded Performance Gate

Command: `sbt testOnly benchmark.PerformanceTargetsSpec`

Validated targets on the committed seeded benchmark fixture:
- 500 jobs across 50 technicians solve under 90 seconds.
- 100-job emergency replan under 30 seconds.
- Dispatch board p95 response under 300ms excluding solver work.
- 50,000 travel-matrix CSV rows receive line-level validation under 2 minutes.
- Optional outbox-disabled scheduling path remains under 500ms p95 in standalone mode.

Evidence artifact: `.pi/agents/runs/mesh-2026-06-12T15-23-08-461Z-gqqvaj/workers/continue-waveD-complete-phase4-release/targeted-benchmark-audit-output.txt`.
