# AccountManager7 — Known Issues / Backlog

Running list of known issues and out-of-scope refactors surfaced during development. Add entries with date + context. This is a tracker, not a commitment — scheduled work moves into the relevant phase/plan.

Numbering is global and never reused. Closed entries with no inbound citations were moved 2026-10-25 to `archive/KnownIssues-closed.md` (one-line stubs stay here so `KI-NN` greps still hit). Next free number: **KI-123**.

> **Evidence note 2026-12-21:** entries that cite logs under `scratch/post10-3/`, `scratch/p10-*` or `scratch/cleanup/` (notably KI-93…KI-98) now point at deleted files — those directories are gone (date and actor unknown; see `ArtifactInventory.md` and ledger §6.C 318). The `log:line` quotations in these entries and in the PB ledger are the only remaining evidence.

> **Phase 10 (2026-11-10): PB1 and FLUX Kontext are removed from the build** (`PictureBookV3Design.md` §28.1 Stage 4 and §37;
> `PictureBookV3Implementation.md` §6.C 270–274). Any entry below that names `PictureBookUtil.generateSceneImage` / `prepareImages`, the
> `picturebook.renderPath` gates, `SWUtil.newKontextSceneTxt2Img`, `TestKontext`, `kontext-test-output/`, `compositeMode=kontext` or the six
> `kontext*` fields describes code that no longer exists and is history unless its own dated note says otherwise. Open entries this touches:
> KI-47 (its `TestKontext` items are moot — the class is deleted), KI-59 (the Kontext composite evidence is history; the FLUX.2 landscape
> reference is a V3 design question), KI-89 and KI-91 Q4 (dated notes added in place). PB1-only rows are enumerated and, only on an explicit
> flag, deleted by Console7 `-pbLegacyCleanup` / `-pbLegacyPurge` (`PbLegacyCleanupUtil`); the six `kontext*` columns stay on every table
> until Stephen flips the off-by-default `dropColumns` property.

---

## Ux752 — Cross-view consistency (2026-07-09, Stephen)

### KI-13. Many Ux752 views are inconsistent — comprehensive refactor needed — OPEN (discovery inventory added 2026-10-07; refactor awaits Stephen's decisions, see list below)
Stephen's assessment: a significant number of views across Ux752 have drifted inconsistent with each
other — patterns, conventions, and behaviors that should be uniform across the object/list/form views
have diverged view-by-view (see the KI-2/KI-3/KI-7/KI-9 series above for concrete examples of this class
of drift already found and partly fixed piecemeal — picker/list/pagination/toggle state handling each
had their own divergent bug). This entry is the umbrella: the piecemeal fixes are treating symptoms:
**a comprehensive cross-view audit + refactor is needed**, not filed as specific bugs yet.
**Fix direction:** before refactoring, run a discovery pass across `src/views/*.js` and
`src/components/*.js` to catalogue where the same concern (query/pagination state, picker/container
resolution, cache invalidation, list-vs-icon-view toggling, embedded/picker-mode gating, etc.) is
implemented differently in different views, then converge on one shared implementation per concern
(likely consolidating into `views/list.js`/`components/pagination.js`/`components/picker.js` helpers that
every view calls, rather than each view re-implementing its own variant). Scope and sequencing TBD —
this is a backlog placeholder, not a plan.

**Discovery pass done 2026-10-07 (ux-specialist; grep-based inventory of `src/views/*.js` +
`src/components/*.js`, line numbers as of that date). One small item fixed; the rest need Stephen's call
on the target shape before anything is converged.**

1. *Query execution — three styles, one concern.* Callback `am7client.search(q, cb)`: `list.js:558`,
   `object.js:178`, `object.js:1160`, `notifications.js:20`, `pagination.js:260`. Promise `page.search(q)`:
   `list.js:286`, `object.js:681`, `objectViewRenderers.js:105/141/221`, `olio.js:167/195`,
   `sdConfig.js:150/183/215`, `tableListEditor.js:140`, `tree.js:353`. Raw `am7client.list(...)`:
   `tree.js:276`. Only `pagination.js:83-90` applies the KI-9 freshness pattern (local `clearCache(type,true)`
   **and** `q.entity.cache=false`); none of the other 16 hand-built queries sets `cache` at all, so each reads
   whatever the server's `/rest/model/search` cache holds for that key. DECISION: one `page.search(q, {fresh})`
   helper that owns the cache flag, and whether the callback form is retired.
2. *Cache invalidation — `am7client.clearCache(type, bLocalOnly, fH)` is called in four shapes.*
   `(type,false)` server+local: `object.js:280/294/311/519/576`, `membership.js:401/436`,
   `formFieldRenderers.js:750/764`. `(type,true)` local only: `object.js:744/745/822/823`,
   `tree.js:87/104/121/126/141`, `pagination.js:89`, `pageClient.js:719`. `(type)` (2nd arg undefined →
   a server round trip): `olio.js:123/163/274-276/294/388-390`, `sdConfig.js:249`, `object.js:364`,
   `formFieldRenderers.js:1004`. Full wipe `(0,false)`/`(0,1)`: `sig.js:106`, `asideMenu.js:160`,
   `topMenu.js:112`. A local-only clear followed by a query without `cache:false` is the KI-9 bug shape;
   `tree.js` Add Child/Delete/Refresh do exactly that before `am7client.list(...)` (not verified whether
   `/rest/list` is server-cached — check before "fixing"). DECISION: the one semantic a shared
   `invalidate(type)` should have (local + `cache:false` on the next read, vs. always the server GET).
3. *Container/path resolution.* FIXED (small): `page.findObject`/`page.makePath` callers spell the
   sub-type as `"DATA"` (`list.js:699/709/772`, `picker.js:37-255`, `tree.js:349`, `sdConfig.js:141/205`),
   `"data"` (`dnd.js:200`, `panel.js:38/74/270`, `picker.js:255`, `pageClient.js:649/702`,
   `formDef.js:3785/3817`) or `"UNKNOWN"` (`pageClient.js:665`). `PathService.doMakeFind` upper-cases
   server-side, but `am7client.makeFind` keyed its cache on the raw string (`FIND-data` ≠ `FIND-DATA`), so
   the same path was fetched and cached once per spelling. `am7client.makeFind` now normalizes the sub-type
   (`core/am7client.js`); `src/test/findPathSubtypeCase.test.js` (4 tests; all 4 fail with the normalization
   line removed, pass with it). Still open: default paths are hard-coded per feature — `~/Gallery`
   (`designer.js:81`, `pageClient.js:918`, `formDef.js:3817`), `~/Voices` (`formFieldRenderers.js:734`),
   `~/Data/.preferences` (`sdConfig.js:140/204`), `~/.messages` (`panel.js:270`), `~/Characters`
   (`formDef.js:3785`), `/Olio/Universes` (`list.js:699`, `tree.js:349`) — while `am7view.getPathForType`
   (`view.js:267`, model `group` → `~/<group>`) has no caller outside `view.js`; and `page.user.homeDirectory`
   is dereferenced directly at 9 sites (`explorer.js:82`, `navigator.js:105`, `asideMenu.js:27`,
   `breadcrumb.js:66`, `panel.js:36-74/241`, `tree.js:190/381`, `pageClient.js:678/710`). DECISION:
   whether the per-feature paths become model `group` metadata resolved through `getPathForType`.
4. *List-vs-icon toggling.* One implementation (`list.js` `gridMode` 0/1/2, 15 sites; `decorator.js`
   reads `ctl.gridMode` at 6). The page size is re-derived by hand at `list.js:837/885/1359` as
   `gridMode === 1 ? defaultIconRecordCount : defaultRecordCount`, so large-grid mode (2) scrolls
   infinitely at the table page size (10). Not changed — DECISION: intended, or should 2 use the icon count.
5. *Embedded/picker-mode gating.* `list.js` keeps three independent booleans (`pickerMode`,
   `embeddedMode`, `containerMode`, set at `:1402-1407`, mutated at `:1525/:1554`) and branches on a
   per-site subset of them at 27 places (`:200-:1573` — e.g. `:393` next/prev uses `embedded||picker`,
   `:550` navigation uses `embedded||picker||container`, `:1165` the group-contained check uses yet another
   combination); `pagination.setEmbeddedMode(embedded||picker)` mirrors one of the subsets. Per-instance
   state is already isolated (`newListControl()` factory; `picker.js` owns its own instance), so this is a
   readability/consistency problem, not a leak. DECISION: collapse to one `mode` enum before touching the
   27 sites.
6. *Picker type resolution (enum → model).* Three parallel derivations that all end in
   `am7view.typeToModel`: `object.js:425-451` (`useEntity[pickerType.slice(1)]` / sibling DOM field),
   `membership.js:86-100/199` (`ctx.inst.api[field.foreignType]()` / `ctx.entity[typeAttribute]`),
   `tableListEditor.js:170-171/530` (`ctx.entity[ctx.field.foreignType]`). Converging on one
   `resolvePickerType(field, entity, inst)` is mechanical but touches the KI-1/KI-2 paths — do it with the
   existing `e2e/groupMembers.spec.js`/`roleMembers.spec.js` as the gate.

Related closeouts from the same audit (items 7-8 of the 2026-10-07 list), all comment- or port-level, no
new KI numbers taken:
- `views/object.js` `makeFact`/`startGameWithCharacter` stubs → real workflows (`src/workflows/makeFact.js`,
  `src/workflows/startGameWithCharacter.js`; `e2e/makeFact.spec.js`, `e2e/startGameWithCharacter.spec.js`,
  `src/test/makeFactStartGame.test.js`).
- `core/pageClient.js` wssSend string recipient → Ux7 port (`src/test/wssSendRecipient.test.js`).
- `cardGame/designer/exportPipeline.js` card-back rendering implemented (`src/test/exportPipelineBack.test.js`),
  but the whole export stays disabled in Ux752 because `html2canvas`/`JSZip` are not shipped (Ux7 loaded them
  from `node_modules` via `index.html`); adding the two deps is Stephen's call.
- `test-harness/llmTestSuite.js` now imports `am7sd`/`am7imageTokens`/`am7audioTokens`; the Ux752 port of
  `chat/ChatTokenRenderer.js` had dropped Ux7's `parseImageTokens`/`parseAudioTokens` — restored
  (`e2e/llmTestSuiteTokenModules.spec.js`). Still failing in that harness and NOT fixed (out of scope):
  102b "pruneForDisplay citations removed" — Ux752's `pruneForDisplay` lacks Ux7's
  `pruneOut("--- CITATION", "END CITATIONS ---")` step.
- `features/chapBook.js` `fetchSets()`: comment corrected (GET `/olio/chap-book/sets` + POST `/olio/chap-book/set`
  exist; set membership would go through `am7client.member('olio.cb.set', id, 'poems', 'olio.cb.poem', poemId,
  bool)`); no set-picker UI exists and nothing calls `fetchSets()` — product call.
- `core/view.js` type-driven-picker note and `core/formDef.js` header / `promptRaceConfig.raceType` notes
  rewritten to describe current behaviour (the dead `forms.races` stub, whose `form:` resolved to `undefined`,
  removed). Observed, not changed: the race picker omits `V` (Vampire) and `O` (Custom) that
  `PromptUtil.buildRaceReplacements` matches.

### KI-16. Range-slider handling is inconsistent (≥5 divergent implementations) and can show durably-wrong values on `olio.charPerson` statistics/personality — OPEN (2026-07-10, Stephen)

Instance of the KI-13 class, investigated in depth per Stephen's request. Two sub-findings — a
composition/consistency bug (client, confirmed by code) and an empirically-verified but distinct
data-correctness bug hit while reproducing (server-side, flagged for backend-specialist) — plus a
full catalogue of the divergent slider implementations across the codebase.

**Reproduction method:** live REST calls (`ensureSharedTestUser()`, org `/Development`) against
Tomcat `:8443`, plus a disposable Playwright script against a live `npx vite dev` (`:8899`) driving
`https://localhost:8443/AccountManagerService7/rest`, viewing `olio.charPerson`
`7d7b730a-f9c3-4c73-9bd1-dd0c11416e90` ("Chananya Slate Hausauer"). The exact "physicalStrength /
physicalEndurance blank on first paint, fixed by refresh" instance Stephen saw was **not** reproduced
verbatim on this record (those two fields painted correctly on first open in every run) — consistent
with a timing/cache-dependent race that isn't 100% reproducible on demand, not a refutation of the
report. What *was* reproduced, 3× independently, is the mechanism below and a same-class symptom on
two sibling sliders of the identical form.

**Finding A — client, confirmed by code + live capture: the nested-model sub-form loader in
`views/object.js` always re-fetches data the page already has, through a cache that is durable
across reloads and blind to field projection.**
- `views/object.js:171-178` (`loadEntity`) loads the whole `olio.charPerson` via
  `am7client.getFull()`, whose doc comment says it exists specifically "to load all nested foreign
  models (personality, statistics, etc.)" — confirmed live: `GET .../olio.charPerson/{id}/full`
  returns a fully-populated nested `statistics` block (real `physicalStrength`, `agility`, etc.)
  before any tab is even clicked.
- Despite that, `modelForm()`'s `form.model && form.property` branch (`views/object.js:1072-1147`,
  used by every `model:true` sub-form — `statisticsRef`, `personalityRef`, `profile`, …) *always*
  fires a second, independent `am7client.search()` for the same sub-object the first time its tab is
  activated (`views/object.js:1100-1119`), regardless of whether `mo` already holds complete data.
  Live capture confirms this second call actually fires (`POST /rest/model/search type=olio.statistics
  request=[physicalStrength,...,health,...]`) every time the Statistics tab opens.
- That second call's result is merged straight into `existing.entity[k]` (`views/object.js:1110-1114`)
  field-by-field, bypassing the `inst.api`/decorator setter path entirely and relying solely on
  Mithril's implicit `m.request` autoredraw — there is no explicit `m.redraw()`, no loading indicator,
  and no distinction shown between "not yet arrived" and "arrived, unchanged."
- That second call is also subject to `am7client`'s query cache, which (a) defaults every query to
  `cache: true` (`core/am7client.js:309`), (b) is backed by a **`localStorage`-persisted, 5-minute-TTL
  cache** (`core/cacheDb.js:11`, `:85-94` — "Persistent, TTL-aware cache backed by localStorage" — it
  survives a full page reload, contradicting the assumption that hitting refresh reliably clears
  staleness), and (c) computes its cache key from `type, order, limit, sortField, startRecord,
  recordCount, userId,` and the filter `fields` — but **never from `request`** (`core/am7client.js`
  `q.key()`, lines 353-367). Two queries against the identical type + filter + sort/paging but with
  *different* requested-field projections (e.g., a narrow list/preview query for `olio.statistics`
  somewhere else in the app vs. this full-field "fix-up" fetch) collide on the same cache key and can
  silently serve each other's differently-shaped payload for up to 5 minutes, spanning multiple page
  loads. This is exactly the shape of bug that would look like "shows a stale/wrong value, sometimes
  fixed by a refresh, sometimes not" — the fix depends on TTL/eviction timing, not a deterministic
  redraw.
- Scope: every `model:true` sub-form in the app is affected (statistics, personality, profile, and
  any future ones), not just charPerson statistics.

**Finding B — server, empirically confirmed live, distinct bug hit while reproducing Finding A (flag
to backend-specialist, not a Ux752 fix):** on the sampled `olio.statistics` record, the fields
`health` (regular `int`, `default: -1`) and `save` (`virtual`, `ComputeProvider`/`PERC20`,
`modelDef.js` ~line 7147) come back **entirely absent** from every query style tried — the default
list-query projection, an explicit `request` array naming them outright, and `/full` — verified 3×
independently including with `cache:false`. Sibling virtual/computed fields on the same record
(`athleticism`, `maximumHealth`, both `ComputeProvider`/`AVG`) *do* compute and serialize correctly in
the same responses, so this isn't "virtual fields never populate" — it's specific to `health`/`save`.
Because the client decorator's fallback (`core/model.js` `rangeDecorator`/`numberDecorator`
`decorateOut`, lines ~598-643: `if (v == undefined) v = (typeof f.default == "number") ? f.default :
0;`) silently substitutes the compiled-in schema default whenever a field is `undefined`, the
`health` slider permanently renders `-1` (a value that looks plausible — it's inside the field's
declared range) with **no UI cue that this is a placeholder, not persisted data** — indistinguishable
from a real, deliberately-set minimum. This can't be fixed by any client-side refresh; the field
simply never arrives. Backend fix direction (not implemented here, out of Ux752 scope): check
`ComputeProvider`'s `PERC20` path for `save`, and whether `health` is actually persisted for
generated characters vs. always `null` (see `objects7-reference.md` computed-field/`ComputeEnumType`
docs). Ux752-side compounding factor worth fixing regardless: `rangeDecorator`/`numberDecorator`
give the "never arrived" and "genuinely equals the default" cases the identical rendering — there is
no way for a user (or QA) to tell them apart from the slider alone.

**Finding C — catalogue of divergent range/slider implementations found across the codebase (the
"spinner vs. label" part of the report), at least five distinct patterns, not two:**
1. `components/formFieldRenderers.js` `renderers.range` (lines 201-273) — the generic, schema-driven
   renderer used by every `formDef.js` field with `format:"range"` (charPerson `statistics`,
   `personality`, LLM `chatConfig` fields like `maxTokens`/`temperature`, etc., via
   `views/object.js`). Renders a slider **and** a companion numeric spinner input side by side; no
   visible text label (`sr-only`); min/max/step derived from the field's schema
   (`minValue`/`maxValue`/`type`); wired through `inst.api`/the decorator pipeline
   (`rangeDecorator`/`numberDecorator` in `core/model.js`); updates live via `oninput`.
2. Bespoke, schema-blind range inputs duplicated near-identically across the image-generation
   workflow panels — `workflows/reimage.js:294-367`, `workflows/reimageApparel.js:44-58`,
   `workflows/pictureBook.js:755-793`, `components/SdConfigPanel.js:95-108` (a fourth near-copy of
   the same widget, only in `SdConfigPanel.js` is it actually deduplicated into one `rangeInput()`
   helper reused by its own callers). Renders a **single** `<input type=range>` with **no** spinner;
   the current value is baked directly into the sibling `<label>` text (e.g.
   `'CFG: ' + cinst.api.cfg()` at `reimage.js:362`, `'Denoising: ' + config.denoisingStrength` at
   `SdConfigPanel.js:170`). Min/max/step are hardcoded per call site, not schema-derived; three of the
   four variants (`reimage.js`, `reimageApparel.js`, `pictureBook.js`) don't even share code with each
   other, let alone with `SdConfigPanel.js` or `formFieldRenderers.range`. Updates live via `oninput`.
3. `components/pdfViewer.js:78-88` — zoom-percentage slider, label rendered **after** the input
   (rather than before, as in pattern 2) and — a distinct behavioral divergence, not just markup —
   updates only on `onchange` (release), not `oninput` (drag), unlike every other slider catalogued
   here.
4. `cardGame/designer/designerCanvas.js:734`, `cardGame/designer/exportDialog.js:168` — one-off
   inline range inputs local to the card-game designer, styled/labeled differently again.
5. `magic8/components/SessionConfigEditor.js` — its own internal `_rangeField(label, section, field,
   min, max, step, fmt, isFloat)` helper (line ~767) reused consistently *within* that one component,
   plus two more inline one-offs at lines 388 and 429 that don't even use its own helper — so Magic8
   alone contains two more distinct patterns. (Magic8/cardGame are separate mini-apps that don't use
   the `am7model`/`formDef` system at all, so they're logged here for completeness per the task's
   "catalogue every implementation" ask, but are lower priority than 1-3 for convergence since they
   don't share the model/decorator infrastructure to converge onto.)

**Fix direction (backlog, not a plan):**
- Finding A: either stop the redundant per-tab-activation fetch when the parent's `getFull()` already
  populated the sub-object (check `am7model.hasIdentity(mo)` *and* whether `mo` already has non-identity
  fields set before firing `am7client.search()`), or at minimum bypass the cache for it (`q.cache(false)`)
  and add `request` (or its join) into `am7client.js` `q.key()` so differently-projected queries against
  the same row can never collide.
- Finding B: hand off to backend-specialist per `troubleshooting.md`'s routing gate (already applied
  here — raw API reproducibly wrong for `health`/`save`, independent of the Ux752 client).
- Finding C: converge on `formFieldRenderers.range` (pattern 1) as the one canonical implementation —
  it's the only one that's schema-driven and decorator-integrated — and port `reimage.js` /
  `reimageApparel.js` / `pictureBook.js` / `SdConfigPanel.js`'s bespoke sliders onto it (they're all
  editing plain config objects, not `am7model` instances, so this likely needs `formFieldRenderers`
  (or a small extraction of just its slider markup) to accept a plain `{value, onInput}` contract
  rather than only an `inst`-backed `rendererCtx`). Leave `pdfViewer.js`'s `onchange`-vs-`oninput`
  choice as a deliberate exception if drag-time re-render is genuinely expensive there — otherwise
  converge it too. Magic8/cardGame: lower priority, address only if/when those subsystems get folded
  into the shared component set.

**Findings A and C: FIXED ✅ (2026-07-13).** Finding B remains a backend item (unaddressed here, per its
own routing).
- **Finding A:** `core/model.js` — added `am7model.hasPopulatedData(entity)` (true when at least one
  non-identity/virtual/ephemeral field carries a non-default value). `views/object.js` `modelForm()`
  now skips the redundant `am7client.search()` when the parent's own load already populated the
  sub-object; when it does still need to fire, it now calls `q.cache(false)`. `core/am7client.js`
  `q.key()` now includes the `request` field-projection string (it was computed as `r` but never joined
  into the returned key) so differently-projected queries against the same row can no longer collide.
  Verified via `src/test/subFormFetch.test.js` (Vitest, 8 tests): reverted to pre-fix `am7client.js`/
  `model.js` and confirmed 7/8 failed, then confirmed all pass post-fix.
- **Finding C:** `components/formFieldRenderers.js` — extracted the canonical slider+spinner markup into
  `renderRangeSliderSpinner`, exposed as `formFieldRenderers.renderRange({value,onInput,min,max,step,
  label,disabled,fieldClass,name})` for plain-config callers; `renderers.range` (the existing
  `inst`-backed usage) now delegates to it with no behavior change. Ported onto it: `reimage.js` (5
  sliders), `reimageApparel.js` (4), `pictureBook.js` (4), and `SdConfigPanel.js`'s own `rangeInput()`
  helper (1 definition, 5 call sites). `pdfViewer.js`'s `onchange`-vs-`oninput` left as the deliberate
  exception per the fix direction above (not further investigated); `magic8`/`cardGame` left alone.
  Verified via `src/test/rangeSliderConverge.test.js` (Vitest, 6 tests, real vnode/handler inspection)
  and `e2e/rangeSliderConverge.spec.js` (2 live Playwright tests — charPerson and apparel Reimage
  dialogs — dragging updates value+spinner live, min/max enforced by the real range input).

**Edit + reload verification added (2026-10-07):** the one check the entry still lacked — that the value
a slider SHOWS after a full reload is the value the backend STORED — is `e2e/rangeSliderPersist.spec.js`
(live, `ensureSharedTestUser()`): creates an `olio.charPerson` with `statistics.physicalStrength=7`,
opens Statistics in `/view/olio.charPerson/<id>`, asserts slider+spinner show 7, sets 13 via the real
range input, saves, reads `olio.statistics` back over REST with `cache:false` (= 13), hard-reloads and
asserts slider+spinner show 13. Result: `1 passed`. Re-audit of `type:"range"` in `src/` (2026-10-07):
all `am7model`/SD-config sliders go through `formFieldRenderers.renderRange`/`renderers.range`; the
remaining inline ranges are the deliberate exceptions already listed (`pdfViewer.js` onchange,
`magic8/SessionConfigEditor.js`, `cardGame/designer/*`) plus **two newer compact toolbar sliders not
in the original catalogue** — ChapBook page "Bg opacity" at `features/chapBook.js:3466` (per-scene)
and `:3739` (book style), 0-100 step 5 with a `%` readout. Left as-is (toolbar-width controls in a
lane another agent was active in); they are plain-value sliders with no model/decorator involvement, so
they cannot exhibit the KI-16 display-vs-storage drift, but they are not on the canonical widget.
Finding B (server `health`/`save` absent) is still a backend item.

## Ux752 — Role & Group membership

### KI-1. `auth.group` needs a member picker + list for PERSON / ACCOUNT / USER — FIXED 2026-10-07 (2026-06-24, Stephen)

**Fix (2026-10-07, client only, mirrors the KI-2/KI-3 role pattern):** the group object view now has a
"Members" tab (`forms.groupmembers`, added to `forms.group.forms` in `core/formDef.js`) with one member
table per participant type — **Users / Accounts / Persons** — each backed by a new virtual list field on
`auth.group` (`userMembers` / `accountMembers` / `personMembers`, `baseModel` = `system.user` /
`identity.account` / `identity.person`, `function:'objectMembers'`). Chosen over a type-selector because a
group holds all three at once (⚠ judgment call, noted in the report). `components/membership.js
objectMembers()` resolves the participant model from the field's `baseModel` when the field has no
`typeAttribute`/`foreignType` (role fields keep the enum path). Add/remove go through the existing
generic member-list editor (`views/object.js renderMemberListField` → `am7client.member()` with a null
participation field, as KI-3 established). Verified by `src/test/groupMembers.test.js` (Vitest, 6) and
live by `e2e/groupMembers.spec.js` as the shared user: Members tab → three tables → add a person via the
picker → it lists ("1 item") and `GET /rest/authorization/auth.group/{id}/identity.person/0/100` returns
it → Delete → "0 items" and the server no longer lists it. Result: `1 passed`.

Original entry: the group object view does not provide a member picker + list for its participant types (`identity.person`, `identity.account`, `system.user`). `auth.role` has a single `members` field driven by the role's `type` enum (`foreignType: "type"`, resolved `USER`→`system.user`, etc.); `auth.group` has no equivalent single discriminator — a group can hold members of all three types simultaneously — so the same single-field pattern does not map cleanly.

**Broader refactor needed (OUT OF SCOPE for the current ISO work):** the `auth.group` "type" handling needs to be reworked so the UI can present per-type member lists/pickers (e.g. three lists, or a type-selector that drives the picker/participant model). This touches the `$flex` + `foreignType` resolution in `membership.js`/`tableListEditor.js`, the group form definition in `formDef.js`, and likely the participation/type model for groups. Until that refactor lands, group membership management from the object view is not available.

**Interim:** group membership can still be managed via the REST `authorization` member endpoint
(`GET /rest/authorization/auth.group/{groupObjectId}/member/null/{actorType}/{actorId}/{enable}`) and the DnD/list flows where present.

---

## Ux752 — Role membership bugs (ISO UAT, 2026-06-24)

Reported by Stephen during ISO 42001 UAT; these regressed (role membership "used to work"). Status as of 2026-06-24:

### KI-2. Add-member picker for role/group: crash + invalid-type + container 404 (FIXED ✅, e2e verified)
Adding a member to a role drove three failures (root: the participant **type** — the role/group `type` enum `USER`/`ACCOUNT`/`PERSON` — was reaching the picker/list/server as a raw enum or `$flex` instead of a model name `system.user`/`identity.account`/`identity.person`):
1. `TypeError: ...reading 'inherits'` (`am7model.inherits(null)`) — null model in the list toolbar/pagination.
2. `list: missing model for type user` — the lowercased enum reached `initParams`.
3. `GET /rest/model/system.user/{id}` **404** — the picker tried to load a *container* for `system.user` (org-scoped, has no group container), and the embedded list leaked the host route's objectId as its container.

**Fixes (all client-side, using model functions — no hardcoded type strings):**
- `core/model.js`: `am7model.inherits` + `isGroup` guard a null/unknown model (`if (!o) return false;`).
- `components/picker.js` `open()`: **single chokepoint** — normalize `opts.type` via `am7view.typeToModel(...)` (USER→system.user, ACCOUNT→identity.account, PERSON→identity.person), and only resolve/require a **container** when the model is a directory/parent (`hasField('groupId') || isGroup() || isParent()`); org-scoped types (system.user) open without a container.
- `views/object.js` `doFieldPicker`: map the resolved participant enum → model before `preparePicker`.
- `components/tableListEditor.js` `resolveTableType`: resolve `$flex` via `typeToModel(entity[foreignType])` (was only handling `$self`).
- `components/membership.js` `addMember`: convert the `$flex`/`foreignType` enum → model; bail (warn) rather than open a picker with a non-model type.
- `components/pagination.js` `getSearchQuery`: skip the query (return empty) if `getModel(resultType)` is null — never send an unknown type to the server (prevents the `ModelSchema.getFields()` NPE).
- `views/list.js` `initParams`: in picker/embedded mode the list container comes only from explicit attrs/nav — never the underlying route's objectId.

**Verified:** `e2e/roleMembers.spec.js` (chromium) passes with **zero console errors** — role view → Members tab → add → participant picker opens with no crash/invalid-type/404.

### KI-3. Role/group members LIST not populating (FIXED ✅, e2e verified)
**Root cause:** the members field is virtual/ephemeral (`foreign` is undefined). Both renderers — `object.js renderMemberListField` and `tableListEditor getValues` — gated the function-driven load (`objectMembers`) on `field.foreign`, so for the members field the load **never fired**: no `am7client.members` call, no error, empty list (and the participation add error KI-3a below compounded it). Also the `.member` add/remove sent `field:"members"` (a virtual field with no server schema) → `Null field schema for auth.role.members`, so adds didn't persist.
**Fixes (client):**
- `object.js renderMemberListField` + `tableListEditor.getValues`: fire the `field.function` load whenever a function is defined (not only for `foreign`).
- `object.js` member-list add/delete, and `membership.js` (`pickMember`/`deleteMember`/`pickEntity`/`deleteEntity`): resolve the participation `field` arg via the **model** field, passing the field name **only** when it defines `participantModel` (else `null` → default participation). Virtual fields like `auth.role.members` → `null`.
**Verified:** `e2e/roleMembersLoad.spec.js` — role view → Members tab → `objectMembers` fires `GET /authorization/auth.role/{id}/system.user/0/100` → member displays (count 1). Add/remove persist (member shows after refresh). Temporary debug logging (`am7client.member`/`members`/`countMembers`, `membership.objectMembers`, `object.modelField`) was added during diagnosis and has been **removed**.

#### (historical) KI-3 original notes — members added OK but didn't display
Observed during UAT after KI-2: a member can be **added** via the picker, and existing members are **filtered out of the picker** (so the membership data is known somewhere), but the members **table** shows "0 items" for any role. Stephen's hypothesis: a **Ux cache issue** — membership is cached and a stale (empty) result is served.
- `am7client.listMembers` caches by key (`LIST-<type>-<id>-<actorType>-<start>-<count>`); if an empty result was cached (e.g. members loaded before the type resolved, or before a member was added) it is reused and the add never invalidates it.
- The members table (`tableListEditor.resolveTableValue`) reads `foreignData[name]` first; `objectMembers` populates it via `am7client.members(...)`. If that returns the (stale-empty) cached list, the table is empty even though the membership exists.
**Diagnose with the new accessor (KI-5):** in the role view, run `__am7page.objectContext()` and inspect `.foreignData` / `.entity.members` — if it holds the members, it's a render/binding bug; if empty, it's the load/cache path. Likely fix: clear the members cache on add/remove (`membership.pickMember`/`deleteMember` → `am7client.clearCache(...)` for the role) and/or bypass cache for the members load.

### KI-4. "View system roles" gating — verify RoleReader — VERIFIED CORRECT 2026-10-07 (e2e)
**Verified (2026-10-07):** `e2e/roleReaderGate.spec.js` builds the RoleReaders-only state the KI-7 note
said was blocked: a persistent non-admin user `e2etest_rolereader` (`ensureSharedTestUser(request,
{name})`) is added to `RoleReaders` by the admin provisioning helper, `GET /rest/cache/clearAll` is
called, and the UI then runs as that user: `am7dbg.roles()` reports `roleReader:true, accountAdmin:false,
admin:false`; `/list/auth.role` shows the `admin_panel_settings` toggle; clicking it lists the system
roles (`AccountAdministrators`, `AccountUsers` visible); `/list/auth.permission` shows no toggle for a
non-PermissionReader. The negative case runs as a second spec-private non-admin user `e2etest_plainuser`
(AccountUsers only, `roleReader:false`) and asserts the toggle is absent. No code change was needed — the
gate in `views/list.js getAdminButtons` is correct. Result: `2 passed (8.5s)`.

**Correction, same day (the first write-up of this entry was wrong about the cache):** the KI-7 "profile
doesn't reflect a just-added membership" behaviour is NOT the participation/search cache and
`/rest/cache/clearAll` does NOT fix it. The negative case first ran as the shared e2e user and failed with
`roleReader:true` after a `removeUserFromRole` that the server audited as a real change
(`AUDIT PERMIT ... MODIFY auth.role RoleReaders`); the DB (`a7_auth_role_system_participation_0_1`) showed
no RoleReaders row for the user, and the server log showed no `ApplicationUtil - Application profile for
... e2etest_shared` line for any of the requests. Cause: Service7 `PrincipalService.profiles`
(`PrincipalService.java:59`) is a static per-URN `Map` of the whole application profile; it is filled on
the first `GET /rest/principal/application` after a Tomcat start and read from thereafter.
`PrincipalService.clearCache()` (`:61`) exists but has **no callers** — `CacheService.clearCaches()` does
not call it, nor does the `/rest/authorization/.../member/...` endpoint. So any role grant or removal made
after a user's first profile fetch is invisible to the UI (`userRoles`, hence every `page.context().roles`
gate) until Tomcat restarts. Other lanes' scripts (`e2e/_core_ws_tmp.mjs`) grant the shared user
`RoleReaders`/`AccountUsersReaders`, which is how the stale `true` was pinned. Backend (Service7) — **fixed
same day as KI-77** (`clearCaches()` now drops the profile map; the member route and access-request
auto-provision evict the affected user). The spec uses a user nobody else touches so its precondition is
real; it still asserts the live `am7dbg.roles()` rather than assuming it.

Reported as gated on Admin; should be `RoleReaders`. `views/list.js` `getAdminButtons` (added 2026-05-11) already allows the system-list toggle for `rs.roleReader` on `auth.role` (and `permissionReader` on `auth.permission`). The ISO context roles were also added to `setContextRoles`. If viewing is still blocked for a RoleReader-only user, the gate is elsewhere (navigation/menu) — needs a RoleReader-only user in the harness to confirm.

---

## Ux752 — List view bugs (ISO UAT, 2026-06-25)

### KI-7. Tabular sort — embedded/picker FIXED ✅; system-role slice FIXED ✅ (2026-07-13)
Two distinct causes:
- **Embedded/popup picker lists (FIXED):** the list's `update()` early-returned in embedded/picker mode (`views/list.js`), so a sort click never re-queried. Added `pagination.sortPending()` and let `update()` proceed when a sort change is pending → the popup picker now re-sorts.
- **System roles (FIXED):** `pagination.js`'s `updatePage()` `pages.listSystem` branch served `page.application["system"+fType].slice(start, start+count)` without ever applying `pages.sort`/`pages.order`. Added `sortClientList()` helper (`pagination.js:47-69,232`); the branch now sorts before slicing. Verified via `src/test/systemRoleSort.test.js` (Vitest): reverted to pre-fix code and confirmed 3/3 tests failed, then confirmed all pass post-fix. Separately discovered (not fixed, backend, out of scope here): `ApplicationUtil.getApplicationProfile` (Objects7) doesn't reflect a just-added `RoleReaders` membership in `userRoles`, blocking a non-admin e2e path to the admin-panel toggle for this list.

### KI-8. List overflow/scroll not showing when the browser console is open — INVESTIGATED, ALREADY FIXED (2026-07-13)
Reproduction attempted at viewport heights 150–400px in both table and grid modes — `.list-results > div.flex-1` (`views/list.js:1004`) already scrolls correctly (verified via `scrollHeight>clientHeight`, programmatic `scrollTop`, and a real mouse-wheel event). `git log -S` shows commit `bd5806af` ("Patch", 2026-06-26, the day after this was filed) already added the missing `overflow-auto`; the production Tailwind build also contains `.min-h-0`/`.overflow-auto`. No code change made — nothing left to fix. Added `e2e/listOverflowScroll.spec.js` as a regression guard.

### KI-9. List view empty after switching back from group/parent navigation — FIXED ✅ (2026-07-13)
Root cause: `pagination.js`'s `stopPaginating()` (called from `views/list.js`'s `onremove`, which fires because toggling container mode off does a real route navigation/unmount) reset `pages` but never reset the `requesting` flag. An in-flight container-lookup fetch resolving after the reset hit its stale-discard branch without clearing `requesting`, permanently stranding it `true` — every subsequent `pagination.update()` no-oped forever at its `if (requesting) return;` guard. The icon-view toggle path never hit this because it re-queries synchronously without an intervening route change/unmount. Fixed: `stopPaginating()` now also resets `requesting = false` (`pagination.js:284-296`). Verified via `e2e/listContainerToggle.spec.js` (live Playwright, `ensureSharedTestUser()`): fails pre-fix (0 rows), passes post-fix (5 rows, no manual refresh).

## Picture Book (2026-07-06, Stephen)

### PictureBook fix plan — priority order (2026-07-22)

Backend (Tomcat/Postgres/Swarm/LLM) is live and was actually exercised against, not just read — see
each entry below for what's code-confirmed vs. live-confirmed vs. corrected after testing. Recommended
implementation order — awaiting Stephen's go-signal before any of this is implemented:

1. **KI-32b** (PathProvider log spam) — one-line severity downgrade. **Live-confirmed 2026-07-22**:
   the exact cascade (ids 1094-1164) fired on a plain live query during this session, unprompted.
2. **KI-32a** (`PictureBookUtil.reset()` non-recursive delete) — new recursive-delete helper, PBAC-safe.
   Root cause and no-cascade-in-`PathProvider` finding both code-confirmed; the log cascade above
   corroborates the orphan is real and current in the live DB.
3. **KI-31** (error/empty LLM content reaching the SD prompt) — one shared guard in
   `resolveScenePrompt`/`resolveLandscapePrompt`/`callLlmInternal`. Code-confirmed, not yet live-tested.
4. **KI-33** (new, found live) — `groupPath`-filtered searches throw `PSQLException: column
   oocn1.grouppath does not exist`. **FIXED ✅ (2026-07-23)** — the "self-join" hypothesis was wrong;
   `oocn1` is the primary table's own alias. Root cause: `groupPath` is a `virtual` field (computed by
   `PathProvider`, no backing DB column), and `StatementUtil` built a WHERE fragment against it like any
   other column. Fixed by resolving such conditions in memory before SQL generation.
5. **KI-29** (apparel reimage SD-config discarded) — parse a real config in `OlioService.reimageApparel`
   instead of passing `null`; reconcile the denoisingStrength scale mismatch. Code-confirmed, not yet
   live-tested (needs a same-owner apparel reimage call).
6. **KI-28** (outfit generation) — **live-tested 2026-07-22, the ownerId-NPE hypothesis did NOT
   reproduce** (200 OK against a fully-populated character). Downgraded from "diagnosed" back to
   "needs a same-owner sparse character to test the real KI-30-adjacent theory" — see the KI-28 entry
   for what was actually tried and why it was inconclusive rather than negative.
7. **KI-10** (cancellation) — port the existing `SummarizeProgress`/`summarizingRefs` pattern from
   `ChatUtil`/`ChatService` onto PictureBook's extraction/image loops.
8. **KI-30** (random-baseline-then-override character creation) — use
   `OlioContextUtil.getOlioContext(user, dataPath)` (confirmed direction, no open design question) +
   `CharacterUtil.randomPerson(ctx, lastName)`, then apply LLM overrides on top.

**KI-27** stays deferred (re-checked, nothing new). Note for whoever implements: `/model/search`
request bodies need `"schema":"io.query"`, not the bare `"query"` some doc examples showed (now fixed
in `model-api.md`/`service7-reference.md`) — cost real time mid-session before the actual app log
(now at `C:\projects\logs\accountManagerService.log`/`-error.log`) revealed the real cause. See
`troubleshooting.md`'s new "Backend PBAC/policy tracing" section for `PolicyUtil.setTrace(true/false)`
when authorization reasoning itself needs inspecting.

### KI-10. Cancel does not actually stop scene extraction or image generation — FIXED ✅ (2026-07-23)
Hitting cancel during scene extraction or image generation does not abort the in-flight backend operation — it keeps running to completion. The picture-book generate/extract endpoints in `AccountManagerService7/.../PictureBookService.java` run synchronously with no cancellation/interrupt token, so a client "cancel" only affects the UI, not the server work (mirrors the ISO 42001 run model, which is also synchronous with no cancel endpoint). Fix direction: introduce a cancellation signal the long-running loops (chunked extraction, per-scene image pipeline) check between stages — e.g. a per-request/per-book cancel flag set via a small endpoint or WebSocket chirp, polled at chunk/stage boundaries — and have the UI cancel button hit it. Client side, ensure the cancel also stops awaiting/rendering the in-flight request. Related: KI (portrait persistence/reuse) work in the same service.

**A ready-made template already exists in the codebase — reuse it, don't invent (2026-07-22):**
`ChatUtil`'s map-reduce summarization already solved exactly this problem via
`olio/llm/SummarizeProgress.java` — a small mutable class with `volatile boolean cancelled` +
`isCancelled()`/`cancel()`, checked at every phase/chunk boundary inside `ChatUtil.java` (lines ~847,
1058, 1076, 1168, 1196, 1236, 1298, 1319), tracked in `ChatService.java:79` via
`Map<String, Map<String, SummarizeProgress>> summarizingRefs` (session → objectId → progress,
`ConcurrentHashMap`), with a real `POST /summarize/cancel` endpoint (`ChatService.java:778-818`) and
cleanup in a `finally` block (`ChatService.java:1164-1170`). `WebSocketService` is wired to PictureBook
**one-way only** today (server→client progress toasts via `PictureBookProgressNotifier`,
`PictureBookService.java:83-91`) — there's no inbound cancel-message handling for PictureBook, and the
only precedent for one (`GameStreamHandler.java:81-85`) is an unimplemented `// TODO` stub, not worth
building on.

**Recommended minimal design:** skip WebSocket; copy the `SummarizeProgress`/`summarizingRefs` pattern
directly. Add a `ConcurrentHashMap<String, AtomicBoolean>` (or a small registry class) in
`PictureBookService` keyed by `workObjectId`/`bookObjectId`, a `POST /{workObjectId}/cancel` endpoint
that sets the flag, and thread it as a parameter into `PictureBookUtil.extractChunkedInternal`
(checkpoint at the chunk loop, `PictureBookUtil.java:940`) and `prepareSceneImagePrompts` (checkpoint
at its loop, `PictureBookUtil.java:2324`) — mirroring how `SummarizeProgress` is threaded through
`ChatUtil`'s map/reduce calls, with the same `finally`-block cleanup on completion. `generateSceneImage`
(`PictureBookUtil.java:1845-2270+`) is a single-scene, single-HTTP-call pipeline, not itself a
multi-scene loop — the "generate all" looping happens client-side, one REST call per scene — so it's a
lower-value checkpoint target than the two loops above.

**Fixed (2026-07-23):** implemented exactly the recommended design above — reused `SummarizeProgress`
itself rather than a near-duplicate flag class. `PictureBookUtil.extractChunkedInternal` and
`prepareSceneImagePrompts` each gained a `SummarizeProgress cancelToken` parameter (nullable,
backward-compatible overloads kept for existing callers), checked once per iteration at the top of
their loops (`extractChunkedInternal`'s chunk loop, `prepareSceneImagePrompts`'s per-scene loop) —
`break` on `cancelToken.isCancelled()`, returning whatever was already extracted/resolved rather than
running to completion. `extractChunkedInternal` also now calls `cancelToken.setTotal(chunks.size())`
and `incrementCurrent()` after each chunk's LLM call (mirroring `ChatUtil.mapSummarize`'s own
progress-tracking use of the same class), so a caller can observe how many chunks actually ran, not
just whether cancellation was requested. `PictureBookService` added a
`private static final Map<String, SummarizeProgress> cancelRegistry` (flat `ConcurrentHashMap`, no
session-scoping needed since each key is the workObjectId/bookObjectId the client already holds),
registers/removes an entry around each of `extractScenesOnly`, `extractChunked`, and
`prepareSceneImagePrompts`'s calls into `PictureBookUtil` (register before, `finally`-remove after —
same lifecycle as `ChatService.summarizingRefs`), and added a new
`POST /{key:[0-9A-Za-z\-]+}/cancel` endpoint that looks up the registry and calls `.cancel()`,
returning `{"cancelled":true|false}` (false, not an error, when nothing is in-flight for that key).
`generateSceneImage`/`regenerateBlurb` were left untouched per the design note above (single-call
pipelines, not multi-item loops).

**Verified:** `TestExtractScenesOnlyCancellationStopsChunkedExtractionEarly`
(`AccountManagerObjects7`, `TestPictureBookFull.java`) — builds a >10,000-char story (forces the
real auto-chunk path, 6 chunks), starts `PictureBookUtil.extractScenesOnly(...)` against the live
Ollama server with a `SummarizeProgress` token, and a background thread that calls `.cancel()` the
moment `cancelToken.getCurrent() >= 1` (i.e., only after a real chunk-extraction LLM call has
actually completed — proves the loop genuinely ran, not a same-request no-op). Asserts
`processedChunks >= 1` (loop ran) and `processedChunks < totalChunks` (loop stopped early). Live run:
processed 2/6 chunks before cancellation took effect, returning the 2 scenes already extracted.
**Confirmed as a genuine regression test, not just a happy-path check:** temporarily disabled just the
loop's `isCancelled()` check (`if (false && cancelToken != null && ...)`, production code only, test
file untouched) and reran — failed exactly as predicted (`processed=6 total=6`, ran to completion
despite the background thread having called `.cancel()`), then restored the check and reran — passes.
Ran via
`mvn -o -pl AccountManagerObjects7 -DskipTests=false -Dtest=TestPictureBookFull#TestExtractScenesOnlyCancellationStopsChunkedExtractionEarly test`
— `Tests run: 1, Failures: 0, Errors: 0` / `BUILD SUCCESS` (both before-fix failure and after-fix
pass observed directly, not assumed).

### KI-30. PictureBook character creation should run the general random-character generator first, then override with LLM-extracted fields — FIXED ✅ (2026-07-23)
Stephen's direction: "Use random character generator for every person first, then override the
settings." Confirmed current behavior doesn't do this: `PictureBookUtil.createCharPerson`
(`AccountManagerObjects7/.../olio/picturebook/PictureBookUtil.java:1195+`) builds the `olio.charPerson`
directly via `Factory.newInstance(MODEL_CHAR_PERSON, ...)` and sets only the specific fields the LLM
extracted (name/firstName/lastName/gender/age/ethnicity/skills, and whatever the async
apparel/statistics enrichment fills in afterward) — it never calls the general population generator,
`CharacterUtil.randomPerson(OlioContext ctx, String preferredLastName)`
(`AccountManagerObjects7/.../olio/CharacterUtil.java:63`), which is what produces a fully-populated
baseline character (statistics, personality/instinct, physical build, etc.) for ordinary Olio
population generation. Building from an empty/mostly-empty record instead of a randomized baseline is
the likely reason characters were observed with sparse data (this session's own live run showed every
generated character marked "no portrait" / "no apparel" / "apparel failed" in the Manage Characters
list) beyond whatever the LLM explicitly extracted.

**Fix direction:** call `CharacterUtil.randomPerson(ctx, ...)` first to get a complete, sensibly-random
baseline person, then apply the LLM-extracted overrides (name, gender, appearance hints, role-derived
detail) on top of that baseline instead of building from scratch. **Open integration question, not
yet resolved:** `randomPerson` takes an `OlioContext`, and it's not yet established whether
`PictureBookUtil`'s character-creation call site has (or should acquire) a full `OlioContext` for this
purpose, or whether a lighter-weight path into the same randomization logic is needed. Whoever picks
this up should check how other non-full-simulation callers of `CharacterUtil`/`OlioContext` handle
this (if any exist) before deciding.

**Integration question resolved (2026-07-22):** `randomPerson` (`CharacterUtil.java:63-159`) only
touches `ctx.getOlioUser()` and `ctx.getWorld()` — it never reads realms/locations/events/population,
just the world's basis-name libraries and its `population/statistics/instincts/behaviors/
personalities/states/stores/profiles` sub-group paths. But there is **no lightweight way to build just
that**: `OlioContext.initialize()` (`OlioContext.java:279-378`) is all-or-nothing — it always loads
full world data and requires at least one `IOlioContextRule.generate()` to return a real
`rootEvent`/region or it throws `OlioException("Failed to find or create a new region")`; no no-op
context rule exists. Every `new OlioContext(cfg)` call in the repo (main and test) does full
`initialize()`. `randomPerson` has exactly one other caller in the whole codebase
(`EvolutionUtil.java:124`, inside live population evolution against an already-initialized realm) —
no precedent for a cheap single-character context.

**Direction confirmed (Stephen, 2026-07-22): use `OlioContextUtil.getOlioContext(user, dataPath)`
directly — it's the existing, already-used API for exactly this, not a workaround.** Same pattern
`GameService`/`OlioService`/`GameStreamHandler` already call; it memoizes per-user in a static map so
`initialize()` is paid once per JVM process/user, not per call. `PictureBookUtil.createCharPerson`
calls this once, gets back the cached `ctx`, calls `randomPerson(ctx, lastName)` for the baseline, then
re-targets/copies the generated `statistics`/`instinct`/`personality`/`state`/`store`/`profile`/`race`/
`alignment` fields onto the book's own `charsGroup`-scoped `charPerson` record before applying the
LLM-extracted overrides on top. No further design question — implement against this API as-is.

**Fixed (2026-07-23):** implemented against the confirmed API exactly as directed above.
`PictureBookUtil.createCharPerson` gained a `dataPath` parameter (the `datagen.path` init-param
value — threaded down from `PictureBookService.extract`/`createFromScenes`, which now read
`context.getInitParameter("datagen.path")` the same way `GameService` already does, and threaded as
a new trailing parameter through `PictureBookUtil.extract`/`createFromScenes` down to
`createCharPerson`). A new `buildRandomBaseline(user, dataPath, lastName, age)` helper calls
`OlioContextUtil.getOlioContext(user, dataPath)` then `CharacterUtil.randomPerson(ctx, lastName)` —
and, since `randomPerson` itself does not roll statistics/personality (confirmed by reading its only
two real call sites, `CharacterUtil.java`'s own population loop and `EvolutionUtil.java`'s birth
path), also calls `StatisticsUtil.rollStatistics`/`rollHeight` and `ProfileUtil.rollPersonality` on
the baseline's sub-records, matching that exact population-generation recipe. `createCharPerson` then:
(1) applies baseline `race`/`alignment` directly onto the in-memory charPerson before `create()`
(plain fields, no separate persist step needed); (2) seeds the existing persisted-instance calls for
`profile`/`statistics`/`store` with the baseline's corresponding sub-record via a new
`copyBaselineFieldValues(source, target)` helper (field-by-field `source.get(n) -> target.set(n, v)`,
excluding identity/path/groupId/name/foreign fields — deliberately NOT `BaseRecord.copyIntoRecord`,
which replaces the target's entire field list rather than merging into it); (3) adds three new
best-effort (not hard-required, unlike profile/statistics/store) persisted-instance blocks for
`instinct`/`personality`/`state`, previously never created at all. LLM-extracted overrides
(name/firstName/lastName/gender/age/ethnicity/trades, and the physical-estimate step's
height/strength/etc.) are applied exactly where they already were, after the baseline seeding —
"baseline first, then override" as directed, not a redesign of the override logic itself.

**Verified:** `TestCreateFromScenesSeedsRandomBaselineOnCharacter` (`AccountManagerObjects7`,
`TestPictureBookFull.java`) — runs `PictureBookUtil.createFromScenes` with a minimal `{name, gender,
role}` client stub (same shape as the pre-existing `TestCreateFromScenesWithClientCharacterStubsCreatesRealCharacters`)
against the live Ollama server and `test.datagen.path`'s real `OlioContext`, then asserts on the
resulting `olio.charPerson`: `race`/`alignment` are populated (never set at all before this fix) and
`instinct`/`personality`/`state` are real persisted records with `id>0` (never created at all before
this fix) — the genuine regression signals for this change. Also asserts `statistics.physicalStrength`/
`agility` are real rolled values (>0, per the fix spec's own suggested check), though note: this
specific assertion turns out to already have passed before this fix too, since
`StatisticsUtil.estimateFromExtractedPhysical` (called later in `createCharPerson`, unrelated to and
unchanged by this fix) unconditionally calls `rollStatistics` regardless of any baseline — recorded
here for honesty rather than overclaiming that one signal as proof of this specific change.
**Confirmed as a genuine regression test for the race/alignment/instinct/personality/state signals** via
the swap-test pattern: temporarily forced `buildRandomBaseline`'s result to `null` (production code
only, test file untouched) and reran — failed exactly as predicted
(`AssertionError: race must be populated from the random baseline (KI-30) ... was never set before
this fix`), then restored the real call and reran — passes. Ran via
`mvn -o -pl AccountManagerObjects7 -DskipTests=false -Dtest=TestPictureBookFull#TestCreateFromScenesSeedsRandomBaselineOnCharacter test`
— `Tests run: 1, Failures: 0, Errors: 0` / `BUILD SUCCESS`. Also reran the three closest pre-existing
PictureBook tests (`TestIsErrorOrEmptyPayloadDetectsErrorShapedAndEmptyLlmContent`,
`TestResetRecursivelyDeletesNestedSceneAndCharacter`,
`TestCreateFromScenesWithClientCharacterStubsCreatesRealCharacters`) together to confirm no regression
from the new `dataPath`/baseline plumbing — `Tests run: 3, Failures: 0, Errors: 0` / `BUILD SUCCESS`.

### KI-31. Scene image generation sends a failed upstream call's error JSON as the SD prompt text — FIXED ✅ (2026-07-23)
Live log evidence:
```
SDUtil - txt2img request: ... prompt=[{"error":"Missing story text and count parameters"}]
SDUtil - txt2img: Swarm returned error: ComfyUI execution error: could not convert string to float: '"Missing story text and count parameters"}'
SDUtil - txt2img error (...) — retrying once with a fresh session
```
Somewhere upstream of the `txt2img` call, whatever step builds the scene/landscape prompt received
(or itself produced) an error response body — `{"error":"Missing story text and count parameters"}`
— and that literal JSON text ended up as the **prompt string** sent to the SD/Swarm backend instead
of being caught and surfaced as a failure. Swarm/ComfyUI then fails trying to parse part of that
string as a number (`could not convert string to float`), and `SDUtil` retries once with a fresh
session (per the WARN log) — masking the real error behind a generic retry rather than surfacing
"prompt generation failed" to the caller.

**Not yet isolated:** the exact string `"Missing story text and count parameters"` does not appear
anywhere in this repo's Java or JS source (grepped both) — it's either a dynamically-assembled
message, or the response body of a call to an endpoint whose validation message wasn't found by a
literal-string search. **Next step for whoever picks this up:** trace which call in the
scene-image/landscape-prompt pipeline (`PictureBookUtil`'s landscape-prompt generation,
`prepareSceneImagePrompts`, or wherever `SDUtil.txt2img`'s `prompt` parameter is assembled) can
receive an error-shaped JSON object as input, and why that isn't caught before being forwarded as
prompt text — likely a missing failure check on an internal call whose response is treated as
"always success" and passed straight through.

**Additional live log evidence (2026-07-22, Stephen) — the bad-prompt shape is not a single fixed
string, it's a whole class of pass-through failures:**
```
Prompt: {"error":"No story text provided"}
Prompt: []
Prompt: {"error":"Please provide the story text and the desired number of scenes to identify."}
```
At least **three distinct error-message wordings** have now been observed landing in the SD prompt
field, not just the one originally logged — meaning whatever validation is upstream produces its
message dynamically (varying by which parameter(s) are missing / which code path validates), and
**every** variant reaches the prompt unchecked, not just one specific phrasing. This rules out
"search for this one literal string" as a viable fix and confirms the bug is structural: **something
in the pipeline never checks for an `error` key (or a non-string/array response) before treating the
whole response body as prompt text.** The bare `[]` case is a second, related failure shape — an
empty **array** (not an error object) also reaches the prompt, consistent with a scene/landscape list
that came back empty being stringified and used as-is instead of being treated as "nothing to
generate, skip or fail" — likely the same missing-guard class as KI-25's `count`-defaults-to-`0` bug
(a call that returns `[]` cleanly with HTTP 200, not an exception, so nothing downstream that only
checks for exceptions/non-200 status would ever catch it). **Refined next step:** don't grep for a
literal message string — instead find every call in the scene/landscape-prompt assembly path whose
result is used as (or concatenated into) prompt text, and add one shared guard there that rejects any
result that is empty, an array, or contains an `error` field, before it ever reaches `SDUtil.txt2img`.

**Root cause confirmed by code read (2026-07-22):** `PictureBookUtil.callLlmInternal`
(`PictureBookUtil.java:829-914`) returns the LLM's raw message content verbatim (line 908:
`return stripThink(resp.getMessage().getContent());`) with **no shape/error validation**. Its two
prompt-building callers only guard against `null`/blank: `resolveScenePrompt`
(`PictureBookUtil.java:503-527`, check at line 515) and `resolveLandscapePrompt`
(`PictureBookUtil.java:677-694`, check at line 688). This is not a missed HTTP-status check —
`Chat.chatInternal` (`Chat.java:3869-4143`) already correctly detects real HTTP-level failures and
returns `null` (`Chat.java:4003-4014`) — the gap is that a **200-OK response whose message content
happens to be error-shaped JSON or an empty array** (a misbehaving/hallucinating model, or a gateway
that echoes JSON errors with status 200) passes the null/blank guard, gets cached via
`updateSceneTextField(...)`, and is later forwarded unmodified into `SWUtil.newSceneTxt2Img(...)`
(`PictureBookUtil.java:2165`, `:2249`) → `SDUtil.txt2img`.

**Fix:** add one shared "looks like an error/empty payload" check — reject content that, after
trimming, starts with `{`/`[` and either parses as JSON containing an `error` key or parses as an
empty array — in `resolveScenePrompt`/`resolveLandscapePrompt` (or centralize it in
`callLlmInternal` itself, right after line 908) so such content is treated the same as `null`/blank:
falling through to the existing fallback path instead of being cached and forwarded to `txt2img`.

**Fixed (2026-07-23):** added `PictureBookUtil.isErrorOrEmptyPayload(String)` — a small, directly
unit-testable static helper (kept LOCAL to the two prompt-resolvers, not centralized in
`callLlmInternal`, since that method has other callers — extract-chunk/extract-scenes/
extract-character/scene-blurb — whose responses are legitimately JSON objects/arrays already
parsed defensively by `parseLlmJsonArray`/`parseLlmJsonObject`; rejecting any `{`/`[`-shaped
content at that shared choke point would risk misclassifying a valid extraction result). Detects
null/blank, an empty JSON array (`[]`), or a JSON object containing an `error` key; `content.trim()`
is checked for a leading `{`/`[` before attempting to parse, so ordinary prose prompt text is never
touched. `resolveScenePrompt` (`PictureBookUtil.java` ~515) and `resolveLandscapePrompt` (~688) now
call it in place of the old `== null || isBlank()` check, so error-shaped/empty content falls
through to the existing fallback (raw concatenation / setting text) instead of being cached via
`updateSceneTextField(...)` and forwarded to `SWUtil.newSceneTxt2Img(...)` → `SDUtil.txt2img`.

**Verified:** `TestIsErrorOrEmptyPayloadDetectsErrorShapedAndEmptyLlmContent`
(`AccountManagerObjects7`, `TestPictureBookFull.java`) — a direct unit test (no live LLM call
needed; this validates a parsing/guard function against crafted input strings, not the LLM
round-trip itself) asserting all three of KI-31's actual observed log-evidence error strings plus a
bare `[]` are detected, that the pre-existing null/blank behavior is preserved, and that real prose
prompt text and legitimately-shaped JSON (no `error` key, non-empty array) are NOT flagged. Ran via
`mvn -o -pl AccountManagerObjects7 -DskipTests=false -Dtest=TestPictureBookFull#TestIsErrorOrEmptyPayloadDetectsErrorShapedAndEmptyLlmContent test`
— `Tests run: 1, Failures: 0, Errors: 0` / `BUILD SUCCESS`.

**Follow-up — root cause of "prompts are still completely broken" found and fixed (2026-07-23,
Stephen reported the fix above wasn't actually working):** live evidence in the running Tomcat
instance's own log (`C:\projects\logs\accountManagerService.log`) showed the SD prompt was, for
different scenes: `"A detailed environment"`, `"Natural lighting consistent with the background.
High quality photograph."` (both `SWUtil.styleClause()`'s bare fallback tail — meaning setting/
action/mood/charNarrations were ALSO empty), and — the actual smoking gun —
`"I'm happy to help identify the most visually compelling scenes, but I need the actual story text
and the number of scenes you'd like selected. Could you please provide those details?"`. That
sentence is prose, not JSON/empty-shaped, so KI-31's `isErrorOrEmptyPayload` guard above (which only
inspects `{`/`[`-leading content) never caught it — it was reaching `SDUtil.txt2img` verbatim, and
because `resolveScenePrompt`'s cache check (`getSceneTextField(scene, "scenePrompt")`) never
validated cached content quality, once poisoned a scene served the identical garbage on every
subsequent regenerate attempt — exactly matching "regenerating doesn't help."

**Actual root cause (confirmed by tracing the prompt CONSTRUCTION, not guessing from the response):**
`SceneGenerationParams.promptTemplateOverride` (`PictureBookUtil.java:146`) is a **single field
applied to three semantically different LLM operations** — `pictureBook.scene-image-prompt`
(`resolveScenePrompt`), `pictureBook.landscape-prompt` (`resolveLandscapePrompt`), and
`pictureBook.extract-scenes` (`extractScenesOnly`) all read the *same* `promptTemplateOverride`
value (`PictureBookService.java` reads it from the client's `"promptTemplate"` JSON field on
`/extract-scenes-only`, `/prepare-scene-image-prompts`, and `/generate-image` alike). Client-side,
`AccountManagerUx752/src/workflows/pictureBook.js`'s **"single" prompt-template mode** (line ~44,
"applies to all (object ref)") sends one user-selected template as the override for every one of
those calls. `pictureBook.extract-scenes`'s real template (`promptTemplate.pictureBook.extract-
scenes.json`) needs `{text}`/`{count}` vars; `resolveScenePrompt`/`resolveLandscapePrompt` only ever
supply `setting`/`action`/`mood`/`charNarrations` — so if a user (or a prior test/experiment) has a
custom template selected in "single" mode, applying the extraction template to an image-prompt call
leaves `{text}`/`{count}` **literally unsubstituted** in the outgoing message. The LLM, sensibly,
responds by asking for the missing story text and scene count — the exact live-observed sentence.

**Fixed (2026-07-23) — three changes, all in `PictureBookUtil.java`:**
1. **Construction-time guard (the real fix):** `callLlmInternal` now checks the fully-substituted
   `userTpl` for any leftover `\{[a-zA-Z][a-zA-Z0-9_]*\}`-shaped token (`UNSUBSTITUTED_PLACEHOLDER`,
   a new class-level `Pattern`) immediately after applying `vars`, and refuses to call the LLM at all
   — logging the exact mismatched promptName and the vars that were supplied — returning `null`
   (triggering each caller's existing fallback) instead of sending a malformed prompt over the
   network. This is a general defense: it catches ANY future template/vars mismatch for this call
   path, not just the specific extract-scenes-vs-image-prompt collision found here.
2. **Response-shape defense in depth:** `isErrorOrEmptyPayload` extended with a `CONVERSATIONAL_
   REFUSAL` pattern (phrases like "I'm happy to help", "I need the actual", "could you please
   provide") and a same-shaped unsubstituted-placeholder check on the LLM's raw response text, so an
   already-malformed response that somehow reaches this guard (e.g. a differently-phrased refusal)
   is still caught before caching.
3. **Cache self-heal:** `resolveScenePrompt`/`resolveLandscapePrompt`'s cache-read (`getSceneTextField`)
   now also runs the cached value through `isErrorOrEmptyPayload` before trusting it — a scene
   poisoned by this bug *before* the fix landed regenerates the next time it's touched instead of
   serving the same broken text forever.

**Client-side fix (2026-07-23, Stephen requested it too):** `AccountManagerUx752/src/workflows/
pictureBook.js`'s `getPromptTemplate(key)` — the single chokepoint deciding which override (if any)
is sent for a given prompt "slot" — previously returned the user's one "single mode" template for
*every* slot unconditionally. It now checks a new `IMAGE_PROMPT_SLOTS = ['landscapePrompt',
'sceneImagePrompt']` list first: for those slots, "single" mode returns `null` (server default)
instead of the extraction-shaped template, since that template's vars were never validated against
what an image-prompt call actually needs — applying it can only leave placeholders unfilled, never
do anything useful. Per-prompt mode is untouched (it already scoped correctly per slot). Added a
short UI caption under the "single" mode picker (`pictureBook.js`'s Step 1 prompt-template config)
explaining the scope, so the new no-op isn't silent to the user — "Applies to scene/chunk/character
extraction and blurb prompts only — landscape and scene-image prompts need different template vars
and always use their own defaults; switch to 'Select per prompt' to customize those." Exported
`getPromptTemplate` + a new `__setPromptStateForTest` seam (test-only) since the wizard's mode/
template state is module-private, mutated only via UI interaction otherwise.

**Second root cause found and fixed (2026-07-23, Stephen tested live on his real `/Public`-org
catatone book after the fixes above and found it still broken):** the first fix closed the
"cross-purpose template" failure mode, but a second, structurally different failure mode produced
the same "generic, story-disconnected prompt" symptom — Stephen's exact report: `"masterpiece, best
quality, expansive alpine meadow dotted with wildflowers and a crystal-clear river winding through
rugged, snow-capped mountains in the distance, ..."` for a scene that should have been a rain-soaked
dystopian city street. Traced via the live server's own request/response log (`C:\projects\logs\
accountManagerService.log`), not guesswork: the actual wire request sent to the LLM read literally
`"Create a Stable Diffusion landscape/environment prompt for this scene:\nSETTING: \nMOOD: \nTIME:
\nSTYLE: photograph\n\n..."` — **`setting` and `mood` were both blank.** `resolveLandscapePrompt`/
`resolveScenePrompt` called the LLM anyway; given nothing real to describe, the model didn't
error or refuse — it fabricated a plausible, well-formed, but entirely unrelated landscape. That
response is coherent prose, not JSON-shaped, not a conversational refusal, not an unsubstituted
placeholder, so neither guard from the first fix ever catches it — it got cached and served forever.
**Proof this was a stale cache, not a fresh hallucination each time:** the exact same alpine-meadow
text, byte-for-byte, appeared again in the log at 19:43:08 — *after* the `NEG_PROMPT` fix had already
landed and was visibly active (the negative-prompt text in that later log line is the new
`NarrativeUtil.getDefaultNegativePrompt()` text, not the old one) — proving the landscape prompt
itself wasn't being regenerated at all, just re-served from cache.

**Fixed:** `resolveLandscapePrompt` and `resolveScenePrompt` now check whether there is any real
input at all (`setting`/`mood` for landscape; `setting`/`action`/`mood`/character narrations for
scene-image) *before* calling the LLM. If everything is blank, the LLM is never called — the method
goes straight to the same deterministic fallback an LLM failure would already produce (`"A detailed
environment"` for landscape; `SWUtil.styleClause(style)` for scene-image). Garbage/absent input can
no longer become a confident-looking wrong answer. **Existing poisoned caches self-heal too** (not
just future ones): the cache-read check now also verifies that if `setting`/`mood` are *still* blank
right now, the cached value must be exactly the one thing this code could ever legitimately produce
for blank input (`"A detailed environment"`, or `styleClause(style)`'s output) — anything else is
conclusively a pre-fix hallucination (not a fuzzy content-similarity guess: with the guard in place,
blank input can never again produce anything else), and gets discarded and regenerated. Stephen's
`/Public` book's already-poisoned scenes will self-heal automatically the next time `prepareSceneImagePrompts`
runs for them — no manual DB cleanup needed.

**Verified, live:** two new tests in `TestPictureBookFull.java`. `TestBlankSettingSkipsLlmCallEntirely`
— a fully-blank scene resolves in 111ms (vs. this session's real LLM calls, which took 3-90+ seconds)
and returns exactly the deterministic fallback for both prompts. `TestPoisonedHallucinatedLandscapePromptSelfHeals`
— pre-seeds a scene with the exact live-observed hallucinated text as its cached `landscapePrompt`,
confirms it's discarded and replaced with `"A detailed environment"`. Confirmed as genuine regression
protection: temporarily disabled the blank-input guard, reran — `TestBlankSettingSkipsLlmCallEntirely`
failed exactly as predicted (7889ms elapsed, i.e. a real LLM round-trip happened), restored, reran —
both pass, `BUILD SUCCESS`. Full KI-31 test set (5 tests together) — `Tests run: 5, Failures: 0,
Errors: 0` / `BUILD SUCCESS`. `mvn -o -pl AccountManagerObjects7 install -DskipTests` + `mvn -o -pl
AccountManagerService7 clean compile` — both `BUILD SUCCESS`.

**Not fixed here, flagged for whoever picks it up (a smaller, pre-existing, separate issue — not
what was reported):** `sceneImagePrompt` has no template slot of its own even in "per-prompt" mode
today — the client only ever sends one override (via the `landscapePrompt` slot) into
`prepareSceneImagePrompts`, and `PictureBookUtil.java` applies that same value to *both*
`resolveLandscapePrompt` and `resolveScenePrompt` server-side. A per-prompt-mode user who
deliberately customizes `landscapePrompt` with a template that doesn't reference `{action}`/
`{charNarrations}` (since it was written for landscape purposes) won't crash — the construction-time
guard only fires on *literal* leftover placeholders, and a template that never mentions those vars
has none to leave unfilled — but the resulting scene-image prompt silently loses character/action
detail it would otherwise have had. Giving `sceneImagePrompt` its own client slot and a matching
second server-side override param on `prepareSceneImagePrompts`/`generateSceneImage` would close
this properly; out of scope for the reported "prompts completely broken" bug, which is fully fixed.

**Verified, live, against the real Ollama LLM (no mocking) — three tests in `TestPictureBookFull.java`:**
- `TestIsErrorOrEmptyPayloadDetectsErrorShapedAndEmptyLlmContent` (extended) — direct unit test of
  the new placeholder/conversational-refusal detection against the exact live-observed sentence
  (both the long and short variants actually logged) plus a raw `{text}`-unsubstituted string;
  confirms real prose mentioning "story"/"scene" isn't false-positived.
- `TestMismatchedPromptTemplateOverrideDoesNotPoisonScenePrompt` (new, live) — reproduces the exact
  bug: calls `prepareSceneImagePrompts` with `promptTemplateOverride="pictureBook.extract-scenes"`
  on a normal scene. Live log confirms the guard fired for BOTH the landscape and scene-image calls
  (`"Refusing to call LLM for prompt 'pictureBook.extract-scenes' — template has unsubstituted
  placeholder(s) (first: '{count}')..."`) with zero network calls made, and both cached values are
  the real, sane fallback text built from the scene's actual setting/action/mood — not garbage.
- `TestPoisonedCachedScenePromptSelfHeals` (new, live) — pre-seeds a scene's cached `scenePrompt`
  with the literal historical poisoned text, calls `prepareSceneImagePrompts` normally (no override),
  and confirms the LLM is actually re-invoked (real Ollama round-trip logged) and the poisoned text
  is replaced with a real generated SD prompt, not served again.
- All three confirmed as genuine regression guards, not happy-path checks: temporarily disabled all
  three guard sites simultaneously (`if (false && ...)`), reran — the deterministic unit test failed
  exactly as predicted (`AssertionError: A conversational request for missing story text/scene count
  must be detected`); the live end-to-end test happened to pass on that run because the model's
  stochastic output that particular time was short/blank (caught by the pre-existing, pre-KI-31
  null/blank check instead) — noted honestly rather than treated as proof, since LLM output isn't
  deterministic run-to-run; the unit test result is the reliable regression signal. Restored all
  three guards, reran everything together — `Tests run: 3, Failures: 0, Errors: 0` / `BUILD SUCCESS`.
  Full `mvn -o -pl AccountManagerObjects7 install -DskipTests` + `mvn -o -pl AccountManagerService7
  clean compile` — both `BUILD SUCCESS`.
- **Client-side**: new `AccountManagerUx752/src/test/pictureBookPromptTemplateScope.test.js` (4
  tests) drives the real, exported `getPromptTemplate` function directly — confirms "single" mode
  still applies to extraction-shaped slots, confirms it returns `null` (not the mismatched template)
  for `landscapePrompt`/`sceneImagePrompt`, confirms "per-prompt" mode is unaffected, and confirms no
  crash when no template is selected yet. Confirmed as a genuine regression guard: temporarily
  disabled the `IMAGE_PROMPT_SLOTS` check, reran — failed exactly as predicted (`expected
  'pictureBook.extract-scenes' to be null`, i.e. reproducing the live bug verbatim), restored,
  reran — 4/4 pass. Full suite: `npx vitest run` — 327/327 individual tests pass (same pre-existing
  `pictureBook.test.js`/mithril unhandled-rejection flake noted elsewhere in this doc, confirmed
  unrelated). `npx vite build` — clean.

### KI-32. `PictureBookUtil.reset()`'s non-recursive delete leaves orphaned/dangling group hierarchy, surfacing as cascades of `PathProvider` "Parent auth.group index not found" errors — FIXED ✅ (2026-07-23)
Stephen flagged this log burst as "likely related to upper ascii path" (grouping it with KI-26's
François/Duña `MediaUtil` fix, since it appeared while reading/modifying a note involving the
character "Duña"). Read the actual code path (`PathProvider.java:103-127`) and it looks structurally
different from KI-26: this is `PathProvider` walking a record's `parentId` chain upward to compute its
virtual `path` field, and at some level the read (`IOSystem...getReader().read(base, parentId)`)
returns `null` — the parent `auth.group` row genuinely doesn't exist — throwing `ReaderException:
Parent auth.group index not found for id {id}`. This isn't obviously an ASCII/encoding issue; it's
consistent with **orphaned group hierarchy**, and this exact mechanism was already identified earlier
in this project's history (documented in this session's own working notes, not yet promoted to a
`KnownIssues.md` entry until now): `PictureBookUtil.reset()` only deletes 3 top-level rows (the
book's Scenes group, Characters group, and `.pictureBookMeta` note) **non-recursively** — every
group/note/record nested underneath is orphaned, not deleted. A subsequent read of any surviving
record whose `parentId` chain climbs through one of those orphaned/deleted intermediate groups hits
exactly this error.

**Evidence for the "wide range of ids" pattern:** the same ~24 group ids (813, 827, 841 ... 1164)
fail identically across two separate operations moments apart on the same note — consistent with a
long, now-broken parent chain being re-walked (and re-failing at the same missing links) on every
path computation for anything still rooted under it, not a one-off.

**Fix direction:** make `PictureBookUtil.reset()` actually recursive (walk and delete all
groups/notes/charPerson records nested under the book's Scenes/Characters groups, not just the 3
top-level rows), or — if a full recursive delete is out of scope for a quick fix — at minimum make
`PathProvider`'s parent-chain walk tolerant of a missing intermediate group (treat it as "path ends
here" rather than throwing) so a pre-existing orphan doesn't turn every subsequent read of a
surviving record into a wall of `ReaderException` log spam. **Next step:** confirm via direct query
whether `auth.group` ids 813-1164 for organizationId=3 are genuinely absent from the DB (not just
slow/uncached), then trace which one(s) are the actual missing links closest to the surviving note's
`parentId`, to confirm the orphaned-reset theory before implementing either fix.

**Confirmed by code read (2026-07-22):** `PictureBookUtil.reset()` (`PictureBookUtil.java:2635-2677`)
deletes exactly 4 rows — Scenes group, Characters group, `.pictureBookMeta` note, book group itself —
each via a single-record `AccessPoint.delete(user, grp)`. The method's own comment already admits it:
"Explicit child deletion — AccessPoint.delete on a group does NOT cascade." `AccessPoint.delete`
(`client/AccessPoint.java:320-350`) is single-row only; its `delete(BaseRecord, Query)` overload
(352-382) — the natural home for a bulk/query-based delete — is an **unimplemented stub** ("Not
implemented", always returns `false`). No generic recursive/cascade-delete utility exists anywhere in
Objects7 to reuse; the closest analog, `WorldUtil.cleanupWorld`/`cleanupLocation`
(`olio/WorldUtil.java:227-298`), bypasses `AccessPoint`/PBAC entirely (raw `writer.delete(query)`) and
is hand-enumerated per Olio-world model type — not reusable as-is for a user-invoked action that
should still respect PBAC.

**`PathProvider` re-read — the "cascade" is pure log noise, not a second bug:** the throw at
`PathProvider.java:126` is caught in the *same method* at lines 144-146
(`catch (ReaderException e) { logger.error(e); }`); the enclosing `provide(...)` doesn't even declare
`ReaderException`. So a missing parent already can't propagate — the walk keeps whatever partial path
it built and returns a truncated `path`. The only real problem is `logger.error(e)` dumping a full
stack trace per affected record per read, which is what produces the "same ~24 ids fail repeatedly"
pattern. **No structural PathProvider change needed.**

**Recommended fix (both parts, no live DB access needed to implement, only to verify):**
1. Add a small recursive delete helper used by `reset()`: for the Scenes/Characters groups, query
   direct children by `groupId` for each relevant model in that subtree (`data.note` scenes,
   `olio.charPerson` + its `store`/`profile`/apparel foreign rows, generated `data.data` images, and
   any nested `auth.group` subgroups — recurse into those first), deleting bottom-up, still through
   `AccessPoint.delete(user, rec)` per record (not the PBAC-bypassing `writer.delete` pattern) since
   this is a user-invoked action. Since every PictureBook record lives under the acting user's own
   `~/Data/PictureBooks/...` path with no cross-book sharing found, PBAC/ownership shouldn't surprise
   here — but spot-check live once DB access is available.
2. `PathProvider.java:145` — downgrade `logger.error(e)` (full stack trace) to a single-line
   `logger.warn(e.getMessage())` (or dedupe per missing id) purely to kill the log-spam symptom; this
   is independent of fix 1 and safe on its own since behavior (truncated path, no failure) is
   unchanged.

**Live-confirmed (2026-07-22), incidentally, while live-testing KI-28/29 against the real Tomcat
instance:** a plain `olio.charPerson` list query (no relation to PictureBook at all) for
`organizationId=2` threw the exact predicted cascade —
```
PathProvider - org.cote.accountmanager.exceptions.ReaderException: Parent auth.group index not found for id 1164
PathProvider - org.cote.accountmanager.exceptions.ReaderException: Parent auth.group index not found for id 1151
PathProvider - org.cote.accountmanager.exceptions.ReaderException: Parent auth.group index not found for id 1138
PathProvider - org.cote.accountmanager.exceptions.ReaderException: Parent auth.group index not found for id 1116
PathProvider - org.cote.accountmanager.exceptions.ReaderException: Parent auth.group index not found for id 1094
```
— the same ~13-id spacing pattern as the original report, on the live `/Development` org's real data,
right now. This isn't a historical/one-off artifact; the orphaned hierarchy is present today and firing
on ordinary reads. Confirms the fix is worth landing, not just theoretical.

**Fixed (2026-07-23), part 1 (the recursive delete):** added `PictureBookUtil.deleteGroupRecursive
(BaseRecord user, BaseRecord group)` (`PictureBookUtil.java` ~2742), called by `reset()`
(~2704) for the Scenes/Characters sub-groups before the existing `.pictureBookMeta`-note and
book-group deletes. Walks bottom-up, entirely through `AccessPoint.delete(user, rec)` (never the
PBAC-bypassing `writer.delete` pattern, per the recommended fix above): (1) recurses into nested
`auth.group` subgroups first (deepest-first), (2) deletes `data.note` children (scene notes), (3)
deletes `olio.charPerson` children, (4) deletes `data.data` children (generated images grouped
directly under the group), (5) deletes the group itself. **Scope note, not addressed by this fix:**
a charPerson's own foreign single-model fields (`profile`/`narrative`/`statistics`/`store` — see
`createPersistedForeignInstance`) are persisted under the acting user's own shared `~/Profiles`/
`~/Narratives`/etc. buckets, not grouped under the book's Characters subtree, so they are NOT
reachable by this group-subtree walk and are NOT deleted by it. That's a separate, smaller storage
leak (no dangling `auth.group` parent chain, so no `PathProvider` symptom) and was left out of
scope — flagged here for whoever picks it up next.

**Part 2 (the `PathProvider` log-spam downgrade) was already present in the working tree when this
fix landed** — `PathProvider.java:145` now reads `logger.warn(e.getMessage())` instead of
`logger.error(e)` (confirmed via `git diff` while working this issue). Not implemented by this fix;
noting it here only so the "Recommended fix (both parts)" note above isn't misread as still open.

**Verified:** `TestResetRecursivelyDeletesNestedSceneAndCharacter` (`AccountManagerObjects7`,
`TestPictureBookFull.java`) — builds a minimal book with one `data.note` scene and one bare
`olio.charPerson` (no LLM call — direct `Factory.newInstance` + `AccessPoint.create`, exercising the
delete path only) nested under Scenes/Characters, confirms all four records resolve before
`reset()`, calls `reset()`, then confirms via direct by-objectId/by-path queries that the scene
note, the character, AND both the Scenes and Characters groups themselves are gone — not just the
top-level book group. **Confirmed as a genuine regression test, not just a happy-path check:**
temporarily reverted only the production fix (`git stash` on `PictureBookUtil.java` alone, test file
untouched) and reran the same test — it failed exactly as predicted (`AssertionError: Scene note
must be deleted, not just orphaned, after reset() ... was:<{...groupId:1237...}>`, i.e. the scene
note genuinely survived pre-fix), then restored the fix and reran — passes. Ran via
`mvn -o -pl AccountManagerObjects7 -DskipTests=false -Dtest=TestPictureBookFull#TestResetRecursivelyDeletesNestedSceneAndCharacter test`
— `Tests run: 1, Failures: 0, Errors: 0` / `BUILD SUCCESS`.

**Follow-up gap closed (2026-07-23, Stephen requested):** the fix above left a documented gap — a
character's own foreign single-model sub-records (`profile`/`narrative`/`statistics`/`store`/
`instinct`/`personality`/`state`, created by `createPersistedForeignInstance`) live in the acting
user's shared `~/Profiles`/`~/Narratives`/etc. buckets, not nested under the book's Characters
subtree, so `deleteGroupRecursive`'s group-subtree walk never reached them. `deleteGroupRecursive`
now projects those seven fields on each `olio.charPerson` it finds and deletes each persisted FK
(via `AccessPoint.delete`, same PBAC-respecting pattern as everything else in this method) before
deleting the character itself. Safe because each is created fresh, once, per character —
`createPersistedForeignInstance` is never called with a shared/reused instance, so no other
character's data can be orphaned by this. **Verified:** new
`TestResetDeletesCharacterForeignSubRecords` (`TestPictureBookFull.java`) — builds a real character
via `createFromScenes` (so all seven sub-records are genuinely persisted, not a bare fixture),
captures each one's objectId, calls `reset()`, asserts every one of them is gone afterward — not just
the character. Confirmed as a genuine regression test: temporarily disabled just the new deletion
loop (`for (String foreignField : (false ? charForeignFields : new String[0]))`), reran — failed
exactly as predicted (`AssertionError: profile must be deleted, not just orphaned, after reset() ...
was:<{...groupId:1090...}>`), restored, reran — passes, alongside the original
`TestResetRecursivelyDeletesNestedSceneAndCharacter` test (both together: `Tests run: 2, Failures: 0,
Errors: 0` / `BUILD SUCCESS`). Live audit log confirms real `DELETE` calls for all seven models
(`identity.profile`, `olio.narrative`, `olio.statistics`, `olio.store`, `olio.instinct`,
`identity.personality`, `olio.state`) plus the character itself.

### KI-28. Outfit generation wizard for `olio.charPerson` fails with a server error — NOT REPRODUCED, needs exact repro steps (2026-07-22, Stephen; re-tested 2026-07-23; re-checked 2026-08-10)

**2026-08-10 note, not a reproduction:** two server-side defects fixed this pass sit directly on the
outfit/apparel call graph and could each present as "fails with a server error" —
`SDUtil.createImage`'s `Integer`→`Double` `ClassCastException` (KI-51, which aborted the whole call
before any image was requested) and `PolicyUtil`'s NPE-in-the-diagnostic on urn-less models such as
`olio.wearable` (KI-50). Neither was confirmed to be THIS bug; both are named so the next attempt
knows what has already been removed from underneath it. Still needs Stephen's exact repro steps.
Reported by Stephen; not yet reproduced or diagnosed in this session — no error text or repro steps captured yet. Filed as a placeholder so it isn't lost: the outfit-builder flow (`workflows/outfitBuilder.js`, invoked from PictureBook's `pictureBookCharacters.js` "Generate New Outfit" button and presumably from the charPerson editor directly) fails server-side. **Next step for whoever picks this up:** reproduce via `ensureSharedTestUser()` (never admin), capture the actual REST response/status and Tomcat log entry for the failing call, then route per `troubleshooting.md`'s gate (raw API call first, to confirm client vs. backend before assuming either).

**Call chain traced end to end (2026-07-22), strong candidate root cause found:**
`pictureBookCharacters.js` `doOutfitBuilder()` → `workflows/outfitBuilder.js` (opens dialog) →
`components/olio.js:297-333` `generateOutfit()` → `POST /game/outfit/generate` →
`GameService.java:782-820` → `GameUtil.findCharacter(characterId)` (`GameUtil.java:46-51`, loads via
`OlioUtil.planMost(q)`) → `GameUtil.generateOutfit()` (`GameUtil.java:912-934`) →
`ApparelUtil.contextApparel()` (`ApparelUtil.java:669-702`).

**Likely NPE at `ApparelUtil.java:694`:** `long ownerId = person.get(FieldNames.FIELD_OWNER_ID);` —
`person` was loaded through `OlioUtil.planMost` → `OlioUtil.FULL_PLAN_FILTER`
(`OlioUtil.java:645`), which **explicitly excludes `ownerId` from the query projection**. `ownerId` is
schema'd as primitive `"type": "long"`, so the excluded field's `get()` returns boxed `null`, and the
implicit unboxing into `long ownerId` throws immediately — a bare 500 with no message, matching
"server error, no error text captured." This should reproduce for **any** charPerson through this
endpoint, not only PictureBook-created ones, so it isn't necessarily entangled with KI-30's
sparse-character problem — **live-repro step:** confirm the Tomcat stack trace names
`ApparelUtil.contextApparel` at this line for any character before assuming it's PictureBook-specific.
**Fix:** stop excluding `ownerId` from the query plan `GameUtil.findCharacter` uses, or (cleaner, less
blast radius) refactor `contextApparel`/`constructApparel` so `ownerId` is read lazily only inside the
`ctx == null` branch that actually needs it — it's dead on this call path where `ctx != null` always.
**Secondary, non-crashing:** `GameService.java:812` reads `climate` from the request but never
forwards `params.get("style")` into `GameUtil.generateOutfit(...)` — the outfit-builder's style choice
is silently dropped; cosmetic, fix alongside the NPE if convenient.

**Live-tested (2026-07-22) — the ownerId-NPE hypothesis did NOT reproduce; correcting the record
rather than leaving a stale claim:** `POST /game/outfit/generate` against a real, fully-populated
`olio.charPerson` (`7d7b730a-f9c3-4c73-9bd1-dd0c11416e90`, from the live `/Development` Olio world)
returned a genuine **200** with a complete `olio.apparel` + wearables payload — no NPE. Likely
explanation: `ownerId` is one of `common.base`'s default **query** fields (always included in the
baseline projection per `model-api.md`), so excluding it from `OlioUtil.FULL_PLAN_FILTER`'s *custom*
filter list may not actually remove it from what's returned — the original static-analysis hypothesis
was probably wrong on this point, not just unconfirmed. A second attempt against a genuinely **sparse**
character (`f350fe5a-...`, statistics almost entirely unpopulated) hit a **403 Forbidden** before
reaching any apparel logic — that character is owned by a different test fixture user
(`e2etest_pbuxmrwc7xit_char`, ownerId 170), not `e2etest_shared`, so PBAC correctly denied it; this
was a test-setup mistake, not evidence either way.

**Re-tested 2026-07-23 with the actual missing control — a sparse character genuinely owned by the
calling user (`e2etest_shared_ki16char`, objectId `352d3c7c-7475-446e-99a3-42a1f650c2ed`, `ownerId 18`,
statistics almost entirely unpopulated — only `height`/`weight`/`unit` present): `POST
/game/outfit/generate` returned a clean **200** with a full `olio.apparel` + 5 wearables payload. This
was the specific test the KI-30-sparseness theory needed and it also came back clean. Between this and
the fully-populated-character test above, **two independent live attempts covering both the "any
character" and "sparse, same-owner" hypotheses both succeeded** — the endpoint is not reproducibly
broken via a direct REST call with plausible parameters.

**Status change: downgrading from "diagnosed, ready to fix" to "cannot reproduce as understood."**
Per this project's honesty rules, no fix is being written for a bug that won't trigger — writing one
now would be guessing, not fixing. Remaining possibilities, in rough likelihood order: (a) the bug was
already fixed by an intervening patch since Stephen's report (recent "Patch"-titled commits exist) and
this KI is stale; (b) the real client (`outfitBuilder.js`/`olio.js generateOutfit()`) sends a
materially different request than what was tried here (different `techTier`/`climate`/`style` values,
or a `characterId` in a transient state — e.g. mid-async-enrichment right after PictureBook character
creation, before statistics/apparel finish populating — that these two tests didn't happen to hit); (c)
it's environment-specific (a different SD/Swarm backend state, e.g. a missing model, that only
manifests downstream of `generateOutfit` in a way these tests' successful apparel *object* creation
wouldn't surface, since apparel generation itself doesn't call SD). **Next step, and this one actually
needs Stephen:** the exact character (ideally its objectId, or "the one I just created via the wizard")
and exact click sequence at the time of the original failure, since two honest reproduction attempts
using the best available substitutes did not find it. The ownerId/`FULL_PLAN_FILTER` observation from
the static read remains true as a general code-cleanliness note (dead-code-on-this-path read of an
excluded field) but is **not confirmed to be a bug** — not worth fixing blind.

### KI-29. Outfit reimage fails — suspected SD-config inconsistency, same class of bug as KI-16 Finding C — FIXED ✅ (2026-07-23)
Reported by Stephen, with explicit frustration that this class of bug was raised before and not fixed: reimaging an apparel/outfit item fails, and the symptom looks like an SD-config inconsistency. KI-16's Finding C already catalogued **≥5 divergent SD/range-slider implementations** across `workflows/reimage.js`, `workflows/reimageApparel.js`, `workflows/pictureBook.js`, and `components/SdConfigPanel.js` — schema-blind, hardcoded min/max/step, no shared source of truth for SD parameters — and marked it "FIXED ✅ (2026-07-13)" by converging the **slider markup** onto `formFieldRenderers.renderRange`. That fix addressed the UI widget duplication; it did **not** necessarily guarantee the underlying **SD parameter values** (model/sampler/scheduler/steps/cfg/seed/LoRAs, etc.) are assembled consistently across `reimageApparel.js` vs. `pictureBook.js`'s own SD config panel vs. whatever the outfit-reimage call path actually sends to the SD backend — that's a different, deeper claim the markup convergence doesn't prove. Not yet reproduced or diagnosed this session. **Next step:** reproduce via `ensureSharedTestUser()`, capture the actual failing request payload sent to the SD service and compare field-by-field against a working reimage call (e.g. the charPerson portrait reimage path) to find exactly which parameter(s) differ or are missing; check whether `reimageApparel.js` and `pictureBook.js`'s apparel-reimage path independently assemble the SD request object rather than sharing one code path. This is very likely a case for KI-13's broader cross-view-consistency umbrella, not a one-line fix.

**Confirmed by code read (2026-07-22) — this is exactly Finding-C-class, and the divergence is server-side, not just UI:**
`reimageApparel.js` → `OlioService.reimageApparel` reads **only `hires` and `seed`** off the client
JSON (`OlioService.java:265-266`) — `sdConfig` is hardcoded `null` into
`SDUtil.generateMannequinImages(...)` (`OlioService.java:270`). By contrast `reimage.js` →
`OlioService.reimageWithConfig` forwards the **entire** parsed record (steps/cfg/sampler/scheduler/
model/refinerModel/loras/denoisingStrength/style) into `sdu.generateSDImages(...)`
(`OlioService.java:214`). With `sdConfig=null`, `generateMannequinImages`
(`SDUtil.java:1438-1462`) falls back to `randomSDConfig()` (`SDUtil.java:639-705`), which never sets
model/sampler/scheduler/cfg — those come from **hardcoded literals**:
`model="sdXL_v10VAEFix.safetensors"`, `scheduler="normal"`, `sampler="dpmpp_2m"`, `cfg=7`, `steps=20`
(`SDUtil.java:1458-1462`), regardless of what the client's `fetchModels()`-validated selection sent.
LoRAs can never apply either — `appendLoras(prompt, sdConfig)` is called with `sdConfig=null`
(`SDUtil.java:1470`), a no-op (`SDUtil.java:285`); `reimageApparel.js` doesn't even offer LoRA UI.
`denoisingStrength` is also scaled inconsistently between the two workflows (0-1/step 0.05 in
`reimageApparel.js` vs. 0-100/step 5 in `reimage.js` for the same underlying field) — moot for apparel
today since the server discards it anyway, but will bite once the fix below wires it through.

**Fix:** `OlioService.reimageApparel` needs to parse the request body into a real `olio.sdConfig`-like
record the same way `reimageWithConfig` does (defaulting model/refinerModel from init params when
absent), and pass that through to `generateMannequinImages` instead of `null`; `generateMannequinImages`
itself needs to copy steps/cfg/sampler/scheduler/model/refinerModel/loras from the passed config (today
it only copies `style`/`hires`, `SDUtil.java:1439-1446`). Reconcile the denoisingStrength scale
(0-1 vs 0-100) between `reimageApparel.js` and `reimage.js` while touching this. **Live-repro check
first:** capture the `"Generating mannequin image: ... model=..."` log line (`SDUtil.java:1499`) when
reproducing — if the hardcoded fallback model (`sdXL_v10VAEFix.safetensors`) isn't actually installed
on the configured SD backend, that alone (not a code exception) is the direct cause of "outfit reimage
fails," and would already resolve once real config values flow through.

**Fixed:**
- `AccountManagerService7/src/main/java/org/cote/rest/services/OlioService.java` — `reimageApparel`
  (~line 233) now parses the request body via `JSONUtil.importObject(json, LooseRecord.class,
  RecordDeserializerConfig.getFilteredModule())` — the same pattern `reimageWithConfig` already used —
  instead of a plain `Map<String,Object>` that only read `hires`/`seed`. Defaults `model`/`refinerModel`
  from the `sd.model`/`sd.refinerModel` init params when the client didn't send them (mirroring
  `reimageWithConfig` lines 150-155), and passes the real parsed record into
  `sdu.generateMannequinImages(...)` instead of `null`.
- `AccountManagerObjects7/src/main/java/org/cote/accountmanager/olio/sd/SDUtil.java` —
  `generateMannequinImages` (~line 1406) now copies `steps`/`cfg`/`sampler`/`scheduler`/`model`/
  `refinerModel`/`denoisingStrength`/`loras` from the passed `sdConfig` onto the working `config`
  object (in addition to the pre-existing `style`/`hires` copy), only where the client actually set a
  value — `randomSDConfig()` defaults and the hardcoded literal fallbacks (`sdXL_v10VAEFix.safetensors`/
  `normal`/`dpmpp_2m`/`7`/`20`) are unchanged and still apply for any field the client left unset. Also
  switched the `appendLoras(prompt, sdConfig)` call to use the merged `config` object instead of the
  raw `sdConfig` param, so LoRAs actually apply now that they're merged in (previously a no-op since
  the caller passed `null`).
- `AccountManagerUx752/src/core/formDef.js` — added a `denoisingStrength: { format: 'range' }` field
  entry to `forms.sdMannequinConfig` (it had none at all). Root cause of the scale "mismatch": the
  `rangeDecorator` that converts the UI's 0-100 slider to the schema's 0.0-1.0 wire value
  (`AccountManagerUx752/src/core/model.js`'s `rangeDecorator`, gated on the field's form entry having
  `format: 'range'`) was only ever wired up for `forms.sdConfig` (used by `reimage.js`) — `reimageApparel.js`
  used `forms.sdMannequinConfig`, which had no `denoisingStrength` entry, so its 0-1/step-0.05 slider
  was actually already wire-correct (undecorated raw value), just presented on a different UI scale.
  Widening the slider without this form-def addition would have broken the value (would have sent 75
  instead of 0.75); with it, both forms now decorate identically.
- `AccountManagerUx752/src/workflows/reimageApparel.js` — converged the denoising slider's rendering
  (min/max/step and `onInput` handler) onto `reimage.js`'s exact 0-100/step-5 pattern.

**Flagged, NOT fixed (out of scope):** `reimageApparel.js:24` and `reimage.js:123` both call
`am7model.newPrimitive('olio.sdConfig')` as their fallback when `am7sd.fetchTemplate(true)` returns
nothing — but the registered model name is `olio.sd.config` (`AccountManagerUx752/src/core/modelDef.js:9918`;
used correctly everywhere else in the codebase, e.g. `formDef.js:6114`,
`cardGame/services/artPipeline.js:257`). That typo'd fallback returns `null` from `newPrimitive`
(logs `"No model for: olio.sdConfig"`) and then throws in `am7model.prepareInstance(null, form)`. It's
invisible in practice only because a saved template config normally already exists server-side by the
time a user opens either dialog. Discovered while writing this fix's Vitest coverage (had to mock
`fetchTemplate` to avoid tripping it). Whoever picks this up next: fix both call sites to
`'olio.sd.config'`.

**Verified:**
- Backend (live, against the real SD/Swarm backend): new JUnit test
  `TestSD#TestGenerateMannequinImagesForwardsClientConfig` (`AccountManagerObjects7`) builds a real,
  fully-specified `olio.sd.config` record with `model`/`sampler`/`scheduler`/`cfg`/`steps` deliberately
  different from `generateMannequinImages`' hardcoded fallback literals
  (`juggernautXL_ragnarokBy.safetensors`/`euler_ancestral`/`karras`/`11`/`33` vs. the fallback's
  `sdXL_v10VAEFix.safetensors`/`dpmpp_2m`/`normal`/`7`/`20`), calls `generateMannequinImages` directly
  against the live SwarmUI backend at `test.swarm.server` (`http://localhost:7801`, confirmed reachable
  and confirmed the test model is actually installed there before writing the test), then reads back
  the **actual `SWTxt2Img` request object that was sent**, recorded verbatim by production code itself
  as the `"s2i"` attribute on each resulting `data.data` record (`SDUtil.java` ~1538,
  `AttributeUtil.addAttribute(data, "s2i", JSONUtil.exportObject(s2i))` — not test instrumentation),
  and asserts the client's values (not the fallback literals) reached the real request. Ran via
  `mvn -o -pl AccountManagerObjects7 -DskipTests=false -Dtest=TestSD#TestGenerateMannequinImagesForwardsClientConfig test`
  — `Tests run: 1, Failures: 0, Errors: 0` / `BUILD SUCCESS`; test log shows the live request actually
  sent: `model=juggernautXL_ragnarokBy.safetensors steps=33 cfgScale=11 sampler=euler_ancestral
  scheduler=karras`, and 6 real images (one per wear level: BASE/ACCENT/SUIT/GARNITURE/OVER/OUTER) came
  back from the live server and were written to disk for inspection. Full `TestSD` suite (3 tests,
  including the pre-existing `TestCreatePersonImage` which also hits the live SD backend) re-ran clean
  after rebuilding the Objects7 jar and recompiling Service7 — `Tests run: 3, Failures: 0, Errors: 0` /
  `BUILD SUCCESS`. `mvn -o -pl AccountManagerObjects7 install -DskipTests` then
  `mvn -o -pl AccountManagerService7 clean compile` both `BUILD SUCCESS` (full recompile of
  `OlioService.java` confirmed, not a stale no-op).
- Frontend: new Vitest file `AccountManagerUx752/src/test/reimageApparelConfig.test.js` (4 tests, all
  passing) exercises the real `reimageApparel()` workflow function end-to-end — real Dialog config
  captured, real rendered Mithril vnode tree walked to find the actual `<input type="range">` for
  denoising among the 4 sliders it renders, a real "drag" fired via the real `oninput` handler, and the
  real "Generate" action's `onclick` invoked to inspect the actual POST body (only `m.request` is
  intercepted, at the network boundary) — confirms `forms.sdMannequinConfig` now declares
  `denoisingStrength: {format:'range'}`, confirms the same 80 → 0.8 decoration now happens identically
  on both `sdMannequinConfig` and `sdConfig`, confirms the rendered slider bounds are 0/100/5 (matching
  `reimage.js`), and confirms the POST body carries the full config (`model`/`sampler`/`scheduler`/
  `cfg`/`steps`/`hires`/`seed`) plus the correctly-scaled `denoisingStrength: 0.8`. Ran via
  `npx vitest run src/test/reimageApparelConfig.test.js` — 4/4 passed; full suite
  (`npx vitest run`) — 320/321 tests passed, the one pre-existing failure (`dialog.test.js`, a
  `mithril`/`Dialog` wiring issue) confirmed unrelated and pre-existing via `git stash` (fails
  identically on the pre-fix tree). `npx vite build` — clean.

**Correction (2026-07-23, Stephen):** the first pass's new copy-block in `SDUtil.java` used
`config.setValue("steps", inSteps)`-style calls throughout — `setValue()` catches and merely logs
`FieldException`/`ValueException`/`ModelNotFoundException` rather than propagating them, so a bad
value on any of these fields (the exact class of "client override silently lost" bug this fix exists
to close) would fail silently again; it also repeated raw string field-name literals instead of named
constants. Fixed: added `OlioFieldNames.FIELD_STYLE`/`FIELD_HIRES`/`FIELD_SD_STEPS`/`FIELD_SD_CFG`/
`FIELD_SD_SAMPLER`/`FIELD_SD_SCHEDULER`/`FIELD_SD_MODEL`/`FIELD_SD_REFINER_MODEL`/
`FIELD_SD_DENOISING_STRENGTH`/`FIELD_SD_LORAS` constants; switched the copy-block to `config.set(...)`
and gave `generateMannequinImages` a `throws FieldException, ValueException, ModelNotFoundException`
signature so a bad value is a real, visible failure; `OlioService.reimageApparel` now catches those and
returns a `500` with the actual error message instead of the call silently succeeding with wrong
values. Re-verified: `TestSD#TestGenerateMannequinImagesForwardsClientConfig` re-run live against the
real SwarmUI backend post-change — same client values (`model=juggernautXL_ragnarokBy.safetensors
steps=33 cfgScale=11 sampler=euler_ancestral scheduler=karras`) reached the actual request,
`Tests run: 1, Failures: 0` / `BUILD SUCCESS`; both modules recompile clean
(`mvn -o -pl AccountManagerObjects7 install -DskipTests` then `mvn -o -pl AccountManagerService7 clean
compile`, both `BUILD SUCCESS`).

### KI-33. Filtering a search by `groupPath` throws `PSQLException: column oocn1.grouppath does not exist` — FIXED ✅ (2026-07-23)
Found live (2026-07-22) while trying to locate a PictureBook-created `olio.charPerson` to test KI-28/29
against — not PictureBook-specific itself, affects any `data.directory`-derived model. A `POST
/model/search` on `olio.charPerson` (also reproduced on `data.data`) with a `groupPath LIKE "%..."`
field condition threw server-side:
```
DBSearch - org.postgresql.util.PSQLException: ERROR: column oocn1.grouppath does not exist
  Position: 85 (live) / 2173 (JUnit repro)
  at org.cote.accountmanager.io.db.DBSearch.find(DBSearch.java:108)
  at org.cote.accountmanager.io.db.cache.CacheDBSearch.find(CacheDBSearch.java:135)
```
The identical query without the `groupPath` field condition (same type/org, just no filter on that
field) succeeded normally.

**Root cause found — corrects the original "self-join" hypothesis, which was wrong.** `StatementUtil`'s
`getAlias(query, model)` is called once per `Query` object and cached on it (`query.set(FIELD_ALIAS,
...)`) — for this simple query (no `joins` records added) it is the **primary table's own FROM alias**,
not a self-join copy. `oocn1` = `olio.charPerson`'s own alias (first+last char of each dot-segment,
`StatementUtil.java` `getAlias()`), confirmed by checking `query.get(FieldNames.FIELD_JOINS)` is empty
and no join clause is emitted for this query at all — there is no self-join anywhere in this path.

The real cause: `groupPath` (declared in `common.groupExtModel.json`, inherited via `data.directory`) is
a **`virtual`** field — `PathProvider` computes it at READ time by following the record's own `groupId`
FK to `auth.group` and copying that group's own (also virtual, parent-chain-derived) `path`. It has **no
backing database column on any table** — confirmed empty in Postgres (`a7_olio_charperson_0_1`,
`a7_auth_group_0_1` both lack any `path`/`grouppath` column). `StatementUtil.getQueryClause()`
(`StatementUtil.java` ~line 954, pre-fix) built the WHERE fragment for **any** field name blindly as
`alias + "." + columnName(fieldName)` with no check for `isVirtual()`/`isEphemeral()`/`isReferenced()` —
so a `groupPath` condition produced `oocn1.grouppath`, a column that has never existed and never could,
regardless of self-joins.

**Fix corrected 2026-07-23 (Stephen):** the first pass at this fix (above) rewrote the invalid
condition in place into a resolved `IN` query — silently making a bad query "work" by inventing
hierarchy-walking resolution logic. That was the wrong instinct: **the original query was invalid**
(filtering on a computed, non-persisted field), and the codebase already has an established,
consistent convention for this — `StatementUtil`/`DBUtil` exclude virtual/ephemeral/referenced fields
from every real SQL operation everywhere else (select projections, insert/update column lists — see
the `isVirtual()`/`isEphemeral()`/`isReferenced()` checks throughout both classes). A filter condition
on a virtual field is the same case and should get the same treatment: **reject it up front with a
clear error**, not accommodate it. The hierarchy-walking resolution code (`resolveVirtualPathConditions`
+ helpers, ~115 lines, plus now-unused `PathProvider`/`QueryResult`/`HashSet`/`Pattern` imports) was
removed entirely.

**Fixed (corrected):** `StatementUtil.java` — `rejectVirtualFieldConditions()` (same 3 call sites:
top of `getSelectTemplate`/`getCountTemplate`/`getDeleteTemplate`, right after the model schema is
resolved) walks the query's field-condition tree (recursing into `GROUP_AND`/`GROUP_OR`) and throws a
`FieldException` — `"Field '<name>' on model '<model>' is virtual (computed, no backing column) and
cannot be used in a query condition"` — the instant it finds a leaf condition on any field where
`FieldSchema.isVirtual()` is true. `DBSearch.find` already wraps `FieldException` into `ReaderException`
(same as every other query-construction failure), so callers get a clear, actionable error instead of
either a cryptic `PSQLException` or a query that was silently changed underneath them.

**Verified:** `TestQuery#TestQueryByGroupPathLikeIsRejected` (`AccountManagerObjects7`) — filters
`data.data` by `groupPath LIKE "%anything%"` and asserts a `ReaderException` is thrown whose message
names the `groupPath` field, rather than asserting the query succeeds. Actually run: `mvn -o -pl
AccountManagerObjects7 -Dtest=TestQuery#TestQueryByGroupPathLikeIsRejected test` →
`FieldException: Field 'groupPath' on model 'data.data' is virtual (computed, no backing column) and
cannot be used in a query condition`, `Tests run: 1, Failures: 0`, `BUILD SUCCESS`. Full `TestQuery`
class re-run: 10/11 pass, the one failure (`TestAuthorizedQuery`, `NoSuchMethodError:
sun.misc.Unsafe.ensureClassInitialized`) is the same pre-existing, unrelated JVM/scripting-engine flake
already flagged by the prior pass — not caused by this change.

### KI-24. `characters` field on `olio.pictureBookRequest` pointed at the wrong `baseModel`, silently dropping every character sent by the client — FIXED ✅ (2026-07-18)
The wizard's character-creation call (`PictureBookUtil.createFromScenes`) received a `characters` array from the client, but `pictureBookRequestModel.json`'s `characters` field declared `"baseModel": "olio.pictureBookScene"` — the *scene* shape, not a character shape. `RecordDeserializer` deserializes each array entry against the declared `baseModel`'s field set; since a character object (`name`/`gender`/`role`) shares no fields with `olio.pictureBookScene`, every field was silently dropped (logged only as a debug-level "Invalid field" per entry). The per-character loop in `createFromScenes` then saw `name == null` for every entry and `continue`d before `createCharPerson` was ever called — so `failedCharacters` (the intended "some characters failed" signal) never populated either, since that only fires when `createCharPerson` itself returns null. Net effect: the wizard reported success with a valid `bookObjectId`, zero real `olio.charPerson` records existed, and the "Manage Characters" screen rendered permanently blank with no error anywhere.

**Fixed:** added `olio.pictureBookCharacterStub` (`name`/`gender`/`role` only — deliberately minimal; `createCharPerson` never reads client-sent `firstName`/`lastName`/`outfit`/`portraitPrompt`, and omitting `appearance` is what makes the real per-character LLM enrichment call fire and build detail from the source text instead of a client guess) and corrected `pictureBookRequestModel.json`'s `characters.baseModel` to point at it. Registered in `OlioModelNames.java`.

Also reordered the wizard (`AccountManagerUx752/src/workflows/pictureBook.js`) to match "extracted characters → manage characters → generate images": character creation (`createFromScenes`) now runs at the Step 2→3 transition (guarded so Back-then-Continue doesn't re-run it once `bookObjectId` is set), and Step 3 renders `pictureBookCharacters.js`'s real list/statistics/apparel/portrait panel inline instead of a disconnected pre-creation stub editor. `pictureBookCharacters.js` split into `initCharacterManager`/`renderCharacterManagerContent`/`openCharacterManager` so the same UI serves both Step 3 (inline) and the Step 4/5 popup; its "Open Full Editor →" link switched from `Dialog.close()` to `Dialog.closeAll()` so it closes the right thing in both contexts.

**Verified:** `TestPictureBookRequestCharactersFieldRoundTrips` (fast, no-LLM deserialization regression test) + `TestCreateFromScenesWithClientCharacterStubsCreatesRealCharacters` (live, real LLM enrichment from minimal stubs) in `TestPictureBookFull.java`, and — after KI-25 below was found and fixed — a real Playwright click-through (`e2e/pictureBookWizardUx.spec.js`, real login/navigation/clicks against the live Tomcat + Vite stack, `ensureSharedTestUser`-style test user, never admin): extract → Continue creates real characters → Step 3 shows them (not blank) → Continue to Images → Step 4 renders. Passes in ~1.6 minutes.

### KI-25. `count` param on scene-extraction endpoints silently became `0` (not the intended default of 10) whenever the client omitted it — FIXED ✅ (2026-07-22)
Found while live-verifying KI-24's fix through the actual UX (per working discipline: JUnit tests alone aren't sufficient proof). `PictureBookService.extractScenesOnly()` and `.extract()` both did:
```java
Object countObj = params.get("count");
if (countObj instanceof Number) count = ((Number) countObj).intValue();
```
`params` is a `LooseRecord` deserialized from the request JSON. When the client never includes `"count"` in the body — which the real wizard never does (`pictureBook.js`'s `doExtract()` → `sceneExtractor.js`'s `extractScenes(workObjectId, chatConfigName(), null, ...)` only sets `body.count` `if (count != null && count > 0)`, and the UI never collects a count from the user at all) — `params.get("count")` returns `0` (the unset int field's primitive default), **not** `null`. `0 instanceof Number` is true, so `count` was silently overwritten from the intended `PictureBookUtil.MAX_SCENES_DEFAULT` (10) down to `0` on every real extraction. The LLM was then asked for "the 0 most visually notable scenes," which it dutifully and quickly complies with — a valid `HTTP 200` with an empty array, indistinguishable from a broken pipeline (no error, no exception, just "no scenes" every time). This is why the bug looked identical across every model/user/session/connection-config variation tried while debugging live: none of those were ever the actual cause.

**Fixed:** both endpoints now check `params.hasField("count")` before reading the value, distinguishing "field genuinely absent" from "field present with value 0."

**Verified live:** direct REST repro (curl, real non-admin test user, real Ollama server) confirmed the exact failure (fast `[]` response, ~2-7s, well under real generation time) before the fix and a real ~30-45s completion with 5 fully-formed scenes after, through the actual redeployed Tomcat. Also covered end-to-end by the same `e2e/pictureBookWizardUx.spec.js` Playwright test cited in KI-24 (its own scene-extraction call goes through this exact code path with no explicit `count`).

**Gotcha hit repeatedly while diagnosing this (worth remembering for next time):** `olio.llm.chatConfig` no longer stores `serverUrl`/`apiKey`/`requestTimeout` directly — those moved to a separate `system.connection` record referenced via chatConfig's `connection` FK (`chatConfigModel.json`, `followReference: false`). A chatConfig created with a flat `serverUrl` field (the old, pre-migration shape) silently has no server to call — `Chat.configureChat()` logs a warning and leaves `serverUrl` unset, which looks identical to this KI-25 bug (fast, empty, no error) unless you check for it specifically. See `TestConnection.java` for the correct create-connection-then-link-it pattern; `AccountManagerObjects7/src/test/java/.../TestPictureBookFull.java`'s `getOrCreatePbChatConfig` is the canonical example for PictureBook specifically.

### KI-26. `MediaUtil`/`ArticleUtil` path-parsing regex was ASCII-only — 404'd for names like "François"/"Duña" — FIXED ✅ (2026-07-22, Stephen) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-27. PictureBook wizard's own chatConfig auto-resolve intermittently 404s deep in a full Playwright run despite an identical create-then-resolve sequence succeeding via direct REST — STILL OPEN (2026-08-10, not investigated)

**2026-08-10: not investigated this pass.** It reproduces only "deep in a full Playwright run", which
needs the Vite dev server on :8899 proxying to a live stack plus the full e2e suite; the stack came up
on :9443 (the test-compose port) and no Playwright run was performed. Nothing here was ruled in or out.
Found while live-verifying the "Open Full Editor"/apparel new-tab links (below) via `e2e/pictureBookWizardUx.spec.js`. The wizard's Step 1 calls `LLMConnector.resolveConfig('contentAnalysis')` → `GET /rest/chat/library/chat/contentAnalysis`, which 404s (`{"error":"not found"}`) even though the test's own `beforeAll` had just created that exact `system.connection` + linked `olio.llm.chatConfig` moments earlier via REST, with explicit `response.ok()` checks added specifically to rule out a silent create failure (they never fired — the creates genuinely returned 200).

**Ruled out (confirmed NOT the cause):**
- Stale Tomcat bytecode — reproduces immediately after a fresh rebuild+restart.
- The create silently failing — hardened `beforeAll` checks (`connResp.ok()`/`cfgResp.ok()`, throw with response body otherwise) never fired.
- Session/account mismatch — direct curl reproduction of the identical create-then-resolve sequence (same session, and separately a **second, brand-new session for the same account**) resolved correctly every time, immediately after create.
- Server-side caching in the resolve path — `ChatUtil.getConfig` queries `AccessPoint.find()` directly (no cache layer); `LLMConnector.resolveConfig` on the client does a raw uncached `m.request` GET.

**Not yet isolated:** the failure is specific to running through the full test flow (`setupWorkflowTestData()` → note/connection/chatConfig creation in `beforeAll` → real browser login → wizard navigation) — a minimal curl-only repro of just the connection+chatConfig create/resolve steps could not reproduce it. Something about the fuller sequence (`setupWorkflowTestData`'s own additional creates — a `~/Characters` charPerson, a `~/Data` data.data, a `~/Notes` note — or the real-browser-login step specifically, as opposed to an `apiLogin`-only session) is implicated but not pinned down. Given the sheer volume of Tomcat redeploys/test runs against the shared live dev DB during this same session, cumulative server-side state (leaked threads, connection pool pressure — cf. the concurrent `MediaUtil` log spam observed around the same time) is also plausible but unconfirmed.

**Status:** deferred per Stephen's call — the actual features under test (character-creation reorder [KI-24], count-param fix [KI-25]) were already thoroughly proven via multiple full clean runs earlier in the same session; the new-tab links themselves are simple/low-risk and accepted as build-verified (clean `vite build`, straightforward `window.open` + URL construction, code-reviewed) without a final clean live run. Whoever revisits this: `e2e/pictureBookWizardUx.spec.js`'s `beforeAll` already has the hardened error-checking in place, so a future flaky run will at least fail loudly with a response body if the create step is ever the actual cause.

## Service7 — Credential Service (2026-07-09, discovered during PageIndex REST verification)

### KI-14. `CredentialService.newPrimaryCredential` hardcodes the password to the literal "password" — FIXED 2026-10-07
**Fix (2026-10-07):** `newPrimaryCredential` now builds the credential with
`CredentialUtil.newCredential(targetObject, authReq)` (Objects7), which hashes
`auth.authenticationRequest.credential` from the request body — the `"password"` literal is gone. The
body must deserialize as `auth.authenticationRequest`, carry a non-empty `credential`, and (if
`credentialType` is given) be `hashed_password` — anything else is refused with an `AUDIT INVALID`
and `false`, because `CredentialFactory` would otherwise persist an UNKNOWN-type row that can
authenticate nobody. Also found and fixed in the same method: the non-admin "replace" branch read
`checkCredential` from the **stored** `auth.credential` record (no such field there, so it logged a
stack trace and NPE'd → `false`); it now reads `checkCredential` from the request, requires it, and
verifies it against the current credential before replacing. Regression test:
`AccountManagerService7` `TestCredentialService` (3 tests; non-admin user; asserts the requested
password authenticates via the same `Factory.verify` call `AM7LoginModule.login` makes, that the
literal `"password"` and the superseded password do not, and that replace without / with a wrong
current credential is refused and leaves the old credential in force). Note the e2e helpers in
`e2e/helpers/api.js` always requested `'password'`, so they were unaffected either way.

Original report:
`POST /rest/credential/{type}/{objectId}` (`CredentialService.java:82`) never reads the password actually
sent in the request body. `authReq.get(FieldNames.FIELD_CREDENTIAL)` is parsed but discarded — the
parameter list passed to the credential factory is hardcoded: `plist.parameter("password", "password")`.
Every credential created or replaced through this endpoint silently becomes the literal string
`"password"`, regardless of what the caller requested. Discovered while live-verifying the new
`PageIndexService` REST surface: created two test users with a distinct password via this endpoint, both
got `true` (success) responses, but login with that password failed — only `"password"` worked.
**Impact:** any admin/API-created `system.user` credential (test fixtures, provisioning scripts, an admin
resetting a user's password) ends up with a trivial, identical, predictable password no matter what was
specified. Security-relevant; not fixed as part of the PageIndex work (out of scope, deserves a deliberate
fix + test, not a drive-by change). **Fix direction:** replace the hardcoded `"password"` literal with the
actual submitted credential, e.g. `plist.parameter("password", new String((byte[])authReq.get(FieldNames.FIELD_CREDENTIAL)))`
(mirroring how `LoginService`/`getAuthenticatedToken` decode the same field), then add a JUnit/REST test
that creates a credential with a specific password and asserts login succeeds with THAT password and fails
with `"password"` (to catch a regression back to the hardcoded literal).

### KI-15. Same method, `cred.set(FieldNames.FIELD_PRIMARY_KEY, false)` sets a field that doesn't exist on `auth.credential` — FIXED 2026-10-07
**Fix:** Stephen had already swapped the literal to `cred.set("primary", false)` on 2026-08-31
(commit `0e043170`); on 2026-10-07 `FieldNames.FIELD_PRIMARY = "primary"` was added (Objects7
`schema/FieldNames.java`) and the service uses it. The *other* nonexistent-field read in the same
method (`cred.get(FIELD_CHECK_CREDENTIAL)` on the stored credential) is covered under KI-14 above.
Verified by `TestCredentialService#TestNonAdminReplaceRequiresAndHonorsCurrentPassword`: the replace
branch completes, no `ErrorUtil.printStackTrace()` output appears in the run, and the latest credential
is the replacement row.

Original report:
`CredentialService.java:108` (the "replace active credential" branch, hit when a credential already exists
and the caller is a model administrator) calls `cred.set(FieldNames.FIELD_PRIMARY_KEY, false)`.
`FieldNames.FIELD_PRIMARY_KEY` = `"primaryKey"`, but `auth.credential`'s actual field
(`credentialModel.json`) is named `"primary"` — there is no `FIELD_PRIMARY` constant. Setting a field name
absent from the schema drives `BaseRecord.checkField` → `RecordFactory.newFieldInstance` →
`ErrorUtil.printStackTrace()`, i.e. a full stack trace logged at ERROR on every credential replace, though
the call doesn't hard-fail (best-effort fallback). Observed live in the Tomcat log during the same
PageIndex REST verification session (2026-07-09) — surfaced together with KI-14 because they're the same
method and the same incidental discovery, not because they're the same bug. **Fix direction:** add
`FieldNames.FIELD_PRIMARY = "primary"` and use it at `CredentialService.java:108` (or use the raw string
`"primary"` if a new constant is out of scope), then verify no `ErrorUtil.printStackTrace()` fires on a
credential-replace call.

## Ux752 — Debug tooling (2026-06-24)

### KI-6. List view: favorites / system-library mode not resetting on reload (FIXED) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-5. Browser-console object-view context accessor (ADDED) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

## Backend / test infrastructure — secrets

### KI-11. Test LLM credentials sit in `resource.properties` as plaintext — move to an encrypted DB connection via a setup utility — OPEN (2026-07-08, Stephen)
Surfaced during PageIndex work: a hosted (Azure OpenAI) chat connection was needed, so the api key was put in `AccountManagerObjects7/src/test/resources/resource.properties` (`test.llm.openai.authorizationToken=…`) and the Agent7 copy. These files are git-**tracked** (not gitignored; HEAD keeps tokens blank), so a blanket `git add -A` would write live keys into history. Both the verifier and security-reviewer flagged this as blocking-for-commit. (Confirmed: keys are only in the uncommitted working tree, not in committed history.)

**Desired end state:** keep the key out of properties entirely by storing it **encrypted in the test DB**, reusing the existing `system.connection.apiKey` encrypted field (`EncryptFieldProvider` + org vault — already the intended home for credentials). Tests resolve the connection / chat config by name (e.g. the `contentAnalysis` chat config → its connection); the vault decrypts at use time; nothing sensitive on disk.

**Proposed approach (Stephen):** a command-line utility that creates a test chat config + connection with the encrypted key, runnable against the Objects7 unit-test DB — e.g. a small tool under `AccountManagerObjects7/src/test`.

**Design notes / thoughts:**
- **Form:** a test-scoped setup utility that **reuses existing connection/chat-config creation code** (the `ChatLibraryUtil` "Connections" library / `LLMConnectionManager` / the Console7 connection patterns) rather than new infra. Cleanest to run inside the existing test harness so it inherits the bootstrapped `IOSystem` + org + vault (`BaseTest`): either a **gated JUnit setup method** (env-gated / `@Disabled`-by-default, e.g. `SetupTestConnections#createOpenAiConnection`) or a `main` under `src/test`. Run once per environment.
- **Idempotent, env-driven (make it dumb — no state to track).** The utility reconciles the connection from env vars on **every** run: if the key env var is **set**, add/overwrite the connection (encrypt the key into `apiKey`); if it's **not set**, clear/delete the connection (or blank the key). No one-time handoff — run it as part of test setup or standalone, and it converges to whatever the environment says. The key thus only ever lives in the environment + encrypted in the DB, never in a tracked file.
- **Security model (what this does and doesn't protect).** The DB `apiKey` is enciphered with the org's **vaulted (asymmetric) key**, so it's protected at rest — safe from repo/disk/plaintext-`resource.properties` leakage, which is the actual goal here. Caveat (accepted): code running in the **same environment** with the vault context could still decrypt/extract it — the vault has to decrypt for legitimate use, so this defends against leakage, not against local code execution. Acceptable for a test-credential.
- **Vault prerequisite:** `system.connection.apiKey` uses `EncryptFieldProvider`, which needs the org to have an initialized vault (`crypto.vaultExt`). Setup must ensure the test org vault is initialized.
- **Consumption:** unit tests resolve the connection/chat config by URN/name from the DB — no `test.llm.*.authorizationToken` in properties.
- **Scope:** chat/LLM credentials. Embeddings currently use the **LOCAL** service (no key), so no embedding key is at risk today; if a hosted embedding is adopted later, route its credential through a connection the same way (embeddings currently read type/server/token from properties, not a connection — small refactor).
- **Belt-and-suspenders:** add a pre-commit / CI guard rejecting a non-empty `test.*.authorizationToken` in any tracked `resource.properties`, so the plaintext path can't regress.
- **Interim (today):** keys live only in the uncommitted working tree; never `git add -A`; commit `resource.properties` only with blank tokens.

**Status 2026-10-07 — plaintext path closed for Objects7 (env / ignored-file resolver); encrypted-DB end state still open.**
`SecretTestGate` (Objects7 `src/test/java/.../objects/tests/SecretTestGate.java`), called from `BaseTest.setup()`
before `LlmTestGate.resolve`, fills `test.llm.openai.authorizationToken`, `test.embedding.authorizationToken`,
`test.voice.authorizationToken` and `test.db.password` **under the same key names** (architecture.md
"Test-config resolvers write back into the existing key") from, in order: `-D<key>`, env `AM7_<KEY>` (key
upper-cased, `.`→`_`; `EMBEDDING_AUTH_TOKEN` also serves the embedding key so one variable covers the Docker
stack too), then a gitignored `resource.local.properties` next to `resource.properties` (`-Dtest.secrets.file=`
or `~/.am7/test-secrets.properties` as alternates). The tracked file stays blank; consumers are unchanged;
values are never logged (one `[SECRET-GATE] key <- source` line). The belt-and-suspenders guard is
`TestSecretTestGate.TestTrackedPropertiesCarryNoToken`, which fails when any token key in the test-classpath
`resource.properties` is non-blank. Agent7 / ISO42001 / Console7 keep their own `resource.properties` copies
and do **not** go through `BaseTest`, so they are not covered — wire the same gate (or extend their base
tests) when those modules next need a hosted key. Stephen's encrypted `system.connection.apiKey` end state
remains the target; this resolver is the interim that makes it unnecessary to ever put a key in a tracked file.

---

## Ux752 / Service7 — Feature requests

### KI-17. Gallery/Group export to ZIP — FEATURE REQUEST (2026-07-10, Stephen)

From any gallery view, add an **Export** button that: (a) walks the group's contents, (b) builds a ZIP
containing each item's extracted data (images/documents/audio/video/text as actual files; for any object
that **isn't** a content-bearing model like `data.data`, include its **full JSON** — `toFullString()` —
instead of trying to extract file content), (c) persists the ZIP (as a `data.stream`-backed object given
likely size, mirroring how large uploads already work), and (d) once an export exists for a gallery, shows
a download link in the gallery view instead of (or alongside) the Export button.

**Grounding research (file:line, so a future implementer isn't starting from zero):**

- **Object-walk model (mirror the logic, not the output):** `AccountManagerConsole7/.../console/actions/ExportAction.java` — `exportGroup()` (lines 65-81) walks a `data.group`'s children by type (`FIELD_GROUP_ID` query, line 74), recursing into child groups when `--recurse` is set; `exportObject()` (lines 83-110) re-fetches each record fully (`planMost(true)`, line 85) then either extracts `data.data` bytes (via `StreamSegmentUtil.streamToEnd()` if stream-backed, else `ByteModelUtil.getValue()`, lines 96-99) or falls back to `toFullString()` JSON (lines 107-109) for anything else — **this fallback is exactly the behavior Stephen asked for**, already precedented here. **What it does NOT do:** build an archive — it writes loose files to a mirrored directory tree on local disk (`FileUtil.emitFile`, no `java.util.zip` usage at all). Reuse the walk/extract logic, not the "dump to disk" output.
- **Large-binary → stream-object pattern (the "likely a stream reference given size" part):** `AccountManagerObjects7/.../util/StreamUtil.java`, `streamToData()` (lines 450-546) — reads in 16KB chunks into memory up to `STREAM_CUTOFF` (default 1MB, lines 73-74); under the cutoff, bytes go straight into `data.data.dataBytesStore`; over it, it flushes into a `data.stream` record built from `data.stream_segment` chunks (lines 489-496) and links it via `data.data.stream` (the `data.streamExt` model, one field: `stream` → `data.stream`). The upload-side servlet exercising this end to end is `AccountManagerService7/.../servlets/MediaFormServlet.java` (`doPost`, lines 78-144) → `StreamUtil.streamToData(...)` (line 131). **A generated export ZIP should be persisted the same way** — build the archive, then hand its bytes to the same size-cutoff logic (either call `streamToData`-equivalent logic directly, or route through the same servlet-adjacent path) rather than inventing a second storage convention.
- **No multi-entry ZIP writer exists server-side today:** `AccountManagerObjects7/.../util/ZipUtil.java` (57 lines, read in full) is **gzip-only** (`GZIPOutputStream`/`GZIPInputStream`) — no `ZipOutputStream`/`ZipEntry` anywhere in Objects7/Service7/Console7. This is genuinely new code: a small `ZipArchiveUtil`-style helper wrapping `java.util.zip.ZipOutputStream` with one entry per exported item (named files for `data.data` extractions, `<name>.json` for the JSON-fallback case) is needed. (There IS a working multi-entry ZIP example in the codebase, just client-side/JS: `AccountManagerUx752/src/cardGame/designer/exportPipeline.js` uses `window.JSZip` — `zip.file(...)` per asset (line 213), `zip.generateAsync({type:"blob", compression:"DEFLATE"})` (lines 239-243) — useful as a *reference for the archive-building shape*, but building the ZIP server-side is almost certainly right here since gallery items already live server-side as `data.stream`/blob content, and a large gallery (video/audio) could be too big to responsibly re-fetch client-side just to re-upload as one blob.)
- **Serving the finished ZIP back for download — a directly-reusable precedent exists** (the research pass that fed this entry missed it — found on a follow-up check): `AccountManagerService7/.../rest/services/ISO42001Service.java` (~lines 218-249) has exactly this shape already: a report model holds a foreign FK to a `data.data` export artifact (`report.get("exportedPdf")`); the endpoint resolves the FK, does `IOSystem...getReader().populate(data, new String[]{FieldNames.FIELD_BYTE_STORE})`, and returns `Response.entity(bytes).type(...).header("Content-Disposition", "inline; filename=\"...\"")`; if the FK is null it 404s with **"Report has no exported PDF; POST /report/{id}/export first"** — the exact "generate then link" flow this feature needs. **Mirror this pattern**: add an `exportedArchive`-style foreign field (on `auth.group`, or a small sibling model if per-group metadata doesn't belong directly on the group record), a `POST .../export` endpoint that runs the walk+zip+persist, and a `GET .../export` endpoint with the same resolve→populate→stream-or-byte-response→`Content-Disposition: attachment` shape (use `attachment`, not `inline`, so the browser downloads rather than tries to render a ZIP). For a stream-backed (large) export, serve via the existing `StreamService`/`StreamSegmentUtil` segment-read path instead of a single `byte[]` response.
- **Ux752 insertion point:** `AccountManagerUx752/src/views/list.js` — gallery/grid rendering is the `gridMode > 0` branch of `getListViewInner()` (~line 876 on). Toolbar buttons are assembled in `getActionButtonBar()` (lines 852-863) from several `get*Buttons()` functions; `getActionButtons(type)` (lines 775-796) is the natural home for a new Export button (same `pagination.button(...)` push pattern used there for existing type-conditional buttons), or `getPageToggleButtons()` (lines 829-837) if it's meant to sit with the other view-mode toggles. The download-link-once-it-exists state needs a small client query against the new `exportedArchive` field/endpoint on group load (no existing "does an export exist" check to reuse — new client code).

**Scope note:** this is a genuinely new feature (new model field, two new REST endpoints, new server-side ZIP-writing utility, new Ux button + state) — not a small patch. Filed here per the tracker's own header ("a tracker, not a commitment") for scoping/sequencing later, not committed to a timeline.

**Status: DONE — backend + both Ux752 gallery surfaces (`views/list.js` toolbar and
`page.imageGallery()` pop-in) implemented and live-verified end to end (2026-07-10/11).**
- `AccountManagerObjects7/.../util/ZipUtil.java` — extended (not a new class, per Stephen) with
  `createArchive(Map<String,byte[]>)` / `newOrderedEntries()` (`java.util.zip.ZipOutputStream`/`ZipEntry`);
  4 pure unit tests (`TestZipUtil`, no DB) verify round-trip, insertion order, empty map, null-content entries.
- New model `data.groupExport` (`sourceGroup` FK → `auth.group`, `archive` FK → `data.data`, `itemCount`,
  `generatedDate`; one per source group/org, rebuild replaces in place) + `ActionEnumType.EXPORT` (hand-added
  per the `VECTORIZE`/`PAGE_INDEX` precedent, no XSD to regenerate from).
- New `AccountManagerObjects7/.../util/GroupExportUtil.java` — walks a group's children of a given type,
  extracts bytes for content-bearing records (`hasField(dataBytesStore) && hasField(contentType)`, stream-backed
  via `StreamSegmentUtil` or inline via `ByteModelUtil`, mirroring `ExportAction`) or falls back to
  `toFullString()` JSON named `<name>.json` for anything else (the fallback Stephen asked for), builds the
  ZIP via `ZipUtil.createArchive`, and persists it via `StreamUtil.streamToData` (same size-cutoff logic as
  any upload) into a fixed `~/Exports` directory (mirrors `ChatUtil`'s `~/Notes/Summaries` convention, so
  exports don't reappear inside the gallery they're exporting). Rebuild = delete prior container + archive,
  then build fresh (mirrors `PageIndexUtil.createPageIndex`'s "replaces an existing index" semantics).
  **Real bug caught by the JUnit tests, not by inspection:** `StreamUtil.streamToData`'s `groupPath` parameter
  (not just `groupId`) feeds the factory's `ParameterList` — passing `null` there (since the group was already
  resolved by id) left the new `data.data` record's `name` field unset and failed schema validation
  (`\S` pattern) on insert. Fixed by passing the resolved export directory's actual path string.
  **Also caught by JUnit:** `assertEquals(a.get(FIELD), b.get(FIELD))` with two unqualified generic
  `<T> T get(String)` calls as both arguments resolves, in this codebase's JUnit4, to the deprecated
  `assertEquals(Object[], Object[])` overload instead of `assertEquals(Object,Object)` — a real
  `ClassCastException` at runtime, not merely a style nit. Extract to typed local variables first, don't
  inline two ambiguous generic calls into one `assertEquals`.
- `AccessPoint.exportGroup` (canUpdate-gated — derived artifact, mirrors `pageIndex()`/`vectorize()`) and
  `AccessPoint.findGroupExport` (canRead-gated) added, both live-verified via 4 new JUnit tests
  (`TestGroupExport`: extraction + JSON-fallback + rebuild-replaces-prior-archive + cross-user PBAC gate) —
  runs in the default suite, no LLM/embedding involved so no env-flag gate needed, all passing against the
  live DB.
- New `AccountManagerService7/.../rest/services/GroupExportService.java` (`@Path("/groupExport")`) — `POST
  /groupExport/{type}/{groupObjectId}` (build/rebuild), `GET .../{type}/{groupObjectId}` (status/metadata,
  404 with "POST .../export first" if none built yet — mirrors `ISO42001Service`'s PDF pattern), `GET
  .../{type}/{groupObjectId}/download` (byte-store-or-stream-reconstructed response with
  `Content-Disposition: attachment`).
- **Ux752:** `src/workflows/groupExport.js` (new — `exportGroup`/`buildGroupExport`/`checkGroupExport`/
  `downloadGroupExport`, mirroring `pageIndex.js`'s Dialog→REST→toast shape), wired into
  `src/views/list.js`'s toolbar (`getExportButtons`, added to `getActionButtonBar`) — an Export icon
  button (confirm dialog → `POST /groupExport/{type}/{groupObjectId}`, toasts item count) shown whenever
  a group's contents are being viewed, plus a Download icon button that appears once
  `GET /groupExport/{type}/{groupObjectId}` confirms an export already exists (checked lazily, cached per
  `type+groupObjectId` key so it doesn't refire every redraw); clicking Download opens
  `.../download` in a new tab (`Content-Disposition: attachment` — no client-side blob assembly needed,
  unlike the `exportPipeline.js`/JSZip precedent, since the server already builds and serves the archive).
- **Live-verified**: `npx vite build` clean; `npx vitest run` — 299 passed (the 1 failing suite,
  `dialog.test.js`, is pre-existing on unmodified `main`, confirmed via `git stash`, unrelated to this
  work); new `e2e/groupExport.spec.js` (`ensureSharedTestUser`, never admin) passes live against the real
  Tomcat + Vite stack — navigates into a group's list view, clicks Export, confirms the dialog, waits for
  the real "Export complete" toast (a genuine `POST` round-trip through `AccessPoint.exportGroup` →
  `GroupExportUtil` → persisted ZIP), then clicks Download and asserts the REST response is a real `200`
  with a `zip` content-type and `attachment` disposition.
- Two real, non-obvious things found and fixed while writing the e2e test (see KI-18 for the first —
  logged separately since it's a general Ux752 dialog issue, not specific to this feature):
  a Playwright `context.waitForEvent('response', filter)` armed *after* `Promise.all([waitForEvent('popup'), click()])`
  resolves can miss a fast response entirely — arm every listener before the triggering action, in the
  same `Promise.all`; and Chromium hands an `attachment`-disposition response straight to its download
  manager, after which `Network.getResponseBody` (and Playwright's `response.body()`) legitimately 404s —
  that's a browser mechanic, not a bug, and re-verifying the downloaded bytes isn't worth fighting it here
  since `TestGroupExport` (Objects7 JUnit) already verifies real ZIP entries/content server-side; the e2e
  test's job is proving the UI wiring (button → dialog → REST → toast → download button → REST), which the
  response status/headers check already does.
- **Second gallery surface covered (2026-07-11):** Stephen flagged that `views/list.js`'s toolbar isn't
  the only gallery entry point — `page.imageGallery()` (`src/core/pageClient.js`, opened via the
  `photo_library` button on `olio.charPerson` views, `src/views/object.js:1208`) is a separate pop-in
  dialog (character portrait gallery) that doesn't go through `list.js` at all. Added three raw REST
  helpers directly in `pageClient.js` (`checkGroupExportStatus`/`buildGroupExportRaw`/
  `downloadGroupExportRaw` — NOT imported from `workflows/groupExport.js`, since workflows import
  `page`/`am7client` from `pageClient.js` and importing back would cycle), resolved the gallery's
  backing group's `objectId` (the REST contract is objectId-keyed; `imageGallery` otherwise only ever
  had the numeric `id`), and replaced the dialog's static `actions` array with a reactive
  `actions: { view: buildDialogActions }` (confirmed via `dialogCore.js` lines 116-123 that `actions`
  supports the same `{view: fn}` component form as `content`) so the Download button appears
  immediately after Export completes, without closing/reopening the dialog.
  Live-verified: new `e2e/charGalleryExport.spec.js` (`ensureSharedTestUser`, never admin) — creates a
  minimal `olio.charPerson` (no portrait, so `imageGallery` falls back to `~/Gallery`) plus one real
  image in `~/Gallery`, opens the character view, clicks `photo_library`, confirms the Export button
  inside the gallery dialog, clicks it, waits for the real "Export complete" toast (genuine `POST
  /groupExport/data.data/{groupObjectId}` round-trip), confirms the Download button then appears, clicks
  it, and asserts the REST response is a real `200` with `zip` content-type and `attachment` disposition
  — passes twice in a row against the live Tomcat + Vite stack.
  Locator gotcha found here, not present in the `list.js` version: the dialog renders as a sibling of
  `<main>`, not nested inside it (confirmed via Playwright's accessibility snapshot) — scoping locators
  to `page.getByRole('main')` (the pattern `groupExport.spec.js` used to dodge a duplicate-DOM quirk)
  finds nothing here. Scope to `page.getByRole('dialog')` instead for anything inside the pop-in; the
  "Export complete" toast itself isn't inside the dialog either, so it's asserted unscoped.
  KI-18's backdrop-intercepts-clicks issue did not reproduce for this dialog's own Export/Download
  buttons (plain, unforced clicks worked) — consistent with KI-18 being specifically about a
  `Dialog.confirm` sub-dialog stacked on top of another already-open dialog, not a single dialog's own
  action-bar buttons.

### KI-18. `am7-dialog` primary-button clicks can be intercepted by the dialog's own backdrop — FIXED ✅ (2026-07-13)
Found writing `e2e/groupExport.spec.js`: clicking a dialog's primary button (`.am7-dialog-btn-primary`)
via Playwright fails actionability with *"button ... from `<div class="am7-dialog-backdrop am7-animate-in">`
subtree intercepts pointer events"* — not a transient animation-timing flake, it persists for a full 60s
retry window regardless of viewport/scroll state. The dialog renders visually correct (confirmed via
screenshot — title, message, Cancel/Export buttons all in the expected place with no visible overlap), so
this is specifically a **pointer-events/z-index/stacking-context mismatch between the backdrop and its own
button**, not a layout bug — something in the backdrop's subtree (possibly a click-outside-to-close
overlay layer, or the `am7-animate-in` transform/transition class leaving a stale hit-test region) sits
above the button in the browser's actual hit-testing order even though the button paints on top. Worked
around in the e2e test with `.click({ force: true })`; a real user might or might not hit this depending on
exact cursor position within the button's bounds — unverified whether this affects real usage or is a
Playwright-only artifact (e.g. of headless rendering not running CSS transitions), so treat as **investigate
first, don't assume force-click is required for humans too**. **Fix direction:** inspect `dialogCore.js`'s
backdrop/button DOM structure and CSS (`am7-dialog-backdrop`, `am7-animate-in`, `am7-dialog-btn-primary`)
for a `pointer-events` or `z-index` rule that only takes effect post-animation-class-application; reproduce
with a real browser + devtools element-picker at the button's coordinates to see what's actually on top.
Possibly related to the broader KI-13 cross-view consistency umbrella (dialog usage may have drifted
inconsistent across call sites the same way sliders did in KI-16) — or a standalone dialogCore.js bug.

**Investigated per "don't assume force-click is required for humans too," and it turned out to be a real,
non-CSS bug — confirmed, not assumed:** `views/list.js`'s `renderContent()` (used by every `/list/...`
route) redundantly rendered its own `page.components.dialog.loadDialogs()` + `page.loadToast()`, in
addition to `router.js`'s global `OverlayGuard`, which already renders both for every route. Result: on
list routes specifically, **two live, pixel-identical `.am7-dialog-backdrop` copies** existed
simultaneously whenever a dialog was open — one nested inside `<main>` (from `renderContent()`), one a
sibling of it (from `OverlayGuard`). Confirmed via `document.elementFromPoint()` at the real button
coordinates: `backdropCount:2`, and the hit-test resolved to the *other* (outside-`<main>`) copy's
button, not the one a `page.getByRole('main')`-scoped locator finds — a structural duplicate-render bug,
not a CSS-animation-timing artifact.

**Fixed:** `views/list.js` `renderContent()` no longer double-mounts the dialog/toast overlay; the
embedded/picker gating check was also fixed to read the internal `pickerMode`/`embeddedMode` state (not
only `vnode.attrs`), since `components/picker.js`'s dedicated list instance calls `renderContent()`
directly and bypasses `vnode.attrs` entirely. Removed the `{force:true}` workaround from
`e2e/groupExport.spec.js` (scoped its locators to `page.getByRole('dialog')`, matching KI-19's
established pattern) — the plain, unforced click now passes. Regression-checked `list.spec.js`/
`listNavigation.spec.js`/`breadcrumb*.spec.js` against unmodified `main` to confirm two pre-existing,
unrelated flakes (a `.../Favorites` console-error flake and a carousel/pagination bug) reproduce
identically there and aren't caused by this fix.

### KI-19. `uri`/object-link field: broken URI + wrong tab placement — FIXED ✅ (2026-07-11; follow-up closed 2026-07-23, Stephen)
Stephen flagged, while checking KI-17's `data.groupExport` records: the generic `uri` field (added to
`system.primaryKey` — every model inherits it — rendered via `formFieldRenderers.js`'s `object-link`
format: a link + a `file_json` print icon) showed up **directly on the object's main/default tab**
instead of tucked into the "Info" sub-tab like every other model, and the link itself was broken two
ways: (a) the built URI duplicated `/rest` (`client.base()` already returns `.../rest` — see
`am7client.js`'s `sBase = applicationPath + "/rest"` — so appending another `/rest/model/...` produced
`.../rest/rest/model/...`), and (b) it pointed at the default minimal-field stub instead of `/full`
(the fully-populated record — see `model-api.md`'s field-projection rules).

**Root cause of the tab-placement bug:** `data.groupExport` (added for KI-17) had **zero** entries in
`AccountManagerUx752/src/core/modelDef.js` or `formDef.js` — every other model in the schema maps its
`uri`/`urn`/`objectId`/date fields to a named Info sub-form (`groupinfo`/`groupdateinfo`/`dateinfo`,
looked up via `am7model.forms[type.split('.').pop()]` in `model.js:734`); with no `forms.groupExport`
entry at all, every field — including `uri` — fell onto a single unstructured tab.

**Fixed:**
- `AccountManagerUx752/src/components/formFieldRenderers.js` (`renderers["object-link"]`) — corrected the
  URI to `client.base() + "/model/" + modelKey + "/" + objectId + "/full"` (no more double `/rest`, now
  requests the full record). This is the shared renderer for every model's `uri` field, not just
  `data.groupExport`'s — the fix applies everywhere the link is used.
- `AccountManagerUx752/src/core/modelDef.js` — added the missing `data.groupExport` schema entry
  (mirrors the real model at `AccountManagerObjects7/.../models/data/groupExportModel.json`: inherits
  `data.directory` + `common.dateTime`; fields `sourceGroup`/`archive`/`itemCount`/`generatedDate`).
- `AccountManagerUx752/src/core/formDef.js` — added `forms.groupExport` (label "Export") with
  `sourceGroup`/`archive`/`itemCount`/`generatedDate` on the main tab and `forms: ["groupdateinfo"]` for
  the Info sub-tab (same pattern `forms.data` already uses), so `uri`/`urn`/`objectId`/`organizationPath`/
  the three dates/`groupPath` land in Info like everywhere else.
- **Real bug caught while fixing this, not by inspection:** originally gave `sourceGroup`/`archive` their
  own `format: "object-link"` too (they're foreign single-model fields, seemed like a natural fit for a
  "here's a link to the referenced record" affordance) — live-tested and found the renderer resolves
  `ctx.useEntity || ctx.entity` to the **containing** record for these fields, not the field's own foreign
  value, so both fields rendered a link/label pointing back at the groupExport container itself (visible
  proof: both showed the same href and the same label, the container's own name). **`object-link` is only
  correct for a field bound to the record's own identity (like the top-level `uri` field), not for
  arbitrary nested foreign-model fields** — reverted `sourceGroup`/`archive` to the default foreign-field
  renderer (no custom format).
- **Known follow-up, not fixed here (logged, not silently dropped):** the default renderer for a foreign
  single-`model` field with no custom format just stringifies the object, so `sourceGroup`/`archive` on
  `data.groupExport`'s main tab currently display literally `[object Object]` in a disabled textbox —
  functionally harmless (the fields are read-only anyway) but not informative. A real fix needs either a
  small dedicated renderer (name + link, without the `object-link` bug above) or reuse of whatever
  read-only "foreign record summary" pattern (if any) exists elsewhere in Ux752 — not investigated further
  here since it wasn't the reported issue.
- **Live-verified:** new `e2e/objectLinkFix.spec.js` (`ensureSharedTestUser`, never admin) — builds a real
  export via `POST /groupExport/data.data/{groupObjectId}`, navigates to the resulting
  `data.groupExport` record's view page, confirms the main/"Export" tab does **not** carry the `uri` link,
  clicks the "Info" tab, confirms the link is there, and asserts its `href` has no `/rest/rest` and ends in
  `/full`. Locators had to be scoped with the `:visible` pseudo-class, not just `page.getByRole('main')` —
  this app mounts a second, offscreen/hidden copy of the DOM (the same pre-existing quirk noted in
  `e2e/groupExport.spec.js`), and the hidden copy matched the plain locator too, producing a false failure
  before the `:visible` scoping was added.
- `npx vite build` clean; `npx vitest run` — 299 passed (same 1 pre-existing unrelated `dialog.test.js`
  failure as KI-17, confirmed unrelated via `git stash` there).

**Follow-up fixed (2026-07-23, Stephen requested):** the known-follow-up `[object Object]` display
noted above is resolved. `components/formFieldRenderers.js` gained `renderers["foreign-summary"]` —
reads the field's own value via `ctx.defVal` (the same accessor every other field renderer uses),
not `ctx.entity`/`ctx.useEntity` (the containing record — `object-link`'s bug), and renders a
name+link (falling back to `objectId` as the label when the foreign record has no `name`, and a
`(none)` placeholder when the field is empty) instead of stringifying the object. `core/formDef.js`'s
`forms.groupExport` now sets `format: "foreign-summary"` on both `sourceGroup` and `archive`.
**Verified:** new `src/test/foreignSummaryRenderer.test.js` (3 tests, real Mithril vnode inspection,
not source-text greps) — asserts the link/label are built from the field's own foreign value, not the
container's; the objectId-fallback label; and the empty-value placeholder. Confirmed as a genuine
regression guard for the exact KI-19 bug class: temporarily swapped the renderer's `ctx.defVal` back
to `ctx.useEntity || ctx.entity`, reran — 2/3 failed exactly as predicted (link pointed at the
container's `objectId`/model instead of the field's own), restored, reran — 3/3 pass. Full suite:
`npx vitest run` — 323/323 individual tests pass (only the same pre-existing, unrelated
`dialog.test.js` cross-file unhandled-rejection flake noted above, confirmed via prior `git stash`
checks elsewhere in this doc). `npx vite build` — clean.

### KI-20. Deleting a stream-backed `data.data` never deletes the underlying file(s) — FEATURE REQUEST (2026-07-11, Stephen)

Add a gated system property (`resource.properties` for test/console, `web.xml` context-param for the
backend — mirroring the existing `test.db.reset`/`database.dropColumns` opt-in pattern) that, when
enabled, deletes the physical on-disk file(s) backing a `data.data`'s stream when that record is
deleted — including any currently-"unboxed" (decrypted) copy, not just the encrypted `.box` file.

**Grounding research (file:line):**

- **Where the bytes actually live:** despite the model name, there is no `data.stream_segment` DB
  table — `data.streamSegment` is declared `"ephemeral": true`
  (`AccountManagerObjects7/.../models/data/streamSegmentModel.json:3`) with custom
  `StreamSegmentReader`/`Writer`/`Search` IO classes, and `SchemaUtil.java:206` skips ephemeral models
  when generating DB tables. The real bytes are one file per stream, written by
  `StreamSegmentWriter.writeFileSegment` (`.../io/stream/StreamSegmentWriter.java:126-161`) to a path
  from `StreamSegmentUtil.getFileStreamPath(stream)` (`.../io/stream/StreamSegmentUtil.java:133-201`,
  pattern `IOFactory.DEFAULT_FILE_BASE/.streams/<org>/<groupId>/<objectId><ext>`), cached onto the
  stream's (encrypted) `streamSource` field.
- **What "unboxed" means (not `VaultService.unvaultField` — a distinct, stream-file-specific concept):**
  `StreamUtil.boxStream`/`unboxStream` (`.../util/StreamUtil.java:201-270`, `rebox` at 272-326) encrypt/
  decrypt the **entire physical stream file in place**: `boxStream` deletes the plaintext and leaves only
  `<path>.box`; `unboxStream` writes the plaintext back out to `<path>` (no `.box`) alongside it.
  `isStreamUnboxed`/`unboxedMap` (lines 126-147) track which streams currently have a live plaintext
  copy on disk. Cleanup already exists but is **manual/opt-in only**: `clearUnboxedStream` (162-197,
  single stream) and `clearAllUnboxedStreams` (162-180, sweeps the whole `.streams/` tree via
  `DirectoryUtil` deleting any non-`.box` file) — normal upload (`streamToData`, lines 450-546) calls
  `boxStream` + `clearUnboxedStream` right after writing (530-533), so the plaintext copy is
  conventionally short-lived, but **nothing forces that**, and **nothing ties either the `.box` file or
  a lingering unboxed copy to record deletion**.
- **What delete does today — confirmed it touches neither the `data.stream` row nor any file:**
  `AccessPoint.delete(...)` (`AccountManagerObjects7/.../client/AccessPoint.java:320-396`) →
  `RecordUtil.deleteRecord` (`.../util/RecordUtil.java:744-759`) → `DBWriter.delete`
  (`.../io/db/DBWriter.java:101-144`) deletes only the `data.data` row itself; the foreign-key cascade
  path (`StatementUtil.getForeignDeleteTemplate`, gated by `deleteForeignReferences`, default `false`,
  never set `true` anywhere in the codebase) only nulls/cascades **other** tables' FKs pointing *at* the
  deleted row — it does not follow the deleted row's *own* FK (`data.data.stream` → `data.stream`), a
  gap `StatementUtil.java:104`'s own comment acknowledges ("there's the possibility that orphans would
  be left"). Even if the `data.stream` row itself were deleted, `StreamSegmentWriter.delete(...)`
  (`.../io/stream/StreamSegmentWriter.java:79-82`) is a hard-coded no-op (`// TODO`) — there is currently
  **no code path anywhere that deletes the on-disk file**, boxed, unboxed, or otherwise.

  **Design note (Stephen, 2026-07-11): this non-cascading behavior is intentional, not a gap in
  general.** Deleting a container (a group, or any object with children/contained objects) has always
  been by design a delete of *only that object* — it does not recursively delete the group's contents.
  A separate **orphan cleanup process** is responsible for finding and deleting objects that have been
  abandoned by their parent/container and reaping them independently, on its own schedule, rather than
  as a synchronous side effect of the parent's delete. KI-20's ask is narrower than "make delete
  cascade": it's specifically about the *physical file* backing a stream having no cleanup path at all
  today, not the DB-row orphan case, which the existing orphan-cleanup process already covers by design.
  Any implementation of KI-20 should plug into that same orphan-cleanup rhythm (or at minimum not
  contradict it) rather than introducing ad hoc synchronous cascade-on-delete behavior — see KI-21 for
  the bigger architectural question this raises for an enterprise deployment.
- **Precedent for the gated property (mirror this exactly):** test/console side —
  `test.db.reset`/`db.schema.dropColumns` in
  `AccountManagerObjects7/src/test/resources/resource.properties:5,7`, read via
  `Boolean.parseBoolean(testProperties.getProperty(...))` in
  `AccountManagerObjects7/.../tests/BaseTest.java:88,135`. Backend side — `database.dropColumns`
  (`AccountManagerService7/src/main/webapp/WEB-INF/web.xml:47-49`) and `vector.enabled`
  (lines 163-165) both read via `context.getInitParameter(...)` in
  `RestServiceEventListener.java:214,240` (the latter using a `parseBoolean(str, default)` helper that
  supports a non-false default, worth reusing if this property should default to a specific value); the
  existing `stream.cutoff` param (web.xml:57-59, read at `RestServiceEventListener.java:198-201` via
  `StreamUtil.setStreamCutoff`) is the closest existing precedent for a *stream-specific* config knob
  and the natural place to add the new one alongside it.

**Scope note:** genuinely new behavior (a delete-time hook wiring `data.data` deletion to
`StreamUtil`'s existing box/unbox-aware file paths, plus the new gated property on both the test/console
and backend config surfaces) — not a small patch, and the flag should very likely default to **off**
given `deleteForeignReferences`'s existing default and the orphan-file risk of getting this wrong
(deleting a file a *different* still-live record's stream also points at, if streams are ever shared —
not confirmed either way here, worth checking before implementing). Filed here per the tracker's own
header for scoping/sequencing later, not committed to a timeline.

### KI-21. Soft delete — DESIGN NOTE / open architectural question (2026-07-11, Stephen)

Raised while writing KI-20: today's delete model — a container's delete only removes that one record,
with a separate orphan-cleanup process reaping abandoned children independently — is a deliberate,
long-standing design choice, not an oversight (see the design note inside KI-20). It works well for the
"reap what's abandoned, eventually" model. But **an enterprise deployment may need an actual soft-delete
concept** (mark-as-deleted with a retention/undo window, audit trail of who deleted what and when,
exclusion from normal queries without physical removal, eventual hard-delete or archive after a
retention period) — and Stephen was explicit that this would be **an entirely new concept**, not an
extension of the existing hard-delete-plus-orphan-cleanup model.

**Not researched or scoped here** — no grounding file:line citations yet, deliberately, since this is
architecture-level and needs a real design pass, not a patch. Things a future design pass should
resolve before any implementation:
- Where the "deleted" flag/timestamp would live — a field on `common.base`/`system.primaryKey` (every
  model), or an opt-in mixin model (`common.softDeleteExt` or similar) the way `data.journalExt`/
  `crypto.vaultExt` are opt-in today?
- How PBAC/`AccessPoint` and the query layer (`Query`/`QueryPlan`/`ISearch`) treat soft-deleted records
  by default — excluded from every query unless explicitly asked for (an `includeDeleted` query flag),
  mirroring how `data.directory`-derived queries already require an explicit `organizationId` condition?
- Interaction with the existing orphan-cleanup process (KI-20's design note) — does orphan cleanup
  soft-delete first and hard-delete later, or are they two independent mechanisms?
- Interaction with KI-20's stream-file cleanup — a soft-deleted `data.data` almost certainly should
  *not* have its stream file deleted yet (defeats "undo"), so KI-20's file-cleanup hook would need to
  fire at hard-delete/retention-expiry time, not at soft-delete time, if both land.
- Whether this is global (every model) or scoped to specific high-value domains first (e.g. `data.*`,
  `identity.*`) given "entirely new concept" implies real schema/migration cost across the whole model
  set.

**Scope note:** explicitly filed as a design question, not a committed feature or even a scoped feature
request yet — per the tracker's own header, this is here so the question doesn't get lost, not because
an implementation approach has been chosen.

## Service7 — Media serving (2026-07-13, found while investigating the group-export OOM fix)

### KI-22. `MediaUtil.writeBinaryData` buffers the entire file in memory before writing the response — OPEN

Stephen asked, while an OOM-on-large-group-export fix was in progress (KI-17 follow-up,
`GroupExportUtil`/`ZipUtil`), whether the same "buffer everything, then write" shape exists in
`MediaUtil` — it does, in the generic media/download-serving path used by images, thumbnails, and any
`data.data` content served back over HTTP.

**Where:** `AccountManagerService7/src/main/java/org/cote/accountmanager/util/MediaUtil.java`,
`writeBinaryData(...)`, lines 332-397. For a stream-backed record it calls
`StreamSegmentUtil.streamToEnd(streamId, 0, 0)` (line 342) — passing `len=0` tells the underlying
`readFileSegment` to read to end-of-file into one `ByteArrayOutputStream`/`byte[]` in a single read
(`StreamSegmentUtil.java:50-80`) — and for an inline record, `ByteModelUtil.getValue(data)` (line 345).
Either way the full content lands in one `byte[] value`, optionally gets base64-re-encoded whole
(`BinaryUtil.toBase64(value)`, line 352, if `options.isEncodeData()`), then is written in one shot:
`response.setContentLength(value.length); response.getOutputStream().write(value);` (lines 395-396).
For a large stream-backed file (video, big document, big export download) this holds the entire file
in memory at once — the same OOM shape as the group-export bug, just in the generic media-serving path
rather than the export-building path.

**A streaming primitive already exists to fix this**, added as part of the KI-17 OOM follow-up:
`StreamSegmentUtil.streamToOutput(String streamId, OutputStream out, int chunkSize)` — pages through
the file `chunkSize` bytes at a time, writing each chunk straight to a caller-supplied `OutputStream`,
so at most one chunk is resident in memory regardless of total stream size (see its doc comment in
`StreamSegmentUtil.java` for the exact rationale, same file as `streamToEnd`).

**Fix direction (not implemented here — judged a significant-enough change to log rather than
drive-by fix per Stephen's instruction):**
- Swap `streamToEnd(...)` for `streamToOutput(streamId, response.getOutputStream(), chunkSize)` on the
  stream-backed branch, so bytes flow straight to the servlet response instead of through an
  intermediate full-size `byte[]`.
- `response.setContentLength(value.length)` currently relies on already having read the whole array to
  know its size. True streaming needs either (a) a cheap way to get the stream's byte size up front
  without reading it (check whether `data.stream` or the backing file exposes a size/length without a
  full read — e.g. `Files.size()` on the path from `StreamSegmentUtil.getFileStreamPath`), or (b) skip
  `setContentLength` entirely and let the servlet container fall back to chunked transfer encoding —
  the simpler option, but confirm no caller depends on `Content-Length` being present (e.g. a client
  progress bar, or range requests — check whether this path or a sibling one supports HTTP range/partial
  content before assuming it's safe to drop).
- `options.isEncodeData()` (base64) and `options.isUseTemplate()` (HTML-template wrapping, the DWAC
  path) both currently assume a full in-memory buffer — a real streaming base64 encoder exists in the
  JDK (`Base64.getEncoder().wrap(OutputStream)`) so that branch is fixable the same way, but the
  template-wrapping branch string-replaces content into a text template and is presumably only ever
  used for small text content, not large binary media — worth confirming that assumption (or gating
  streaming mode off when a template is requested) rather than assuming it needs the same treatment.
- The inline (`ByteModelUtil.getValue`) branch is lower priority: inline storage only happens for
  content under `StreamUtil`'s size cutoff (default 1MB per KI-17's grounding notes), so it's already
  bounded and not the source of the >1GB-scale OOM risk — the stream-backed branch is what matters.
- Needs a real live test (not just code inspection) proving a large stream-backed download completes
  without OOM and with byte-for-byte correct content (checksum against the source) — mirroring the kind
  of test the KI-17 OOM follow-up used for `GroupExportUtil`/`ZipUtil`.

**Scope note:** touches a generic, widely-used serving path (images/thumbnails/any download) with
several option-interaction edge cases (`isEncodeData`, `isUseTemplate`, thumbnail vs. full content,
possible range-request support elsewhere) and needs a genuine large-payload test to verify — filed here
per the tracker's own header for scoping/sequencing later, not committed to a timeline in this pass.

**Status:** FIXED ✅ (2026-07-13) — see below.

`writeBinaryData`'s stream-backed branch now calls `StreamSegmentUtil.streamToOutput(streamId,
response.getOutputStream(), MEDIA_STREAM_CHUNK_SIZE)` directly instead of `streamToEnd(...)`, so at
most one 1MB chunk is resident at a time. Content-Length is set up front via
`StreamSegmentUtil.getFileStreamSize(stream)` (a cheap `FileChannel.size()` call, no read of the file
content) when it returns a positive size; otherwise the container falls back to chunked transfer
encoding — no HTTP range/partial-content support existed on this path before or after this change, so
nothing regressed there. Per the fix-direction notes above, `isEncodeData()` (base64) and
`isUseTemplate()` requests still fall through to the original buffered `streamToEnd(...)` +
`byte[]` path unchanged — both are bounded/small-content use cases, not the >1GB-scale risk this
issue was about, and streaming-safe base64/template rewrites are deferred rather than drive-by'd here.
Real end-to-end JUnit coverage (`AccountManagerService7`, `TestMediaUtilStreaming`) exercises
`MediaUtil.writeBinaryData` directly against a live-DB stream-backed fixture spanning multiple chunks
and asserts byte-for-byte content via checksum, plus a regression case proving the small/inline and
`isEncodeData`/`isUseTemplate` branches are unaffected.

## Objects7 — Vault/crypto (2026-07-13, found while verifying KI-22's fix doesn't route through another buffer-everything path)

### KI-23. `StreamUtil.unboxStream`/`boxStream` decrypt or encrypt an entire boxed stream file into one `byte[]` in memory — OPEN

While confirming that KI-22's fix (`StreamSegmentUtil.streamToOutput`) doesn't itself hit a hidden
buffer-everything path, traced what `streamToOutput` calls before paging chunks:
`StreamUtil.unboxStream(stream, false)` (`StreamSegmentUtil.java:95`, and identically at line 55 in the
pre-existing `streamToEnd`). `unboxStream` is a cheap no-op in the common case — it returns immediately
if the stream isn't `StreamEnumType.FILE`, or if `isStreamUnboxed(stream)` says the plaintext file
already exists on disk (`StreamUtil.java:126-147`, backed by an in-memory `unboxedMap` cache after the
first check). But when a stream's plaintext file does NOT yet exist and only the encrypted `.box` file
does — i.e. the very first read after the file was boxed (encrypted at rest) — it falls into
`rebox(stream, f2, path, false)` (`StreamUtil.java:269`), which does:

```java
// StreamUtil.java:307-313
byte[] eval = new byte[0];
if(enc) {
    eval = CryptoUtil.encipher(key, fileHandleToBytes(f1));
} else {
    eval = CryptoUtil.decipher(key, fileHandleToBytes(f1));
}
```

`fileHandleToBytes(File)` (`StreamUtil.java:96-112`) reads the entire file into one
`ByteArrayOutputStream`/`byte[]` via `copyStream(FileInputStream, baos)`, `CryptoUtil.decipher`/
`encipher` (`CryptoUtil.java:206-234`) then run byte[]-in/byte[]-out over the whole thing, and the
result is written back out whole. Same OOM shape as KI-17/KI-22, one layer deeper: a large boxed stream
file being unboxed for the first time holds two full copies of the file in memory at once (ciphertext +
plaintext `byte[]`), on top of whatever `CryptoUtil` allocates internally for the cipher operation.

**This is pre-existing and NOT a regression from the KI-22 fix** — both the old `streamToEnd` and the
new `streamToOutput` call the identical `unboxStream(stream, false)` line before reading, so exposure is
unchanged either way.

**Why not drive-by fixed here:** `CryptoUtil` has no streaming cipher primitives at all (`encipher`/
`decipher` are exclusively `byte[] -> byte[]`, confirmed by grep — no `CipherInputStream`/
`CipherOutputStream` usage anywhere in the class). A correct fix means adding genuine streaming
cipher support (`CipherOutputStream`/`CipherInputStream` chained to `FileInputStream`/`FileOutputStream`)
to security-sensitive vault/crypto code — IV handling, auth-tag placement for authenticated modes, and
chunk-boundary correctness all need care and dedicated crypto-focused tests, not a quick swap. Matches
the same judgment call already made for KI-22 (log significant, security/crypto-adjacent changes rather
than drive-by fixing them).

**Correction — this is NOT theoretical, it fires on every real upload.** An initial grep for
`StreamUtil.boxStream(...)` (dotted call form) found only test callers and this doc originally
(wrongly) called it a test-only exposure. Re-checked by actually running the KI-22 regression test
against a live H2-backed instance: creating a stream-backed file via `StreamUtil.streamToData(...)` —
the same entry point real uploads use — logs `Boxing ./am7/.streams/.../<id>.a.box ...` and deletes the
plaintext file every time. The call site is `StreamUtil.java:531`, inside `streamToData` itself:
`boxStream(streamRec, false); clearUnboxedStream(streamRec);` — an undotted same-class call the first
grep missed. So **every** stream-backed upload is boxed (encrypted at rest) immediately, and the
*first* read after upload always takes the `rebox()`/`fileHandleToBytes` full-buffer path described
above before any chunked reading can begin — confirmed directly: the KI-22 regression test below hit a
`FileNotFoundException` on the plaintext path until `unboxStream`'s rebox ran.

**Consequence for the KI-22 fix above:** `MediaUtil`'s new `streamToOutput` call only pages the file in
chunks once the plaintext copy already exists on disk. For a file's first read after upload,
`unboxStream` (called at the top of both `streamToEnd` and `streamToOutput`, unchanged either way) still
buffers the whole file once during unboxing before any chunking helps. The KI-22 fix is real and
correct for what it targets — the read-time serving path — but does NOT close the full OOM risk for a
stream-backed file's first read; that gap is this issue, one layer down.

**Scope note:** filed for scoping/sequencing later, not committed to a timeline in this pass. Given this
fires on every upload rather than an edge case, this should be prioritized above where it might otherwise
sit on the backlog.

**Status:** FIXED ✅ (2026-07-13) — see below.

`StreamUtil.rebox()` (`StreamUtil.java`, the shared method behind both `boxStream` and `unboxStream`) no
longer calls `fileHandleToBytes(f1)` to pull the whole source file into one `byte[]` before handing it to
`CryptoUtil.encipher`/`decipher`. It now opens a `FileInputStream`/`FileOutputStream` pair on the source
and destination paths and drives them through two new methods on `CryptoUtil`:
`decipherStream(CryptoBean, InputStream, OutputStream)` and `encipherStream(CryptoBean, InputStream,
OutputStream)`. Both wrap the exact same already-initialized `Cipher` that `CryptoFactory.getDecrypt/
EncryptCipherKey()` already produces for the byte[] `decipher()`/`encipher()` methods — via
`CipherInputStream`/`CipherOutputStream`, the JDK's own streaming primitives for a `Cipher` — so this is
not a new crypto implementation, just driving the existing cipher a chunk at a time instead of calling
`doFinal()` on a whole-file buffer. Confirmed via `CryptoFactory.getCipherKey()` that the stream/file
cipher path always uses a symmetric secret key + `IvParameterSpec` (not the asymmetric EC/IES branch,
which is for small field-level values elsewhere), so this is an ordinary block-cipher stream, well within
what `CipherInputStream`/`CipherOutputStream` are designed for.

Real test coverage: `TestStreamEncryption#TestStreamEncryptionLargeRoundTrip`
(`AccountManagerObjects7`) uploads a ~3MB stream-backed fixture spanning multiple 1MB
`StreamSegmentUtil` chunks (confirming it gets boxed immediately per the finding above), force-unboxes
it through the new `CipherInputStream` path, and asserts byte-for-byte + SHA-256 checksum equality
against the original content — then re-boxes (streaming encipher) and re-unboxes (streaming decipher)
a second time to prove both directions of the new streaming path, not just one. `TestMediaUtilStreaming`
(`AccountManagerService7`, from the KI-22 fix) independently exercises the same code path end-to-end
through `MediaUtil.writeBinaryData`'s first read after upload. Pre-existing `TestGroupExport` and
`TestStreamEncryption` (original methods) suites re-ran clean against the change (7/7 passing) —
confirming the KI-17 export path and existing box/unbox behavior are unaffected.

### KI-62. Opening the picture gallery for a character with NO pictures lands on `~/Data` — OPEN (2026-08-10, Stephen)

Open the picture gallery for a charPerson that has no images yet and the browser defaults to `~/Data`
instead of the character's own gallery location (or an empty view of it). The user then has to
navigate to where the images would go, and there is nothing telling them where that is.

**Not diagnosed — pointers only, no cause claimed.** The inline gallery renderer
(`formFieldRenderers.js:567`, `renderers.gallery`) simply returns `"No images"` when the list is
empty, so it is not the source of a path default; the `~/Data` fallback is coming from whatever opens
the gallery BROWSER. The only literal `~/Data` defaults found in `Ux752/src` are
`sdConfig.js:96` and `:121` (`groupPath || "~/Data/.preferences"`), which are for SD preference
storage and look unrelated — mentioned so the next person does not re-find them and assume.

Related: KI-63 and KI-34/KI-61 — where a character's images *should* live is exactly the unresolved
question those entries are about, so fixing the empty-gallery default probably wants to wait on the
storage-location decision rather than hardcode another path.

### KI-63. PictureBook character images are created under Olio and are not compartmentalized to the book — CLOSED 2026-11-14 by construction (§24 I-9, ledger §6.C 305; opened 2026-08-10, Stephen)

Character images generated for a picture book land in the **Olio world's** storage
(`{world.gallery.path}/Characters/{name}` — see `SDUtil.resolveCharacterImagePath`), not under the
book. They should be compartmentalized to the picture book that produced them.

This is the same knot as KI-34 (two same-named characters share one world-wide group) and KI-61 (my
attempt to scope the path to the character's own group broke reimage, because the writer is the Olio
user and the character's group is in the acting user's home). Those two entries state the constraint
that any fix must satisfy: a collision-free location **and** one the writing principal is authorized
to create in.

**Stephen's proposed direction (2026-08-10) — a world per picture book:**

> *"I'm almost wondering if it's easier to make a new 'world' for the picture book and then use that
> reference as it will allow everything to be in contextually appropriate locations without having to
> custom handle it, and thereby make a world specific to a picturebook."*

Worth taking seriously, because it dissolves the KI-61 dilemma rather than working around it. A
book-scoped world would give:
- **contextual location for free** — characters, apparel, wearables, qualities, narratives, gallery
  all land in that world's own directories, which is what the Olio machinery already does; no
  PictureBook-specific path handling to maintain;
- **collision-free by construction** — two books are two worlds, so two "Jideon"s never share storage,
  which is KI-34 without a special case;
- **a principal that matches the tree** — the Olio user owns the world it creates in, so the
  create-authorization failure in KI-61 does not arise;
- **deletion that actually cleans up** — dropping a book becomes dropping its world, which is relevant
  to KI-32 (`reset()`'s non-recursive delete) and to KI-60's delete-then-recreate repro.

Open questions for whoever picks this up (not answered here): what the per-book world costs to create
(the universe seed is the expensive part, and a world sharing an existing universe should be cheap —
verify, do not assume); whether the shared colour/word libraries stay on the universe so
`ApparelUtil`'s complementary-colour lookup keeps working (KI-35's note says that sharing is the
reason apparel is Olio-owned in the first place); and what happens to books that already exist.

Related: KI-34, KI-61, KI-32, KI-60, KI-62.

**2026-11-14 CLOSED by construction (§24 I-9, ledger §6.C 305).** Stephen's world-per-book direction above is what PictureBook 2/V3
built: every `olio.pb.book` owns a world at `/Olio/Universes/Books/Worlds/<slug>` (`PbOlioContextUtil`, slug pattern
`^[a-z0-9][a-z0-9._-]{0,63}$`), so a book's characters, gallery and narratives land under that world and two books never share
storage — the collision-free, principal-matching location KI-34 / KI-61 asked for, with no PictureBook-specific path handling.
`SDUtil.resolveCharacterImagePath` prefers the character's `imageGalleryPath` attribute (`SDUtil.ATTR_IMAGE_GALLERY_PATH`) and only
then the context world's gallery. Re-verified today: `TestPictureBookImageGalleryPath` (Objects7, am7db) creates two same-named
"Kestrel Vane" characters in two books and resolves them to two distinct per-book galleries
(`…/Worlds/issue4-imgpath-a-…/Gallery/Characters/Kestrel Vane` vs `…/issue4-imgpath-b-…/…`, even through the wrong context):
`Tests run: 1, Failures: 0, Errors: 0` (`scratch/post10-3/98-i9-ki63-gallery.log:131`, galleries at `:120` / `:125`). Of the open
questions above: the per-book world shares the org's `Books` universe, so the seed is paid once per organization, not per book; the
colour/word libraries stay on the universe; pre-world (PB1) books are KI-91 Q1's call. Ad-hoc (non-book) reimages are KI-80, which
stays open.

### KI-61. I broke character reimage by "fixing" KI-34 — REVERTED ✅ (2026-08-10, Stephen)

```
PathUtil - Not authorized to create auth.group of type (DATA) node François Touvier
  with parent #3535 in path /home/steve/Data/PictureBooks/catatone 3/Characters/François Touvier/Gallery
```

**Character reimage was working. I changed it for a backlog item nobody had reported, and broke it.**

`SDUtil.generateSDImages`/`generateSDFigurines` call
`createPersonImage(octx.getOlioUser(), per, path, …)` — the principal is the **Olio user**. My KI-34
change moved `path` from `{world.gallery.path}/Characters/{name}` (inside the Olio world, where the
Olio user has create rights) to the character's own `groupPath + "/" + name + "/Gallery"`, which for a
PictureBook character sits inside the **acting user's home**. I changed the storage location without
changing the principal that writes there, so `makePath`'s create-authorization check refused it and
reimage stopped producing images.

**Reverted** to the original world-gallery path. `resolveCharacterImagePath` remains as a single seam
with the constraint documented at the top, so the next attempt does not rediscover it the hard way.

**What any real KI-34 fix must satisfy — BOTH, not either:**
1. a collision-free location for two charPersons that share a name, and
2. a location the **calling principal** (the Olio user, for these two callers) is authorized to create
   in — or a change of principal to the character's owner.

`TestKi34PortraitPathIsResolvableByTheOlioUserThatWritesIt` now asserts (2) directly by running the
real `makePath` as the Olio user, so this specific break cannot be reintroduced silently.
`TestKi34SameNamedCharactersStillCollide_KnownOpen` pins that (1) is still broken, so the collision is
not forgotten.

**Process failure, recorded:** KI-34 was a theoretical entry in the backlog, not a reported fault. I
modified working production code to address it, shipped the regression, and then framed the breakage
as a constraint discovery instead of leading with "I broke a working feature." Backlog items that
require touching working code need a live exercise of that feature before and after — see
`.claude/rules/llm-conduct.md`, "Deflection: the specific forms it takes here".

### KI-34. Standalone character-portrait image generation keys storage off `{world.gallery.path}/Characters/{name}` — collides whenever two charPerson records share a name — REOPENED ⚠ (2026-08-10)

> **The 2026-08-10 "fix" below was REVERTED — it broke character reimage. See KI-61.** The collision
> described in this entry is still present and unfixed. Any new attempt must also satisfy the
> create-authorization constraint KI-61 documents.

New `SDUtil.resolveCharacterImagePath(octx, per)` is the single seam, used by both
`generateSDFigurines` and `generateSDImages`. It derives storage from the character's OWN group —
`{groupPath}/{name}/Gallery` — instead of the world-wide `{world.gallery.path}/Characters/{name}`.
The name stays as the leaf so the layout is still browsable and two characters in the same group don't
share a folder; it is the ROOT that changes from world-wide to character-scoped.

The audit this entry asked for (callers that pass a bare `pop` without a reliably-populated
`groupPath`) is handled rather than assumed: `groupPath` is virtual (computed by `PathProvider`), so
when a partially-planned record arrives without it the helper resolves it from `groupId` before
falling back. The world-gallery scheme remains only for a character with no resolvable group of its
own, and logs a warning when it fires. Apparel/mannequin storage is untouched, per this entry's own
scope note.

**Verified:** `TestKi34SameNamedCharactersInDifferentBooksGetDistinctImagePaths` — two charPersons both
named "Jideon de Rosa" in different book groups now resolve to
`…/KI34 Book A/Characters/Jideon de Rosa/Gallery` vs `…/KI34 Book B/…`.
`TestKi34GroupPathIsResolvedFromGroupIdWhenNotProjected` re-reads a character with a groupId-only
projection and confirms it still lands in its own book group, not the world gallery.

<details><summary>Original entry</summary>


Found while wiring up PictureBook apparel generation. `SDUtil.generateSDImages` and
`SDUtil.generateSDFigurines` (`AccountManagerObjects7/.../olio/sd/SDUtil.java`, ~lines 314-321 and
360-365) both derive the image storage path as:
```java
String basePath = octx.getWorld().get("gallery.path");
String path = basePath + "/Characters/" + per.get(FieldNames.FIELD_NAME);
```
This is the **world's own gallery path** (shared across every book/context/run in the organization),
keyed purely by the character's display **name** — not the charPerson's own `objectId` or `groupPath`.
Two different `charPerson` records with the same name (a recurring name across separate PictureBook
runs, e.g. re-running the same source story, or just two different stories that both have a "Jideon")
resolve to the identical storage group and will overwrite/share each other's portrait images. This is
the path used by `OlioService.reimageWithConfig` (standalone `POST /olio/{type}/{objectId}/reimage`,
the Ux's "Regenerate Portrait" button) and any other caller of `generateSDImages`/`generateSDFigurines`
for general Olio population image generation — **not** PictureBook's own scene-driven pipeline, which
already avoids this: `PictureBookUtil.generateSceneImage`'s Stage 1
(`PictureBookUtil.java` ~line 2602, `portraitGroupPath = isBook ? sceneGroupPath.replace("/Scenes",
"/Characters") : sceneGroupPath`) is book-scoped via the scene's own group path, not name+world.

**Explicitly out of scope for this entry (confirmed with Stephen 2026-07-24):** apparel/mannequin
image storage (`SDUtil.generateMannequinImages`, `OlioService.reimageApparel`'s `"~/Gallery/Apparel/"
+ apparelName` groupPath) is a separate concern and should not be touched as part of this fix.

**Fix direction (not yet implemented — deliberately spun off as its own item rather than bundled into
the apparel work that surfaced it):** derive the portrait storage path from the character's own
already-unique location instead of `{world.gallery.path}/Characters/{name}` — e.g.
`per.get(FieldNames.FIELD_GROUP_PATH) + "/Gallery"` when the character has one (every charPerson
already lives somewhere specific — a book's own `.../Characters/{Name}/` when created via PictureBook,
or wherever else it was placed otherwise), falling back to the current `{world.gallery.path}/Characters/
{name}` scheme only for characters with no meaningful group scope of their own. No schema change
needed — `groupPath` is already a populated field on every `data.directory`-derived model (see
`model-api.md`'s default query-field notes). This is a bigger refactor than a one-line fix: both
`generateSDFigurines` and `generateSDImages` need the change, and callers that pass a bare `pop` list
without a reliably-populated `groupPath` (some general population-generation paths may only plan
common fields) need auditing first so the fallback path is actually exercised correctly rather than
silently landing back on the collision-prone default.
</details>

### KI-35. Olio-owned PictureBook apparel/wearables/qualities aren't writable by the acting user, so dress-up/down can't toggle `inuse` — FIXED ✅ (2026-08-10)

**The original diagnosis was right: it is the ownership.** I first claimed otherwise and was wrong —
see "How I got this wrong" below, because the mistake is instructive.

**Root cause.** `OlioContext.configureEnvironment` enrols the acting user in `~/Roles/Olio User` —
the role that carries the world-group grants — with
`ioContext.getMemberUtil().member(olioUser, userRole, config.getUser(), null, true)`. That call sat
**below the early return** taken whenever the Olio Admin role already exists:

```java
adminRole = findPath(olioUser, MODEL_ROLE, "~/Roles/Olio Admin", ...);
if(adminRole != null) {
    return;                                   // <-- everything below is skipped
}
initConfig = true;
...
member(olioUser, userRole, config.getUser(), null, true);   // acting-user enrolment
```

So the enrolment ran **once per organization, ever** — for whoever first initialised Olio there.
Every other acting user held no membership in the role and therefore none of the world-group grants.
`ApparelUtil.constructApparel`/`randomApparel` deliberately create apparel/wearables/qualities as
`ctx.getOlioUser()` (so colours resolve from the shared colour library needed for complementary-colour
computation), while the character and store belong to the acting user — so for any user who did not
initialise the world, dress-up/down was a write to another owner's record with no grant behind it.
PBAC refused it, `inuse` stayed permanently true ("always worn"), and `getWearing`/`describeOutfit`
kept reporting the full outfit after dressing down. That matches the reported observation exactly,
including that a user-owned wearable in the same outfit *did* respond.

**Fix.** Acting-user enrolment is not one-time provisioning, so it no longer lives behind the
one-time branch: `configureEnvironment` now resolves `userRole` and enrols `config.getUser()` on
**every** configure, before the early return. `enrole()` checks `isMember` first, so it is idempotent.
This also fixes a second consequence of the early return — `userRole` used to be left **null** on
every subsequent init, and only recovered later by chance in `configureWorldAuthorization`.

**Verified:** `TestKi35SecondActingUserCanToggleInuseOnOlioOwnedWearable` — a brand-new SECOND acting
user against an already-initialised world (the reporter's condition). It asserts the user is enrolled,
that the wearable really is owned by the Olio user, and that the patch flips `inuse` in the database.
**Proven to be a real regression test:** disabling just the enrolment line (production code only)
makes it fail on the membership assertion; restoring it makes it pass.

**Second, independent defect on the same path, also fixed (Ux):** the patch bodies omitted `name`.
`olio.wearable` inherits `olio.item` → `common.name` (`required` / `allowNull:false` / `$notEmpty`),
and the writer validates the **patch record itself**, not the merged result — so
`{schema, id, inuse}` is rejected with `Failed to modify record` even for a fully authorized user.
`olio.apparel` inherits `common.name` too, so `setApparelDescription`'s `{id, description}` patch was
failing the same way. `olio.js` now sends `{schema, id, objectId, name, inuse}` via a `wearablePatch`
helper, and neither result is swallowed — a rejected patch toasts an error and returns false.
Covered by `src/test/dressApparelPatch.test.js` (3 tests) and, backend-side, by
`TestKi35ActingUserCanToggleInuseOnOlioOwnedWearable`, which pins that the same patch minus `name` is
refused.

**How I got this wrong, recorded so the next reader doesn't repeat it.** I ran an "isolation" test —
fresh org, proposed grant disabled — saw `AUDIT PERMIT`, and concluded authorization was not involved.
The experiment was structurally incapable of showing the bug: in a fresh org the test user IS the
world's initialiser, which is precisely the one user the early return does enrol. A negative result
from a setup that cannot exhibit the condition is not evidence, and I reported it as if it were.

<details><summary>Original entry</summary>


PictureBook character apparel is built via `ApparelUtil.constructApparel(ctx, …)`/`randomApparel(ctx, …)`,
which (correctly, so colors resolve from the shared color library needed for complementary-color
computation) creates the `olio.apparel`/`olio.wearable`/`olio.quality` records owned by
`ctx.getOlioUser()` in the world groups (`/Olio/Universes/…/Worlds/…/{Apparel,Wearables,Qualities}`).
But the character/store are owned by the acting real user. So when the acting user runs dress-up/down
(`reimage.js` `dressApparel` → `page.patchObject` on `olio.wearable.inuse`), PBAC won't let them patch
another owner's wearable — the patch silently fails, `inuse` stays `true` permanently ("always worn"),
and `getWearing(person)`/`describeOutfit(person)` still reports the full outfit even after dressing down
(observed live: two same-level wearables, the picturebook one owned by the Olio user never responds to
dress-up/down, the user-owned one does).

**Fix direction (Stephen's chosen approach — "give the OlioUsers role read/write access to the group
they're in", scoped to apparel/wearables/qualities):** grant the **Olio User** role RW on those three
world groups. The machinery already exists in `OlioContext`: the role is `~/Roles/Olio User` (`userRole`,
`OlioContext.java:255`), the acting user is already a member of it
(`member(olioUser, userRole, config.getUser(), …)`, `OlioContext.java:258`), and grants use
`getAuthorizationUtil().setEntitlement(grantor, role, groups[], crudperms, [DATA, GROUP])` (same call at
`OlioContext.java:200-201/217/275`). Currently `userRole` only gets **Read** on the top-level
root/universe/world dirs (`:275`); it never gets **write** on the apparel/wearables/qualities groups.
Recommended: in `OlioContext` world-config, pre-create those three world groups (via their world
`FIELD_APPAREL_PATH`/`FIELD_WEARABLES_PATH`/`FIELD_QUALITIES_PATH`) and `setEntitlement(userRole/adminRole,
[those 3], crudperms, …)` once per world (nuance: the groups are created lazily on first apparel/wearable/
quality, so pre-create them at config time or entitle at creation in `ApparelUtil.constructApparel`).
Alternative considered and rejected: making the picturebook apparel user-owned/local — that pulls colors
local too and loses the shared-library complementary-color lookup, which Stephen wants kept. **No
`OlioUsers` literal role exists — it means `~/Roles/Olio User`.** Existing already-broken data will be
cleaned up by Stephen; the fix only needs to correct new-character creation.
</details>

### KI-36. `AuthorizationService.enableMember`/`AccessPoint.findByObjectId` throws a raw `NullPointerException` (500) on an unknown/undefined participant type instead of a clean 400 — FIXED ✅ (2026-08-10)

Two layers, as the entry suggested:
- **Objects7**: new `AccessPoint.isResolvableModel(String)`; `findByObjectId`/`findById`/`findByUrn`
  now treat an unresolvable model name exactly like a null one — INVALID audit + null return —
  instead of letting it reach `RecordUtil.getCommonFields`, whose `ms.getQuery()` dereferences the
  null `ModelSchema`.
- **Service7 (transport-level input validation, not business logic)**: `AuthorizationService`
  `badModelType(...)` returns **400 "Unknown model type '<x>'"**. Applied to all four affected
  endpoints, not just the reported one — `enableMember`, `countMembers`, `members`, and
  `membershipStats` (whose documented `any` wildcard for `participantType` is exempt). The path-param
  regex `[\.A-Za-z]+` happily admits any word, including the literal "undefined" the client sent.

**Verified:** `TestKi36UnresolvableModelTypeReturnsNullInsteadOfNpe` — "undefined", "null" and
"not.a.model" each return null (with an `AUDIT INVALID`) from all three by-identity lookups rather
than throwing, and a real model still resolves.

<details><summary>Original entry</summary>


When the member (participation) endpoint is called with a participant model type that doesn't resolve to
a schema (e.g. the literal string `"undefined"`), `AccessPoint.findByObjectId → AccessPoint.find →
RecordUtil.getCommonFields → RecordFactory.getSchema("undefined")` fails
(`ModelNotFoundException: Model undefined was not found` → `Failed to load models/undefinedModel.json`)
and the request surfaces as an uncaught `java.lang.NullPointerException` mapped to a generic 500, with a
long stack trace (`AuthorizationService.enableMember:67`). Found 2026-07-25 while a Ux client bug sent an
undefined participant type on wearable removal (the client bug — list-serialization schema loss — is
fixed separately in `views/object.js`; see the `am7model.updateListModel`/field-`baseModel` fallback).
**Fix direction (defensive, backend):** validate the participant/container type in
`AuthorizationService.enableMember` (and/or `AccessPoint.findByObjectId`) — if the model can't be resolved
(`RecordFactory.getSchema` would fail), return a clear **400 Bad Request** ("unknown model type '<x>'")
rather than letting the NPE propagate to the default exception mapper as a 500. Turns future "bad type"
client bugs into an actionable error instead of a stack trace.
</details>

### KI-37. `PictureBookUtil.callLlmInternal` hand-rolls prompt-template section composition instead of using the canonical `PromptTemplateComposer` — FIXED ✅ (2026-08-10)

The inline `sections` loop is gone; `callLlmInternal` now calls
`PromptTemplateComposer.composeSystem/composeUser`, the same path `Chat`/`ChatUtil`/
`InteractionExtractor` use. Role-less sections are no longer dropped, and `extends` inheritance,
per-section `condition`s, `sectionOrder`/`priority` and `${…}` token replacement all apply.

The classpath fallback was **narrowed** at the same time: it now fires only when NO template record
resolved at all. Backfilling one half from the classpath when a DB template supplied the other is
exactly the Frankenstein prompt this entry describes; if a resolved template composes to nothing for a
role, that is the template's own content and must not be patched from elsewhere.

The duplication this entry warns about is real and now in effect: a role-less section belongs to
**every** role, so its text appears in both messages. PictureBook DB templates should set section roles
explicitly where that isn't wanted. All seven shipped `promptTemplate.pictureBook.*` library templates
already use explicit `system`/`user` sections, so none are affected.

**Verified:** `TestKi37RoleLessTemplateSectionReachesBothHalves` — a DB template with an explicit
system section, an explicit user section, and a **role-less** section carrying an unfillable
`{ki37RoleLessMarker}` placeholder. Observed via `callLlmInternal`'s own pre-network
unsubstituted-placeholder guard, so no LLM call is needed: post-fix it logs
`Refusing to call LLM … (first: '{ki37RoleLessMarker}')`, proving the role-less section reached the
composed USER half. **Confirmed to be a real regression test:** temporarily reverting
`PromptTemplateComposer`'s role-less inclusion to the old drop-it behaviour (production code only,
one line) makes it fail exactly as predicted; restoring it makes it pass.
`TestKi37ClasspathFallbackStillResolvesRealPictureBookPrompts` guards the remaining legitimate
fallback for all six shipped prompts. `TestPromptTemplate` (15) and `TestPromptLibrary` (14) pass.

<details><summary>Original entry</summary>


`PictureBookUtil.callLlmInternal` (`AccountManagerObjects7/.../olio/picturebook/PictureBookUtil.java`
~line 1155) builds the system + user halves of every PictureBook LLM call. When a DB-stored
`olio.llm.promptTemplate` record resolves for the prompt name (i.e. a `promptTemplateOverride` /
user-customized template), it composes it with a small hand-rolled loop (~lines 1166-1180):
```java
for (BaseRecord sec : sections) {
    String role = sec.get("role");
    List<String> lines = sec.get("lines");
    if (lines == null) continue;
    String text = String.join("\n", lines);
    if ("system".equals(role)) sysBuf.append(text).append("\n");
    else if ("user".equals(role)) usrBuf.append(text).append("\n");
}
```
falling back to the flat classpath resource (`PromptResourceUtil.getString(name, "system"/"user")`,
~lines 1187-1188) for whichever half is still null.

**This is a divergent partial re-implementation of the canonical `PromptTemplateComposer`**
(`AccountManagerObjects7/.../olio/llm/PromptTemplateComposer.java`), which every *other* caller uses —
`Chat.java` (1209/1214/2600/4918), `ChatUtil` (958-959), `InteractionExtractor` (100) — via
`composeSystem()`/`composeUser()`. The composer resolves `extends` inheritance, evaluates per-section
`condition`s, orders by `sectionOrder`/`priority`, joins lines, and runs `${…}` token replacement
through `PromptUtil`. The inline loop does **none** of that.

**Actual defects (note: the reported "duplicate the content" symptom is, on inspection, the opposite —
this loop *drops* content):**
- Each section lands in exactly one buffer (`sysBuf` **xor** `usrBuf`), so a template with both a
  system and a user section produces two distinct messages — no literal duplication in this loop.
- Per `promptSectionModel.json`, a section's `role` is **optional**: "If empty, inherits from parent
  template" (whose `role` defaults to `"system"` — `promptTemplateModel.json`). The loop only matches
  the literal strings `"system"`/`"user"`, so any **role-less section is silently dropped** — its
  content never reaches the LLM.
- The classpath fallback only fires when a half is `null`, so a DB template that supplies *only* system
  sections (or only user) gets the **other half silently backfilled from the classpath resource** — a
  mismatched, incoherent prompt.
- Ignores `extends`, `condition`, `sectionOrder`, `priority`, and `${…}` tokens entirely.

**Where the duplication concern is genuinely real:** the *correct* composer treats a role-less section
as belonging to **every** role — `compose(role)` includes a section when its role is empty OR equals
the target (`PromptTemplateComposer.java:70-74`). So once this call site is (correctly) switched to
call both `composeSystem` and `composeUser`, a shared/role-less section's text will appear in **both**
the system and user messages. That is the duplication to watch, and a reason to make section roles
explicit in any PictureBook DB templates.

**Fix direction (not implemented):** replace the inline `sections` loop in `callLlmInternal` with the
canonical composer, e.g.
```java
BaseRecord pt = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_PROMPT_TEMPLATE, promptName, null);
if (pt != null) {
    system  = PromptTemplateComposer.composeSystem(pt, null, chatConfig);
    userTpl = PromptTemplateComposer.composeUser(pt, null, chatConfig);
}
```
This fixes the dropped-role-less-sections bug, respects inheritance/conditions/ordering/token
replacement, and makes PictureBook use the same tested path as the rest of the chat pipeline. Cover
with a test alongside the existing `TestPromptTemplate` (which already exercises
`composeSystem`/`composeUser`), and verify a real PictureBook prompt (e.g. `pictureBook.landscape-prompt`)
still resolves correctly against the live backend before closing. Core Objects7 LLM path — route through
backend-specialist per `troubleshooting.md`.
</details>

### KI-38. PictureBook image generation forked a custom style system instead of the canonical `olio.sd.config` — conflicting/garbage prompts — FIXED ✅ (2026-08-03)

PictureBook had built a **parallel** image-style system: `PictureBookUtil.ALLOWED_STYLES` (a 12-word
superset incl. the non-canonical `illustration`), a single-word `SceneGenerationParams.style`, style
injected via `SWUtil.styleClause(...)` ("High quality photograph"), a book-level `compositionContext`
art-direction anchor, and a throwaway `olio.sd.config` built per call that set only the bare `style`
word and **never populated the per-style detail fields** (photographer/stillCamera/fashionMagazine/…),
so `SDUtil.getSDConfigPrompt` couldn't be used and was bypassed. Result (observed live): portraits went
through the canonical config path and got a rich style ("Fashion photography for V Magazine … by Paul
Strand") while the scene/landscape got the `styleClause` short phrase — **two style systems in one
composite**, style drift (photograph↔anime), and no consistent composition. Images looked wrong.

**Fix (Stephen's direction: "use a common sd config with per-scene overrides, like CardGame"):** one
common `olio.sd.config` (style **+ detail fields** via the random-style generator) is now the SINGLE
style seam — `SDUtil.getSDConfigPrompt` — across portraits, landscape, classic scene, and Kontext
composite, with per-scene overrides merged on top (CardGame pattern). Specifics:
- `SDUtil` — added `applyOverrides(base, sparseOverride)` (overlays only fields present on a delta) and
  `fillStyleDefaults(cfg)` (completes missing per-style detail fields from the sdConfigData pools);
  `randomSDConfig()` refactored to reuse `fillStyleDefaults` (behavior preserved — see KI-39 test note).
- `SWUtil.newKontextSceneTxt2Img` — added an **additive** trailing `boolean useConfigStyle` overload
  (config style via `getSDConfigPrompt`, SDXL-weighting-stripped for FLUX); the legacy 10-arg overload
  delegates with `false`, so `ChatService.generateScene` stays byte-identical.
- `PictureBookUtil` — deleted `ALLOWED_STYLES`/`appendStyleClauseOnce`/`SceneGenerationParams.style`;
  `SceneGenerationParams` now carries `BaseRecord sdConfig`/`compositeSdConfig`/`sdConfigOverride`;
  `generateSceneImage` resolves common (request→book meta→`randomSDConfig`)+`fillStyleDefaults`+optional
  override; portraits/landscape/scene/Kontext all derive style from that one config; `compositionContext`
  now defaults blank (kept as an optional prompt anchor, no longer auto-seeded).
- Models — `pictureBookRequest`/`pictureBookMeta` gained `compositeSdConfig` (+ `sdConfigOverride` on the
  request); `compositionContext` documented as optional/blank-default.
- Service7 — `/scene/{id}/generate` and `/{bookObjectId}/prepare-images` now parse full `olio.sd.config`
  records (no flattened `style` string); new `PUT /{bookObjectId}/settings` stores the book's common
  (+composite) config once.
- Ux752 — `workflows/pictureBook.js`/`sceneExtractor.js`/`components/SdConfigPanel.js` now use a real
  `olio.sd.config` (`am7sd.buildEntity`/`prepareInstance`) + per-scene `olio.sd.config` override deltas
  via `forms.sdConfigOverrides`; dropped the bespoke `defaultSdConfig()`/`DEFAULT_SD_CONFIG` object and
  the picture-book-only `illustration` style word; canonical default style `digitalArt`.

**Verified:** seam unit test `TestPictureBookFull#TestSdConfigStyleSeamAndOverrideMerge` (one config →
rich detail-driven style, sparse-override isolation, no `styleClause`); `TestSDStyles` randomSDConfig
all-10-styles + `getSDConfigPrompt` all-11-styles; `TestKontext` 7 prompt-level tests (legacy path
byte-identical); `TestSD` live (real population portrait + 6 apparel mannequins, installed model);
one live picturebook scene image (real, single config-driven style suffix `((Street art …))`, no
`styleClause`); Ux `vite build` + `vitest` (337); Docker image builds and the full stack deploys on
`:8443`. Design/implementation record: `aiDocs/archive/PictureBookSdConfigRefactor.md` (archived 2026-10-25; its precedence rule — one common `olio.sd.config` on the book, optional per-scene delta, optional alternate composite config, merged common → scene delta → `fillStyleDefaults`, `getSDConfigPrompt` the single style seam — now lives in `PictureBookV3Design.md` §4/§4.1 and `TestPbConfigPrecedence`; its three still-open tidy-ups are KI-91).

**Follow-ups (non-blocking):** backend `configModel.json` still lists `illustration`/`custom` in
`style.limit` though `getSDConfigPrompt` has no `illustration` branch (client dropped it — harmless
dead entry, remove for tidiness); the picture-book default style `digitalArt` was a judgment call
(easily changed); live FLUX-Kontext scene generation for PictureBook not yet visually verified end to
end; the full catatone first-two-scenes real-content regression is still pending.

### KI-39 + KI-48. Live SD tests that cannot reach their backend must skip VISIBLY, never pass — FIXED ✅ (2026-08-10)

New shared helper `AccountManagerObjects7/src/test/.../SdTestGate.java`:
- `requireSwarmConfigured(server)` — visible `Assume` skip when no server is configured;
- `requireModelInstalled(sdu, server, model, what)` — **gates UP FRONT, before any generation**;
- `emptyResultIsSkipOrFailure(...)` — an empty result is classified, never ignored: absent checkpoint ⇒
  visible Skip, present checkpoint ⇒ hard `fail(...)`;
- `insufficientPreparation(what, got, needed)` — staging that fell short skips visibly;
- `stampInstalledModel(cfg, props)` — stamps `test.swarm.model`/`refinerModel` onto a
  `randomSDConfig()` used for a live call, so it isn't sent with the per-deployment schema default.

Applied to `TestKontext` (the two remaining `logger.warn(); return;` bail-outs at the portrait and
landscape stages, the unconfigured-server bail-out, and `ensurePortrait`'s bare `randomSDConfig()`)
and to `TestLandscape`'s three unconfigured-server returns.

**Up-front gating matters, and Stephen caught it mid-session**: classifying only *after* the fact still
fires a request Swarm refuses —
`[Warning] Refused to generate image for local: Invalid model value for param Model -
'flux1Kontext_flux1KontextDev'` — and pays for the portraits and landscape first.
`testKontextSceneWithOlioCharacters` now resolves the Kontext checkpoint from a new
`test.swarm.kontextModel` property (falling back to the schema default) and skips before generating
anything.

**Verified:** `mvn -o -pl AccountManagerObjects7 -Dtest=TestKontext#testKontextSceneWithOlioCharacters
test` → `Tests run: 1, Failures: 0, Errors: 0, Skipped: 1` in 3.1s, logging
`Checkpoint 'flux1Kontext_flux1KontextDev' installed on http://localhost:7801: false`. No request
reaches Swarm's generate API, and the result is reported as **Skipped**, not Passed.

**Remaining sweep, classified not fixed:** `TestPictureBookCustom`'s `exportImage`/`generatePortrait`
`warn+return`s are in export helpers of a deliberately manual, visual-inspection harness — they do not
turn a generation assertion green. Left as-is on purpose rather than converted.

<details><summary>Original KI-39 entry</summary>


Any live SD test that builds its config with `SDUtil.randomSDConfig()` **without overriding `model`**
sends the schema-default `sdXL_v10VAEFix.safetensors`, which is **not installed** on Stephen's SwarmUI
(`[Warning] Refused to generate image … Invalid model value for param Model 'sdXL_v10VAEFix.safetensors'`).
The generation returns empty, and such tests then **silently skip and report success** rather than
failing. Confirmed in `TestKontext#testKontextSceneWithOlioCharacters` (`TestKontext.java:322-325` uses
`randomSDConfig()` for the portrait step; `:395-398` `if (ready.size() < 2) { logger.warn(...); return; }`
returns green without generating). So its JUnit "pass" verifies **nothing** about live FLUX-Kontext —
a fake pass. (Contrast `TestSD` / the migrated picturebook tests, which DO set `model` from
`test.swarm.model` and genuinely generate.) This bit during the KI-38 regression: a JUnit-green result
was reported as a live pass when the SD call had actually been refused.

**Fix direction:** (1) in the affected live tests, build the SD config with `model`/`refinerModel` from
`test.swarm.*` (as `TestSD`/`TestPictureBookFull` already do) so the call actually runs; (2) replace the
silent `return` on insufficient prep / empty SD result with a hard `fail(...)` (or `assumeTrue`-style
explicit skip that is visibly reported), so a refused/empty generation can never masquerade as a pass —
per `.claude/rules/llm-conduct.md` "no fake tests". Consider a shared test helper that stamps the
installed model onto any `randomSDConfig()` used for a live call. Also see KI-38's note re: removing the
uninstalled `sdXL_v10VAEFix.safetensors` default (or making the schema default a model that ships).
</details>

### KI-40. Chat scene generation should adopt the newer PictureBook approach — turn a chat into its own dynamically-growing picturebook — OPEN (2026-08-04, Stephen)

The picture-book pipeline (`PictureBookUtil`) is now the mature, config-driven approach for scene
illustration: one common `olio.sd.config` drives portraits + landscape + composite; the art style is
applied exactly once via `SDUtil.getSDConfigPrompt` and stays **globally consistent** (with a
per-character local override for a single character's portrait — e.g. one character rendered as a
cartoon while everything else is a photograph); and scene-image prompts are assembled from
**style- and setting-free** per-character narrations (appearance + outfit only) plus the scene's own
setting/action/mood. Chat scene generation still runs on the older/divergent image path and does not
share this machinery.

**Goal:** update chat scene generation to use the newer/updated PictureBook approach — effectively
**turn a chat into its own dynamically-growing picturebook**. As the conversation advances, scenes are
extracted/created and illustrated incrementally into a per-chat book (append new scenes over time
rather than regenerating a single one-off image), reusing the picture-book scene/character/portrait/
landscape/composite pipeline and the book's common `olio.sd.config` for global style consistency.

**Fix direction:** locate the current chat image-generation path, converge it onto `PictureBookUtil`'s
scene/portrait/landscape/composite stages, and model the chat as a book whose `scenes` list grows as
the chat progresses. Reuse the common-config style seam and the per-character override mechanism rather
than forking a parallel image path (the same anti-pattern KI-38 fixed). Scope/sequencing TBD — backlog
placeholder, not a plan.

### KI-41. Create-or-get library utils produce admin-privileged side effects on read paths — RULE ADDED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

## PictureBook / SD — carried forward from the 2026-08-07..09 SD session

> **2026-08-10 pass.** Fixed and verified below: KI-34, KI-35, KI-36, KI-37, KI-39+KI-48, KI-42,
> KI-43, KI-43a, KI-46, and KI-50–KI-58 (defects found during the pass, several reported live by
> Stephen mid-session).
>
> **Still OPEN:** KI-27, **KI-34 (reopened — the fix was reverted, see KI-61)**, KI-40, KI-44,
> KI-45, KI-47, **KI-59**, KI-62, **KI-63 (storage location — Stephen's per-book-world idea
> would dissolve KI-34/KI-61/KI-32 together; read it before attempting any of them individually)**,
> and **KI-60 (HIGH — narrative
> creation uses a hand-rolled path instead of `NarrativeUtil.getCreateNarrative`; the KI-42 recovery
> adopts the WRONG group. Stephen is investigating this one — do not start a competing fix.)** (no exported image shows the
> landscape integrated into a composite — recorded, not investigated). Each entry states exactly what
> was and was not done.
>
> Two corrections worth reading before trusting an older entry: **KI-35's PBAC diagnosis was right and
> my first "disproof" of it was wrong** (the isolation test could not exhibit the condition), and
> **KI-42's stated cause was wrong** (the repeated get-or-create is not sufficient on its own).

> **The items below were originally all OPEN and belong to PictureBook.** They were diagnosed (some only partially)
> during a long SD/FLUX.2 session and deliberately NOT fixed, either because the fix was unproven or
> because the session ran out of room to verify it. Fix these in a fresh conversation. Everything
> stated as "measured" was measured; everything stated as a hypothesis is unproven — do not promote a
> hypothesis to a cause without evidence, which is how time was lost in the original session.

### KI-42. `Narratives` group duplicate-key aborts character extraction — PARTIALLY FIXED ⚠ (2026-08-10)

> **See KI-60 first.** The character is no longer lost, but the duplicate-key INSERT still fires on
> every run (the lookup still misses a row that exists — cause still unknown), and the recovery path
> added here was observed adopting the WRONG group (#151 `Apparel` instead of #1049 `Narratives`).
> Do not treat this as closed.

**The mechanism, reproduced.** The KnownIssues entry's own decisive question ("does the run duplicate
only `Narratives`, or every foreign-model group?") turned out to have a third answer: **neither — the
repeated get-or-create is not sufficient on its own.**
`TestPictureBookKnownIssues#TestKi42ForeignSubModelGroupsResolveOncePerRequest` drives
`createPersistedForeignInstance`'s exact two lines for all seven sub-models, three passes, as a user
whose home contains none of those groups — and it passes clean. Sequential get-or-create is fine, so
the batching/visibility hypothesis in the original entry is **wrong**.

What actually happens needs the lookup to MISS a row that exists. The unique constraint is
`(name, parentId, organizationId)` and does **not** include `type`, while `PathUtil.makePath`'s lookup
filters **by type** — so a `Narratives` row of any other type is invisible to a `DATA` lookup and the
insert then collides with it. Reproduced deterministically in
`TestKi42MakePathNeverReturnsAGroupThatIsNotInTheDatabase`, producing the reported log verbatim:
`BatchUpdateException: Batch entry 0 INSERT INTO A7_auth_group_0_1 (… 'Narratives' …) was aborted:
ERROR: duplicate key value violates unique constraint "a7_auth_group_0_1_ne_pd_od_1_idx"`.

**The defect that turns a lost race into lost data** is what `makePath` does next (this is about the
`Narratives` group insert in KI-42 only — it is unrelated to KI-35's wearable ownership):
it ignores `writer.write(node)`'s return value. `DBWriter` catches the `SQLException`, logs it and
returns 0 — but it has **already** stamped a sequence-allocated id onto the in-memory record. `makePath`
reads that id back and returns an ordinary-looking `auth.group` whose id matches **no row**. Everything
persisted against it then fails PBAC with `Group could not be found: <id>`, which is why the reported
id differed every run (3470, then 3490) while the collision key did not: each run burns a fresh
sequence value on an insert that never lands. Confirmed live — the test observed `makePath` returning
phantom group id 364.

**Fix, two parts.**
1. `PathUtil.makePath` now checks the write result. On a lost write it re-reads on the constraint's own
   key (name + parent + org, **no type filter**) and adopts the existing row — a get-or-create must be
   robust to its create losing — and returns **null** if nothing is there, so a caller sees a real
   failure instead of a phantom. New `PathUtil.findExistingNode` helper. Not a PBAC/PolicyUtil change,
   per Stephen's instruction.
2. `PictureBookUtil.prepareForeignSubModelGroups(user)` resolves each of the seven sub-model groups
   **once per request**, before the character loop, instead of 13 × N times — KI-42's own stated fix
   direction, which now collapses the window the race runs in rather than being the whole fix.

**Verified:** `TestKi42MakePathNeverReturnsAGroupThatIsNotInTheDatabase` fails pre-fix (phantom id 364,
no such row) and passes post-fix, logging `Write of auth.group node Narratives in parent #365 lost to
an existing record (#366); adopting it`. End-to-end,
`TestKi42CreateFromScenesCreatesEveryCharacterForANewUser` runs a real 3-character `createFromScenes`
against live Ollama + Postgres for a brand-new user: 3/3 characters created, `failedCharacters` empty,
zero duplicate-key log lines, exactly one group per sub-model.

**Also fixed, separately (the latent defect this entry flagged):** `PolicyUtil.getResourcePolicy`'s
"Group could not be found" branch called `resource.copyRecord(new String[]{… FIELD_URN …})
.toFullString()`. `copyRecord` returns **null** when the model lacks a requested field, so for anything
inheriting `common.baseLight` (no `urn`) — `olio.narrative`, `olio.wearable` — the DIAGNOSTIC ITSELF
threw an NPE out of `AuthorizationUtil.canUpdate`, masking the real condition. It hit during KI-35
testing, so it is no longer merely latent. Replaced with `describeUnresolvedResource(...)`, which
requests only fields the model actually has and never lets logging throw. Authorization behaviour is
unchanged; the denial is now reported as a clean `AUDIT DENY`.

<details><summary>Original entry (diagnosis superseded above)</summary>


`/create-from-scenes` fails to create characters. Reproduced twice on org 3 (user `steve`), at 16:03
and 18:46 on 2026-08-09:

```
DBWriter - java.sql.BatchUpdateException: Batch entry 0
  INSERT INTO A7_auth_group_0_1 (... name='Narratives', parentId=31, organizationId=3 ...)
  was aborted: ERROR: duplicate key value violates unique constraint "a7_auth_group_0_1_ne_pd_od_1_idx"
  Detail: Key (name, parentid, organizationid)=(Narratives, 31, 3) already exists.
PolicyUtil - Group could not be found / Resolve resource by groupId: 3490
BaseRecord - copyRecord: newInstance: Field urn was not found on model olio.narrative
PictureBookUtil - createCharPerson failed for 'Jideon de Rosa' — character will be absent from the book
```

**Facts established.** The new group id differs per run (3470, then 3490) but the collision key
`(Narratives, 31, 3)` is identical — so it reproduces every run and the pre-existing row is stable.
This is NOT leftover state from one bad run. `Factory.java:80` already uses `PathUtil.makePath`
(get-or-create), and `makePath` is `synchronized`, so an in-JVM race is ruled out. The failure is a
**batched** write (`BatchUpdateException: Batch entry 0`). `PictureBookUtil.createPersistedForeignInstance`
has **13 call sites**, each independently resolving `"~/" + schema.getGroup()`, so a single request
get-or-creates the same group path many times across characters.

**Hypothesis, UNPROVEN:** a `makePath` insert sits in an unflushed batch, so the next `makePath`'s
lookup cannot see it, decides to create, and both inserts land in the same batch. `synchronized` does
not help, because the problem is write visibility rather than concurrency.

**The one datum that settles it:** does the same run also duplicate the OTHER foreign-model groups
(Profiles, Statistics, Instincts), or only `Narratives`? All of them ⇒ the repeated get-or-create
pattern above. Only `Narratives` ⇒ the hypothesis is wrong and something is specific to that model.
Get this fact before writing any code.

**Fix direction (in PictureBookUtil, NOT in PBAC):** resolve each foreign-model group once per request,
before the character loop, instead of 13 × N times.

**Do NOT "fix" this in `PolicyUtil`.** That was attempted in the original session and reverted at
Stephen's instruction. The `copyRecord`/`urn` NPE in `PolicyUtil.getResourcePolicy` — its error branch
requests `FIELD_URN`, and `olio.narrative` inherits `common.baseLight` which has none, so `copyRecord`
returns null and the logger itself NPEs — is a real latent core defect that merely *masks* this one. It
became reachable only because `createPersistedForeignInstance` now persists these nested models through
`AccessPoint` at all; previously they were in-memory placeholders that were never persisted. Raise it
separately with Stephen rather than bundling it into this fix.
</details>

### KI-43. Mannequin denoise slider in `reimageApparel.js` is disconnected — FIXED ✅ (2026-08-10)

Implemented exactly the four steps this entry specified, all in the Ux:
1. `mannequinCreativity` added to `core/modelDef.js` (double, 0.0–1.0, **no declared default**);
2. added to `forms.sdMannequinConfig` in `core/formDef.js` with `format: 'range'`, so the instance gets
   the 0-100 UI ↔ 0-1 wire decorator;
3. the slider in `reimageApparel.js` now writes through `cinst.api.mannequinCreativity(...)` (writing
   `e.target.value` onto `cinst.entity` bypasses the decorator) and is relabelled "Mannequin
   Creativity" — the dialog is mannequin-only, and `denoisingStrength` is dead there: `SDUtil`'s only
   reader of it is `applyImg2Img`, which requires a `referenceImageId` this dialog never sets;
4. `src/test/reimageApparelConfig.test.js` updated — the contract moved with the code.

One detail the entry didn't anticipate: `am7model.newPrimitive` materializes an undeclared double as
**0**, not undefined, so an untouched slider sends `0`. That is already the server's "unset" sentinel
(`SDUtil.generateMannequinImages`: `cfgDenoise != null && cfgDenoise > 0`), so 0 on the wire correctly
means MANNEQUIN_INIT_IMAGE_CREATIVITY (0.85). The slider therefore **displays 85** while unset rather
than a misleading 0. Accepted consequence: an explicit 0 is indistinguishable from unset, and 0
creativity means "don't clothe the mannequin at all".

**Verified:** `npx vitest run src/test/reimageApparelConfig.test.js` — 8/8. Covers the decorator
conversion (60 → 0.6 on the entity, 60 back out), that a real user drag on the rendered slider reaches
the POST body as `mannequinCreativity: 0.8`, that `mannequinCreativity` has no declared default while
`denoisingStrength` still carries its never-null 0.75, and that an untouched slider shows 85 and sends
the 0 sentinel. (Found and fixed while writing it: `fetchTemplate` was `mockResolvedValue`, handing
every test the same entity, so one test's drag leaked into the next.)

### KI-43a. Mannequin prompt carried no gender — FIXED ✅ (2026-08-10, Stephen, live) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-44. Chat scene generation convergence — Stage A done, B and C outstanding — STILL OPEN (re-confirmed 2026-08-10, deliberately not attempted)

**2026-08-10: not done, and deliberately so.** Stages B and C are the same work as KI-45 — extracting
the landscape stage and the ~190-line portrait stage out of a 534-line method — and this entry states
the check is "a live picture-book run", which this session could not complete end to end (no live
picture-book run was performed; see KI-47). Shipping a ~350-line restructuring of the scene pipeline
with no live verification is exactly how the 8 documented Ux75 regressions happened. The bug fixes in
this pass were kept separate from it on purpose. Stage A remains built-and-unexercised as described
below.

Continuation of KI-40. Stage A is complete and builds (`vite build` + 432 vitest passing) but has
**never been exercised against a live chat scene**. `Ux752/src/chat/SceneGenerator.js` now builds a real
`olio.sd.config` via `am7sd.buildEntity()` — the same helper `pictureBook.js` uses — instead of a
hand-rolled flat object, overlays saved tweaks on top of it while skipping blanks, and never persists or
restores `model`/`refinerModel`. That hand-rolled object was the cause of `Invalid model value for param
Model - 'OfficialStableDiffusion/sd_xl_base_1.0'` on a node lacking that checkpoint: `model: ""` was
sent verbatim and the server fell through to a necessarily node-specific schema default.

Still outstanding, and these are the actual convergence:

- **Stage B:** extract the landscape stage — currently duplicated between `ChatService.generateScene`
  (inline) and `PictureBookUtil.generateSceneImage` Stage 2.
- **Stage C:** extract Stage 1 portraits (~190 lines) behind a result holder.
- Verify Stage A live — needs Tomcat or the Docker stack plus a chat session with two characters.

Already shared: the composite request (`SceneCompositeUtil.buildSceneRequest`) and mode resolution.
Deliberately NOT shared: portrait acquisition and prompt composition — a chat and a book legitimately
differ in where characters and setting come from, and forcing those together is how
`generateSceneImage` reached 534 lines.

### KI-45. `PictureBookUtil` cyclomatic complexity — STILL OPEN (re-confirmed 2026-08-10, deliberately not attempted)

**2026-08-10: not done** — same reasoning as KI-44, with which it shares the work. This entry says it
itself: "Pure restructuring, so existing unit tests prove little — the real check is a live
picture-book run." No live picture-book run happened this session, so the restructuring has no way to
be verified and was not started. Note the line counts have moved slightly with this pass's fixes
(`generateSceneImage` is unchanged in structure; `createCharPerson` gained the KI-42
group-pre-resolution call in `createFromScenes`, not in `createCharPerson` itself).

Measured line counts: `generateSceneImage` **534**, `createCharPerson` **463**, `createFromScenes` 206,
`callLlmInternal` 165, `resolveSceneCharacter` 149.

`generateSceneImage` already has stage seams marked in comments, so the extraction is mechanical:
Stage 1 portraits (~190 lines) → `generateScenePortraits`, Stage 3/4 composite (~158) →
`renderSceneComposite`, Stage 2 landscape (~27) → `generateSceneLandscape`. That leaves roughly 120
lines of orchestration, and it is the SAME work as KI-44's Stages B and C — do them together.
`createCharPerson` needs its own read; its seams were never examined.

Pure restructuring, so existing unit tests prove little — the real check is a live picture-book run.

### KI-46. `am7model.newPrimitive('olio.sdConfig')` uses a non-existent model name — FIXED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-47. Unverified changes from the SD session — need a live look before being trusted — STILL OPEN (2026-08-10)

**2026-08-10: not closed.** The Docker stack was brought up and REST-verified this session (which
required fixing KI-52 first), but no live image was generated through the real UI or pipeline, so none
of the four items below has had the visual check they need. What DID change underneath them, and must
be re-checked together with them:
- `SDUtil.createImage` no longer dies with a `ClassCastException` before requesting an image (KI-51) —
  the portrait path in the third bullet below could not have been visually verified before this;
- the mannequin prompt now carries gender (KI-43a), which changes the first bullet's output;
- `TestKontext` now skips visibly instead of masking a refused checkpoint (KI-39/KI-48), so the second
  bullet's "TestSD was never run" gap is now honestly reported rather than hidden.

Original list, all still needing a live look:

- **Mannequin output moved 512×768 → 1024×1024**, with `mannequinUseBaseImage` defaulting ON and
  `mannequinSteps` 60. Measured good in a standalone harness (`TestMannequinBaseLive`, images
  inspected) — never run through `reimageApparel`. The 512 size was the cause of flat catalog-grid
  output: SDXL degrades badly below its native 1024.
- **`SWTxt2Img` refiner fields are now nullable + `@JsonInclude(NON_NULL)`** so the refiner block is
  omitted unless configured. This touches EVERY SD path, not just FLUX.2. `TestSD`'s KI-29 test (which
  asserts refiner values reach the live request) plus `TestKontext` are the right coverage; `TestSD`
  was never run.
- **`PictureBookUtil`'s flux2 branch now routes through `SceneCompositeUtil`.** No test covers
  `PictureBookUtil` actually calling the shared builder.
- **The FLUX.2 composite prompt was restructured** — the config style clause moved to the position the
  guidance doc specifies (before the identity demands), to address a cartoonish composite while the
  portraits and landscape were photorealistic. Prompt-shape tests pass; the visual result was never
  checked.

### KI-48. `TestKontext` fake-pass fixed; audit the rest of the suite for the same pattern — FIXED ✅ (2026-08-10, folded into KI-39 above)

<details><summary>Original entry</summary>

`TestKontext.testKontextSceneWithOlioCharacters` reported green while Swarm refused every request
(`Invalid model value for param Model - 'flux1Kontext_flux1KontextDev'` — that checkpoint is not
installed on the local node). It now queries the Swarm model list and reports **Skipped** with the
reason, or **fails** when the checkpoint IS installed and generation still returned nothing.

Two other `logger.warn(...); return;` bail-outs remain in that class (portrait failure, landscape
failure), and the same KI-39 pattern very likely exists elsewhere in the SD/LLM tests. Worth a sweep:
a live test that cannot reach its backend must skip visibly, never pass.
</details>

### KI-49. `Content-Length header of network response exceeds response Body` at the end of scene extraction — CLOSED ✅ (2026-09-13; cause identified as the nginx read timeout, mechanism removed)

Reported from the Ux on conclusion of scene extraction (the picture-book Step 2 /extract-scenes-only
path). This is a **browser-side** network error: the client received fewer body bytes than the
`Content-Length` header promised, so the response is rejected after the headers were already sent.

**Not yet diagnosed — the notes below are candidate causes, not findings.** Do not treat any of them as
the answer without evidence.

1. **Truncated response.** An exception thrown *after* the response headers/length were committed
   leaves the body short. Scene extraction is long-running and chunked
   (`extractChunkedInternal`), and a failure late in the loop is exactly this shape. Check the server
   log for a stack trace at the same timestamp as the client error — this is the first thing to look at,
   and the cheapest.
2. **Byte-vs-character length mismatch.** If any layer sets `Content-Length` from a Java `String`
   length while the body is written as UTF-8, multibyte characters break the count. Scene payloads
   reliably carry non-ASCII from the LLM — `Duña`, U+2011 non-breaking hyphens, em dashes (see the
   SD-typography work in this same session). NOTE the direction of the reported error though: header
   **exceeds** body means the promised length is LARGER than what arrived, whereas a char-count/UTF-8
   mix-up would normally make it SMALLER. So this does not fit cleanly and may be a red herring.
3. **A filter or the container re-encoding the body after the length was set.** `TokenFilter`,
   `CorsFilter` and `ExpiresFilter` all wrap the response chain (see `web.xml`), as does gzip if
   enabled anywhere. Any of them altering the body after `setContentLength` produces this exactly.
4. **Timeout/abort mid-transfer.** Worth ruling out given `http.read.timeout` work elsewhere in this
   session, though that governs the server's OUTBOUND calls, not the response to the browser.

**How to narrow it quickly.** Capture the failing response in browser DevTools (Network → the
`extract-scenes-only` request) and compare the reported `Content-Length` against the actual received
size, then look for a server-side exception at the same timestamp. If the body is valid JSON that simply
stops early, it is (1). If the byte delta equals the number of non-ASCII characters in the payload, it
is (2). If the body is complete but the header is wrong, it is (3).

---

**2026-08-10 — STILL OPEN. Not reproduced. Candidates (2) and (3) measured and ruled out; (1) is now
the leading explanation, but that is inference, not evidence.**

Measured against the live Docker stack (nginx → Tomcat, through `TokenFilter` + `CorsFilter` +
`ExpiresFilter`), fetching a large JSON body from the same filter chain (`GET /rest/schema`,
271,956 bytes, 28 non-ASCII characters):

| | measured |
|---|---|
| `Content-Length` | **absent** — the response is `Transfer-Encoding: chunked` |
| `Content-Encoding` | absent (no gzip anywhere in the chain) |
| body | 271,956 bytes, decodes as UTF-8 cleanly, parses as valid JSON |

Two conclusions follow. Candidate **(2), byte-vs-character length mismatch, is ruled out** for this
chain — nothing is computing a length from a Java `String` length, because nothing is computing a
length at all. Candidate **(3), a filter re-encoding after the length was set, is ruled out** for a
large body — the framing is chunked and intact end to end. That also matches the entry's own note that
the reported direction (header LARGER than body) never fitted a UTF-8 mix-up.

If the browser saw a `Content-Length` at all, it was set on a *smaller* response (Tomcat buffers and
sets a length only when the whole body fits its output buffer, otherwise it switches to chunked), which
points squarely at **(1): an exception thrown after the headers were committed**, leaving the body
short. That is also consistent with two real aborts fixed in this same pass, both of which occur mid-
response on this exact endpoint's call graph: the KI-42 character abort and the
`SDUtil.createImage` `Integer`→`Double` `ClassCastException` (KI-51).

**What I did NOT do:** I did not reproduce the error itself. Reproducing it needs a real
`extract-scenes-only` run from the browser against a chat config wired to a reachable LLM, and the
browser-side `Content-Length`/received-bytes pair from DevTools. **Next step is unchanged and is the
cheapest one:** run one extraction from the Ux, and at the same timestamp check
`accountManagerService.log` for a stack trace. If KI-42/KI-51 were the aborts, this may already be
gone — but do not close it on that assumption.

Related: KI-44 (chat/picture-book convergence) and the scene-extraction cache in
`TestPictureBookCustom.getOrCreateCatatoneScenes`, which is the fastest way to reproduce an extraction
without paying for the LLM twice.

---

**2026-09-13 — CLOSED. The cause was the reverse proxy, not a server exception. The mechanism that
produced it no longer exists on this endpoint.**

While diagnosing an unrelated report ("Extract scenes failed: 504, no server-side error") the actual
cause of a late-in-extraction client abort on this exact endpoint was measured:

| | measured 2026-09-13 |
|---|---|
| run started | `16:28:26` |
| nginx returned `504` | `16:43:26` — **exactly 900s**, the then-current `proxy_read_timeout` |
| server logged `Chunk 11/17 processed` | `16:47:10` — four minutes AFTER the client gave up |
| server still calling the LLM | `16:52:24` |
| total expected duration | 17 chunks x ~80-110s = **~27 min** |

`POST /{workObjectId}/extract-scenes-only` was one synchronous request that wrote nothing until the
final chunk. nginx hit its read timeout, **synthesized its own response and closed the client
connection**, while Tomcat carried on. Nothing threw and nothing logged, because from the server's
point of view nothing had failed — which is precisely why this entry sat undiagnosed for a month with
"check the server log for a stack trace at the same timestamp" as its cheapest next step. There was
never going to be a stack trace.

**Why this explains candidate (1) without needing a server exception.** The 2026-08-10 measurement
above narrowed the field to "(1) an exception thrown after the headers were committed, leaving the
body short" — correct about the *shape* (headers committed, body truncated) and wrong about the
*agent*. A proxy read-timeout abort mid-response produces exactly that shape, with the proxy as the
cause. It also explains the two properties that never fitted: why it happened only "on conclusion of
scene extraction" (that is when the 900s wall was hit), and why no server-side error was ever found
at the matching timestamp.

**Why it is closed rather than merely mitigated.** Three changes, in increasing order of importance:

1. `proxy_read_timeout` 900s → 3600s (`src/docker/nginx.conf`). This only moves the wall; at the
   measured ~21 chars/sec it bounds extraction at roughly 75K chars / 38 chunks.
2. Extraction now checkpoints partial scenes to the database every 2 chunks, so even a killed process
   resumes instead of discarding the run (`PictureBookUtil.ExtractCheckpoint`).
3. **The wizard no longer holds a long request open at all.** `pictureBook.js doExtract()` calls
   `startExtractScenes()`, which POSTs `?async=true` and gets a `202 {jobId}` back immediately; the
   client then polls `GET /rest/job/{jobId}`. Every request in that sequence is short, so there is no
   long-lived proxied response for a read timeout to truncate. The synchronous path still exists for
   backward compatibility and short text, and remains subject to the (now much larger) proxy timeout.

**What I did NOT do — read this before reopening.** I did not reproduce the original browser-side
`Content-Length header of network response exceeds response Body` message, and I did not capture the
`Content-Length`-vs-received-bytes pair from DevTools that this entry asked for. What was measured is
the 504/server-continues-working behaviour on the same endpoint at the same point in the run, plus the
fact that the long-lived response is gone. So: the cause is identified with real evidence and the
mechanism is removed, but the literal symptom string was never seen again under instrumentation.

**If it recurs** — on the synchronous path, or on any other endpoint — the diagnosis is now cheap and
should start with the proxy, not the application: check the nginx access/error log for a `504` at the
client's timestamp and compare the elapsed time against `proxy_read_timeout`. An application error at
that timestamp would be a genuinely different finding. See `aiDocs/PictureBookAsyncJobDesign.md`.

### KI-53. Composite prompt carried each character's OWN baked-in art style — three styles in one image — FIXED ✅ (2026-08-10, Stephen, live)

Reported from a live FLUX composite while the book and both portraits were configured as
`photograph`:

```
The first person is 8k ... circa 2500 AD.
  Comic book panel in Archie Comics style from the manga-influenced Western 2000s ...
The second person is 8k ... Dystopian North American city.
  Fashion photography for CR Fashion Book in 1950s New Look elegance style by Cindy Sherman.
... Photograph taken with a Polaroid SX-70,Nikon F camera ...        <- the book's ACTUAL style
```

A character's narrative bakes in a style clause at CREATION time from a **random** config
(`NarrativeUtil.getSDPrompt` → `getSDConfigPrompt(randomSDConfig())`). The portrait path already
strips that before applying the book style (`buildPortraitPrompt` →
`appendConfigStyleOnce(stripTrailingConfigStyle(...))`), but `resolveSceneCharacter`'s scene-narration
path never did — its comment asserted `physicalDescription`/`outfitDescription` were
"style/setting-free", which was simply not true of stored data. So every character dragged its own
style into the composite, on top of the book's.

**Fix:** `resolveSceneCharacter` now applies `stripTrailingConfigStyle(sceneNarration)` before
returning. Order matters and is documented at the call site: it must run **before** the FLUX/Kontext
SDXL-weighting strip, while `getSDConfigPrompt`'s balanced parentheses are still present — that is the
only thing distinguishing a style clause from ordinary description, and it is exactly why the clauses
appear unparenthesised in the report.

**Verified:** `TestKi53PerCharacterStyleIsStrippedFromSceneNarration` builds a character description
plus a real generated clause for **all ten** styles (comic and fashion among them — the two from the
report) and asserts the clause is gone while the description survives.
`TestKi53StripIsNoOpOnStyleFreeNarration` pins that plain prose is not truncated.

### KI-54. `TestPictureBookFull` had 11 red tests, all of them mine — FIXED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-55. Composite defaulted to FLUX Kontext with an uninstalled checkpoint — every default composite was refused — FIXED ✅ (2026-08-10, Stephen) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-56. Changing the SD style from the Ux produced a clause containing the literal text "null" — FIXED ✅ (2026-08-10, Stephen)

"The composite image style gets perverted somewhere from the Ux." Two halves, both fixed:

**Server.** Every branch of `SDUtil.getSDConfigPrompt` concatenates its per-style detail fields
straight into the clause, with no null guard. A config whose style was CHANGED carries the previous
style's details and none for the new one, so it rendered as
`(Comic book panel) in (null) style from the (null) with (null).` — literal "null" text sent to the
image model. `getSDConfigPrompt` now calls `fillStyleDefaults(cfg)` before composing; it only fills
MISSING fields, so an explicitly configured detail is never overwritten.

**Ux.** `SdConfigPanel`'s style picker set `config.style` and fired `onChange` without repopulating
the new style's detail fields — the thing that created the incomplete config in the first place. The
picker now calls `am7sd.fillStyleDefaults(config)` on change.

**Verified:** `TestKi56StyleClauseNeverContainsLiteralNull` walks all ten styles with a bare
style-only config and asserts no `(null)` survives; `TestKi56StyleChangeProducesTheNewStyleClause`
switches photograph → comic on a record still carrying the photograph details and asserts the clause
describes the NEW style and contains no null.

### KI-57. Changing style mid-run kept regenerating with the OLD style (cached prompts) — FIXED ✅ (2026-08-10, Stephen) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-58. ImageIO shutdown hook REGISTERED providers under a "deregistering" log line — FIXED ✅ (2026-08-10, Stephen) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-59. No exported test image shows the landscape actually integrated into the composite — OPEN (2026-08-10, Stephen)

**Stephen's observation, not mine:** none of the images the tests exported show a composite that
successfully integrated the landscape. He also noted the caveat himself — *"those are also old
tests"* — so the artifacts may be evidence about superseded code paths rather than about the current
pipeline. **Deliberately NOT fixed this pass; recorded for a fresh look.**

**What I can state factually (code-level, verified):**

- **No test anywhere asserts landscape integration.** Every composite/landscape assertion in
  `TestPictureBookFull` is existence-only — `assertFalse(landImages.isEmpty())`,
  `assertNotNull(landscapeBytes)`, `assertFalse(compImages.isEmpty())`,
  `assertNotNull("Should produce a final composite image", imageObjectId)`. The single
  content-sensitive one (`:1233`) asserts two composites *differ*, not that either contains the
  setting. So a composite that silently dropped the landscape would pass every test we have. This is
  a genuine coverage hole regardless of what the images show.
- **The exported artifacts came from paths that are no longer the default.**
  `TestLiveSwarmCompositeImg2ImgDiagnosticProbe` deliberately exercises the **classic** pipeline
  (landscape as an img2img *init image* at `initImageCreativity=0.85`), and `kontext-*.png` in
  `AccountManagerObjects7/kontext-test-output/` is dated 2026-08-09 and comes from the **Kontext**
  path, now `@Ignore`d as superseded. KI-55 changed the default composite to **flux2**, where the
  landscape is a *reference image*, not an init image — a structurally different mechanism. Whether
  current flux2 composites integrate the landscape is **unknown and untested**.
- **A concrete candidate to check first:** `flux2IncludeLandscapeRef` has no schema default
  (deliberately), so `SceneCompositeUtil` falls back to `Flux2Defaults.includeLandscapeRef()`, which
  reads `olio/sd/flux2Defaults.json` → currently `true`. If that resource is ever edited to `false`
  (it is documented as the primary speed lever, ~40s per reference), the landscape reference is
  suppressed and the setting reaches the model **as prompt text only** — which would look exactly
  like "the landscape was not integrated". `SceneCompositeUtil` logs
  `"landscape reference SUPPRESSED by flux2IncludeLandscapeRef=false"` when that happens, so the log
  settles it in one line.

**What I did NOT do:** I did not visually inspect the exported images, and I did not generate a
current flux2 composite to compare. Per the project's own standard, decode-succeeded assertions are
not proof for an image pipeline — someone has to look.

**Next steps, in order:**
1. Generate ONE flux2 composite with the current defaults and look at it, checking the log for the
   `landscape reference SUPPRESSED` line first (free, and it may end the investigation).
2. If the landscape genuinely isn't landing, compare `buildFlux2References`' reference ordering and
   `flux2ReferenceSize` letterboxing against the FLUX.2 guidance — the setting reference is the third
   one, and reference order matters to edit models.
3. Add the missing assertion in whatever form is honest for an image pipeline (a human-inspected
   fixture comparison, or at minimum asserting the request actually carried three references when
   `flux2IncludeLandscapeRef` is on) — the existence-only checks above cannot catch this class of bug.

Related: KI-47 (the four SD-session changes still needing a live look, one of which is
"`PictureBookUtil`'s flux2 branch now routes through `SceneCompositeUtil`" — same pipeline, also
unverified) and KI-54 (the stale-test cleanup that explains why these exports are old).

### KI-60. Narrative creation is wrong — duplicate-key INSERT on re-create, and my recovery adopts the WRONG GROUP — OPEN, HIGH — **Stephen investigating** (2026-08-10)

> **CHARACTERIZATION RESULTS — 2026-08-14.** A dedicated suite,
> `AccountManagerObjects7/src/test/java/org/cote/accountmanager/objects/tests/TestPathUtilBehavior.java`
> (15 cases, live `am7db`, non-admin users, uuid-scoped scratch trees), was written to reproduce this
> entry's theories. Its path oracle is `materializedPath()` — it rebuilds the path by walking `parentId`
> out of the DB with `setCache(false)`, so it does not trust the virtual `path` field computed by the
> machinery under test. **Two of this entry's standing theories are now eliminated, and three separate
> defects were proven.** Read this before spending more time on the entry below.
>
> **ELIMINATED — the `CacheDBSearch` query-key theory.** Driving the exact lookup `makePath` uses
> (`findByNameInParent(auth.group, parent, <name>, "DATA", org)`) across the full KI-60 sibling set
> (`Apparel, Wearables, Qualities, Narratives, Profiles, Statistics, Instincts, Personalities, States`)
> in the reported order returned the correctly-named row every time; the identical sequence with
> `setCache(false)` returned **the same ids**. Two code facts agree: `QueryUtil.fieldKey()` appends the
> field **value** (`QueryUtil.java:137-157`), so the key distinguishes names; and
> `CacheDBSearch.addToCache` only caches when `count > 0`, so **a miss is never cached and the cache
> cannot manufacture a false miss.** Do not add cache workarounds.
>
> **NOT REPRODUCED — the wrong-*name* adoption.** With the sibling set present and `Narratives` arranged
> so the DATA lookup misses it, the recovery fired and `findExistingNode` adopted the **correct**
> `Narratives` (name, parent and org all matching). *Honest caveat:* that repro forces the miss with a
> **mismatched-type** row, whereas the live case is a `Narratives` row already `DATA` missed by a `DATA`
> lookup — a condition that could not be produced by any means tried. So this is "not reproduced under a
> different pre-state", **not** "disproven". A setup capable of showing it would need the live org-3 data
> (ids 151 vs 1049, ~900 apart — consistent with `Narratives` recreated long after `Apparel`), a
> long-lived JVM where a cache entry predates the delete by more than `CacheDBSearch.checkCache()`'s 360s
> age flush, and `PictureBookUtil.reset()`'s actual delete rather than a single `deleteRecord`.
>
> **PROVEN — three real defects, all now fixed or being fixed:**
> 1. **`~` expansion re-emits the whole path beneath itself.** `makePath` performs **no normalization**:
>    `~` is textually replaced by the home path (`PathUtil:72-88`), split on `/`, and each segment
>    resolved/created under the previous — with no check that the remainder already begins with the home
>    path. `~/home/<user>/X` resolves to `/home/<user>/home/<user>/X`, returning an ordinary non-null
>    group with **no signal to the caller**. This is Stephen's separately-reported "a whole path emitted
>    under a sub path". It is a **live input shape**: `PathProvider.provide:53-60` writes the *expanded
>    absolute* path back onto the record and `RecordUtil.resolveUserPath:839-848` expands the same way,
>    while ~15 sites build paths as `"~/" + value` (`CharPersonFactory:35,44-50`,
>    `PictureBookUtil:2290,2311`, `VaultService:338,388,453,570`, `RecordUtil:139`). *Which* production
>    caller performs the round-trip was **not** identified — every model-declared `group` hint is a bare
>    single segment, so those concatenation sites are safe today.
> 2. **The type-mismatch recovery returns the wrong type as if it satisfied the request.** The unique
>    constraint is `(name, parentId, organizationId)` — **type is not in it** — while the lookup
>    (`PathUtil:130`) **is** type-filtered. So a `DATA` request whose sibling row is `BUCKET` can never
>    find it, can never insert it, and the recovery (`:172-200`, `findExistingNode:236-251`) adopts on the
>    constraint key alone and hands back a `BUCKET`. *(Stephen: "it matched on the name but the sub type
>    wasn't specified.")*
> 3. **The recovery is not idempotent** — the direct consequence of (2), and **this is exactly this
>    entry's "the duplicate-key INSERT is still ATTEMPTED on every run"**. The second `makePath` for an
>    already-resolved path re-attempts the insert and collides again, because nothing ever repairs the
>    condition that made the lookup miss.
>
> **NEW DEFECT, not previously catalogued — the `utype` override.** `PathUtil:113-120` overrides the
> **lookup** type to `DATA` for any segment named `home` or named after the owner, but `:151-153`
> **creates** with the *original* requested type. A non-DATA request whose path contains such a segment
> therefore writes a node its own lookup can never match — a **deterministic instance of this entry's
> otherwise-unexplained "a lookup that fails to see a row which is present", with no hand-placed row and
> no cache involved.** It reaches only non-DATA group requests (`BUCKET` — custom collections such as
> Favorites; `USER`/`ACCOUNT` — mostly IAM/PBAC), which are comparatively rare, so it is **unlikely to be
> the live KI-60 cause** and is being fixed on its own merits.
>
> **STILL UNEXPLAINED:** the live miss itself — a `DATA` lookup failing to see a `DATA` row. None of the
> above accounts for it.
>
> **Also found, not changed:** `findPath` (`:55-57`) is **not synchronized** — it calls the private
> overload directly, bypassing the monitor `makePath` holds at `:62`, so `synchronized` does not
> serialize reads against in-flight creates. Untested (needs a concurrency harness); flagged because
> `PathUtil.makePath` is a JVM-global monitor and changing the locking has broad consequences.

Reported live from the running service:

```
DBWriter - java.sql.BatchUpdateException: Batch entry 0
  INSERT INTO A7_auth_group_0_1 (... 'Narratives' ... organizationId 3 ... parentId 31 ...
   urn 'am6:auth.group.data:public:home.steve.narratives')
  was aborted: ERROR: duplicate key value violates unique constraint "a7_auth_group_0_1_ne_pd_od_1_idx"
  Detail: Key (name, parentid, organizationid)=(Narratives, 31, 3) already exists.
PathUtil - Write of auth.group node Narratives in parent #31 lost to an existing record (#151);
  adopting it rather than returning an unpersisted node
```

**Two separate problems, and the second one is mine and is worse than the bug it replaced.**

**1. The KI-42 fix works as designed, but only as a safety net.** The `adopting it` line is the new
`PathUtil.makePath` recovery firing: no phantom group id is returned any more, so the character is not
lost. But the duplicate-key INSERT is still ATTEMPTED on every run — the lookup still misses a row that
exists. KI-42 fixed the *consequence*, not the *cause*. The cause remains unknown: a
`findByNameInParent(auth.group, 31, "Narratives", "DATA", 3)` that fails to see a row which is present
and is typed `DATA`.

**2. THE RECOVERY ADOPTS THE WRONG GROUP.** Verified directly against the live database:

```
 id   |    name    | parentid | organizationid | type
------+------------+----------+----------------+------
  151 | Apparel    |       31 |              3 | DATA
 1049 | Narratives |       31 |              3 | DATA
```

The Narratives group under (31, 3) is **#1049**. `findExistingNode` returned **#151, which is
`Apparel`** — a different group entirely. So instead of a phantom id, narratives are now filed into
the Apparel group. That is silent data misplacement, and it is a regression introduced by my KI-42
recovery path, not a pre-existing condition. **This should be fixed before the KI-42 change is relied
on.**

**REPRODUCTION STEPS (Stephen, 2026-08-10):**

1. Create a picture book.
2. Extract scenes and characters.
3. **Delete the picture book.**
4. Try to add it again — *the name does not matter, changing it makes no difference.*

The delete-then-recreate cycle is the trigger. Note that step 4 failing regardless of the book NAME
rules out anything scoped to the book group: the group that collides (`Narratives` under the USER's
home, parent 31) is user-scoped, not book-scoped, so a fresh book name reuses the same target.

**STEPHEN'S DIAGNOSIS — treat this as the primary lead, ahead of anything below:** *"however you are
trying to add the narrative is wrong."* The narrative is being created by
`PictureBookUtil.createPersistedForeignInstance` — a hand-rolled
`Factory.newInstance(path) + AccessPoint.create` pair written for PictureBook — when the codebase
already has the pattern that works: **`NarrativeUtil.getCreateNarrative(OlioContext, List<BaseRecord>,
String setting)`** (`NarrativeUtil.java:1063`), used by `SDUtil.generateSDImages`/`generateSDFigurines`
and the rest of Olio. The fix direction is to use the existing pattern rather than keep repairing the
bespoke one.

This was already recorded as standing guidance before this session ("search existing Olio utils first
— `NarrativeUtil.getCreateNarrative`/`RecordUtil.patch`/`Queue` already solve nested-record
persistence; don't hand-roll") and I did not follow it: the 2026-08-10 pass added
`prepareForeignSubModelGroups` to pre-resolve groups for the hand-rolled path instead of replacing
that path with the working one. Both KI-42's residual INSERT and the wrong-group adoption live in that
bespoke code.

**Stephen is investigating this one himself.** Do not start a competing fix.

**Secondary observation — UNPROVEN, do not promote it without evidence** (this session already lost time to
exactly that mistake): the search cache. `CacheDBSearch` caches `QueryResult`s by query hash, and a
picture-book run resolves a whole series of sibling groups through the same shape of call —
`findByNameInParent(auth.group, 31, <name>, …)` for Apparel, Wearables, Qualities, Narratives,
Profiles… If the cache key does not distinguish the `name` VALUE, every later lookup returns the first
cached sibling. That would explain both symptoms at once: the type-filtered lookup missing Narratives,
and the type-less re-read returning Apparel. `CacheDBSearch` already carries a
`MISMATCHED CACHED RESULT TYPE` guard for a related transposition problem, which is suggestive but not
proof. **Check the query-key construction in `Query.key()`/`CacheDBSearch` before writing anything.**

**Minimum safe change, whatever the root cause turns out to be:** `PathUtil.findExistingNode` must
VERIFY the record it re-read before adopting it — confirm `name`, `parentId` and `organizationId`
match what was requested, and return null (a clean failure) rather than adopt a mismatch. A
get-or-create recovery that can hand back a different object is worse than one that fails loudly. A
targeted repro should also re-read with `setCache(false)` to confirm or eliminate the cache in one
step.

Also relevant to the delete-then-recreate trigger: `PictureBookUtil.reset()` (KI-32) deletes the book
group, and the search cache is not obviously invalidated for the sibling-group lookups that follow.

Related: KI-42 (the fix this exposes), and the `Query`/cache notes in `.claude/rules/model-api.md`
("`/rest/model/search` is cached by query key — set `cache:false` for views that must see
just-created/edited/deleted records").

### KI-50. `PolicyUtil`'s "Group could not be found" diagnostic NPEs on any model without a `urn` — FIXED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-51. `SDUtil.createImage` threw `ClassCastException: Integer cannot be cast to Double` on every portrait — FIXED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-52. Docker image could not start from a Windows checkout: CRLF entrypoint — FIXED ✅ (2026-08-10) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-64. Chat scene generator's SD form mishandles sliders — defaults don't display correctly, and generation then fails with an imaging error — RESOLVED 2026-10-07 (2026-08-12, Stephen)

**Resolution (2026-10-07, verified by tests, not by reading):** the two pointers below were both real
and both are fixed in committed code. (1) `SdConfigPanel.rangeInput` no longer displays `min` for an
unset field — it displays the shared `RANGE_DEFAULTS` (`steps` 20, `refinerSteps` 20, `cfg` 7,
`refinerCfg` 7, `denoisingStrength` 0.75) through `rangeValue()`, and the live-value label reads the
same function, so label, slider and spinner can no longer disagree (`components/SdConfigPanel.js:149-178`).
(2) `cfg`/`refinerCfg`/`steps`/`refinerSteps` sliders are integer-stepped within the model bounds
(1-20 / 1-100), so a drag can no longer produce a value the model rejects. Verified by
`src/test/sdConfigPanelDefaults.test.js` (3), `src/test/sdConfigSliderBounds.test.js`,
`src/test/rangeSliderConverge.test.js`, and `src/test/sdConfigPanelLandscapeToggle.test.js`
("KI-64 every range label shows the same number the slider and spinner carry": explicit config, empty
config, and inst-driven config — 3 tests), plus the live chat round trip in
`e2e/sdConfigLandscapePersist.spec.js` (steps edited to 13 through the panel's own `oninput`, persisted,
reloaded = 13). Vitest line: `Tests 17 passed (17)` (with sceneGeneratorPersist); Playwright `1 passed`.

Stephen's report: on the **chat** scene generator's SD config form, the sliders are not being used
correctly — default values don't show correctly — **and the consequence is an imaging error**, i.e.
this is not cosmetic; the wrong/absent value reaches the image request.

**Not diagnosed — pointers only, nothing verified below.** Chat renders the shared panel
(`chat/SceneGenerator.js:259` → `components/SdConfigPanel.js`), the same component the picture book
uses (`workflows/pictureBook.js:950`), so a chat-only symptom suggests the difference is in what chat
*feeds* the panel, not the panel's markup. Two things a next pass should check before assuming a
renderer bug:

- `SdConfigPanel.rangeInput` (`components/SdConfigPanel.js:109-121`) displays `min` whenever
  `config[key] == null`, and only writes `config[key]` on `onInput`. So an unset field renders at its
  minimum while the entity still holds `null`/absent — the displayed value and the value actually sent
  are different, with no UI cue distinguishing them. That is the same "default substituted silently,
  looks plausible, indistinguishable from real data" shape as KI-16 Finding B, and it is a plausible
  route from "default doesn't show correctly" to a rejected image request.
- `ensureSdConfig` (`chat/SceneGenerator.js:61-101`) overlays saved tweaks onto a server template but
  **skips any stored value that is `undefined`/`null`/`''`** (`:84`) and skips `model`/`refinerModel`
  (`:54`, `:81`) — deliberate, per the HISTORY comment at `:40-54`. Combined with
  `pinChatSceneDefaults` forcing `compositeMode="flux2"` and `hires=false` (`:30-38`), the FLUX.2
  fields (`flux2Cfg`, `flux2Steps`, `flux2ReferenceSize`, …) are exactly the ones most likely to be
  absent from the template/overlay and therefore rendered-at-min-but-sent-as-null.

Related: KI-16 Finding C (the slider-implementation convergence, which `SdConfigPanel`'s
`rangeInput` was folded into), KI-43 (a disconnected denoise slider in `reimageApparel.js` — same
class), KI-51 (an int/double type trap on `cfg` that killed image requests before any socket opened),
KI-55 (a default that pointed at an uninstalled checkpoint, so every default composite was refused).
KI-65 below is the other half of Stephen's report.

### KI-65. Chat's SD config does not persist — it should, the same way reimage/reimageApparel do — RESOLVED 2026-10-07 (2026-08-12, Stephen)

**Resolution (2026-10-07):** chat persists server-side as `olio.sd.config` records via
`am7sd.saveConfig/loadConfig` — per-chat `sdcfg-chat-<chatConfig objectId>` plus the optional
chat-global `sharedChatSD.json` (`chat/SceneGenerator.js:25-33,103-158`); the `am7.sdConfig`
localStorage key is gone. **One further defect was found and fixed on 2026-10-07 by the live test:**
`overlaySaved` only copied a stored key when it was already `in` the template object, but
`GET /olio/randomImageConfig` serializes only the fields the server explicitly set (measured: no
`steps`/`cfg`/`refinerSteps`/`width`/`height`), so every saved numeric tweak was dropped on reload —
"persisted" but never restored. Membership is now checked against the client `olio.sd.config` model
(`isSdConfigField`, `chat/SceneGenerator.js`). Verified by `src/test/sceneGeneratorPersist.test.js`
(8 tests, incl. "overlays saved MODEL fields the partial server template does not carry") and live by
`e2e/sdConfigLandscapePersist.spec.js` as the shared user: toggle + steps=13 → `persistConfig()` → REST
read of `sdcfg-chat-<key>` with `cache:false` shows `steps 13 / skipLandscape true /
flux2IncludeLandscapeRef false` → module reset → `ensureSdConfig()` reloads those values while keeping
the template's node-valid model (`juggernautXL_ragnarokBy.safetensors`); `localStorage.am7.sdConfig`
is null. Result line: `1 passed (4.9s)`.

Stephen's report: the SD config doesn't persist for chat, and it should.

**Pointers, not a diagnosis.** Chat is the only SD surface that persists to **`localStorage`**
(`chat/SceneGenerator.js:18` `SD_CONFIG_KEY = "am7.sdConfig"`, written by `saveConfig` at `:103-117`,
read back by `ensureSdConfig` at `:74-88`). Every other SD surface persists **server-side** as a named
`olio.sd.config` under `~/Data/.preferences` via `am7sd.saveConfig`/`loadConfig`
(`components/sdConfig.js:94-163`) — `workflows/reimage.js:144,238,495-497,829-831` (per-character plus a
shared `sharedSD.json`) and `workflows/reimageApparel.js:35,168,216` (`sharedApparelSD.json`).

So chat's config is per-browser, lost on a storage clear or a different machine/profile, and invisible
to the server. Note also that `ensureSdConfig` drops stored `null`/`''` values and never restores
`model`/`refinerModel` (`:54`, `:81`, `:84`) — intentional for the reasons in the `:40-54` HISTORY
comment, but it means "I changed a field and it came back" is expected behaviour for *some* fields even
before this issue, which will confuse the repro if not accounted for.

**Fix direction (not implemented):** move chat onto `am7sd.saveConfig`/`loadConfig` with its own named
config (e.g. `sharedChatSD.json`, mirroring the existing shared configs) so it uses the same
persistence the rest of the SD surfaces already do, keeping the deliberate model/refinerModel exclusion
intact. Overlapping with KI-64 — a persisted config that round-trips through the model is also the path
that would stop unset slider fields from being invented at render time.

### KI-66. Include/exclude landscape in composite creation must be a config option in the Ux — RESOLVED 2026-10-07 (FEATURE REQUEST 2026-08-12, Stephen)

**Resolution (2026-10-07):** `SdConfigPanel` renders a "Skip landscape" checkbox next to `hires`
(`components/SdConfigPanel.js:394-410`) whose handler writes `skipLandscape = checked` and
`flux2IncludeLandscapeRef = !checked`. **It was non-functional in the inst-driven panels (pictureBook,
chapBook) until 2026-10-07:** exactly as the "what's missing" paragraph below predicted, the client
`olio.sd.config` block in `core/modelDef.js` had no `skipLandscape`/`flux2*`/`kontext*`/`compositeMode`
fields, so the `instConfig` proxy had no property for them and the write landed on a throwaway object
(chat, config-driven, was unaffected). The 22 missing server fields were added to `modelDef.js` with
the server's types/bounds and **no client default** on `flux2IncludeLandscapeRef`, `flux2Cfg`,
`flux2Steps`, `flux2ReferenceSize`, `flux2Width`, `flux2Height` (so the `flux2Defaults.json` fallback
stays live; the server treats null/0 as unset, `SWUtil.java:208-217`, `SceneCompositeUtil.java:159-163`).
Verified by `src/test/sdConfigPanelLandscapeToggle.test.js` (model parity, inst-driven toggle writes
both fields to `inst.entity` and `inst.changes`, config-driven toggle — 6 tests) and live by
`e2e/sdConfigLandscapePersist.spec.js` (the toggle round-trips through the server as a real
`olio.sd.config` record; see KI-65). Open follow-up, not done here: `forms.sdConfig` (`core/formDef.js`)
still does not list the new fields, so the generic `/view/olio.sd.config` editor does not show them —
only `SdConfigPanel` does.

Stephen: the include/exclude-landscape choice (boolean/checkbox) for composite creation needs to be a
**config option exposed from the Ux**, not something only settable in code/config files.

**The backend already supports it; only the Ux exposure is missing.** Verified by reading the code:
- `olio.sd.config` declares the field — `flux2IncludeLandscapeRef`,
  `AccountManagerObjects7/src/main/resources/models/olio/sd/configModel.json:359`. Its description
  states the intent (setting fidelity vs. GPU cost — it's the primary speed lever for picture-book
  runs) and states that it deliberately carries **no schema default**, because a default is never null
  and would make the `flux2Defaults.json` fallback dead.
- The composite path honours it — `SceneCompositeUtil.java:111-131` reads
  `sdConfig.get("flux2IncludeLandscapeRef")` and falls back to `Flux2Defaults.includeLandscapeRef()`
  (`Flux2Defaults.java:120`, backed by `olio/sd/flux2Defaults.json:36`, currently `true`) only when the
  config value is null; `false` drops the landscape reference and logs that the setting is then carried
  by prompt text only.
- Coverage exists — `TestFlux2Composite.java:373-415` asserts both directions.

**What's missing (checked, not assumed):** there is no control for it anywhere in `AccountManagerUx752/src`.
`grep flux2` over `src/` returns only `compositeMode = 'flux2'` assignments plus a comment
(`chat/SceneGenerator.js:35,45`, `workflows/pictureBook.js:182,1420`). The shared panel
`components/SdConfigPanel.js` renders exactly one checkbox, `hires` (`:320`) — see `checkboxInput` at
`:123`. And the client's copy of the schema is stale on this point: the `olio.sd.config` block in
`core/modelDef.js:9933-10224` contains **zero** `flux2*` fields, and `forms.sdConfig`
(`core/formDef.js:769`) declares none either. That last part matters for implementation, because
`SdConfigPanel`'s `instConfig` proxy only defines properties for `inst.fields`
(`components/SdConfigPanel.js:156-174`) — a field absent from the form/model def is not reachable
through the `inst` path even when the server template carries a value for it. This is the hand-curated
`modelDef.js` divergence already recorded in `AccountManagerUx752/CLAUDE.md`.

**Fix direction (not implemented):** add `flux2IncludeLandscapeRef` to the client model/form defs and a
checkbox next to `hires` in `SdConfigPanel`, leaving the value **null/unset by default** so the
`flux2Defaults.json` fallback keeps working (setting a client-side default would reintroduce exactly the
dead-fallback problem the schema comment warns about). Whatever lands must also actually persist —
which for chat means KI-65 first, or the toggle resets per browser.

Related: KI-64/KI-65 (the other two items from this report), KI-59 (no exported test image yet shows the
landscape genuinely integrated into a composite — this toggle is the switch that test would need to
flip), KI-55 (a composite default that silently refused every generation).

---

### KI-67. `AccessPoint.list` performs NO per-record authorization — an org-wide list returns another user's group-scoped records — OPEN, PLATFORM (2026-08-16, found running the phase-2c PictureBook 2 tests; disposed for PB2 on 2026-08-17)

**Measured on `am7db` with two users in one organization.** A by-objectId read of user A's
`olio.pb.node` as user B is correctly `AUDIT DENY`. An org-wide list of the same model with an explicit
numeric `organizationId` condition returns it, `AUDIT PERMIT`.

**Mechanism, read out of the code rather than inferred.** `AccessPoint.find` (`:480-523`) authorizes the
query shape **and then** runs `AuthorizationUtil.canRead` on the result before returning it
(`:511-517`). `AccessPoint.list` (`:623-636`) authorizes the shape via `authorizeQuery` and returns
whatever `search` returned, **unfiltered**. `count` (`:607-622`) is the same shape.

**This is pre-existing, general to every group-scoped model, and partly deliberate.** The design note at
`AccessPoint.java:600-605` records the history: AM5 restricted lists to the parent or group, AM6 used an
elaborate dynamic SQL evaluation, and AM7 settled on assembling a policy from the query "so that at least
one policy check becomes required to perform the action." So `list` authorizes a **query shape** by
design. What is defective is the consequence: an explicit `organizationId` condition satisfies PBAC's
query requirement while being neither a tenancy nor a compartment filter, so any authenticated user in an
organization can enumerate group-scoped records they cannot read by identity.

**Pinned, not left red:** `TestPbSecurity#case02_theListPathIsNotASecurityBoundary_MEASURED_DEFECT`
asserts the current (wrong) behaviour as a labelled characterization, the same way
`TestPbModelSchema#TestSdConfigFieldsAreSerializedNotForeign` pins a known-wrong shape. It will fail the
day this is fixed, which is the point.

**Disposition for PictureBook 2 (2026-08-17) — constrain at the utility layer so phase 3/4 are unblocked;
`AccessPoint.list` not changed in that phase.** Every PB2 list is reached from an authorized
`AccessPoint.find` of the book (§5.6b's root-reference principle: authorize the root by identity, then
list inside its compartment), and phase 4's endpoints take a **book objectId**, `find` it, and delegate to
the Objects7 utility. Phase 4 must not expose the generic `/rest/model/search` over `olio.pb.*` and must
not list on a caller-supplied `groupId`/`organizationId`. Full reasoning in `archive/PictureBook2Plan.md`
Appendix D (archived 2026-11-14).

**CORRECTION 2026-08-17 (Stephen) — the cost argument against fixing `list` was WRONG, and it was the
load-bearing one.** The disposition originally claimed that per-record filtering means an
`AuthorizationUtil.canRead` policy evaluation **per row**. It does not: for a **parent- or
directory-scoped** record the check resolves **at that level first**. `PolicyUtil.java:761-789` rewrites
the policy's resource to the **group's urn** for anything inheriting `data.directory`
(`policyBase = g.replaceAll(grp.get(FIELD_URN))`), and `:795-804` does the same through `parentId` for
anything inheriting `common.parent`. N records in one group therefore share **one** policy key — one
evaluation, then decision-cache hits; the per-row cost is a cache lookup plus a `conditionalPopulate` of
identity fields (`AuthorizationUtil.java:158`). ⇒ **Fixing `list` is materially cheaper than claimed, and
whether to fix it is reopened.** The only genuine remaining consideration is that rows would stop
appearing in existing lists — which is the defect, not a regression, but is still a product-wide change
deserving its own baseline rather than riding in on a PictureBook phase. **Recommendation is now to fix
`list`**, leaning on that group-level resolution.

**DECIDED AND IMPLEMENTED 2026-08-17 (phase-4 prep): `list` now applies the same read decision `find`
applies, to each returned row.** `list` calls a new private `filterReadable` that runs
`AuthorizationUtil.canRead` on each row and drops the denials, immediately after `search`. `count` is
unchanged.

**It is NOT "per-record" filtering, and calling it that overstates it (Stephen, 2026-08-17 — my error,
corrected).** For anything inheriting `data.directory` or `common.parent`, `canRead` rewrites the policy
resource to the **group's** (or parent's) urn — `PolicyUtil.java:761-789` and `:795-821`, the same mechanism
that makes the cost acceptable. So the decision is a **compartment** decision: two records in one group can
never get different answers, and nothing here enforces record-level ownership *within* a group. What the fix
closes is the discrepancy that `find` applied the compartment check and `list` did not — it makes `list`
exactly as strong as `find`, no stronger. Every `olio.pb.*` model inherits `common.groupExt`, so the book
compartment is precisely what is now enforced, which is what PB2 needed.

**The cost question, settled with a number instead of an argument.** Both previous positions were asserted
without one. Measured by `TestPbSecurity#case11_listFilteringCost_MEASURED` on `am7db`: **96 rows across 2
distinct groups, filtered list 22 ms vs unfiltered `search` 18 ms ⇒ ~0.04 ms per row**. The original cost
objection is void — and the reason it is void is the same group-urn rewrite above, which is why the two
points are one point, not two. **One correction to the retraction's wording, because it matters to anyone
extrapolating:** there is **no policy DECISION cache**. `PolicyUtil.policyBaseMap` (`:125`) caches only the
raw policy *template text* by resource name, and `evaluateResourcePolicy` (`:368-384`) re-runs
`getResourcePolicy` — including a full `JSONUtil.importObject` of the policy JSON at `:830` — plus an
evaluator pass on **every** call. What is genuinely shared across rows in one group is the resolved policy
*resource* and the DB reads underneath `checkEntitlement`, through the participation/query cache. Cheap in
practice; repeated per-row work, not a cache hit.

**Three residues, open, none closed by this fix:**
0. **Record-level isolation inside one group is still not enforced anywhere** — not by `list` and not by
   `find` either, since both resolve the same group-level policy resource. Anyone who reads "list is now a
   security boundary" as "records are individually protected" is being misled; the boundary is the group.
1. **`count` is still unfiltered** and cannot be without materialising every row, so a caller still learns
   **how many** records exist that it may not read. Asserted as a measured fact in `case02` (A and B both
   count 99 org-wide `olio.pb.node` rows while B's filtered list returns far fewer).
2. **The filter runs after `LIMIT`/`OFFSET`**, so a paged request can return a short page while
   `totalCount` reports the unfiltered total — pages get holes. The clean fix is a SQL-level group/parent
   restriction, which is what AM5 did and what the design note at `AccessPoint.java:600-605` deliberately
   moved away from. Separate work.

**Baseline actually run, and what was NOT — the honest limit of this change.** Green: `TestPbGraph` 15/15,
`TestPbSecurity` 11/11 (including the rewritten `case02`), the PictureBook 2 suites, and the Objects7
non-regression gate. **Not run: every other test class that calls `AccessPoint.list`** —
`TestAccessPoint`, `TestData`, `TestMembership`, `TestProfile`, `TestStream`, `TestValidationRules`,
`TestBulkOperation`, `TestAccessApproval` — because **all eight are `<exclude>`d in
`AccountManagerObjects7/pom.xml`** and `-Dtest=` does not override a pom exclude. No Ux752/Playwright
list-view baseline was run either. The product-wide baseline this change "wants" is therefore **still
owed**; un-excluding those eight is the cheapest way to get most of it.

`TestPbSecurity#case02` was renamed from `..._theListPathIsNotASecurityBoundary_MEASURED_DEFECT` to
`case02_theListPathNowEnforcesTheCompartmentBoundary`, as its own javadoc instructed if the leak were
closed — "compartment", not "per record", because A and B own different books and therefore different
groups, which is the only thing that case can demonstrate.

**Residual risk (still open):** `count` remains an enumeration oracle, and any endpoint listing
group-scoped records should still constrain by `groupId` rather than leaning on `list`. The PB2 utilities
and `PbServiceFacade` do, deliberately, so the book compartment does not depend on this platform behaviour
continuing to hold.

Related: `.claude/rules/model-api.md` ("`AccessPoint.list` is NOT a per-record authorization boundary",
added in phase 2c — **now stale; it describes the pre-fix behaviour and needs updating**), KI-63
(PictureBook images not compartmentalized).

**2026-11-14 (§24 I-9, ledger §6.C 305) — won't fix / platform.** The three residues above (0: no record-level isolation inside a
group; 1: `count` is unfiltered and remains an enumeration oracle; 2: the readable filter runs after `LIMIT`/`OFFSET`, so a paged
list can return a short page against an unfiltered `totalCount`) all have the same clean fix — a SQL-level group/parent predicate
inside the generated query, which is a change to `StatementUtil`/`DBSearch` and to the PBAC query-authorization contract, not a
PictureBook slice. Nothing in V3 depends on them: the PB utilities and `PbServiceFacade` constrain by `groupId`/book deliberately.
Left as a platform item for Stephen; no test or code changed.

---

### KI-68. The FLUX.2 scene prompt asserts and then NEGATES its own medium — `"Photograph taken with a …"` followed by `"no photograph"` in the same positive prompt — PRIMARY FIXED 2026-08-17; secondary analysis complete 2026-08-20 (visual step comparison blocked: SD server unavailable)

**Read out of a persisted `generatorRequest`, not inferred.** A picture-book scene rendered with
`style=photograph` produces this positive prompt (abridged, real):

```
Combine the exact person and face from the first reference image with ... Place both people together in
the environment shown in the third reference image (...). The first person is 8k highly detailed highest
quality ultra realistic full body of Jideon de Rosa ... The mood is ...
Photograph taken with a Kodak Brownie box camera and Canon FD 50mm f/1.8 lens using Lomography 100 film
processed with Kodacolor by James Van Der Zee.
Preserve facial identity, hair, and clothing precisely. Matching lighting, scale, and perspective across
the whole image. No extra people.
Do not draw the reference images themselves - no photograph, poster, screen, mirror, billboard, framed
picture or character sheet anywhere in the scene.
A single continuous scene, no panels, no split screen, no collage.
```

FLUX.2 is an instruction-following edit model and this is the **positive** prompt — there is no negative
weighting to separate the two — so the medium is asserted by the style clause and cancelled four
sentences later. Observed effect: a book configured as `photograph` renders as glossy digital art.

**Location:** `SWUtil.java:315-316` (`newFlux2SceneTxt2Img`'s coherence block).

**An earlier fix for the same bug class missed this occurrence.** The comment at `SWUtil.java:317-319`
records that `"photographic"` was removed from this exact clause because *"the medium is now stated once,
up front, by the config style … Saying it twice in different words is how a comic-styled book ended up
being told 'photographic' mid-prompt."* `"no photograph"` was left in the same sentence, so the word
survived in its **negated** form — which is worse than the duplication that was fixed, because it now
contradicts the configured style rather than merely restating it.

**Fix direction (one word, not applied):** drop `photograph` from the forbidden-objects list at `:315`.
The remaining items — `poster, screen, mirror, billboard, framed picture, character sheet` — already
express "do not render the reference as a depicted object in the scene", and `photograph` is the only one
that collides with the medium vocabulary. Consider the same audit for any other style word that could
appear in that list (`painting`, `drawing`, `illustration` would each break a differently-styled book).

**Why it was not applied on discovery:** `newFlux2SceneTxt2Img` is the **shared** builder — the chat scene
generator uses it too — so the change alters generation output for chat as well as for both PictureBook
paths, and the phase-3 non-regression gate was mid-run against the current string. It needs its own
before/after visual comparison rather than a drive-by edit.

**Primary fix applied 2026-08-17.** `photograph` was removed from the forbidden-objects list at
`SWUtil.java:315`. The remaining clause — `"no poster, screen, mirror, billboard, framed picture or
character sheet"` — retains the full intent (do not render the reference as a depicted object in the
scene) without colliding with any style's medium vocabulary. The inline comment block at `:321-348`
documents the full audit of every remaining token against the 11 styles in `sdConfigData.json`; three
narrow substring collisions are accepted as intentional (see the comment for the reasoning).
`FALLBACK_STEPS=24` in `Flux2Defaults.java` is noted as a doc discrepancy with the JSON's `steps:4`
default — stated in the comment, not changed (the JSON value is authoritative; the fallback only fires
if the JSON fails to load).

---

**Secondary — booster token analysis (2026-08-20, code trace).**

`portraitPromptList` entries fed into `buildFlux2ScenePrompt` as `leftDesc`/`rightDesc` originate from
`portraitPrompt2`, which is the character's portrait prompt. When `portraitPrompt2` is built via
`PORTRAIT_QUALITY_PREAMBLE + pbDescription` (the Attr2 path, `PictureBookUtil.java:949`), it starts
with `"8k highly detailed ((highest quality)) ((ultra realistic)) ((full body)) of "`. These entries are
passed through `SWUtil.stripSDXLWeighting()` before being added to `portraitPromptList`
(`PictureBookUtil.java:3806,3890`), and `buildFlux2ScenePrompt` strips them a second time at `:231-232`.

`stripSDXLWeighting` removes the `(...)` and `((...))` parentheses but leaves the underlying words:
the composite positive prompt then reads (for a 2-character scene):

```
The first person is 8k highly detailed highest quality ultra realistic full body of [char1 desc]. 
The second person is 8k highly detailed highest quality ultra realistic full body of [char2 desc].
```

**Confirmed doubling:** `"8k highly detailed highest quality ultra realistic full body"` appears once per
character in the composite prompt. These are SDXL-era quality boosters: `"8k"` is meaningless to
FLUX.2 (it does not scale output resolution from prompt tokens); `"highest quality"` and `"ultra
realistic"` are unnecessary on a distilled model that defaults to high quality. Neither conflicts with the
style clause (they are adjectives, not medium names), so they do not reproduce the photograph
contradiction. The practical effect is wasted token budget and slightly crowded identity descriptions.

**Not a correctness bug.** The tokens pull toward hyperreal/CGI but do not negate any configured style,
and the full booster string repeating twice is a nuisance, not a generation failure. A clean-up would
strip the `PORTRAIT_QUALITY_PREAMBLE` prefix from `portraitPrompt2` before assembling `leftDesc` /
`rightDesc`, leaving just the character description. This is a follow-on optimization — not a fix
gating any test.

---

**Secondary — step budget comparison (2026-08-20, SD server unavailable).**

`TestPictureBookWorkflow#TestStepBudgetComparison` was added to `TestPictureBookWorkflow.java` to run
the same scene at `flux2Steps` 4, 20, and 40 at `FIXED_SEED=987654321`. The test exports images to
`./export/ki68_step4_*.png`, `./export/ki68_step20_*.png`, and `./export/ki68_step40_*.png`. Run with:

```
PICTUREBOOK_E2E=1 mvn -o -pl AccountManagerObjects7 \
  -Dtest=TestPictureBookWorkflow#TestStepBudgetComparison \
  -DskipTests=false test
```

**Run attempted 2026-08-20** — the test ran for 39 minutes then died with `java.net.SocketTimeoutException:
Read timed out` at line 760. The SD server (Beelink GTR9 or DGX Spark at 192.168.1.42) was not
responding; no images were generated. Visual comparison remains unperformed.

**Expected outcome**: `flux2Klein_9b` is a distilled model documented in `flux2Defaults.json` as
designed for ~4 steps. Higher step counts may show diminishing returns or even degradation (over-baking
artifacts) rather than improvement. The test is the only authoritative answer; the doc prediction is a
prior, not a result. Re-run when the SD server is available.

Related: KI-59 (honest verification of an image pipeline), KI-66 (include/exclude landscape as a Ux
option), `archive/PictureBook2Plan.md` §2.4 (the deliberate `steps:4` vs `FALLBACK_STEPS=24` split).

---

## Objects7 / ISO42001 — schema index collision (2026-09-07, found while verifying a Docker recreate)

### KI-69. `iso42001.certificationRequest` logs three `DBUtil Index collision` ERRORs on EVERY boot — diagnosed, NOT fixed (deliberately); recommended fix is a 2-line dedup in `RecordUtil` — OPEN

**Symptom.** Every Tomcat/container start logs exactly three lines at ERROR:

```
[ERROR] DBUtil - iso42001.certificationRequest Index collision: (objectId)
[ERROR] DBUtil - iso42001.certificationRequest Index collision: (id)
[ERROR] DBUtil - iso42001.certificationRequest Index collision: (urn)
```

Confirmed on the `am7test` Docker stack. **It is exactly one model out of 230** — a static replay of
the collector across every model resource in Objects7 + ISO42001 predicted these three and nothing
else, matching the runtime log 1:1.

**This is NOT the "model re-declares an inherited field/constraint" case** that
`.claude/rules/objects7-reference.md` describes. `certificationRequestModel.json` declares **no**
`hints` and **no** `constraints` at all. The cause is **diamond inheritance plus a collector that
does not de-duplicate**:

- `iso42001.certificationRequest` inherits `["data.directory", "access.accessRequest"]`.
- `data.directory` → `common.nameId` → `common.base` → {`common.objectId`, `system.primaryKey`,
  `common.urn`}, which is where the `objectId` / `id` / `urn` **hints** are declared.
- `access.accessRequest` → `access.baseAccess` → `common.nameId` → … reaches the same three again.
- `RecordUtil.getHints` (`RecordUtil.java:459-465`) does `hints.addAll(ms.getHints())` and then
  recurses every entry in `inherits` with **no `contains` check**, so each of the three is collected
  twice.
- `DBUtil.getSchemaIndexes` (`DBUtil.java:628-639`) walks the hints list into an `idxSet` and, on the
  second occurrence, logs `Index collision` at ERROR and `continue`s.

**Functionally harmless today.** `DBUtil` *skips* the duplicate, which is the correct DDL outcome — no
duplicate index is emitted and no DDL error occurs. Note this differs from the `Column does not exist`
/ genuine-duplicate-constraint case, which does produce real DDL errors; do not conflate the two.
Both duplicates here are **within the hints list** (the constraints list holds only the single
composite `name, groupId, organizationId`, inherited from `data.directory`).

Also note `useFieldIndexGuidance = false` (`DBUtil.java:95`), so the field-level `index` loop never
runs and `idxSet` starts empty — the collision cannot come from field index guidance.

**Why this was NOT fixed in the model JSON.** The obvious `.json` fix — break the diamond by swapping
`data.directory` for `common.groupExt` — is **not safe**. `inherits("data.directory")` is load-bearing
at seven sites, so dropping it would silently change this model's authorization, SQL and URN behavior:

| Site | Branches on `MODEL_DIRECTORY` for |
|---|---|
| `AccessPoint.java:200` | the group-only PBAC access shortcut |
| `AuthorizationSchema.java:134` | authorization schema generation |
| `StatementUtil.java:167` | SQL generation |
| `QueryUtil.java:397` | `isGroup` query construction |
| `PolicyUtil.java:762` | policy resource resolution |
| `UrnProvider.java:85` | URN computation |
| `ThumbnailUtil.java:34` | thumbnail eligibility |

It would also drop the inherited `name, groupId, organizationId` uniqueness constraint unless
re-declared. The other JSON route — removing `common.nameId` from `access.baseAccess` — means editing
a core Objects7 model to accommodate an ISO one, and `access.baseAccess`'s own field set would lose
`name`/identity. **Stephen's call (2026-09-07): document, do not fix.**

**RECOMMENDED FIX (when this is scheduled).** De-duplicate in the collector, not in any model JSON:

```java
// RecordUtil.java:449-465 — add a contains check in BOTH collectors
public static List<String> getConstraints(ModelSchema ms, List<String> constraints) {
    for(String c : ms.getConstraints()) {
        if(!constraints.contains(c)) constraints.add(c);
    }
    for(String i : ms.getInherits()) getConstraints(RecordFactory.getSchema(i), constraints);
    return constraints;
}
// ...and the identical change in getHints(ModelSchema, List<String>)
```

Why this is the right layer:
1. **It makes the code do what `DBUtil` already does** — `DBUtil` discards the duplicate anyway, so
   generated DDL is unchanged for all 230 models. The only behavior change is that a legitimate
   diamond stops being reported as an error.
2. **It preserves the genuine defect check.** The dedup is per-list, so `DBUtil`'s cross-list test (a
   name appearing in `constraints` *and* in `hints`) still fires — that case is a real modelling
   error and must keep erroring.
3. **It fixes the whole class**, not this one model, so the next model that legitimately inherits two
   branches to `common.base` does not reintroduce it.
4. **It is verifiable without touching the DB** — see below.

Also worth considering as part of the same change: `getConstraints(Query)` / `isConstrained(Query)`
consume `getConstraints(ModelSchema)` and would see a deduped list; duplicates there are currently
harmless (the loop breaks on first full match), so dedup is safe but should be re-read before landing.

**VERIFICATION IS TRICKY — read this before attempting a fix (Stephen, 2026-09-07).** Model schemas are
**persisted in the database and the DB copy WINS over the resource**:
`RecordFactory.getSchema()` (`:388-399`) calls `getIOSchema(name)` first and only falls back to
`importSchemaFromResource(name)` when the DB returns null. `getIOSchema` (`:299-316`) reads the
serialized `ModelSchema` out of `a7_system_modelschema_0_1` (`schemadata` column, keyed by name +
`/System` organizationId).

Confirmed on the live `am7test` DB: 176 model schemas are persisted, including all eight `iso42001.*`
models and `iso42001.certificationRequest` itself. **So on any already-set-up deployment, editing a
model `.json` has NO runtime effect** — which is the second, independent reason the JSON route was
rejected here. To make a schema edit take effect you must either call
`RecordFactory.updateSchemaDefinition(ModelSchema)` (`:475-507` — rewrites `schemadata`, then
`unloadSchema` + `CacheUtil.clearCache`), release the persisted schema record so the resource is
re-imported, or start against a fresh database.

**The recommended `RecordUtil` dedup sidesteps all of that**: it de-duplicates at collection time on
whatever `ModelSchema` instance was loaded, from either source, so no schema refresh, no
`updateSchemaDefinition` call and no fresh DB is required to verify it.

**How to verify the fix.** Objects7 change ⇒ needs a unit test (`-DskipTests=false` is mandatory for
Objects7 or the run executes nothing and still prints `BUILD SUCCESS`). Assert that
`RecordUtil.getHints(RecordFactory.getSchema("iso42001.certificationRequest"))` contains `objectId`,
`id` and `urn` exactly **once each** — a negative control before the fix should show two each. Then
rebuild the ISO jar + WAR, restart, and confirm the three ERROR lines are gone from a full boot log:

```
docker compose -p am7test -f docker-compose.test.yml logs am7 | Select-String "Index collision"
```

Related: `.claude/rules/objects7-reference.md` ("Never re-declare an inherited field or constraint" —
correct as a rule, but this instance is a different mechanism and the note there should eventually
cross-reference this entry), `aiDocs/dockerDevSetup.md` (the stack this was found on).

### KI-70. Character-creation wizard 500s on a fresh Docker container — empty Olio seed corpus + a missing empty-array guard crashes grid-context init — OPEN (2026-09-08, Stephen)

**Symptom.** From the `olio.charPerson` list, the character-creation wizard (name/gender/age dialog →
confirm) throws a server error. Stephen's hypothesis — "possibly if Olio data not loaded in a new
docker container" — is **CONFIRMED**.

**Live reproduction** (Docker test stack `am7test-am7-1`, port 9443, user `e2etest_shared` via
`ensureSharedTestUser()`, bypassing the UI; admin used only to provision the user):
- `GET /AccountManagerService7/rest/olio/roll/male` → **HTTP 500** in ~14s, repeatable on every call.
- Container state: `/data/am7/datagen` (the deployed `web.xml` `datagen.path`) contains **0 files**.
- App log (`accountManagerService.log`):
  - `GenericParser - /data/am7/datagen/names/yob2022.txt (No such file or directory)` (and
    `surnames/Names_2010Census.csv`, `occupations/noc_2021…csv`, `patterns/patterns.csv`,
    `wn3.1.dict/dict/data.*`)
  - `CharacterUtil - Empty names`
  - `java.lang.RuntimeException: OlioContext.initialize() failed before authorization was configured`
    → **`Caused by: java.lang.IllegalArgumentException: bound must be positive`**

**This is a genuine backend/data issue, NOT a client query bug** (the raw REST call 500s; the wizard's
request shape is correct), **not the olio-principal ownership confound** (a hard exception during grid
population, not a null `find`), and **not the Docker-can't-reach-LAN LLM/SD issue** (the crash is at
~14s during map/region generation, well before the wizard's later `narrate`/portrait steps — LLM/SD
are never reached).

**Flow (client → server, code-pinned).**
- `views/list.js:1050-1051` wires the wizard only for `olio.charPerson` →
  `am7model.forms.commands.characterWizard`.
- `characterWizard()` (`core/formDef.js:3776-3806`) → on confirm `character()` (`:3653-3686`) → step one
  `rollCharacter(...)` (`:3808-3816`) issues **`GET {base}/olio/roll/{gender}`** (or `/olio/roll` for
  random). Create-in-`~/Characters`, portrait, and `narrate` only run *after* a successful roll.
- Server `OlioService.rollCharacterGender`→`rollCharacter` (`OlioService.java:336-401`) first calls
  `resolveOlioContext` → `OlioContextUtil.getOlioContext(user, dataPath)`, lazily building the default
  "My Grid Universe"/"My Grid World" grid context.

**Exact root cause.** The failure is in the *grid context initialization* that the roll triggers, not
in the wizard's client query and not in `rollCharacter`'s own name lookup:
1. `OlioContext.initialize()` (`OlioContext.java:823`) → `WorldUtil.loadWorldData(...)`
   (`WorldUtil.java:266-293`) reads names/surnames/occupations/dictionary/patterns from `datagen.path`.
   On a missing file `GenericParser.parseFile` catches `FileNotFoundException` and **returns an empty
   list** (`GenericParser.java:105, 258-267`) — loading fails silently, the universe gets **empty word
   lists**.
2. Region generation (`OlioContext.java:849` → `GridSquareLocationInitializationRule.generate` →
   `CharacterUtil.populateRegion`) builds the starter population. `populateRegion` even *detects* the
   condition — `CharacterUtil.java:503-505` logs `"Empty names"` — but only logs and proceeds.
3. `populateRegion` (`:510`) passes the empty `maleNames/femaleNames/surnames` arrays to `randomPerson`,
   which at **`CharacterUtil.java:126`** does `names[rand.nextInt(names.length)]`. The guard there is
   `names != null` only — **there is no `names.length > 0` check** — so a zero-length array makes
   `rand.nextInt(0)` throw `IllegalArgumentException: bound must be positive`. (Same pattern repeats in
   the uniqueness-retry block at `:141-143`, and for `snames` at `:128/143`.)
4. `OlioContext.initialize()` catches it and, because it happened before authorization, **re-throws**
   `RuntimeException` (`:948-953`). Nothing above catches it, so Jersey returns 500. The failed context
   is not cached, so **every** subsequent roll re-runs init and re-fails identically.

Note: the existing name-synthesis fallback (`CharacterUtil.java:130-169` — the `name.isEmpty()` →
`synthesizeUniquePersonName` path) would have handled empty word lists gracefully, but it sits
*downstream* of the line-126 crash, so it is never reached.

**Two independent fix seams (a scoper picks between / combines them):**
- **(a) Defensive backend (small, high value, "fix now").** Guard the array draws at
  `CharacterUtil.java:126-128` and `:141-143` for empty (not just null) arrays so an unseeded universe
  degrades gracefully — either fall through to `OlioUtil.randomSelectionName(...)` / the existing
  `synthesizeUniquePersonName` synthesis path instead of indexing a zero-length array. Behavior for a
  *populated* word list is unchanged. This turns the hard 500 into a usable (synthesized-name) character
  and makes a fresh Docker container functional. Must be behavior-preserving when arrays are non-empty,
  and covered by an Objects7 unit test (`-DskipTests=false` mandatory).
- **(b) Data/config — the "admin setup option to load Olio data" Stephen asked about (larger, new
  work).** The external datagen corpus at `datagen.path` is simply absent on a fresh image — the
  container `mkdir -p`s an empty `/data/am7/datagen` (`entrypoint.sh:11,51`; `Dockerfile:127`) and the
  corpus is bundled nowhere. Seeding today happens *implicitly* on the first `OlioContext.initialize()`
  per org, via `WorldUtil.loadWorldData` reading those files as the olio system user into the default
  "My Grid Universe/World"; **there is no existing admin/setup endpoint to load it**. The
  character-relevant subset: `names/yob2022.txt` (~400K), `surnames/Names_2010Census.csv` (~9.1M),
  `occupations/noc_2021_…csv` (~4.9M), `patterns/patterns.csv` (~20K), WordNet `wn3.1.dict/dict/*`
  (~tens of MB) — on the dev host these live at `C:/Projects/data` (full tree ~6 GB; character subset
  tens of MB). Building this needs a provisioning decision first (bake a reference subset into the
  image / mount a volume / download-on-demand / admin upload) — flagged to Stephen as a scoped
  follow-up, not built blindly.

Relevant files: `AccountManagerUx752/src/views/list.js` (1050-1051),
`AccountManagerUx752/src/core/formDef.js` (3653-3816),
`AccountManagerService7/.../rest/services/OlioService.java` (82-98, 326-401),
`AccountManagerObjects7/.../olio/OlioContext.java` (800-955),
`AccountManagerObjects7/.../olio/WorldUtil.java` (216-293),
`AccountManagerObjects7/.../olio/CharacterUtil.java` (crash 126; empty-names detection 503-510; synth
fallback 130-169), `AccountManagerObjects7/.../parsers/GenericParser.java` (missing-file swallow 105,
258-267), `src/docker/entrypoint.sh`, `src/Dockerfile`, `src/docker/web.xml.template` (`datagen.path`).

### KI-71. Character wizard and apparel wizard split one character across two owners/locations (home dir vs. default world) — OPEN (2026-09-08, Stephen)

**Symptom (Stephen's note).** "Apparel wizard and char wizard both default to using the default Olio
universe, so data becomes split between user home and the universe." Confirmed: the two wizards persist
the halves of one character to two different group hierarchies with two different owners.

**This is a genuine backend/placement issue, NOT a client query bug.** Both wizards read/write correctly
for what they ask; the defect is *where* and *as whom* each write lands. Both resolve the Olio context
with no `universeObjectId`/`worldObjectId`, so both fall through to the hardcoded default
"My Grid Universe"/"My Grid World" (`OlioService.resolveOlioContext` OlioService.java:82-98;
`GameService.resolveOlioContext` GameService.java:62-76 → `OlioContextUtil.getOlioContext`
OlioContextUtil.java:261-262, defaults at :30-31). But the two write paths place records differently:

- **Character wizard → user HOME, user-owned.** `characterWizard()`→`character()`→`createCharacter()`
  (`formDef.js:3776, 3653, 3688`): `GET /olio/roll` only builds an *in-memory* charPerson (it uses the
  default universe merely to read name word-lists, OlioService.java:352-388; `randomApparel(null, a1)` at
  :388 passes a `null` ctx). The client then writes it — `makePath("auth.group","data","~/Characters")`
  (`formDef.js:3693`) + `createObject(charN)` (`:3705`) cascades charPerson/store/apparel/statistics into
  `~/Characters`; the portrait `data.data` goes to `~/Gallery` (`:3725, 3743-3747`). Owner: the user.
- **Apparel wizard → default WORLD group, olio-principal-owned.** `outfitBuilder`→`OutfitBuilderPanel`→
  `generateOutfit()` `POST /game/outfit/generate` (`olio.js:378-383`) → `GameService.generateOutfit`
  (GameService.java:809-845) → `GameUtil.generateOutfit` → `ApparelUtil.contextApparel` →
  `constructApparel(ctx != null)`, which creates apparel/wearable/quality records under the **world's**
  paths as the olio principal: `ctx.getWorld().get(FIELD_APPAREL_PATH)` (ApparelUtil.java:535),
  `FIELD_WEARABLES_PATH` (:551), `FIELD_QUALITIES_PATH` (:558). `GameUtil.generateOutfit` persists there
  (GameUtil.java:925) and links it into the character's store as the olio user (:930). Those world paths
  live under `/Olio/Universes/My Grid Universe/Worlds/My Grid World/...`
  (OlioContextConfiguration.java:16-18, 73; created as `olioUser` at OlioContext.java:765, 769) — absolute,
  not `~/`. (Mannequin *images* separately go to `~/Gallery/Apparel/…`, OlioService.java:297.)

**Consequences.** (1) Cross-owner: a user-owned character references olio-principal-owned apparel; the
user's edits/deletes of that apparel work only via the Olio User role grant (cf. KI-35, olio.js:139-157).
(2) Deleting/resetting the default world orphans or erases the user's character's apparel; deleting the
home-dir character leaves the apparel behind in the world. (3) A "my apparel/wearables" list scoped to the
user's home never sees the world-owned apparel. (4) First wizard use triggers a full default-world
generation as a side effect (`OlioContext.initialize`, cached per org+user, OlioContextUtil.java:197-231).

**Interaction with the per-org "Load Olio data" work (KI-70 seam b / Part 5b).** Pre-loading the corpus
into an org's universe/world helps only the *universe/world* half (removes first-use generation, seeds the
word/item data both wizards read). It does **not** fix the split: the char wizard still writes the
character to the user's `~/` home client-side, and the apparel wizard still writes apparel to the world
group. A real fix requires both wizards to target one chosen universe/world (thread
`universeObjectId`/`worldObjectId`, or make character persistence use the same world group), not merely
pre-populated data. Recorded here per Stephen's request to note it; scoped fix not yet designed.

Relevant files: `AccountManagerUx752/src/core/formDef.js` (3653-3752),
`AccountManagerUx752/src/components/olio.js`, `AccountManagerUx752/src/workflows/outfitBuilder.js`,
`AccountManagerService7/.../rest/services/OlioService.java`, `.../GameService.java`,
`AccountManagerObjects7/.../olio/{OlioContextUtil,OlioContextConfiguration,GameUtil,ApparelUtil}.java`.

### KI-72. Routing an Ollama model through the `OPENAI_COMPAT` dialect silently drops `num_ctx`, `think` and every Ollama sampling extension — **RESOLVED 2026-09-15** (found 2026-09-14 bringing up the LiteLLM proxy)

**Why it matters now.** The `llmproxy` compose profile puts LiteLLM in front of the local Ollama so
there is a single queue on the one GPU (see `aiDocs/LiteLLMLangfuseIntegrationDesign.md` §6). To use
it, a `system.connection` carries `dialect = OPENAI_COMPAT`. But AM7 decides whether to emit Ollama's
extension parameters from the **dialect**, not from what the upstream actually is — and behind the
proxy the upstream is still Ollama. So the same physical model behaves differently depending on which
door AM7 knocks on.

**The gate.** `ChatUtil.applyChatOptions` wraps the whole Ollama-extension block in a
`serviceType == OLLAMA` check (`ChatUtil.java:2124-2153`). On the `OPENAI_COMPAT` path that block is
skipped entirely, so **none** of these are sent:

`num_ctx`, `top_k`, `repeat_penalty`, `typical_p`, `min_p`, `repeat_last_n`, `num_gpu`

Two further consequences of the same "dialect, not upstream" assumption:

- **`think` is pruned** — `Chat.java:3989` gates `keepThink` on `serviceType == OLLAMA`. The comment
  immediately above it (`Chat.java:3986-3988`) names **qwen3** as the hybrid reasoning model that
  "otherwise defaults to thinking-on", and qwen3:8b is exactly the model being proxied. So a chatConfig
  that deliberately set `think:false` gets thinking back ON when repointed at the proxy.
  **Confirmed live 2026-09-14:** a `max_tokens:20` request through the proxy returned *pure*
  `reasoning_content` with `finish_reason: "length"` and an empty `content` — the entire budget went to
  thinking and the caller got nothing.
- **The memory-extraction token floor halves**, 16384 → 8192, at `Chat.java:2731`
  (`minTokens = (serviceType == OLLAMA) ? 16384 : 8192`).

**`num_ctx` is worked around; the rest is not.** `num_ctx` is pinned on the LiteLLM model entry in
`src/litellm/config.yaml`, which is the only place it can live — `drop_params: true` means a `num_ctx`
that AM7 *did* send on the OpenAI path would be dropped as a non-OpenAI param anyway. Verified reaching
the server: temporarily setting it to 8192 made Ollama report `context_length=8192` on `/api/ps`.
The sampling extensions and `think` cannot be pinned per-request proxy-side.

**Impact today: none.** All 19 existing `system.connection` rows are `dialect = UNKNOWN`, so
`ChatUtil.resolveServiceType` (`ChatUtil.java:1915-1931`) still falls through to `chatConfig.serviceType`
for every one of them, and nothing has been repointed. The exposure is entirely prospective.

> **RESOLVED — repointing an existing `OLLAMA` chatConfig at the proxy is now supported.** Set
> `system.connection.upstream = OLLAMA` on the connection and restart. See the RESOLUTION section
> below; the text around this note describes the pre-fix behaviour and is kept for deployments
> running an older Objects7.

**A compounding observation — FIXED 2026-10-01 (the `reasoning_content` half).** With thinking forced
back on, every streamed delta from a reasoning model also logged
`ERROR RecordDeserializer - Invalid field: olio.llm.openai.openaiMessage.reasoning_content <token>` —
one line per token, hundreds per call — because `olio.llm.openai.openaiMessage` had no
`reasoning_content` field. Observed 2026-09-14 during the LiteLLM proxy tests; reported again by Stephen
2026-10-01 from a PictureBook extraction of `Ourselves.doc` on `qwen3:30b-jos` via LiteLLM — **7195**
such lines in two hours of one job. Fix: `reasoning_content` (string) added to
`openaiMessageModel.json` next to `thinking`; the model is `ioConstraints:["unknown"]` so no DDL is
involved — rebuild the jar and restart. Proof: `TestGpt5TemperatureFix.TestReasoningContentDeltaDeserializes`
(red without the field with the exact ERROR line, green with it); live, 0 `Invalid field` /
0 `RecordDeserializer` lines in `am7test-am7-1` since the redeploy while a direct stream against the same
LiteLLM route (`qwen3:8b-jos-ctr`) carried `reasoning_content` on 268 deltas. **Still open, deliberately:**
`openaiResponse.prompt_eval_cached_count` on the Ollama path (one line per *response*, not per token —
much lower volume), and the reasoning tokens are still *discarded* rather than wrapped into `content`
as `<think>…</think>` the way the Ollama path does with `thinking`; both are Stephen's call.

---

## RESOLUTION (2026-09-15)

**Approach: an explicit upstream-family axis on the connection** — the first of the two options that
were recommended. A new additive enum field `system.connection.upstream`
(`ConnectionUpstreamEnumType {UNKNOWN, OLLAMA, OPENAI}`) records what the endpoint's model server
actually **is**, independent of the wire dialect AM7 speaks to reach it. Ollama behind a proxy is
still Ollama.

The per-connection passthrough-options map was rejected: `BaseRecord` has no map type, so it would
land as `common.attributeList` `attributes` — `referenced` storage that never persists through a
parent patch; it could not express the two non-body decisions (`keepThink`, the token floor); it
carries no type validation; and it would turn the Azure-safety decision into unvalidated per-row data
rather than compiled, testable code.

**`ChatUtil.resolveUpstream(connection)`** reads the field and, when unset, infers **from `dialect`**
— deliberately not from the deprecated `chatConfig.serviceType`, so the standing decision to converge
on `dialect` is not made harder:

```
OLLAMA        -> OLLAMA
OPENAI        -> OPENAI
OPENAI_COMPAT -> UNKNOWN      <- MANDATORY. Never OLLAMA. This is the prohibition stated above.
LOCAL/UNKNOWN -> UNKNOWN
```

The cost is accepted rather than worked around: a proxied-Ollama connection **requires** an explicit
`upstream = OLLAMA`, because no inference can distinguish LiteLLM-fronting-Ollama from
LiteLLM-fronting-Azure — only the operator knows. `Chat.configureChat` therefore logs a WARN naming
the chatConfig whenever it sees `OPENAI_COMPAT` + `UNKNOWN`.

### FOUR sites were re-keyed, not three

The three named above, plus one that neither the implementation plan nor the architecture review
caught — found only by a socket-level wire capture:

| Site | Change |
|---|---|
| `ChatUtil.applyChatOptions`' extension block | extracted to `applyOllamaUpstreamOptions`, keyed on upstream, and it now **also emits `num_ctx`** — it never did; `num_ctx` previously arrived only via the native-only `getMaxTokenField` path |
| `Chat`'s `keepThink` | keyed on upstream |
| `Chat`'s memory-extraction `minTokens` (16384/8192) | keyed on upstream |
| **`Chat`'s token-field prune list (~`Chat.java:4048`)** | **the missed one.** It pruned `num_ctx` whenever `num_ctx` was not the token field, and `getMaxTokenField` resolves `max_tokens` on `OPENAI_COMPAT` — so the freshly-emitted `num_ctx` was stripped off the wire copy a few lines later. Now retains `num_ctx` when the upstream is Ollama. |

**That fourth site is the lesson from this issue: fixing the emission point is not enough when a
later prune is keyed on the same axis you just stopped trusting.** Eight of the nine parameters
reached the wire and the ninth — the one the issue is named for — did not. Only a test asserting on
bytes captured off a socket could tell the difference; a test that mirrored production's prune logic
would have passed.

**Deliberately NOT re-keyed** (genuine wire/transport decisions): `getServiceUrl`,
`isOpenAiCompatible`, `buildTracingHeaders`' dialect gate, `getMaxTokenField` returning `num_ctx` for
native OLLAMA and its partner `tokValue` line, and `OllamaModelUtil.recordUsage` — whose registry
feeds `unloadAll()`, which appends its own `/api/generate` and speaks the native Ollama API, so
re-keying it would make `unloadAll()` POST `/api/generate` at LiteLLM.

**Two more sites re-keyed in a follow-up pass — sites 5 and 6, done 2026-09-15.** Both were recorded
here and in `LiteLLMLangfuseIntegrationDesign.md` §6.10 as "seen and left"; Stephen approved fixing
them. Neither was a regression (both behaved identically to pre-fix), and both now have fail-before /
pass-after wire coverage in `TestUpstreamWireEmission`.

| Site | Was | Now |
|---|---|---|
| **5.** `ChatUtil.supportsSamplingParams` | short-circuited on `service == OLLAMA`, so a proxied Ollama model whose **tag** begins with `o` (`olmo`, `openchat`, `orca-mini`) or `gpt-5` had `temperature`/`top_p`/`frequency_penalty` suppressed — the o-series/gpt-5 **reasoning-model** heuristic fires on the model string before the upstream is consulted. Same "alias naming is load-bearing" hazard documented on the model entry in `src/litellm/config.yaml`. | new 3-arg overload keyed on `upstream == OLLAMA`; the 2-arg overload delegates with `inferUpstream(service)` so no existing caller changes behaviour, and `Chat.chatInternal` passes `getUpstream()`. `caseH1` (proxied `openchat` keeps the three params) / `caseH2` (Azure-shaped `gpt-5` still loses them). |
| **6.** `PageIndexUtil`'s `think` gate (`~:892`) | gated `req.set("think", false)` on the **deprecated** `chatConfig.serviceType` — neither axis, and it defaults to `OPENAI`, so a config repointed at the proxy per `dockerDevSetup.md` §12.4 never fired it. | `chat.getUpstream() == OLLAMA`, from the `Chat` instance already in hand; also retires a deprecated-`serviceType` consumer (§5.1 direction). `caseI1` / `caseI2`. |

**Site 6's blast radius is narrower than it was reported to be, and the correction matters.** The
claim was that a proxied config "runs LLM-TOC/summary with thinking ON". Measured off the socket: with
`chatOptions.think` at its default the gate changes **nothing** — `openaiRequestModel.json` declares
`think` with `"default": false`, `new OpenAIRequest()` materialises it into the fieldMap, and
`BaseRecord.hasField` is `fieldMap.containsKey(name)`, so `req.hasField("think")` is already true for a
request nobody touched, `Chat.chatInternal`'s `keepThink` is satisfied on any Ollama upstream, and
`think:false` reaches the wire regardless. The defect is real **only** for a chatConfig whose
`chatOptions.think = true`, where `applyOllamaUpstreamOptions` sets `think:true` and the gate was the
only thing that forced it back off for the strict-JSON/summary calls. A first fixture built on the
reported premise passed against unmodified production code, which is how this was found.

⇒ Corollary worth knowing before trusting `keepThink`'s comment: its `req.hasField("think")` half does
**not** distinguish "explicitly populated" from "schema default" for any request built via
`new OpenAIRequest()`. It only bites a request deserialized without the field.

### Verified — two independent oracles, not inference

Socket-level wire capture, `dialect=OPENAI_COMPAT` + `upstream=OLLAMA`, chatOptions `num_ctx=12288`:
`num_ctx`, `think:false`, `top_k`, `min_p`, `num_gpu`, `repeat_last_n`, `repeat_penalty`, `typical_p`
and `max_tokens` all present. With `upstream` **unset** (the Azure case): **none** of them present.

Be precise about what each half proves, because it is easy to overclaim here. The `upstream`-unset
case is a **prohibition guard**: it discriminates this fix from the forbidden "widen the dialect test
to include `OPENAI_COMPAT`" shortcut (which makes it fail), but it would **also pass with the fix
entirely reverted**, so it is not evidence the fix works. The evidence the fix works is the
`upstream=OLLAMA` cases, the `control_upstreamAxisIsTheOnlyDifference` test (whose negative arm
asserts the pre-fix behaviour, so the axis is the only variable), and the live `/api/ps` oracle below.
Both halves are required; neither substitutes for the other.

Live through the real proxy to the LAN Ollama, after a verified unload (`/api/ps` -> `{"models":[]}`):

```
[PS] 2472ms completion="OK"
[PS] loaded model="qwen3:8b" context_length=12288 (AM7 configured 12288)
```

`12288`, not the `40960` pinned on the LiteLLM model entry — so AM7's value genuinely reaches the
server — and real `content` came back rather than pure `reasoning_content`, so `think:false` reached
the model. Tests: **76 run / 0 failures** non-live (`TestUpstreamResolution` 8,
`TestUpstreamWireEmission` 6, `TestTracingIdOpaqueness` 8, `TestServerConfigUtil` 13, plus the
pre-existing suites) and live `TestLiteLLMOllamaProxy` **4 / 0**.

### Today's behaviour is unchanged by construction

The added column is nullable with **no DDL default** (`DBUtil.generateSchemaLine` emits a `default`
clause only for INT/DOUBLE/LONG/BOOLEAN/ZONETIME/TIMESTAMP), so every pre-existing row reads SQL
`NULL` — 148 in `am7db`, 20 in `am72db` — and `NULL` routes to the dialect inference, reproducing the
old outcome exactly. Confirmed against real rows per dialect: `OLLAMA`(11)->OLLAMA,
`OPENAI`(8)->OPENAI, `OPENAI_COMPAT`(18)->UNKNOWN, `UNKNOWN`(46)->UNKNOWN, NULL dialect(65)->UNKNOWN.

### No migration was needed, and that corrected a wrong premise

`IOSystem.open()`'s boot loop patches missing columns from the **resource** schema — it calls
`RecordFactory.getSchema()` before `activeContext` is assigned, so `getIOSchema`'s `isInitialized()`
gate is closed and it falls through to `importSchemaFromResource`. The run logged it directly:

```
[INFO] IOSystem - Schema patch: ALTER TABLE A7_system_connection_0_1 ADD COLUMN upstream varchar(16);
```

A planner and an architect had each independently designed an unnecessary
`RecordFactory.addFieldToSchema` migration plus a `PUT /rest/schema` route, off
`objects7-reference.md`'s blanket claim that editing a model JSON has no runtime effect — true only
for *changing an existing field's shape*. The REST route would additionally have set `system=false`,
exposing the new column to `SchemaService.deleteField`'s ungated `DROP COLUMN`. Stephen rejected the
premise ("the model system should be able to add / update columns per model"); the rules file now
carries the Path 1 / Path 2 distinction. Independent corroboration: `am7db`'s persisted
`system.connection` blob contains **no `dialect` at all**, while the `dialect` column exists, holds
real values, and its tests pass.

### A prerequisite bug fixed alongside

`ServerConfigUtil.putConnection` built its patch with the **bare**
`RecordFactory.newInstance(MODEL_CONNECTION)`, which materialises every field at its default and the
writer persists all of them. So it already silently reset `dialect` on every server-URL or apiKey
edit, and would have reset `upstream` — an operator's setting would vanish on the next URL change
while the call returned success. Now an explicit conditional projection, with a control test that
measures the old form destroying both fields. Found by architecture review, not by a test.

### `num_ctx` authority reconciled

Measured 2026-09-15, unloading the model between runs so `/api/ps` reflects the next load: a
request-body `num_ctx` **always wins** over the `num_ctx: 40960` pinned on the LiteLLM model entry —
both with and without that pin present, so `drop_params: true` does **not** drop it. This
**corrects** the claim made above (and formerly in `src/litellm/config.yaml`) that a `num_ctx` AM7
sent "would be dropped as a non-OpenAI param"; that was never measured and is false. AM7 is now the
single authority; the pin applies only to callers that send nothing.

> **Expect a smaller context after repointing, not a larger one.** While the pin was the only
> source, proxied `qwen3:8b` effectively ran at 40960. Now the chatConfig governs, and
> `ChatUtil.applyChatOptions` defaults `num_ctx` to **8192** when `chatOptions` leaves it unset — so
> a config that never set it runs at 8192. Raising the pin cannot override the body. **Set `num_ctx`
> on the chatConfig.**

### `/think` is server-side, not a LiteLLM behaviour

With thinking on, the model reports the user said `"say OK /think"` — ` /think` is appended to the
last user message. That appears on the **direct native path too**, so it is Ollama/template-side, not
a proxy artifact. The original report's "qwen3 otherwise defaults to thinking-on" framing was right
about the outcome; the mechanism is an injected token.

### Known gaps, not closed by this fix

- The resumed-session emission fix in `ChatUtil.getOpenAIRequest` and the `configureChat` WARN are
  **compile-only** — no test covers a persisted resumed session with `upstream=OLLAMA`.
- **NEW, opened by this fix:** with `upstream=OLLAMA` behind the proxy, nothing records the real
  Ollama model load, because `recordUsage` stays correctly keyed on the *native* dialect. So
  `OllamaModelUtil.unloadAll()` cannot free GPU memory for a proxied load — a real hole for the
  single-GPU scenario the proxy exists to serve. Tracked in
  `aiDocs/LiteLLMLangfuseIntegrationDesign.md` §6.10.
- **Pre-existing, left alone deliberately:** the same prune strips `max_tokens` on the **native**
  Ollama wire (`tokField` is `num_ctx` there), defeating `applyOllamaUpstreamOptions`' `max_tokens`
  set and its "so generation terminates at the user-configured cap instead of running unbounded"
  comment. Fixing it changes main-path generation behaviour and is Stephen's call.
  `TestUpstreamWireEmission` `caseC` pins the current behaviour rather than the comment's intent.

The compounding `reasoning_content` deserialization noise noted above was fixed separately on
2026-10-01 (field added to `openaiMessage`; see that paragraph). `think:false` reaching the model
still matters for configs that set it — it stops paying for the tokens — but a config that leaves
thinking on no longer floods the log. Operator guidance is in `dockerDevSetup.md` §12.4.

**Touched:** `ChatUtil.java` (extension block, `resolveUpstream`/`inferUpstream`, resumed-session
branch), `Chat.java` (`keepThink`, `minTokens`, prune list, connection projection, `getUpstream()`,
WARN), `ConnectionUpstreamEnumType.java` (new), `connectionModel.json`, `FieldNames.java`,
`ServerConfigUtil.java`, and `AccountManagerUx752/src/core/modelDef.js` for the operator path.

### KI-73. Finished STORY books show "No text yet." on every page — `sceneNoteStore` discarded the LLM's `blurb` — **FIXED 2026-10-01** (reported by Stephen on `Ourselves.doc`) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-74. PictureBook cancel stops the loop, not the in-flight LLM call — `abort-all` stays user-reachable until it does — **cancel now aborts the call (2026-10-07)**; abort-all/`/llm/active` gating unchanged
KI-10's cancel token was checked at chunk/scene boundaries, so a cancel took effect only after the LLM
call that was already running returned; the call itself kept consuming the model. The LLM Debug
"Abort all" (`POST /rest/chat/llm/abort-all`) does terminate the active streams, which is why it worked
where cancel did not.

**Decision (Stephen, 2026-10-01).** `abort-all` and `GET /rest/chat/llm/active` remain
`@RolesAllowed({"admin","user"})` and the App Panel (`#!/app`) exposes them to every user, even though
abort-all stops *all* users' streams server-wide and `/llm/active` lists everyone's request/session ids.
Do not restrict them to admin while any cancel path (PictureBook first) leaves its background LLM call
running. When cancel genuinely aborts the call, revisit whether abort-all should become admin-only.
**The PictureBook cancel path now does abort the call (below); the gating revisit is Stephen's, and it
is deliberately left as-is here.**

**Fix (2026-10-07).** The cancel token now has a handle on the live LLM request via a thread-local
*cancel scope* in `LLMConnectionManager` (`bindCancelScope` / `currentCancelScope` /
`unbindCancelScope` / `releaseCancelScope` / `abortCancelScope` / `getCancelScopeStreamCount`;
`registerStream` attaches each new stream to the thread's bound scope, `unregisterStream` detaches it).
`PictureBookCancelRegistry.register` binds the `SummarizeProgress` token as the worker thread's scope and
`unregister` unbinds and releases it, so every stream `Chat` registers from that thread — chunked
extraction, scene description, naming — belongs to the token. `PictureBookCancelRegistry.cancel` still
sets the flag and now also calls `abortCancelScope(token)`, which closes the response body and cancels
the request future (the same two primitives `abort-all` drains) for exactly that token's streams and no
one else's. `AsyncJobRegistry.runJob` binds/unbinds the same way around a job's work and
`AsyncJobRegistry.cancel` aborts the scope, so the `?async=true` routes get the same behaviour.
`PictureBookUtil.attemptChunk` skips its retry when the token is cancelled and `extractChunkedInternal`
stops at an aborted call without recording it as a chunk failure, so the loop unwinds instead of
retrying the chunk it just tore down.

**Follow-up defect, same day.** The first cut of that `extractChunkedInternal` guard `continue`d to the
loop top (which saves the checkpoint and clears `reachedEnd`) — correct for every chunk except the LAST,
where the `for` condition ends the loop before the top is reached. The aborted final chunk was neither
merged nor recorded, `reachedEnd` stayed true, the post-loop block cleared the checkpoint and the result
said `extractionComplete: true` for a run the user had just stopped. Seen live in A4: a 2-chunk run
cancelled during chunk 2 came back `cancelled` + `extractionComplete=true`, chunk 1's five scenes gone
from the checkpoint. The same `continue` also discarded a chunk whose reply had *completed* before the
cancel landed (`TestResumeKeepsFailuresForChunksItDoesNotRevisit` went red). Now the guard distinguishes
the two: a complete reply (terminator seen, parsed, scenes present) is merged and checkpointed and the
loop stops at the next top-of-loop check; an aborted/cut-off reply saves the checkpoint with
`chunksProcessed` unchanged, clears `reachedEnd`, and `break`s in place.

Evidence: `TestPbCancelAbortsLlm` (Objects7) — `TestCancelAbortsScopedStreamOnly` (fake futures: owner's
cancel aborts the scoped stream, leaves an unscoped stream alone, another principal's cancel misses) and
`TestCancelAbortsInFlightLlmCall` (live: a 30-paragraph generation started on a worker thread, cancelled
from the main thread; `chat()` returned 5 ms after the cancel against
`[LLM-GATE] route=litellm tier=local analysis=qwen3:8b-ctr`). `Tests run: 2, Failures: 0, Errors: 0`.
`TestExtractChunkLoop` (Objects7, scripted model, real checkpoint writes) —
`TestCancelDuringTheFinalChunkKeepsTheCheckpointAndDoesNotReportReachedEnd` (new) plus the pre-existing
cancel/resume tests: `Tests run: 32, Failures: 0, Errors: 0`. REST: `pictureBookAsyncJob.spec.js` A4
(`PB_ASYNC_TESTS=1`; cancel must reach a terminal job state within 60 s, keep the partial scenes, and
report `extractionComplete=false`) — `1 passed`, `A4 cancel -> terminal after 3019ms`, server log
`stopping with 5 scenes and the checkpoint at 1/2` → `checkpoint kept for resume` → `Async job CANCELLED`.

**2026-11-14 re-verified (§24 I-9, ledger §6.C 305):** `TestPbCancelAbortsLlm` 2/2 against LiteLLM over the container Ollama
(`[LLM-GATE] route=litellm tier=local analysis=qwen3:8b-ctr`), `chat()` returned 4 ms after the cancel
(`scratch/post10-3/98-i9-ki74-cancel.log:97`, `:99` `Tests run: 2, Failures: 0, Errors: 0`). The cancel fix holds; nothing else
changed. The remaining item — whether `abort-all` and `GET /rest/chat/llm/active` stay reachable by every `user` or move behind
an admin-only gate — is a question for Stephen, recorded here with its default: **leave the gating as it is** until he says
otherwise (it is not a defect; it is an entitlement choice).

### KI-75. `GET /rest/model/{type}/{oid}/full` 404s when a nested foreign model has more than 49 fields — PostgreSQL's 100-argument function limit — **FIXED 2026-10-07** — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-76. Same-named users in different organizations were served as whichever one Service7 cached first — `UserPrincipal` identity was name-only — **FIXED 2026-10-07** (found 2026-10-05) — moved 2026-10-25 to `archive/KnownIssues-closed.md`

### KI-77. Service7 application-profile cache was never evicted — a role grant/revoke after a user's first profile fetch stayed invisible to the UI until Tomcat restarted — **FIXED 2026-10-07** (found 2026-10-07 under KI-4)
`PrincipalService.getApplicationProfile` memoizes the whole `ApplicationUtil.getApplicationProfile` result
(`systemRoles`, `systemPermissions`, `user`, `person`, `userRoles` = the user's direct role participations)
in a static per-URN map, filled on the first `GET /rest/principal/application` and read from thereafter.
`PrincipalService.clearCache()` existed but had no callers: `CacheService.clearCaches()` did not reach it,
and neither membership write path evicted the affected user. Every `page.context().roles` gate in Ux752
derives from `userRoles`, so a `RoleReaders` grant or revoke made after login showed up only after a
restart — and `GET /rest/cache/clearAll`, the documented remedy, did nothing for it. The full diagnosis
(DB showed no participation row while the UI still reported `roleReader:true`, and no `Application profile
for …` log line for any request) is the "Correction, same day" paragraph under KI-4.

**Fix (Service7 only — transport-layer cache, no Objects7 change).**
- `PrincipalService.evictProfile(BaseRecord user)` removes the user's URN entry; `isProfileCached(user)` is
  the test accessor.
- `CacheService.clearCaches()` now calls `PrincipalService.clearCache()`, so `/rest/cache/clearAll` is a
  real remedy for grants made outside this JVM.
- `AuthorizationService.enableMember` (`/rest/authorization/{type}/{objectId}/member/…/{enable}`) evicts the
  actor after a successful `member()` when the actor is a `system.user`.
- `AccessRequestService` auto-provision evicts the subject after it grants the requested membership.
`ScimGroupService` writes `auth.group` membership only, which is not part of the cached profile, so it is
unchanged. Propagation bound: **in-process.** A grant written by another JVM (Console7, a direct Objects7
client) is seen only after `/rest/cache/clearAll` or a restart.

**Verified.**
- Playwright `e2e/principalProfileEviction.spec.js` (live Docker stack, API-only, spec-private non-admin
  `e2etest_profilecache`; admin used only by the `addUserToRole`/`removeUserFromRole` provisioning helpers):
  prime the profile → grant `RoleReaders` → the next `GET /rest/principal/application` lists it with **no
  clearAll** → revoke → gone. Run against the pre-fix container it failed with
  `Received array: ["AccountUsers","Requesters","e2etest_profilecache"]` after the grant; after the hot
  redeploy it is `1 passed`.
- JUnit `TestPrincipalProfileCache` (Service7, `-DskipTests=false`) 3/3: membership change through
  `AuthorizationService.enableMember` as a non-admin role owner evicts and the refetch reflects grant and
  removal; `CacheService.clearCaches()` drops the map; eviction of one user leaves another's entry intact
  and `evictProfile(null)` is a no-op.

---

## Found 2026-10-07 while verifying the outstanding-issues audit (all OPEN; recorded, not fixed)

### KI-78. `GameStreamHandler` cancel of a *running* action is best-effort — the handler can finish and still chirp its result after the client was told `cancelled:true` — OPEN, NEEDS DECISION
`cancelAction` (`GameStreamHandler.java:149-162`) does `inFlight.remove(key)` + `Future.cancel(true)` and
replies `{"cancelled":true,"known":true}` whenever the Future was not already done. For a *queued* task that
is exact (it never runs). For a *running* task `cancel(true)` only sets the worker's interrupt flag;
`executeAction` (`:201-262`) and the `handle*` bodies never check `Thread.currentThread().isInterrupted()`,
and the work they do (JDBC through `AccessPoint`, Olio state updates) is not interruptible, so the body
runs to completion and its `chirp(...)` results reach the client after the cancel reply. The only
interruption-aware spot is the wrapper's catch (`:108-111`), which fires only if some call happened to throw
`InterruptedException`. `TestGameStreamCancel` (6/6 green 2026-10-07) pins the queued-cancel and registry
semantics; it does not cover a running body.
**Recommendation (not applied):** make `chirp`/`chirpError` drop output when
`Thread.currentThread().isInterrupted()` *and* the action is no longer in `inFlight`, and have the long
handlers (`resolve`, `advance`, `interact`) poll `isInterrupted()` between steps. Whether a cancelled action
should also roll back any state it already wrote is the real question and is Stephen's call.

### KI-79. Audit rows for wide-projection reads are silently dropped — `system.audit.description` is capped at 2048 but `AuditUtil.closeAudit` writes the full query key into it — OPEN
`AuditUtil.closeAudit` (`AuditUtil.java:182`) sets `description = getAuditString(audit)`, which is the
full query key including every projected field name. `system.audit` inherits `common.description2K`
(`maxLength` 2048) and `message` is also 2048; only `query` is unbounded. A `/full` or `planMost` read of a
wide model therefore produces an audit record whose `description` exceeds the limit, `RecordValidator`
fails it on the queue writer thread (`Thread-2`), and the row is **never written** — after the hash and
signature were already computed. Nothing in the request path sees the failure; the only trace is the
validator ERROR in the server log. Observed 2026-10-07 while running `chatChainSceneReimageRoutes.spec.js`
against Docker (`olio.charPerson` full-projection reads).
**Recommendation (not applied):** truncate the `description` written by `getAuditString` to the field's
`maxLength` (or to a fixed summary: actor/action/type/objectId) and keep the complete key in the
unbounded `query` field, which already exists for that purpose. No Objects7 change was made because the
audit record's shape is a schema decision.

### KI-80. Portraits created by `POST /rest/olio/olio.charPerson/{id}/reimage` are owned by the olio principal in the world gallery, so the acting user cannot read them back by id, `/media`, or `/thumbnail` — OPEN, NEEDS DECISION
`OlioService.reimageWithConfig` (`OlioService.java:174-272`) resolves the owning book context
(`PbOlioContextUtil.resolveOwningBookContext`, `:259-262`) and generates into
`/Olio/Universes/Books/Worlds/<world>/Gallery/Characters/<name>`; the resulting `data.data` is owned by
`olioUser`. Measured 2026-10-07 on the Docker stack as `e2etest_shared` (the user who issued the reimage):
`GET /rest/model/data.data/{objectId}` → 404 with `AUDIT DENY … One or more query fields were not or could
not be authorized`; `/media/{org}/data.data{groupPath}/{name}` and `/thumbnail/…/{WxH}` deny the same way.
The reimage response body (`oi.toFullString()` of `profile.portrait`, including `dataBytesStore`) is the
acting user's **only** read path. This is exactly the failure mode the 2026-09-14 comment at
`OlioService.java:247-258` describes for the book's Writer role, and the Ux `chat.js:609/708` thumbnail
URLs would 404 for such a portrait. `PbOlioContextUtil.verifyReadGrants` currently scopes read grants to
the book flow, not to ad-hoc reimages.
**Decision needed:** grant the acting user (or the world's reader role) read on the gallery group as part
of `reimage`, or move ad-hoc reimages into the acting user's own gallery. Not changed — it is an
entitlement-model decision.

**2026-11-14 (§24 I-9, ledger §6.C 305) — decision still needed; not changed.** Re-read at HEAD (`OlioService.java:240-280`, last
touched 2026-10-14 `11edfb7b0`): `reimageWithConfig` resolves the owning book context (`PbOlioContextUtil.resolveOwningBookContext`)
and, after generation, runs `genCtx.scanNestedGroups(genCtx.getWorld(), FIELD_GALLERY, true)`, which applies the book's role pair
beneath the world gallery — so a user who holds a role on the owning book CAN read a reimaged portrait back through the book flow.
The residue is exactly the ad-hoc case: a reimage of a character whose resolved world the acting user holds no role on (no book, or
a book they are not a member of). That is the entitlement-model choice named above — grant the acting user (or the world's reader
role) read on the gallery group as part of `reimage`, or generate ad-hoc reimages into the acting user's own gallery — and it is
Stephen's. Default until he answers: **leave**; nothing built. Not re-measured live today (it would need an SD run, and the answer
does not depend on the measurement).

### KI-81. `Auto1111Util.newTxt2Img` ignores the `olio.sd.config` it is handed except for the prompt — OPEN (legacy path)
`Auto1111Util.java:16-38` hardcodes 512×512, Karras, sampler `DPM++ 2M`, cfg 8 and takes only the prompt
text from the config, so every width/height/steps/cfg/sampler/model value on the record is dropped on the
AUTOMATIC1111 dialect. The Swarm path (`SWUtil.newSceneTxt2Img`, and since 2026-10-07 `SWUtil.newTxt2Img`
for character portraits) honors them. Recorded for the SD-config-consistency thread; the Automatic1111
dialect has no live server on the LAN to verify against (Swarm is on .39/.42), so no change was made.

### KI-82. `AuthorizationSchema` effective-entitlement materialized views can take hours and hundreds of GB of temp space to build on a populated database — OPEN
`AuthorizationUtil.createAuthorizationSchema()` (`AuthorizationUtil.java:60-70`, called by
`TestAuthorization` and Console7 `admin -db -patch`, `AdminAction.java:178`) runs the whole script from
`getEffectiveRoleSchemas()` as one `Statement.executeUpdate` (`AuthorizationSchema.java:214-226`). The
`effectiveGroup<actor>ObjectEntitlements` views
(`resources/sql/postgre/effectiveGroupObjectEntitlementTemplate.sql`) are
`SELECT DISTINCT … FROM effective<actor>ActorRoles ⋈ a7_auth_role ×2 ⋈ <actor table> ⋈ effectiveRoles
(model='auth.group') ⋈ a7_auth_permission ⋈ groupedObjects`, where `groupedObjects` is a `UNION ALL` over
**every** non-abstract `data.directory`-derived table — i.e. one row per (actor, effective role,
permission, grouped object). On a database with Olio worlds (thousands of gallery/location records per
group) this is a multiplicative blow-up and the `DISTINCT` spills to disk. Measured 2026-10-07 on `am7db`
(`am7-devpg-emulator`): `CREATE MATERIALIZED VIEW effectiveGroupsystemuserObjectEntitlements` (pid 1978)
still running after **3 h 32 min** with `pgsql_tmp` at **394 GB** and growing ~1.6 GB/min on the shared
Docker volume (`/dev/sde`, 482 GB free at 19:09). Because the script is one implicit transaction, none of
the views are visible to other sessions until it commits — `relation "effectivesystemuseractorroles" does
not exist` from a second connection — so every role/entitlement check that reads them fails for the
duration. The `REFRESH MATERIALIZED VIEW` path (`refreshMaterializedViews`, Console7 `AdminAction.java:192`)
rebuilds the same joins and has the same cost. The build was left running at Stephen's discretion; it was
not cancelled.
**Direction (not applied):** the per-object view should not exist as a materialized product — either scope
it per group (join `groupedObjects` lazily at query time, which is what the group-only PBAC shortcut already
does) or restrict `groupedObjects` to models that actually carry per-object entitlements. Also worth a look
while in there: the template aliases `R` (joined on `EI.effectiveRoleId`) as `baseRole*` and `R2` (joined
on `EI.baseRoleId`) as `effectiveRole*`, which reads as swapped; not verified against consumers.
**Outcome (2026-10-07 20:03):** the build ran 4 h 25 min (`TestAuthorization` reported 1/1 pass, 15907 s)
and then the Docker Desktop WSL2 VM died: `pgsql_tmp` had reached 465 GB, Docker's `ext4.vhdx` grew to
613 GB and **filled the Windows `C:` drive** (1.9 GB free). `df` inside a container reports the sparse
virtual disk (1 TB, "410 GB free"), not the host drive, so the in-container number is useless as a
headroom gauge — check `C:` and the vhdx size on the host. The engine restarted with the `am7test` and
`am7-pg` container records gone (images and volumes survived); every DB-backed test queued after
`TestAuthorization` failed with `Could not retrieve connection info from pool`, and whether the view
build's commit reached disk is unknown until `am7db` is back. Triggered by running `TestAuthorization`
against a populated `am7db`; do not run it (or `admin -db -patch`) on a database with Olio worlds until the
view is restructured.

## Carried from `archive/IssueLog-2026-09-22.md` "Also found on the way" (archived 2026-10-23, D-1 doc cleanup)

The five items below were recorded on 2026-09-26 in `archive/IssueLog-2026-09-22.md` L693-727 as "not fixed — out of scope" and never
tracked here or in the V3 docs. Each bullet is copied verbatim from that section (the file moved from `aiDocs/` to `archive/` on 2026-10-23); the status in each
heading is this doc pass's reading of the current tree, not a test result — three (KI-84/85/86) have fixes present in code that this
pass did not re-run. Numbering continues from KI-82.

### KI-83. Nested-path `request` projection on a foreign `MODEL` field is rejected server-side and `/rest/model/search` answers 200 with an EMPTY body — CLOSED 2026-11-14 (§24 I-9, ledger §6.C 305; carried 2026-10-23)
- A **nested-path `request` projection** (`"connection.serverUrl"` on `olio.llm.chatConfig`) is
  rejected server-side (`FieldException: Field 'connection.serverUrl' was not found on model
  olio.llm.chatConfig`, `DBSearch`/`AccessPoint` ERROR lines) and **`/rest/model/search` answers 200
  with an EMPTY body**, which reads exactly like "no such record". `model-api.md` documents nested path
  syntax as supported (`profile.portrait`); at least for this foreign `MODEL` field it is not. Work
  around by projecting the foreign record and resolving its fields with a second search.

**2026-11-14 CLOSED (§24 I-9, ledger §6.C 305).** Two halves. The valid nested path has worked at the Objects7 layer since
`Query.expandRequestPaths` (2026-10-08, `TestQueryNestedPathProjection`): `"connection.serverUrl"` on `olio.llm.chatConfig` answers
200 with the nested `system.connection` object (`serverUrl` + identity) projected, so the workaround above is no longer needed and
`model-api.md`'s nested-path syntax is correct as documented. What remained was the silent half: a projection the model cannot
honour — an unknown top-level field, an unknown leaf, or a dotted path through a non-model field — reached
`StatementUtil.getSelectTemplate` as a `FieldException`, which `DBSearch.find` wrapped in a `ReaderException` and
`AccessPoint.search` (`AccessPoint.java:617-629`) swallowed into a null result, so `ModelService.search` answered 200 with an empty
body. Now `Query.invalidRequestFields()` (Objects7) runs the same expansion and returns the request entries the schema cannot
resolve, and `ModelService.search` / `searchCount` reject them pre-flight with `400 {"error":"Field '<path>' was not found on model
<type>; a dotted request path must name a foreign model field at every segment but the last"}`
(`ModelService.rejectInvalidRequestFields`, WARN-logged). Proof: `TestModelServiceSearchProjection` (Service7, H2, non-admin
`mssOwner`) 6/6 — valid nested path 200 with the nested value; no projection 200; unknown leaf / non-model segment / unknown
top-level field 400 naming path + model; `/search/count` 400 for the bad path and 1 for the valid one
(`scratch/post10-3/98-i9-ki83-s7.log:844` `Tests run: 6, Failures: 0, Errors: 0`); live on the Docker stack as `e2etest_shared`
after the redeploy: bad leaf 400, valid path 200 with the nested object, count 400 (`98-i9-ki83-live-probe.log`). Residue (not
changed; Stephen's call, default leave): other `ReaderException`s inside `AccessPoint.search` still surface as 200/empty, and an
unknown `type` is not turned into a 400 — this fix covers the projection only.

### KI-84. `GET /rest/olio/picture-book/{oid}/settings` 404s (`Book not found`) for a series-chapter `olio.pb.book` objectId — CLOSED 2026-11-12: re-verified live; `pictureBookChapteredManuscriptUx.spec.js:510-514` now pins `/settings` on every chapter id that just answered `/scenes`, and it answered 200 on all four chapters of the 4-chapter browser run (`scratch/post10-1/10-e2e-chaptered-4ch-rerun.log:81` ok, `:85 1 passed`, `:86 EXIT=0`; ledger §6.C 285). Fix is `PictureBookService.java:980` (`/{bookObjectId}/settings`) → `PictureBookUtil.getBookSdConfig:2030`, which resolves the id through `resolveBookGroupEither` (`:2032`), the same either-id resolution `/scenes` uses
- `GET /rest/olio/picture-book/{oid}/settings` **404s (`Book not found`) for a series-chapter
  `olio.pb.book` objectId** — the same resolution gap Issue 1/B2 fixed for `/scenes`, `/characters`
  and reorder via `resolveBookGroupEither`, not applied to `/settings`. Seen from the wizard's Step 4
  on the `muhpnuzi` ch1 book; the wizard tolerates it.

### KI-85. Scene prompts render `"0 year old boy child"` for adult characters whose `age` was never extracted — CLOSED 2026-11-12: `TestNarrativeUnstatedAge` 3/3 (`scratch/post10-1/1-o7-series-set.log:64`, live LLM `:53 route=litellm tier=local`), and no `age=0` character in the 4-chapter browser run's cast of 17 (`10-e2e-chaptered-4ch-rerun.log:54-70`; ledger §6.C 285). Fix is `NarrativeUtil.isAgeUnstated`
- **Scene prompts render `"0 year old boy child"` for adult characters whose `age` was never
  extracted.** Seen in the `muhpnuzi` ch1 scene "Simon and Braevarn in the Factory": `Simon: lean,
  straight-framed 0 year old boy child …`. `NarrativeUtil.describePhysical` (`:1165`) appends `age +
  " year old "` unconditionally and `getGenderLabel(gender, 0)` yields `boy child`, so an unknown age
  (0) tells SD to draw a child. This is a text-faithfulness defect on the same footing as race and it
  changes the image content. Not fixed here (shared Olio describer + extraction default) — flagged.

### KI-86. Junk duplicate character `"Braevar,"` (trailing list separator) persisted beside the real `Braevarn` — CLOSED 2026-11-12: `TestPictureBookCharacterNames` 29/29 (`scratch/post10-1/1-o7-series-set.log:89`), and no trailing-separator name in the 4-chapter browser run's cast of 17 (`10-e2e-chaptered-4ch-rerun.log:54-70`; ledger §6.C 285). Fix is `PictureBookUtil.CharacterNameResolver` rule 3. Still observed, out of this rule's scope: case-variant / abbreviation near-duplicates (`Caleb Mackay` + `Caleb MacKay`, `Lav. Drake` + `Lavrent Drake`) — an LLM output matter, not reopened here
- **Junk duplicate character `"Braevar,"`** (trailing comma, age 0, "translucent wings") persisted
  alongside the real `Braevarn` (20-year-old man) in the same chapter. Character names coming out of
  reduce-character are not trimmed of trailing punctuation or de-duplicated by normalised name, so one
  LLM slip forks a character. Not fixed here — flagged.

### KI-87. Stephen's real DB (`am72db` on `postgres3`) still holds the pre-fix `pictureBook.reduce-character` prompt template — OPEN, Stephen's call (carried 2026-10-23)
- Stephen's real DB (`am72db` on `postgres3`) still holds the **pre-fix `pictureBook.reduce-character`
  prompt template**; `populatePromptDefaults` does not overwrite existing templates. Refresh is: delete
  the template row(s) for the org, then `POST /rest/chat/library/prompt/init` — Stephen's call, not
  done here. Org 3 on `am7test` was not re-seeded either.

### KI-88. `AccessPoint.authorizeQuery` logs every non-PERMIT policy response at ERROR before the PERMIT one, so a PERMITted read can emit thousands of seven-line `policy.policyResponse` dumps — OPEN, candidate (log volume, not a correctness defect)

**Found 2026-10-23 during the Phase 4 closing gate (PictureBookV3Implementation.md §4.10 / §12.14), not fixed — out of scope,
pre-existing at HEAD.** `AccessPoint.authorizeQuery` (`client/AccessPoint.java:713-719`, unchanged since 915a1440 2026-10-08)
calls `logger.error(pr.toFullString())` at `:718` for each policy response that is not PERMIT while walking the responses for a
query, even when a later response is PERMIT and the audit line for the query is `AUDIT PERMIT`. Each dump is a seven-line
`policy.policyResponse` JSON (`type: deny`, urn `resource.policy.systemreadobject`). Measured in the `am7test-am7-1` container
log: `GET /rest/olio/picture-book/books` (`PbServiceFacade.listBooks` → `PictureBookUtil.countScenesForBook` →
`findMetaNoteByBookLink`, a `data.note` `text LIKE` list per book) iterates 84–85 books × 3 queries and emitted ~10 030 dumps in
~4 s on one request thread during `pictureBookComposition.spec.js` (02:56:08 → 02:56:12 UTC); two `/health` + two `/books`
timing calls 46 256; Ux752 full gate run 7 as a whole 92 371; the flagged serial leg 10 528. Every audit line in those windows
was PERMIT, so this is log volume and some per-call latency, not a denial. Two separate things to decide: (a) whether the
per-response ERROR belongs at DEBUG/TRACE (or only when the final answer is a denial), and (b) whether `listBooks` should stop
issuing a per-book `text LIKE` scan for the scene count. Default: leave both; recorded here so the next person reading a flood
of `type: deny` dumps beside `AUDIT PERMIT` lines does not chase a phantom authorization failure.

---

## Carried 2026-10-25 from archived docs (`archive/IssueLog-2026-08-25.md`, `archive/PictureBookWorkflowOverhaul.md`, `archive/PictureBookSdConfigRefactor.md`)

### KI-89. `POST /olio/picture-book/create-from-scenes` without `pb2BookObjectId` still creates a group+meta-only (PB1) book that `/books`, `/pages`, `/workflow` and the `/v2` reader cannot see — CLOSED 2026-11-14, option (b) (carried 2026-10-25 from `archive/IssueLog-2026-08-25.md` Issue 11)

**Symptom:** a book made by the bare legacy call never appears in `GET /olio/picture-book/books`, and `GET /olio/picture-book/{bookObjectId}/pages` returns `{"error":"Book not found"}`, although its scenes render real images.
**Cause:** `PictureBookUtil.createFromScenes` produces a directory group under `~/Data/PictureBooks/{name}` plus a `.pictureBookMeta` whose `bookObjectId` is the group objectId; it creates no `olio.pb.book` record and no Olio world. `/pages` → `PbServiceFacade.bookPageView` → `requireBook` → `PbBookUtil.readBook` queries `olio.pb.book` and 404s; `/books` lists `olio.pb.book` rows only.
**Status (2026-10-07 audit, unchanged 2026-10-25):** RESOLVED for the Ux752 wizard path — the endpoint accepts `pb2BookObjectId` (`PictureBookService.createFromScenes` → `PictureBookUtil.createFromScenes(..., pb2BookObjectId)`, the W3 legacy path kept deliberately at `PictureBookUtil.java:8828-8833`), the wizard always passes it (`workflows/sceneExtractor.js:311-317`), and then `/books`, `/pages`, `/workflow` and `/v2` all see the book. OPEN for the bare call.
**Decision needed:** (a) auto-provision an `olio.pb.book` + world when `pb2BookObjectId` is absent, or (b) remove the legacy path. Fits `PictureBookV3Design.md` §28.1 Stage 4 / Phase 10 (PB1 removal). Default: decide at Phase 10; nothing before.
**2026-11-10 (Phase 10 P10-6 docs sweep):** still present after P10-1 — PB1's render routes and gates are gone, but this import without a book
id still writes the group + `.pictureBookMeta` and returns `composeJobSkipped: "no PictureBook was bound to the import"`
(`PbServiceFacade.createFromScenesAndCompose`), a book no V3 surface lists. With no PB1 reader left, (b) is the only consistent option; it is
Stephen's call and not done. The P10-5 cleanup (`-pbLegacyCleanup`) does not touch these groups or metas — it covers legacy graph rows,
PB1 `book-sdConfig` / `book-compositeSdConfig` rows and `compositeMode='kontext'` configs only.
**2026-11-14 CLOSED (§24 I-1, option (b) on Stephen's "the word is YES"):** the bookless import path is gone, not the route. `PictureBookUtil.createFromScenes` and
`PbServiceFacade.createFromScenesAndCompose` now throw `PictureBookException(400, "pb2BookObjectId is required: …(KI-89)")` when the id is blank, so
`POST /olio/picture-book/create-from-scenes` is a 400 without a bound `olio.pb.book` and never writes a group or a `.pictureBookMeta`; the
`composeJobSkipped` key and the `POST /{workObjectId}/extract` route (the only other bookless writer) are deleted. The wizard (`sceneExtractor.js`)
always passed the id, so the Ux752 path is unchanged. Proof: `TestPictureBookImportRoutes` 5/5 (Service7 H2, non-admin users: blank / empty /
whitespace id → 400 naming KI-89 with nothing written; nil / random id → 404; a stranger 404, a Read-only grantee 403; no method carries
`@Path(…/extract)`; `/books` and `/pages` still answer for the owner and refuse a stranger), `TestPictureBookNewBookRoutes` 8/8 +
`TestChapBookRestContract` 9/9 + `TestPbRouteGateOrder` 5/5 green, and the live `pictureBookLive.spec.js` import + V3 reader run
(`PictureBookV3Implementation.md` §6.C 297). Existing group+meta-only PB1 books on a
deployment are not migrated or deleted (no reader lists them; `-pbLegacyCleanup` still leaves them) — that residue is KI-91 Q1's call.

### KI-90. A created book's `name` is `Book <slug>`, not the passed `title` — CLOSED 2026-11-14 (§24 I-9, ledger §6.C 305; carried 2026-10-25 from `archive/IssueLog-2026-08-25.md` Issue 10)

Noted during the Issue 10 (`/full` 404) audit on 2026-10-07 as "still open from this entry"; which create path exhibits it was not recorded. Not re-verified on 2026-10-25. Default: leave until it is hit again in the UI, then record the path and fix.

**2026-11-14 CLOSED (§24 I-9, ledger §6.C 305).** Every create path exhibited it: `PbBookUtil.writeBookRow` named every book row
`"Book " + slug` through `bookName(slug, title)` and put the title in `description` only, so the reader header (`pictureBook.js`
`data-pb2-book-name` shows `book.name`), the cover and every list showed the slug (ledger 217 g had recorded the header as "by
design"; it now shows the title). `bookName` returns the trimmed title when one is given and `Book <slug>` only when none is;
`ChapBookUtil` and `PbServiceFacade.createBook` both flow through `writeBookRow`, so series chapters, the wizard and the REST create
are all covered. Shared titles are safe: each book row lives in its own group (`/Olio/Universes/Books/Worlds/<slug>/Book`), so the
`(name, groupId, organizationId)` unique index and the urn (which carries the group path) cannot collide. The name is cut to
`PbBookUtil.MAX_BOOK_NAME_LENGTH` (96): the binding limit is not `common.name`'s 256 but the `urn` column's 255, because
`UrnProvider` appends the normalized name after `am6:olio.pb.book:<org path>:olio.universes.books.worlds.<slug>.book:` (116 +
org-path characters at the longest slug) — a 256-character name was refused by Postgres with "value too long for type character
varying(255)" on the first run (`scratch/post10-3/98-i9-ki90-o7.log:474`). `description` (cap 512) still carries the full title, so
the DTO `title` is unchanged. Proof: `TestPbNewBookRender.case00_createdBookNameIsThePassedTitle` (Objects7, am7db, non-admin
owner) — name = the passed title, description = title, a twin book with the same title creates with a distinct oid and group, an
untitled book is `Book <slug>`, a 300-character title lands cut to 96 with the full title in description: `Tests run: 1, Failures: 0,
Errors: 0` (`scratch/post10-3/98-i9-ki90-o7-2.log:394`). `pictureBookV3SeriesArt.spec.js:591` now asserts the chapter cover shows
the typed title; `pictureBookV3Handoff.spec.js:85`, `pictureBookLive.spec.js:28/:675` and `chapBook.spec.js:1450` comments updated.
Existing rows keep their `Book <slug>` name — no migration; renaming them is a `PATCH` on `name` if Stephen wants it.

### KI-91. PictureBook — leftovers carried from `archive/PictureBookWorkflowOverhaul.md` §7/§8 and `archive/PictureBookSdConfigRefactor.md` "Outstanding" — OPEN (carried 2026-10-25)

Open questions from the 2026-09-19 workflow overhaul that nothing later answers (Q2 is moot — the `picturebook.v2` flag and `PbFeatureFlag.java` were deleted 2026-10-07; Q6–Q9/Q11 were answered 2026-09-19/20 and are recorded in the archived doc):
- **Q1 — legacy PB1 books.** Group 443 is a PB1-only test book. Are there real PB1 books worth keeping readable? If no, delete the `<book>/Characters` fallback outright; if yes, one-time migration (create world + move characters) versus carrying the shim. Overlaps KI-89 and V3 §28.1 Stage 4.
- **Q3 — backfill scope.** Build a graph backfill for `BWO 3` specifically, or accept that books rendered before the graph existed have no graph and must be re-rendered to get one? Backfill cannot invent provenance (`DONE_UNVERIFIED` exists for this).
- **Q4 — orphan test graphs.** Two org-2 test workflows carry 38 orphan nodes. Delete them or leave them? Do not let them become the canvas's first impression. **2026-11-10:** the tool now exists — Console7 `-pbLegacyCleanup` (dry run) / `-pbLegacyPurge` deletes legacy `REFERENCE_STRIP` / `COMPOSITE` nodes nothing in V3 reaches (am7db org 2 dry run: 249 nodes + 6 artifacts + 94 settings rows deletable, 33 retained — `PictureBookV3Implementation.md` §6.C 274); running it is Stephen's call. **2026-11-13:** RUN on his "do the purge" — am7db org 2: 249 nodes + 6 artifacts + 96 settings rows deleted, 35 retained (scene-linked `COMPOSITE` nodes and their `REFERENCE_STRIP` feeders — live V3 data, TestPbGraph's among them); orgs 18 / 21 / 22 / 75 nothing deletable; the Docker stack DB org 3: 3 nodes + 2 settings rows; the LOCAL am72db not touched. Nothing legacy-typed is left that V3 does not reach (`PictureBookV3Implementation.md` §6.C 290). Whether Q4's 38 orphans were among the 249 was not checked — the purge touches only `REFERENCE_STRIP` / `COMPOSITE` rows; V3-typed orphans, if that is what they are, are `PbOrphanUtil`'s and still open.
- **Q5 — does the canvas earn its place?** 889 lines of Ux with no menu entry. Is the graph primarily a provenance record (API + node detail panel) or an interactive editing surface? The answer decides how much canvas to keep.
- **Q10 — existing works.** Do standalone books already in the database become implicit one-chapter series (no data movement), or stay outside the series model?
- **Write-volume caveat.** Graph recording adds node + binding + artifact rows per portrait/landscape/reference/composite; never measured on a 41-scene book.
- **SdConfigRefactor tidy-ups (2026-08-03, never closed):** full catatone first-two-scenes real-content regression (fresh book, export + visually inspect the two composites); the picturebook wizard Playwright specs (`pictureBookWizardUx`, `sdConfigFlow`) were not run then, and `rangeSliderConverge` showed a reimage denoising-scale 0–100 vs 0–1 mismatch "likely pre-existing — not confirmed vs baseline" (see KI-16/KI-43); remove `illustration`/`custom` from `configModel.json` `style.limit`; reconsider the uninstalled `sdXL_v10VAEFix.safetensors` schema default model.

Default: leave all of them; they are listed so the questions are not lost with the archived doc.

**2026-11-14 (§24 I-9, ledger §6.C 305):** re-read as the last PB slice. Q1, Q3, Q5, Q10, the write-volume caveat and the
SdConfigRefactor tidy-ups are all still questions, not defects — none has a default that is not "leave", so nothing was built and
each is restated with its default: Q1 delete the `<book>/Characters` fallback and the group+meta-only PB1 books (default: leave both);
Q3 graph backfill for pre-graph books (default: no backfill — re-render to get a graph); Q5 keep the 889-line canvas as a provenance
surface (default: keep as is, no menu entry); Q10 standalone books as implicit one-chapter series (default: stay outside the series
model); write volume on a 41-scene book (default: not measured); the five SdConfigRefactor items (default: leave; of the two
wizard specs, `sdConfigFlow` is ungated and runs in the §24 U-2 default suite, `pictureBookWizardUx` is gated on `PB_ASYNC_TESTS=1`
and runs in U-3 — their results land in the ledger, not here). Q4 is done (2026-11-13). KI-87 was not touched.


### KI-92. A shared series character's cast description depends on which chapter job wrote first — one `pbDescription` / `pbSceneRefs` attribute row per chapter, read first-of-ties. CLOSED 2026-11-13 (UAT-1, option (a); ledger §6.C 296)

**Found** by the whole-manuscript emulated spec's replay (`pictureBookChapteredManuscriptEmulated.spec.js`, ledger §6.C 295 b): the `pictureBook.compose-scene` prompts recorded on `.42` for Harlot's Eight missed in replay on a cast line that differed only in the character's description — ch6 "The Dragon's Wounds", Caleb MacKay carried ch5's description in the recording and ch6's in replay.

**Cause.** Every chapter's extraction calls `PictureBookUtil.persistCharacterSceneAttributes` (`:1470-1487`), which APPENDS a `pbDescription` and a `pbSceneRefs` attribute row to the character; a series shares ONE `olio.charPerson` per cast member across its chapters (`createCharPerson` `:7764-7793` returns the existing population record), so after N chapters the person carries N rows of each name. The readers — `PbRenderPlanUtil.actorDescription` (`:1122-1144`, the render plan's identity text) and `PbComposeUtil`'s cast line — go through `AttributeUtil.getAttribute` (`:48-60`), which returns the FIRST equal-name row of a query ordered by `name` only (`common/attributeModel.json:31-32`, `StatementUtil:617/:657`). With the chapter jobs running 2-wide (`am7-asyncjob-1/2`), the first row is whichever chapter's job wrote first — so the description a scene composes and renders with is interleaving-dependent, not a function of the scene.

**Effect.** Harmless to the pipeline (the description is one baseline line, every row is a real description of the same character) but non-deterministic across runs, and never the scene's own chapter by design; it is also why the emulated spec pins the `chat` kind by pipeline shape rather than to zero synth (the fixture set cannot be exact-key stable for that kind).

**Options (Stephen's call, ledger §24 UAT-1):** (a) one attribute per chapter (`pbDescription:<chapterObjectId>`; readers pick the scene's chapter, fall back to any); (b) one row, updated in place (last chapter wins — deterministic only with one job); (c) leave it, the description is a baseline not a per-scene outfit. Default if nothing is said: (c), this entry stays OPEN. Nothing is built until answered.

**Fix (2026-11-13, option (a), built under Stephen's "the word is YES, do it all" — ledger §6.C 296).** Each chapter now writes its own `pbDescription:<bookObjectId>` / `pbSceneRefs:<bookObjectId>` row (`PictureBookUtil.bookScopedAttributeName`, `ATTR_BOOK_SCOPE_SEPARATOR = ":"`), **upserted** on re-extraction (`persistCharacterAttribute`: an existing scoped row is rewritten in place, never appended), and the unscoped row is seeded once — by whichever chapter writes first — as the fallback for book-less readers and for data written before the per-book rows. `PictureBookUtil.readBookScopedAttribute(record, attr, bookObjectId)` is the one reader (scoped row when non-blank, else the unscoped row, else null); every production reader that knows the scene's book goes through it — `PbRenderPlanUtil.actorDescription(cp, bookOid)` / `physicalDescription` (the render plan's identity line, `actorsOf`), `PbComposeUtil.castBlock(cast, bookOid)` (compose-scene and cover prompts) and `collectCast` tier (b) (`pbSceneRefs`), `resolveSceneCharacter(…, bookOid)` (the portrait prompt, `PbNodeExecutor.executePortrait`); `mergeCharacters` unions the PB2 book's scoped `pbSceneRefs` row as well as the unscoped one. A book-less write keeps the pre-fix append shape. The chapter's book is the PB2 `olio.pb.book` (`pb2Book` at the write site), not the chapter record. **Also fixed on the way:** `PbWatchedFields.projection(olio.charPerson)` never requested `attributes`, so the declared watched `pbDescription` rendered as the null token forever and a description edit never staled a portrait; the projection now carries it, the canonical form renders the bare row then the scoped rows sorted by name (order-independent across the 2-wide chapter jobs), and `WATCHED_SET_VERSION` moved `watched/v4` → `watched/v5` — one one-time STALE wave over every stored refHash, by design. **Test:** `TestPbSharedCharacterChapterAttributes` 2/2 against am7db as `testUser1` (per-book rows in both write orders, re-extraction upsert, fallback for an unknown / blank book, the legacy direct-row shape, `actorDescription` / `castBlock` per book, refHash moves on a description write and is stable, scoped segment identical for A-then-B and B-then-A), regression `TestPbSeriesCast#testResolveSceneCharacterPrefersChapterShadow` 1/1, `TestPbComposeFallback` 14/14, `TestPbLocationSchema` 3/3, `TestPbV4Schema` 8/8, `TestPbWardrobe` 10/10 (36/36, ledger §6.C 296 c). The emulated spec's `chat` kind still pins by pipeline shape: the recorded fixtures carry the first-of-ties descriptions, so an exact-key pin would need a re-recording on `.42` (ledger §6.C 296).


### KI-93. Every `ObjectPicker` can hide a record created a moment ago for up to 6 minutes — the server search cache is cleared on UPDATE / DELETE only, never on CREATE, and the pickers opened with `cache:true`. CLOSED (client half) 2026-11-15 (UAT-4; ledger §6.C 312) — server half is Stephen's

**Found** by §24 U-3's `pb-litellm` set: `pictureBookFanOut409Reuse.spec.js` stayed red after its fixture names were changed to sort first (`000-…`, `105-u3-pb-litellm-rerun.log:15`) — the wizard's "Browse Documents" picker did not list the `.txt` the spec had just uploaded to `~/Data`. The retained trace shows the picker's `search/count` = 120 while its page-1 `/rest/model/search` (`cache:true`, sort `name` asc, 10 rows) answered `totalCount` 119 without the doc; the identical body replayed with curl as `e2etest_shared` after the entry aged out returned the doc at row 1 (`scratch/post10-3/105-u3-tracefanout/`, deleted at the U-3 hand-back). Layer isolated per `troubleshooting.md`: the raw API was serving a stale cached page, the UI query was correct.

**Cause.** `CacheDBSearch` (`io/db/cache/CacheDBSearch.java`) serves any query sent with `cache:true` from its map for up to `maximumCacheAgeMS` = 360000 (`:30`, `:78`), keyed per actor + type + sort + order + range + request projection + conditions (`QueryUtil.key`, `:79-118`). `DBWriter.write` clears the cache on `RecordOperation.UPDATE` (`:171-173`) and on delete (`:105`) and on nothing else — a CREATE leaves every cached page of that type intact, although a new row changes every list page of its group. On the client, `am7client.create` clears only the in-browser cache (`am7client.js:269-275`); the server round-trip `am7client.clearCache(type, false)` (`GET …/cache/clear/{type}`, `:149-177`) is called by the object editor after its saves (`object.js:280/294/311/519/576`) but not by `fileUpload.js` / `dnd.js uploadFiles`, nor by anything that creates through `POST /rest/model` from a test or a script. The list view already survives this: its `oninit` sets the one-shot `pagination.pages().noCache = true` (Issue 4, `list.js:1382-1385`), which `pagination.getSearchQuery` turns into `am7client.clearCache(type, true)` (in-browser only) + `cache:false` in the request body on the first load (`pagination.js:88-91`, cleared at `:157-158`). `listPage.openForPicker` and `pickerNavigateTo` (`list.js`) called `pagination.new()` without it, so a picker whose page-1 key had been warmed by an earlier open in the same session (the same user's own "Browse Documents" click a minute before) was served that earlier page.

**Effect.** Every `ObjectPicker` (the PictureBook wizard's "Browse Documents" / "Select Chat Config", the ChapBook pickers, the olio pickers) can omit a record created since the previous open of the same picker by the same user, for up to 6 minutes, and `search/count` disagrees with the page — the symptom reads as "my upload is missing". Per-actor key, so one user's stale page is never served to another.

**Fix (client half, 2026-11-15, ledger §6.C 312).** The same one-shot `pagination.pages().noCache = true` after `pagination.new()` in both picker entry points, `openForPicker` and `pickerNavigateTo` (`src/views/list.js`), so every picker open and every source switch inside it clears the in-browser cache for its type and reads page 1 with `cache:false`, which bypasses the server's result cache (`CacheDBSearch.getCache` serves only `query.isCache()`); later pages inside the same open stay cached as before. U-1: `npx vite build` `109-uat4-vite-build.log` EXIT=0 (deployed `dist/assets/index-Bkv3S91j.js`), `npx vitest run` `109-uat4-vitest.log:16-17` 114 files / 1701 tests passed. Regression pin: `pictureBookFanOut409Reuse.spec.js` now sends the picker's exact page-1 query (`pickerPage1Names`, same key) with `cache:true` BEFORE the upload, so the picker it opens afterwards must survive a warmed stale page; it logs the post-upload `cache:true` re-read as an observation (whether the server still serves the stale page is the server half, not pinned). Evidence: rerun 2 on the deployed dist (`105-u3-pb-litellm-rerun2.log:12-22`) listed the just-uploaded `.txt` and the just-created chat config in both pickers and went on to extract both chapters — its red was at the fan-out wait (`:23`, `:30`, `:62`, `:64`), the spec's own clean-run-only landing assertion against the route's declined passages, not the pickers; rerun 3 with the corrected wait loop and the helper reading the `io.queryResult` envelope (`105-u3-pb-litellm-rerun3.log:7-9`; its own red is at the fan-out — the route declined every chapter-2 passage, a product red → UAT-5 / KI-94) logged the warm-up `10 rows` and the post-upload `cache:true` re-read as `NO (stale page served)` — the stale server page is real — and the picker found the doc.

**Server half — Stephen's call, not built (⚠ default: leave).** (a) `DBWriter.write` could call `CacheDBSearch.clearCacheByModel` (`:166-168`) on CREATE as it does on UPDATE / DELETE — one line, but it widens cache churn on every bulk write (Olio seeding, PB extraction fan-out) and is a persistence-layer policy; (b) `fileUpload.js` / `dnd.js uploadFiles` could call `am7client.clearCache(type, false)` after a successful upload as `object.js` does. With the client bust in the list view (Issue 4) and the pickers (this entry) every Ux752 surface that lists a type re-reads fresh on open, so neither is needed for the UI; a script or test that creates through REST and then searches with `cache:true` still sees the stale page for up to 6 minutes — send `cache:false` or call `GET /rest/cache/clear/{type}`.

### KI-94. A completion the model server's content filter withheld (`finish_reason=content_filter`) was reported as "the model did not finish within the request timeout", or silently "recovered" as a successful 0-scene passage — never as a decline the user could retry. CLOSED 2026-11-15 (UAT-5; ledger §6.C 313).

**Found** by §24 U-3's `pb-litellm` set, rerun 3 (`105-u3-pb-litellm-rerun3.log`): `pictureBookFanOut409Reuse.spec.js` drove the wizard's chapter fan-out through chat config `000-litellm-azure` (LiteLLM → a reasoning model). Chapter 2 came back with no scenes; the wizard said "the model did not finish within the request timeout" for one passage and nothing at all for two others, which it had counted as successful. The Langfuse observations for those calls, and a `stream:false` replay of the identical body through LiteLLM, showed the same thing each time: the stream ended with `finish_reason: content_filter`, the content was empty, `{"` (2 chars) or a 24-char fragment, and usage billed the full generation — the model wrote the extraction and the completion-side filter withheld it. (The upstream hostname seen in those observations is never written into any tracked file.)

**Cause.** `Chat.processStreamChunk` logged a WARN on the non-`stop` finish reason but recorded it nowhere a caller could read. `PictureBookUtil.callLlmInternal` therefore saw a null or empty message like any other infrastructure failure: `attemptChunk` logged "No LLM content for … — no reason reported" (`PictureBookUtil.java:5919`), and because the call had taken longer than `LLM_INFRA_FAILURE_MS` (5000 ms, `:5913`) `slowFailure` labelled it "timed out … NOT retrying" — the wizard's "the model did not finish within the request timeout". A 2- or 24-char fragment never reached that branch: `parseLlmJsonObject` "recovered" it into 0 top-level keys (`:3846`) and the passage counted as a SUCCESS with no scenes. Three of the four declines in rerun 3 were never recorded as failed passages and could not be retried.

**Effect.** Any extraction (chapter fan-out, single-book extract, `guess-apparel` and every other `callLlmInternal` prompt) through a model server that filters completions reported the wrong reason, or no reason, for passages it silently lost. The user was told to wait longer, or shown a chapter with fewer scenes than the text holds and no problem at all; retryFailedChunks had nothing to retry.

**Fix (2026-11-15, ledger §6.C 313).** `Chat` now carries the choice's `finish_reason` in a per-call holder (`finishReasonOut`) written by `processStreamChunk` and published into the ThreadLocal `LAST_CALL_FINISH_REASON` by the CALLING thread after the buffer latch, in both post-latch branches — the same hand-off `sawTerminator` / `runawayFired` already use — with `getLastCallFinishReason()` / `isLastCallContentFiltered()`, reset per call. `callLlmInternal` treats a content-filtered completion as a soft decline: WARN "LLM completion content-filtered for prompt '…' — discarding the N-char fragment" (the filtered request is logged for the operator), `LAST_REFUSAL` set, null returned, so `attemptChunk` records `KIND_REFUSAL` — "the model declined the passage after Nms — NOT retrying with the same model" — and the wizard shows "the model declined to process this passage (content policy) — retry it with a different model", retryable. `LlmEmulator` gained a `content_filter` fault mode and, more importantly, now completes every emulated response asynchronously (a 25 ms delayed executor, mirroring the HttpClient worker production uses): the FIRST version of this fix set the ThreadLocal inside `processStreamChunk`, passed its JUnit 4/0/0 because the emulator completed inline so the consumer ran on the caller, and never fired in Tomcat — rerun 4 was green by the spec's tolerance while the app log still said "no reason reported". `TestPbContentFilterDecline` (4 tests) now asserts the consumer thread differs from the caller and went red (`110-uat5-junit-red.log:481`, 4 failures) → green (`110-uat5-junit2.log:444`) on the holder fix; rerun 5 proved the fix fires on `am7-asyncjob-1` and on the HTTP thread; rerun 6 green (`105-u3-pb-litellm-rerun6.log:36`).

**Left (⚠ default: leave).** `GET /olio/picture-book/{oid}/scenes` answers 404 "Book not found" for an EXISTING `olio.pb.book` that has no scene group linked yet (`PictureBookUtil.listScenes` → `resolveBookGroupEither`) — the state of a chapter whose every passage was declined. The spec accepts 404-or-empty for such a chapter; whether the route should answer 200 + [] for a book that exists is Stephen's call. **2026-11-15: built as §24 UAT-6 / KI-95 (ledger §6.C 316) — the route answers 200 + `[]` for a readable V3-only book; the U-6 re-runs showed the same 404 broke the Manage Characters dialog for every unextracted chapter, so it was a product defect, not a question.**

### KI-95. `GET /olio/picture-book/{id}/scenes` and `/characters` answered 404 "Book not found" for an EXISTING V3-only book the caller owns, and the Manage Characters dialog hung on it with an unhandled rejection — CLOSED 2026-11-15 (§24 UAT-6; ledger §6.C 316; closes KI-94 "Left")

**Found** by §24 U-6's solo re-run of `pictureBookNavigation.spec.js` (`scratch/post10-3/107-u6-pbnav-rerun3.log:18-19`): the PB2 reader test failed on the ./helpers/fixtures.js console capture — `[pageerror] List characters failed: 404` — after clicking the list row's Characters button on a fixture book.

**Cause.** Both PB1 read routes resolved the book through its PB1 scene `data.group` only (`PictureBookUtil.resolveBookGroupEither`), so a V3-only `olio.pb.book` — every `POST /chapter` fixture (there is no `POST /books` route) and any product-created chapter whose extraction has not run yet — was "not found" although `PbBookUtil.readBook` answers it for its owner. The client half: `features/pictureBook.js` `renderPb2CharactersButton` → `openCharacterManager` → `pictureBookCharacters.js` `refreshList` awaited `listCharacters` with no catch, so the dialog stayed on "Loading characters…" and the rejection escaped to the page.

**Effect.** Every chapter created in the wizard and not yet extracted (and every e2e fixture) showed a dialog that never settled; the REST routes could not be used to ask "what does this book have" without a PB1 scene group.

**Fix (2026-11-15, ledger §6.C 316).** Objects7: `PictureBookUtil.isReadableV3OnlyBook(user, bookObjectId, orgId)` = `PbBookUtil.readBook(...) != null` — through `AccessPoint` as the CALLER, never the olio principal, so an id that is absent-to-me stays 404 (the same "absent-to-me ≠ absent" rule the security-reviewer's finding 1 established for `PbBookUtil.bookExists`, which is write-path only). `listScenes` answers `[]`, `listCharacters` / `resolveTrustedCharsGroup` answer the world-population cast or `[]`; absent id and another user's book still 404. Ux752: `refreshList` try/catch → `listError` rendered inline (`data-testid="pb-chars-error"`) plus `page.toast('error', 'Could not load characters: …')`; empty state `data-testid="pb-chars-empty"`. Tests: `TestPbV3OnlyBookLegacyReads` on am7db as two non-admin users (`111-uat6-junit.log:174`, `:11987`, `:12101` `Tests run: 1, Failures: 0`, `:12108` `BUILD SUCCESS`); new `e2e/pictureBookV3OnlyBookCharacters.spec.js` (`ensureSharedTestUser`; REST 200/200 + absent 404/404; row → dialog empty state with no pageerror; stubbed 500 → inline error + toast) `111-uat6-e2e.log:12` `3 passed`; `pictureBookNavigation.spec.js` solo `107-u6-pbnav-rerun4.log:16` `6 passed`. Jar `3610f91f45de975cc5b9c8fcb480a288` + dist `index-DIlPVJHL.js` live on the stack 16:42:52Z.

### KI-96. `GET /olio/picture-book/books` enumerates at most 400 candidate rows (`PbServiceFacade.LIST_BOOKS_CANDIDATE_CAP`, name-sorted ascending) with no paging and no "more" indicator — a user with more than 400 non-ChapBook books silently loses the ones that sort last — OPEN (⚠ Stephen's call; default: leave)

**Found** 2026-11-15 by §24 U-6's solo re-run of `pictureBookChapteredManuscriptEmulated.spec.js` (`scratch/post10-3/107-u6-chaptered-rerun.log:165-166`, test 4 `Expected 10 Received 9`): weeks of emulator fixtures (62 series / 404 chapters created by earlier runs and never deleted — my spec defect, fixed the same day: precondition `< 400` + `afterAll` series delete, and the backlog deleted through the API, `107-u6-emu-cleanup.log:68`) pushed the shared test user over the cap, so one chapter of the newest series fell off the end of the name-sorted candidate set and the selector listed 9 of 10.

**Why it is a product question, not a test one.** `listBooks` (`PbServiceFacade.java:2339-2403`) enumerates `createdByObjectId + organizationId` candidates with `setRequestRange(0, 400)` and then reads each as the acting user — the bound exists so the per-row `readBook` cost stays finite, and it is sorted by `name` so the cut is deterministic, but nothing tells the client the list is truncated: `GET /books` returns a plain array and the PB2 selector (`features/pictureBook.js`) renders what it gets. Options: (a) leave — 400 story books per user is far above any real library, and the ChapBook exclusion is already a condition of the candidate query so ChapBooks cannot consume the budget (the P3-8 run-5 lesson); (b) add `startRecord`/`recordCount` paging + a `truncated` flag the selector shows; (c) sort newest-first so the cut hides the oldest, not the alphabetically last. Default (a).

### KI-97. Chat v1 Scene Gallery → Generate: the per-chat `olio.sd.config` (`sdcfg-chat-<chatConfigObjectId>`) is silently NOT saved when the button is clicked before `doPeek()` has resolved the session's chatConfig — OPEN (⚠ Stephen's call; default: leave)

**Found** 2026-11-15 by §24 U-6's full Ux752 gate RUN 3 (`scratch/post10-3/107-u6-verify3.phases.log:2050`, `x 620 [chromium-vite] bugfix3-live.spec.js:459 … (13.0s)`; passed on retry `:2058`; passed in runs 1 and 2 — a flake of the 2-worker gate, not of the spec's logic). The spec's assertion that failed is its last one — `Generate must persist sdcfg-chat-<chatConfigObjectId> in ~/Data/.preferences … Expected: true Received: false`. The trace's REST timeline shows what happened: fixture `POST /rest/model` 18:41:02.863Z → the page's two `GET /rest/model/olio.llm.chatConfig/…/full` at 18:41:06.420 and 18:41:06.953 → `GET /rest/olio/randomImageConfig` 18:41:07.023 → the config searches 18:41:07.938 / 18:41:08.310 → `POST /rest/chat/…/generateScene` 18:41:09.035 (intercepted 204) → the spec's own search 18:41:09.607 — and **no create or PATCH of an `olio.sd.config` between the gallery's lookup and the generate call**: the per-chat save was skipped, not failed.

**Cause.** `features/chat.js:95-107` `doPeek()` sets `chatCfg.chat = fullCc` only after an async `am7client.getFull("olio.llm.chatConfig", …)`; the toolbar's Scene Gallery button (`features/chat.js:936`) passes `chatCfg` to `SceneGenerator.openSceneGallery(...)`, which reads `chatCfg.chat.objectId` **at click time** (`chat/SceneGenerator.js:405`). When the click lands before that fetch resolves, `_chatConfigObjectId` is null, `perChatConfigName()` (`:32`) returns null, and `persistConfig()` (`:160-172`) saves the per-chat record only `if (name)` (`:168`) — its `false` return is discarded at `:243` (`await persistConfig();`), so the generate proceeds with the dialog's config and nothing is persisted, with no message. A user who opens the gallery quickly on a fresh session gets a scene with the settings they chose and, the next time, the defaults again.

**Why a KI and not a §24 UAT item.** Chat v1 scene generation, pre-§24, outside PictureBook V3's scope and outside the §24 diff (`bugfix3-live.spec.js` is commit `7d7ae48f6`, untouched; the spec's assertion is right and a spec-side wait would mask the race). Options: (a) leave; (b) `openSceneGallery` resolves the chatConfig id itself (`inst.api.chatConfig()` is synchronous — `features/chat.js:99`) instead of reading `chatCfg.chat`, so the per-chat name never depends on `doPeek()`'s timing; (c) honour `persistConfig()`'s return and tell the user the config was not saved. Default (a).

### KI-98. Chat v1 "New Chat Session" dialog: a name the user types while the defaults are still loading is overwritten by the auto-generated default name — OPEN (⚠ Stephen's call; default: leave)

**Found** 2026-11-15 by §24 U-6's full Ux752 gate RUN 3 (`scratch/post10-3/107-u6-verify3.phases.log:2271`, `x 659 [chromium-vite] chatDeleteE2E.spec.js:14 … (17.0s)`; passed on retry `:2300`; red twice in RUN 1 and once in `107-u6-vite-rerun1.log`, green solo `107-u6-chatdel-rerun.log:13`). The failing assertion was `expect(result.error).toBeUndefined()` with `"Not found"`: the spec had filled `input[placeholder="Session name"]` with `DelE2E-<ts>` 2 s after the dialog appeared and clicked Create, but the trace's `POST /rest/chat/new` response (18:44:14.874Z) carries `name: "scratchy skinny turtle - chapBook.landscape-prompt"` — the auto-generated default — so the session the spec then looked for by name did not exist (the sidebar list it searched, 280 rows at 18:44:18.437Z, was fresh: the product's create path and the spec's `CM.refresh()` both cleared the server cache first).

**Cause.** Both New-session entry points (`features/chat.js:1239-1248` the "New Session" button, `:1368-1377` `ConversationManager.onNewSession`) reset `newSessionName = ""`, open the dialog, then `await loadNewSessionDefaults()` (`:1038` — up to five REST calls: library group + `olio.llm.chatConfig` list, library group + `olio.llm.promptTemplate` list, then the `olio.llm.promptConfig` fallback) and `await updateNewSessionDefaultName()` (`:1092` — one more `GET …/chatConfig/…/full`, then `newSessionName = name` at `:1128` **unconditionally**). The input is bound `value: newSessionName` (`:1177`), so anything the user typed before that chain settles is replaced. Solo, the chain settles inside the spec's 2 s wait; under the 2-worker gate it took longer and the overwrite landed after the fill.

**Spec correction (mine, 2026-11-15, §6.C 317).** `chatDeleteE2E.spec.js` is in the §24 diff (the §6.C 145 (c)(1) locator correction), so its red is my defect to correct: the spec now waits for the dialog to populate its default name (`expect(nameInput).not.toHaveValue("")`) before replacing it — what a user sees before typing — and keeps every assertion; solo `--retries=0` re-run quoted in §6.C 317. **Product question, not fixed:** `updateNewSessionDefaultName()` should not replace a name the user has already typed (set the default only while `newSessionName === ""` or still equals the previous default) — chat v1, pre-§24, outside PictureBook V3's scope. Default: leave.

## Auth / tokens (2026-12-19)

**Line drift (2026-12-21):** still OPEN; the `chat.js` refs above have moved — `updateNewSessionDefaultName` is now at `:1257` and the unconditional `newSessionName = name` at `:1293`.

### KI-99. The `${jwt}` JAAS login checks only the token's signature — the user is resolved from the request's org + the token's `sub`, never bound to the token identity — and the websocket's simple JWT has no expiry — OPEN (design correction written; fix deferred by Stephen)

**Found** 2026-12-19 while investigating "logout doesn't work": with two tabs open, the tab that did not log out reconnected through `pageClient.js` `reconnect()` → `loginWithPassword(org, "${jwt}", page.token)` and re-established the shared session. That auto-relogin is by design (it survives server restarts). The defects are in the token: `TokenService.createSimpleJWTToken` sets no `exp`, and `AM7LoginModule` (`:127-131`) verifies the signature, then logs in the user named `sub` in whatever org the request names. Stephen confirmed the lookup reading. Not yet demonstrated by a test.

**Design correction:** `JwtLoginCorrection.md`. §3: check name, org claim and `user.urn == jti (== kid)`. §4: add `exp` and catch `JwtException` in all three consumers. §5: `createJWTToken` treats the seconds-valued `TOKEN_EXPIRY_*` constants as minutes, so "1 week" tokens last about 420 days. §6: to verify — owner readability of the `jwt` key spool combined with `sbi` header trust, and `LoginService:216` logging tokens. §7: logout revocation and the incomplete Ux752 `page.logout()` teardown, out of scope. §8: the tests the fix needs.

### KI-100. Card game: the "craft flavor text" and "trade failure reason" e2e tests never inspect the fix they are named for — OPEN (found 2026-12-20, read-only status check)

`AccountManagerUx752/e2e/cardGame.spec.js:393` and `:419` load the page, then return `true` from every branch that is reached once the card-game module exists (`:411-413`, `:431-433`; the craft test's only `false` is "module not found"). Neither reads `gameState.js:1503` (craft flavor) or `:1437-1438` (trade failure reason). They are fake tests under `.claude/rules/llm-conduct.md` rule 1 and give no protection to the correction-plan fixes they claim to pin. Fix: exercise a craft and a failed trade through the game state and assert on the produced text / reason, or delete the two tests. Status context: `CardGameStatus.md`.

### KI-101. Card game and Magic8 have no automated coverage of actually playing / running a session — OPEN (found 2026-12-20, read-only status check)

**Card game:** no Vitest or Playwright test plays a round — initiative, equip, placement, resolution, threats, game over, campaigns, status effects, AI, voice, art pipeline and designer (correction-plan checklist §4.4–4.12, §4.14–4.18 in `archive/cardGameCorrection.md`) are covered only by the in-app `testMode.js`, run by hand. **Magic8:** no test clicks Start Session; `e2e/biometrics.spec.js` checks the config screen renders, `e2e/magic8Connection.spec.js` checks the connection and one LLM round trip (diagnostics' live-LLM passes are logged, not asserted), `magic8SdConfigDefaults.test.js` checks SD defaults. Audio, visuals, the director loop, image generation and recording are untested. Status: `CardGameStatus.md`, `Magic8Status.md`.

### KI-102. Agent7 chain: `ChainEventHandler.java` is never referenced — OPEN (found 2026-12-20, read-only status check)

`AccountManagerService7/src/main/java/org/cote/sockets/ChainEventHandler.java` has no reference anywhere in Java source; `WebSocketService` streams chain events through its own inline listener (`handleChainRequest`). Either wire it in place of the inline listener or delete it. Plan status: `../AccountManagerAgent7/CHAIN_PLAN.md` "Status 2026-12-21".

### KI-103. ISO 42001: `ComplianceService` does audit aggregation and pattern resolution in Service7 — business logic in the transport layer — OPEN (architectural debt; acknowledged in the ISO plan)

`AccountManagerService7` `ComplianceService.java` (~327 lines) builds summary / violation / pattern views from DENY audit records itself instead of delegating to an ISO42001 / Objects7 factory, contrary to `.claude/rules/architecture.md` ("No business logic in Service7"). No Ux752 view calls it. The ISO plan's "Open architectural debt" section (`ISO42001/iso42001-implementation-plan.md`) carries the line refs. Fix: move the aggregation behind `ISO42001ServiceFacade` (or an Objects7 audit util if it is not ISO-specific) and leave the REST class as a shim.

### KI-104. ISO 42001: `StatisticalAnalyzer.kruskalWallis`, `fisherExactTwoSided` and `SwapTestRunner` have no main-code callers — OPEN (reserved; do not delete without Stephen)

Grep-verified 2026-12-20/21: nothing under `src/main` calls them; only tests do. Either wire them into scoring/reporting (the design names them for multi-group and small-sample cases) or mark them explicitly reserved. Tracked in the ISO plan's "Open architectural debt" section and `../AccountManagerUx752/aiDocs/Iso42001UxGapAnalysis.md` §4.

### KI-105. Ux752 game-stream push routing can never fire — `page.gameStream` is never assigned — OPEN (found 2026-12-21, doc cleanup)

`AccountManagerUx752/src/core/pageClient.js:488` routes game push messages only `if (page.gameStream)`; `page.gameStream` is initialised `undefined` at `:922` and nothing assigns it — `src/main.js:69` puts the stream on `page.components.gameStream` instead. So server game-event chirps are silently dropped. No current Ux752 view uses `core/gameStream.js` (the v2 deck game is REST-only), so nothing visible breaks today; it bites the first view that does. Fix: route via `page.components.gameStream` (or assign `page.gameStream`). Context: `archive/Ux7-websocket-cardgame-plan.md`.

### KI-106. Service Status: the Playwright spec from the design (§9) was never written — OPEN (low; found 2026-12-21, doc cleanup)

`ServiceStatusDesign.md` §9 calls for a spec covering shared-user 200/403, an admin running a check, the sentinel `apiKey` absent from the response, and a deep leg gated behind `SERVICE_STATUS_DEEP`. Only tab navigation in `e2e/adminPanelTabs.spec.js` exists. The Java side has its tests (listed in the design's status note).

### KI-107. `CertificateUtil.generate` issues CA-signed certificates that do not chain to their CA — OPEN (found 2026-12-21, source read during SPIFFE gap analysis; not reproduced)

`AccountManagerObjects7/.../util/CertificateUtil.java:160-221`. When a `signerBean` is passed (every leaf from `KeyStoreUtil.getCreateStore(owner, name, signer)`, e.g. `TestAuthentication:212`): (1) the `JcaX509v3CertificateBuilder` gets `x500Name` as **both issuer and subject**, so the leaf claims to be self-issued; (2) `authorityKeyIdentifier` is computed from the **subject's** public key, not the signer's; (3) `keyUsage` is `keyEncipherment` only for CAs and leaves alike — a CA needs `keyCertSign`, a signing/TLS leaf `digitalSignature`; (4) serial = `now.toEpochMilli()`, so two certs in one millisecond collide; (5) only a DNS SAN is supported (no URI SAN, no EKU). Expected effect: standard PKIX path building (Java `CertPathValidator`, OpenSSL, Go) will not validate an AM7 leaf against the org CA. **Not yet demonstrated** — the first step of the fix is a JUnit that builds CA→leaf and runs `CertPathValidator`, shown failing on current code. Blocks `SpiffeIdentityPlan.md` P0. (`createCertificate` at `:256` handles the issuer DN correctly but is a separate RSA-only helper.)

### KI-108. Ux752 policy list "shield" button calls `page.components.dialog.loadPolicyTemplate`, which Ux752 does not define — OPEN (found 2026-12-21, grep only; not clicked)

`AccountManagerUx752/src/views/list.js:1047-1054` adds the button on `policy.policy` lists. The only definition is the deprecated `deprecated/AccountManagerUx7/client/components/dialog.js:1997` (exported at `:2041`); a grep of `AccountManagerUx752/src` finds no other occurrence. Expected: `TypeError` on click, no policy created from template. Fix: port `loadPolicyTemplate` (it uses `am7model.policyTemplates`, `core/formDef.js:6363`). Tracked in `PolicyExecutionApiPlan.md` §4.3.

### KI-109. `PolicyEvaluator` keeps per-evaluation state in instance fields on the one shared `IOContext` instance — OPEN (concurrency; found 2026-12-21, source read; not reproduced)

`IOContext.java:85` creates a single `PolicyEvaluator`; `PolicyUtil.evaluateResourcePolicy` (`PolicyUtil.java:377`, the PBAC path), `OlioPolicyUtil:58` and `ResponsePolicyEvaluator:180` all use it. `pendingDetected` (`PolicyEvaluator.java:66`) is reset at `:170`, set at `:274`, and read at `:186`, `:201`, `:244` within one evaluation, with no synchronization. Two concurrent evaluations can therefore see each other's flag: thread B's reset can clear thread A's pending APPROVAL result, so A continues the rule loop — under `condition ANY`, a later passing rule would return **PERMIT without the approval** (fail-open); conversely A's flag can make B return `PENDING_OPERATION` (spurious deny). Only matters when APPROVAL patterns exist and evaluations overlap. `trace` (`:65`) is likewise process-global (`PolicyUtil.setTrace` toggles it for everyone — acceptable for a debug switch, but note it). Fix: make the state local to `evaluatePolicyRequest` (pass a per-call context through `evaluatePolicy`/`evaluateRule`), or a new evaluator per call. Needs a concurrent JUnit that shows the cross-talk before and not after.

### KI-110. `PolicyEvaluator` / `FactUtil` trust the policy request — unsafe to expose to callers as-is — OPEN (latent; blocks the policy execution API; found 2026-12-21, source read)

Fine for today's in-process callers, which build requests themselves; becomes an authorization bypass the moment a request comes from a client. (1) `getPolicyFromRequest` (`PolicyEvaluator.java:151`) resolves the policy by URN with raw `search.findByUrn` — no PBAC. (2) `getFactParameter` (`:670`) replaces the policy's PARAMETER fact with the request's whole fact record; `FactUtil.recordRead` (`FactUtil.java:327`) then `reader.read`/`readByUrn`s the request-chosen `modelType` + `sourceUrn` without authorization (existence/attribute oracle), and `reader.populate(pfact, …)` (`:359`) populates a request fact that carries an `id`. (3) `contextUser` is read from the request (`PolicyEvaluator.java:466,504`, `FactUtil.java:139,218`). (4) APPROVAL patterns write: `AccessApprovalOperation.createApprovalNotification` (`AccessApprovalOperation.java:201-228`) creates records via `RecordUtil.createRecord` (PBAC bypass) as a side effect of evaluation. Mitigation design (server-built request from the definition, field allow-list, per-reference `AccessPoint` read check, forced `contextUser`, APPROVAL rule) is in `PolicyExecutionApiPlan.md` §3–§4; do not add a REST/MCP evaluate route without it.

### KI-111. `CryptoFactory.configureECBean` hard-codes curve `secp256k1` — OPEN (low; found 2026-12-21, source read)

`CryptoFactory.java:721`. secp256k1 is not offered by TLS 1.3, WebPKI, JOSE's ES256 (P-256) or the SPIFFE libraries, so any EC key set from this path is unusable for X.509 certs or JWT-SVIDs. Existing EC key sets (ECIES/ECDH use) must keep working; add a P-256 option rather than changing the default under persisted keys. See `SpiffeIdentityPlan.md` G1/S6.

### KI-112. Chat citations search all users' chat-history vectors with no per-record authorization — FIXED 2026-12-30 (authZ gap; found 2026-12-23, source read; within-organization half reproduced 2026-12-30 across two users of one org and fixed the same day, see Resolution)

`ChatUtil.getDataCitations` calls `VectorUtil.find(null, null, tags, [olio.llm.vectorChatHistory], msg, …)` with **no model and no owner/organization scope** in two places: for an attached `olio.charPerson` (`ChatUtil.java:1561`, top 3 at 0.6) and for tag-only context (`:1525`, top 20 at 0.6). The search is a raw similarity query over the shared vector table, and its hits are injected into the prompt without an `AccessPoint` read check, so a turn can surface another user's chat-history chunks that merely resemble the message. With an empty tag list (the attached-character case) nothing at all narrows it.

Mitigating, and why this is not simply closed as a leak (Stephen, 2026-12-23): a user can only attach a character they are authorized to read, and memory/gossip is *meant* to allow cross-chatter keyed by the character reference — a character's history across chats is a feature. The gap is that the query is not actually keyed by the character (model/reference are null), nor filtered to records the caller may read. Fix to consider: scope the find to vectors whose reference is that character (or chats whose config names it), and/or run each hit's source record through `AccessPoint`/`AuthorizationUtil.canRead` as the requesting user before it enters the prompt — i.e. an added authZ policy check on the citation path. Needs a two-user test (user B's chat about character X must not reach user A unless A may read it) before and after.

**Reproduced 2026-12-30 (chat workflow W0, golden wire capture `TestChatGoldenWire`).** A fixture session with a `contextRefs` entry for an `olio.charPerson` produced a wire request whose citation block carried `olio.llm.vectorChatHistory` chunks from **another test user's** chat sessions in the same organization. The chunks changed from run to run with whatever other users had vectorized, which is how it surfaced: the fixture was non-deterministic. Path: the attached-character branch of `ChatUtil.getDataCitations` (organization-bound since F1, but with no owner / reference / per-record read check). The fixture was changed to not attach a character context ref (`f06_contextCharacterHistoryRefWs`, documented in that test's javadoc), so the goldens do not depend on this gap; it is not fixed. Moves to W2/W5 with `memory.pairHistory` / RAG steps (read as the user).

**Resolution (2026-12-30, after W0).** Both chat-history searches in `ChatUtil.getDataCitations` now pass their hits through `ChatUtil.authorizeChatHistoryHits(user, hits, character, limit)` before anything reaches the prompt:
- **Character filter (attached-character branch only).** Each hit's `olio.llm.vectorChatHistory` row must name the attached character as its `systemCharacter` or `userCharacter`; history from conversations about other characters is dropped. This is the "keyed by the character reference" behaviour Stephen described: a character's history across chats is still shared, including across users, as long as the next check passes.
- **Per-record read check (both branches).** Each hit's source record (the hit's `vectorReference`, i.e. the session `olio.llm.openai.openaiRequest` the chunk was taken from) is read through `AccessPoint.find` **as the requesting user**; a hit whose source the user cannot read is dropped. Results are cached per source within one call.
- The searches over-fetch (`CHAT_HISTORY_OVERFETCH = 10` × the old limit: 30 for the character branch, 200 for tag-only) so the filtering does not starve the result, and they are then cut back to the old limits (3 / 20). The character check runs before the read check, so foreign-character hits cost no `AUDIT DENY` line.
- One INFO line per search: `Chat-history citations: kept N of M candidate(s)`.

Evidence: `TestChatHistoryCitationAuthz` (two users of one org; B's conversation with X, A's with X, A's with Y; A attaches X). Before the fix (`scratch/w0b/ki112-before.log:140`) it reported `A-own=true B=true A-other-character=true` and failed on "B's conversation (not readable by A) must not be cited". After: `kept 1 of 30 candidate(s)`, `A-own=true B=false A-other-character=false`, Tests run 1, Failures 0 (`scratch/w0b/seams.log:153-157`). **Not tested:** the tag-only branch has the same read filter but no test of its own.

### KI-115. `OlioContext.enroleReader` enrols an arbitrary user into the Olio user role with no authorization check — FIXED 2026-12-30 (chat workflow W0, deliverable C; found the same day in the deprecation sweep, source read, not exploited)

**Cause.** `OlioContext.enroleReader(user)` (`OlioContext.java:186-193`, `@Deprecated`) calls `enrole(user, effectiveUserRole())`, which writes the role membership **as the olio user** (`MemberUtil.member(olioUser, role, user, …)`, `:195-205`) without checking who asked. The supported replacement, `registerUser(actor, user, asAdmin)` (`:207+`), authorizes the actor (a member of the effective admin role, or the org admin), refuses foreign-organization targets, and writes an audit record.

**Exposure today.** One caller: Console7 `OlioAction.java:395` (`-olio` option: "Make sure user is an enrolled Olio reader"), which self-enrols the console's own user. No REST or MCP path reaches it (grep 2026-12-30), so this is latent rather than remotely exploitable. Any future caller handed a request-derived user would grant Olio world read access with no check.

**Resolution (2026-12-30, W0).** `OlioAction` (`-olio`) now calls `octx.registerUser(user, user, false)`; on an `OlioException` (actor is neither an Olio admin nor the org admin, foreign org, unusable context) or a false return it logs an ERROR and returns without running the Olio command. `OlioContext.enroleReader` is deleted; the protected `enrole(user, role)` stays because `initialize()` uses it for `isEnrolActingUser` (an authorized, config-driven path). Behaviour change: a console user who previously self-enrolled silently is now refused unless they already hold Olio admin or are the org admin. Verified by compile only (Console7 `mvn compile`); there is no Console7 test for the `-olio` path.

**Original fix plan (`ChatWorkflowDesign.md` §11, phase W0).** Switch `OlioAction:395` to `octx.registerUser(user, user, false)`, so a console user who is not an Olio admin or the org admin is refused instead of silently enrolled, and delete `enroleReader`. Stephen 2026-12-30: either record this known issue or add an Olio admin authZ check before the call; `registerUser` is that check.

## Security review (2026-12-25)

**KI-112 note (2026-12-25):** the citation searches it names are now bound to the requesting user's organization (F1: `VectorUtil` HYBRID_SQL carries `T1.organizationId = ?` / `T2.organizationId = ?`, and `ChatUtil.getDataCitations` passes `VectorUtil.getOrganizationId(user)`), so the **cross-organization** half of the gap is closed (`TestVectorOrgScope`). The **within-organization** half stands as written: the attached-character and tag-only chat-history searches still have no reference and no per-record read check.

### KI-113. `/Library/Connections` grants every org user Create/Read/Update — any `/System` user can edit the deployment switch records, any org user the shared library connection — OPEN (Stephen 2026-12-25: leave the permissions as is for now; found in the F3/F4 security review, source read)

**Cause.** `ChatLibraryUtil.getCreateConnectionLibrary` (`ChatLibraryUtil.java:72`) calls `LibraryUtil.getCreateSharedLibrary(user, LIBRARY_CONNECTIONS, true)`; `enableCRU=true` selects `readCreateUpdate` (`LibraryUtil.java:25-28`), and `configureLibraryPermissions` (`:49`) grants those three permissions on the group to the organization's **AccountUsers** role — which every user is enrolled in at creation. Permissions are configured **only on the create branch** (`getCreateSharedGroup` returns early when the group exists, before `:49`), so changing `true` to `false` would protect only organizations whose group is created afterwards: nothing repairs an existing over-granted group.

**Impact.** (1) **`/System`**: the seven deployment switch records (`llm`, `sd`, `face`, `tag`, `voice.tts`, `voice.stt`, `embedding`) and the six server records live in `/System` `/Library/Connections`, so any `/System` org user can `PATCH /rest/model` their `enabled`, `serverUrl` and `apiKey` — turning a service on or off for the whole deployment, repointing a server (e.g. the embedding server, which also invalidates stored vectors), or replacing a key. (2) **Every org**: any user can edit the shared library connection that `contentAnalysis` / `generalChat`, Magic8, ChapBook defaults and the default summary config use — its URL (redirect the org's prompts and documents to a host they control), its `apiKey`, and its `Enabled` flag (tier 2 of the LLM gate). `PUT /rest/system/check/service/{name}` correctly requires a `/System` administrator (`SystemCheckUtil.setServiceEnabled`), but that check is **bypassable** through the generic `PATCH /rest/model` on the same record, which only asks PBAC, and PBAC says yes.

**Recommended fix.** Users read-only on `/Library/Connections` (`getCreateSharedLibrary(user, LIBRARY_CONNECTIONS, false)`, with UPDATE kept for the org's administrator roles); a repair step for existing groups (an `AdminMaintenanceUtil` / `PbHealthUtil`-style check + repair that removes CREATE/UPDATE from AccountUsers on `/Library/Connections` in every org, `/System` first); tests: a plain user's `PATCH /rest/model` of a `/System` switch record and of the org's shared connection is denied and the value unchanged, an administrator's succeeds, and the repair converts an over-granted group. Check the Ux752 connection editor and `ChatLibraryUtil.setConnectionEnabled` callers for the plain-user flows this would close before changing it.

### KI-114. Document summary should be its own model (extends `data.note`, common reference to the source) instead of a name-keyed note with a description prefix — OPEN (Stephen 2026-12-25: refactor wanted; no migration of existing summaries needed)

**Today, and in the in-progress Document AI work,** a document's summary is a `data.note` beside the document, named `"<schema> <objectId> - Summary"`, and its staleness metadata is a machine-readable **description prefix**: `am7-summary v1 sha256=<hash of name + content> src=<schema>:<objectId> | <name>`. Lookup is by that materialized name and the prefix is parsed back out — a fuzzy, string-keyed mechanism.

**Intended.** A new summary model that **extends `data.note`** and carries every needed field explicitly (source content hash, source name, the chat/prompt config used, build time, etc.), and points at its source document through the **common reference model** (which carries the model type as well as the id), so the source is found by reference and no name-keyed lookup is needed. This is a refactor that hits **both server and Ux** (summary create / find / staleness check, chat citation summary injection, the Document AI front-load controls). **No migration** of existing name-keyed summaries is required (Stephen: ignore old ones). Until then, the description prefix is the interim mechanism.

**Addendum 2026-12-28 — the content-index status badges depend on this.** `ContentIndexUtil.getStatus` (Objects7, behind
`POST /rest/vector/status` and the Ux752 list/object badges) reports "has summary" by looking up the **current**
`ChatUtil.getSummaryName(ref)` note — `"<schema> <name> - Summary"` in the requesting user's `~/Notes/Summaries` (the
shipping code keys on the object's **name**, not its objectId). Consequences until this refactor lands: (1) renaming a
document makes the badge read "no summary" while the old note still exists, and the next summary run creates a second
note instead of replacing it; (2) the badge is **per user** — another user's summary of the same document is not shown;
(3) a `[summary-pending]` placeholder counts as no summary. Stephen 2026-12-28: leave the rename case, note it here.
Separately, `ChatUtil.getSummary` → `DocumentUtil.getRecord` → `PathUtil.makePath` **creates** `~/Notes/Summaries` as a
side effect of a read (architecture.md "Read paths must not create"); `ContentIndexUtil` uses `findPath` instead and
`TestContentIndexStatus.testStatusReadDoesNotCreateSummaryFolder` pins that. `getSummary` itself is unchanged.

### KI-116. KI-112 follow-ups: chat-history citation authorization has two untested paths and costs up to 30 raw lookups per turn — OPEN (low; found 2026-12-30 by the W0 follow-up verifier; Stephen 2026-12-30: record as KI and/or cache hints)

`ChatUtil.authorizeChatHistoryHits` (KI-112 fix) keeps a chat-history hit only if the hit names the attached character and the caller can `AccessPoint.find` the source conversation. Three gaps remain:

1. **The tag-only branch has no test of its own.** This is the `getDataCitations` path with no attached character, fetching 20 × `CHAT_HISTORY_OVERFETCH` and keeping 20. `TestChatHistoryCitationAuthz` covers only the attached-character branch.
2. **The "shared with them" claim in the javadoc is untested.** The per-source read is a groupless `find` by `id + organizationId`. On a `data.directory`-derived source without a `groupId`, that falls to field/role checks (`troubleshooting.md`: "AUDIT DENY … could not be authorized" can also mean a miss). So a reader holding only a shared grant on another user's conversation may be denied. That would be over-restrictive, not a leak. It needs a two-user test with an explicit grant.
3. **Cost.** Each candidate gets one raw `vectorChatHistory` read (the character check, `setCache(false)`), plus one `AccessPoint.find` per distinct source. With the character branch at 3 × 10 candidates, that is up to 30 raw reads per turn before the read checks. The read checks are cached per source within the call only.

**Cache hints (not implemented):**
- Memoize the per-source decision for the turn, or for the session keyed by `(userId, sourceId)`. It must be invalidated by any grant change; the `PbStaleUtil` epoch pattern in `architecture.md` applies.
- Fetch the history rows for all candidates in one `IN (…)` query instead of one row per candidate. The candidate row data is derived and only ever removes hits, so batching it changes nothing about the authorization.
- Lower `CHAT_HISTORY_OVERFETCH` once (1) and (2) are tested.

### KI-117. Golden fixture `f03_memoryRecallRest` selects a different memory set from run to run — FIXED 2026-12-30 (ordering; see Resolution). f03 itself was red again for an unrelated reason, KI-119 (fixed 2026-12-31; f03 re-baselined) (found 2026-12-30 during the template-driven character change; reproduced on unmodified G1 code)

`TestChatGoldenWire#f03_memoryRecallRest` failed in five consecutive runs on 2026-12-30, with the mismatch moving each time. Two runs were on G1 code with the character-template change stashed (`scratch/char-template/golden-f03-head-{1,2}.log`), so the template change is not the cause. The character text matched the golden byte for byte. What moved was the memory selection: the golden has 4 FACT memories and a separate recall-note message carrying the ledger memory. One run on G1 code returned 7 memories (ledger included, recall note absent), and another returned the recall note at a different message index (`golden-f03-1.log` line 13 vs `golden-f03-2.log` line 10). `[LLM-GATE] route=direct tier=remote` (`.42`; LiteLLM and the local Ollama container were down that week).

Suspected, not verified: the semantic recall sits on the 0.6 threshold, which the fixture's own comment already records for one filler. If the golden was captured against another embedding endpoint, scores close to the threshold would land differently. **Correction (2026-12-30, follow-up slice):** the Objects7 test JVM does not embed with `.42`'s Ollama `nomic-embed-text`. It uses `test.embedding.server=http://192.168.1.42:8123`, `test.embedding.type=local` (`src/test/resources/resource.properties:29-30`), the LOCAL embedder on `.42`. `am7test-embed-1` (`127.0.0.1:8123`) is the Docker stack's own embedder, used by Service7, not by the test JVM. `[LLM-GATE]` reports the chat tier only and says nothing about the embedder. **Stronger lead, from reading the code (2026-12-30, not yet shown live):** the selection is unordered before the 0.6 threshold ever applies. f03 stores nine memories for one character pair, and `memoryBudget=200` gives `maxPerLayer = max(3, 200/50) = 4` (`Chat.java:5497`). Layer 1 is `MemoryUtil.searchMemoriesByPersonPair(…, 4)` (`MemoryUtil.java:265-269`), and Layer 2 `searchMemoriesByPerson` (`:288-300`) does the same thing twice. Both query by `groupId + person` with `setRequestRange(0, limit)` and no sort. No default order applies either: `tool.memory` declares no `sortField`, none of its ancestors does, `RecordFactory` never copies a `sortField` down from parents, and the walk up `inherits` in `StatementUtil.getModelOrder` (`:1239-1247`) is commented out. So the SQL is a `LIMIT 4` with no `ORDER BY`, and which 4 of the 9 rows come back is Postgres heap order. That depends on the table's free-space state and changes between runs. It also explains why the ledger (importance 9) is sometimes in Layer 1 (7 memories, no recall note) and sometimes reached only through the semantic layer (the recall note). Fix candidates, which change which memories a chat recalls and so are Stephen's call: order both queries by `importance DESC, id DESC` (or `modifiedDate DESC`), or give `tool.memory` a model `sortField`. After either, f03 is deterministic and can be re-baselined once. The memory selection will move, which the "only character text may move" rule for this slice does not cover. The baseline note on `TestMemoryRecallNote.c_*` (a pair-memory query with no explicit order) may be the same root cause. **Not re-baselined**: a fixture that is non-deterministic would just bake in one draw. Next step: log the recall scores per memory for one run on each embedding tier, then either give the query an explicit order, move the fillers clear of the threshold, or pin the embedding tier for the golden run.

**Stephen 2026-12-30 (G3 hand-back):** fix KI-117 by ordering the recall queries `importance DESC, id DESC`. That needs a sort on two keys, which the query layer cannot express today, so the fix waits on **KI-118**. Rejected: a `tool.memory` model `sortField` (it changes every `tool.memory` list and is still one key) and uncommenting the `getModelOrder` inherits walk (commented out for a recursion bug at first load). Rejected as a stop-gap: sort by `id DESC` in SQL, over-fetch, re-rank by importance in Java.

**Resolution (2026-12-30, after KI-118).** `MemoryUtil.searchMemoriesByPersonPair` and both `searchMemoriesByPerson` queries call `sortByRecallOrder` (`importance DESC, id DESC`) before `setRequestRange`; the person layer re-sorts the merged, de-duplicated list with the same comparator (`RECALL_ORDER`) before trimming. No `tool.memory` model `sortField`. Evidence:
- New `TestMemoryRecallOrder.pairAndPersonLayersOrderByImportanceThenIdDesc` (9 pair memories, importance {3,9,5,9,3,7,5,9,3}, limit 4; 3 cross-pair memories): **red on the old code** `pair want=[609, 605, 603, 607] got=[602, 603, 604, 605]` (`scratch/query-sort/o7-memorder-red.log:79-83`); **green 3/3** (`o7-memorder-green-{1,2,3}.log`, `Tests run: 1, Failures: 0`).
- f03 is now deterministic: three runs gave byte-identical wire captures (`f03-run{1,2,3}.json`, `cmp` equal), where five G1 runs had all differed. The diff against the golden touches only the memory section.
- **Not re-baselined, deliberately.** With importance 9 the ledger memory now (correctly) wins a pair-layer slot, so the fixture no longer exercised the semantic recall note it exists for, and `TestMemoryRecallNote.c_` failed its premise (`ledger memory must NOT be in the system prompt`, `o7-recallnote-1.log:4461`). Both fixtures were changed to give the ledger importance **2** (< the fillers' 3), so it is reachable only by similarity again. That exposed **KI-119**: Layer 3 now finds nothing (`readable=0 notReadable=30`) because 73 other test users' copies of the same sentence fill the org-wide vector window. f03 and `c_` stay red until KI-119 is decided; baking a note-less wire into the golden would encode that defect. The f03 golden on disk is G3's.

### KI-118. Query sort is one caller-supplied string concatenated into SQL; it should be a list of validated `{field, order}` objects — FIXED 2026-12-30 (see Resolution; the security review also found and fixed a raw `io.query.alias` splice) (found 2026-12-30 while planning the KI-117 fix; source read, not exploited; Stephen: "it's likely a sql injection point and should be a list of field objects")

**What the code does.** `io.query.sortField` is a free string (`maxLength` 32) and `io.query.order` is a single `OrderEnumType`. `StatementUtil.getPaginationSuffix` (`AccountManagerObjects7/.../io/db/StatementUtil.java:1194-1227`) renders `" ORDER BY " + alias + "." + sort + " " + order`. The only guard is `allowedSortFields` (the literal `random()`) or `RecordFactory.getSchema(type).hasField(sort)`, an exact field-name match. Consequences:
- **Injection risk.** The value is client-settable: the `/rest/model/search` body; Ux752 `components/pagination.js`, `core/am7client.js`, `features/chapBook.js`, `games/wordGame.js`; and `ScimUserService:118` / `ScimGroupService:112`, which map a client `sortBy`. The exact-match check is the only thing between that string and the SQL text, so it is not exploitable as far as the source shows. But anyone who "adds comma support" by splitting or loosening the check opens it up. It also renders the field name rather than `util.getColumnName(...)`, and it does not reject virtual, ephemeral or referenced fields, which have no column.
- **No multi-key sort.** `importance,id` fails `hasField`, is logged as `Sort field is not defined on model`, and the query runs with **no ORDER BY** (no error is returned to the caller). `order` applies once, so mixed directions are impossible.
- **The magic string.** `random()` is a sort "field" (`OlioUtil.java:278`).
- **Other consumers to migrate:**
  - `QueryUtil.key` (`:83`, the cache key, string-based);
  - `FileSearch` (`:51`, an in-memory single-key comparator);
  - `DBSearch` (`:53`, which nulls it);
  - `QueryUtil` `:278-305`;
  - about 30 Java call sites setting `FIELD_SORT_FIELD` across Objects7 and Service7 (grep).
- **Model default.** `getDefaultOrderClause` / `getModelOrder` (`:1228-1267`) also concatenate, but the value comes from model JSON, which is trusted. Its `inherits` walk is commented out (the TODO recursion bug), so inherited sort defaults never apply.

**Fix direction (shape needs Stephen's approval, then a security review):**
- A new embedded model `io.sort` `{field, order}`, and `io.query.sort` as a list of it.
- `StatementUtil` renders an entry only when `field` is a real, column-backed field of the query type. It uses `util.getColumnName` with the alias and takes the direction only from the enum (`ASC`/`DESC` literals). Invalid entries are logged and dropped; raw text is never spliced in.
- `random()` becomes an explicit flag (e.g. `io.query.randomOrder`).
- `QueryUtil.key` includes the whole list, and `FileSearch` compares on multiple keys.
- Open decisions:
  1. Remove `sortField`/`order` outright (blue ocean) and migrate every caller and Ux752, or keep `sortField` as a one-entry shorthand converted at the `Query` boundary?
  2. `io.sort` as a model, or a pair-list field?
- **Tests:**
  - A multi-key ORDER BY returns rows in the exact expected order.
  - Hostile entries (`name; drop table x`, `id desc,(select 1)`, a non-column field, a virtual field) produce no ORDER BY fragment from the input and log a rejection. Assert on the generated SQL, not only on the results.
  - The cache key differs between sort lists.
  - A Service7 `POST /rest/model/search` with a hostile entry is not injected.
  - Ux752 pagination sorting still works.
- **Unblocks KI-117:** `MemoryUtil.searchMemoriesByPersonPair` / `searchMemoriesByPerson` sort by `importance DESC, id DESC` (the person query after merging and de-duplicating), then f03 is shown deterministic over 3 runs and re-baselined alone.

**Resolution (2026-12-30).** Stephen chose: drop `sortField`/`order` outright (blue ocean, every caller migrated incl. Ux752) and `io.sort` as a model. Shape as proposed: `io.query.sort` (list of `io.sort` {field, order}) + `io.query.randomOrder`; `StatementUtil.getSortRejection` / `getSortClause` render only identifier, exact, column-backed, non-foreign, non-encrypted, scalar fields through `DBUtil.getColumnName`, direction from the enum; LIMIT no longer needs `order`; the model default goes through the same validator (the `inherits` walk is untouched); `QueryUtil.sortKey` carries the whole list; `FileSearch.sortRecords` is multi-key with direction. Rule doc: `.claude/rules/model-api.md` "Query sort".

Corrections to the entry above, found while migrating: callers it missed include `ServiceUtil:46`, `ArticleUtil:269`, `AccessRequestService`, `WebAuthnService`, `RecordUtil`, `SystemCheckUtil`, `AdminMaintenanceUtil`, `PbServiceFacade`, `PbStyleResolver`, `GridSquareLocationInitializationRule` and Ux752 `overlays.js`, `LLMConnector.js`, `pageClient.js`, `reimage.js` plus two e2e specs; `chapBook.js` `sortField` is a client-side in-memory sort, not a query; `order` gated LIMIT (`StatementUtil:1171`), so a REST body without it got every row; `QueryUtil.key` would NPE on a null `order`; and **FileSearch's single-key "ascending" sort was in fact descending** (`FieldUtil.compareTo(c, f)` compares f against c; FileSearch now swaps the operands, FieldUtil is unchanged because `RuleUtil` depends on it).

Security review (security-reviewer agent, source read, 2026-12-30): no sort-entry text reaches SQL except a validated column name. It found, and this slice fixed red-first:
- **B1 (pre-existing, high): `io.query.alias` was spliced raw** into FROM, every `alias.column` and the ORDER BY. Measured through `ModelService.search` as a non-admin user before the fix: `FROM A7_data_data_0_1 dada1, (select pg_sleep(5)) zz WHERE …` (`scratch/query-sort/s7-searchsort-alias-red.log:591`). `StatementUtil.getAlias` now keeps only `^[A-Za-z][A-Za-z0-9_]{0,59}$` and otherwise logs `Rejected query alias` and generates one. Tests: `TestQuerySort.clientAliasIsNeverSplicedIntoSql`, `TestModelSearchSortRest.hostileAliasIsReplacedNotInjected`.
- F1 cache-key forgery (`name:asc|id` as one entry = the key of two entries) — entry text escaped; F2 log forging/flooding — control characters replaced, at most 10 per-entry lines + one total; F4 `setRandomOrder` did not release the memoized key (fixed; its test was green before the fix, so it does not demonstrate the defect); F5 null entries / missing values (NPE, non-transitive FileSearch comparator) — null-safe, missing sorts first.
- Not changed (Stephen's call): **F3** sort fields are not checked against field-level read roles; no scalar field has a read role today, so there is no oracle now, but a future one would become one. **F6** entry text and list length are unbounded on input (`maxLength` is not enforced by the deserializer); the cost is cache-key size and one SQL term per distinct sortable field.

Evidence: `TestQuerySort` 12/12 (`o7-querysort-secrev-green.log:271-278`; the four new review tests red first, `o7-querysort-secrev-red.log:453-654`), earlier 7/7 `o7-querysort-2.log:212-215` with SQL `ORDER BY dada1.description ASC, dada1.name DESC`; `TestModelSearchSortRest` 4/4 (`s7-searchsort-alias-green.log:593-600`; hostile sort run 12 ms, 4 rejections); Ux752 `querySort.test.js` in the full Vitest run (`vitest-1.log`, 2218 passed).

### KI-119. Semantic memory recall (Layer 3) cuts an org-wide vector window before the per-user read check, so it stops finding the caller's own memories once other users hold closer matches — FIXED 2026-12-31 (the vector window is ranked inside the caller's memory group; see Resolution) (found 2026-12-30 while re-baselining f03 for KI-117; measured on am7db)

**What the code does.** `MemoryUtil.searchMemories` (`AccountManagerObjects7/.../util/MemoryUtil.java:179`) asks `VectorUtil.find(orgId, null, tool.memory, …, window, threshold, false)` for the nearest `window = max(limit*5, 25)` chunks across the **whole organization**, then reads each hit through `AccessPoint` as the caller (`findReadableMemory`) and drops what the caller cannot read. Chat's Layer 3 calls it through `searchMemoriesByPersonAndQuery(user, text, sysId, semanticLimit=2, 0.6)` with `limit*3 = 6`, so the window is **30**. Ranking happens before authorization, so the caller's own memory is found only if it ranks in the org's top 30.

**Measured 2026-12-30 (am7db, Objects7 test DB).** 80 `tool.memory` rows carry the `TestMemoryRecallNote` / f03 ledger sentence, owned by **73** distinct users (every run of those tests creates a fresh user with the same text). Every Layer 3 search now logs `searchMemories: hits=30 memories=30 readable=0 notReadable=30` (`scratch/query-sort/o7-recallnote-2.log:1275`, `o7-f03b-run1.log:644`, and before the KI-117 fixture change `o7-f03-run2.log:646`). So `TestMemoryRecallNote.c_live_recallNoteOnWire_notInSystemPrompt` (`the recall note must be injected exactly once: [] expected:<1> but was:<0>`, `o7-recallnote-2.log:4460`) and `TestChatGoldenWire.f03_memoryRecallRest` (no recall-note message) are red for this reason. `d_` passed in the same run only because its search happened to rank its own copy inside the window (`readable=1`, `:620`).

**Product impact.** Not test-only: in any organization where more than ~30 other users' memories are closer to the message than the caller's own, Layer 3 silently returns nothing. Common phrasing ("where did we leave the…", names, places shared across users' stories) makes that plausible as an org grows. It fails closed (no cross-user leak, `e_searchMemories_returnsOnlyReadableMemories` still passes), so this is a recall-quality defect, not an authorization one.

**Fix options (each changes what recall can see; not done):**
1. Scope the vector SQL to what the caller can read: pass the caller's memory group (or `ownerId`) into `VectorUtil.find` so ranking happens within it. Simplest and fastest; drops memories the caller can read in *other* groups.
2. Widen and page: keep the org scope but fetch further windows until `limit` readable hits are found or a cap is reached. Keeps semantics; costs more lookups per turn (compare KI-116's 30-lookup cost).
3. Test hygiene alone (unique text per run, or cleaning up test users' memories) makes the tests green but leaves the product defect; not recommended on its own.

**Tests that will prove a fix:** `TestMemoryRecallNote.c_` / `d_` and f03 with the current 80-copy org (they are the repro), plus a new test that creates >30 other users' near-identical memories in a fresh org and asserts the caller's own is recalled.

**Resolution (2026-12-31, Stephen: "what's the point of looking org-wide if they can't read it?").** Option 1, with the scope Layers 1 and 2 already use. Evidence under `scratch/ki119-iso/`.
- **How memories are scoped:** `MemoryUtil.createMemory` writes every `tool.memory` into the caller's `~/Memories` group (`MEMORY_GROUP_PATH`), and the pair / person layers query by that `groupId`. `tool.vectorMemory` has no group column; its rows reference the memory through `vectorReference`.
- **Change:** `VectorUtil.findInReferenceGroup(orgId, modelName, groupId, vectorModels, query, limit, k)` adds `AND vectorReference IN (SELECT RS.id FROM <modelName table> RS WHERE RS.groupId = ? AND RS.organizationId = ?)` to **both** the semantic and the keyword CTE, bound as parameters; the table name comes from the trusted model name, and a model without `groupId` is refused. Every other `find` overload passes group 0, which leaves their SQL and binds unchanged. `MemoryUtil.searchMemories` resolves the caller's memory group **find-only** (`findPath`, no create — architecture.md "Read paths must not create"; a caller with no group gets an empty result) and calls it. The per-hit `findReadableMemory` AccessPoint read is kept. No admin, no RecordUtil, no ThreadLocal. Consequence, by design: memories the caller can read in *other* groups are not ranked (same as Layers 1/2).
- **Red → green:** new `TestMemoryRecallScope` (user B: 35 memories whose text is the query; user A: one paraphrase; Layer 3's exact call shape). G4: `searchMemories: hits=30 memories=30 readable=0 notReadable=30`, `expected:<1> but was:<0>` (`o7-scope-red.log:668,673`). Fixed: A `hits=1 readable=1`, B fills its 6 from its own (`o7-scope-green-1.log:134,144,146`). Deterministic against am7db pollution: earlier runs only add more B-like rows.
- `TestMemoryRecallNote` 5/5 (`o7-recallnote-1.log:320`; again in the LLM batch, `o7-llm-1.log:6118`). **Fixture importance:** the model default 5 was tried first; at 5 the ledger takes a pair-layer slot and `c_` fails `ledger memory must NOT be in the system prompt` (`o7-imp5.log:490`), so both fixtures stay at **2** with the reason in the test comments.
- **f03 re-baselined** after three byte-identical runs (`f03-run{1,2,3}.json`, `cmp` equal); the golden diff is 2 lines (`f03-golden.diff`): (1) the system-prompt memory list is now the four newest importance-3 fillers (KI-117 `importance DESC, id DESC`; the G0-era golden was heap order); (2) the recall note now carries the ledger **plus** "Senna grew up on a goat farm…": Layer 3 ranks only the caller's 9 memories and its `0.6` is the RRF constant, not a similarity cutoff, so the second `semanticLimit` slot goes to the nearest remaining Senna memory (it also shares the keyword "Senna"). Before KI-119 the crowded org-wide window acted as an accidental relevance cutoff. Full `TestChatGoldenWire` 13/13 after (`o7-nonllm-1.log:4367`).
- **Other callers, not changed (reported):** `ChatUtil` tags-only chat-history search (`ChatUtil.java:1812`) has the same window-then-authorize shape over an org-wide, tag-joined window (10× over-fetch). `MemoryUtil.findSemanticDuplicate` (`MemoryUtil.java:626`) searches `data.vectorModelStore` for vectors referencing the *user* record, which no memory vector does, so its vector branch never matches and it always falls back to Jaccard.

- **Follow-up 2026-12-31 (after Mark G5.2), behaviour change: Layer 3 has a cosine cutoff.** Scoping recall to the caller left Layer 3 always filling its slots (the RRF `k`/`0.6` is a rank constant, not a cutoff), so unrelated memories were recalled when nothing relevant existed. Stephen: "put in a default recommendation for now that can be changed via Ux".
  - `VectorUtil` hybrid SQL now returns `similarity` (1 − pgvector cosine distance, both CTEs; ephemeral field on `data.vectorModelStore`) for every caller, and `findInReferenceGroup(…, minSimilarity)` applies `similarity >= ?` inside both CTEs (bound; nothing reaches SQL text). Callers other than the memory path pass 0 and get the same ranking. Verifier follow-ups applied: the keyword CTE computes the distance only for rows that matched the tsquery (correlated subquery on id), not for every vector row in the org; the cutoff compares the distance (`<= 1 - minSimilarity`) so a NaN distance from a zero-norm vector is excluded rather than passing. The DISTINCT wrapper (VectorService `distinct=true`) runs with the new column (`o7-cut-distinct2.log:66`; it orders by vectorReference org-wide, not by score — pre-existing, not changed).
  - *(2026-12-31: moved off chatConfig; now the `memoryRecallMinSimilarity` param of the `memory.recall` workflow step, `ChatWorkflowDesign.md` §10.1 #22.)*
  - New `olio.llm.chatConfig.memoryRecallMinSimilarity` (double 0–1, default **0.45**), in the Ux chat config form (`formDef.js`, `modelDef.js`). `Chat.getRecallMinSimilarity`: **0 or unset = the recommended default**, because the boot DDL patch gives pre-existing rows the DOUBLE default 0 (151 of 151 rows on `am72db` read 0 after the deploy) and a REST create without the field stores 0; a tiny value (0.01) turns the cutoff off.
  - Why 0.45: measured with the stack embedder: relevant hits 0.602 (scope test paraphrase), 0.688 (f03 ledger), 0.793; unrelated 0.323, 0.316, then ≤ 0.21 (`scratch/ki119-iso/o7-simprobe.log:108`, `o7-simprobe2.log:122,189,400`). One embedder and a small sample: revisit with real chat data.
  - Tests: `TestMemoryRecallCutoff` (new API, so no red run; unrelated-only: no cutoff 2, cutoff 0 → `o7-sim-green-1.log:1495`; with the related memory exactly it, `:1500`; 0/unset/0.01 semantics, 2/2 `:1504`). Ux: `e2e/chatConfigRecallCutoff.spec.js` as `e2etest_shared` (form shows 0.45, saves 0.6, persisted 0.6, reload 0.6; `pw-recallcut-2.log:5-9`).
  - **f03 re-baselined again** (1-line diff): the recall note lost "Senna grew up on a goat farm…" (cosine 0.316) and keeps only the ledger. Three byte-identical runs (`f03sim-run{1,2,3}.json`, md5 `34c22dc7`), update `o7-f03sim-update.log`, full `TestChatGoldenWire` 13/13 (`o7-golden-full.log`).
- **Follow-up 2026-12-31: `findSemanticDuplicate`'s vector branch fixed (it never worked; not a regression).** Since Phase 14 (`b397b042`, 2026-02-16) it called `vu.find(org, user, "tool.vectorMemory", content, 1, 0.92, true)`, an overload that searches `data.vectorModelStore` for vectors referencing the **user** record (and uses 0.92 as the RRF constant), so it could never return a memory vector; dedup ran only on the word-set Jaccard fallback (≥ 0.85). Now: `findInReferenceGroup` over the caller's `~/Memories` with `minSimilarity = MemoryUtil.DEDUP_VECTOR_SIMILARITY`, 10 hits, the first one in the candidate list wins. **Threshold raised 0.92 → 0.94** (⚠ my judgment, one constant): measured real duplicates 0.988 (paraphrase), 0.985 and 0.956 (`TestPhase14Memory` re-extractions), while the same sentence with ONE key detail changed (blue → red flowerpot) scored 0.921 (`o7-nearmiss-1detail.log`, merged at 0.92) and with two 0.911. A merge keeps the stored content and drops the new one (`mergeMemory` only raises importance, appends sourceUri, takes the longer summary; unchanged), so a false positive loses a fact — that path was unreachable before this fix and is live now. `TestMemoryDedupVector` (paraphrase with Jaccard 0.769, plus the one-detail near-miss must NOT merge): red on G5.2 (`o7-dedup-red.log:61,65`, `dup=null`), green at 0.94 (`o7-dedup094.log:60-64,70`; `TestPhase14Memory` dedup cases still merge at 0.985 / 0.956, `:78,127`).
- **Objects7 regression batches used for this slice** (my grouping, recorded so it is not re-invented; Stephen 2026-12-31: OK). *Non-LLM:* TestQuerySort, TestMemoryRecallOrder, TestMemoryRecallScope, TestMemoryRecallCutoff, TestMemoryDedupVector, TestChatW0Seams, TestChatGoldenWire, TestVectorOrgScope, TestVectorStore, TestEmbeddingSwitch, TestMemoryUtil, TestMemorySharing, TestMcpMemory, TestDocumentSearch, TestChatHistoryCitationAuthz, TestServiceSwitchBackend, TestCreateCacheInvalidation. *LLM:* TestMemoryRecallNote, TestMemoryInjectionFullContent, TestMemoryPhase2, TestPhase14Memory, TestKeyframeMemory, TestMemoryDuel, TestChatCharacterRef, TestChat2, TestChatPhase11, TestChatPhase13, TestSummaryVectorReuse, TestSummarizeDocument, TestMapReduceSummary, TestContentIndexStatus, TestSystemCheckUtil, TestSummaryCancel, TestAdminMaintenanceUtil. Known red in them, all also red on the pre-change code: TestMcpMemory citation/formatted, TestDocumentSearch.TestDocumentSummarizer, TestVectorStore.TestPDF, TestChatPhase13.testAutoTitleConfigField, TestKeyframeMemory ×2, TestPhase14Memory.testChatConfigMemoryExtractionPromptField; TestChatHistoryCitationAuthz is KI-122; TestMcpMemory.TestMcpSummarization fails on the local container tier and passes pinned to .42 (`o7-mcpsum-42.log:1105`, 230.9 s). **Post-change run of both batches together** on the final code, pinned to .42 (`[LLM-GATE] route=direct tier=remote`, `o7-all-final.log:41`): 183 run, 7 failures + 1 error (`:10027`) = exactly the known set above (TestMcpMemory citation/formatted, TestChatPhase13.testAutoTitleConfigField, TestDocumentSearch.TestDocumentSummarizer, TestKeyframeMemory ×2, TestPhase14Memory.testChatConfigMemoryExtractionPromptField, TestVectorStore.TestPDF); TestSystemCheckUtil green with the container up; TestChatHistoryCitationAuthz happened to pass (KI-122 is intermittent).

### KI-120. KI-118 made `recordCount` a real cap for raw `/rest/model/search` bodies with no `order`; four ISO 42001 views fetched a capped page and then filtered client-side — FIXED 2026-12-31 (server-side filter + sort, real paging; see Resolution) (introduced by the KI-118 change, 2026-12-30; found by the verifier agent from source)

Before KI-118, `StatementUtil.isInstructionReadyForPagination` required `order`, so a REST body without it got **no LIMIT** whatever its `recordCount` said. Java-built queries always set `order` (the old `Query(String)` constructor), and Ux752 `am7client` defaulted `order:'ascending'`, so those always had a LIMIT and are unchanged. Stephen approved "LIMIT without order" in the KI-118 design, but these callers built raw bodies without `order` and were silently relying on getting every row:
- `src/AccountManagerUx752/src/features/iso42001/iso42001Client.js:91-109` `list(type, fields, start, count, filters)` sends `startRecord`/`recordCount` and no sort.
- `campaignsView.js:80-84` lists 100 `iso42001.testRun` and filters by campaign in the client: past 100 runs visible to the user, a campaign's runs go missing from its view.
- `dashboard.js:48-57` lists 5 `iso42001.report` ("recent", but nothing sorts them) and 5 `iso42001.certificationRequest`, then keeps `approvalStatus === 'REQUEST'` in the client: pending requests beyond the first 5 rows are dropped.
- `testRunner.js:21` (50 runs) and the ISO `searchUsers` (10) are capped too.

**Fix direction (Stephen's call; touches the ISO feature views):** move the filter to the server (a `testConfig` condition takes the record, not its id — see `model-api.md` "Typed query field values"; an `approvalStatus` equals condition), add an explicit `sort` (`id` DESC for "recent"), and page or raise the count where the view really needs all rows. Alternative: restore "no LIMIT when no sort" for REST bodies only, which reintroduces unbounded reads. Not changed in this slice. A Playwright check of these views beyond the thresholds would need >100 runs in one group.

Also noted by the KI-118 reviews, low, not changed: a stale client's `sortField` text is logged raw by the generic `RecordDeserializer` "Invalid field" path (`TestModelSearchSortRest` log), which the F2 sanitizing does not cover — it is the same for every unknown field of every model.

**Resolution (2026-12-31, Stephen: "fix the ISO 42001 views … do not restore 'no LIMIT without sort'").** Evidence under `scratch/ki119-iso/`.
- `iso42001Client.list(type, fields, start, count, filters, sort)` builds its body with `am7client.newQuery` (`q.sort` / `q.addSort`), default sort `id DESC`; new `count` (`POST /model/search/count`, same conditions), `page` (rows + total) and `listAll` (walks every page, for the run-launch campaign picker). `listQuery` / `countQuery` are exported for tests. `iso42001Common.js` gains `newPager` / `loadPage` / `pagerBar` ("a–b of N", Prev / Next, `[data-pager]`), the count → range pattern of `components/pagination.js` without its URL-bound list routing.
- `campaignsView`: campaigns 50 per page; a campaign's runs filtered on the server by `groupId` **and** `testConfig`, 25 per page. `testRunner`: runs 50 per page; the launch picker loads every campaign. `dashboard`: recent reports `id DESC` (5 is the panel size); pending requests `approvalStatus = REQUEST` on the server, newest 5 plus "Newest 5 of N pending." and a View All link. `searchUsers`: name-sorted, paged, "More…" in the certifier picker.
- **Two measured REST facts the views depend on** (`probe3.log`, as `e2etest_iso42001`): a foreign `model` condition (`testRun.testConfig`) matches over REST only with the **bare numeric id** (`1` → 1 row; `{id}`, `{schema,id}`, `{schema,objectId}` → 0), the opposite of the Java-side rule in `model-api.md`; and the `approvalStatus` enum condition matches `"REQUEST"` and not the lowercase wire form `"request"`.
- **Red on G4, live** (`e2e/iso42001-paging.spec.js`, 251 records seeded as the ISO user, all deleted after each run): every view dropped rows — campaign detail lost all 30 of campaign A's runs (`pw-iso-paging-red3.log:14`), the list lost the 101st campaign (`:65`), the run list lost the newest run (`:116`), the dashboard showed no pending requests (`:167`). The cut was **not** by id: with no ORDER BY Postgres returned name order (a first seed named `-a##` was not dropped, `pw-iso-paging-red.log:24`), so the seed is both newer and later by name. **Green:** 4/4 (`pw-iso-paging-green-4.log:14`), pager totals checked against the count endpoint. Vitest `iso42001Paging.test.js` (query shapes, pager); it could not run on G4 (the API it tests did not exist).
- Verifier follow-up (2026-12-31): `loadPage` now carries a per-pager request sequence, so a slower earlier page can no longer land under a later page's "a–b of N" label (a quick double Next on the campaign-runs pager, which stays clickable while loading). Red without the guard: `scratch/ki119-iso/vitest-seq-red.log:20` (`expected [ { id: 'p25' } ] to deeply equal [ { id: 'p50' } ]`); green `vitest-seq-green.log:6` (11/11); full suite `vitest-4.log:5-6` (155 files, 2230/2230). Not fixed: switching quickly between campaigns in `loadOne` can still let A's config/runs overwrite B's (existed before KI-120).
- Not changed, open: `certificationView` (request queue) and `reportViewer` (report list) still fetch the first 50 (now `id DESC`, so newest) with no pager — not in the KI-120 list. The certifier picker's wildcard search is refused for a non-admin (`"Query not authorized"` for `name LIKE "e2etest_iso%"` as `e2etest_iso42001`, `probe4.log:1`), so the picker finds nobody for the ISO test user whatever the page size; the paging was checked at unit level only. The raw `sortField` log line (above) was not touched (`RecordDeserializer` is Stephen's call).

### KI-121. `e2e/chatLabelBleed.spec.js` cannot exercise label bleed on the Docker stack, and before 2026-12-30 it could pass on nothing — OPEN (spec design; found 2026-12-30 during the Chat Workflow re-verification; not a product defect as far as measured)

Three things, in the order they surfaced (`scratch/query-sort/pw-chat-live-1.log`, `pw-chat-live-2.log`, `pw-labelbleed-3.log`):
1. The spec predates Stephen's 2026-12-23 chat UX update (`e9fe95fe`): it clicked `button[title="Sessions"]` (the sidebar is now open by default; the toggle reads "Hide sessions") and typed into `input[name="chatmessage"]` (now a `textarea`). Both selectors were fixed on 2026-12-30.
2. Its label reads (`.text-xs.opacity-60.mb-1`) were the only evidence, and its assertion (`labelsA_after` contains no session-B name) **passes on an empty list**. A non-empty guard was added on 2026-12-30.
3. With the guard, it fails honestly: the turn is sent through the WebSocket stream, which does not work through the Docker nginx proxy (no session cookie on the upgrade, `troubleshooting.md` item 2), so no turn reaches the server (no chat call in the server log for either session) and nothing is persisted. The "Doug" label seen on the first visit is the **streaming placeholder bubble** (`chat.js:1067-1075`), and the revisit correctly shows an empty conversation. The header did show session A's own pair ("Bob & Doug"), so there is no sign of the bleed the spec guards against.

**Fix direction:** send the turns through `POST /rest/chat/text` (as `chatCharacters.spec.js` does) or seed history server-side, then reload the sessions in the UI and assert on rendered *message* bubbles, not the streaming placeholder. LIVE only (`E2E_LLM_LIVE=1`, `--workers=1`).

### KI-122. Chat-history citations for an attached character cut an org-wide 30-hit window before the per-hit read check, so the caller's own conversation drops out as the org accumulates history — OPEN (found 2026-12-31; same shape as KI-119)

**What the code does.** `ChatUtil.getDataCitations` → per attached character (`ChatUtil.java:1848`): `vu.find(callerOrgId, null, null, tags, {olio.llm.vectorChatHistory}, msg, 3 * CHAT_HISTORY_OVERFETCH, 0.6, false)` ranks an **org-wide** window of 30 chat-history vectors, then `authorizeChatHistoryHits` keeps up to 3 that the caller can read and that are about that character. The tags-only branch (`:1812`, 20 × overfetch) has the same shape (reported under KI-119).

**Symptom.** `TestChatHistoryCitationAuthz.attachedCharacterHistoryIsOwnReadableAndAboutThatCharacter` is now intermittently red: `Chat-history citations: kept 0 of 30 candidate(s)`. Every run stores rows with identical text, so ties at the window edge decide it, and it gets worse with every run. Same result on the G5.2 code (pass, pass, fail, fail: `scratch/ki119-iso/o7-citation-g52.log:148`, `o7-citation-g52-{2,3,4}.log`) and on the 2026-12-31 code (`o7-citation-new-{1,2}.log`), so it is data growth, not the similarity change.

**Fix direction — Stephen, 2026-12-31 ("don't try to fix now… just leave for now"):** this is a query problem the existing dynamic PBAC already solves; the over-fetch-then-filter in `authorizeChatHistoryHits` (and the same shape in KI-119's per-hit read) is a kludge. Two acceptable designs, his words paraphrased:
1. **Authorize the query, not the hits.** Compose the query plan and let PBAC check access by group or objectId *before* the query runs (the normal `AccessPoint` query-authorization path), so the vector search only ever ranks rows the caller may read.
2. **Implied / inherited read.** A citation is readable if the chat it came from is readable; if it is not, that is a warning or a missing-authZ finding, not a silent per-hit drop.

Whoever picks this up should start from those, not from adding another group subquery like KI-119's `findInReferenceGroup` (which works, but is the same per-feature special case). Do not start without Stephen's go.

### KI-123. Chat memory / interaction sharing: where (if anywhere) authZ must narrow what a persona's conversation memory exposes — OPEN (design clarification; Stephen, 2027-01-01)

**Intent (Stephen, 2027-01-01):** conversation memories for a persona are meant to be *selectively shareable* — a user may want another user's chat with the same persona to see them. The existing PBAC/entitlement system already supports that with minimal or no change, so chat-memory readers must **not** hard-code per-user isolation. Leave them open; narrow only where this KI later decides authZ is required, and do it through PBAC (query authorization / group entitlements — see KI-122's two designs), never through an owner filter or over-fetch-then-filter.

**What G9 (W2) did that contradicts this — left in place for now (Stephen, 2027-01-01: "don't revert, just leave it alone for now"):** `GameUtil.getInteractionHistoryContext(user, actor, target)` → `pairQuery` (`GameUtil.java:1848`) adds `organizationId` + `ownerId = user` conditions and reads via `AccessPoint.list(user, q)` — added by the W2 verifier pass (ChatWorkflowDesign §10.1 #52 a) as a "cross-user leak" fix. `TestChatW2Units.pairHistoryReadsOnlyTheUsersOwnInteractions` pins it. Resolve it as part of this KI (keep `HISTORY_FIELDS` either way — it fixed the "unknown: unknown" rendering and golden f13 depends on it).

**Readers to classify when this is picked up** (shared-persona case: two users, one library/world character pair):
1. `memory.pairHistory` → `GameUtil.getInteractionHistoryContext` — olio.interaction by actor/interactor pair.
2. Memory recall (`MemoryUtil` person-pair / group queries, `:278-416`) — scoped to the memory **group**; several reads use `getSearch().findRecords` (no AccessPoint), one `AccessPoint.list`.
3. `memory.timeline` / `ChatTimelineUtil` — reads the conversation's olio.event → interactions, each via `AccessPoint.find` as the user.
4. `memory.relationship` — derived from the pair's episodes (same source as 1).
5. `memory.gossip` — cross-character memory by design.
6. Chat-history citations (KI-122) — org-wide vector window + per-hit read check.

For each: is the data per-conversation, per-persona (shareable), or per-user; and which PBAC mechanism (group entitlement on the memory/interaction group, implied read from the chatRequest) governs it. Do not implement without Stephen's go.
