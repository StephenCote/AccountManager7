# Service switches — approved plan (2026-12-24)

Architect: APPROVED after two re-checks, with Stephen's decisions applied. Paths are relative to `src/`.

## Decisions (Stephen)
- There are seven deployment switches: `llm`, `sd`, `face`, `tag`, `voice.tts`, `voice.stt`, `embedding`.
  - Each is a boolean `enabled` on the `/System` `/Library/Connections` `system.connection` record.
  - `llm` is a new seventh record and has no URL.
- Default is OFF, fail-closed. A missing record, an existing row, or an orphan state all read as off.
  - A DB error during `load()` is not cached: it returns off for that call only and logs a WARN.
  - Only successful reads (record present or absent) are cached, for 30 s.
- The embedding switch covers every backend.
  - Plain record, memory and chat vector writes SKIP silently. Nothing backfills them later; document this.
  - Explicit embedding operations return 503: vector search/reference/meta, memory search, `AccessPoint.vectorize`, MCP vectorSearch, PageIndex build/search plus MCP `am7_pageindex_search`, and summarization.
  - autoSummarize (the background trigger) quietly does nothing when embedding is off. No placeholder is written, so it retries once embedding is on.
- EMULATOR-dialect chats require `llm` on.
- Console7 `OlioAction` honours the switches: refuse with a clear message before `new SDUtil`, chat, auto-scene and `getAutoOutfit`.
- Task path: enforce at the WORKER, per task.
  - In `SystemTaskQueue`, before each `evaluateTaskResponse` (`SystemTaskQueue.java:131-155`), check the switches of the deployment doing the work.
  - Complete a refused task with an error response: `completeTasks` locally, or an rtask returned to the remote. Never abandon it in the active state.
  - `TaskService /activate` stays UNGATED.
- Setup checkboxes default to unchecked.
- No auto-enable on am7test: Stephen turns the services on himself.
- The Ux752 generic connection editor hides `enabled` on non-deployment connections.
- Every toggle logs an audit line naming the real caller.
- Tests skip with a `[SERVICE-GATE] name=off` line.

## Model
- `models/system/connectionModel.json`: add `{"name":"enabled","type":"boolean","default":false,"description":...}`.
  - The description must say the field is meaningful ONLY on the seven `/System` deployment records and is INERT on per-org connections; state the propagation bound.
  - `FieldNames.FIELD_ENABLED` already exists.
  - The boot DDL emits `boolean ... default false`, so existing rows read false. No migration is needed.
- Only `ServerConfigUtil.load()` reads `enabled`. Chat, ChatUtil and the SystemCheckUtil connection rows NEVER read it.

## Objects7 core
1. `exceptions/ServiceDisabledException extends RuntimeException`.
   - Fields: `service`; `status` 503; `reason` `"service_disabled"`.
   - Message: fixed, per service, URL-free, e.g. "Image generation (SwarmUI) is turned off for this deployment. A /System administrator can turn it on in Admin > Service Status."
2. `ServerConfigUtil`:
   - Add `SERVER_LLM`, `SERVICE_NAMES` (the six plus llm) and `isServiceName()`.
   - Use `isServiceName` in `resolve`, `isEnabled`, `requireEnabled`, `setEnabled`, `listServiceSwitches`, and `SystemCheckUtil.isDeploymentRecord`.
   - `getServerUrl`, `applyToBoundUtils` (a no-op for llm), `putConnection`, `listServerUrls`, `getInitParameterName`, `SERVER_NAMES` and `SERVER_INIT_PARAMS` stay six-only.
   - `Entry` gains `enabled`; `load()` requests `"enabled"`.
   - `isEnabled` never throws.
   - `setEnabled(adminUser, name, bool)`:
     - get/create the library, then `createLibraryConnection(adminUser, dir, name, "", 120)`. The `""` is load-bearing: null would leave the .42 model default in place.
     - then a patch via `RecordFactory.newInstance(MODEL_CONNECTION, new String[]{id, objectId, groupId, organizationId, name, enabled})`, with `name` taken from the argument;
     - check the `update` result;
     - then `invalidate(name)` + `SystemCheckUtil.invalidate()`.
3. `VectorUtil.isEmbeddingEnabled()` = `isVectorSupported() && isEnabled(embedding)`.
   - Guard the top of both `createVectorStore` overloads, before the replace-delete at `:321-326`, returning an EMPTY LIST (never null).
   - Guard `findByEmbedding` the same way.
   - Never guard inside `EmbeddingUtil.getEmbedding`.
   - Switch these create/search call sites to `isEmbeddingEnabled`: Chat `:1995`, `:5581`; MemoryUtil `:121`, `:153`, `:162`, `:583`; ModelService `:212`, `:307`. Delete paths stay on `isVectorSupported`.
4. `SystemCheckUtil`:
   - New status and reason `disabled`. No probe when the mapped service is off; latency 0. `embedding` and `embedding.config` map to embedding.
   - Deep-embedding paths must release `DEEP_EMBED_BUSY`.
   - Connection rows and testConnection/deep chat report disabled when `llm` is off. `testPageIndex` reports disabled when `llm` or `embedding` is off.
   - `overall()` and `summary()` do not count disabled. `/summary` adds a `disabled:[names]` list.
   - The report adds a `switches` block. Do NOT name it `services` (Ux falls back to `report.services`).
   - `serviceSwitches(user)` is read-only: it never reaches `setEnabled` or `getCreateConnectionLibrary`.
   - `setServiceEnabled(user, name, bool)`:
     - `requireAdministrator`; 403 unless `isSystemOrganizationAdministrator`; 400 for an unknown name;
     - then `ServerConfigUtil.setEnabled(sysOctx.getAdminUser(), …)`, with an audit line naming the caller; 500 on false.
   - Update `PROPAGATION`.
5. `SetupUtil`: `SetupRequest` gains `Map<String,Boolean> services`. Step 4 calls `setEnabled` per entry after the URL loop; a failure becomes a warning.
6. Admission helpers (Objects7):
   - `ChatUtil.admitChatRequest(user, objectId, message)`:
     - order: find → not-found refusal → `getOpenAIRequest` → `[stop]` short-circuit (exempt) → `requireEnabled(llm)`;
     - used first by `ChatListener.sendMessageToServer` AND ChatService `/text`;
     - `getChatTrack().add` (ChatListener `:112`, ChatService `:488`) and `asyncChatRequestRecords.put` (`:135`) move AFTER admission.
   - `PictureBookUtil.checkExtractAdmission(user, workObjectId, services...)`:
     - order: findWork → not-found → requireEnabled. Shape it like `PbServiceFacade.checkChapBookPageRender` (`:1148`);
     - PictureBookService calls it FIRST — before the `fresh` checkpoint clear (`:287-291`), before submit and before the sync call — in extract-scenes-only, extract-chunked (`:570`), extract-retry-failed (`:440`), create-from-scenes (`:609`) and scene blurb (`:720`);
     - nothing is gated inside job lambdas.
   - `ChapBookUtil.checkCreateAdmission`:
     - runs after chatConfig resolution and data/poem authorization, before `AsyncJobRegistry.submit` (ChapBookService `:304-305`) and before the sync call;
     - for render (`submitChapBookRender`, `:393-398`) and `renderChapBookScene` (`:499`), the gate runs in the method before its own submit, never in the job body.
   - `PbServiceFacade.requireService(services...)`:
     - an explicit service set per method, called after `requireBook`/`requireBookUpdate`/`requireSceneOfBook`/config resolution/`requireRenderableStyle`, before `ensureWorkflow`/`submit`;
     - methods: `requestSceneRender`, `requestRenderPlanScene`, `requestRegenerateBackground` (sd), `requestRenderAll`, `requestChapBookPageRender`, `requestChapBookRenderAll`, `resumeRun` (llm+sd; a new admission), `requestLocationRender` (sd), `requestApparelReference` (sd), `requestCoverRender` (sd), `composeScene`, `createFromScenesAndCompose`, `requestCompose`, and the LLM-only `planScene`/`describeLocation`/`proposeLocations`/`planCover`/`createAlternate`/`createLocationVariant`/`detectSourceBoundaries`/`createCover` (confirm each one's service from the code);
     - `requestRegenerate` (`:671`) and `testNode` (`:4545`) map the node kind to services after `requireNodeOfBook`;
     - `requestBuildGraph` is ungated if you confirm it makes no external call; state this in the report.
   - ChapBook services:
     - analyze (`:176`, llm), create (`:236`, llm), render (`:343`, llm+sd), scene generate (`:440`, llm+sd), prompt regenerate (`:599`, llm);
     - also `analyzePoemTheme`, `regenerateSceneLandscapePromptResult`, `analyzeSceneTheme`.
   - Summarization:
     - `/summarize/retry` (ChatService `:905-946`): `requireEnabled(embedding)` + `requireEnabled(llm)` after session/object resolution, before `autoSummarize`;
     - autoSummarize's quiet check goes BEFORE `summarizingRefs.put` (`:1287`) and `runAsync` (`:1291`);
     - `VectorService.summarize`: after the `frec != null` check (a missing record keeps its 200 false);
     - a backstop in `ChatUtil.createSummary` is allowed only at the very top, before the vector build (`:892`) and the placeholder (`:918-921`);
     - `/context/attach`: confirm whether it starts a summary; if so, gate only the summary branch before admission.
7. Task worker: implement the per-task gate in `SystemTaskQueue` (see Decisions) and map task type to services (CHAT → llm, SD → sd, etc.).
8. ISO42001: `ISO42001ServiceFacade.runFromConfig` (`:72`) calls `requireEnabled(llm)` after testConfig/chatConfig/module resolution, before `new TestRunner`.
9. MCP `Am7ToolProvider`:
   - vectorSearch (`:146`) and `am7_pageindex_search` (`:125`) refuse with `ToolResult.error("[service_disabled] embedding")`;
   - any LLM/SD tools get the same treatment.
10. Rethrow `ServiceDisabledException` through the Objects7 `PictureBookException`/ChapBook wrappers and every `catch(Exception)` on gated paths.

## Service7 (transport only)
- `@Provider ServiceDisabledExceptionMapper` returns 503 `{error, reason:"service_disabled", service}`.
- Gate calls (each placed after auth and existence checks):
  - IllustrationService `listModels`;
  - OlioService `listSDModels`/`listSDLoras`/`reimage*`/`generateArt`;
  - ChatService `generateScene` (after the compositeMode 400 / 404 / config checks, before `ChatUtil.getChat`; keep the `TestChatSceneCompositeModeGate` order), `/chain`;
  - WebSocketService `handleChainRequest`, `handleAudioStream` (stt, before `getServerSTTUrl`);
  - MemoryService `forceExtractMemories` (llm), `searchMemories` (embedding);
  - VectorService `reference`/`meta`/`metaReference` (embedding);
  - PageIndexService `build`/`search` (embedding + llm for build), before the delete/submit;
  - GameService `chat`/`concludeChat` (llm); check whether `/outfit/generate` reaches SD;
  - FaceService `analyzeFace`, and WordService `analyzeFace` (face);
  - TagService image-tag helper (tag; the resolve/delete/search routes are DB-only and stay ungated);
  - VoiceService: `voice.tts` after referenceId resolution and BEFORE `synthesized.add` (`:218`), with cache hits served while off (documented); `voice.stt` BEFORE `textToSpeech.add` (`:179`).
- SystemCheckService: `GET /system/check/services` and `PUT /system/check/service/{name}` with `{"enabled":bool}`, both `@RolesAllowed admin`.
- `Setup.post` parses `services` over `SERVICE_NAMES`; `Setup.state` (token block) lists the service names.
- RestServiceEventListener skips the startup embedding probe when embedding is off, logging `[SERVICE-GATE] embedding=off`.
- No change to ServerConfigRefreshThread, refreshBoundServers or applyToBoundUtils.
- Never gated: job poll/cancel/list, `/chat/llm/active`, abort-all, WS `[stop]`, restart recovery.

## Console7
- `ServerConfigAction`: `-serverConfigEnable true|false` for any service name. The unauthenticated pass returns early on it.
- After a toggle, print "takes effect in the running Service7 within 30 s".
- `list` shows all seven names with on/off.
- `OlioAction` gates as in Decisions.

## Ux752 (read the reference first: `features/serviceStatus/*`, `components/serviceStatusBanner.js`, `views/setup.js`, `core/setupSupport.js`)
- `serviceStatusClient` gains `getServiceSwitches` and `setServiceEnabled`.
- Service Status view:
  - a `disabled` chip, handled by `normStatus`/`statusClass`/`overallLabel`;
  - an On/Off toggle column, enabled for `/System` admins only and read-only for others;
  - switch-only rows for `llm` and `voice.stt`;
  - re-run the report after a toggle;
  - Test/Deep buttons disabled on disabled rows.
- The banner itself is unchanged; add a vitest that pins "disabled is not degraded".
- `setup.js`: a Services checkbox group, unchecked by default, sent as `services`.
- 503 handling: branch on `body.reason === 'service_disabled'` and show the server message (`chapBook.js:3691`, `:3713`; `pictureBook.js:1801`; plus the chat/voice/tag/face callers).
- Hide `enabled` in the generic connection editor on non-deployment connections.

## Tests
- Objects7 `ServiceTestGate`:
  - runs once per JVM AFTER IO is open (after `resetIO` in `BaseTest`, not alongside `LlmTestGate.resolve` at `BaseTest.java:117`);
  - logs one `[SERVICE-GATE] llm=.. sd=.. ...` line and writes additive `test.service.<name>.enabled` keys;
  - `require(names...)` uses `Assume`.
  - `SdTestGate` (`requireSwarmConfigured`, `requireSwarmReachable`) and `requireLlmReachable` call it.
  - `@RequiresService` plus a `@Rule` in `BaseTest` covers the other LLM/embedding/voice tests; check that Agent7 and ISO tests share `BaseTest`.
- e2e `requireServices(test, names)` in `e2e/helpers/api.js`:
  - reads `/rest/system/check/summary` as `ensureSharedTestUser()`, then logs and calls `test.skip`;
  - is called by the LLM/SD/face/voice specs and next to `resolveChatRoute`;
  - `ensureUnreachableChatConfig` specs need llm ON.
- Toggling actors:
  - JUnit: the `/System` admin principal as in `TestServerConfigUtil` (`systemAdmin()`), or `ssSvcSysAdmin` as in `TestSystemCheckService`;
  - e2e: `ensureAdminRoleTestUser({org:'/System'})`;
  - snapshot and restore all seven switches in `finally`, `--workers=1`.
- New tests: `TestServiceSwitch`, `TestEmbeddingSwitch`, `TestSystemCheckUtil` (extend), `TestPbServiceGate`, `TestChapBookServiceGate`, `TestIsoRunServiceGate`, `TestServiceSwitchRest`, `TestServiceDisabledGates`, `TestTaskQueueServiceGate`, a gate-coverage inventory test (constant/grep-based list of gated entries), plus vitest and a Playwright `serviceSwitches.spec.js`.
- Update `TestSetupPostCheckEmbeddingUrl` and `TestSystemCheckService` for the new defaults.

## Docs
- `.claude/rules/architecture.md` "Config: DB-backed vs boot-pinned": seven records, switch semantics, inert on per-org connections, 30 s/60 s bounds, 503 at entry, embedding skip-vs-refuse, and a note that skip semantics are distinct from refusal gates.
- `aiDocs/ServiceStatusDesign.md`: §3, §6, §7, §8, §9.
- `aiDocs/dockerDevSetup.md`: a §4 step to enable services after setup (checkboxes, or `"services":{...}` in curl); §7 Day-2 (Admin > Service Status, or the Console7 flag); §8; §9 (Playwright skips with `[SERVICE-GATE]` when services are off).
- `.claude/rules/llm-conduct.md` rule 2: a `[SERVICE-GATE]` skip is not a pass; quote the line.
- Reserve the `/System` connection name `llm`.

## Open item for security-reviewer
- MCP vectorSearch `refRecord = null` fallback (`Am7ToolProvider.java:159-172`): check whether `findByEmbedding` filters by organization.
