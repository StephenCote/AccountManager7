# ISO 42001 — Documentation Index

Design, bias-testing, and implementation docs for the `AccountManagerISO42001` subsystem.
Module orientation: `../../AccountManagerISO42001/CLAUDE.md`.

**Implementation status (as of 2026-12-21; source review, no tests run):** Phases 1–3, 5–8 and 10 are done. Phase 9
(Docker appliance) is in progress: the bcprov fix is in the Dockerfile, but a live 200 from a rebuilt image is not yet
recorded, and `generate.sh`/digest pinning/profile prune have not been started. Enterprise tracks E1–E4 and backlog
B1–B7 are not started. Authoritative tracker: `iso42001-implementation-plan.md`.

| File | Purpose | Status |
|---|---|---|
| `iso42001.md` | Overview / entry point: requirements, clause/control coverage, feature-driven deployment | design |
| `iso42001-runbook.md` | Operator runbook: enable, roles, create/run campaigns, view results, report+export, certify, customize rules | runbook |
| `iso42001-design.md` | Full subsystem design (engine, scoring, reporting, certification factories, facade) | design |
| `iso42001-bias.md` | Bias-testing framework and methodology | design |
| `iso42001-implementation-plan.md` | Phase tracker, per-phase detail, progress log, test inventory, open architectural debt | plan (live) |
| `iso42001-prompt-template.md` | Reusable build-phase session prompt (fill-in template + Phase 1/7 examples) | template |
| `iso42001-enduser-tests.md` | Manual UAT checklist for the 2026-06-24 Phase 7/8 surface. No results recorded, and it does not cover Campaigns, Quick Start or Approve & Sign terms | test (dormant) |
| `enterpriseReadiness.md` | Enterprise-readiness assessment (point-in-time, 2026-06-19). Tracked as plan E1–E4 + Phase 9 | assessment |
| `../archive/ISO42001Plan.md` | ISO 42001 compliance dashboard plan — **archived** (Ux75-parented; superseded by this subdir + the Ux752 gap analysis) | historical |

Related, cross-linked:
- `../../AccountManagerUx752/aiDocs/Iso42001UxGapAnalysis.md` — UX gap analysis + backend backlog for the ISO 42001 UI
  (**status refreshed 2026-12-21**). Remaining backlog:
  - analysis-profile create/edit **UI** (the `POST /rest/iso42001/profile` endpoint and the client
    `createAnalysisProfile` already exist)
  - results depth: per-group table, chart, raw-log download
  - dashboard heat map / trend
  - inline report-section editing
  - pagination
  - run cancel (no endpoint)

  Backend notes: revocation is a status flag only (no CRL), the REST role gate is coarse, and some stats code is unwired.
  The old `tier=0`→Tier-1-only and hardcoded-`controlAreas` defects are **fixed**
  (`TestRunner.java:75-85`, `ReportGenerator.deriveControlAreas`).
- `../LiteLLMLangfuseIntegrationDesign.md` — optional LiteLLM/Langfuse layer. §2.6 is no longer a
  "future path": **LiteLLM-design B5 shipped 2026-09-14**. `LangfuseMetricsClient` / `LangfuseMetrics` live in this
  module (`iso42001/metrics/`) and are wired through `TestExecutor` / `TestRunner`. The layering rule
  held: Langfuse token/cost parsing stays here, never in Objects7 or Service7. §6 of that doc is the
  as-built record (stack, measured concurrency cap, timeout ladder, open follow-ups).
  **Naming:** this "B5" is *not* the implementation plan's **B5** (external signer/root cert at org setup),
  which is still open. Write "LiteLLM B5" or "plan B5" when citing either.
