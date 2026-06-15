# DESIGN — Field Service Dispatch Optimization Engine

## Visual Tone
Operational control room: dense but readable, high contrast, status-forward, minimal ornamentation.

## Layout
Desktop-first dispatch board with semantic tables, filters, side panels for explanations, and clear plan status banners. Mobile supports read-only plan review, approval queue, and emergency override.

## Components
- Tenant header with current tenant identity.
- Status badges for draft/ready/solving/partial/accepted/failed/stale.
- Assignment explanation panels with accepted/rejected technicians and cost components.
- Import report tables with row-level errors.
- Audit timeline with before/after state.

## States
Every screen must handle loading, empty, infeasible, partial, accepted, stale-travel, validation-error, permission-denied, and integration-disabled states.

## Accessibility
Keyboard plan actions, semantic tables, visible focus rings, ARIA live/status regions for solver progress, and sufficient contrast for alert badges. Motion must be minimal, must respect `prefers-reduced-motion`, and must never hide loading, validation-error, permission-denied, or integration-disabled states.

## Evidence Flags
Capture `MOBILE_VIEWPORT_PASS`, `FRONTEND_IMPECCABLE_AUDIT_PASS`, and `FRONTEND_IMPECCABLE_POLISH_PASS` during frontend batches.
