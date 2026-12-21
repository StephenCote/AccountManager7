# Policy execution API — restore `define` / `evaluate` (plan)

**Status:** plan, not started (2026-12-21). Nothing here has been built or tested.
**Owner decisions needed:** §6 (D1–D4). **Related known issues:** KI-108 (missing `loadPolicyTemplate`), KI-109 (shared evaluator state race), KI-110 (evaluator trusts the request).

## 1. Goal

Bring back the AM5/AM6 "policy decision point" surface: a caller fetches a policy's **definition** (the
parameters it needs), fills them in, submits a **policy request**, and gets a **policy response**
(PERMIT / DENY / PENDING / …, score, messages, rule and pattern chains). Ux752 gets a "Test / Execute policy"
action on `policy.policy` records.

## 2. What already exists (source read 2026-12-21)

| Piece | Where | State |
|---|---|---|
| Models `policy.policyDefinition`, `policy.policyRequest`, `policy.policyResponse` | `Objects7/resources/models/policy/` | present |
| Definition generation | `PolicyDefinitionUtil.generatePolicyDefinition(pol)` / `generatePolicyRequest(pdef)` | present; used by `TestObjectPolicy` |
| Evaluator | `PolicyEvaluator.evaluatePolicyRequest(prt[, pol])`, via `IOContext.getPolicyEvaluator()` | present; exercised by `TestObjectPolicy`, `TestAccessApproval`, `TestChatPolicy`, `TestQuery` |
| REST endpoint | — | **missing** (no `PolicyService` in Service7) |
| Ux752 client | `core/am7client.js:284` `evaluate()` and `:296` `define()` | **stubs** (`console.error("REFACTOR: …")`); the commented-out calls show the original routes: `POST {base}/policy/evaluate`, `GET {base}/policy/define/{objectId}` (`sPol` at `:29`) |
| Ux752 UI | `views/list.js:1047` adds a "shield" button on `policy.policy` lists that calls `page.components.dialog.loadPolicyTemplate` | **calls a function Ux752 does not define.** It exists only in `deprecated/AccountManagerUx7/client/components/dialog.js:1997`. I found this by grep, not by running it; the button should throw in Ux752. |

So the user's read is right: the engine is done. What's missing is the transport, the client calls and the
UI. There is one real gap underneath, though: **the evaluator was written for trusted in-process callers.**
It has no PBAC. A REST endpoint can't hand it caller input as-is (§3).

## 3. Security gaps the endpoint must close (it can't just pass through)

Every one of these comes from reading the source. None has been demonstrated live yet.

1. **Policy lookup bypasses PBAC.** `PolicyEvaluator.getPolicyFromRequest` (`PolicyEvaluator.java:151`) uses
   `search.findByUrn` + `reader.populate`. Called with a request URN alone, it would evaluate any policy in
   any org. ⇒ Resolve the policy **as the caller through `AccessPoint`** and use the two-arg
   `evaluatePolicyRequest(prt, pol)`.
2. **Request facts replace policy facts wholesale.** `getFactParameter` (`:670`) swaps the policy's
   PARAMETER fact for the request's fact with the same URN, so every field on that fact comes from the caller.
   `FactUtil.recordRead` (`FactUtil.java:327`) then calls `reader.read(modelType, id)` /
   `reader.readByUrn(...)` with the caller's `modelType` + `sourceUrn`. That is a raw read with no
   authorization. The result is an **existence and attribute oracle** over any record whose URN the caller can
   guess. `reader.populate(pfact, …)` (`:359`) also means a request fact that carries an `id` gets populated
   from the DB.
   ⇒ Build the evaluation facts from the **definition**, not from the request. For each declared
   parameter (matched by URN), copy only an allow-list of fields from the request (`sourceUrn`, `factData`,
   `value`/`valueType`; `modelType` only when the policy leaves it unset, which is the
   `TestObjectPolicy.TestInferredOwnerPolicy` pattern). Drop `id`/`objectId`/`ownerId`/`groupId`. Ignore
   request facts that don't match a declared parameter. Before evaluating, **check that the caller can read
   every record a parameter references** (`AccessPoint.find` by URN/id as the caller). A missing record and
   a forbidden one get the same response, so the check doesn't become a new oracle.
3. **`contextUser` comes from the request.** The AUTHORIZATION and SoD patterns and `FactUtil` (`:139`,
   `:218`) all read `prt.contextUser`. ⇒ The server always overwrites it with the authenticated principal,
   and `organizationPath` with the principal's org. "Evaluate as another user" is out of scope (D3).
4. **APPROVAL patterns write.** `AccessApprovalOperation.createApprovalNotification`
   (`AccessApprovalOperation.java:201-228`) creates a message record through `RecordUtil.createRecord`, which
   bypasses PBAC. So a "test this policy" click can create approval requests and notifications. ⇒ D2.
5. **OPERATION patterns load classes** (`OperationUtil.java:51`, `Class.forName`). The class name comes from
   the stored `policy.operation` record, not from the request, so the request can't inject one as long as
   gap 2 is closed. Keep it that way: the request allow-list must never include `operation`/`class`.
6. **`verbose`** puts `printPolicy` output (the full rule tree) into `description`. That's fine once gap 1
   requires read access on the policy.

## 4. Design

Business logic goes in Objects7. Service7 is transport only (`architecture.md`).

### 4.1 Objects7 — `org.cote.accountmanager.policy.PolicyExecutionUtil` (new)

```java
BaseRecord define(BaseRecord user, String policyObjectId)            // -> policy.policyDefinition | null
BaseRecord evaluate(BaseRecord user, BaseRecord callerRequest)       // -> policy.policyResponse
```

`define`: `AccessPoint.find(user, policy.policy by objectId)`, populate rules, patterns and facts at the depth
`generatePolicyDefinition` needs, then `generatePolicyDefinition(pol)`.

`evaluate`:
1. Resolve the policy by `urn` **as `user`** via `AccessPoint`. Not found or not readable →
   `INVALID_ARGUMENT` (same response either way).
2. `pdef = generatePolicyDefinition(pol)`, then `prt = generatePolicyRequest(pdef)` (a server-built
   request).
3. Merge the caller's parameter values into `prt.facts` through the allow-list (§3.2).
4. Authorize each referenced source record as `user` (§3.2).
5. Set `prt.contextUser = user`, `organizationPath = user.org`, and carry `verbose` over.
6. Apply the D2 rule for APPROVAL patterns.
7. `IOSystem.getActiveContext().getPolicyEvaluator().evaluatePolicyRequest(prt, pol)`.
8. Turn evaluator exceptions into an `ERROR` response with a generic message. Log the detail, never return it.

Note: `PolicyEvaluator` keeps per-call state in instance fields (`pendingDetected`, `trace`) on the shared
`IOContext` instance. That doesn't matter for in-process tests. It does matter for concurrent REST calls.
⇒ Use a new `PolicyEvaluator(ioContext)` per request, or make that state local (D4).

### 4.2 Service7 — `org.cote.rest.services.PolicyService` (new, `@Path("/policy")`)

| Route | Body → response | Roles |
|---|---|---|
| `GET /rest/policy/define/{objectId}` | → `policy.policyDefinition` (`toFullString()`), 404 if null | `@RolesAllowed({"admin","user"})` |
| `POST /rest/policy/evaluate` | `policy.policyRequest` JSON (filtered deserializer module) → `policy.policyResponse` | `@RolesAllowed({"admin","user"})` |

Both resolve the user with `ServiceUtil.getPrincipalUser(request)` and call `PolicyExecutionUtil`. There's no
logic in the service. `evaluate` returns 200 with the response record for every decision, DENY included,
because a decision isn't a transport error. A malformed body gets 400.

(MCP: if the policy tools should be exposed to agents too, add a thin MCP tool that calls the same util.
That's optional and not in this plan.)

### 4.3 Ux752

Read first (rule 4): `deprecated/AccountManagerUx7/client/components/dialog.js:1997` (`loadPolicyTemplate`),
Ux752 `views/list.js:1047`, `core/formDef.js:2571` (`forms.policy`), `:6363` (`am7model.policyTemplates`), and
how Ux752 dialogs are built (`components/dialogCore.js`). **If you have the original policy-execution UI,
that's the reference to follow. Please share it**; the layout below is a placeholder until then.

1. `am7client.js`: replace the stubs. `define(objectId, fH)` → `GET sPol/define/{objectId}`;
   `evaluate(req, fH)` → `POST sPol/evaluate`. Follow the `post`/`get` helpers already in the file, and return
   the promise.
2. **Port `loadPolicyTemplate`** into Ux752's dialog component. That fixes the dead shield button whatever
   happens with the rest of this plan.
3. **"Execute policy" dialog** (pop-in dialog, opened from the policy object view toolbar and from a selected
   row on the `policy.policy` list):
   - calls `define`, then renders one input per `parameters[]` entry (label = fact name/urn; a picker of
     `modelType` when the parameter is a record reference, a text input for `factData`/value otherwise);
   - a "verbose" checkbox;
   - **Evaluate** builds `{schema:"policy.policyRequest", urn, facts:[…], verbose}` and calls `evaluate`;
   - the result panel shows the `type` badge (PERMIT green / DENY red / PENDING amber / other grey), `score`,
     `messages[]`, `ruleChain[]`, `patternChain[]`, and `description` (verbose, monospace, collapsible). Enum
     comparison is case-insensitive.
4. The feature gate follows `UxFeatureFlagDesign.md` if policy tooling already sits behind a profile flag.

## 5. Tests (definition of done)

- **JUnit (Objects7) `TestPolicyExecutionUtil`**, two users in one test org, never admin:
  - owner policy on user1's data, evaluated by user1 → PERMIT (the end-to-end counterpart of
    `TestOwnerAccessPolicy`, but through `PolicyExecutionUtil`);
  - user2 evaluates a policy it can't read → `INVALID_ARGUMENT`, and the response is identical to the one
    for a nonexistent URN;
  - user2 supplies a `sourceUrn` for user1's private record → refused before evaluation (the gap 2
    regression; it should **fail against a naive pass-through**, which must be shown once);
  - a request `contextUser` naming user1, sent by user2, is ignored (gap 3);
  - a request fact carrying an `id`/`operation` field has no effect;
  - APPROVAL policy → behaviour per D2, with a row count before and after showing no stray notification
    records when D2 says "no side effects".
- **Service7 unit test** for `PolicyService` (route, 400 on a malformed body, 404 on define-miss).
- **Vitest** for the request builder and the result-badge mapping.
- **Playwright** `e2e/policyExecute.spec.js` with `ensureSharedTestUser()`: create a policy from a template,
  open Execute, fill the parameter, evaluate, assert PERMIT; and a DENY case.
- Gate: `bash .claude/loop/verify.sh` for Objects7, Service7 and Ux752.

## 6. Decisions for Stephen

- **D1 — routes.** Keep the original shapes (`/policy/define/{objectId}`, `POST /policy/evaluate`) so the
  commented-out client code drops straight in? *Recommended: yes.* Add `define/urn/{urn}` only if the
  original had it.
- **D2 — APPROVAL patterns from `evaluate`.** (a) refuse them on this endpoint (`INVALID_ARGUMENT`, "use the
  access-request flow"); (b) allow them, since that's the real access-request flow; (c) add `simulate:true`
  that skips side-effecting operations and reports `PENDING_SIMULATED`. *Recommended: (a) now, (c) later.*
  `AccessRequestService` already owns the approval flow.
- **D3 — evaluating for another subject.** Admin-only "evaluate as user X"? *Recommended: not in this
  slice.*
- **D4 — evaluator concurrency.** A new `PolicyEvaluator` per request (cheap, zero blast radius) vs making
  its state local (touches the PBAC hot path). *Recommended: per-request instance.*

## 7. Rough order

1. `PolicyExecutionUtil` + JUnit (the security tests first; they define the contract).
2. `PolicyService` + unit test, redeploy the WAR (Docker stack).
3. `am7client` calls, port `loadPolicyTemplate`, Execute dialog, Vitest.
4. Playwright, gate, verifier pass.
