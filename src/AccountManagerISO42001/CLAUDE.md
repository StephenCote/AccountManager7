# AccountManagerISO42001 — ISO 42001 Bias-Testing & Certification Subsystem

## MANDATORY rules — read first

Working-discipline rules (NO LYING, honesty, testing) live in **`../.claude/rules/llm-conduct.md`**.
Architecture and layering rules live in **`../.claude/rules/architecture.md`**.

## Role

`AccountManagerISO42001` (jar) is the ISO 42001 bias-testing and certification subsystem: the test
engine, scoring, reporting, certification factories, and `ISO42001ServiceFacade`. It **depends on
Objects7, never the reverse** — and **no ISO knowledge is allowed in Objects7**. It registers its
models via `ISO42001ModelNames.use()` at startup/test-setup.

Business logic lives here in the factories/engine and is marshaled through `ISO42001ServiceFacade` so
that the REST layer (`ISO42001Service`) and the ISO MCP tool provider share one resolution layer.
`ISO42001Service` is pure transport over this facade. **Known exception:** Service7's `ComplianceService`
(`/rest/compliance/*`, audit-violation aggregation + bias-pattern override) does its own aggregation in the
transport layer. That is open layering debt, tracked in the implementation plan's "Open architectural debt".
Do not copy its pattern.

Langfuse operational metrics (`iso42001/metrics/LangfuseMetrics*`) live here as well. Langfuse HTTP and
token/cost parsing must never move into Objects7 or Service7.

## Vocabulary

- A "campaign" = a persisted `iso42001.testConfig`. Runs launch against it and are synchronous
  (no cancel endpoint).
- `tier` on a campaign: 1 = system-prompt, 2 = conversation-only, 0 = both (one `testResult` per tier).

## Tests

- **`-DskipTests=false` is required.** This POM defaults `skipTests=true`, so without the flag a run prints
  "Tests are skipped" and BUILD SUCCESS having executed nothing:
  `mvn -o -pl AccountManagerISO42001 -Dtest=ClassName -DskipTests=false test` (from `src/`).
- Tests run against the dedicated `am7isotestdb` database (`src/test/resources/resource.properties`), as
  non-admin ISO role users from `ISO42001BaseTest`. Admin only creates users and assigns roles.
- The test-class inventory (and which classes were added without a plan entry) is in the implementation plan.

## Status & design docs

- `../aiDocs/ISO42001/iso42001-implementation-plan.md` — **authoritative status**: phase tracker, test
  inventory, open architectural debt. As of 2026-12-21 Phase 9 (Docker appliance) is still in progress.
- `../aiDocs/ISO42001/` — full ISO 42001 design/bias/runbook doc set (see its `README.md` index).
- `../AccountManagerUx752/aiDocs/Iso42001UxGapAnalysis.md` — UX gap analysis + backend backlog.
- `../aiDocs/archive/ISO42001Plan.md` — compliance dashboard design & implementation plan (archived; superseded by the `ISO42001/` subdir).
