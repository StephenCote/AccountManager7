# Troubleshooting & layer isolation

The default failure mode on this project is a UX symptom being blamed on the backend when the
client query is actually wrong. Isolate the layer before changing backend code.

## The gate
Before concluding "the backend is broken," reproduce the exact failing call against the live REST
API on :8443 with `ensureSharedTestUser()` (curl or a small script), bypassing the UI.
- Raw API returns correct data → it's a **client/query bug**. Fix in the UX / query layer.
- Raw API is genuinely wrong → it's a **backend/query-plan issue**. Escalate to backend-specialist.

## Backend PBAC/policy tracing — use it, don't skip it

Several backend utilities have a built-in verbose trace mode, purpose-built for exactly this kind of
investigation (authorization/PBAC decisions especially) — `IOSystem.getActiveContext().getPolicyUtil()
.setTrace(true)` turns it on across `PolicyEvaluator`, `AuthorizationUtil`, and `PolicyUtil` itself
(all three are toggled together by one call, `PolicyUtil.java:165-168`); `AccessPoint` checks
`getPolicyUtil().isTrace()` at its own key decision points (`AccessPoint.java:206,213,497,657`) to emit
detailed policy/authorization reasoning. It is genuinely verbose — **bracket it tightly**: enable
immediately before the one specific call under investigation, disable immediately after
(`setTrace(false)`), and don't leave it on across a whole test run or session. Prefer this over
guessing from a bare `PBAC denied`/`Group could not be found` log line when the actual authorization
reasoning (which role/policy/participation check failed, and why) matters — it's the direct, intended
tool for that, not a workaround.

## Server-side gotchas to check first
- `/rest/model/search` request bodies must use `"schema":"io.query"` (the real registered model,
  `ModelNames.MODEL_QUERY`) — **not** the bare `"schema":"query"` (older doc examples showed that
  form; they have been corrected). The bare form fails `RecordFactory`/`ResourceUtil`
  resource lookup (`ModelNotFoundException: Model query was not found`) and `ModelService.search`
  silently 404s (`imp == null` branch, `ModelService.java:290-293`) — no stack trace beyond an ERROR-level
  `RecordDeserializer`/`RecordFactory` log line, easy to mistake for a routing/auth failure. Confirmed
  live 2026-07-22 while trying to reproduce KI-28/KI-29 — cost real time chasing a phantom "auth/session"
  theory before checking the app log and finding the actual deserialization error there.
- **`olio.world` records in the Books universe are owned by the olio principal, not the request user.**
  They are created by `OlioContext` initialization, which runs as the olio system user. So
  `AccessPoint.find` with the HTTP principal returns **null** for them — which looks like "the record
  doesn't exist" rather than a permission problem. `WorldUtil.deleteWorld`, and any lookup of these
  worlds or their `olio.pb.book` records, must resolve the principal first via
  `Factory.findUser(OlioContext.OLIO_USER_NAME, orgId)` and use that. Don't filter `olio.pb.book` by
  `ownerId` when the book may be olio-principal-owned.

## Client-side gotchas to check first
- `groupId` = directory numeric `.id`, not `.objectId` UUID.
- Id-typed query fields are numbers, not strings (`{value:2}` not `{value:"2"}`).
- `/rest/model/search` is cached — set `cache:false` for fresh reads.
- `am7client.member()` sField = field name, not participant model.
- PATCH needs `schema` + identity + changed fields; by-id ops use `/rest/model/{type}/{objectId}`.
- Foreign fields aren't auto-populated — project them (`planMost`/`/full`).
- `data.directory`-derived list queries need an explicit `organizationId` condition (else PBAC denies).
- Enums: lowercase on the wire, UPPERCASE in Java — compare case-insensitively.
- Lists may carry `schema` only on the first element.
- **`pagination.new()` alone does not show a just-created record** on return from a `/new/` or `/pnew/`
  route — the server keys its `/rest/model/search` cache to the original query, and a client-side reset
  doesn't invalidate it, so the re-fetch returns the same stale (often empty) page. The complete pattern,
  in `pagination.js` + `list.js` as of 2026-08-29: (1) set `pagination.pages().noCache = true` on every
  list `oninit`/remount as a one-shot flag; (2) when it's set, `getSearchQuery()` calls
  `am7client.clearCache(type, true)` **and** sends `cache:false` in the request body; (3) *removed
  2027-01-01 (UAT 7, Stephen): the id-DESC sort on return from `/new/` leaked into whichever list opened
  next, of any type — lists always open at their type's default sort (model `sortField`, else name ASC,
  else id ASC, `pagination.defaultSort`), so a new record shows where it sorts, not necessarily page 1*;
  (4) clear `noCache` after the first successful load.
  *2026-11-27 — what the server half actually was:* `DBWriter.write` never invalidated
  `CacheDBSearch` on a **create** (only on update), so a **non-empty** page cached before the create
  kept omitting the new record for up to 360 s. Fixed (`clearCacheByModel` after every CREATE commit,
  `TestCreateCacheInvalidation`, see `model-api.md` "Creates now invalidate…"); re-measured on
  `am7test` after the deploy: the same `/rest/model/search` body with cache left on returned the new
  `data.note` on the re-fetch (`scratch/create-cache-inval/listcache.mjs`). Two limits on that
  explanation: `CacheDBSearch` **never caches an empty result**, so a stale *empty* page cannot come
  from it — that part comes from the client's own `am7client` response cache, which step (2) still
  has to clear; and the fix is per-JVM, so a create from Console7 or another Service7 is still bounded
  only by the TTL. Keep steps (1), (2) and (4); the pre-fix REST behaviour itself was not re-run
  (the Java test demonstrated it).

## `AUDIT DENY ... could not be authorized` can mean "no such record", not "forbidden"

Measured 2026-09-13 on `am7test`. The **same query shape** against `olio.llm.chatConfig` — same
full field projection, `organizationId + ownerId + name`, no `groupId` — produced:

```
AUDIT PERMIT ... (organizationId = 2 && ownerId = 31 && name = "e2e-chapbook-llm")   <- record exists
AUDIT DENY   ... (organizationId = 2 && ownerId = 31 && name = "generalChat")        <- no such record
ERROR  AccessPoint - One or more query fields were not or could not be authorized: ...
```

On a `data.directory`-derived model queried **without** a `groupId`, PBAC loses the group-only
shortcut and falls to field/role checks, which need a concrete record to evaluate against. With no
matching row there is nothing to authorize, so a plain **miss** surfaces as `AUDIT DENY` +
`[unknown resource]` + an ERROR-level "could not be authorized" line.

**This is the opposite of the rule of thumb in `.claude/rules/model-api.md`**, which (correctly)
says a real authorization failure logs that ERROR while a zero-row result logs `AUDIT INVALID ...
No results` at WARN. Both are true — which branch you get depends on whether a row matched, not
only on whether you were entitled. So:

- Do **not** conclude "this user lacks a permission" from a DENY alone. Check whether the record
  exists first (`select ... from a7_... where name = '...'`), and compare against the same lookup
  for a name that does exist.
- `ChatUtil.resolveConfig`'s chain is unaffected: step 2 (`getConfig`, no groupId) denies-as-miss
  and correctly falls through to step 3 (`getLibraryConfig`, which passes a groupId). The noise is
  misleading, not harmful.
- I misread exactly this during the async-jobs work and reported it as a product defect affecting
  every LLM feature. It is not. Confirm the record's existence before escalating.
- **A third case, now fixed (2026-11-27): the record exists, the user owns it, and it was still DENY.**
  The groupless shape is authorized by a name-only inspection sub-query (`name = X`, no owner/org/user,
  so one cache key for everybody) that goes through the 360 s `CacheDBSearch`. Creates did not
  invalidate it, so once anyone had looked up X while some other X existed, a newly created X was
  invisible to the authorizer and its own owner got `AUDIT DENY … could not be authorized` (seen as
  `GET /rest/chat/library/chat/contentAnalysis` → 404 right after creating `~/Chat/contentAnalysis`).
  `DBWriter.write` now clears the model's cache after every create. If you see this shape again
  **for a record created by another JVM** (Console7), the TTL is still the only bound. The repro is
  `scratch/chatcfg-resolve/repro.mjs --warm`; the test is `TestCreateCacheInvalidation`.

## Long-running operations: a 504 with no server-side error is the proxy, not the app

If a long PictureBook/ChapBook operation fails with a bare status and **nothing** in the server log,
suspect the reverse proxy before the application. nginx's `proxy_read_timeout` synthesizes its own
response and closes the client connection while Tomcat carries on working, so from the server's point
of view nothing failed and nothing is logged. Measured 2026-09-13: a 17-chunk scene extraction got a
504 at exactly 900s while the server reached chunk 11/17 four minutes later.

`proxy_read_timeout` is now 3600s (`src/docker/nginx.conf`), but that only moves the wall. The real
fix is the async job layer: pass `?async=true` to `extract-scenes-only`, `chap-book/create` or
`chap-book/render`, get a `202 {jobId}`, and poll `GET /rest/job/{jobId}`. The result is retained for
30 minutes after completion, so a dropped connection no longer destroys the work, and extraction also
checkpoints partial scenes to the DB so a container restart resumes rather than starting over. See
`aiDocs/PictureBookAsyncJobDesign.md`.

## Testing-environment gotchas (Docker, Playwright, Vitest)

**Read this section before writing or running any Playwright test against the Docker stack.** Four
things must all be true or the tests fail in ways that look like application bugs:

1. **`localhost` resolves to IPv6 `::1`; Docker only maps IPv4.** The browser tries `::1`, TLS resets,
   and `page.goto` times out after 30s with a blank white screenshot. Either use `127.0.0.1` explicitly
   (`PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443`), or map it in chromium args — preferred when the test
   URL must say "localhost":
   ```js
   use: { launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] } }
   ```
   This re-bit on 2026-08-29 because the agent running the tests didn't read this first.
2. **Stub the WebSocket.** Docker's nginx proxy doesn't forward the session cookie on the WS upgrade, so
   Tomcat closes it immediately; 1000ms later `pageClient.js` `reconnect()` calls `forceLogin()` and
   redirects to `#!/sig`. Call `page.addInitScript()` **before** `page.goto()` to stub
   `window.WebSocket` with a class that fires `onopen` and never fires `onclose` — canonical pattern in
   `loginAsSharedUser()` in `e2e/chapBook.spec.js`.
3. **`dist` must be current.** The image bakes a `vite build` snapshot at image-build time, so frontend
   changes made afterward are not being served. Update without a full rebuild:
   ```bash
   cd src/AccountManagerUx752 && npx vite build
   docker cp ./dist/. am7test-am7-1:/opt/ux752/dist/
   ```
**A different `-p` project name does NOT isolate the database.** `am7-test-pg` is declared `external: true`
with a pinned `name: am7test_am7-test-pg`, on purpose (a missing DB volume must be a hard error), and external
volumes are not project-prefixed. So `docker compose -p anything -f docker-compose.test.yml up` boots against
the real `am7test` DB — with whatever `AM7_DATA_DIR` keystores you gave it. Hit 2026-11-28: a "throwaway"
first-run test with an empty scratch data dir did exactly that; the app could not find the existing orgs'
vault files and rewrote the `/System` `crypto.vault` row (`public`/`salt` repointed at key sets whose inserts
then failed as duplicates) before it was stopped. It was restored byte-for-byte from the dead tuple
(`pageinspect` on a copy of the volume). For a genuinely fresh stack use an override that **replaces** the
mount — `volumes: !override` on `am7-pg` with a new non-external volume — plus a scratch `AM7_DATA_DIR`, a
different `container_name` (the base file pins `am7-pg`) and a different image tag; then run
`docker compose … config` and confirm no `am7test` name appears **before** `up`. Never point a second app at
`am7test_am7-test-pg` with different keystores.

4. **`docker-compose.yml` is in `src/`, not the git root**, and the bash cwd resets between tool calls —
   put the `cd` in the same line: `cd "C:\Projects\GitHub\AccountManager7\src" && docker-compose up -d`.

**CORS: same-origin POSTs 403 while GETs work.** Chrome 103+ sends an `Origin` header on same-origin
POSTs, and Tomcat's `CorsFilter` 403s any origin missing from `cors.allowed.origins`. Because Playwright
on Windows must use `https://127.0.0.1:9443` (see 1 above), every `POST /rest/model/search` and
`/search/count` 403s while GETs succeed — which silently empties every list view's row content and looks
like a data bug. `CORS_ALLOWED_ORIGINS` in `docker-compose.test.yml` now includes
`https://127.0.0.1:9443,http://127.0.0.1:9443`. When adding an origin, re-run
`docker-compose -f docker-compose.test.yml up -d` — **`restart` does not re-read the compose file.**

**Docker CAN reach the LAN GPUs — the old note here saying otherwise was wrong.** Re-measured
2026-09-13 from inside `am7test-am7-1`: Ollama `http://192.168.1.42:11434/api/tags` → **200**, SwarmUI
`http://192.168.1.39:7801/` → **302**. Long chunked extractions and ChapBook creation have since been
run end-to-end against the real LLM through Docker Tomcat, so LLM- and SD-touching integration tests
can and do use the Docker stack.

> The superseded claim ("Docker Desktop bridges to `172.20.x.x` and cannot route to arbitrary LAN
> addresses; 100% packet loss to `192.168.1.39`/`192.168.1.42`; use the Eclipse Tomcat instead") is
> recorded here only so nobody re-derives it from an old transcript. If you do hit packet loss,
> that is a host networking problem to diagnose, **not** a standing property of the setup — check
> from inside the container first (`docker exec am7test-am7-1 curl -s -o /dev/null -w '%{http_code}'
> http://192.168.1.42:11434/api/tags`) before concluding anything.

The host's Eclipse-managed Tomcat is still a valid target and is what Stephen means by "Tomcat is
running on localhost". Rebuild for it with
`mvn -o -pl AccountManagerObjects7 install -DskipTests && mvn -o -pl AccountManagerService7 compile`
and ask him to bounce it. For the Docker stack, `docker cp` the jar/classes in and `docker restart`
(see `aiDocs/PictureBookAsyncJobDesign.md` for the exact redeploy sequence).

**Vitest: all tests pass but the gate is red.** Ux752 Vitest runs in `environment: 'node'`, which has no
`requestAnimationFrame`. Mithril's `mount-redraw.js` captures `schedule = (typeof
requestAnimationFrame !== "undefined" ? requestAnimationFrame : null)` **at import time**, so it's
`null` in node. Any test that triggers `m.request(...)` makes Mithril auto-redraw on completion and
throw `TypeError: schedule is not a function` as an *unhandled rejection*, surfacing under whatever test
happens to run next. Every test still reports passing while `verify.sh --quick` reports
`Errors 1 error` → `VERIFY_FAILED`. Fix is a `setupFiles` shim (`src/test/setup.js`) defining
`globalThis.requestAnimationFrame`/`cancelAnimationFrame` before any test imports Mithril — **do not
`import mithril` in the setup file**, since the ESM import hoists above the assignment and Mithril
captures the still-undefined RAF. Overriding `m.redraw` does not help; the `request` module holds its own
redraw closure. Separately, `core/pageClient.js` ↔ `components/dialogCore.js` are a circular import; a
test importing `dialogCore` first leaves `Dialog` undefined when `pageClient`'s object literal evaluates
`open: Dialog.open` at module init. Defer to call time with `open: (...a) => Dialog.open(...a)`.
Production is unaffected (a real browser has RAF, and `main.js` loads `pageClient` first). ⇒ When the
gate is red but every test passes, suspect an async Mithril redraw without RAF or a module-init circular
import — not a real test failure.

**Vitest: every suite fails with `reading 'config'` and "no tests".** Measured 2026-11-19 (vitest 4.1.10, node 24):
running `npx vitest run` in `src/AccountManagerUx752` from Git Bash (cwd `/c/...`, a lowercase `c:` drive) makes every
suite fail at its first `describe` with `TypeError: Cannot read properties of undefined (reading 'config')`. Vitest loads
its runner twice under two drive-letter casings. Nothing is actually broken. Run vitest from PowerShell with an uppercase
path: `Set-Location 'C:\Projects\GitHub\AccountManager7\src\AccountManagerUx752'; npx.cmd vitest run` (`npx.ps1` is
blocked by the execution policy). Brief any subagent that runs vitest with this.

**Playwright `page.goto` of a hash route adds two history entries** in this app (measured 2026-11-19, the library route
too). A spec that tests browser Back must reach the route in-app (click through), or Back lands on a duplicate of the
current route.

**Fresh test users always have `AccountUsers`.** Org initialization auto-enrols every new `system.user`
into the `AccountUsers` role at creation. A role-gate test that needs a user *without* it therefore
cannot be built by creating a fresh user — it needs an admin-level removal after creation. Found
2026-08-29 testing the PictureBook role check: the warning-banner code was correct, the condition just
wasn't reachable by fresh-user creation.

## Routing map (which specialist owns what)
- Data missing/wrong from the UI, "backend seems broken" → **query-specialist** (runs the gate above).
- Schema/model design, persistence, PBAC internals, genuine query-plan bugs → **backend-specialist**.
- Module layering / design-philosophy questions → **architect**.
- Authorization, `@RolesAllowed`, secrets, bias-directive integrity → **security-reviewer**.
- Mithril UI rendering/behavior → **ux-specialist**.
- Writing/running real tests → **test-author**; final pass/verdict → **verifier**.
