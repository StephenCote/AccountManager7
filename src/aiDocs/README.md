# aiDocs — Documentation Index

**Where the truth is:** cross-area status = `ImplementationStatus.md` (one row per area, as of
2026-12-21, pointing at each owning doc); current PictureBook design = `PictureBookV3Design.md`; PictureBook
build state = `PictureBookV3Implementation.md` (header + §1 status, §6.C "Open — Yours" index and rulings
through 318, §24 executed task list; closed phases under `archive/` with original section numbers); current
defects/backlog = `KnownIssues.md`.

Design, plan, and reference docs for AccountManager7. Behavioral/working-discipline rules live in
`../../.claude/rules/llm-conduct.md`; architecture in `../../.claude/rules/architecture.md`.

Status legend: **active** (current, in use) · **reference** (living design/domain reference) ·
**uncertain** (status unclear — needs Stephen's call before archiving). Superseded plans, completed
implementation plans, dated issue logs, and session handoffs live in `archive/` (moved, never deleted;
each archived file opens with a `> Archived <date>: …` line saying what supersedes it).

## Frontend (Ux752)

| File | Purpose | Status |
|---|---|---|
| `Ux752Plan.md` | Ux752 standing orders / guiding principles; the refactor phases landed (Mar 2026) — its implementation plan is archived | active |
| `ConnectionRefactorPlan.md` | Connection model refactor (`system.connection`) — complete on backend and Ux752 (re-checked 2026-12-21: no Ux752 caller still reads inline `serverUrl`/`apiKey`/`requestTimeout`); call-site table; Part 3 list fixes in KnownIssues | reference |
| `UxFeatureFlagDesign.md` | Feature profiles / flags design; D1 is the reference for the "read paths must not create" rule (`../../.claude/rules/architecture.md`, Ux752 `CLAUDE.md`, `core/featureProfile.js`) | reference |
| `../AccountManagerUx752/aiDocs/Iso42001UxGapAnalysis.md` | ISO 42001 UI gap analysis + backend backlog (status refreshed 2026-12-21, source review only); cited by root `CLAUDE.md` and `ISO42001/README.md` | active |

## Backend / platform

| File | Purpose | Status |
|---|---|---|
| `KnownIssues.md` | **Current** known-issues / backlog. Runs to **KI-111** (next free **KI-112**); numbering is global and never reused. KI-83..87 carried from `archive/IssueLog-2026-09-22.md`, KI-88 from the P4-14 gate (2026-10-23); KI-89/KI-90 carried from `archive/IssueLog-2026-08-25.md` and KI-91 from `archive/PictureBookWorkflowOverhaul.md` + `archive/PictureBookSdConfigRefactor.md` (2026-10-25). The 16 closed entries with no inbound citations live in `archive/KnownIssues-closed.md`; one-line stubs stay here so `KI-NN` greps still hit | active |
| `JwtLoginCorrection.md` | **Design correction, not implemented** (2026-12-19, KI-99): bind the `${jwt}` JAAS login to the token identity (name, org claim, `urn == jti/kid`), add expiry to the websocket's simple JWT, fix the seconds-vs-minutes expiry bug in `createJWTToken`; logout revocation scoped out (§7) | active |
| `PolicyExecutionApiPlan.md` | **Plan, not started** (2026-12-21): restore `GET /rest/policy/define/{objectId}` + `POST /rest/policy/evaluate` over the existing `PolicyEvaluator`, with PBAC hardening (raw policy/fact reads, caller-supplied `contextUser`, APPROVAL side effects), Ux752 Execute dialog, port of the missing `loadPolicyTemplate`; decisions D1–D4 | active |
| `SpiffeIdentityPlan.md` | **Gap analysis + plan, not started** (2026-12-21): SPIFFE X.509/JWT-SVID issuance on the per-org CAs; critical gaps (non-chaining `CertificateUtil` certs, HS256-only JWTs, no attestation/bundle/registration/mTLS/Workload API); phases P0–P5; decisions S1–S6 | active |
| `ImplementationStatus.md` | **Cross-area implementation status** (PictureBook V3, ISO 42001, Agent7, CardGame, Magic8, Service Status, JWT, SCIM, RPG) — one row each, pointing at the owning doc (2026-12-21) | active |
| `ServiceStatusDesign.md` | Service Status admin tab + degraded banner (`/rest/system/check`) — design of record, implemented as an Admin-panel tab; status note at top; Playwright spec from §9 not written (KI-106) | reference |
| `PageIndexDesign.md` | PageIndex hierarchical TOC index for Objects7 — core engine design (implemented & verified, 2026-07-07) | reference |
| `PageIndexIntegrationPlan.md` | PageIndex REST/chat/MCP/Ux752 integration — phased plan mirroring the vector pattern (prerequisite + Tiers 1-3 all complete and live-verified 2026-07-09) | reference |
| `SCIM.md` | SCIM 2.0 design + model mapping; Phases 1–6 largely implemented (status note at top); remaining gaps in `ISO42001/enterpriseReadiness.md` gap #2 | reference |
| `Objects7DeepReference.md` | Explanatory tour of Objects7 (design philosophy, providers, vault, query API, PBAC, Olio map system, validation, bulk ops, attributes, credentials, journaling, file layout) — moved out of `.claude/rules/objects7-reference.md` 2026-09-29; the rules file keeps only the gotchas | reference |
| `Service7Reference.md` | Explanatory tour of the REST layer (Jersey/JAAS/JWT, per-service route tables, WebSocket, web.xml, pagination, integration testing) — moved out of `.claude/rules/service7-reference.md` 2026-09-29 | reference |
| `DockerComposeDesign.md` | Single-container Docker Compose (Service7 + Ux752 + nginx) — design rationale, what is verified, storage map (`am7-data`/`am7-certs`), known follow-ups; config/doc accuracy audit 2026-09-01 | active |
| `dockerDevSetup.md` | **Runbook:** build & start a fresh Docker AM7 install end-to-end (build → first boot → setup token → initial setup → verify), day-2 ops, config/storage map, E2E, troubleshooting. §12 is the LiteLLM + Langfuse `llmproxy` runbook; §13 the in-stack Ollama (`--ollama`) profile. Companion to `DockerComposeDesign.md` and `LiteLLMLangfuseIntegrationDesign.md` (which hold the *why*) | active |
| `ArtifactInventory.md` | **Register of every log / test-image / scratch location** (what writes it, gitignored?, lifecycle class, size as of date, pending cleanup) — the register required by `.claude/rules/artifacts.md`, which holds the rule itself (where artifacts go, when they can and should be cleaned up). Created 2026-10-31 after ~7 GB of session scratch was found in `C:\tmp`; its cleanup manifest is `scratch/cleanup/` at the git root | active |
| `../AccountManagerService7/futures.md` | Service7 futures (Tomcat → application container, etc.); ideas only, nothing scheduled | reference |
| `../AccountManagerAgent7/CHAIN_PLAN.md` | Agent chain plan — Phases 1, 2, 4 built; 3 partial (no MCP chain tools); 6 (SCIM steps, MCP notifications) not started; "Status 2026-12-21" section at top | active |

## PictureBook / ChapBook / Games

| File | Purpose | Status |
|---|---|---|
| `PictureBookV3Design.md` | **PictureBook V3 — canonical design** (composition model, Swarm/Comfy graph compilation, migration §28, phasing §30, decisions §34, traceability §35, Swarm inventory §36, Kontext §37 — removed at Phase 10 2026-11-10, history, spike contract §38) | active |
| `PictureBookV3Implementation.md` | **PictureBook V3 — live build ledger** (status §1 one line per phase, P5+ service probes §3, §6.C intro + the "Open — Yours" index of every unanswered default + rulings 228+, the `## 13.` scope paragraphs, §16 the E2E usability gate definition, §17 the Phase 9 plan and start prompt). Closed phases are archived with the original section numbers — Phases 0–4 and §13.1–§13.4 in `archive/PictureBookV3Implementation-P0-P4.md`, Phases 5–8 (§6.C 207 / 210–227, §13.5–§13.6, §14, §15) in `archive/PictureBookV3Implementation-P5-P8.md`; the live file keeps a one-line stub at each moved heading | active |
| `PictureBookSeriesChaptersPlan.md` | **Series / chapters (N-series) implementation plan** (authored 2026-09-20; **BUILT AND TESTED, re-derived 2026-11-12** — its §0a has the `file:line` / `log:line`; residue = **KI-87 only** — the §6.A reds closed 2026-11-12 (§6.C 286), KI-83 closed 2026-11-14) — one Olio world per series with baseline + per-chapter shadow cast, `sourceRange` chapters, heading detection, series/chapter canvas views. Later series-style / series-image-grant commits sit outside this plan with no ledger evidence (§6.C 318). Archive candidate — Stephen's call | reference |
| `PictureBookUxConsistencyDesign.md` | PictureBook/ChapBook view-vs-edit Ux consistency correction (2026-11-19): U0–U5 built, U6 retirement sweep not done, SD/LLM-gated legs mostly not run; 3 open issues for Stephen in §12.4 | active |
| `ChatWardrobeTokensDesign.md` | Chat review (2026-11-17) + wardrobe-token design: §3 partly built (`ChatWardrobeTokenUtil`, `Chat.applyWardrobeTokens`, `chat/wardrobeTokens.js`, `TestChatWardrobeTokens`); re-evaluate, quick-open dialog, starting-wardrobe picker, portrait refresh not built | active |
| `PictureBookAsyncJobDesign.md` | **Async background jobs** for the long PictureBook/ChapBook operations — shared `AsyncJobRegistry` + `JobService` polling, extraction checkpoint/resume across a restart, ChapBook progress & cancel. Closes KI-49 (the "504 with no server-side error" was nginx's `proxy_read_timeout`, not an app exception) | active |
| `RPG.md` | Turn-based RPG (world-map game) design & build plan — **not built**, no Ux752 view (status note at top); Ux7 UI spec is `archive/Ux7-cardGame-worldmap.md`. Roadmap or archive — Stephen's call | uncertain |
| `CardGameStatus.md` | Card game (v2 deck game) Ux752 status: full port of Ux7 v2, correction plan applied, v3 not built, export disabled, test gaps (2026-12-21). Specs: `archive/Ux7-cardGame-v2.md`, `archive/Ux7-cardGame-v2-themes.md`, `archive/Ux7-cardGame-v3.md` | active |
| `Magic8Status.md` | Magic8 Ux752 status: full port, `director.openChatMode`, test gaps (no session test) (2026-12-21). Spec: `archive/Ux7-Magic8.md` | active |

## Chat / prompt / conversation quality

| File | Purpose | Status |
|---|---|---|
| `chatRefactor.md` | Chat & prompt template system — primary design reference (Phase 14 "PLANNED" label stale, 14a–14e have code; Phase 15 not assessed — see top note) | reference |
| `ConversationQualityPlan.md` | Conversation-quality backend plan (Phases 0-6 shipped; 5.1 deferred) | reference |
| `ConversationQualityBaseline.md` | Conversation-quality metric baseline (regression reference) | reference |
| `LiteLLMLangfuseIntegrationDesign.md` | LiteLLM (OpenAI-compatible proxy) chat dialect + Langfuse observability — design **and as-built record**. B1–B5 all done (B4 finished 2026-10-07); repointing OLLAMA chatConfigs resolved 2026-09-15 via `upstream`; §6 "As-built" has the measured concurrency-cap, timeout-ladder and divergence findings; open follow-ups in §6.10 | reference |

## Memory subsystem

| File | Purpose | Status |
|---|---|---|
| `MemoryKeyframeDecouplingPlan.md` | Memory / keyframe decoupling (2026-05-30) — implemented; remaining test/doc items audited 2026-10-07 (its §8) | reference |

The Ux7-era API/domain notes that used to live here as `MEMORY.md` are now
`archive/MEMORY-ux7-api-reference.md`; its content-policy block moved to the root `CLAUDE.md`
("Project content policy"). The small auto-loaded user memory index at
`~/.claude/projects/<project>/memory/MEMORY.md` is a different file and is not part of this tree.

## ISO 42001

See `ISO42001/README.md` for the ISO doc set (8 docs + its own README; the old Ux75-parented
`ISO42001Plan.md` is archived). Status lives in `ISO42001/iso42001-implementation-plan.md` (header +
tracker as of 2026-12-21, test inventory, open architectural debt; Phase 9 in progress). The UX gap
analysis is listed under Frontend above.

## Archive (`archive/` — superseded/completed, moved never deleted)

| File | Why archived |
|---|---|
| `BackendPlan.md` | Ux75-era backend plan; Status "Priorities 2-6 COMPLETE, 1 separated" — work done |
| `ISO42001Plan.md` | Ux75-parented dashboard plan; superseded by `ISO42001/` subdir + Ux752 gap analysis |
| `Ux7Redesign.md` | Ux7→Ux75 redesign/port status doc; Ux75 line superseded by Ux752 |
| `Ux75ImplementationPlan.md` | Ux75 implementation plan/status; Ux75 superseded by Ux752 |
| `OpenIssues.md` | March 2026 bug-fix sprint list; superseded by current `KnownIssues.md` |
| `MemoryOllamaInvestigation.md` | Issue #14 diagnostic plan; overtaken by later memory refactor work |
| `PictureBookImplementationPlan.md` | Picture Book impl steps; feature built (per Design "backend COMPLETE") |
| `PictureBookRevisions.md` | Picture Book revision plan; superseded by post-impl issue closeout |
| `PictureBookTestPlan.md` | One-off Picture Book test-execution plan (session artifact) |
| `PictureBookIssues-2026-03-31.md` | Dated Picture Book post-implementation issue log |
| `PictureBookNextSession.md` | One-off session handoff prompt |
| `MCP.md` | MCP integration plan; MCP transport now exists in Service7 — work landed (Stephen's call) |
| `chatRefactor2.md` | Phase-2 chat plan targeting the now-deprecated `AccountManagerUx7/client/` (Stephen's call) |
| `MemoryRefactor2.md` | Feb-2026 draft superseded by the May memory decoupling/integration docs (Stephen's call) |
| `PictureBook2ChapBook-Handoff-2026-09-01.md` | PB2/ChapBook session handoff; superseded by `PictureBookV3Design.md` §28/§30 + `PictureBookV3Implementation.md` §1 (archived 2026-10-23) |
| `PictureBook2ChapBookGapAnalysis-2026-08-31.md` | PB2/ChapBook gap analysis; superseded by `PictureBookV3Design.md` §30 + `PictureBookImageGenerationDesign.md` §2 (archived 2026-10-23) |
| `PictureBook2ChapBookRemediationPlan.md` | PB2/ChapBook remediation plan (14-issue closeout 2026-08-28); history only (archived 2026-10-23) |
| `IssueLog-2026-09-22.md` | N-series UAT issue log; superseded by `PictureBookSeriesChaptersPlan.md` + V3 §7/§28; its five leftover items carried to `KnownIssues.md` KI-83..87 (archived 2026-10-23) |
| `CanvasLibraryResearchPrompt.md` | Research prompt that answered `PictureBook2Plan.md` Appendix D Q16; history only (archived 2026-10-23) |
| `cardGameCorrection.md` | Ux752 card-game gap analysis/correction prompt (was `AccountManagerUx752/aiDocs/`); correction applied — `cardGame.js:18`, `e2e/cardGame.spec.js:124-127` (archived 2026-10-23) |
| `PictureBookV3Implementation-P0-P4.md` | Phases 0–4 and the closed Phase 5 slices of the V3 build ledger (§0 former header, §1 former rows, §2, §3 probes, §4.1–4.13 gate runs incl. the §4.4 Objects7 gate-run table, §5 deviations, §6.A–§6.N + §6.C 2–206 and 208–209, §7–§12 task tables, §13.1–13.4), original section numbers (archived 2026-10-25; §4.9/§4.10 + §12 added 2026-10-26 on the Phase 4 exit; §0/§1/§4.4/§4.11/§4.12/§5/§6/§13.1–13.3 added 2026-10-28 under §6.C 210; the §3 P5-2 probes/§4.13/§6.C 208–209/§13.4 added 2026-10-28 under §6.C 211; superseded by `PictureBookV3Implementation.md` §1/§6.C; Phases 5–8 continue in `PictureBookV3Implementation-P5-P8.md`) |
| `PictureBookV3Implementation-P5-P8.md` | Phases 5 (P5-3), 6, 7 and 8 of the V3 build ledger (§0 former header as of 2026-10-29, §1 former rows 5–8, §6.C 207 and 210–227, §13.5–§13.6 P5-3 / Phase 6 results, §14 Phase 7 scope / tasks / results §14.1–§14.5, §15 Phase 8 scope / tasks / results §15.1–§15.6), original section numbers (archived 2026-10-31 under §6.C 228; superseded by `PictureBookV3Implementation.md` §1/§6.C) |
| `KnownIssues-closed.md` | The 16 closed KnownIssues entries with no inbound citations (KI-5, 6, 26, 41, 43a, 46, 50, 51, 52, 54, 55, 57, 58, 73, 75, 76); numbering global with `KnownIssues.md`, which keeps one-line stubs (archived 2026-10-25) |
| `PictureBook2ImplementationState.md` | PB2/ChapBook build-state log through 2026-09-01 (archived 2026-10-25, superseded by `PictureBookV3Implementation.md` §1) |
| `PictureBookUxAndOlioModelPlan.md` | Ux + Olio-model plan, Parts A–E; nothing in B–C built, Part D never ratified (archived 2026-10-25, superseded by `PictureBookV3Design.md` §7/§8/§34) |
| `imageComposite.md` | Raw two-person Flux Kontext composite prompt; the Kontext path it describes was removed at Phase 10 (2026-11-10, P10-3); still cited as the FLUX.2 baseline by comments in `SDUtil.java`, `SWTxt2Img.java`, `SWUtil.java`, `flux2Defaults.json` (archived 2026-10-25, superseded by `PictureBookV3Design.md` §37/§38) |
| `PictureBookV3Notes.md` | V3 pre-design notes; design goals G1–G10 (`## 3.1 Primary goals`, L82–149 there) are still cited by bare id in the design (archived 2026-10-25, superseded by `PictureBookV3Design.md` §35 traceability) |
| `PictureBookWorkflowOverhaul.md` | Workflow graph overhaul (2026-09-19); W1–W5 done and verified; PB1/PB2 two-axes explanation in §3; open Q1/Q3/Q4/Q5/Q10 carried to KI-91 (archived 2026-10-25, superseded by `PictureBookV3Design.md` §7/§28/§34 + `PictureBookSeriesChaptersPlan.md`) |
| `PictureBookSdConfigRefactor.md` | One common `olio.sd.config` + per-scene delta; implemented 2026-08-03, KI-38; its open tidy-ups are KI-91 (archived 2026-10-25, superseded by `PictureBookV3Design.md` §4/§4.1 + `TestPbConfigPrecedence`) |
| `IssueLog-2026-08-25.md` | UAT issue log 2026-08-25; Issues 1–10 fixed/verified; leftovers are KI-89/KI-90 (archived 2026-10-25, superseded by `KnownIssues.md`) |
| `MEMORY-ux7-api-reference.md` | Ux7-era API/domain notes (was `MEMORY.md`); the content-policy block moved to root `CLAUDE.md` (archived 2026-10-25, superseded by `.claude/rules/model-api.md` + `troubleshooting.md`) |
| `ChapBookReviewRedesign.md` | ChapBook review redesign draft (was `AccountManagerUx752/aiDocs/`); mostly built, reader now owned by V3 (archived 2026-10-25, superseded by `PictureBookV3Design.md` §24/§26) |
| `PictureBook2Plan.md` | PictureBook 2.0 design of record (graph model §2, Books universe §3, three blockers §4, PBAC role model §5, Comfy §6, canvas §6b, `olio.sd.config` persistence §6c); superseded by `PictureBookV3Design.md` (built on the PB2 graph, §1) and the as-built code — its banner says where each section landed (archived 2026-11-14, §24 C-2) |
| `PictureBookDesign.md` | PB1 (legacy group+meta book) storage model, `resolveImageUrl`, reader/export design; PB1 removed at V3 Phase 10 (P10-1), reader/export are V3's — banner maps each section (archived 2026-11-14, §24 C-2) |
| `PictureBookImageGenerationDesign.md` | Pre-V3 image-generation gap analysis G-1…G-36 (§2, with `[Fixed …]` annotations) + decisions (§3); superseded by `PictureBookV3Design.md` §30 / §36.8 + `PictureBookV3Implementation.md` §1 — its banner maps every G-id to where it landed; source still cites the G-ids bare (`G-n`, no path), so the move breaks nothing (archived 2026-11-13, §6.C 287–288) |
| `SystemCheckDesign.md` | 2026-11-17 system-check proposal; self-declared superseded (archived 2026-12-21, superseded by `ServiceStatusDesign.md`) |
| `Ux752ImplementationPlan.md` | March 2026 list/decorator refactor plan; Phases 1–4 landed in code, Phase 5 (manual browser profiling) has no recorded outcome (archived 2026-12-21, superseded by current Ux752 code + `Ux752Plan.md`) |
| `MEMORY_INTEGRATION_DESIGN.md` | Feb-2026 memory-injection design; never built as specified — as-built is `Chat.retrieveRelevantMemories` + Objects7 `MemoryUtil` (archived 2026-12-21, superseded by `MemoryKeyframeDecouplingPlan.md` §1) |
| `Ux7-cardGame-v2.md` | Ux7 v2 deck-game design (was `deprecated/AccountManagerUx7/client/view/`); still the authoritative v2 spec for the Ux752 port — status in `CardGameStatus.md` (archived 2026-12-21 with the deprecated Ux7 tree) |
| `Ux7-cardGame-v2-themes.md` | Ux7 v2 card-game theme system (archived 2026-12-21 with the deprecated Ux7 tree; status in `CardGameStatus.md`) |
| `Ux7-cardGame-v3.md` | Card-game v3 redesign — **unbuilt** (never built in Ux7 or Ux752); still the only v3 spec, not superseded (archived 2026-12-21 with the deprecated Ux7 tree; status in `CardGameStatus.md`) |
| `Ux7-cardGame-worldmap.md` | Ux7 world-map card game (`bak/cardGame.js`) UI notes; no Ux752 view; design lives in `RPG.md` (archived 2026-12-21 with the deprecated Ux7 tree) |
| `Ux7-websocket-cardgame-plan.md` | WebSocket streaming plan for the world-map game: Phase 1 backend exists (`GameStreamHandler`, `GameEventNotifier`, `GameService`), Phases 2/4 partly done in Ux7 only, Phase 3 never wired; Ux752 push routing is dead (KI-105) (archived 2026-12-21 with the deprecated Ux7 tree) |
| `Ux7-Magic8.md` | Ux7 Magic8 design/implementation notes; the Ux752 port has no doc of its own — status in `Magic8Status.md` (archived 2026-12-21 with the deprecated Ux7 tree) |
| `Ux7-audio-components.md` | Ux7 audio components README; superseded by Ux752 `components/audio.js` + `audioComponents.js` (archived 2026-12-21 with the deprecated Ux7 tree) |
