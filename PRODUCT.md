# PRODUCT — Field Service Dispatch Optimization Engine

## Users
Dispatchers, supervisors, admins, and auditors at field-service operators coordinating mobile technicians under skill, geography, SLA, overtime, and churn constraints.

## Positioning
An explainable operational decision engine, not a black-box route planner. The product should feel trustworthy, deterministic, and audit-ready. The operational UI is server-rendered with Scala Twirl templates and HTMX enhancements so dispatch workflows stay fast, inspectable, and low-JavaScript.

## Product Personality
Calm, precise, operational, transparent. Prefer tables, status summaries, explanations, and explicit warnings over flashy map-heavy UI.

## Trust Requirements
- Always show why a technician was recommended or rejected.
- Surface infeasible/partial plans clearly.
- Preserve audit history for every manual override.
- Optional integrations must appear as disabled/degraded, never as hidden failures.

## Anti-References
No native mobile app, live GPS, payroll, CRM, customer messaging, map-tile routing, ML travel prediction, or calendar sync in the MVP.
