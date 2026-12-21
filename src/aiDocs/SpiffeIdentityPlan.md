# SPIFFE workload identity — gap analysis & implementation plan

**Status:** analysis + plan, not started (2026-12-21). This is based on reading the source; nothing was
built or run. **Owner decisions needed:** §7 (S1–S6). **Related known issues:** KI-107 (`CertificateUtil` chain defects = G1), KI-111 (secp256k1), KI-99 (JWT binding).

## 1. What "offering SPIFFE" means

SPIFFE defines four things. A conforming provider has to get all four right:

1. **SPIFFE ID**: `spiffe://<trust-domain>/<path>`. The trust domain is lowercase `[a-z0-9.-_]`.
2. **SVIDs**, in two forms:
   - **X.509-SVID**: a leaf cert with **exactly one URI SAN** (the SPIFFE ID), `basicConstraints CA=false`,
     `keyUsage digitalSignature` (it must not carry `keyCertSign`/`cRLSign`), short-lived. It's signed by a
     CA cert with `CA=true` + `keyCertSign`.
   - **JWT-SVID**: `sub` = SPIFFE ID, `aud` required, `exp` required, header `kid`, **asymmetric** alg only
     (RS/PS/ES 256/384/512).
3. **Trust bundle**: per trust domain, a JWKS with X.509 authorities (`use: x509-svid`, `x5c`), JWT keys
   (`use: jwt-svid`), `spiffe_sequence` and `spiffe_refresh_hint`.
4. **Delivery**: the **Workload API** (gRPC over a Unix domain socket, `X509SVID` / `JWTSVID` /
   `JWTBundles` streams), with **attestation** deciding which identity the caller gets. Optionally,
   **Federation** (an HTTPS endpoint serving the bundle).

## 2. What AM7 already has (source read)

| Need | Existing piece | Fit |
|---|---|---|
| Per-tenant root of trust | One CA per org: `Factory.java:161` `KeyStoreUtil.getCreateStore(owner, "<org> Certificate Authority", null)`; `OrganizationContext.initializeStores` loads it plus JKS key/trust stores under `DEFAULT_FILE_BASE/.jks/<orgId>` (`OrganizationContext.java:113-146`) | **good**: orgs already don't chain to each other, which maps naturally to one trust domain per org |
| Cert issuance | `CertificateUtil.generate(store, crypto, signer, params)` (BouncyCastle `bcpkix-jdk18on`) and `KeyStoreUtil.getCreateStore(owner, name, signer)` for leaf certs signed by a CA (`TestAuthentication:206-212`) | **present but not SVID-correct**; see gap G1 |
| Key material + storage | `CryptoFactory` RSA/EC key pairs, `crypto.keySet` / `crypto.keyStore` / `auth.credential` models, vault | good |
| JWT minting/validation | `TokenService` (jjwt), `AM7SigningKeyLocator`, `TokenFilter` (Bearer), JAAS `${jwt}` | **wrong shape for JWT-SVID**; see G2 |
| Principals to attach IDs to | `system.user` (`UserEnumType` has `SYSTEM`), personas, API tokens (`CredentialService /credential/token`), Agent7 runtime | good for registration (G5) |
| Authorization of issuance | PBAC/`AccessPoint`, and the policy engine (see `PolicyExecutionApiPlan.md`) | good: issuance can be policy-gated |
| TLS edge | nginx terminates `:8443` (`docker/nginx.conf:25-32`), proxies to Tomcat with `proxy_ssl_verify off` | **no client-cert path**; see G6 |

So most of the parts exist. What's missing is turning them into the SPIFFE profile and adding delivery.

## 3. Critical gaps

### G1 — certificate generation isn't SVID- or even chain-correct (`CertificateUtil.generate`, `:160-221`)
- **Issuer DN = subject DN for every cert.** Line ~205 passes `x500Name` as both issuer and subject, even
  when a `signerBean` signs it. A CA-signed leaf therefore claims to be self-issued, and standard PKIX path
  building (Java `CertPathValidator`, OpenSSL, Go `x509`) won't chain it to the CA.
- **AuthorityKeyIdentifier is computed from the *subject's* key**, not the signer's.
- **KeyUsage is `keyEncipherment` only, on CAs too.** A CA needs `keyCertSign`. An SVID needs
  `digitalSignature`.
- No **URI SAN** support (only a DNS SAN). No EKU (`clientAuth`/`serverAuth`).
- **Serial = epoch millis**: certs minted in the same millisecond collide. SVID rotation mints a lot of certs.
- The default validity is 365 days. SVIDs should be about 1 h, with renewal at half-life.
- The EC path uses **`secp256k1`** (`CryptoFactory.java:721`). TLS and the SPIFFE libraries don't support
  it. SVID keys should be **P-256 (ES256)** or RSA-2048+.

⇒ This blocks everything else. It's a bugfix to an existing utility, and it also matters outside SPIFFE:
today any "CA-signed" AM7 cert fails standard validation.

### G2 — JWTs are symmetric (`TokenService.java:91`, `Jwts.SIG.HS256`, per-user secret key)
A relying party can't verify an HS256 token without the secret, so this can never be a JWT-SVID. JWT-SVID
needs a **per-trust-domain asymmetric signing key**, published in the bundle and rotated with overlap. The
current tokens also lack `aud`/`exp` in places (KI-99, `JwtLoginCorrection.md`). Keep the HS256 session
tokens as they are, and add a separate JWT-SVID signer.

### G3 — no attestation
This is the gap that decides whether this is SPIFFE or "certificates with a spiffe:// SAN". Right now the
only way to prove "I am workload X" is an AM7 credential (password, API token, WebAuthn). Minimum viable,
and SPIRE-recognised: **join-token attestation**. An admin creates a one-shot, short-TTL token bound to a
registration entry. The workload trades it once for its first SVID and renews afterwards by presenting the
current SVID (mTLS). Platform attestors (Kubernetes PSAT, Docker labels, AWS IID) are later add-ons.

### G4 — no trust bundle / federation endpoint
Nothing publishes the org CA or a JWKS. You need a bundle in SPIFFE JWKS format, with `spiffe_sequence`
bumped on every rotation, plus an HTTPS federation endpoint (`https_web` profile). That endpoint is
**unauthenticated by design**, which conflicts with the `@RolesAllowed` rule; see S4.

### G5 — no registration model
You need a record that maps "who may hold which SPIFFE ID", e.g. `identity.spiffeEntry` { `spiffeId`,
`principal` (foreign `system.user`), `ttlSeconds`, `dnsNames[]`, `audiences[]` (JWT), `enabled`,
`attestation` (JOIN_TOKEN / CREDENTIAL / SVID_RENEW) }, plus `identity.joinToken` { hash, entry, expiry,
used }. It's org-scoped and group-scoped, so PBAC works through the group shortcut. Also log issuance:
serial, SPIFFE ID, notAfter.

### G6 — AM7 can't accept SVIDs (relying-party side)
- **mTLS:** nginx terminates TLS with no `ssl_verify_client`. Because trust is per org, don't bake CA files
  into nginx (that's boot-time and global). Use `ssl_verify_client optional_no_ca` and forward
  `$ssl_client_escaped_cert` in a header that nginx **always overwrites**. Then a Service7 filter does full
  PKIX validation against the org's bundle and maps the SPIFFE ID → registration entry → principal. The
  filter must ignore the header unless the request came through nginx (Tomcat isn't published separately
  today; keep it that way and say so in the filter).
- **JWT-SVID bearer:** `TokenFilter` / `AM7SigningKeyLocator` resolve keys by user URN. Add a branch:
  `kid` in the trust-domain JWKS → verify → require `aud` = this service → map `sub` to an entry.

### G7 — no Workload API
Standard consumers (`java-spiffe`, `go-spiffe`, Envoy SDS, `spiffe-helper`) only speak the Workload API over
a UDS. AM7 has no gRPC dependency and no node-local agent process. Without it, workloads need AM7-specific
REST calls. That's usable, but it isn't drop-in SPIFFE. Note for planning: the corporate TLS proxy breaks
new Maven downloads (`grpc-*`, `java-spiffe`), so new dependencies need to be fetched off-proxy.

### G8 — CA key custody (verify)
The org CA private key lives in a `crypto.keySet` owned by the ops user, and the JKS files are protected by a
password stored in an `auth.credential` (`OrganizationContext.java:127-137`). **I didn't check whether the
keySet private key is enciphered at rest by the vault.** Check before issuing short-lived certs at volume,
because this key now signs every workload identity in the org. *Recommended:* leave the org root as is and
issue SVIDs from a **per-org SPIFFE intermediate CA** (CA=true, pathLen 0, URI SAN `spiffe://<td>`), so the
root stays offline-ish and the intermediate can be rotated.

### Not gaps (for the record)
- Revocation: SPIFFE relies on short TTLs, so no CRL/OCSP is needed.
- Layering is clean: issuance is Objects7 business logic (`org.cote.accountmanager.security.spiffe`), and
  Service7 is transport only.

## 4. Mapping (proposed; S1/S2)

- **Trust domain:** one per org, `<org-slug>.<AM7_SPIFFE_BASE_DOMAIN>` (e.g. `development.am7.local`).
  **Boot-pinned** (env → `web.xml` template / `resource.properties`), not DB-backed. Issued SVIDs and
  federated peers embed it, so changing it invalidates every outstanding identity (the same class as
  `embedding.dimensions` in `architecture.md`).
- **SPIFFE ID path:** `/user/<name>` for `system.user` (SYSTEM type) principals, `/agent/<name>` for Agent7
  runtimes, `/svc/<name>` for registered services. It comes from the registration entry and is never
  supplied by the caller.
- Per-org values travel with the call (an org-scoped issuer instance). They are never written into a
  process-global singleton (`architecture.md`, "Per-org config…").

## 5. Phased plan

| Phase | Scope | Done when |
|---|---|---|
| **P0 — fix `CertificateUtil`** (G1) | correct issuer DN + AKI from signer, CA vs leaf key usage, URI SAN + EKU params, random 128-bit serials, P-256 option, configurable TTL. Keep the old parameters working. | JUnit: CA→leaf validates with `CertPathValidator` (PKIX); a test that **fails on today's code** is shown once; `TestAuthentication` still green |
| **P1 — issuer core** (G5, G8) | `identity.spiffeEntry`, `identity.joinToken` models (+ `ModelNames`); per-org SPIFFE intermediate; `SpiffeIssuer.mintX509Svid(user, entry, csrOrNull)` (prefers a **CSR**, so the workload's private key never leaves it) and `mintJwtSvid(user, entry, audience)` with a per-trust-domain ES256 key (G2); bundle builder (G4) | JUnit as a non-admin test user: SVID has exactly 1 URI SAN, CA=false, digitalSignature, TTL honoured; JWT-SVID verifies with only the bundle's public key; a user without access to the entry is denied through PBAC |
| **P2 — REST transport** | `SpiffeService` (`/rest/spiffe`): `POST /x509` (CSR → SVID chain), `POST /jwt` (audience → token), `POST /attest/join` (join token + CSR → first SVID), `GET /bundle` (authenticated); admin CRUD of entries via the generic model routes | Service7 unit tests; live REST check on the Docker stack with a test user |
| **P3 — relying party** (G6) | nginx `optional_no_ca` + header; Service7 `SvidAuthFilter` (PKIX against the org bundle → entry → principal); `TokenFilter` JWT-SVID branch; renewal over mTLS (`POST /x509/renew`) | Playwright/JUnit: a request with a valid SVID authenticates as the mapped principal; an expired, foreign-trust-domain or spoofed-header request is rejected |
| **P4 — federation** (G4) | public `GET /.well-known/spiffe-bundle/<td>` (`https_web`); consume peers' bundles (`identity.spiffeFederation` records with refresh per `spiffe_refresh_hint`) | an interop check that a standard verifier (go-spiffe / `spiffe-helper` in a container) validates an AM7 SVID against the published bundle |
| **P5 — Workload API** (G7) | small node-agent (new module, or inside Agent7) serving the gRPC Workload API on a UDS, backed by P2 + join-token/renewal; optionally a SPIRE `UpstreamAuthority`-style export of the intermediate instead | `java-spiffe` / Envoy SDS fetch and auto-rotate an AM7 SVID with no AM7-specific code |

Ux752 (with P2): an admin "Workload identities" view to list, create and disable entries, mint a join token
(shown once), and show recent issuance. Read the reference UI first, as usual.

## 6. Ties to existing work
- `PolicyExecutionApiPlan.md`: entries can name an issuance policy, evaluated with `PolicyExecutionUtil`
  before minting (e.g. "SoD: the creator of an entry can't also redeem its join token").
- `ISO42001/enterpriseReadiness.md` gap #1 (OIDC/JWKS trust): P1's asymmetric signer and JWKS publisher are
  the same machinery an OIDC issuer needs, so build them once.
- KI-99 (`JwtLoginCorrection.md`): independent, but finish it before P3 touches `TokenFilter`.

## 7. Decisions for Stephen
- **S1 — role.** AM7 as **issuer** (P0–P2, then P5), as **relying party** for an existing SPIRE deployment
  (P0 + P3 + P4 consume side only), or both? *Recommended: issuer first; P3/P4 make it useful to SPIRE
  shops as well.*
- **S2 — trust domain shape.** One per org (`<org>.<base>`, recommended, matches the per-org CAs) vs one per
  deployment with the org in the path (simpler bundles, but it crosses the "orgs don't chain" property).
- **S3 — SVID signer.** A new per-org intermediate (recommended) vs signing directly with the existing org CA.
- **S4 — public bundle endpoint.** Federation needs an unauthenticated route. That would be a third pre-auth
  surface after WebAuthn and `Setup`, so it needs your ruling. (It only serves public keys.)
- **S5 — Workload API.** Build it (P5, new gRPC deps fetched off-proxy) or stay REST-only and document that
  AM7 is "SPIFFE-format, AM7-delivered"?
- **S6 — key algorithm.** ES256/P-256 for SVIDs and JWT-SVID (recommended) vs RSA to match the existing
  `SHA256WithRSA` CA.
