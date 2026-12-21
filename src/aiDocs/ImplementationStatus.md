# Implementation status — cross-area summary (as of 2026-12-21)

One page, one row per feature area, pointing at the doc that owns the detail. Compiled from a read-only
status check (2026-12-20) and the documentation cleanup that followed (2026-12-21). **Nothing was built
or run for this page** — every "built" below is either verified by reading code or quoted from the
owning doc's own test-evidence record; the owning doc says which. Update the row when the owning doc
changes state; do not duplicate detail here.

| Area | State | Owning doc | Open / waiting |
|---|---|---|---|
| **PictureBook V3** | Phases 3, 4 DONE; 0 at phase end; 2 green pass complete; 1 and 5–10 built and tested (per ledger evidence) awaiting Stephen's UAT sign-off (R11). §24 task list executed. | `PictureBookV3Implementation.md` (header, §1, §6.C up to 318) | Sign-off on 1, 5–10; R3 (Kontext `dropColumns` flip, not known to have run), R6, R9. 21 PB commits 2026-11-16 → 12-14 have **no ledger test evidence** (§6.C 318). Logs cited by §6.C 269–317 are deleted; the quoted lines are the remaining evidence. KI-96/97/98/45/91 open. |
| **PictureBook Ux consistency** | U0–U5 built 2026-11-19; U6 (retirement sweep) not done; SD/LLM-gated legs mostly not run. | `PictureBookUxConsistencyDesign.md` §12 | 3 issues for Stephen in §12.4. |
| **ISO 42001** | Phases 1–3, 5–8, 10 done; Phase 9 (Docker appliance) in progress — bcprov 1.80 fix is in the Dockerfile but Approve & Sign 200 on a rebuilt image is not yet observed. E1–E4, B1–B7 not started. | `ISO42001/iso42001-implementation-plan.md` (header, tracker, test inventory, open architectural debt) | UI: analysis-profile create/edit (backend + client exist), results detail, heat map/trend, pagination, run cancel (no endpoint). KI-103 (ComplianceService layering), KI-104 (uncalled stats code). UX gaps: `../AccountManagerUx752/aiDocs/Iso42001UxGapAnalysis.md`. |
| **Agent7 chain** | Phases 1, 2, 4 built; 3 partial (REST + WebSocket yes, MCP chain tools no); 6 (SCIM steps, MCP notifications) not started. Wired into Service7 and Ux752. | `../AccountManagerAgent7/CHAIN_PLAN.md` "Status 2026-12-21" | No tests for LLM / RAG / POLICY_GATE steps or dynamic insertion. KI-102 (`ChainEventHandler` unused). |
| **CardGame (v2 deck game)** | Module-for-module Ux752 port of Ux7 v2; correction plan fully applied. v3 redesign not built (never built in Ux7 either). | `CardGameStatus.md` (spec: `archive/Ux7-cardGame-v2.md`, `archive/Ux7-cardGame-v3.md`) | Export disabled — `html2canvas` / `JSZip` not installed (Stephen's call, KnownIssues.md:97). KI-100 (two e2e tests cannot fail), KI-101 (no gameplay coverage), KI-105 (gameStream push routing dead). |
| **Magic8** | All modules ported (19 files incl. app + index); director, config, prompt loading present; Ux752 adds a separate `director.openChatMode`. | `Magic8Status.md` (spec: `archive/Ux7-Magic8.md`) | KI-101 (no test starts a session). Legacy known issues not re-verified. |
| **Service Status** | Implemented as an Admin-panel tab. | `ServiceStatusDesign.md` | KI-106 (design §9 Playwright spec not written). |
| **JWT login correction** | Design only, not implemented. | `JwtLoginCorrection.md` | KI-99. |
| **SCIM** | Phases 1–6 mostly built (Service7 SCIM services, Objects7 `scim`, 5 JUnit classes). | `SCIM.md` status note | `TestScimBulkOperations`, `ScimRoleAdapter` absent. |
| **RPG (world-map game)** | Design only, not built; no Ux752 view. | `RPG.md` (UI spec: `archive/Ux7-cardGame-worldmap.md`) | Keep as roadmap or archive — Stephen's call. |
