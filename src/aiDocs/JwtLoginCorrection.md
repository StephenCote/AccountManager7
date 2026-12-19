# JWT login correction — bind the token to the user, add expiry

**Status:** design correction, **not implemented** (2026-12-19). Stephen: "we'll fix later". Tracked as **KI-99**
in `KnownIssues.md`.

## 1. How it surfaced

Logout seemed not to work in the `am7test` container. Two tabs were open. Tab A logged out (`GET /rest/logout`
→ `request.logout()` + `session.invalidate()`, which works; verified with curl: `/rest/principal/` returns an
empty body after logout). Tab B's websocket closed with the session, and `reconnect()`
(`AccountManagerUx752/src/core/pageClient.js:323`) logged straight back in with
`loginWithPassword(org, "${jwt}", page.token)`. That auto-relogin is **by design**: it lets a tab survive a
server restart. The two tabs share the `JSESSIONID` cookie, so tab A was logged in again too.

The token tab B used is what this doc corrects.

## 2. The token and its three consumers

The websocket hands every authenticated socket a token from `TokenService.createSimpleJWTToken(user)`
(`WebSocketService.java:588`, sent on connect via `sendMessage(..., auth=true)` at `:149` / `:153`). The client
keeps it in `page.token` (`pageClient.js:430`).

`createSimpleJWTToken` (`TokenService.java:448-475`) sets: header `kid` = user URN; claims `objectId`,
`organizationPath`; `sub` = user name; `jti` = user URN. It is signed HS256 with the user's per-user key (the
`message.spool` named `jwt` in the user's home directory, `getCreateCipher`). It sets **no `exp`, no `iat` and
no token id.**

`AM7SigningKeyLocator.locate` resolves the key from the header: `kid` (user URN, which encodes org path + name),
or, when the header has `sbi=true`, `issuerUrn`.

The token is accepted in three places:

| Consumer | What it checks | Who it resolves |
|---|---|---|
| `AM7LoginModule.login`, `${jwt}` branch (`AM7LoginModule.java:127-131`) | signature only (`TokenService.validateTokenToSubject`, `:182`) | user named `sub` in the **request's** org path (the `org/` prefix of the JAAS username) |
| `TokenFilter.doFilter` (`TokenFilter.java:32`), `Authorization: Bearer` on any REST call | signature | user by `jti` URN |
| `WebSocketService.onMessage` (`WebSocketService.java:179`), `token` on a socket message | signature | user by `jti` URN |

## 3. Correction A — the `${jwt}` login must check the user name and org against the token

**Defect.** The key is found from the identity *in the token* (`kid`), but the login then resolves the user
from identity *in the request*: `sub` looked up by name in whatever org path the caller put in front of
`/${jwt}`. Nothing checks that the two are the same user. A valid token for `/Development/alice` presented with
org `/Public` logs in as `/Public/alice` if such a user exists. Stephen confirmed this reading 2026-12-19.
**Not yet demonstrated by a test.**

**Correction** (in `AM7LoginModule`, `${jwt}` branch). Parse once with `TokenService.extractJWTClaims(password)`
so the header and claims are both available, then, after the existing org + name lookup resolves `user`:

1. **Name:** `claims.sub` equals the name being looked up (true by construction today; keep it explicit so the
   lookup cannot drift from the token).
2. **Org:** the token's `organizationPath` claim equals the request org path. Reject a mismatch; do not
   silently substitute the token's org, so a wrong-org request shows up in the log as a rejection.
3. **Identity:** `user.urn` equals `claims.jti`, and for a non-`sbi` token also equals header `kid`. This is
   the check that actually binds the login to the key that verified the signature.
4. **`sbi` (issuer-signed) tokens:** `createJWTToken` sets `sbi=true` (`TokenService.java:427-431`), so the key
   is the *issuer's*. `LoginService` (`:211`) and `WebAuthnService` (`:340`) are self-issued (issuer ==
   persona); require `issuerUrn == user.urn` for those. `CredentialService` (`:200`) issues for `user` signed by
   `apiUser`. **⚠ Stephen's call:** may a delegated (issuer ≠ persona) token establish a *session* via
   `${jwt}`? Default proposed: no; delegated tokens stay Bearer-only.
5. Any failure → `throw new LoginException(...)` (a failed login), with one WARN line naming which check
   failed. Never log the token itself.

`TokenFilter` and `WebSocketService` already resolve the user from `jti`, so they have no request-supplied
identity to confuse. They do still need checks 3–4 (`jti` agrees with `kid` / `issuerUrn`), so a token signed
under one identity cannot name another in `jti`.

## 4. Correction B — add expiry to the simple token

**Defect.** `createSimpleJWTToken` has no `exp`, so every token the websocket ever issued is a credential that
stays valid until the user's key spool is replaced, for login *and* as a REST `Bearer`.

**Correction.**
1. Add `.issuedAt(now).expiration(now + TTL)` in `createSimpleJWTToken`.
2. **TTL:** the token is re-issued on every socket (re)connect, so the TTL is a sliding window while a tab is
   connected, and it must outlast a server restart for `reconnect()` to work. Proposed: 6 hours. **⚠ Stephen's
   call.** A restart longer than the TTL then falls back to a password login, via `forceLogin()`.
3. jjwt 0.12.6 enforces `exp` inside `parseSignedClaims` (it throws `ExpiredJwtException`), so all three
   consumers get the check without new code. **But none of them catches `JwtException` today:**
   - `TokenFilter.java:32`: an expired Bearer becomes an unhandled exception (a 500) instead of falling
     through as unauthenticated. Catch `JwtException`, log at WARN, `chain.doFilter(request, response)`
     unwrapped.
   - `WebSocketService.java:179`: catch it and use the existing unauthenticated close path
     (`VIOLATED_POLICY`, `:193-200`).
   - `AM7LoginModule`: catch it → `LoginException`.

## 5. Correction C — expiry units are wrong on the existing tokens (found while reading)

The `TOKEN_EXPIRY_*` constants are **seconds** (`TOKEN_EXPIRY_1_MINUTE = 60`), but `createJWTToken` and
`createAuthorizationToken` add them as **minutes** (`cal.add(Calendar.MINUTE, expiryMinutes)`, `:339`, `:424`).
So `TOKEN_EXPIRY_1_WEEK` (604,800) gives a token that expires in 604,800 minutes, about **420 days**. That
covers `LoginService:211`, `CredentialService:200` and `WebAuthnService:340`. The default
`TOKEN_EXPIRY_10_MINUTES` gives 10 hours. `newSpooledJWTToken` then multiplies by 60 again for the spool
record (`:251`). **Arithmetic from the code; not yet confirmed by decoding a real token's `exp`.**

**Correction.** Make the parameter `expirySeconds` and use `Calendar.SECOND` in both builders, and drop the
`* 60` at `:251`. Every existing caller already passes a `TOKEN_EXPIRY_*` constant, so the call sites keep
their intended meaning. Tokens already issued keep their long `exp` until the user's key changes.

## 6. Related, to verify first (not tested)

- **Can a user read their own signing key?** The `message.spool` `data` blob has no field protection in
  `spoolModel.json`, and the key spool sits in the user's own home directory. If the owner can read it, the
  `sbi` header trust (§3.4) lets user X sign a token with `issuerUrn = X` and `kid`/`jti` = any victim's URN,
  and `TokenFilter` / `WebSocketService` resolve the victim by `jti`. That is impersonation, and checks 3–4
  close it. The 2026-12-19 probe was **inconclusive**: `e2etest_shared` (home group 132) has no `jwt` spool
  row, and `am72db` holds only two (org 3). To verify: open a socket as a test user so the key is created, then
  `POST /rest/model/search` for `message.spool` `name=jwt` in their home group with `request:["data"]`.
- `LoginService.java:216` logs every issued token in full at INFO (`"Issuing token: " + outToken`), and those
  tokens are valid for about 420 days (§5). Drop the token from the message.

## 7. Out of scope here: logout revocation

Corrections A–C do **not** fix the two-tab case by themselves: tab B reconnects with a token still inside its
TTL. When that is picked up:
- **Server:** issue the socket token as a stored, revocable token (`newSpooledJWTToken` /
  `validateSpooledJWTToken` already exist), one per HTTP session; have the `${jwt}` login require
  `validateSpooledJWTToken`; have `LogoutService` delete the session's token. WebAuthn's one-shot login hop
  (`:340-353`) would move to a short-lived stored token so it passes the stricter check.
- **Client:** `page.logout()` (`pageClient.js:904`) clears neither `page.user` nor `page.token`, and leaves the
  websocket and polling running; it should tear down the way `forceLogin()` (`:367`) does. Tabs should also
  tell each other about a logout (`BroadcastChannel`) so the others stop reconnecting.
- The existing `logout returns to login page` test (`e2e/login.spec.js`) only checks that the form appears,
  and logs in as admin. Replace it with a two-tab test run as `ensureSharedTestUser()`.

## 8. Tests the fix needs (JUnit in Service7, plus one Playwright)

- A: a token for user U in org O1, presented as `O2/${jwt}` where O2 has a same-named user → login fails. The
  setup **must** contain the same-named user in O2, or the test cannot show the defect.
- A: `jti` / `kid` naming a different user than the signing identity → rejected by login, `TokenFilter` and
  the socket.
- A: a delegated (`CredentialService`) token → per Stephen's §3.4 ruling.
- B: an expired simple token → failed login (not a 500); `Bearer` → unauthenticated (not a 500); socket →
  closed `VIOLATED_POLICY`.
- B: a fresh token still logs in (`reconnect()` path) and still works as a `Bearer`.
- C: decode the `exp` from `LoginService` → about now + 7 days.
- Regression: passkey login (`TestWebAuthnServiceAssertion`) still establishes a session.
