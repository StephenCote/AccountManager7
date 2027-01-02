# Chat Workflow — Design & Implementation Plan

**Status (2027-01-02, from the commits and a code read; nothing was run for this line):** W0 and W1 done; W2 partly done (see its row in §7); W3 incomplete (no `llm.call` step is registered); W4 and W6 (now the `history.prune` token strategy only) not started; W5 moved to later phase L with web search and any persona concept (§7.1, scope change 2027-01-02: no persona model, no LiteLLM / Langfuse in workflow tests); W7 partly done (workflow session routes, `…/interactions`); W8 partly done (editor `features/chatWorkflow.js`, no dry-run panel, §10.1 #17); W9 not checked. All of it is committed on `main` as G0–G9 (2026-12-30 → 2027-01-01; G9 = W2) plus the G9 UAT / Patch commits. Fixed UAT items: §10.1 (#54, #55) and the G9 UAT commits; open UAT items: §12.
**Date:** 2026-12-30
**Scope:** Objects7 (`olio.llm`), Service7 (`ChatService`, `WebSocketService`), Ux752 (`features/chat.js`, new workflow editor).

Decision markers: **✓ FOLLOWING INSTRUCTIONS** = from the request; **⚠ MY JUDGMENT** = needs Stephen's sign-off.

**Compatibility policy (Stephen, 2026-12-30): no backward compatibility.** Superseded fields, models, endpoints and code paths are **removed**, not deprecated in place. There is no legacy compiler, no lazy backfill, and no dual-format readers. **`olio.llm.promptConfig` is removed** (§4.10), and other lingering deprecations in scope are cleaned up (§11). What this means for data:
- Fields removed from model JSON leave orphaned **columns** until a boot with the column-drop switch on: `database.dropColumns` (Service7 `web.xml`) / `db.schema.dropColumns` (Console7 and test `resource.properties`), default false. At `IOSystem.open()` (`IOSystem.java:152`) it runs `DBUtil.generateDropColumnSchema` → `ALTER TABLE … DROP COLUMN IF EXISTS` for every column no longer in the model; it never drops tables or participation tables. Whether and when to flip it is Stephen's call; sessions never flip it.
- Existing chatConfigs, chatRequests and promptConfigs in `am7test` are not migrated. Sessions created before the change are expected to stop working, and library content is re-seeded by `/chat/library/init`.
- The golden wire-request harness (W0) **stays**. It is a regression net for moving ~4k lines of code, not a compatibility mechanism: the *standard* workflow must produce the same wire request as today's pipeline for the captured fixtures, except where a change is deliberate and recorded.

---

## 1. Goals (from the request)

1. A `chatConfig` **and/or** a `chatRequest` can name a **workflow**.
2. All current hard-coded chat logic (memories, tokens/pruning, keyframes, interactions, policy, title, RAG…) becomes **workflow steps**.
3. A chat turn **executes the workflow**.
4. Each `chatRequest` is paired with its **own workflow execution instance** (foreign ref), so steps can cite **other chatConfigs** rather than bolting an `analyzeModel` onto the conversation's config.
5. Refactor characters into **personas** (keep the `olio.charPerson` ref for now).
6. RAG becomes **optional, parameterized steps** instead of hard-coded `getDataCitations`.
7. A **no/low-code workflow editor** in Ux752 using an OSS npm library that works with Mithril.

## 2. What exists today (survey summary, 2026-12-30)

### 2.1 The turn is a fixed method sequence with no extension point
A turn is `ChatListener.sendMessageToServer` (WS, `ChatListener.java:102`) **or** `ChatService.chat` (REST, `ChatService.java:564`). The two are **copies** of each other: admission → `getDataCitations` → `getChat` → citation wrap → `continueChat`. WS also adds interaction history. Inside `Chat.continueChat` (`Chat.java:1015`) and `ChatListener.oncomplete` (`ChatListener.java:331`), the discrete stages are:

| # | Stage | Where | Gate fields | Own LLM call |
|---|---|---|---|---|
| S1 | Admission (+ first-turn prompt build) | `ChatUtil.admitChatRequest :2169`, `Chat.getChatPrompt :6419` | chatConfig, promptConfig/Template | no |
| S3 | RAG citations (tags / chat history / charPerson / document / PageIndex) | `ChatUtil.getDataCitations :1752` | `usePageIndex`, `data`, `contextRefs`; k / threshold **hard-coded** | embeddings |
| S5b | Interaction history (WS only) | `ChatListener :202` | both characters | no |
| S6b | Slash commands | `Chat.checkAction :2740` | — | no |
| S6d | Wardrobe tokens (in) | `Chat.applyWardrobeTokens :3422` | — | no |
| S6e | System prompt refresh + **memory recall** | `refreshSystemPrompt :1689`, `retrieveRelevantMemories :5728` | `memoryBudget`, `memory*`, characters | embeddings |
| S6g | Image tokens → tags | `buildImageMcpContext :1816` | — | tagger svc |
| S6h | Agentic chain | `detectAndRouteAgentic :2002` | `agentEnabled` (**not declared in the model, so dead**) | yes |
| S6i | Reminders | `newMessage :4488` | `assist`, `remindEvery` | no |
| S7 | Prune + cadence triggers (keyframe / memory / interaction) | `pruneCount :3704`, `check*Trigger :3729/:3854/:3956` | `prune`, `messageTrim`, `*Every`, `last*At` | no (deferred) |
| S8 | Wire build: echo steering, recall note, `@[ref]`s, wardrobe filter, strip reasoning | `chatInternal :4600-4861` | `echoSuppression*` | — |
| S8 | **Main generation** | `chatInternal` → `openOutboundStream :5625` | `model`, connection, chatOptions | **yes** |
| S9 | Mid-stream policy | `:5583` | `policy`, `policyTemplate` | no |
| S10.1 | handleResponse (wardrobe out, quality score) | `:3460`, `:3508` | `qualityEvaluatorEvery` | no |
| S10.3 | Heuristic policy + compliance | `evaluateResponsePolicy :1173` | `complianceCheck*` | compliance: yes |
| S10.4 | Autotune | `handleAutotuning :1320` | `autoTune*` | yes |
| S10.5 | Save session + chat-history vectors | `saveSession :1427`, `createNarrativeVector :2074` | `persistSession` | embeddings |
| S10.6-8 | Keyframe, memory extraction, interaction extraction | `:4023`, `:4103`, `:4291` | `keyframeEvery`, `extractMemories`, `extractInteractions` | yes ×3 |
| S10.9 | Auto title/icon | `generateChatTitleAndIcon :1445` | `autoTitle` | yes |

**Every side-task LLM call reuses the conversation's chatConfig + connection and swaps only the model string to `analyzeModel`.** The one exception is summarization (`ChatUtil.resolveSummaryChatConfig :982`, a named "contentAnalysis" config), which already shows the pattern this design generalizes.

**State problems the workflow should fix:**
- Cadence markers (`lastKeyframeAt`, `lastMemoryExtractionAt`, `lastInteractionAt`) are **persisted on chatConfig**. Every session that shares the config (and is not forked by `getOrForkSessionChatConfig`) also shares those markers.
- Per-turn state lives on `Chat` fields and thread-locals (`pendingUserMessage`, `pendingRecallNote`, `pending*Snapshot`, `PromptUtil.setMemory*`).
- Locks are static maps keyed by chatConfig objectId.

### 2.2 Existing workflow-like models: none is reusable as-is

| Model | Persisted | Graph | Per-run state | Verdict |
|---|---|---|---|---|
| `tool.plan` / `tool.planStep` (Objects7 models, Agent7 `ChainExecutor`) | **no** (`ioConstraints: undefined`) | linear `step` int; LLM router can splice in ≤3 steps | in-memory map | Useful vocabulary (`StepTypeEnumType` LLM / RAG_QUERY / POLICY_GATE / TOOL, `{{var}}` context). **Bug:** `planStep.chatConfigName` is read and then ignored (`ChainExecutor.java:219` vs `:238-244`), so per-step configs do not work in Agent7 today. |
| `olio.pb.workflow` / `node` / `binding` / `run` / `artifact` | yes | true DAG, acyclicity check, `nextRunnable`, staleness hashing | **on the node** (no per-run node state) | PictureBook-specific throughout: required `book` FK with one workflow per book, closed `PbNodeTypeEnumType`, image-artifact bindings, book-style input hash. Do not generalize it. Copy its patterns. |
| `AsyncJobRegistry` / `JobService` | in-memory | — | job status/progress | Generic. Correct carrier for async post-turn work and dry runs. |
| `ResponsePolicyEvaluator` `IOperation` classes | config-loaded | — | — | The only config-driven pluggable step today. Becomes the policy step's implementation. |

**Decision (⚠ MY JUDGMENT, consistent with the survey):** create new persisted models in `olio.llm` for the chat workflow. Factor the **pure-graph** helpers out of `PbGraphUtil` (three-colour DFS acyclicity, adjacency, ready-set) into a shared `org.cote.accountmanager.util.GraphUtil` that both engines call. PB itself is not changed beyond calling that utility.

**Agent7 is out of scope** (Stephen, 2026-12-30): it was an experimental dynamic-plan harness, and to his knowledge it is unused and incomplete. It is **not** integrated, reused or fixed. I checked for a legitimate reason to reuse any part of it and found none:
- `tool.plan` / `StepTypeEnumType`: the string-keyed step registry (§4.3) is more flexible, and the enum would have to be extended anyway.
- `{{var}}` chain context: slots (§3.2) cover it, with types.
- `tool.chainEvent` / `ChainManager.js`: a new `workflowEvent` chirp is cleaner than overloading the chain one.
- `memoryExtractionChain*.json`: no main code references them.
- The per-step `chatConfigName` bug (`ChainExecutor.java:238`) is left as is.

**Agent7 regression requirement:** Agent7 compiles against Objects7 (`Chat`, `ChatUtil`, the `tool.*` models), so every phase must keep `mvn -o -pl AccountManagerAgent7 compile` green and leave Agent7's existing tests no worse than before.

**Minimal Agent7 refactor (Stephen, 2026-12-30), limited to what the Objects7 removals force:**
- **promptConfig → promptTemplate:** `AgentToolManager` (`getCreatePromptConfig`, plan / step prompt configs built from the `system` list, `:190-255, :343, :621-700`) and `ChainExecutor` (`:218-238, :481-487, :563-564`) build a promptTemplate (or plain system / user messages) instead. The `tool.plan.planPromptConfigName` and `tool.planStep.stepPromptConfigName` / `promptConfigName` fields (Objects7 models) are renamed `*PromptTemplateName`. Resource prompts `planPrompt.txt`, `chainRoutePrompt.txt` and `memoryExtractionChain*.json` that name promptConfig fields are updated.
- **`new Chat(user, cfg, pcfg)` → `new Chat(user, cfg)`** at Agent7 call sites.
- **Drop the `setEnableKeyFrame` calls** (`AgentToolManager:198/256/344`, `ChainExecutor:239/488`). The flag is never read by `Chat` today, so this changes nothing.
- **`MemoryUtil.extractMemoriesFromResponse`** (the array parser) is **kept**, because `AM7AgentTool:232` uses it, even though the chat V2 extraction path is removed.
- **Tests:** `TestChainExecutor`, `TestMemoryPhase2`, `TestKeyframeMemory`, `TestMemoryDuel`, `TestAgent` fixtures switch to promptTemplates. `TestAgentChatBridge:116-125` tests the `Chat.detectAndRouteAgentic` hook that §11 deletes, so that case goes **with** the code it tests; this is flagged here, not done quietly.
- **Not done:** no behaviour fixes. The per-step `chatConfigName` bug stays, as do the plan/route logic and the `tool.plan` structure.

**Chain surface removed (Stephen, 2026-12-30: "an early workflow prototype").** `POST /chat/chain`, `GET /chat/chain/status/{planId}`, the WS `chain` handler (`WebSocketService.handleChainRequest`, a copy of `ChatService.runChain`), the unreferenced `sockets/ChainEventHandler.java` (KI-102), Ux `ChainManager.js` and the `chainEvent` routing in `pageClient.js:494-499` are all deleted in W0. These were Service7's only imports of Agent7. Agent7 itself is untouched beyond the minimal refactor above. Whether Service7's POM dependency on Agent7 can then be dropped is checked in W0.

### 2.3 Ux
- Mithril **2.2.8**, Vite 6, Tailwind 3. **No graph library installed.**
- One hand-rolled Mithril + SVG DAG editor already exists: `features/pictureBookWorkflow.js` (2071 lines). It has pan/zoom, node drag, port-drag edges and Bézier edges, with geometry tests.
- There is no `forms.chatRequest`. `forms.chatConfig` carries ~75 flat fields (`formDef.js:5475`).

---

## 3. Concepts

```
olio.llm.workflow  (reusable definition, ~/Chat/Workflows or the library)
   └── steps[]: olio.llm.workflowStep   (type key + params + optional chatConfig/promptTemplate/condition)
   └── edges[]: olio.llm.workflowEdge   (from → to, optional condition)

olio.llm.chatRequest ──foreign──► olio.llm.workflowInstance   (1:1, unique to the request)
                                     ├── workflow (resolved FK, pinned per turn)
                                     ├── state (cadence counters, per-step durable state)
                                     └── lastTrace (per-step status/timing of the last turn)

Turn execution = WorkflowEngine.runTurn(instance, TurnContext)
   TurnContext = typed blackboard of named slots
                 (input.message, rag.citations, memory.recall, prompt.system, wire.request,
                  response.text, …) + references (user, chatRequest, chat, personas)
```

### 3.1 Phases (⚠ MY JUDGMENT, the central design choice)
A chat turn is not an arbitrary DAG. It has one streamed generation that the user is waiting on. So the workflow is a DAG **constrained to three phases**:

| Phase | Runs | Sync? | Purpose |
|---|---|---|---|
| `pre` | before generation | **blocking** (the reply waits for the phase), but independent steps **run in parallel** on the engine executor (§4.2.1) | build context slots, compose prompt, shape the wire request |
| `generate` | exactly **one** primary step (default `llm.generate`) plus optional stream observers (mid-stream policy) | streamed to the client | the user-visible reply |
| `post` | after `oncomplete` | **async**, independent steps in parallel (§4.2.1) | persistence, extraction, analysis, title, policy, autotune |

Within a phase, steps form a DAG (edges, slot dependencies, conditions), and **every phase runs its ready set concurrently** (§4.2.1). That matters most in `pre`, where the user is waiting: today the context stages run one after another, so time-to-first-token is their **sum**; in the workflow it is the **critical path**. A **cross-phase edge** is legal only forward (pre→generate→post). The editor renders the three phases as swim-lanes, with parallel branches side by side.

Why not a free DAG: a free DAG lets a user build workflows where nothing streams, where two steps both stream, or where the reply waits on a post-turn extraction. Phases make those invalid by construction while keeping the editor simple. A use case that needs, for example, *draft → critique → revise* is still expressible: `llm.call` steps in `pre` produce a draft into a slot, and `generate` streams the revision. **This is the main thing to test against your use cases.**

### 3.2 Slots instead of ports
Steps read and write **named, typed slots** on the `TurnContext` instead of wiring per-port bindings. Edges express ordering and conditions. A slot dependency also implies an ordering edge, which the validator adds or checks. This matches how the pipeline already composes (thread-locals → `${memory.*}` tokens) and keeps the editor no-code: a step's form lets you pick which slot to read and which to write.

Slot types: `text`, `textList`, `mcpBlocks` (list of MCP context strings), `messages`, `record`, `json`. Each step descriptor declares `reads` and `writes`. The validator rejects a read that no upstream step writes, unless the slot is built in (`input.*`, `session.*`).

**Prompt composition consumes slots.** `PromptBuilderContext` gains a slot-backed replacement stage, so `${slot.memory.relationship}` / `${slot.rag.citations}` work in templates. The current `${memory.*}` tokens are kept as aliases. This **replaces the consumed-on-read `PromptUtil.setMemory*` thread-locals**, which is the fragile part today (`injectMemoryThreadLocals`, `Chat.java:6413`).

### 3.3 Conditions
A step or edge `condition` reuses **`PromptConditionEvaluator`'s DSL** (already evaluated against chatConfig for promptSections), extended with:
- `turn` (turn number), `every(N)` / `since(stepKey) >= N` (replaces `*Every` + `last*At`)
- `slot.<name>.empty`, `slot.<name>.size`
- `persona.system.<field>`, `config.<field>` (the existing chatConfig form)
- `echo(input) < 0.7` (replaces `keyframeSkipEchoThreshold` / `memorySkipEchoThreshold`)

There is still no scripting. The DSL stays a small, auditable evaluator.

**Character text is template driven (decided 2026-12-30).** Stephen: "this should be entirely prompt template driven, so like openChat + prompt template conditions should only inject char references if condition is met; if a person puts a token in the wrong place w no condition that's user error." The code no longer decides whether character text appears. `PromptBuilderContext` loads each side independently, with no pair rule. A token for an absent character resolves to **blank**: there is no neutral filler, and `PromptUtil.replaceMissingCharacter` empties every `${system.*}` / `${user.*}` token on that side. Intro messages follow only `assist` (the G1 `!hasPair` intro branch in `Chat.java` is gone). The shipped chat templates (`openChat`, `rpg`, `memoryChat`, `sms`) put every character-bearing section behind a condition naming the side(s) it uses: `systemCharacter`, `userCharacter`, or `systemCharacter&&userCharacter`. Sections that mixed character lines with general lines were split, so the general lines still ship: `assistantIntroCommon`, `userConsent`, and sms `characterRules`. `media` / `wardrobe` need both sides, because `${image.*}` / `${outfit:…}` act on the system character's own portrait and apparel. A condition has to cover character text that arrives through **promptConfig content behind a token**, too, not only `${system.*}` / `${user.*}` written in the section. In the default promptConfig, `systemNlp` / `assistantNlp` name the user, `episodeRule` and `setting` name both, and the `response` / `revision` rule parts name one or both. rpg therefore keeps `${episodeRule}`, `${nlp}` and `${scene.auto}` in sections conditioned on `systemCharacter&&userCharacter`, and `${nlpWarn}` in an assistant section under the same condition, between `${assistCensorWarn}` and the rest of the assistant intro as before (verifier rounds 3 and 4, 2026-12-30). rpg's RULES block is split so the pair case still reads `RULES:` / `1) ${episodeRule}` / `${censorWarn}`, and a session with only a system character gets `1) Always stay in character.` from a `soloRule` section under `systemCharacter&&!userCharacter` (`TestChatW0Seams#rpgRulesKeepStayInCharacterPerPresence`). The `rules` header section is conditioned `systemCharacter||rating==AO||rating==RC`: it appears only when a rule follows it (episodeRule or soloRule need a system character; the censor line needs AO or RC), so a session with no system character and a non-AO/RC rating gets no `RULES:` header at all (Stephen, G3 hand-back 2026-12-30; `PromptConditionEvaluator` compares an enum by `toString`, case-insensitively). `TestChatW0Seams#absentSideLeavesNoPromptConfigCharacterText` composes every shipped chat template, role and presence combination with NLP, `includeScene`, AO and E ratings and an episode switched on, and fails if any promptConfig line naming an absent side appears. The legacy promptConfig path has no conditions, so its bare tokens simply go blank. `${dynamicRules}` is built in code from promptConfig parts, so a template selects the parts it wants: `${dynamicRules:part,…}` takes any of `PromptUtil.DYNAMIC_RULE_PARTS` (`episode`, `stayInCharacter`, `censor`, `response`, `nlp`, `revision`, `clarification`), in the given order, numbered from 1, and `${dynamicRules}` stays the full default list. Which parts name a character depends on the promptConfig, so the template chooses, not the code. memoryChat ships `${dynamicRules}` only under `systemCharacter&&userCharacter`; openChat ships `${dynamicRules:episode,stayInCharacter,response,nlp,revision,clarification}` there (every default part except `censor`, in the default order). Otherwise memoryChat ships `RULES:` + `${dynamicRules:censor,clarification}`, and openChat `RULES:` + `${dynamicRules:clarification}`, because openChat's `intro` already carries `${censorWarn}`. So openChat carries the censor warning exactly once in every presence combination, as do memoryChat and rpg; sms has none (`TestChatW0Seams#censorWarningAppearsOncePerTemplate`, Stephen G3 hand-back 2026-12-30: the pair-case duplicate was fixed, not kept). With assist on, `Chat.getMessageOffset` assumes an assistant intro exists. Every shipped template therefore keeps one: sms has an `assistantIntroNoUser` fallback under `!userCharacter`, and `Chat` logs a WARN when a template composes an empty assistant intro with assist on. Ux752's "Characters are only used when both are set" note was removed (`chatCharacters.spec.js` now asserts it is absent). The Characters tab's "template doesn't use character fields" warning (`chat.js templateCharacterUse`) also counts the promptConfig-fed tokens above (`${nlp}`, `${nlpWarn}`, `${episodeRule}`, `${scene.auto}`, bare `${dynamicRules}` or a selector naming `episode` / `response` / `revision` / `nlp`) and the tokens PromptUtil builds from the character records (`${ageGuidance}`, `${profileComparison}`, `${profile.*}`, `${firstSecondName}`, `${perspective}`, `${scene}`, the pair `${memory.*}` text except `memory.count`). So openChat no longer gets the warning; a template like `coding`, with no character fields at all, does (`chatTemplateCharacters.test.js`). Quick chat sessions use memoryChat (since `4fac94cf`); the spec used to assume openChat. The spec switches the session to `coding` over REST and clears only the client cache (`am7client.clearCache(0, true)`) before reloading, never the toolbar's server-wide `/cache/clearAll`. Tests: `TestChatW0Seams#legacyPromptConfigResolvesAbsentCharacterTokensBlank`, `#templateConditionsDecideCharacterText`, `#dynamicRulePartsAreTemplateSelectable`. Seeding is create-only (`ChatLibraryUtil.populatePromptDefaults`), so an org seeded earlier keeps its old library content until an administrator refreshes it: `POST /rest/chat/library/prompt/init?refresh=true` (`AdminMaintenanceUtil.seedPromptLibrary(user, allOrganizations, true)`, decided 2026-12-30). It has the same gate and scope as the create-only seed: `requireAdministrator`, and `allOrganizations` limited to /System administrators. It overwrites every shipped-name prompt template **and** prompt config already in `/Library` with the resource content, applied to a fresh factory instance (content fields only; identity, owner, group and name are untouched; `sections` is an embedded list, so one PATCH replaces it). It writes as each org's admin user, who owns `/Library`, through `AccessPoint`. It reports each entry as `refreshed` or `unchanged`, the latter not written, so the refresh is idempotent. It clears the prompt model caches and records an audit row. Admin edits to shipped-name records are lost by design (Stephen: no backward compatibility). There is no Ux button and no Console7 command. Tests: `TestPromptLibraryRefresh` (Objects7) and `TestPromptLibraryInitRest#TestRefreshIsAdministratorOnlyAndOverwritesStaleTemplates` (Service7). `PromptConfigValidator` accepts a selector only in the exact form the composer replaces (letters and commas, no spaces) with every part known (`PromptUtil.isKnownDynamicRuleSelector`; `TestPromptConfigValidatorSelector`). The legacy promptConfig chat path (a promptConfig and no promptTemplate) keeps `${dynamicRules}` and its bare character lines. With no characters it renders `You (the LLM) control .`, which counts as user error (Stephen 2026-12-30): use a promptTemplate for character-less sessions. Retiring that path is deferred.

---

## 4. Backend design (Objects7)

### 4.1 New models (`models/olio/llm/`)

**`olio.llm.workflow`**: inherits `data.directory`, `common.description`
| Field | Type | Notes |
|---|---|---|
| `steps` | list → `olio.llm.workflowStep` | foreign, owned |
| `edges` | list → `olio.llm.workflowEdge` | foreign, owned |
| `graphVersion` | int | bumped on any structural edit; recorded in the trace |
| `extends` | string | optional parent workflow name, same idea as `promptTemplate.extends` (library "standard" + user overrides) |
| `workflowStatus` | enum DRAFT / VALID / INVALID | set by the validator; INVALID refuses at admission |

**`olio.llm.workflowStep`**: inherits `data.directory`. **Both forms are supported (Q4, decided 2026-12-30):** a workflow's steps may be embedded in the workflow (as `promptSection` is in `promptTemplate`: simple PATCH, no per-step PBAC) or reference a foreign `olio.llm.workflowStep` row (shared across workflows and individually permissioned, e.g. "my memory-extract step with the Analyst config"). A foreign step is read as the invoking user, like any other foreign record. The W1 model work has to define how the two forms sit in one ordered list.
| Field | Type | Notes |
|---|---|---|
| `key` | string | unique within the workflow; slot namespace + `since(key)` |
| `stepType` | string(64) | registry key, e.g. `memory.recall` (§4.3). **String, not enum**, so another module (e.g. ISO42001) can contribute types without editing an Objects7 enum. |
| `phase` | enum PRE / GENERATE / POST | |
| `enabled` | bool | |
| `condition` | string | DSL §3.3 |
| `chatConfig` | model → `olio.llm.chatConfig` | foreign, optional. **The per-step config this whole design is for (goal 4).** Null ⇒ the session's chatConfig. |
| `promptTemplate` | model → `olio.llm.promptTemplate` | foreign, optional |
| `params` | string (JSON) | validated against the step descriptor's param schema |
| `reads` / `writes` | list\<string\> | slot bindings (defaulted from the descriptor) |
| `onError` | enum CONTINUE / SKIP_DOWNSTREAM / FAIL_TURN | default CONTINUE for `post`, FAIL_TURN for `generate` |
| `timeoutSeconds` | int | default from `analyzeTimeout` |
| `ordinal`, `canvasX`, `canvasY` | int | editor layout (PB pattern) |

**`olio.llm.workflowEdge`**: embedded: `from`, `to` (step keys), `condition`.

**`olio.llm.workflowInstance`**: inherits `data.directory`
| Field | Type | Notes |
|---|---|---|
| `workflow` | model → `olio.llm.workflow` | foreign, the resolved workflow |
| `turnCount` | int | |
| `state` | string (JSON) | per-step durable state: cadence markers (`memory.extract.lastAt`), retry counts, anything a step needs across turns. **Replaces `lastKeyframeAt` / `lastMemoryExtractionAt` / `lastInteractionAt` on chatConfig.** |
| `lastTrace` | string (JSON) | per-step `{status, startedAt, ms, skippedReason, error, llmTraceId}` for the latest turn |
| `traceLevel` | enum NONE / LAST / HISTORY | ⚠ HISTORY appends per-turn traces to a `data.data` blob; see Q2 |

**`olio.llm.chatRequest`** gains `workflow` (foreign, optional; overrides chatConfig) and `workflowInstance` (foreign, created lazily on first turn). **`olio.llm.chatConfig`** gains `workflow` (foreign, optional).

**Resolution order** (✓ goal 1): `chatRequest.workflow` → `chatConfig.workflow` → the library **`standard`** workflow (§4.6). If the library has not been initialized, admission fails with "chat library not initialized" rather than creating anything on a read. Each `data.directory` model is created **as the requesting user** in their `~/Chat/Workflows` group. Library defaults are read-only shared records (§4.8).

### 4.2 Engine
```
ChatTurnRunner            (NEW, Objects7: the single turn entry point; REST + WS both call it)
  ├─ admit()              existing ChatUtil.admitChatRequest
  ├─ resolveWorkflow()    request → config → library "standard"
  ├─ getCreateInstance()  as the user, via AccessPoint (write path, not a read-path create; see §4.8)
  ├─ WorkflowEngine.runPhase(PRE, ctx)          sync, topological + conditions
  ├─ WorkflowEngine.runGenerate(ctx, listener)  streams; observers attached
  └─ (on complete) WorkflowEngine.runPhase(POST, ctx)  async, slot/pressure-bounded
        └─ persist instance.state + lastTrace (PATCH identity + changed fields only)
```
- **Kills the REST/WS duplication.** `ChatService.chat` and `ChatListener.sendMessageToServer` become transport: build the `TurnContext` input and pick stream or buffer. Interaction history becomes a step, so REST gets it too, which is a behaviour change (Q6, dropped 2026-12-30: parity is intended).
- `Chat` stays as the **LLM transport + session holder** (`chatInternal`, `openOutboundStream`, stream parsing, watchdogs). The feature logic moves out of it into step classes. Today `Chat.java` is ~6.5k lines; most of that is feature logic that becomes steps.
- Scheduling uses the PB algorithm from the shared `GraphUtil`: ready = all inbound edges satisfied or skipped, and condition true. Ties break by `ordinal`.
- **Per-step chatConfig execution:** a step with its own `chatConfig` gets a `Chat` built from **that** config, its own connection and its own `requireLlmEnabled` check, **resolved as the requesting user through AccessPoint**. A step can therefore never reach a config the user cannot read. The async slot key becomes the **step's** chatConfig objectId, so a separate analysis server no longer queues behind the conversation's server.
- Per-org rule (architecture.md): step configs travel with the call. Nothing is pushed into `IOContext` singletons.

### 4.2.1 Parallel step execution (✓ Stephen, 2026-12-30: "factor in parallel step processing")

**Scheduling.** Each phase runs a ready-set loop (the PB `GraphUtil` algorithm). Every step whose inbound edges and slot dependencies are satisfied (or skipped), and whose condition is true, is dispatched **at once** onto a bounded engine executor. When a step finishes, the engine recomputes the ready set. The phase ends when every step has reached a terminal state (done, skipped, failed). `ordinal` decides dispatch order only when the executor is saturated. It no longer means "runs before".

Typical shape of the `standard` workflow:
```
pre:   input.command ─┬─ rag.vector ──┐
                      ├─ rag.document ┼─ rag.dedup ─┐
                      ├─ memory.recall ─────────────┤
                      ├─ memory.timeline ───────────┼─ history.prune ─ prompt.compose ─ wire.*
                      ├─ memory.relationship ───────┤
                      └─ context.images ────────────┘
post:  session.save ─┬─ vector.chatHistory
                     ├─ memory.episode / memory.extract
                     ├─ policy.compliance ─ policy.autotune
                     └─ session.title
```

**Slot semantics under concurrency** (what makes parallel results deterministic):
1. **Snapshot reads.** A step sees an immutable snapshot of the slots written by steps that **completed before it was dispatched** and that it depends on. It never sees a sibling's half-written output.
2. **Buffered writes, merged in ordinal order.** A step writes to its own output buffer. The engine commits the buffer when the step completes. A slot may be written by **one step per phase**, unless its descriptor declares it an **accumulator** (`rag.citations`, `mcpBlocks`). Accumulators merge **by step ordinal, not completion order**, so a turn produces the same prompt however the threads happened to finish. The validator rejects two writers of a non-accumulator slot in the same phase.
3. **The golden harness (W0) runs each fixture repeatedly with randomised completion delays** and asserts byte-identical wire requests. That is the test of rules 1–2.

**Limits (folds R11 into the engine).** Parallelism only helps where the resources are actually separate:
- **Per-connection limiter**, keyed by the step's resolved `system.connection` (server URL + model), with a max-concurrency setting on the connection (default 1 for a direct Ollama endpoint, higher for LiteLLM / Azure). Two `llm.call` steps on the same single-GPU Ollama **queue**; they do not overlap. Parallelism pays off across servers (analysis on a separate config, goal 4), for embeddings versus generation, and for non-LLM steps (DB reads, vector search).
- In `pre` the limiter **queues** (with the step's timeout). Today's `AsyncLLMSlotRegistry.tryAcquire` is **skip-if-busy**, which is right for optional post-turn work but wrong for a step the reply needs. So the limiter has both modes: `queue` (default in `pre`), and `skip` (the current behaviour, default for cadence-driven `post` steps).
- **Fan-out caps**, because workflows are user-authored: max concurrent steps per turn, per user and per JVM, plus a validator cap on steps per phase. A workflow with 30 parallel `llm.call` steps is refused at validation; it is not merely slow.
- The shared `TurnContext.budget` (§4.5) is **reserved up front** by declared share, not first-come, so parallel recall and RAG steps cannot starve each other.

**Thread context.** Steps run on executor threads, not the request thread, so anything carried in a `ThreadLocal` stops working. Inventory (grep 2026-12-30):

| ThreadLocal | Disposition |
|---|---|
| `PromptUtil.pendingMemory*` (7), `Chat.injectMemoryThreadLocals` | **deleted.** Slots replace them (§3.2). This has to land **before** parallel dispatch is switched on. |
| `PromptUtil.chatTime` | becomes a `TurnContext` field that `prompt.compose` reads |
| `Chat.LAST_CALL_*` (error, unreachable, stalled, runaway, finish reason), `memoryExtractionFailure`, `analyzeTimeoutOverride` | stay **valid**, because a step makes and inspects its call on one thread. But a step must read them on the same thread that made the call. The engine wraps each step so they are cleared on entry and copied into `StepResult` on exit. |
| `LLMConnectionManager.currentCallLabel` | set by the engine wrapper from `step.key` on the worker thread (it labels streams for the Ux pressure view) |
| `LLMConnectionManager.cancelScope` (KI-74) | **one scope per turn, bound on every worker thread** by the wrapper, so stop / disconnect aborts all of the turn's in-flight calls, not only the request thread's |
| `AuditUtil.lastAudit`, `PolicyUtil.foreignPolicyDepth`, `CryptoUtil` digests | per-thread by design; no change. ⚠ to verify in W1: callers that read `lastAudit` across a step boundary |

The user, the chatRequest and the resolved configs travel in `TurnContext`, and every `AccessPoint` call takes the user explicitly, so PBAC needs no thread context.

**Cancellation and failure.** A `FAIL_TURN` failure in `pre` cancels its running siblings (cancel scope) and fails the turn. `CONTINUE` / `SKIP_DOWNSTREAM` affect only the step's own dependents. User stop or client disconnect cancels `pre` and `generate`. `post` work that was already admitted runs to completion, consistent with architecture.md's "a switch changed mid-run must not abort admitted work".

**Across turns.** Turn N's `post` can still be running when turn N+1's `pre` starts. That is deliberate (the reply must not wait for extraction), with three rules:
1. `pre` reads **persisted** data only. A `post` result from turn N that is not yet committed is simply absent in N+1 (this is the existing behaviour for memory extraction).
2. A per-**instance + step-key** lock serialises the same step across turns (`skip` or `queue`, per descriptor). Two turns' `memory.episode` runs never overlap on one conversation; this replaces the per-chatConfig `activeKeyframes` / `activeMemoryExtractions` maps.
3. `instance.state` is one JSON blob, so concurrent steps writing it would lose updates. The engine keeps **one in-process writer per instance**: steps return state deltas keyed by `step.key`, and the writer merges them and PATCHes `state` (identity + `state` only). Cross-JVM bound, stated plainly: a second JVM running turns on the same conversation (not a supported setup) could still lose a delta. If that ever matters, per-step state rows replace the blob.

**Trace.** `lastTrace` records `queuedAt`, `startedAt` and `ms` per step plus the turn's critical path. LLM Debug shows the steps as lanes, so you can see what overlapped and what waited on the limiter. Each parallel LLM call is still its own Langfuse span under the turn trace.

**Tests (W1 exit):** (a) two independent 2-second stub steps in `pre` finish in about 2 s, not 4; (b) two `llm.call` steps on one connection with limit 1 do not overlap (from their trace timestamps); (c) accumulator merge order is ordinal-stable across 50 randomised runs; (d) a `FAIL_TURN` step cancels a sibling's in-flight stream (verified via `LLMConnectionManager`'s active-stream count); (e) back-to-back turns on one session never run `memory.episode` concurrently, and `instance.state` keeps both turns' deltas.

### 4.3 Step registry (no reflection)
```java
public interface IWorkflowStep {
    StepDescriptor descriptor();           // type key, phase(s), param schema, reads/writes, label, category
    StepResult execute(TurnContext ctx, BaseRecord stepRec) throws WorkflowException;
}
WorkflowStepRegistry.register(new MemoryRecallStep());   // explicit, at startup
```
- Objects7 registers its built-ins in a `ChatWorkflowSteps.use()` call (same idea as `OlioModelNames.use()`).
- Another module (e.g. ISO42001, a bias-check step) registers from its own `use()`, so the **dependency direction stays downward**.
- `Chat.detectAndRouteAgentic` (the reflective Agent7 hook, unreachable because `agentEnabled` is not declared in the model, yet called on every message) is **not ported to a step**. It is deleted with the §11 cleanup, since it lives in Objects7 `Chat`, not in Agent7. Agent7's only test of it is `TestAgentChatBridge:116-125`; see Q11.
- `StepDescriptor.paramSchema` uses the **same field-descriptor shape as `modelDef`/`formDef`**, so the Ux renders step forms with the existing generic form engine (§6.3). `GET /rest/chat/workflow/steps` serves the catalog.

### 4.4 Step catalog (initial): each wraps an existing stage

| Type key | Phase | Replaces (today) | Params (formerly chatConfig fields / hard-coded) | Reads → Writes | Own chatConfig? |
|---|---|---|---|---|---|
| `input.command` | pre | `checkAction` | enabled commands | input.message → (may end turn) | — |
| `input.wardrobe` | pre | `applyWardrobeTokens(in)` | — | input.message → persona overrides | — |
| `context.images` | pre | `buildImageMcpContext` | thumb size | input.message → ctx.images | — |
| `rag.vector` | pre | `getDataCitations` tag/vector branch | **stores**, **k**, **threshold**, scope (tags/contextRefs/data) | input.message → rag.citations | embedding conn |
| `rag.chatHistory` | pre | chatRequest-context branch | which request, format | → rag.citations | — |
| `rag.character` | pre | charPerson-context branch | full / summary, k | → rag.citations | — |
| `rag.document` | pre | document branch (passages + summary notes) | k, threshold, include summary | → rag.citations | — |
| `rag.pageIndex` | pre | `usePageIndex` branch | k, outline budget | → rag.citations | — |
| `rag.query` | pre | *new*: LLM query rewrite before retrieval | template | input.message → rag.query | **yes** |
| `rag.rerank` | pre | *new*: optional LLM / score rerank | topN | rag.citations → rag.citations | optional |
| `rag.dedup` | pre | `getFilteredCitationText` | — | rag.citations → rag.citations | — |
| `memory.recall` | pre | `retrieveRelevantMemories` | budget, layers (pair / person / semantic), **episode-distance recency** (§4.12 item 4; wall-clock half-life only as a tiebreak), interaction valence / threat features, MMR λ, essential importance, dedup, type budget %, injection style | input.message → memory.* | embedding conn |
| `prompt.reminder` | pre | reminder block in `newMessage` | every N | → prompt.reminder | — |
| `history.prune` | pre | `pruneCount` | strategy `count` (today) / **`tokens`** (new, see §4.5), messageTrim | session → wire.messages | — |
| `prompt.compose` | pre | `refreshSystemPrompt` + citation wrap (`userCitation`) | — | all slots → prompt.* , wire.request | — |
| `wire.echoSteer` / `wire.characterRefs` / `wire.stripReasoning` | pre | `chatInternal` wire injections | thresholds | wire.request → wire.request | — |
| `llm.call` | pre/post | *new*, generic | template, output slot, json / text, temperature, max tokens | any → any | **yes** |
| `llm.generate` | generate | `chatInternal` main call | — | wire.request → response.text | optional (route the reply to a different model) |
| `policy.midStream` | generate (observer) | `evaluateMidStreamPolicy` | interval, policyTemplate | stream | — |
| `response.wardrobe` / `response.quality` | post | `handleResponse` | every N | response.text | — |
| `policy.evaluate` | post | heuristic `ResponsePolicyEvaluator` | policy / policyTemplate | response.text → policy.result | — |
| `policy.run` | post | *new* (UAT 5, §10.1 #54): one named policy record or template, independent of the chatConfig | policy (objectId) / policyTemplate | response.text → policy.result.&lt;key&gt; | — |
| `policy.compliance` | post | `ResponseComplianceEvaluator` | every N | → policy.compliance | **yes** |
| `policy.autotune` | post | `handleAutotuning`. It only **suggests** (emits `promptSuggestion`); it does not save variants, despite the stale comment at `Chat.java:1318` | prompts / options | policy.* → suggestion against the step's **promptTemplate** | **yes** |
| `session.save` | post | `saveSession` + tags | — | — | — |
| `vector.chatHistory` | post | `createNarrativeVector` | chunk size, **incremental** (new) | — | embedding conn |
| `memory.timeline` | pre | *new*, replacing what keyframes were for (§4.11), built on this conversation's `olio.event` / `olio.interaction` records. **Keyframes are removed** (Stephen, 2026-12-30: MCP context + memories cover them) | window, max notes, budget share, include linked memories | event interactions → wire-only private note + `slot.timeline` | — |
| `memory.pairHistory` | pre | `GameUtil.getInteractionHistoryContext` (WS only today; unscoped raw search) | limit, scope | character-pair interactions across conversations, read as the user | — |
| `memory.extract` | post | **flat memory extraction** (multi-aspect only; **V2 (array) is removed**, §11). For workflows with no characters (documents, coding, assistant): DISCOVERY, INSIGHT, ERROR_LESSON, FACT … | template, types, max per conversation, echo skip | → memory | **yes** |
| `prompt.analyze` / `prompt.narrate` / `prompt.reduce` | pre (on slash command) | `/analyze`, `/narrate`, `/look`, `/reduce`, episode advance, which today read `promptConfig.systemAnalyze` / `*Narrate` / `userReduce` and **NPE when promptConfig is null** (`Chat.java:2124,2258,2647,2814`) | own template | → response | **yes** |
| `memory.episode` | post | **episodic memory extraction**, the advanced form of `memory.extract` (same category, same cadence / lock / template handling, a different output shape). One LLM call per segment produces the **episode** (`olio.interaction`s: type, claims, drivers, threat, outcomes, `segmentStart` / `segmentEnd`, on `chatRequest.event`) **and its facets** (`tool.memory` rows linked to it). Replaces `InteractionExtractor` + the separate memory call | every N, template, types, max per conversation, echo skip, pairs (Q16c) | → interactions on the conversation event + linked memories | **yes** |
| `session.title` | post | `generateChatTitleAndIcon` | only-if-untitled | → chatRequest.chatTitle/Icon | **yes** |
| `memory.gossip` | post | gossip | threshold, max | → event | optional |
| `memory.relationship` | pre | *new* (§4.12 item 3): computed from the pair's interactions, not stored as RELATIONSHIP memories | lookback, scope | → `slot.relationship`, `${relationship.*}` | — |
| `action.record` | post | *new*, **game-bound workflows only** (§4.12 item 9) | action mapping | → `olio.actionResult` on the event | **yes** |
| `flow.branch` / `flow.end` | any | *new* | condition | — | — |

**The memory step family** (✓ Stephen, 2026-12-30: event / interaction extraction is "just a different type of memory workflow step"). Memory is one category in the catalog and the editor palette, with writers and readers:

| | Flat (facts) | Episodic (interactions + facets) | Derived |
|---|---|---|---|
| **write** (post) | `memory.extract` | `memory.episode` | — |
| **read** (pre) | `memory.recall` | `memory.timeline` (this conversation), `memory.pairHistory` (across conversations) | `memory.relationship` |

All share one step base: cadence (`every N`, `since(key)`), the per-instance + step lock, template resolution, echo skip, `conversationId`, and the PBAC rules in §8 (A5 covers the `$flex` reference writes). A workflow picks a writer the way it picks a RAG store. The `rpg` and character-chat library workflows use `memory.episode`; the assistant / document workflow uses `memory.extract`; a workflow can run both. `memory.recall` reads facet memories regardless of which writer made them, and uses the episode features (valence, episode distance) when a facet has a linked interaction.

**Durable producer / consumer check.** Readers in `pre` consume what earlier turns' `post` steps **persisted**, not a same-turn slot, so the slot validator (§3.2) cannot see the link. Step descriptors therefore also declare `produces` / `consumes` stores (`memory.facts`, `memory.episodes`). The validator **warns** when a workflow has an episodic reader and no episodic writer. It warns rather than refuses because episodes can also come from the game side, for `memory.pairHistory`. The editor shows the warning on the reader node.

Each step's **state** (cadence markers, retries) is keyed by `step.key` inside `instance.state`. The static per-chatConfig lock maps (`activeKeyframes`, `activeMemoryExtractions`, …) become per-**instance + step** locks.

### 4.5 Token handling
Today history trimming is **by message count**, and the only token estimate is chars/4 (`Chat.estimateTokens :6383`). Usage numbers are logged and never fed back (`logOllamaTokenUsage :5414`). In the workflow:
- `history.prune` strategy `tokens`: budget = `num_ctx − max_tokens − (system + slots estimate)`; drop the oldest unpinned messages. Template messages and the latest exchange are pinned.
- `llm.generate` writes `usage.prompt` / `usage.completion` (real counts from Ollama `prompt_eval_count` and OpenAI `usage`) into `instance.state`. The next turn's `history.prune` **calibrates** its chars-per-token ratio from them. No tokenizer dependency is needed.
- A `TurnContext.budget` object is shared by `memory.recall`, `rag.*` and `prompt.compose`. Each step declares a budget share in params, which replaces the separate `memoryBudget` and the PageIndex outline budget.

### 4.6 Library default workflows (no legacy compiler)
There is no compatibility compiler. Default behaviour comes from **library workflow records**, shipped as resources (`olio/llm/workflows/workflow.<name>.json`) and seeded by `/chat/library/init` next to the library chatConfigs and promptTemplates:
- `standard`: today's default pipeline (RAG, memory recall/extract, reminders, prune, policy, save, vectors, title).
- `memoryChat` / `openChat` / `rpg`: matching today's shipped template families.
- `analysis` / `summary`: single-shot analysis, replacing the `contentAnalysis` / `summary` promptConfig + chatConfig pairs.

Side-task LLM steps in the library workflows reference **library chatConfigs** (e.g. `contentAnalysis`) rather than swapping a model string. **`analyzeModel` is removed.** A user who wants a different analysis model points the step at a different config. The golden harness (W0) captures today's wire requests, and the `standard` workflow must match them.

### 4.7 Personas (✓ goal 5)

> **Superseded 2027-01-02 (Stephen): misread requirement.** Goal 5 only meant relabelling the Ux config to say
> "persona" (done). Characters stay `olio.charPerson`; the model below is not built. Any persona concept is in phase L
> (§7.1), at most as a foreign pointer to an identity account, person or charPerson. Kept for the record only.

**`olio.llm.persona`**: inherits `data.directory`, `common.description`
| Field | Type | Notes |
|---|---|---|
| `character` | model → `olio.charPerson` | foreign, optional (✓ "leave ref to charPerson for now") |
| `displayName` | string | used when there is no character |
| `personality` / `voice` / `style` | string | free text that feeds prompts; for non-RP personas (assistant, analyst, editor) that have no charPerson |
| `portrait` | model → `data.data` | optional; falls back to `character.profile.portrait` |
| `promptOverrides` | string (JSON) | optional per-persona prompt variables |
| `defaultWorkflow` | model → `olio.llm.workflow` | optional |

chatConfig **replaces** `systemCharacter` / `userCharacter` with `systemPersona` / `userPersona`. There is no backfill and no fallback. Characters are read in ~15 places in `Chat.java` plus `PromptUtil`, `ChatUtil.applyTags`, `getFormattedChatHistory` (`ChatUtil :3533`, which reads `chatConfig.get(parm + ".firstName")`), `ResponsePolicyEvaluator.buildCharacterJson :347`, `ChatListener :206`, the REST and MCP attach paths, and `vectorChatHistory`'s FKs.
1. Introduce a `ChatParticipants` accessor (`system()`, `user()`, returning the persona and its `charPerson` or null). Route every read through it (W0). This keeps the schema swap in W6 to one file.
2. Swap the fields (W6). Attach `systemCharacter` / `userCharacter` becomes attach `systemPersona` / `userPersona`. Attaching a bare charPerson creates a persona wrapping it, as an explicit user write.
3. `ChatPersonaUtil.customizeOpenChat` creates personas instead of a bare character pair.
4. `vectorChatHistory` keeps its charPerson FKs because memories are keyed by character pair (Q5).
5. **Prompt conditions and tokens** reference `persona.system.*` / `persona.user.*`. `${system.firstName}`-style tokens resolve through the persona: its character when present, its own `displayName` / `personality` otherwise.

Memories stay keyed to **charPerson pairs**. A persona without a character gets memories keyed to the persona itself (`tool.memory` would need a persona FK, Q5).

### 4.8 PBAC and rules that apply here
- **Read paths must not create.** Resolving a library workflow uses `findPath` and treats absence as "library not initialized" (an admission error). Only the explicit "install default workflows" write (`/chat/library/init`) creates them. The `workflowInstance` create happens on the **turn**, which is already a write as the user, never as the org admin.
- Every referenced step `chatConfig` / `promptTemplate` is loaded with `AccessPoint.find` **as the requesting user**. A step whose config is unreadable fails validation with a clear message, not a silent fallback.
- Updates to instance state are PATCHes of identity + changed fields (`newInstance(model, String[])`), and the update result is checked, never discarded.
- Feature gates (the `llm` switch, `connection.enabled`) stay after authorization and record resolution, per step, inside the engine. A gate changed mid-run does not abort admitted `post` work.

### 4.9 chatConfig slim-down (✓ "good time to refactor chat config")
chatConfig keeps what describes **a model endpoint and a conversation's setting**:
`connection`, `model`, `chatOptions`, `stream`, `streamIdleTimeoutSeconds`, `analyzeTimeout` (as the step-timeout default), `systemPersona`/`userPersona`, `rating`, `useNLP`/`nlpCommand`/`useJailBreak`, scene/setting/terrain/universe/world/`includeScene`, `startMode`, `episodes`, `assist`, `workflow`, plus the narrative / interaction refs (`event` moves to `chatRequest`, §4.11).

**Removed from the model** (each moves into the params of the step that owns it, §4.4):
`keyframe*`, `lastKeyframeAt`, `memory*`, `extractMemories`, `lastMemoryExtractionAt`, `maxConversationMemories`, `gossip*` (today read only by the Ux and passed to `/memory/gossip`), `extractInteractions`/`interactionEvery`/`lastInteractionAt`, `echoSuppression*`, `qualityEvaluatorEvery`, `compliance*`, `autoTune*`, `autoTitle`, `usePageIndex`, `summaryWorkers`, `analyzeModel`, `remindEvery`/`messageTrim`/`prune`, `policy`/`policyTemplate`, `deferralPressureThreshold`/`asyncLLMSerializeAllPerChat` (engine limiter, R11), `systemCharacter`/`userCharacter` (→ personas), **`apiVersion` → moved to `system.connection`** (Stephen, 2026-12-30; it is live for Azure URL building in `Chat.java:5639`, `ChatUtil:1274`, `SystemCheckUtil`, Ux `LLMConnector`, all of which read it from the connection afterwards).

`memoryRecallMinSimilarity` (added 2026-12-31 after W0, default 0.45: the Layer 3 cosine cutoff, see KnownIssues KI-119 follow-up) is a `memory*` field and moves with them into the recall step's params; its "0 = recommended default" rule must move with it, because pre-existing rows read the column as 0.

**Also removed (dead or superseded, §11):** `serviceType` (connection dialect; `LOCAL` needs a `ConnectionDialectEnumType` value first), `promptTemplate` (DEPRECATED; `chatRequest` / workflow steps carry templates), `userPrompt` (no reader), `populationDescription` / `animalDescription` (written by `NarrativeUtil:1873`, never read; their `population.*` tokens look unreplaced, unverified).

Columns stay in the DB until Stephen resets (see the compatibility policy at the top). `forms.chatConfig` and the hand-maintained `modelDef.js` entry are edited to match.

### 4.10 Removing `olio.llm.promptConfig` (✓ Stephen, 2026-12-30)
promptConfig is replaced by **promptTemplate + workflow steps**. Every purpose-specific promptConfig field becomes either a section of the conversation's template or **the template of the step that uses it**. That split is what makes removal possible: today a single promptConfig has to hold the analyze, narrate, reduce, citation, reminder and jailbreak prompts because there was nowhere else to put them.

**Template-only sessions are already broken today**, which makes the case for doing this now. With a promptTemplate and no promptConfig, reminders never fire (`Chat.java:4488`), autotune never runs (`:1332`), and citations get no wrapper (`ChatListener:189`). `${system.race}`, `${scene}`, `${nlp}`, `${censorWarn}`, `${user.consent}` and `${perspective}` resolve to "", and `${dynamicRules}` shrinks to one rule. The slash commands NPE. The shipped `rpg` / `memoryChat` / `openChat` templates use those tokens.

#### 4.10.1 Field-by-field disposition

| promptConfig field(s) | Today | Replacement |
|---|---|---|
| `system` / `assistant` / `user` | composed intros | conversation promptTemplate sections (already equivalent) |
| `systemCensorWarning` / `assistantCensorWarning` | `${censorWarn}` / `${assistCensorWarn}`, dynamic rules | sections with `rating in (AO, RC)`; the tokens are removed and the shipped templates edited to use sections. **Content is moved verbatim** (chatRefactor.md §0: no censorship, nothing softened) |
| `systemNlp` / `assistantNlp` | `${nlp}` / `${nlpWarn}` | sections with `useNLP`; `reapplyNlpCommand` keeps working on composed text |
| `userConsentPrefix/Rating/Nlp` | `${user.consent}` inline concatenation | sections with conditions + **new section `join: "inline"`** (concatenate with a space instead of a newline) |
| `responseRules` / `revisionRules` / `clarificationRules` / `episodeRule` | `${dynamicRules}` auto-numbered | sections + **new section `numbered: true`** (composer numbers lines across consecutive numbered sections) |
| `femalePerspective` / `malePerspective` | `${perspective}` | already equivalent: the `rpg` gender-conditional sections; remove the token |
| `scene` | `${scene}`, feeds `${scene.auto}` | `includeScene` section; `${scene.auto}` reads chatConfig scene text only |
| `races` (`olio.llm.promptRaceConfig`) | `${system.race}` / `${user.race}` for race codes | sections with **new `contains` condition** (`persona.system.race contains L`) in a shared `races` template that conversation templates `extend`. `promptRaceConfig` model removed |
| `systemAnalyze` / `assistantAnalyze` / `userAnalyze` | `/analyze`, keyframe, prepended to memory extraction | template of `prompt.analyze` and `memory.extract` (keyframes are removed) |
| `systemNarrate` / `assistantNarrate` / `userNarrate` | `/narrate`, `/look`, episode summary | template of `prompt.narrate` |
| `userReduce` | `/reduce` | template of `prompt.reduce` |
| `userCitation` | citation wrapper (`${user.question}` / `${user.citations}`) | `prompt.compose` param `userTemplate`, using **slot tokens** `${slot.input.message}` / `${slot.rag.citations}` (§3.2). This generalises the wrapper |
| `jailBreak` | wraps the message via `${embmsg}` | same mechanism: `prompt.compose` `userTemplate` gated on `useJailBreak` |
| `assistantReminder` / `userReminder` | periodic injection every `remindEvery` | template of `prompt.reminder` + condition `every(N)`. Fixes the `rpg` template's `userReminder` section, which lands in the user intro today (role `user`) |
| `systemSDPrompt` | `/sdprompt`, **hard-disabled** (`Chat.java:2768`) | delete with `getSDPrompt` / `SDPrompt` |
| `setting` | no reader | delete |
| `outfit` / `userOutfit` / `assistantOutfit` | `ChatUtil.getAutoOutfit`, Console-only, shipped empty | **port** (Stephen, 2026-12-30: Console gives a live test bed without a Tomcat deploy cycle): `getAutoOutfit` / `generateAutoScene` take a promptTemplate (`outfit` / `scene` library templates with real content) instead of promptConfig; Console `OlioAction` auto-outfit / auto-scene options are kept and repointed. The hard-coded outfit string and the commented-out options block are removed |

#### 4.10.2 promptTemplate / composer upgrades this requires
1. **Condition evaluator:** parentheses, `in (…)`, `contains`, enum ordering (`rating >= M`). Evaluation context = chatConfig **+ personas + chatRequest + `turn` / `every()` / slots** (§3.3). Conditional sections stop dropping when chatConfig is null.
2. Section `numbered` and `join` attributes (above).
3. **Slot tokens** `${slot.*}` in `PromptBuilderContext`.
4. **`extends` scoping fix:** `PromptTemplateComposer.findTemplateByName` (`:208-220`) resolves `extends` with a **global name query**: no org, group or PBAC filter. Resolve as the requesting user (own templates, then the library) through `AccessPoint`. This is a real cross-tenant read today and should be fixed regardless.
5. Move `PromptConfigValidator.isRuntimeToken` (used by `PromptTemplateComposer:160`) into the composer before deleting the validator.

#### 4.10.3 Removal surface (from the 2026-12-30 dependency map)
- **Objects7:** `OlioModelNames.MODEL_PROMPT_CONFIG` / `MODEL_PROMPT_RACE_CONFIG`; `promptConfigModel.json`, `promptRaceConfigModel.json`; `Chat` (59 refs; constructor `new Chat(user, cfg, pcfg)` → `new Chat(user, cfg)` at ~16 call sites incl. ISO42001 `TestExecutor:181`); `ChatUtil` (53; `getDefaultPrompt`, `getCreatePromptConfig`, `newPromptConfig`, library loaders, unused params in `createSummary` / `mapSummarize` / `reduceSummaries`); `PromptUtil` (59; pipeline stages 1, 2, 4, 6, 7, 8 per §4.10.1); `PromptTemplateComposer` (pcfg param); `ChatListener`; `ChatRequest`; `MemoryExtractionPrompt`; `VectorChatHistoryListFactory`; `ChatLibraryUtil` (`LIBRARY_PROMPT_CONFIGS`, prompt library populate/status); `ChatAutotuner`; `ResponsePolicyEvaluator` (unused param); `ChatOperation` + `policy.fact.promptConfig` → `promptTemplate`; `GameUtil.getInteractionEvalPromptConfig` → a library promptTemplate; `Am7ToolProvider` attach / list; `AdminMaintenanceUtil.seedPromptLibrary` (templates only).
- **Delete outright:** `PromptConfigMigrator` + `MigrationReport` / `MigrationResult` (test-only, and buggy: conditions the evaluator can't parse, races dropped), `PromptConfigValidator`, the `PromptConfiguration` / `PromptRaceConfiguration` POJOs; resources `prompt.config.json`, `templates/promptConfig.{default,contentAnalysis,coding,summary}.json`, `interactionEvalPrompt.json` (ported to a template first), `alg.prompt.json`, `object.prompt.json`, `media/analyze.prompt.json`. The library promptConfigs' **content is hand-ported verbatim** into the corresponding library promptTemplates / step templates, not machine-migrated.
- **Models with promptConfig FKs:** `chatRequest.promptConfig` (removed; `/chat/new` requires a promptTemplate), `vectorChatHistory.promptConfig` → `promptTemplate`, `sessionContext` contextRef → `promptTemplate`, `policy.fact.promptConfig` → `promptTemplate`.
- **Service7:** remove `GET /chat/prompt`, `/chat/config/prompt/{name}`, `/chat/config/prompt/id/{oid}`, `/chat/library/prompt/{name}`, `/chat/library/dir/prompt`; `/library/status` reports templates and workflows; `/library/prompt/init` → `/library/template/init`; attach type `promptConfig` → **`promptTemplate`** (attach has no template case today); `VectorService /vector/summarize/{type}/{size}` (promptConfig param; the Ux uses `/summarize/document`) removed; `generateScene` / summarize stop passing it.
- **Console7:** `OlioAction` import / patch / delete / export / chat / duel promptConfig options (`:95-97, :249-290, :693-760`), auto-outfit / auto-scene.
- **Ux752:** `forms.promptConfig` / `promptRaceConfig` / the system/assistant/userPromptConfig tabs and `convertToPromptTemplate` (`formDef.js:3880-3960, 4868-5035`); `modelDef.js` entries; pickers (`picker.js`, `list.js`, `decorator.js`, `dnd.js`); chat (`features/chat.js` new-session dialog **and** `ConversationManager.js:290-324`, two copies of the promptConfig fallback; `ContextPanel`, `ChatConfigToolbar`, `AnalysisManager`, which filters on a non-existent `purpose` field, `LLMDebugPanel`); `LLMConnector.ensurePrompt` / `resolvePrompt` / `chat()`'s `session.promptConfig` requirement; `chatUtil.makePrompt` / `getChatRequest`. **Feature consumers** that create promptConfigs: `moodRing.js`, `games/wordGame.js`, `cardGame/ai/llmBase.js`, `cardGame/ui/deckList.js`, `cardGame/state/gameState.js`, `magic8/Magic8App.js`, `magic8/ai/SessionDirector.js` (`prompt.magic8`), `features/iso42001/campaignsView.js` + `dashboard.js` (+ ISO `testConfig.promptConfigName` → `promptTemplateName`), `features/chapBook.js`, `workflows/pictureBook.js`, `features/systemAdmin/systemAdminClient.js`, `test-harness/llmTestSuite.js` (51), `components/promptTemplateHelp.js` ("needs promptConfig" labels).
- **Tests:** ~45 Objects7 JUnit files (85 `OlioTestUtil.getPromptConfig` helper call sites across 35 files), 5 Service7 files, 5 vitest files, ~13 Playwright specs. Fixtures switch to library promptTemplates. **These are rewritten as part of the change, not deleted to get green** (loop-engineering rule).
- **Agent7:** `AgentToolManager` / `ChainExecutor` build promptConfigs, and several Agent7 tests use them. Handled by the **minimal Agent7 refactor** (§2.2, decided 2026-12-30).

### 4.11 Short-term (same-conversation) recall: the event / interaction timeline replaces keyframes
Keyframes summarised a window of the conversation and fed that back. Long-term recall is already covered by memories + MCP context. The gap Stephen identified is **short-term, same-conversation recall**: once early turns fall out of the pruned window, the assistant forgets what *just* happened. The new step fills it with a **private, wire-only reminder**, e.g. *"(private note, 6 replies ago) Mara admitted she forged the letter; it went badly for her."*

**Decision (⚠ MY JUDGMENT, prompted by Stephen 2026-12-30): build this on `olio.event` + `olio.interaction`, not on plain-text memory notes.** The models are a better substrate:

| Need | Plain memory note | `olio.event` / `olio.interaction` |
|---|---|---|
| "what happened" as an episode | free text, typed for long-term facts (FACT, RELATIONSHIP, …) | an interaction **is** an episode: `type` (44 values, already grouped positive / neutral / negative), `description`, `actorClaim` / `interactorClaim` (each side's position), `actorOutcome` / `interactorOutcome`, instinct / personality / statistic drivers, `actorThreat`, `interactionStart` / `End`, `state` (in progress vs complete) |
| a per-conversation timeline | none (memories are pair- and person-keyed for recall) | `olio.event` is the container: `interactions` list, `eventStart` / `eventProgress` / `eventEnd`, `inProgress`, `precedingEvents` / `subsequentEvents` (scene chaining), `actors` / `participants` / `observers`, `location`, `actions` |
| rendering the note | needs the stored text, or another LLM call | **deterministic** from structured fields, with no LLM call per turn |
| workflow conditions | text only | structured slots, e.g. `slot.timeline.last.interactorOutcome == UNFAVORABLE` or `last.type in (THREATEN, BETRAY)`, which can drive branches (tone steering, policy, a narrator step) |
| shared with the rest of Olio | chat-only | the same model the game / simulation / RPG side uses, so chat and game history line up |
| detail when needed | — | memories already link to their interaction (`tool.memory.interaction`, `InteractionExtractor.linkMemoriesToInteraction`), so a timeline entry can pull its memories for detail |

So the roles become: **interactions = the episodic, short-term timeline of this conversation**, and **memories = long-term, semantically recalled facts**, linked to each other. Both are written by memory steps (§4.4 "The memory step family"): `memory.episode` is the episodic writer, and `memory.timeline` its short-term reader.

**What exists today** (source read 2026-12-30): `ChatEventUtil.getOrCreateChatEvent` creates one INTERACT event per chat (system character = actor, user character = participant), called every turn (`Chat.java:1056`). `InteractionExtractor` (after memory extraction, every `interactionEvery`) writes one `olio.interaction` per segment (type, ≤128-char description, two outcomes), adds it to the event (`addInteractionToEvent`) and links that segment's memories to it. `GameUtil.getInteractionHistoryContext` renders up to 10+10 past interactions of the character pair as an "INTERACTION HISTORY" block (WS path only, S5b).

**…but none of it runs for chat or RPG chat today** (Stephen's correction, confirmed 2026-12-30). `extractInteractions` has no default, `interactionEvery` defaults to **0**, and `Chat.checkInteractionTrigger` returns immediately on `interactionEvery <= 0`. No shipped chatConfig template sets either field, and Ux752's `forms.chatConfig` does not expose them. So `InteractionExtractor`, `addInteractionToEvent` and memory linking are dead code for chat. The WS history block only finds interactions created elsewhere, and only the chat **event** record gets created (empty). Interactions are live only on the Olio game / simulation side: `GameUtil` NPC chat (`:1410`, `:1930`), `InteractionUtil`, and `PriceUtil` (which prices commerce from interaction history).

**Therefore: wired in and used, or not adopted.** Adopting the model only makes sense if interactions become **load-bearing on the reply path in the same phase they start being produced**. A producer with no consumer is the state the code is already in. The requirements, all landing together in W2:
1. **Produced by default where it fits.** `memory.episode` is the memory writer in the `standard` (character chat) and `rpg` library workflows, **in place of** `memory.extract`, not in addition to it. Because it is one combined call per segment (episode + facets) and the keyframe call is gone, library character sessions make **fewer** LLM calls than today, not more (today: a keyframe call plus a memory call, plus an interaction call if it were enabled). Assistant / document workflows keep flat `memory.extract`.
2. **Consumed every turn.** `memory.timeline` (short-term note), `memory.relationship` (replaces the RELATIONSHIP slice of the memory budget) and `memory.recall`'s episode-distance recency all read interactions. Removing interaction extraction must visibly degrade the reply context; if it doesn't, the integration has failed.
3. **Visible.** Ux Memories tab gains a **Timeline** view (this conversation's interactions: type, outcome, claims, "N replies ago", linked memories), and LLM Debug shows the injected timeline note and the derived relationship lines.
4. **Proven end to end (W2 exit, real LLM, `[LLM-GATE]` quoted).** A scripted conversation of ~12 turns with a small prune trim and a decisive early episode (e.g. a betrayal in turn 2) must produce interactions on `chatRequest.event` with segment positions, put a timeline note naming that episode into the **wire request** of a later turn after the episode has scrolled out of view, and give `memory.relationship` negative valence. A control run with `memory.episode` disabled must produce no timeline note and no relationship lines. Playwright: the Timeline view lists the episode.
5. **Kill criterion.** If the W2 acceptance test cannot pass with the 8B model (classification too noisy to be useful), `memory.episode` stays in the catalog as an opt-in step but **is not the library default**. Library character workflows use `memory.extract` plus a memory-only short-term note (the earlier §4.11 design: memories keyed by chatRequest with a source message index). Because episodic extraction is just another memory step, this is a one-line library change, not a redesign. The decision is made on the test result, not assumed.

**Side effect to decide before turning it on (Q19).** `PriceUtil` reads interactions by actor to price commerce in the Olio sim. Once chat produces interactions for the same `olio.charPerson`s, a chat-born BARTER / COMMERCE episode would start moving sim prices. Either that is desired (chat and world share one history), or sim readers must ignore conversation-event interactions (filter by their event / a source marker).

**What has to change for it to solve short-term recall:**
1. **Bind the event to the conversation, not the chatConfig.** `getOrCreateChatEvent` stores it on `chatConfig.event` and persists that with `RecordUtil.updateRecord(chatConfig)`, which is a **PBAC bypass that writes onto a possibly shared or library config**. Every session on that config then shares one event, the same defect class as the shared cadence markers and the MCP attach bug. Move it to **`chatRequest.event`** (created on the first turn, as the user), and remove `chatConfig.event`.
2. **Record each interaction's position in the conversation.** Interactions carry no message position today, and the extractor does not even set `interactionStart`. Add nullable `segmentStart` / `segmentEnd` (int message indices) to `olio.interaction` (additive, so the boot patch adds the columns), and set `interactionStart` / `interactionEnd`. Without positions the step cannot tell what has scrolled out of view or say "N replies ago".
3. **Richer, cheaper extraction.** The prompt (`prompts/interactionExtraction.json`) asks only for type, description and outcomes. Extend it to fill `actorClaim` / `interactorClaim`, the drivers and threat, and allow **more than one** interaction per segment (it is "the single most prominent" today). Run it more often than memory extraction: it is one small JSON call, and its cadence is exactly the coverage lag (Q16). This is now the definition of `memory.episode`: **one combined call** producing the interactions and their memories together (halving today's two calls per segment), validated by one response schema.
4. **Scope the read to this conversation, as the user.** `getInteractionHistoryContext` queries the character pair across **every** conversation with the raw search (no owner, org or PBAC check; up to 20, unordered), the same pattern as KI-112. `memory.timeline` reads **this event's** interactions through `AccessPoint` as the requesting user, ordered by `segmentEnd`. The cross-conversation pair history stays available as an optional separate step (`memory.pairHistory`), fixed to scope and authorize the same way.
5. The extractor's two-phase "create, then set `$flex` actor / interactor via `RecordUtil.updateRecord`" is a PBAC bypass for the groupless-reference case (model-api.md). Keep the pattern, but it falls under §8 A5: the create stays as the user, and the bypass is limited to setting the two references.

**`memory.timeline` (pre):**
- **Select** this conversation's interactions whose `segmentEnd` is **outside the current wire window** (already pruned) and within `window` turns. Rank by recency and salience (negative / high-threat first), capped by `maxNotes` and the budget share. Interactions whose segment is still visible are skipped (no echo).
- **Render** deterministically through the step's promptTemplate, e.g. `(${n} replies ago) ${type}: ${description}. ${actorName}: "${actorClaim}" → ${actorOutcome}`. Optionally append the linked memories' summaries.
- **Inject** wire-only, like today's recall note (`chatInternal :4812`), before the last user message. It is never stored in history and never shown to the user.
- **Publish** `slot.timeline` (entries + `last`) for conditions downstream.

Memories still carry `conversationId` (switched from the chatConfig to the chatRequest objectId), so long-term recall can prefer or exclude the current conversation. `sourceMessageIndex` on memories is no longer needed: the linked interaction carries the position.
- **Removed with keyframes:** the keyframe pipeline in `Chat`, `keyframeEvery` / `lastKeyframeAt` / `keyframeSkipEchoThreshold`, the `memory:keyframe` slot label, the `keyframe` / `keyframeDone` memoryEvents and Ux icons, the `/keyframe/` MCP bucket (`McpContextFilter:84`, `McpFilterResult`, `Am7Uri:89`) **after** renaming every memory's `sourceUri` from `am7://keyframe/<cfg>` (`Chat.java:3258`) to `am7://conversation/<chatRequest>`, `forceExtractMemories` / `MemoryService.deleteMemory`'s use of the keyframe counters (both move to the extraction step's marker), the old-history skips in `ChatUtil:3510-3521, 2599-2616`, and `keyframeEvery` in the 4 shipped chatConfig templates.

### 4.12 How deep the event / interaction model should go into chat memory storage
**What exists** (model files read 2026-12-30):
- **`tool.memory`:** `content`, `summary`, `memoryType` (DISCOVERY, BEHAVIOR, OUTCOME, NOTE, INSIGHT, DECISION, ERROR_LESSON, FACT, RELATIONSHIP, EMOTION), `importance`, `sourceUri`, `sourceContext`, `annotations`, `referencedPersons`, `conversationId`. **`person1` / `person2` / `interaction` are all `$flex` references** (`*Model` names the type), so a memory can point at any model, not only `olio.charPerson`.
- **`olio.interaction`:** the episode, pairwise: type, claims, drivers, role / reason / alignment / threat (each with an LLM `…Suggestion` list beside the chosen enum), outcomes, start / end. Its `actor` / `interactor` are `$flex` too.
- **`olio.event`:** the container and sequence: ordered `interactions`, `actions` (`olio.actionResult`), `precedingEvents` / `subsequentEvents`, `actors` / `participants` / `observers` / `influencers`, `entryTraits` / `exitTraits`, location, time span.
- **`olio.actionResult`:** inputs and outputs: `action`, `parameters`, `need` / `needType`, `outcome`, `results`, `dependentActions`, its own `interactions`, and the actor's statistics / state / instinct / personality **snapshots** at the time.
- **`identity.person`:** `partners`, `dependents`, `siblings`, `socialRing` (hierarchy of peer groups).

**Four depths considered:**

| Depth | What it means | Verdict |
|---|---|---|
| D0 (today) | memories are free text keyed to a character pair, optionally linked to an interaction | the starting point |
| D1 link only | every chat-extracted memory links to its interaction | necessary but shallow: the metadata sits unused at retrieval |
| **D2 episode-structured memory** | the interaction is the **episode**; memories are its durable, embeddable **facets**; events give sequence; relationship state is **derived** from interactions | **recommended** (⚠ MY JUDGMENT) |
| D3 fold memories into interactions / actionResults | no separate memory records | **rejected**: memories also come from non-character chats (documents, coding, assistant personas: DISCOVERY, INSIGHT, ERROR_LESSON), and semantic recall needs embeddable text; enum classification by an 8B model is too lossy to be the only record |

**D2 in detail:**
1. **Episode → facets.** `memory.episode` (one combined call) produces the interaction first, then the memories **of** it, each with `interaction` set. For chat, a memory without an interaction is the exception (manual notes, document-derived facts). The interaction holds who / what / when / outcome; the memory holds the statement worth recalling ("Mara forged the letter"), with its embedding.
2. **Retire the memory types that duplicate the episode.** OUTCOME existed for keyframe persistence and goes with keyframes. Per-episode sentiment ("Tom was angry at Mara") stops being a RELATIONSHIP / EMOTION memory and is read from the interaction (outcomes, drivers, claims). RELATIONSHIP memories keep only **durable** relationship facts ("they are siblings", "she owes him money").
3. **Relationship state is derived, not narrated.** Per character / persona pair, compute from the interaction history: valence balance (positive / neutral / negative type groups), outcome trend, last betrayal / threat, number of episodes, first / last seen. Expose it as `slot.relationship` and `${relationship.*}` tokens. This replaces the RELATIONSHIP 40% slice of the memory budget with a few exact lines. **Start computed on the fly** (pair interaction counts are small). Persist a cache only if it measures slow, and then only as a derived, repairable cache written on the **post-turn write path**, never on read (architecture.md's read-path rule). Whether this should also feed `identity.person.partners` / `socialRing` is a game-side question (Q18c).
4. **Sequence-based recency.** `memoryRecencyHalfLifeMinutes` decays by **wall-clock** time, which is wrong for narrative: a week between sessions should not make the last scene "old". Recency becomes **episode distance** (how many interactions / events ago), from `segmentEnd` and the event chain. Wall-clock is kept only as a tiebreak.
5. **Supersession.** With ordered episodes, a later memory can **supersede** an earlier one ("the letter was forged" → later "the letter was genuine after all"). Add a nullable `supersededBy` (`$flex`) on `tool.memory`; recall skips superseded memories unless asked for history. This needs an extraction-time check against the pair's recent facts, so it is an optional refinement (Q18b), not a W2 requirement.
6. **Retrieval features.** `memory.recall` scoring adds the linked interaction's valence, threat and type group, and the episode distance, alongside similarity, importance and MMR. A "what happened before / after X" query walks the event's interaction order.
7. **Multi-party scenes.** Interactions stay pairwise; a segment involving three characters yields one interaction per pair that actually interacted (Q16c), all on the same event, with observers in `event.observers`. Memories keep `person1` / `person2` + `referencedPersons`.
8. **Personas without a character (resolves Q5).** Because `person1` / `person2` and `actor` / `interactor` are `$flex`, memories and interactions can reference an `olio.llm.persona` directly. **No new FK is needed.** Canonical pair ordering (`MemoryUtil.canonicalPersonOrder`) has to compare model + id, not id alone, once two model types can appear.
9. **Inputs / outputs (`olio.actionResult`).** For plain chat this is **too deep by default**: chat turns are not game actions, and inventing action / need / parameters per turn would be noise. It fits **game-bound** workflows (RPG, card game, Magic8), where a turn really is an action with a need, parameters and an outcome, and the stat / instinct / personality snapshots matter. Make it an optional `action.record` post step for those workflows only, writing `olio.actionResult` onto the event's `actions` (Q18a).

**Costs and risks, stated plainly:**
- **Classification quality.** Mapping a segment onto 44 interaction types and outcome / threat enums with `qwen3:8b` will misclassify. Keep `description` + claims as the source of truth and treat the enums as features; unknown values are already dropped (`InteractionExtractor.parseAndPersist`).
- **More writes per turn** (interaction + its memories + the event update), all through the existing two-phase `RecordUtil` pattern for the `$flex` references. The engine limiter (R11) bounds them.
- **The same PBAC / tenancy questions** as KI-112: pair-keyed reads across conversations must be scoped and authorized as the user (§4.11 item 4, §8 A4).
- **Wider Olio blast radius.** `olio.interaction` / `olio.event` are shared with the game / simulation side. Additive nullable fields (`segmentStart` / `segmentEnd`, `supersededBy` on memory) are safe through the boot patch; **changing** existing fields or enums is not, and is out of scope.

---

## 5. Service7 (transport only)

| Method | Path | Notes |
|---|---|---|
| GET | `/rest/chat/workflow/steps` | step catalog (descriptors + param schemas) |
| POST | `/rest/chat/workflow/validate` | body = workflow JSON; returns errors (cycles, missing slot writers, phase violations, unreadable configs, bad conditions) |
| POST | `/rest/chat/workflow/{oid}/dryrun` | runs `pre` only against a chatRequest (or a scratch one); returns slots + the composed wire request; **no generation, no post**. `?async=true` → job |
| GET | `/rest/chat/{reqOid}/workflow` | instance: resolved workflow, turnCount, state, lastTrace |
| POST | `/rest/chat/{reqOid}/workflow/reset` | clears instance state (cadence markers) |
| — | CRUD | via generic `/rest/model` routes (`olio.llm.workflow`), PATCH for edits |

All are `@RolesAllowed({"admin","user"})`, and each new service gets unit tests. `ChatService.chat` and `WebSocketService.handleChatRequest` both call `ChatTurnRunner`. The MCP tools in `Am7ToolProvider` (whose attach/detach is a third copy of that logic) call the same util. That also fixes a real bug: **MCP attach writes characters straight onto a possibly shared or library chatConfig, skipping `getOrForkSessionChatConfig`**, and its context attach never appends `contextRefs` (`Am7ToolProvider.java:412-435`).

**WS events:** a new chirp `[workflowEvent, reqOid, json]` with `{type: stepStart|stepEnd|stepSkip|stepError, key, stepType, phase, ms, detail}`. Steps keep emitting `memoryEvent` / `chatTitle` / `policyEvent` where the Ux renders them. The `keyframe` / `keyframeDone` memoryEvent cases are dropped with keyframes.

**Endpoint changes from the cleanup (§11):** `POST /chat/clear` is **removed** (Stephen, 2026-12-30: an original API that also cleared in-memory caches; it is a logging no-op now, and `POST /chat/clearAll` → `ChatUtil.clearCache()` remains for the cache part). The Ux "Clear history" action, which only emptied the client copy while claiming "cannot be undone", goes with it. The promptConfig endpoints are removed (§4.10.3), and so is the chain surface (§2.2).

**Already fixed (2026-12-30):** MCP `am7_session_attach` / `am7_session_detach` for `systemCharacter` / `userCharacter` wrote the character straight onto the session's (possibly shared or library) chatConfig. They now use `ChatUtil.getOrForkSessionChatConfig` + `setConfigCharacter`, like REST. Regression test `mcp/TestMcpSessionCharacterAttach` passes with the fix and fails on the previous code (`session repointed at its own copy`). Evidence (logs deleted after hand-back): with the fix, `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 … TestMcpSessionCharacterAttach` + `BUILD SUCCESS`; HEAD code, `Tests run: 1, Failures: 1 … TestCharacterAttachDetachForksNeverMutatesSharedConfig <<< FAILURE!` + `BUILD FAILURE`; with `TestChatPhase10` (8) + `TestSessionChatConfig` (2), `Tests run: 11, Failures: 0, Errors: 0, Skipped: 0` + `BUILD SUCCESS`. Objects7 jar not installed and Service7 WAR not rebuilt, so the running stack does not have the fix yet. Still open and handled in W5/W7: MCP `context` attach sets only the single-context fields and never appends `contextRefs`, so MCP-attached context does not reach RAG.

---

## 6. Ux752

### 6.1 Graph library: decision needed (⚠ MY JUDGMENT, Q1)
The request asks for an OSS npm library that plays nicely with Mithril. Options I evaluated:

| Option | Rendering model | Mithril fit | Notes |
|---|---|---|---|
| **`@xyflow/system`** (MIT; the framework-agnostic core under React Flow / Svelte Flow) | headless: pan/zoom (`XYPanZoom`), node drag (`XYDrag`), handle/connection logic (`XYHandle`), edge path math (`getBezierPath`, …) | **Best.** Mithril renders every node and edge; the lib supplies interaction and geometry | Actively maintained. Thin docs for standalone use, so expect to read the Svelte Flow source for wiring. **Recommended.** |
| Drawflow (MIT) | vanilla DOM; owns node HTML | OK: mount Mithril into node bodies with `m.mount` | Simple, but releases have been sparse for years and it owns the DOM, so it fights Mithril redraws |
| Rete.js v2 (MIT) | needs a React / Vue / Angular / Svelte / Lit render plugin | Poor: drags in a second UI framework | Strong dataflow engine, overkill here |
| LiteGraph.js (MIT; ComfyUI lineage) | `<canvas>`-painted widgets | Poor: forms would be canvas widgets, not formDef | Great for dense numeric graphs, wrong for form-heavy steps |
| Extract the PB canvas | hand-rolled Mithril + SVG, already tested | Native | Not an OSS library, so it does not meet the request. Still worth harvesting its geometry tests and pan/zoom math either way |

**Plus `@dagrejs/dagre` (MIT)** for auto-layout within each phase lane ("Tidy" button, and the initial layout of a workflow with no saved positions).

Versions and install have not been verified. The corporate TLS proxy may block `npm install`, which needs checking first.

### 6.2 Editor: `features/chatWorkflow.js`, route `/chat/workflow/:objectId`
```
┌ Workflow: "Memory RP (custom)"  v7  [Validate] [Dry run] [Tidy] [Save]           ┐
├──────────────┬────────────────────────────────────────────────────┬──────────────┤
│ Step palette │  PRE  │ rag.vector → rag.dedup → memory.recall →   │ Step form    │
│ (catalog by  │       │ prompt.reminder → history.prune → compose  │ (formDef from│
│  category,   │ ──────┼────────────────────────────────────────────│  descriptor) │
│  drag in)    │  GEN  │ llm.generate  ◇ policy.midStream           │ chatConfig ▾ │
│              │ ──────┼────────────────────────────────────────────│ template  ▾  │
│              │  POST │ session.save ─┬ memory.extract [cfg: Analyst]│ condition   │
│              │       │               ├ session.title  [cfg: Tiny]  │ reads/writes│
│              │       │               └ policy.compliance           │              │
├──────────────┴────────────────────────────────────────────────────┴──────────────┤
│ Validation / dry-run output: slots, composed wire request, errors                │
└──────────────────────────────────────────────────────────────────────────────────┘
```
- Swim-lanes per phase. Edges are Bézier. A condition badge sits on each conditional edge or step. Each node shows a chip for its own chatConfig.
- The right panel renders the step's `paramSchema` with the **existing formDef generic form engine**. chatConfig and promptTemplate use the existing object pickers. Read `pictureBookWorkflow.js` and `object.js` patterns before writing (llm-conduct rule 4).
- **Dry run** shows each slot's content and the final wire request. This is the debugging tool the current pipeline lacks.
- "Copy from library" clones a library workflow into `~/Chat/Workflows` for editing. The library originals are read-only.

### 6.3 Chat view integration (`features/chat.js`)
- Settings tab: a workflow picker (request override vs config default), with "Edit" opening the editor.
- **LLM Debug tab → "Workflow" view**: the per-step trace of the last turn from the `workflowEvent` chirps (status, ms, skipped reason; the Langfuse trace link is in the supplemental backlog, §7.1).
- ~~Personas~~ (superseded, §7.1; only the relabel was wanted, and it is done): the Characters tab becomes **Personas**. A persona can be built from a character or stand alone. Pickers for `olio.llm.persona` replace the character pickers in `forms.chatConfig`, and `modelDef.js` is hand-updated (it is not generated).
- **New-session dialog:** chatConfig + promptTemplate (+ optional workflow). The promptConfig picker and its duplicated fallback logic (`features/chat.js:1943-1981`, `ConversationManager.js:290-324`) are removed.
- The "Clear history" session-menu action is removed with `/chat/clear` (it never cleared the persisted session).

---

## 7. Implementation plan

Each phase is shippable and gated by `verify.sh` for the touched modules. "Tested" follows llm-conduct: JUnit against the live DB / `LlmEmulator` / real LLM where an LLM is involved, quoting the `[LLM-GATE]` line, and Playwright with `ensureSharedTestUser()` for UI.

| Phase | Work | Behaviour change | Exit test |
|---|---|---|---|
With no compatibility requirement the phases are ordered to **shrink the surface first** (delete dead code), **then move** logic, **then remove** superseded models. Backend phases (W0–W7) and Ux phases (W8–W9) can overlap once W7's REST surface exists, but **the Ux is broken between W4 (promptConfig removed server-side) and W8** unless the Ux promptConfig removal lands with W4, which is the plan.

| Phase | Work | Behaviour change | Exit test |
|---|---|---|---|
| **W0: Capture + dead-code sweep** | Remove the chain surface (§2.2); `enroleReader` → `registerUser` (KI-115). Golden **wire-request capture** over `LlmEmulator` for ~10 fixtures (memory, RAG doc, PageIndex, characters, reminders, prune, policy), taken **before** anything changes. §11 group-1 deletions (dead code with no live callers). `ChatTurnRunner` (REST and WS call it). `ChatParticipants` accessor. | none intended (dead code only) | golden fixtures identical; chat JUnit + `e2e/chat*.spec.js` green; Agent7 compiles (moot after W0: Agent7 moved to `src/deprecated/` and is no longer built). **Status 2026-12-30: implemented; committed on `main` in the G-series commits by 2026-12-31 (the "uncommitted" notes below are as of writing).** Goldens: `TestChatGoldenWire` (13 fixtures, `src/test/resources/chat-golden/`, uncommitted) identical after B–F; REST fixtures now run through `ChatTurnRunner` BUFFER. `ChatTurnRunner` (`olio/llm/ChatTurnRunner.java`) is the pure move: one entry point, BUFFER/STREAM modes keep each transport's former step order; interaction history stays STREAM-only (Q6). `ChatParticipants` routes every chatConfig character **read** (Objects7, Service7, Console7 `OlioAction`); writes untouched (W6). Group-1 outcome per item: §11.1.1. |
| **W1: Models + engine + standard workflow** | 5 models; `WorkflowStepRegistry`; `WorkflowEngine` (phases, `GraphUtil` extracted from `PbGraphUtil`); `TurnContext` slots; **parallel ready-set dispatch, buffered slot commits with ordinal-ordered accumulator merge, the per-connection limiter (queue / skip), fan-out caps, the per-thread step wrapper (call label, cancel scope, `LAST_CALL_*` capture) and the single per-instance state writer** (§4.2.1); step classes as **thin adapters** over the existing `Chat` methods. Adapters that still depend on the memory thread-locals are marked **thread-affine** (run on one thread, in order) until W2 replaces those thread-locals with slots; parallel dispatch is on for everything else; library `standard` workflow resource reproducing today's defaults; `workflowInstance` created on the turn. Chat runs **only** through the engine from here on. | none intended | golden fixtures identical via `standard`; `TestWorkflowValidation` (cycle, phase, missing slot, unreadable config as another user); PB tests green after the `GraphUtil` extraction; the §4.2.1 parallel tests (a)–(e); golden fixtures re-run with randomised step delays, byte-identical |
| **W2: Move logic into steps; strip chatConfig** | **Delete the keyframe pipeline**; add `memory.timeline` + extended `memory.episode` (§4.11: event on `chatRequest`, interaction `segmentStart`/`End`, memories `conversationId` = chatRequest); **episode-structured memory** (§4.12: memories as facets of their interaction, OUTCOME type retired, `memory.relationship`, episode-distance recency); move memory recall/extract, interaction, title, policy, compliance, autotune, vectors (incremental), reminders, prune, wire injections out of `Chat` / `ChatListener` into step classes. Cadence state goes to `instance.state` with no copy from chatConfig. Slot-backed replacements replace the memory thread-locals, which **lifts the W1 thread-affinity**: from here `pre` runs fully parallel. `memory.episode` (one combined episode + facets call) replaces `memory.extract` in the character / rpg library workflows. **Remove the §4.9 chatConfig fields** as each step takes ownership. `forceExtractMemories` and `MemoryService` delete use the step's own marker (they use the keyframe counters today). Remove V2 extraction. | **yes**: per-session cadence; chatConfig fields gone; V2 gone; REST gets interaction history | golden fixtures (the V2 fixture is re-baselined deliberately and recorded); `TestKeyframeMemory`, `TestMemoryPhase2`, `TestAutoTitleEndToEnd` rewritten and green on the real LLM (quote `[LLM-GATE]`); new test: two sessions on one config keep independent cadence; **interaction load-bearing acceptance (§4.11 items 1–5)**: the ~12-turn scripted conversation puts a timeline note about the early episode into a later turn's wire request and gives `memory.relationship` negative valence; the control run with `memory.episode` off produces neither; Playwright Timeline view. Producer and consumers merge together or not at all. If this fails on the 8B model, the kill criterion applies (memory-only short-term notes) **Status 2026-12-31: partly done; committed as G9 on 2027-01-01.** *Done* (decisions §10.1 #29–#51): keyframe pipeline deleted (no migration; new memories `am7://conversation/<chatRequest>`); `memory.interaction` and V2 extraction gone; `olio.interaction.segmentStart/End` and memory `conversationId` = chatRequest; `memory.episode`, `memory.timeline`, `memory.relationship` steps; episode-distance recency; OUTCOME retired; R3 incremental vectors; R7 durable post steps; gossip as `memory.gossip` params; memory thread-locals replaced by `MemoryTokens` / slots; `forceExtract` / delete use the step marker; retired steps / params in stored workflows tolerated (#48); REST `…/session/{oid}/interactions`, Memories → Timeline, LLM Debug lines; Q19 scoping; acceptance passed on qwen3:8b, so `standard` and `rpg` use `memory.episode` (#49); memory status understands episodes (#50); verifier fixes #52 (pairHistory read as the user, forceExtract keyed to the session and given a marker on episode workflows, relationship slice, replay / retry, vector read errors, state writes). Removed chatConfig fields: memory*, keyframe*, interaction*, gossip*. Goldens: 11 of the 12 remaining fixtures byte-identical; f13 re-baselined for the pairHistory fix (#53, one line); no fixture held V2 (f10 was multi-aspect); f11_keyframeRest deleted. *Not done:* (1) the §4.9 fields other than memory / keyframe / interaction / gossip are still on chatConfig (`usePageIndex`, `prune`, `remindEvery`, `messageTrim`, `policy`, `policyTemplate`, `echoSuppression*`, `deferralPressureThreshold`, `asyncLLMSerializeAllPerChat`, `qualityEvaluatorEvery`, `autoTitle`, `autoTune*`, `compliance*`, `summaryWorkers`, `analyzeModel`, `apiVersion`, `serviceType`, `promptTemplate`, `userPrompt`, `population/animalDescription`); (2) policy, compliance, autotune, reminders, prune and the wire injections still live in `Chat` / `ChatListener` behind thin step adapters (not moved into step classes); (3) existing orgs' library rows are not re-seeded, so they run the pre-W2 graphs (#51, Stephen's call); (4) `verify.sh --quick` ran for ISO42001 / Service7 only: Service7 passed; ISO42001 had 2 failures outside the W2 code paths (the LLM service is switched off in that test DB, `TestISO42001Lifecycle`; `TestISO42001Models.testCertificationRequestCrud` READ as creator), not yet checked against HEAD; the Objects7 full suite was not run (hours of live-LLM tests, with known-red tests in it). |
| **W3: Per-step chatConfig + `llm.call`** | Steps build `Chat` from their own config, resolved as the user; engine limiter keyed per (step config, instance) (R11); `llm.call`; **remove `analyzeModel`**; a side-task step's chat (memory extraction, title, analysis…) **defaults to the library `contentAnalysis` config and is configurable per step** (✓ Stephen, 2027-01-02); §8 A2 / A6 audit-only. **No LiteLLM / Langfuse** in this phase or its tests (§7.1). | yes: side tasks default to the library analysis config | JUnit: a side-task step with no config uses `contentAnalysis`; the same step configured with a second config on a different connection sends its request there (verified on the wire via `LlmEmulator.observe` or the upstream server, not a Langfuse trace); user B cannot reference user A's config |
| **W4: Remove promptConfig** | §4.10 in full: composer upgrades (conditions, `numbered`, `join`, slot tokens, `extends` scoping), hand-port the library promptConfig content verbatim into templates and step templates, the `prompt.analyze` / `narrate` / `reduce` / `reminder` steps, remove the model, endpoints, Console7 options and **Ux consumers** (chat, magic8, cardGame, wordGame, moodRing, ISO campaigns, chapBook, pictureBook, test harness). **Each Ux consumer that loses promptConfig gets a corresponding port to a promptTemplate** (✓ Stephen, 2027-01-02): what the consumer used from its promptConfig is carried over to a template, not dropped. ~~Plus the minimal Agent7 refactor (§2.2)~~: moot, Agent7 is deprecated and no longer built. | **yes**: promptConfig gone everywhere | golden fixtures (template path); `TestPromptTemplate` / `TestPromptLibrary` rewritten; new tests: reminders fire on a template-only session, the race `contains` condition, numbered rules, the slash commands no longer NPE, `extends` cannot resolve another org's template; each ported Ux consumer still produces its prompt from its template; vitest + affected Playwright specs green |
| ~~**W5: RAG steps**~~ **→ later phase L (§7.1), out of scope for now** | Split `getDataCitations` into `rag.*` steps; add `rag.query` / `rerank` / `dedup`; citations as message metadata (R2, no dual format); §8 A4 plus the **two-user per-record search test** | yes: citations no longer inline in stored messages | golden fixtures (doc, tags, character, chat-history); workflow without RAG steps sends no citations even with contextRefs |
| **W6: Token prune** (personas removed from this phase, §7.1) | `history.prune` `tokens` strategy + usage feedback. Characters stay `olio.charPerson` on chatConfig; no persona model. | yes: token-based pruning | JUnit: long session stays under `num_ctx` with real Ollama counts |
| **W7: REST + WS + cleanup endpoints** | §5 endpoints; `workflowEvent`; MCP attach / detach on the shared util (the character fork bypass is already fixed; context attach gets `contextRefs`); §11 endpoint removals (incl. `/chat/clear`) | yes | `TestChatWorkflowService`; MCP context attach reaches RAG |
| **W8: Ux editor** | graph lib (Q1); `features/chatWorkflow.js`; descriptor-driven step forms; dry-run panel; Settings workflow picker; Copy-from-library; LLM Debug workflow view; ~~Personas tab~~ (superseded, §7.1: relabel only, done); new-session dialog without promptConfig; §11 Ux deletions | UI | `npx vite build`; vitest (geometry, descriptor→form, validation display); Playwright with `ensureSharedTestUser()`: build a workflow, attach it, send a turn, see the trace and the routed extraction |
| **W9: Library + docs** | Library workflows (`standard`, `memoryChat`, `openChat`, `rpg`, `analysis`, `summary`) installed by `/chat/library/init`; §8 A1 / A2 enforcement after Execute grants; doc pass (`chatRefactor.md`, `ConversationQualityPlan.md`, `MemoryKeyframeDecouplingPlan.md`, module CLAUDE.md files, `model-api.md` where promptConfig is cited) | UI | Playwright: fresh test user → library init → chat on the default workflow |

### 7.1 Scope changes (Stephen, 2027-01-02)

- **Personas: misread requirement, not a model.** Goal 5 only asked for the Ux chatConfig labels to say "persona";
  that relabel is done. Characters **stay `olio.charPerson`**. There is no `olio.llm.persona` and no chatConfig field
  swap. An identity person already exists, so a persona would at best be a foreign pointer to an identity account,
  person or charPerson; that question goes to phase L. §4.7, the §6.3 persona pickers, the W8 "Personas tab", §8 A3's
  persona resource and the persona parts of §4.12 item 8 / Q5 are **superseded for this effort**.
- **LiteLLM / Langfuse dropped** from W3 and from **all** workflow tests for now. Tests use the direct tier
  (`test.llm.ollama.server`, local container → `.42`) and assert on the wire request, not on a trace. Moved to the
  supplemental backlog: R4 (per-step trace metadata), the Langfuse link in the LLM Debug Workflow view (§6.3), and
  LiteLLM-routed runs of the workflow tests.
- **Phase L (later, out of scope for now — "get the rest working first"):** W5 RAG steps (`rag.*` split,
  `rag.query` / `rerank` / `dedup`, citations as message metadata / R2, the two-user per-record search test), R13
  web search (SearXNG), the UAT 4 local DB search step, and the persona question above.
- **In scope:** W3 (side-task chat defaults to `contentAnalysis`, configurable per step), W4 (with a promptTemplate
  port for every Ux consumer), W6 reduced to the `history.prune` token strategy, W7, W8 (minus personas), W9.

**Where the risk is:** W2 (moving ~4k lines of timing-sensitive async code out of `Chat.java`) and W4 (a wide removal touching ~45 JUnit files, ~13 Playwright specs and a dozen Ux features). W0's capture must happen before the first edit, or the regression net is lost.

---

## 8. Fine-grained step authorization with existing PBAC

**Assessment: yes, the workflow is a clean place to put this, with three caveats (§8.4).** Today a chat turn is one coarse authorization: `@RolesAllowed("user")` plus reading the chatRequest. Everything after that (the side-task LLM calls, RAG searches, memory writes, autotune creating promptConfig variants) runs inside `Chat` with no further decisions. Splitting the turn into steps that name their resources (a chatConfig, a promptTemplate, a persona, a vector scope, a write target) turns each one into an ordinary PBAC question about an ordinary record.

### 8.1 What PBAC already has
- `AccessSchema.SYSTEM_PERMISSION_EXECUTE = "Execute"` (`AccessSchema.java:46`) and `AuthorizationUtil.canExecute(contextUser, actor, resource)` (`AuthorizationUtil.java:128`). **Both exist, and nothing outside `AuthorizationUtil` calls `canExecute`** (grep, 2026-12-30). The permission is defined but unused.
- `canRead` / `canUpdate` / `canCreate` / `canDelete`, group-based grants (`MemberUtil.member`), roles, `policy.*` definitions, the per-call trace (`PolicyUtil.setTrace`), and `AUDIT PERMIT/DENY` lines.

### 8.2 Proposed decision points

| # | Check | Resource | Permission | When |
|---|---|---|---|---|
| A1 | may run this workflow | `olio.llm.workflow` | **Execute** | admission (per turn, PBAC-cached) |
| A2 | may use this model endpoint | each step's `chatConfig` (and the session's) | **Execute** (use, and therefore spend) + Read (load) | per step, before its LLM call |
| A3 | may use this prompt / persona | `promptTemplate`, `persona` | Read | per step |
| A4 | may search this data | RAG / memory scope: groups, contextRefs, tags | Read on the **scope** (group / record) | per `rag.*` / `memory.recall` step |
| A5 | may write this result | memory, chatRequest title, promptConfig variant (autotune), vectors | Create / Update, as the user through `AccessPoint` | per `post` step |
| A6 | may use this step type | step descriptor `requiredRole` (e.g. `policy.autotune`, `llm.call` against an external endpoint) | role membership | validation + admission |

- **Principal = the invoking user, always.** A shared workflow that references its owner's chatConfig runs that step as the invoker, so the invoker needs their own Execute grant on that config. There is no implicit run-as-owner, which avoids a confused-deputy hole. If a use case needs a delegated config (e.g. a team "Analyst" config the user may execute but not read the API key of), express it as an Execute grant without Read on a config whose connection the user never sees, not as run-as.
- **Order** (architecture.md, gate rule): authorize (A1–A6) → resolve → feature gates (`llm` switch, `connection.enabled`) → execute.
- **Denied step behaviour** follows `onError`: a denied `post` step is skipped and reported in the trace and as a `workflowEvent` `stepError{denied}`; a denied `pre` / `generate` step fails the turn with a 403-class error naming the step key. Never fall back silently to the session config. That fallback is exactly how unauthorized spend would hide.
- **Audit:** the engine wraps each step's decisions so the `AUDIT` line carries `workflow.objectId` + `step.key`. That gives you a per-step audit trail for free, including for ISO 42001 evidence if a bias step is registered.

### 8.3 What it buys
- **Cost / resource control per model endpoint.** An expensive Azure config can be granted Execute to one group only. Today anyone who can read a chatConfig can make every side task spend on it.
- **Shareable workflows that cannot escalate.** A1–A5 are evaluated for whoever runs the workflow.
- **RAG tenancy becomes explicit (A4)**, where today it is implicit in `getDataCitations`.
- **Least-privilege post steps:** autotune (creates promptConfig variants) and agent tools can be role-gated (A6) without touching the rest of chat.

### 8.4 Caveats, stated plainly
1. **Execute has never been exercised.** No library record has Execute grants today. Turning A1/A2 on would deny every chat until `ChatLibraryUtil` grants Execute (e.g. to `AccountUsers` on library configs and workflows, and to the owner on user-owned records at create). With no compatibility requirement, records created before the grants simply need re-seeding; there is no backfill. It also needs a switch: ship A1/A2 **audit-only** first (log would-deny, then permit), then enforce.
2. **Vector / memory search may not be a per-record boundary.** `AccessPoint.list` authorizes the query shape, not each row (`model-api.md`), and **KI-112 already records that chat citations search every user's chat-history vectors with no owner/org scope and no per-record read check**. I have **not verified** whether `VectorUtil.find` / `MemoryUtil.search*` filter per record. Until that is checked, A4 must authorize the **scope** (group / contextRef) the step searches, and must not assume results are filtered. This needs a test with two users in one org before anyone claims RAG is tenancy-safe.
3. **Cost of checks.** Roughly 2–4 decisions per step × ~15 steps per turn. PBAC decision caching should absorb it, but measure on W1 (the turn latency with the engine and checks vs without). Also note the "DENY can mean miss" ambiguity (`troubleshooting.md`): step-denial messages must say whether the record exists before claiming forbidden.

These checks go into the plan: A3/A5 in W2 (they are how the moved code must already behave), A2/A6 audit-only in W3, A1/A2 enforced in W9 after the library grants, and A4 in W5 together with the per-record search test.

---

## 9. Related refactors to consider (objective assessment)

The **Fit** column says whether each belongs in this effort. Effort is relative.

| # | Refactor | Why it relates | Benefit | Cost / risk | Fit |
|---|---|---|---|---|---|
| R1 | **Move per-session state off chatConfig** (cadence markers, characters via personas, request-level workflow) and retire `getOrForkSessionChatConfig` forking where possible | Forking exists because sessions mutate a shared config (attach character, cadence). The instance and request now hold that state | Configs become genuinely shareable endpoint definitions. Fixes the shared-cadence defect | None beyond the work itself (no compatibility requirement) | **In** (W2/W6) |
| R2 | **Citations as message metadata** instead of being prepended to the stored user message and stripped on read (`ChatUtil.getChatResponse :2556`) | `rag.*` steps already produce a separate slot | Clean history, accurate token counts, no strip heuristics, re-rankable later | Low now (no dual format) | **In** (W5) |
| R3 | **Incremental chat-history vectorization** (`createNarrativeVector` rebuilds the whole conversation's store on every save) | Becomes the `vector.chatHistory` step | Per-turn cost O(1) instead of O(history); less embedding load | Chunk boundaries change, so old vectors get re-indexed once | **In** (W2, small) |
| R4 | **Per-step Langfuse/LiteLLM trace metadata** (`injectTracingMetadata` exists) tagging workflow/step/turn | Free with the engine | Debug a turn per step in Langfuse; cost per step | Low | **Supplemental backlog** (Stephen, 2027-01-02: no LiteLLM / Langfuse in this effort for now; §7.1) |
| R5 | **Finish promptConfig → promptTemplate** (promptConfig is "pending deprecation" but still required for `${...}` token data and analyze/reminder lines) | `prompt.compose` and steps with their own `promptTemplate` are the natural replacement for `systemAnalyze`, `assistantReminder`, `userCitation` … | One prompt system. Steps can carry their own template instead of reading promptConfig fields | Large surface (tokens, templates, Ux forms, a dozen Ux features, ~45 JUnit files) | **In** (Stephen, 2026-12-30): §4.10, phase W4 |
| R6 | ~~Unify Agent7 ChainExecutor onto the workflow engine~~ | — | — | — | **Out** (Stephen, 2026-12-30: Agent7 is unused and incomplete; leave it alone apart from not regressing it, §2.2) |
| R7 | **Durable post-phase work**: `AsyncJobRegistry` is in-memory, so memory/keyframe extraction queued at a restart is lost silently | `post` steps run async | Record pending post steps in `instance.state`; replay on next turn or at boot (the `PbRecoveryUtil` pattern) | Must make extraction idempotent per message range (it mostly is, via markers) | **In, small** (W2) |
| R8 | **Session storage**: `chatRequest.session` is the full OpenAIRequest re-saved every turn | Per-turn cost grows with history | Message-level rows enable windowed loads and edits | Big migration touching history, export, edit-messages, vectors | **Out**: note it, don't bundle |
| R9 | **Duplicate code removal**: the REST/WS/MCP triple copies of the turn and attach/detach, the title logic duplicated between `continueChat` and `oncomplete` | The engine supersedes all of it | Less surface | Low, once golden tests exist | **In** (W0/W3/W7) |
| R10 | **ISO 42001 bias / compliance step** registered by the ISO module | Registry allows non-Objects7 steps without breaking layering | Chat can opt into ISO checks per workflow; per-step audit (§8.2) | Must not put ISO knowledge in Objects7: register from `ISO42001ModelNames.use()` side | **Optional**, after W3 |
| R11 | **Unify the async slot / pressure / lock maps** (`AsyncLLMSlotRegistry`, `activeKeyframes`, `activeMemoryExtractions` … keyed by chatConfig) into one engine-level limiter keyed by (step config, instance) | Required for per-step configs to work correctly | One place to tune concurrency; the analysis server no longer queues behind chat | Timing-sensitive; covered by the §4.2.1 tests | **In (W1)**: moved earlier, because parallel dispatch needs the limiter from the first engine build (§4.2.1) |
| R12 | **Converge PictureBook's graph engine** | Same patterns | — | Large, active code, golden hashes, recovery semantics | **Out** (only extract `GraphUtil`) |
| R13 | **Web search step via SearXNG** (`rag.webSearch`: query the user's message, or an LLM-rewritten query, against a configured SearXNG instance; inject top results as citations) | A `rag.*` PRE step beside `rag.citations` and the UAT 4 local DB search step, filling its own slot | Current / external facts in chat without a tool-calling model | New external dependency: SearXNG URL would be a `/System` `system.connection` resolved per call (architecture.md: never process-global), outbound egress + result sanitising (prompt injection from web content), a service switch like the other AI services, Docker compose service for tests | **Out** — future feature request, not V1 (Stephen, 2027-01-01); **phase L** with RAG (§7.1) |

**If the scope has to shrink:** R1, R2, R3, R4, R7, R9 and R11 are cheap and fall out of the engine work. R5 (promptConfig removal) is the big one; it is in scope by decision.

---

## 10. Open questions (to settle with use cases)

1. **Graph library:** `@xyflow/system` + dagre (recommended), Drawflow, or extracting the PB canvas?
2. **Trace persistence:** last turn only (`lastTrace`), or per-turn history? History is useful for evaluation and debugging but grows with the session.
3. **Phase model:** do any use cases need more than one streamed generation per turn, a post step that writes a **visible** message (e.g. a narrator interjection), or a generation that waits on a post step?
4. ~~**Steps embedded vs foreign**~~: decided 2026-12-30, **both** (see `olio.llm.workflowStep` in §3). Stephen's answer was "do both"; reading it as "support both forms" rather than "prototype both and pick one" is the implementer's interpretation and should be confirmed before W1 fixes the model.
5. ~~**Persona-only memories**~~: answered by §4.12 item 8. `tool.memory.person1` / `person2` are `$flex`, so they can reference a persona directly with no new FK.
6. ~~**REST/WS parity**~~: dropped 2026-12-30 (Stephen: "remove/deprecate Q6"). Both transports run the same workflow, so REST gains interaction history. No transport condition is planned. Reading "drop the question" as "accept the parity the design already assumes" is the implementer's interpretation.
7. **Request vs config precedence:** should `chatRequest.workflow` fully replace the config's workflow, or **extend** it (overlay, as `promptTemplate.extends` does)?
8. **Mid-session edits:** should editing a workflow apply to live sessions on the next turn (the draft's assumption), or should instances pin a `graphVersion` until reset?
9. **AuthZ rollout:** is Execute on chatConfig the right "may spend on this endpoint" permission, or should it sit on `system.connection` (deployment-global `/System` records, so grants would be org-admin territory)?
10. **Delegated configs:** do you want "Execute without Read" configs (use a team model without seeing its connection or settings), or is the invoker-must-read rule enough?
**Decided 2026-12-30** (recorded in the body):
- Q11 Agent7: minimal refactor to replace promptConfig (§2.2). Q11b chain surface: **removed** in W0 (§2.2).
- Q12 keyframes: **removed**; short-term memory replaces them (§4.11).
- Q13 `apiVersion`: **moves to `system.connection`** in W3.
- Q14 Console auto-outfit / auto-scene: **ported** onto promptTemplates (§4.10.1).
- Q15 remote task deferral: **deferred**. It is left as-is and not ported to a step. W1/W2 must keep `Chat.deferRemote` / `checkRemote` working inside the `Chat` transport (`llm.generate`) rather than deleting it with `continueChat`'s other stages. It is not re-tested, because nothing runs it (`task.defer.remote=false`).
- `/chat/clear`: **removed**. V2 extraction: **removed**. MCP character attach: **fixed** (§5). `enroleReader`: **KI-115**, with the fix in W0.

Still open:

16. **Timeline tuning (§4.11):** the short-term timeline lags by the `memory.episode` cadence. (a) Run it every turn, or every 2–3 turns? (b) ~~Combine interaction + memory extraction into one call?~~ Decided: yes, that is `memory.episode` (Stephen, 2026-12-30). (c) Allow several interactions per segment, or keep "the single most prominent"? (d) Should `memory.pairHistory` (cross-conversation history of the character pair) be in the `standard` workflow, or only `rpg`?
17. **Event per conversation:** moving `event` from chatConfig to chatRequest makes one event per session. Should a long session open a **new** event per scene (chained via `precedingEvents` / `subsequentEvents`, e.g. when location or episode changes), or keep one event for the whole session?
18. **Memory depth (§4.12):** (a) `action.record` (`olio.actionResult` per turn) only for game-bound workflows (RPG / card game / Magic8), or never? (b) Add memory supersession (`supersededBy`) now or later? (c) Should derived relationship state also update `identity.person.partners` / `socialRing` on the game side, or stay chat-only?
19. **Chat-born interactions in the Olio sim:** once chat produces `olio.interaction`s for the same characters, `PriceUtil` (and other sim readers) would see them. Shared history (desired), or should sim readers ignore conversation-event interactions?

### 10.1 Decisions taken during implementation (2026-12-31, W1–W3 in one pass)

Per the instruction "pick the design's recommendation and record it in §10". Each is ⚠ implementer judgment unless
marked ✓ (the request or this design already said so). None changes stored data irreversibly: removed chatConfig
columns stay in the tables as orphans (no `dropColumns`), and the one data fix (am72db chatConfig 7 event) only
clears a pointer.

1. ✓ **Q1 graph library:** `@xyflow/system` 1.0.2 (XYPanZoom pan/zoom, `getBezierPath` edges) + `@dagrejs/dagre` 3.1.5
   (auto layout, left to right, phase order kept by weightless implicit pre→generate→post edges). Node drag and edge
   drawing (click a step's right handle, then the step that runs after it) are ours.
2. **Q2 trace:** last turn only (`workflowInstance.lastTrace`), read over REST (`GET /chat/workflow/session/{oid}`), not
   pushed over the WebSocket. The LLM Debug tab re-reads it when the message count changes.
3. **Q4 steps:** embedded (`workflow.steps` JSON list) with an optional `stepRef` to a shared `olio.llm.workflowStepDef`
   read as the invoking user. `phase` / `onError` / `workflowStatus` are strings, not enums, so another module can
   register step types without an Objects7 enum change.
4. **Q7 precedence:** `chatRequest.workflow` **replaces** the config's (no overlay). Resolution is
   session → chatConfig → `/Library/Workflows/standard`; an unreadable reference is a 403 and a missing library is a
   409, never a silent fallback.
5. **Q8 mid-session edits:** apply on the next turn (no version pinning). `graphVersion` is incremented on every save
   and recorded in the trace.
6. **Invalid saves:** `PUT /chat/workflow/{oid}` saves an invalid graph with `workflowStatus=invalid` and returns the
   errors (so the editor never loses work); a turn on an invalid workflow is refused with 409.
7. ✓ **Memory params** keep the old chatConfig field names as step params (`memoryBudget`, `memoryRecallMinSimilarity`
   "0 = 0.45", ...) so diagnostics, templates and the MemoryPanel status keys did not change meaning. `memoryBudget` stays
   usable in prompt-template conditions as a **turn variable** (`Chat.promptConditionVars`: the recall step's budget, 0
   when recall is off or `prompt.compose` has memory tokens off).
8. **Cadence marker** (`lastMemoryExtractionAt`) moved to `workflowInstance.state[<extract step key>].lastAt`
   (`MemoryMarkerStore`), per conversation instead of per shared config.
9. **Recall input:** recall runs on the composed input (pair history + citations + message), as the pre-workflow code
   did, so `TestChatGoldenWire` stays byte-identical; slash commands are checked on the raw message.
10. **DIRECT/legacy callers** that build a `Chat` without a turn (analysis, scene, ISO probes) run the resource
    `standard` workflow with the memory params `ChatUtil.getChat` seeded from the resolved workflow.
11. ✓ **Q6 parity:** `memory.pairHistory` runs in both transports. POST order: policy → save → keyframe → extract →
    interaction → title; autotuning runs inside the policy step in both modes.
12. **Session routes** are `/rest/chat/workflow/session/{chatRequestObjectId}` (GET / PUT / POST .../reset), not
    `/rest/chat/{oid}/workflow` as §5 sketched: `ChatService` owns the `/chat` JAX-RS root, and a second resource on
    `/chat/{id}/...` would be shadowed. List / read / delete use the generic `/rest/model` routes.
13. ✓ **Library workflows are read-only** (`/Library/Workflows` created with `enableCRU=false`), seeded create-only by
    `/chat/library/init` (existing records are never overwritten). Library chat configs are linked to a matching
    workflow: generalChat / Open Chat → `generalChat`, rpg → `rpg`, behavioral → `behavioral`, coding → `coding`,
    contentAnalysis / technicalEval → `analysis`, anything else → `standard`.
14. ✓ **Q17 event:** one `olio.event` per conversation, on `chatRequest.event`, created as the user. Participations are
    written with `AccessPoint.member` (`RecordUtil.updateRecord` of an in-memory participation list did not persist).
    `ChatEventUtil` never writes a config the user does not own.
15. **Ux chatConfig form** is regrouped into tabs: General (incl. the Workflow picker), Characters, Behavior, Options,
    Quality & Async, Episodes, Group, Attributes. The options presets apply the options block only; memory settings
    come from the workflow the library config is linked to.
16. **Picker start folder:** the client model group of `olio.llm.workflow` is `Chat/Workflows` (so pickers open
    `~/Chat/Workflows`), and `/Library/Workflows` is the picker's library folder. The server model keeps
    `group: Workflows`; the server never derives a path from it (create uses `USER_WORKFLOW_PATH`).
17. **Dry run** (`POST /chat/workflow/{oid}/dryrun`) is REST-only in this pass; the editor has Validate but no dry-run
    button.
18. **A dry run persists nothing, wardrobe tokens included.** `prompt.compose` forces `wardrobeTokens` off in DRY_RUN
    (they create apparel, memberships and `inUse` updates), and a DISABLED (llm switch off) or `[stop]` admission is
    refused with 409 before any step runs. Test: `TestChatWorkflow.dryRunDoesNotApplyWardrobeTokens` (the same token in a
    real turn creates apparel — the positive control).
19. **Workflow references do not follow for PBAC** (`followReference:false` on `chatConfig.workflow`,
    `chatRequest.workflow`, `chatRequest.workflowInstance`, `chatRequest.event` — the precedent is `connection`,
    `policy` and the old `chatConfig.event`). Without it a chatConfig shared with someone who cannot read its workflow
    was unreadable to them as a whole; with it they read the config and resolution is the designed 403
    (`TestChatWorkflow.sharedConfigWithPrivateWorkflowIsReadableAndResolvesTo403`, red before the model change).
20. **Deleting a workflow that is still referenced** — measured, not designed: the reference reads back as absent, so
    the session / config resolve to the library `standard` and turns keep running
    (`TestChatWorkflow.deletedWorkflowStillReferencedBySessionAndConfig`). The Ux delete dialog says so.
21. **Deferred-remote turns run the session's workflow on the origin; only the generation is deferred (Stephen asked
    for the fix 2026-12-31; implemented the same day).** Measured first: the request's premise ("the remote side runs
    `WorkflowEngine.runDirect`") did not hold. The worker (`SystemTaskQueue` → `OlioTaskAgent.evaluateTaskResponse`)
    builds `new Chat(null, config, null)` and makes **one** `chat()` call; it never ran any graph. And deferred chat was
    broken on HEAD in both poll modes: local poll refused every task at the tier-2 gate because the task's chatConfig
    copy carried no `organizationId`/`id` (`[SERVICE-GATE] … The task chat configuration has no organization or no
    connection` → `Task response was null`, `scratch/chat-workflow-defer/head-deferred.log:63-70`), and remote poll
    could not load the connection at all (a null user cannot read it, so no `serverUrl`).
    What crosses the wire now (`Chat.remoteTaskConfig()`): a self-contained chatConfig copy — `id`, `objectId`,
    `organizationId`, `name`, `apiVersion`, `serviceType` (resolved), `model`, `chatOptions` — and a `connection`
    snapshot (`id`, `objectId`, `serverUrl`, `requestTimeout`, `apiKey` = the decrypted token, `dialect`, `upstream`).
    The worker's `configureChat` uses a carried snapshot when it has no user. Nothing about the workflow crosses the
    wire, so nothing is re-resolved as another user: `ChatTurnRunner` always runs `WorkflowEngine.runTurn` as the
    requesting user (resolve `chatRequest.workflow` → `chatConfig.workflow` → `/Library/Workflows/standard`, instance,
    `turnCount`, `lastTrace`), and `Chat.turnGenerate` — the `llm.generate` step — is the only point that defers
    (`checkRemote(req)` → task → `handleResponse`). `continueChat` no longer hands the turn off. Chat still runs only
    through the engine. The trace carries `deferred:true`; a deferred turn runs the buffer path even on the WebSocket
    (the task protocol has no streaming), and `ChatListener` delivers the reply as one `onChatUpdate` followed by
    `onChatComplete` (`StreamTransport.onDeferredReply`). Tests: `TestChatWorkflow.deferredRemoteTurnRunsTheSessionWorkflow`
    and `…StreamTurnRunsTheSessionWorkflowAndCompletes` (local poll; red on HEAD, see above), and
    `deferredTaskSurvivesTheRemotePollWire` (remote poll: the task goes through the `/rest/task/activate` serializer —
    foreign unfiltered module — and back as a `LooseRecord`; the worker `Chat(null, …)` gets serverUrl and api key from
    the snapshot and reaches the server; the HTTP hop itself is not run). Trust: a remote worker skips tier 2 and calls
    the URL and key its origin supplied, as it did before (the decrypted key rode in the task on HEAD too); it must
    trust the origin it polls, and `/rest/task/activate` hands tasks only to `admin` / `api` roles.
    **Limit:** side LLM calls made by POST steps (title, memory extraction, compliance, keyframe) go from the origin,
    not through the worker. Before this change a deferred turn did not run them at all. So a deployment that defers
    because the origin cannot reach the LLM now attempts those calls from the origin on every turn they fire, each
    bounded by its timeout (`analyzeTimeout`, 120 s default) — a new latency and failure mode. Turn the steps off in
    that workflow (or route them) if the origin has no LLM.
22. **Upgrade behaviour (Stephen, 2026-12-31: no migration needed).** The removed `chatConfig.extractMemories` / `memory*` values are not migrated (design line 11):
    a config that had extraction off now runs its workflow — the library one by default — with recall and extraction
    **on** until the user attaches a workflow with them off. Until an administrator re-runs `/chat/library/init` after
    deploying, an org with no `/Library/Workflows` refuses every turn with 409 ("not initialized"); init also links each
    library chatConfig that has no workflow to its shipped one.
23. **Optimistic version check on workflow save.** `PUT /chat/workflow/{oid}` compares the body's `graphVersion` with
    the stored one and answers 409 ("saved by someone else since you loaded it … Reload it and reapply your changes")
    on a mismatch; nothing is written. A body with no `graphVersion` is not checked (API callers that predate it). The
    record serializer omits a field equal to its schema default, so a workflow at version 1 serializes **without**
    `graphVersion`; the editor's `saveBody` therefore always sends one (absent = 1), and a null stored version reads as 1
    on the server. The check is check-then-act: two saves of the same version at the same instant can both land. The
    editor shows a "Workflow changed" confirm with Reload (`TestChatWorkflowService.TestStaleSaveIs409`,
    `e2e/chatWorkflowList.spec.js` "a stale save is refused…"). The generic `PATCH /rest/model` on `olio.llm.workflow`
    neither checks nor bumps `graphVersion`; only the workflow route is protected.
24. **Read-only comes from the server.** `GET /chat/workflow/{oid}/access` → `{objectId, canUpdate, library}`
    (`ChatWorkflowUtil.access`: `AuthorizationUtil.canUpdate` as the caller; 404 when unreadable). The editor is
    read-only when `canUpdate` is not true; the `library` flag only picks the chip label.
25. **Turn bookkeeping survives failure.** A GENERATE that throws (buffer) or a stream error/abort (`Chat.turnAbort`,
    fired from `ChatListener.onerror`) still runs `finish`: the generate step is marked failed in the trace, and
    `lastTrace` and `turnCount` are saved. An abort that arrives while generate is still executing is held and applied
    after it returns, so the turn thread and the stream thread never finish the same turn twice (`settled`). When
    `persistTurn` fails (e.g. the instance was deleted mid-turn) the engine re-resolves the instance
    (`ChatWorkflowUtil.repairInstance`) and writes once more; the outcome is on the trace context
    (`tracePersisted`) and logged WARN/ERROR — never thrown into the reply.
26. **A timed-out parallel step cannot write after it settles.** Each parallel step runs against a `TurnContext` view
    (`stepView(key, revoked)`) that shares the turn's state; on timeout the engine revokes the view before cancelling,
    and the view drops slot/accumulator/response/chatRequest writes with a WARN. Only a future still in the running
    set is settled.
27. **Steps resolve once per turn** (`runTurn` resolves, then `validate(user, wf, steps)`). **The engine executor is
    recreatable and shut down on webapp stop** (`WorkflowEngine.shutdown()` from `RestServiceEventListener`, after
    `ChatListener.shutdown()`), the `AsyncJobRegistry` pattern. **`WorkflowStepRegistry.unregister`** exists for tests;
    `TestChatWorkflow` unregisters its `test.*` types after each test and asserts none remain.
28. **Leftovers removed with the chatConfig memory/event fields:** `OlioUtil.limitSubplanFields` / `limitPlanFields`
    (no-ops once `event` left the model) and their test copies; `NarrativeUtil.describePopulation` (it read
    `chatConfig.event`, so it never did anything) and its three callers. `populationDescription` / `animalDescription`
    stay on the chatConfig model — nothing writes them now; dropping them is a schema change left for Stephen.

**W2 (2026-12-31):**

29. **Keyframe pipeline deleted, no migration.** `memory.keyframe`, the keyframe code in `Chat`, `keyframeEvery` /
    `lastKeyframeAt` / `keyframeSkipEchoThreshold`, the `memory:keyframe` label and memoryEvents, the `hasKeyframe`
    message field, the `(KeyFrame` history skips in `ChatUtil`, `chatOperations.keyframeSystem/User`, the MCP
    `/keyframe/` bucket (`McpContextBuilder.addKeyframe`, `McpFilterResult.keyframes`) and `keyframeEvery` in the
    shipped templates and library workflows are gone. Existing `am7://keyframe/...` memories keep their sourceUri
    (✓ Stephen: "drop it"); new memories use `am7://conversation/<chatRequest objectId>`. Removed chatConfig fields
    stay as orphan columns.
30. **`memory.interaction` is gone too** (with `extractInteractions` / `interactionEvery` / `lastInteractionAt` and
    `InteractionExtractor`, `prompts/interactionExtraction.json`, `TestInteractionExtractor`): `memory.episode`
    produces the interactions. The actor is the system character, the interactor the user character.
31. **`olio.interaction.segmentStart` / `segmentEnd`** (nullable int, boot patch). INT columns get DDL `default 0`, so
    `<= 0` means "unknown"; old rows are not rewritten and never count as scrolled out.
32. **conversationId = the chatRequest objectId** for every memory written since W2 (extract, episode,
    forceExtract). Locks, retry counts and the async slot key are per session (`Chat.memoryLockKey()` /
    `asyncSlotKey()`: the instance marker's lock key, else the chatRequest, else the chatConfig).
33. **`forceExtract` and the memory delete use the memory.extract step's marker.** `POST /memory/extract/{oid}` binds
    `ChatWorkflowUtil.extractionMarker(user, oid)` (workflowInstance.state of the session's first enabled
    memory.extract step), starts there, chunks by `memoryExtractionEvery`, and on a chunk failure leaves the marker at
    that chunk's start. `DELETE /memory/{oid}` calls `ChatWorkflowUtil.resetMemoryMarker(user, conversationId)`:
    for a W2 memory that rewinds that session's memory.extract marker(s) to 0; a pre-W2 memory carries a chatConfig
    objectId, matches no session and writes nothing.
34. **Memory thread-locals replaced by `MemoryTokens`** (immutable; context, relationship, facts, decisions, emotions,
    lastSession, systemIncluded). `memory.recall` publishes them on the `memory.tokens` slot; `prompt.compose` passes
    them explicitly through `PromptTemplateComposer.compose(..., MemoryTokens)` /
    `PromptUtil.getChatPromptTemplate(..., MemoryTokens)`. The seven `PromptUtil` memory ThreadLocals and
    `clearMemoryThreadLocals` are deleted. `memory.recall` and `prompt.compose` are now `.parallel()`: the W1
    thread-affinity is lifted. The `chatTime` ThreadLocal stays — it is set and cleared inside one call, not turn
    state. No new ThreadLocals.
35. **`InstanceState` writes are read-modify-write.** Each mutation re-reads the instance as the user, applies the op
    to the fresh state and PATCHes it, so two post steps (extract, episode) writing different keys in one turn do not
    overwrite each other. Markers and pending ranges live at `state[stepKey].lastAt` / `.pending` ("s-e" strings).
36. **Durable post steps (R7).** memory.extract and memory.episode record their window in `state[key].pending`
    before launching and remove it when done; the next turn replays what is left (the `PbRecoveryUtil` pattern).
    Replays are idempotent per range: an in-JVM in-flight set skips a range already running;
    `MemoryUtil.hasConversationMemoryForContext(convId, "messages:s-e")` and `EpisodeExtractor`'s
    segment check skip a range that already produced output; memory.episode gives up after 3 failed attempts.
37. **memory.episode** is one structured call (`promptTemplate.memoryEpisode.json`, outputFormat `episodes`): several
    episodes per window (type, description, both claims, outcomes, threats, reasons), each with up to 3 memories.
    Interactions are created as the user (two-phase: `AccessPoint.create`, then the `$flex` actor/interactor refs
    through `RecordUtil` — §4.11 item 5 only), attached to the session's conversation event, and each memory links
    its interaction. OUTCOME memories are dropped at parse. It is the first `ownConfig` step (W3's per-step config
    applies). BETRAY, THREATEN, COMBAT, COERCE, CONFLICT and OPPOSE are typed **hostile**.
38. **memory.timeline** (pre, reads `prompt.wire`): this event's interactions read through `AccessPoint` as the user,
    sorted by `segmentEnd`; only those with `0 < segmentEnd <= wireStart` (scrolled out of the wire window); rendered
    deterministically through the step's `header` / `entryTemplate` params (newest `maxEntries`); injected wire-only
    before the last user message (one-shot, like the recall note); published as `memory.timeline`.
39. **memory.relationship** (pre, parallel) derives valence (episode-distance weighted, half-life param), trend,
    last negative episode and counts on the fly — nothing persisted. It publishes `memory.relationship` and the
    `${relationship.valence|state|trend|episodes|negative|threats|lastNegative|summary}` tokens, and replaces the
    RELATIONSHIP 0.40 recall slice when present (`ChatMemoryParams.relationshipDerived`). The RELATIONSHIP memory type
    keeps durable facts only.
40. **Recall recency by episode distance** (`memoryRecencyHalfLifeEpisodes`, default 2): a memory linked to one of
    this conversation's episodes decays by how many episodes ago it happened, times a salience boost for its
    interaction's valence / threat / hostile type; wall-clock time is only a 1e-4 tiebreak. Unlinked memories keep
    the wall-clock multiplier.
41. **V2 array extraction removed** (`ChatUtil.MEMORY_EXTRACTION_V2`, `promptTemplate.memoryExtractionV2.json`,
    `memoryExtractionMaxPerSegment`); the default prompt is `memoryExtractionMultiAspect` and a non-multi-aspect
    extraction template fails with PROMPT_NOT_FOUND. `MemoryUtil.extractMemoriesFromResponse` stays. **Golden diff:**
    no fixture ever captured the V2 prompt — f10 already ran multi-aspect, because the memory.extract step passes that
    prompt name as a param — so nothing is re-baselined for V2. `f11_keyframeRest` and its fixture are deleted: its
    only subject was the keyframe request. All other fixtures must stay byte-identical (result in the W2 status).
42. **Incremental chat-history vectors (R3).** `olio.llm.vectorChatHistory.messageStart` / `messageEnd` (nullable
    int, boot patch). A turn embeds only `[highest messageEnd, message count)`; a store with any chunk at
    `messageEnd <= 0` (pre-R3) or whose highest `messageEnd` exceeds the message count (history trimmed) is rebuilt
    once, then incremental (`ChatHistoryVectorUtil`). One lock per request so concurrent saves cannot double-embed.
43. **Gossip is a params-only `memory.gossip` step** (gossipThreshold, gossipMaxSuggestions; enabled = gossip on;
    disabled in every library workflow, matching the old `gossipEnabled=false` default). `GET
    /chat/workflow/session/{oid}` returns `gossip {enabled, threshold, maxSuggestions}`; the Ux passes threshold and
    limit to `/memory/gossip`.
44. **Q19 "Sim filters chat events"** (✓ Stephen). `InteractionUtil.scopeToWorld(query, world)` restricts an
    `olio.interaction` query to the world's interaction group; `PriceUtil.calculateArtistryModifier` and
    `GameUtil.getSituation` use it (no world group → neutral / no list). Chat episodes live in the user's
    `~/Interactions`, so the sim never counts them. `GameUtil.getInteractionHistoryContext` is a chat reader
    (`memory.pairHistory`) and keeps seeing them.
45. **Library workflows:** every shipped workflow loses the keyframe and interaction steps (save→extract→title) and
    `memoryExtractionMaxPerSegment`, and gains `relationship` (event→relationship→compose), `timeline`
    (compose→timeline→generate) and a disabled `gossip`; `analysis` has relationship/timeline off with recall.
46. **`REST GET /chat/workflow/session/{oid}/interactions`** returns `ChatTimelineUtil.history`: episodes in segment
    order with claims, outcomes, threats, valence, "N replies ago" and linked memories, plus the derived relationship.
    The session is authorized through `AccessPoint` first; 404 when not readable.
47. **Test seam:** `LlmEmulator.observe` — the test-only wire tap now also sees requests to a real server (from
    `Chat.openOutboundStream`), so live-LLM tests assert on the exact wire request. Null in Service7.
48. **Stored pre-W2 workflows keep running.** Library rows are seeded create-only and users copied them, so stored
    workflows still carry `memory.keyframe`, `memory.interaction` and `memoryExtractionMaxPerSegment`. The engine
    treats those as retired (`WorkflowEngine.RETIRED_STEP_TYPES` / `RETIRED_PARAMS`): validation and resolution skip
    them, and `edges()` splices each retired key out (save→keyframe→extract→interaction→title runs as
    save→extract→title). Without this, every turn on such a workflow was a 409 (TestChatWorkflow caught it).
    `TestChatEpisodes.preW2StoredWorkflowStillValidates`.
49. **Acceptance passed on the 8B model; the kill criterion did not trigger** (✓ items 3 / 14). 12 scripted turns,
    betrayal in turn 2, wire window trimmed to 6 messages, `memory.episode` every 4 messages, `qwen3:8b` on the local
    container: the turn-6 wire request carries a timeline note naming the turn-2 episode ("betray — Stephen broke
    into Senna's strongbox…"), `memory.relationship` valence −0.16; the control run (memory.extract path) produced
    no note and no episodes. So **`memory.episode` replaces `memory.extract` in the `standard` and `rpg` library
    workflows** (key `episode`, label "Episodes", edges save→episode→title; rpg keeps its memory types and states
    `memoryEpisodeEvery` 6, the step default; standard takes the defaults). `generalChat`, `behavioral`, `coding`
    and `analysis` keep `memory.extract`. Tests whose subject is memory.extract pin it with
    `WorkflowTestUtil.Spec.extractPath()` (the episode step turned back into the pre-W2 `extract` step, same key and
    edges), and `noExtract()` implies it, so every golden stays on the exact pre-switch template.
50. **Memory status understands episodes.** `ChatMemoryParams.episodeEnabled` / `getEpisodeEvery()` /
    `getEpisodePrompt()` are filled by `ChatWorkflowUtil.memoryParams` from an enabled memory.episode step (which
    never turns `extractEnabled` on). `MemoryDiagnostics` no longer reports EXTRACT_DISABLED for an episode workflow,
    checks the episode prompt resolves (PROMPT_NOT_FOUND otherwise), flags a sparse episode cadence, and the status
    `settings` gain `episodes`, `memoryEpisodeEvery`, `memoryEpisodePrompt` (the chatConfig-era keys are kept).
51. **Existing orgs' library rows are not refreshed.** Seeding is create-only, so an org initialized before W2 keeps
    its old `standard` / `rpg` rows: they run (decision 48) but get neither `memory.episode` nor the relationship /
    timeline / gossip steps until the rows are re-seeded. Re-seeding overwrites stored workflow records, so it is left
    to Stephen (not done here); a new org, or a user's new copy of a re-seeded row, gets the W2 graph.
52. **Verifier review fixes (2026-12-31).** (a) `memory.pairHistory` read interactions by character pair only, with
    a raw search, so two users chatting with the same (shared) characters saw each other's episodes — now
    `GameUtil.getInteractionHistoryContext(user, actor, target)` lists through `AccessPoint` as the user with
    `organizationId` + `ownerId` conditions (§4.11 item 4); the game chat keeps the user-less read. The same query
    returned only the default query fields, so every history line read "unknown: unknown" for every caller; it now
    requests type / description / state / outcomes. (b) `ChatUtil.getChat` sets the Chat's chatRequest objectId, so
    `POST /memory/extract` memories get conversationId = chatRequest (#32). (c) On a workflow with no memory.extract
    step (standard, rpg) manual extraction keeps `instance.state[manualExtract]`, which memory delete rewinds; it
    re-extracted from message 1 on every call before. (d) Recall drops the RELATIONSHIP slice only when
    memory.relationship AND memory.episode are on (`ChatMemoryParams.dropsRelationshipSlice`; memory.episode's
    `configure` sets `episodeEnabled`) — generalChat / behavioral / coding lost the slice with nothing replacing it.
    (e) A failed memory window behind the marker (a replayed R7 range) stays pending instead of rolling the marker
    back over later windows; a window at the marker rolls back and drops its pending entry (one retry path, not two).
    (f) A throwing episode extractor counts as a failed attempt (gives up after 3). (g) A vector-store read error
    embeds nothing that turn instead of planning a rebuild (delete); locks are a fixed striped array. (h)
    `InstanceState` applies a mutation locally only after the write succeeded. Tests: `TestChatW2Units` (new),
    `TestChatEpisodes.manualExtractKeepsAMarkerOnEpisodeWorkflows` / `relationshipSliceFollowsTheEpisodeStep`.
53. **Golden `f13_interactionHistoryWs` re-baselined** (✓ Stephen, 2026-12-31: "Fix + re-baseline"). Its golden
    had captured the pairHistory projection bug (#52 a). One line changes, the injected history entry:
    `- unknown: unknown (result: unknown, Stephen: equilibrium, Senna: equilibrium)` →
    `- BETRAY: Senna sold Stephen's map to the smugglers (result: COMPLETE, Stephen: FAVORABLE, Senna: UNFAVORABLE)`.
    The owner scoping does not change it (the fixture's interaction is the test user's own). Every other fixture is
    byte-identical.
54. **UAT 5: `policy.run` step; policies run only when named** (✓ Stephen, 2027-01-01: "it should evaluate the same
    way chatconfig policy gets eval'd"; "I don't want policies being executed if they are [not] specifically defined
    by chatconfig or workflow"). (a) New post step `policy.run` (not singleton): exactly one of `policy` (an objectId
    param, `ParamDef.T_OBJECT` with `baseModel` `policy.policy`, read as the chat user through `AccessPoint.find`) or
    `policyTemplate` (a shipped `olio/llm/policy.<name>.json`). Validation refuses neither / both, an unknown
    template and an unreadable policy. `configure()` hands the policy to the Chat as a `TurnPolicy`; Chat's
    mid-stream check runs the chatConfig's policy and then every turn policy, and the step reports a mid-stream
    violation (`midStream: true`) or evaluates the finished reply. Result in slot `policy.result.<step key>`; a
    violation reaches the client through the same `onPolicyViolation`; no auto-tuning (that stays with
    `policy.evaluate` and the chatConfig's prompt). (b) `ResponsePolicyEvaluator` no longer guesses a template from a
    policy record's name (`deriveTemplateName` removed): a chatConfig `policyTemplate` runs that template, a `policy`
    ref runs that record through the policy pipeline, nothing else runs. (c) Consequence found by the test: the
    library policy seeder (`PolicyUtil.populatePolicyDefaults`) had built records the pipeline could not evaluate
    — patterns with no type, fact or match, and facts / patterns shared by operation name across templates, so
    "General Response Policy" got a rule with **zero** patterns (denies every reply) and "RPG + Bias" got 4 of 8.
    The name guess had hidden this. Fixed: pattern type OPERATION, a PARAMETER fact plus a STATIC match fact
    carrying the parameters, facts / patterns scoped per policy (`<policy> - <op> …`). **Existing seeded records are
    not repaired** (the seeder is idempotent on the policy name), so a chatConfig in an older org that references
    one of them now denies every reply; open for Stephen. Tests: `TestChatWorkflow#policyRun*` (4).
55. **UAT 8: an attached .rtf never reached the chat context** (Stephen, 2027-01-01, `SFRomanceNotes.rtf`). Measured
    in the am7test log for his attach: auto-vectorize stored the RTF **markup** (`ContentTypeUtil` types `.rtf` as
    `text/richtext`, and `DocumentUtil.getStringContent` read every `text/*` as raw UTF-8 before its Tika office check,
    so even `text/rtf` never reached Tika); the first chunk began `{\rtf1…`, `ChatUtil.getCitationText` took any
    `{`-leading chunk for a serialized `data.vectorChunk`, the failed import NPE'd and aborted `loadChunks` for the whole
    document, the summary came out empty and a `[summary-pending]` placeholder was saved — which also stops every later
    auto-summary of that document. Fixed in Objects7: any `text/*` / JSON content whose bytes start with `{\rtf`
    (`DocumentUtil.isRtf`) is extracted through Tika as `application/rtf`, and content types already in
    `OFFICE_CONTENT_TYPES` are no longer swallowed by the `text/*` branch; `getCitationText` unwraps only content that
    looks like a serialized record (`{`, whitespace, `"`) **and** parses, otherwise the content is the text. Documents
    already indexed with RTF markup keep their bad vectors and placeholder summary until Embeddings + Summary are re-run
    from the content-index dialog. Tests: `TestRtfContent` (3; the two non-LLM cases fail on the old code with the
    production errors).

---

## 11. Deprecation & dead-code cleanup inventory (2026-12-30 sweep)

Grep-based, cross-checked for callers in every module. "Unverified" marks runtime claims that were not run. Groups decide **when** each item goes: group 1 in W0 (no live callers, so the safest first cut), group 2 alongside the phase that supersedes it, group 3 out of this effort's scope (listed so nobody rediscovers them).

### 11.1 Group 1: delete in W0 (no live callers)
**Objects7 `olio.llm`:**
- `Chat.detectAndRouteAgentic` (`:2002-2070`, called every message, can never fire) + its call at `:1066`.
- `Chat` dead members: `getSDPrompt` / `SDPrompt` (`:2314-2350`), `generateChatTitle` wrapper (`:1621`), `includeScene` field / getter / setter (`:115, :913-919`, never read), `includeContextHistory` (`:102, :951-957`), `enableKeyFrame` + getter / setter (never read), `keyframeRole` + getter / setter (`:110, :694-700`), `MIN_KEYFRAME_EVERY_WITH_EXTRACT` (`:740`, unenforced), no-caller getters (`isIncludeMessageHistory`, `isChatMode`, `getPruneSkip`, `getApiVersion`, `getAnalyzeTimeout`, `getPromptTemplate`, `isPersistSession`, `getLastEchoScore`, `isRunawayDetectionEnabled`).
- `ChatUtil`: `getCreateUserPrompt` / `getCreatePromptData` (`:2762-2780`, broken: they load a non-existent `olio/llm/chat.config.json`); single-argument `getMaxTokenField(cfg)`, `supportsSamplingParams(cfg)`, two- and three-argument `applyChatOptions` (test-only); the commented-out `OllamaOptions` block (`:687-693`).
- Classes: `OllamaOptions.java`, `PromptConfiguration.java`, `PromptRaceConfiguration.java`.
- Models: `olio.llm.ollama.*` (message / request / response) + `MODEL_OLLAMA_*`; `olio.llm.openai.openaiContext` + `MODEL_OPENAI_CONTEXT`; the unused `MODEL_CHAT_MESSAGE` constant (the `olio.llm.message` model itself is live). **Fix, not delete:** `MODEL_CHAT_RESPONSE = "olio.llm.chatResponse"` vs the model's declared `"olio.llm.chatResponseModel"`.
- `chatOptions.typical_p`: stripped from every request (`Chat.java:4722-4745`), never sent.
- `MemoryExtractionPrompt` step 3 / `SOURCE_LEGACY` + `prompts/memoryExtraction.json` (resolves only for a name nothing sets).
- Orphan prompt resources: `prompts/pictureBook.{art-direction,portrait-prompt,extract-character-list,extract-scene-list}.json` (no loader; the `LlmEmulator.KIND_*` constants match prompt text, not files).
- Unused utilities: `MemoryUtil.searchMemoriesByTag`, `getMemoryPartners`; `PromptUtil.getMemoryContext`; `VectorUtil.getVectorModels`; `McpContextBuilder.addKeyframe` / `addMediaResource` / `addMetrics` / `addReasoning` and `McpContextFilter` render / ephemeral toggles (test-only).
- Defensive `try { … } catch { /* legacy configs */ }` wrappers around declared fields (`Chat.java:815-848, 3126-3146, 3737, 3964`; `ChatUtil.java:1360`) collapse to plain reads.
- Stale comments: `Chat.java:1318` (autotune "saves a variant"), `:1950-1952`, `InteractionExtractor.java:25,39`, `ConversationQualityMetrics.java:15`.

**Service7:** `sockets/ChainEventHandler.java` (unreferenced); `GameService.java:653-654` populating the non-existent chatConfig fields `serverUrl` / `apiKey`.

**Ux752:** `SceneGenerator.PanelView` (a no-op returning null, still rendered at `features/chat.js:1781`) + `toggle` / `isVisible`; `ChatTokenRenderer.js:16-20` window globals; `LLMConnector.resolvePrompt` (no callers); `chatUtil.makeChat`'s ignored `sServerUrl` parameter and the pre-refactor connection backfill (`:41-80`); stale hints in `forms.chatConfig` (`analyzeTimeout` "2x requestTimeout", "per keyframe").

### 11.1.1 W0 outcome (2026-12-30)
Each item was re-grepped across every module (Java, JS, JSON, tests) before deletion. "Test-only" items were deleted together with the tests that only exercised them, or those tests were moved to the surviving overload.

**Deleted:** `Chat.detectAndRouteAgentic` + its call (and Agent7 `TestAgentChatBridge.testDetectAndRouteAgentic`); `Chat.getSDPrompt` / `SDPrompt`; `generateChatTitle`; `includeScene`, `includeContextHistory`, `keyframeRole` members; `isEnableKeyFrame`; `MIN_KEYFRAME_EVERY_WITH_EXTRACT` (+ the two tests that only asserted the constant); the no-caller getters (`isIncludeMessageHistory`, `isChatMode`, `getPruneSkip`, `getApiVersion`, `getAnalyzeTimeout`, `getPromptTemplate`, `isPersistSession`, `getLastEchoScore`, `isRunawayDetectionEnabled`). `ChatUtil.getCreateUserPrompt` / `getCreatePromptData` (and `newPromptData`, whose only caller was `getCreatePromptData`); single-arg `getMaxTokenField` / `supportsSamplingParams` and the two-/three-arg `applyChatOptions` (test callers moved to the explicit overloads); the commented `OllamaOptions` block. `OllamaOptions`, `PromptConfiguration`, `PromptRaceConfiguration`. Models `olio.llm.ollama.*` + `MODEL_OLLAMA_*`, `olio.llm.openai.openaiContext` + `MODEL_OPENAI_CONTEXT` (all `ioConstraints: unknown`, no tables; also removed from Ux752 `modelDef.js`). `MemoryExtractionPrompt` LEGACY step + `SOURCE_LEGACY` + `prompts/memoryExtraction.json` (and the two `TestPhase14Memory` tests that loaded that file). The four orphan `prompts/pictureBook.*` files. `MemoryUtil.searchMemoriesByTag`, `getMemoryPartners` (+ `TestGossip.testMemoryPartners` and its assertion in `testEmptyWhenNoPartners`); `PromptUtil.getMemoryContext`; `VectorUtil.getVectorModels`; `McpContextBuilder.addMediaResource` / `addMetrics` / `addReasoning`; `McpContextFilter` render / ephemeral toggles (the filter now always strips ephemeral and inline blocks, which is what its only production caller got). Defensive try/catch wrappers (`Chat` configureChat, extraction config reads, `lastKeyframeAt` / `lastInteractionAt` triggers; `ChatUtil` summaryWorkers) collapsed to plain reads. Stale comments fixed (`Chat` autotune and keyframe chunk size, `InteractionExtractor`, `ConversationQualityMetrics`). Service7: `ChainEventHandler` (and the two chain entries in `TestServiceGateInventory`; its `ChatService.chat` admission entry now points at `ChatTurnRunner.run`). Ux752: `SceneGenerator.PanelView` / `toggle` / `isVisible`; `LLMConnector.resolvePrompt`; `chatUtil.makeChat`'s ignored `sServerUrl` parameter (all callers updated); `forms.chatConfig` hints corrected.

**Fixed, not deleted:** `MODEL_CHAT_RESPONSE`: the model JSON now declares `olio.llm.chatResponse` (was `olio.llm.chatResponseModel`), matching the constant and the `domain.name` convention (`TestChatW0Seams.chatResponseModelNameMatchesItsConstant`).

**Kept (live caller), listed for a later phase:**
- `Chat.setEnableKeyFrame` + field: called by Agent7 `AgentToolManager` / `ChainExecutor` **and by ISO42001 `TestExecutor`**. The field is never read, so the setter is a no-op; goes with the keyframe pipeline (W2). **Agent7 moved to `src/deprecated/` after W0** (Stephen 2026-12-30: no longer built, Service7 no longer depends on it). Re-grepped 2026-12-30 across Objects7 / Service7 / Console7 / ISO42001 / Ux752: `IChainEventListener` and `ModelNames.MODEL_CHAIN_EVENT` + `models/tool/chainEventModel.json` now have no reference outside their own declarations (Agent7 was the only user). `MemoryUtil.extractMemoriesFromResponse` is still called by `Chat` and is not orphaned.
- `MODEL_CHAT_MESSAGE`: it is the `OlioModelNames.MODELS` entry that registers the live `olio.llm.message` model (`SchemaUtil` builds `/rest/schema` from `MODELS`); removing the constant would unregister the model.
- ~~`chatOptions.typical_p`~~: **removed after W0** (Stephen 2026-12-30: "if not used by any LLM then remove"; no upstream accepts it). The field is gone from `olio.llm.chatOptions` and `olio.llm.openai.openaiRequest`, the resumed-session wire prune in `Chat.chatInternal` is gone (no record can carry the field), and Ux752 no longer offers it (`formDef.js`, `modelDef.js`, `LLMConnector.js` clone list). `TestUpstreamWireEmission`'s `REMOVED_EXTENSIONS` wire-absence assertions stay as a guard against reintroduction. Side effect: `chatOptions` is embedded in `chatConfig`, so a config saved before the removal still carries `typical_p` in its stored data, and each read logs `RecordDeserializer - Invalid field: olio.llm.chatOptions.typical_p` at ERROR (the field is skipped, nothing fails) until the config is re-saved. Old sessions drop the field the same way, so it cannot reach the wire.
- `McpContextBuilder.addKeyframe`: test-only, but its tests build keyframe blocks for the `/keyframe/` filter category, which is Group-2 W2 scope; goes with the keyframe pipeline.
- Ux752 `ChatTokenRenderer.js:16-20` window globals: read by the renderer itself (`:125-357`) and by `bugfix3*.spec.js`.
- `GameService` populate list (`:654`, `serverUrl` / `apiKey`): not a pure dead-code removal. The two non-existent fields make `StatementUtil` throw `FieldException`, `DBSearch` returns null, and the whole `populate` silently does nothing; dropping them would make `chatOptions` actually load on `POST /game/chat` and change what is sent to the LLM. Reverted in W0 (verifier finding); fix it deliberately, with a test, in W3 when connection/options resolution moves.
- Ux752 `chatUtil.makeChat` connection backfill (`:69-82`): repairs fixed-name configs such as `MoodRing` that predate the connection refactor; no server-side migration does that.

**Newly orphaned by these deletions (not in §11.1; left for W4):** `PromptUtil.getSystemSDTemplate` and `chatOperations.json` `sdCommandDefault` (their only consumer was `Chat.getSDPrompt`).

### 11.2 Group 2: delete with the superseding phase
| Item | Goes in | Note |
|---|---|---|
| `chatConfig` fields listed in §4.9 | W2 / W3 / W6 | incl. `serviceType` (add `ConnectionDialectEnumType.LOCAL` first; switch `ChatLibraryUtil.detectForSeed`, Ux `ChatSetupWizard`, `LLMConnector` clone lists), `promptTemplate`, `userPrompt`, `population/animalDescription` |
| Keyframe pipeline | W2 (**removed**, §4.11) | **Live behaviour**, replaced by `memory.timeline` (§4.11). `MemoryService.deleteMemory` resets `lastKeyframeAt` and `forceExtractMemoriesInternal` chunks by `keyframeEvery`, both of which move to the extraction step's own marker. Every memory's `sourceUri` is `am7://keyframe/<cfg>` (`Chat.java:3258`): rename it and check the `/keyframe/` URI consumers (`McpContextFilter:84`, `McpFilterResult`, `Am7Uri:89`) before removing the filter. Old-history skips in `ChatUtil:3510-3521, 2599-2616` are removed (no compatibility requirement). Ux: `LLMConnector.js:714, 875-878`, `ChatTokenRenderer.js:253, 311` |
| V2 (array) memory extraction | W2 | **Risk:** NULL `memoryExtractionPrompt` rows fall back to **V2** today (`Chat.java:3131`, `MemoryExtractionPrompt:57`), and no shipped template sets the field, so V2 is what library configs actually run. Re-baseline that golden fixture deliberately. Keep `MemoryUtil.extractMemoriesFromResponse` (Agent7 uses it). Remove `ChatUtil.MEMORY_EXTRACTION_V2`, `promptTemplate.memoryExtractionV2.json`, `memoryExtractionMaxPerSegment` |
| `MemoryService.deleteMemory` inline cascade vs `MemoryUtil.deleteMemoryWithCascade` | W2 | keep one (the util) |
| `ChatEventUtil` event bound to `chatConfig.event` via `RecordUtil.updateRecord(chatConfig)` | W2 | **Defect:** PBAC bypass that writes onto a possibly shared or library config; every session on it shares one event. Move to `chatRequest.event` (§4.11); remove `chatConfig.event` |
| `GameUtil.getInteractionHistoryContext` unscoped raw search | W2 | character-pair query across all conversations, no owner / org / PBAC (same pattern as KI-112); becomes `memory.pairHistory`, read as the user |
| Single-context `chatRequest.context` / `contextType`, `sessionContext.context` | W5 | RAG reads only `contextRefs`; remove the REST / MCP writers (`ChatService:714-716, 813-822`, `Am7ToolProvider:431-432, 478`) and the Ux fallback rows (`ContextPanel.js:238, 488-489`, `ConversationManager.js:52`) |
| promptConfig and everything in §4.10.3 | W4 | incl. `/chat/prompt`, `GET /chat/config/prompt/*`, `VectorService /vector/summarize/{type}/{size}` |
| `ChatUtil.getCreateChatConfig` (`@Deprecated`, OI-60) | W4 | main callers are Console `OlioAction` only; ~40 tests move to `OlioTestUtil.getCreateChatConfig` |
| `POST /chat/clear` no-op | W7 | **Removed** with the Ux "Clear history" action (Stephen, 2026-12-30). `/chat/clearAll` remains for caches |
| MCP character attach fork bypass | **done 2026-12-30** | `TestMcpSessionCharacterAttach` |
| MCP context attach missing `contextRefs` | W5 / W7 | the shared attach util |
| `OlioContext.enroleReader` (no authZ, KI-115) | W0 (**done 2026-12-30**) | Console `OlioAction:395` → `registerUser(user, user, false)`; delete `enroleReader` |
| `MemoryService` `/search`, `/chat/{id}/{limit}`, `/conversation/{id}`, `/cleanup`; `VectorService` `/reference`, `/meta*` | W7 | **no Ux callers.** Only the test harness or a security test touches them. Remove, or keep as API surface (they are cheap); flagged rather than assumed |
| Chain surface (REST, WS, `ChainEventHandler`, `ChainManager.js`, `pageClient.js:494-499` routing) | W0 (**done 2026-12-30**) | **removed** (early workflow prototype). Service7 no longer imports or reflects any Agent7 class; its POM dependency on Agent7 is still present (decision for Stephen). Objects7 `IChainEventListener` / `MODEL_CHAIN_EVENT` / `tool/chainEventModel.json` stay: Agent7 `ChainExecutor` uses them |
| Remote task deferral | — | **deferred**: kept working inside the `Chat` transport, not ported, not removed |
| `gossip*` | W2 | move to the `memory.gossip` step params; the Ux passes them to `/memory/gossip` |
| `apiVersion` | W3 | moves to `system.connection` |

### 11.3 Group 3: outside this effort (recorded only)
- `chat.renderPath=v1` rollback keeps the `@Deprecated` `SceneCompositeUtil` v1 methods (`:138-281`) live via `ChatSceneRenderUtil:176`; this belongs to the PictureBook / scene track.
- `PictureBookUtil.tagApparelSceneIndex` (`@Deprecated`, PB2 path), `SDUtil` deprecated `style` overloads (`:667-676`).
- ~~`OlioContext.enroleReader`~~: moved to group 2 (KI-115, W0).
- `CharacterUtil.isDeceased` (TODO → `state.alive`), `OlioUtil:426`, `FlexValueType` TODOs; `policy.fact.factType` `"deprecated": true` (enforcement of `FieldSchema.isDeprecated()` not checked).
- Ux: `cardGame/ui/phaseUI.js:331` deprecated resolution UI, `workflows/pictureBook.js:109` deprecated wizard steps, `workflows/pictureBookCharacters.js:1591` deprecated pop-in; comment-only references to `deprecated/AccountManagerUx7` (`LLMConnector.js:851`, `workflows/makeFact.js:10`, `startGameWithCharacter.js:10`).

---

## 12. Open UAT issues

Issues reported in UAT that are not yet fixed. Recorded as reported; not reproduced, diagnosed or designed unless a
line says so. Move an entry to §10.1 (with its tests) when it is fixed.

Reported by Stephen on 2027-01-02. None of these has been reproduced, diagnosed or designed yet.

1. **Chat conversations can't be attached as a chat attachment.**
2. **The system or user character is randomly nude in scene prompt construction.** The full
   `store` → `apparel` → `wearable` structure has to be loaded before the current-attire language is generated.
3. **Multiple tags in `${image.tag1,tag2}` don't seem to be processed when the image doesn't exist.**
4. **Duplicate `${image.tag1,tag2}` tokens aren't processed, and they should be.** Inside `<private>` they should be
   skipped. A duplicate in the same chat should generate a second, third (and so on) image.
5. **Possible issue: browsing and cleaning up chat-created `olio.event` / `olio.interaction` objects and memories.**
   Chats and memory steps create these objects (W2, §4.11 / §4.12), so there needs to be a way to browse them and a
   way to clean them up. Deleting a chat must **not** auto-purge its memories, events or interactions; cleanup is a
   separate, explicit action. Existing pieces: the Ux Timeline view exists but is rudimentary (Stephen, 2027-01-02),
   and it is backed by `GET /chat/workflow/session/{oid}/interactions` (§7 W2, §10.1 #46). No cleanup path has been
   looked for yet, and no check has been made that the Timeline view covers events, interactions and memories or only
   interactions. Related: KI-123 (these objects are meant to
   be shareable).

Possibly open: **UAT 4** (a local DB search step). R13 above mentions it, but no such step is registered.
Also note the numbering mismatch: the RTF fix (§10.1 #55, "UAT 8") was committed as "G9 UAT 6,7".
