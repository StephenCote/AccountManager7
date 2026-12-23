# Docker dev setup — build & start a FRESH AM7 install

**Purpose:** the step-by-step procedure to get a brand-new AccountManager7 deployment (Service7 +
Ux752 + Postgres/pgvector) running in Docker from a clean checkout, through first-run setup, to a
verified login.

This is the **operational runbook**. The design rationale, the history of what broke and why, and the
per-decision notes live in [`DockerComposeDesign.md`](DockerComposeDesign.md) — read that when you
need to know *why*, read this when you need to *do it*. Where the two disagree, this file is the one
written directly off the current source (see "Provenance" at the end).

Facts below were read out of `docker-compose.test.yml`, `docker-compose.yml`, `Dockerfile`,
`docker/entrypoint.sh`, `docker/nginx.conf`, `docker/supervisord.conf`, `docker/web.xml.template`,
`.dockerignore`, `src/.gitignore`, `Setup.java`, `ServerConfigUtil.java`, `core/config.js`,
`core/setupSupport.js`, `views/setup.js` and `e2e/helpers/api.js`.

---

## 0. Shell conventions, and which stack you want

### Shell: PowerShell, backslashes

**Every command block in this file is PowerShell** (the repo's primary shell on this Windows host),
using Windows backslash paths. Blocks that require bash are labelled `bash` and say so in prose. On
this Windows host you need bash for exactly two of them, both under §4b and both meant to run in
**WSL**, not Git Bash. (The one other `bash` block, the `./assemble-seed.sh` form under §2e, is only
for Linux/macOS Docker hosts — a Windows user runs the native `assemble-seed.bat` instead and can
ignore it.)

This matters more than it looks. Bash idioms silently break or fail confusingly here:

| Bash idiom | In PowerShell / cmd | Use instead |
|---|---|---|
| `cat "C:/path/to/file"` | `cat` is an alias for `Get-Content` in PowerShell (forward slashes OK there) but **does not exist in cmd**, where `type "C:/..."` also fails — cmd reads `/` as a switch prefix | `Get-Content C:\path\to\file` |
| `VAR=value docker compose ...` | not valid syntax — PowerShell has no inline env-var prefix | `$env:VAR = "value"` on its own line first |
| `TOKEN=$(cat file)` | `$(...)` is command substitution in bash; PowerShell wants different syntax | `$Token = (Get-Content file).Trim()` |
| `cmd1 && cmd2` | **parser error** in Windows PowerShell 5.1 | `cmd1; if ($?) { cmd2 }` |
| `mv`, `rm -rf` | `mv` is an alias for `Move-Item`; `rm -rf` is not a valid flag set | `Move-Item`, `Remove-Item -Recurse -Force` |

Mixing these is what cost time on 2026-09-07: the token-read command in an earlier draft of §3 was
`cat "C:/Projects/.../.setup.token"`, which reads as a quoted POSIX path and does not work in cmd —
making a correctly-minted token look absent.

### Working directory

Everything runs from **`src\`** (where both compose files and the `Dockerfile` live) — *not* the git
root. Getting these backwards is the single most common mistake in this repo. `Set-Location` persists
in an interactive shell, so the blocks below assume you are already in `src\`; the first one sets it.

| | **Path A — self-contained** | **Path B — canonical** |
|---|---|---|
| File | `docker-compose.test.yml` | `docker-compose.yml` |
| Postgres/pgvector | **bundled** (`am7-pg` service) | **external** — you run it yourself |
| App URL | `https://localhost:9443` | `https://localhost:8443` |
| Postgres on host | `15433` (inspect only) | whatever you publish |
| Persistence | host bind mounts under `./docker-data` | named volumes `am7-data`, `am7-certs` |
| Project name | `-p am7test` (required) | default |
| Use it for | **a fresh install, dev, Playwright E2E** | deployments with a real/shared Postgres |

**For a fresh new install, use Path A.** It is the only one that brings up its own database, it cannot
collide with a local Tomcat on `8443` or a dev Postgres on `15432`, and its whole state is one host
directory you can delete. Path B is documented in §6.

### Docker CAN reach the LAN on this host (the old "hard constraint" was wrong)

This section used to state as a hard constraint that Docker Desktop bridges to `172.20.x.x` and
cannot route to `192.168.1.x`, so SD/LLM work had to run on the host Tomcat. **That is false and has
been re-measured twice:**

- 2026-09-13, from inside `am7test-am7-1`: Ollama `http://192.168.1.42:11434/api/tags` → **200**,
  SwarmUI `http://192.168.1.39:7801/` → **302** (recorded in `.claude/rules/troubleshooting.md`).
- 2026-09-14, from a container on `am7test_am7-test-net`: `http://192.168.1.42:11434/api/tags` →
  **HTTP 200 in 34ms**; from inside the running `litellm` container specifically → **200 in 24ms**.

So: **use Docker for everything, including SD- and LLM-touching work.** Long chunked extractions and
ChapBook creation have been run end-to-end against the real LLM through Docker Tomcat. The host
Eclipse-managed Tomcat remains a valid target, not a required one.

If you *do* hit packet loss to `192.168.1.x`, treat it as a host networking problem to diagnose —
not a standing property of the setup. Check from inside the container first:

```powershell
docker exec am7test-am7-1 curl -s -o /dev/null -w '%{http_code}' http://192.168.1.42:11434/api/tags
```

(This retires the guidance conflict logged as audit item 7 in `DockerComposeDesign.md`, which is now
marked resolved there.)

---

## 1. Prerequisites

1. **Docker Desktop running.** Verified against Docker Engine 29.4.2 / Compose v5.1.3.
2. **Disk:** the build pulls `maven:3.9-eclipse-temurin-26`, `node:24-alpine`,
   `eclipse-temurin:26-jre-alpine` and `pgvector/pgvector:0.8.6-pg18-trixie`, and downloads Tomcat
   11.0.25 — budget several GB and 10–20 min for a cold first build. Note that the database is
   **built, not pulled stock**: `am7-pg` has a `build:` stanza (`docker/postgres/Dockerfile`) that
   bakes the AM7 performance tuning into a local `am7-pg:latest` image on top of that pinned
   pgvector base, so `up --build` includes a (fast) image build for it too.
3. **Free host ports:** `9443` and `15433` (Path A). Nothing else is published.
4. **Line endings.** `src/.gitattributes` pins `*.sh` and `docker/**` to LF, and the Dockerfile
   defensively strips `\r` (`Dockerfile:122-126`). You do not need to do anything — but if you ever
   see the container exit with `exec /usr/local/bin/entrypoint.sh: no such file or directory`, that
   is a CRLF shebang, not a missing file.
5. **Decide the admin password before you start.** See the warning in §4.

### Will the in-image Maven build work here?

The Docker build stage deliberately uses **online** Maven Central (a fresh stage has no `.m2`
cache), unlike the repo's usual offline `mvn -o` convention. If a corporate TLS proxy intercepts
HTTPS, that stage fails — use the `PREBUILT=1` escape hatch in §2b.

---

## 2. Path A — build and start the self-contained stack

### 2a. Normal build (Maven Central reachable)

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src
docker compose -p am7test -f docker-compose.test.yml up --build -d
```

`src\am7-docker-up.bat` wraps this (plus `--no-build` / `--prebuilt`, the `--llmproxy` /
`--llmproxy-only` / `--app-only` options for the optional LLM-proxy sidecars — see §12.2 — and
`--ollama` for an in-stack Ollama container that the LLM tests and the app's embeddings prefer over
`.42` — see §13).

To keep persistent state somewhere other than `.\docker-data` — note PowerShell needs the env var set
on its own line, there is no inline `VAR=value cmd` prefix:

```powershell
$env:AM7_DATA_DIR = "D:\am7-data"
docker compose -p am7test -f docker-compose.test.yml up --build -d
```

### 2b. Build with a pre-built WAR (`PREBUILT=1`) — when the TLS proxy blocks Maven

Build the WAR on the host first, then tell the image to reuse it. `.dockerignore` excludes
`**/target/` but un-excludes exactly this one WAR (`.dockerignore:3-4`), and
`docker/bcprov-jdk18on-1.80.jar` is already staged in the repo for this path. Its version must match
`bcprov-jdk18on` in `AccountManagerObjects7/pom.xml` (1.80): until 2026-10-07 the staged jar was 1.76
beside the WAR's `bcpkix 1.80`, and the first ISO certificate signing in the container failed with
`NoSuchFieldError: BCObjectIdentifiers.xmss_SHAKE128_512ph` (`POST /rest/iso42001/certification/approve`
→ 500) while every JUnit passed on Maven's consistent classpath. A container built before that date still
carries 1.76 in `WEB-INF/lib` until the image is rebuilt.

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src
mvn -o -pl AccountManagerObjects7,AccountManagerISO42001 install -DskipTests
mvn -o -pl AccountManagerService7 package -DskipTests
# `up --build` cannot pass build args, so build explicitly first, then start without --build:
docker compose -p am7test -f docker-compose.test.yml build --build-arg PREBUILT=1 am7
docker compose -p am7test -f docker-compose.test.yml up -d
```

### 2c. What the image contains

One container running **three supervised processes** (`docker/supervisord.conf`):

| Process | Bind | Role |
|---|---|---|
| nginx | `:8443` (published to host `9443`) | TLS terminator + reverse proxy — the only exposed port |
| Tomcat 11 | `127.0.0.1:8444` (HTTPS, internal only) | Service7 WAR at context `/AccountManagerService7` |
| `npx vite preview` | `127.0.0.1:8899` | serves the baked Ux752 `dist` |

nginx routing (`docker/nginx.conf`):

- `/AccountManagerService7/wss` → Tomcat (WebSocket upgrade, 3600s)
- `/AccountManagerService7/` → Tomcat (`proxy_read_timeout 3600s`; was 900s until 2026-09-13)
- `/` → Vite preview

**So every REST call through Docker is prefixed `/AccountManagerService7/rest/...`.** A URL like
`https://localhost:9443/rest/setup/` hits Vite and 404s. (`DockerComposeDesign.md` has several curl
examples missing this prefix — audit item 4.)

TLS is double-hop by design: nginx terminates with a self-signed pair generated on first boot into
`/etc/am7/certs`, then re-encrypts to Tomcat's own self-signed connector with `proxy_ssl_verify off`.
Expect certificate warnings in the browser; accept them.

### 2d. What happens on the very first boot

In order:

1. `entrypoint.sh` renders `META-INF/context.xml` and `WEB-INF/web.xml` from the `.template` files
   via `envsubst`. **This happens on *every* boot** — anything edited into a deployed `web.xml` is
   silently discarded on restart. Change `docker/web.xml.template` instead.
2. It refuses to start if `CORS_ALLOWED_ORIGINS` contains `*` (`cors.support.credentials=true` makes
   that the classic dangerous misconfiguration).
3. It generates the self-signed TLS pair if `/etc/am7/certs` has none.
4. It mints a **one-shot setup token** (`openssl rand -hex 24`) into
   `$STORE_PATH/.setup.token` = `/data/am7/store/.setup.token`, mode 600, and logs a
   `***** FIRST-RUN SETUP REQUIRED *****` banner — **the token value itself is deliberately never
   logged.**
5. supervisord starts Tomcat/nginx/vite. Tomcat's `IOSystem.open()` creates the schema
   (~132 `a7_*` tables) on the empty database, creates the three default organizations
   `/System`, `/Development`, `/Public`, and writes the org keystores.

At this point the deployment is **running but not configured**: no user credential exists.

> **`up -d` shows you none of step 4.** Detached mode prints only the `[+] up 3/3` container summary,
> so the `FIRST-RUN SETUP REQUIRED` banner goes to the container log and never reaches your terminal —
> and the token value is deliberately never printed *anywhere*, so there is nothing to scroll back to.
> **This is not a failure to mint a token.** Confirm with `logs` below, then just read the file (§3).

Watch it come up:

```powershell
docker compose -p am7test -f docker-compose.test.yml logs -f am7

# or just confirm the banner fired, without tailing:
docker compose -p am7test -f docker-compose.test.yml logs am7 | Select-String FIRST-RUN
```

Wait for the Tomcat startup line and the `FIRST-RUN SETUP REQUIRED` banner. `am7` does not start
until `am7-pg` passes its `pg_isready` healthcheck, so a slow database start is handled for you.

### 2e. Seed the Olio corpus (before generating characters)

Olio character generation reads a reference corpus — names, surnames, occupations, traits, a WordNet
dictionary, optionally location grids — from `datagen.path` = `/data/am7/datagen`. **A fresh image
ships this empty** (the container `mkdir -p`s the dir but bundles no corpus), so the
character-creation wizard fails on a brand-new stack until it is populated. This is KI-70.

The seed script (in `src\` — **`assemble-seed.bat`** on a Windows host, **`assemble-seed.sh`** on a
Linux/macOS Docker host) populates it by mirroring **your own** staging dir into the `docker-data`
bind mount. You build the staging dir yourself: unzip `seedData.7z` somewhere and add whatever extra
corpus you want (location grids, the WordNet dict). The script does **not** touch `src\seedData` or
the `.7z`. Because `docker-data/am7` is a live bind mount, files land inside the container
immediately with no rebuild, so you can run this before `up` or any time before the first
character-generation call.

Point it at the staging dir with **`SEED_STAGING`**, set (uncommented) in `src\.env`. The seeding
script reads `SEED_STAGING` from that same `.env` file — it reads `.env` itself, since (unlike
compose) a shell does not auto-load it. So the simplest path is to set it once in `.env` and run the
script with no arguments; an inline/exported `SEED_STAGING` overrides the `.env` value.

**cmd / PowerShell — run `assemble-seed.bat`, from `src\`.** The `.bat` is a **native Windows cmd
script** — it copies with `robocopy` and has **no bash, Git Bash, or WSL dependency at all**, so no
bash prompt is involved. It accepts a `c:/projects/data`-style forward-slash staging path (it
converts to backslashes internally) as well as a normal `c:\projects\data` one.

```bat
cd C:\Projects\GitHub\AccountManager7\src

REM Simplest: SEED_STAGING=c:/projects/data set (uncommented) in src\.env, then:
assemble-seed.bat                  REM base corpus
assemble-seed.bat --with-location  REM + large location grids
assemble-seed.bat --dry-run        REM list what would copy, write nothing

REM Or override .env inline for a one-off:
set "SEED_STAGING=c:\projects\data"
assemble-seed.bat
```

**Linux / macOS Docker hosts — run `./assemble-seed.sh`, from `src/`** (the bash equivalent; not
needed on Windows, where the `.bat` above is the native path). It mirrors the same `SEED_STAGING` →
`docker-data/am7/datagen` copy with the same exclusions:

```bash
cd /path/to/AccountManager7/src
./assemble-seed.sh                 # base corpus (SEED_STAGING from src/.env)
./assemble-seed.sh --with-location # + large location grids
./assemble-seed.sh --dry-run       # list what would copy, write nothing
SEED_STAGING=/data/corpus ./assemble-seed.sh       # override .env inline
```

- `SEED_STAGING` is **required** (in `src\.env`, or inline/exported) — point it at your populated
  staging dir (example: `c:/projects/data`). Windows backslashes are normalised; a trailing slash is
  stripped. If it is unset everywhere, the script exits with a message instead of copying nothing
  silently.
- The corpus files must sit at their expected sub-paths **directly under** the staging root —
  `names/yob2022.txt`, `surnames/Names_2010Census.csv`, `occupations/noc_2021_..._elements.csv`,
  `patterns/patterns.csv`, `traits.json`, and `wn3.1.dict/dict/data.noun` (the WordNet dict is a
  separate download, **not** in `seedData.7z`). The copy preserves each file's path relative to the
  staging root, so `--dry-run` is the quick way to confirm the layout before a real run.
- The target defaults to `$AM7_DATA_DIR/am7/datagen` (`.\docker-data\am7\datagen`), matching the
  compose bind mount. If you moved persistent state with `AM7_DATA_DIR` (see §2a), export the same
  value here so the corpus lands where the container reads it.
- **Top-level `am7/` and `vault/` in the staging dir are pruned and never copied** — so it is safe to
  point `SEED_STAGING` at a dir that also holds a live database (`am7/`) or secrets (`vault/`).
- Colors are **not** seeded here: `ColorUtil` loads `olio/colors.json` from the Objects7 jar classpath.

The design rationale (why volume-copy and not a Dockerfile `COPY`, why the pruning) is in
[`DockerComposeDesign.md`](DockerComposeDesign.md) under "Seeding the Olio corpus".

---

## 3. Read the setup token

The store is bind-mounted, so the host path works directly. **Best form — print the ready-to-paste
setup URL and never handle the bare token:**

```powershell
"https://localhost:9443/#!/setup?token=" + (Get-Content C:\Projects\GitHub\AccountManager7\src\docker-data\am7\store\.setup.token).Trim()
```

Just the token, either from the host or out of the container:

```powershell
Get-Content C:\Projects\GitHub\AccountManager7\src\docker-data\am7\store\.setup.token
docker exec am7test-am7-1 cat /data/am7/store/.setup.token
```

> **Do not write this as `cat "C:/Projects/.../.setup.token"`.** That is a bash idiom with a POSIX
> path: `cat` does not exist in cmd, and cmd's `type` rejects the forward slashes as switch prefixes.
> The command fails and a correctly-minted token looks like it was never created. This actually
> happened on 2026-09-07. `Get-Content` with backslashes works in both PowerShell and (as `type`) cmd.
> The `docker exec` line is the exception — `cat` there runs *inside* the Alpine container, so the
> POSIX path and command are correct.

**If the file is not there**, exactly one of these is true — check in this order:

1. **You used `up -d` and expected to see it in the terminal.** You won't; see the note in §2d. The
   file is on disk regardless.
2. **`.setup.done` exists next to it** → setup already ran on this store, or `entrypoint.sh` *adopted*
   the store as provisioned because it found keystores in `store/.jks` with no token present
   (`entrypoint.sh:124-130`). Either way the DB latch is closed and setup is over; go to sign-in. To
   genuinely start fresh, reset (§7).
3. **`AM7_DATA_DIR` points somewhere else** → the file is under *that* directory, not `./docker-data`.
4. **The container exited during boot** → `docker compose ... ps` / `logs`; a short-token or
   `CORS_ALLOWED_ORIGINS=*` refusal exits *before* supervisord starts.

**Windows note:** `entrypoint.sh` chmods the token `600`, but a Docker Desktop bind mount does not
carry that through — the host copy shows `-rw-r--r--` and is readable by any local user. It is
git-ignored by name (`src/.gitignore:13-16`), so there is no commit risk, but treat the host file as
readable-by-anyone-on-this-box until setup retires it.

Container name is `am7test-am7-1` **because of `-p am7test`**. Under Path B's default project name it
is `src-am7-1`. `am7-pg` has a fixed `container_name`, so it is always `am7-pg`.

The token is 192 bits of entropy and is admin-equivalent until setup completes. It is git-ignored by
name wherever it lands (`src/.gitignore:13-16`). Do not paste it into a commit, an issue, or a log.

**Supplying your own token instead:** set `AM7_SETUP_TOKEN_FILE` to a Docker/K8s **secret path** (not
the value — env *values* are readable via `docker inspect`, `/proc/<pid>/environ` and
`docker compose config`). Tokens shorter than 32 characters are refused at boot.

---

## 4. Initial setup

### ⚠ Choose the admin password deliberately, and write it down

- The admin password is set on **all three** organizations at once.
- Credentials are salted hashes and **cannot be recovered**. If it is lost, the only remedy on a
  disposable stack is a full reset (§7).
- **On the `am7test` stack, use `password`.** Every Playwright helper defaults to it —
  `e2e/helpers/api.js:46`, `:204`, `SHARED_PASSWORD` `:318`, `NOROLE_PASSWORD` `:363`,
  `ADMIN_ROLE_PASSWORD` `:534`. Those helpers need an admin session to *provision* the test users, so
  a different admin password breaks the entire E2E suite, not just admin tests. This already cost a
  full reset once (2026-08-06 → 08-07).
- Minimum length is 8 characters, enforced both client- and server-side.
- If you must deviate, write the value into `src/volatile/` (git-ignored) **before** running setup.

### 4a. Browser path (recommended)

Open, with the token in the URL so the form pre-fills and the current server URLs are released for
prefill:

```
https://localhost:9443/#!/setup?token=<TOKEN>
```

Accept the self-signed cert warning. (Plain `https://localhost:9443` also works — the router probes
`GET /rest/setup/state`, sees `initialized:false` and routes itself to `/setup` — but then you must
paste the token into the **Setup Token** field by hand; it is a required field.)

The form collects, in one step:

| Section | Notes |
|---|---|
| Administrator Password + confirm | required, ≥8 chars, applied to `/System`, `/Development`, `/Public` |
| Setup Token | required; pre-filled from `?token=` |
| Initial user (name, password, organization) | optional; org is **`/Public` or `/Development` only** — `/System` is hard-rejected at two layers, because a `/System` user inherits `AccountUsers` CRU on every shared library, including the `/Library/Connections` records that hold global API keys |
| Six media/AI server URLs | optional (`sd`, `face`, `tag`, `voice.tts`, `voice.stt`, `embedding`); blank leaves the boot value alone |
| Chat LLM (type, server URL, default model) | optional (2026-11-28); seeds the shared chat library (`/Library/Connections` "Local Ollama" + `/Library/ChatConfigs` templates + prompt libraries) for `/Public` and, when an initial user is created, that user's org — so chat / PictureBook / ChapBook work without anyone finding the chat-config list's wizard. Types are `ollama`, `openai_compat` (LiteLLM, vLLM, llama.cpp server), `openai` — only real `LLMServiceEnumType` values. URL and model both blank = skipped. `SetupUtil.applyInitialChatLibrary`; a failure is a warning, never blocks setup |
| Features | starting UX feature profile (default minimal) |

Submit → toast `Setup complete` → a **results screen**: warnings, which orgs got a chat library, and the
service status report (`SetupUtil.postSetupSystemCheck` — the same report `GET /rest/system/check` gives an
administrator: deployment checks with URLs, plus the `/System` and seeded orgs' connections, each probed).
Services still loading their models show as unreachable there; recheck later under Service Status.
**Continue to sign-in** → `/sig`. Log in as `admin` against `/Development`.

### 4b. curl path (scripted / headless)

**Windows caveat:** `curl` on Windows uses the schannel TLS backend and loops on renegotiation
against nginx's self-signed cert, returning `HTTP 000`. So the `curl` form below is **for WSL**, not
Git Bash and not cmd. Use the IPv4 literal `127.0.0.1` — Docker publishes IPv4-only and `localhost`
resolves to `::1` first.

**bash — run in WSL:**

```bash
TOKEN=$(cat /mnt/c/Projects/GitHub/AccountManager7/src/docker-data/am7/store/.setup.token)

curl -k -X POST https://127.0.0.1:9443/AccountManagerService7/rest/setup/ \
  -H 'Content-Type: application/json' \
  -H "X-AM7-Setup-Token: $TOKEN" \
  -d '{"credential":"cGFzc3dvcmQ="}'        # base64 of `password`
```

**PowerShell equivalent**, if you would rather not leave Windows. `Invoke-RestMethod` has no
`-SkipCertificateCheck` in Windows PowerShell 5.1, so the self-signed cert has to be waved through on
the `ServicePointManager` — which is process-wide, so use a throwaway shell for it:

```powershell
Add-Type "using System.Net;using System.Security.Cryptography.X509Certificates;public class TrustAll:ICertificatePolicy{public bool CheckValidationResult(ServicePoint s,X509Certificate c,WebRequest r,int p){return true;}}"
[System.Net.ServicePointManager]::CertificatePolicy = New-Object TrustAll

$Token = (Get-Content C:\Projects\GitHub\AccountManager7\src\docker-data\am7\store\.setup.token).Trim()
$Body  = '{"credential":"cGFzc3dvcmQ="}'      # base64 of `password`
Invoke-RestMethod -Method Post -Uri https://127.0.0.1:9443/AccountManagerService7/rest/setup/ `
  -ContentType 'application/json' -Headers @{ 'X-AM7-Setup-Token' = $Token } -Body $Body
```

Full wire contract (`Setup.java:145-159`) — everything except `credential` is optional:

```json
{
  "credential": "<base64 admin password>",
  "initialUser": { "name": "...", "credential": "<base64>", "organization": "/Public" },
  "servers": { "sd": "...", "face": "...", "tag": "...",
               "voice.tts": "...", "voice.stt": "...", "embedding": "..." }
}
```

- `200` → `{"ok":true,"initialUser":"name"|null,"warnings":[...]}`
- `400` → malformed body / bad base64 / password too short / bad user name / bad organization
- `404` → **`{"ok":false}` and nothing else.** Already-latched, wrong token and missing token all
  return a byte-identical 404 *by design*, so the endpoint is not an oracle. They are logged
  distinguishably server-side — `docker logs` is where you find out which one it was.

The legacy record-shaped body
(`{"schema":"auth.credential","credential":"<base64>","type":"hashed_password"}`) still bootstraps;
only `credential` is read from it.

Base64 here is **transport encoding, not encryption** — same convention as `/rest/login`. TLS is the
only protection.

### 4c. Why setup is gated this way

`POST /rest/setup/` carries no `@RolesAllowed` and cannot: it exists to create the very first
credential, so at the moment it must work there is no user and no role to authorize against. It is
gated by two independent mechanisms instead (`Setup.java:39-64`):

1. **A DB-resident latch** (`SetupUtil.isSetupComplete()`) — the real security boundary. It is
   marker-first, so an already-configured deployment stays closed even in the "orphan state" where
   `/data/am7` was lost but the database is intact.
2. **The one-shot filesystem token**, constant-time compared (both sides SHA-256'd, so length does
   not leak).

There is deliberately **no hard lockout**: a valid token is always accepted immediately, whatever the
failure count. Repeated bad tokens only escalate a log-suppression window, and rotating the token
file resets even that. A lockout would be a remote, unauthenticated denial-of-provisioning.

### 4d. What setup actually did

On success: real `HASHED_PASSWORD` admin credentials in all three orgs; the optional initial user
(holding only `AccountUsers` + `Requesters`, unable to authenticate to `/System`); any supplied
`system.connection` records; org vault + ISO 42001 role provisioning via the same method the boot
listener uses, so no restart is needed; `.setup.token` **deleted**; `.setup.done` written.

That sentinel is what stops `entrypoint.sh` minting and advertising a token on later boots. Verified
2026-08-05: after a container restart the latch held closed (`/state` → `initialized:true`,
`POST` → identical 404s) with zero `FIRST-RUN` log lines.

---

## 5. Verify the install

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src

# 1. all three processes up, container not restart-looping
docker compose -p am7test -f docker-compose.test.yml ps

# 2. setup is latched closed -- expect {"initialized":true}
#    (needs the TrustAll policy from 4b; or just open the URL in a browser)
Invoke-RestMethod https://127.0.0.1:9443/AccountManagerService7/rest/setup/state

# 3. admin login returns `true` (NOT `false`)
Invoke-RestMethod -Method Post -Uri https://127.0.0.1:9443/AccountManagerService7/rest/login `
  -ContentType 'application/json' `
  -Body '{"schema":"auth.credential","organizationPath":"/Development","name":"admin","credential":"cGFzc3dvcmQ=","type":"hashed_password"}'

# 4. schema really got created -- expect ~132
docker exec am7-pg psql -U am7user -d am72db -c "select count(*) from information_schema.tables where table_name like 'a7\_%';"

# 5. UI loads
#    browser: https://localhost:9443  -> sign-in page
```

Steps 2 and 3 are the only ones needing the self-signed-cert workaround. If you would rather skip it,
step 2 is just a URL you can open in the browser, and step 3 is proven by actually signing in at
step 5 — which is the stronger test anyway.

A `false` from step 3 with a `200` means the credential is not what you think it is — re-check the
base64. A `404` from step 3 means you dropped the `/AccountManagerService7` prefix.

---

## 6. Path B — canonical stack (external Postgres, port 8443)

`docker-compose.yml` defines **no** database. Run pgvector yourself, then point the app at it via
`host.docker.internal` (the compose file adds an `extra_hosts` mapping so this resolves on Linux
hosts too).

```powershell
docker run -d --name am7-pg-ext -p 15433:5432 `
  -e POSTGRES_DB=am72db -e POSTGRES_USER=am7user -e POSTGRES_PASSWORD=password `
  pgvector/pgvector:0.8.6-pg18-trixie

Set-Location C:\Projects\GitHub\AccountManager7\src
$env:DB_HOST = "host.docker.internal"
$env:DB_PORT = "15433"
docker compose up --build -d
```

(Backtick is PowerShell's line-continuation character, not `\`.)

Then §3–§5 with `8443` in place of `9443` and container name `src-am7-1`.

Differences from Path A that will bite:

- **This Postgres is stock — it has none of the AM7 tuning.** Path A *builds* `am7-pg` from
  `docker/postgres/Dockerfile` with the tuning baked in; the `docker run` above is the plain pgvector
  base image on server defaults (notably `max_connections=100`, below the JDBC pool's
  `maxActive="150"`). Add `-c` flags if you need the tuning — `setup/dockerNotes.txt` §1 carries the
  current flag list and the `--shm-size` rationale. Keep the tag pinned: an untagged
  `pgvector/pgvector` floats across PG majors, and a data directory initialized by one major will not
  start under another. Also note the pg18 base's own `PGDATA` is `/var/lib/postgresql/18/docker`, not
  the pg17-era `/var/lib/postgresql/data` — irrelevant for the anonymous volume above, but it decides
  where the data lands the moment you bind-mount it.
- **State lives in named volumes** (`am7-data`, `am7-certs`), not a host directory. `docker compose
  down -v` destroys them. Reset is `docker volume rm`, not `rm -rf`.
- **`8443` collides with a local Eclipse Tomcat.** Stop one or the other.
- **`SD_SERVER` default is wrong in this file.** `docker-compose.yml:21` says
  `http://192.168.1.42:7801`, but `.42` is the Ollama LLM host; the SD/Swarm host is
  `192.168.1.39:7801` (correct in `entrypoint.sh:20` and `docker-compose.test.yml:71`). Logged as
  audit item 1 in `DockerComposeDesign.md`; **not fixed here** — this file documents, it doesn't
  change config. Override `SD_SERVER` explicitly if you use Path B for SD work — the container can
  reach the SD host (§0), so a wrong value is the only thing in the way.
- The comment at `docker-compose.yml:12-13` suggests Postgres on `15432`; the command above uses
  `15433` to stay clear of a dev Postgres.

---

## 7. Day-2 operations

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src

# A PowerShell function, not a bash string variable -- `$C logs -f am7` does NOT work in PowerShell
# (a string variable in command position is not re-parsed as a command).
function dc { docker compose -p am7test -f docker-compose.test.yml @args }

dc logs -f am7            # app logs (log4j console appender -> docker logs)
dc ps                     # process/health status
dc restart am7            # bounce the app (re-renders web.xml from the template!)
dc down                   # stop; data KEPT (.\docker-data + the am7test_am7-test-pg volume)
dc up -d                  # start again

docker exec -it am7test-am7-1 bash
psql -h localhost -p 15433 -U am7user -d am72db      # password: password
```

### Full reset (fresh install again)

Disposable stack only. **This is not a schema `-Dreset`** — that is forbidden project-wide. This
destroys a throwaway container plus its bind-mounted directory and its Postgres volume.

Since 2026-10-10 the **database is in the named volume `am7test_am7-test-pg`, not `docker-data/pg`**:
a Docker Desktop for Windows bind mount is served over 9p and Postgres PANICs on WAL writes under
load (`PANIC: could not write to file "pg_wal/xlogtemp.NN": Interrupted system call`, followed by
6-8 minute crash recoveries — hit twice during the 2026-10-10 Playwright full gate).

**Since 2026-10-23 that volume is `external`.** On 2026-10-23 the volume was found missing at boot
(cause not determined); compose silently created an empty one, so the stack came up with a fresh
`/System` and no admin password while `docker-data/am7/store/.setup.done` still said "configured". The
console reported setup complete, the UI routed to `/setup`, and setup could not be finished because no
token is minted while `.setup.done` exists. Everything written between 2026-10-10 and 2026-10-23 was
lost. Now:
- compose **refuses** to start without the volume (`external volume "am7test_am7-test-pg" not found`)
  and `down -v` **does not** remove it;
- `am7-docker-up.bat`/`.sh` create it, but **only** when the store has no `.setup.done` (a genuine first
  run). With `.setup.done` present they stop with restore instructions instead;
- Service7 logs `**** SETUP STATE MISMATCH` at boot if `.setup.done` exists but the DB has no setup
  marker and no admin credential.

`docker-data/pg` is the pre-migration cluster (clean shutdown 2026-10-10 17:09Z) and was used to
re-seed the volume on 2026-10-23. It is the only backup of that state — **do not delete it.**

**Scripted (2026-11-26): `am7-docker-down.bat` / `am7-docker-down.sh`.** With no flags it removes the
am7test containers and network and keeps all data. `--reset` also removes `am7test_am7-test-pg`, the
Langfuse volumes, the containers' anonymous volumes and all of `docker-data` (including `docker-data/pg`
if present; the confirmation lists it), after you type `RESET`. `am7test_ollama-models` is kept unless
you pass `--with-models`. `--dry-run` prints the steps without running them, and `--yes` skips the
prompt. Deleting the am7test group in Docker Desktop, or running `down -v`, plus clearing `docker-data`
is **not** a reset: the external DB volume survives, and you get the orphan state, with a fresh setup
token, `/rest/setup/state` reporting `initialized:true`, and the UI going straight to sign-in.

**`am7-docker-up` now refuses to start in that state.** When it creates the DB volume, it writes the
volume's `CreatedAt` to `docker-data/.pg-volume`. It also writes that file whenever the volume sits next
to a configured store (`.setup.done`). If the store is fresh and the volume's `CreatedAt` does not match
the marker (or there is no marker), the volume belongs to an earlier install, and the script stops before
starting containers, pointing to `am7-docker-down --reset`. A first run whose setup is not finished yet
still passes, because the marker matches. If the script stops on a volume you know belongs to this
store (for example, a first run started before this check existed), set `AM7_REUSE_PG_VOLUME=1` for one
run to record the pairing.

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src
docker compose -p am7test -f docker-compose.test.yml down

# keep the old state rather than deleting it; docker-data* is git-ignored
Move-Item docker-data ("docker-data.reset-" + (Get-Date -Format yyyyMMdd))
# the DB volume has to go with it (keystores and DB org records are a matched pair, see below);
# it is external, so this is the ONLY way it is removed
docker volume rm am7test_am7-test-pg

.\am7-docker-up.bat         # recreates the volume (no .setup.done any more), then §3 and §4 again
# or, with raw compose:  docker volume create am7test_am7-test-pg; docker compose ... up -d
```

To discard everything instead of keeping the host dir: `down -v` (removes the `ollama-models` and
Langfuse volumes when those profiles are active, but **not** the external DB volume), then
`docker volume rm am7test_am7-test-pg` and `Remove-Item docker-data -Recurse -Force` (not `rm -rf`).

### Recovery: the browser shows `/setup` but the console says setup is complete

That is the DB/store mismatch above: check `GET /AccountManagerService7/rest/setup/state` (port 9443)
and the boot log for `SETUP STATE MISMATCH`. Do **not** delete `.setup.done` to get a token. That
would provision new orgs whose keys collide with the old keystores. Restore the DB instead, with
`am7-pg` and `am7` stopped:

```powershell
docker run --rm -v am7test_am7-test-pg:/to -v "C:/Projects/GitHub/AccountManager7/src/docker-data/pg:/from:ro" alpine `
  sh -c "find /to -mindepth 1 -delete && cp -a /from/. /to/ && chown -R 999:999 /to && chmod 700 /to"
docker start am7-pg; docker start am7test-am7-1
```

(`999` is the `postgres` uid in the `am7-pg` image; check with `docker run --rm --entrypoint id am7-pg:latest postgres`.)
Substitute a newer backup for `docker-data/pg` if you have one.

Omit `--build` on the restart if the source tree is mid-change and you want the current image.

**Never delete `docker-data/am7` while keeping the `am7-test-pg` volume (or vice versa).** The org
keystores under `store/.jks/{orgId}` and `store/.vault/{orgId}` and the DB org records are a
**matched pair**. Keeping one without the other produces the orphan state: `Organization already
exists` + `Failed to initialize key stores` + `Organizations are not configured`.

### Update the UI without rebuilding the image

The image bakes a `vite build` snapshot, so frontend edits made afterward are not served. `vite
preview` serves from disk, so a copy is picked up immediately with no restart:

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src\AccountManagerUx752
npx vite build
docker cp .\dist\. am7test-am7-1:/opt/ux752/dist/
```

The `docker cp` destination stays POSIX — it is a path *inside* the container.

### Rebuild after a backend change

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src
docker compose -p am7test -f docker-compose.test.yml up --build -d
```

Editing an ISO model JSON or the facade additionally requires `mvn -o -pl AccountManagerISO42001
install -DskipTests` first if you are on the `PREBUILT=1` path.

---

## 8. Configuration: what is runtime-changeable and what is boot-pinned

**DB-backed / runtime-configurable** — the six media/AI server URLs. They are `/System`-global
`system.connection` records (deployment-global, *not* per-org) resolved through `ServerConfigUtil`.
After setup, edit them at `#!/list/system.connection` in the UI, or with Console7:

```
-serverConfig -list
-serverConfig -serverConfigName sd -serverConfigUrl http://host:7801
```

Names are exactly `sd`, `face`, `tag`, `voice.tts`, `voice.stt`, `embedding`
(`ServerConfigUtil.java:49-57`). A DB record beats the `web.xml` boot value — proven 2026-08-05, when
a regenerated `web.xml` still carried `http://192.168.1.42:8123` while the running WAR resolved the
DB-configured value.

**Boot-pinned — never DB-backed.** Anything consumed before `IOSystem.open()`: `store.path`,
`database.*`, CORS origins; plus values that must stay consistent with persisted data, notably
`embedding.type` / `embedding.dimensions` (the vector column is one fixed width and stored vectors
carry no model provenance, so repointing the embedding server invalidates existing vectors).

**Env vars → `web.xml` context-params** (all substituted by `entrypoint.sh`, defaults in
`docker-compose.test.yml` / `entrypoint.sh`):

| Env | Param | Notes |
|---|---|---|
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USER` / `DB_PASSWORD` | `context.xml` datasource | Path A hardwires these to the `am7-pg` service |
| `CORS_ALLOWED_ORIGINS` | `cors.allowed.origins` | must include the exact origin the browser uses; `*` refused at boot |
| `SD_SERVER`, `FACE_SERVER`, `TAG_SERVER`, `VOICE_TTS_SERVER`, `VOICE_STT_SERVER`, `EMBEDDING_SERVER` | `*.server` | boot **defaults** only — the DB records win once set |
| `SD_DEFAULT_MODEL` | `sd.default.model` | fallback checkpoint; a wrong name returns an *empty image list*, not an error, so leave blank rather than guess |
| `HTTP_READ_TIMEOUT` | `http.read.timeout` | seconds; blank = 1200s code default |
| `TASK_SERVER`, `TASK_API_KEY` | `task.server`, `task.api.key` | `task.poll.remote=false`, feature dormant |
| `STORE_PATH`, `DATAGEN_PATH`, `VAULT_PATH`, `VAULT_CREDENTIAL_PATH`, `SESSION_STORE_PATH` | paths | all default under `/data/am7`; don't move them off the mount |

Params with **no** env placeholder (change `docker/web.xml.template` and rebuild):
`llm.ollama.unload`, `embedding.dimensions`, `vector.enabled`, `database.dropColumns`,
`database.repairColumnTypes`. (`picturebook.v2` was listed here until 2026-10-07; the flag and
`PbFeatureFlag.java` were deleted by the W-series — graph recording is now unconditional — and the
param no longer exists in `web.xml.template`.)

**LLM connections are not env-configured at all.** There is no LLM server context-param; chat/LLM
endpoints are `system.connection` records created in the app (model name corrected 2026-10-07 — it was
never `olio.llm.connection`; see `ConnectionRefactorPlan.md` "Status 2026-10-07").

### Storage map — what must persist

| Path A host path | Container path | Holds |
|---|---|---|
| **external** named volume `am7test_am7-test-pg` (was `docker-data/pg` until 2026-10-10 — 9p bind mount PANICs Postgres; external since 2026-10-23, see §7) | `/var/lib/postgresql/data` | the database |
| `docker-data/am7` | `/data/am7` | **org keystores** (`store/.jks/{orgId}`, `store/.vault/{orgId}`), `store/.streams`, `datagen/`, `sessions/`, setup sentinels |
| `docker-data/certs` | `/etc/am7/certs` | the self-signed TLS pair nginx + Tomcat share |

Gotcha: the keystores live under **`STORE_PATH`**, *not* under the `VAULT_PATH` dir
(`/data/am7/vault`, which stays empty despite its name).

`datagen/` is the one entry the app does **not** create for you — it is the external Olio corpus,
staged host-side by `assemble-seed.sh` before you generate characters (§2e).

---

## 9. Playwright E2E against this stack

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src\AccountManagerUx752
$env:PLAYWRIGHT_BASE_URL = "https://127.0.0.1:9443"
npx playwright test --workers=1 --project=chromium
```

`$env:PLAYWRIGHT_BASE_URL` persists for the rest of that shell session — clear it with
`Remove-Item Env:\PLAYWRIGHT_BASE_URL` before running against a local Vite dev server on `8899`, or
the `webServer` block stays suppressed and the run silently targets Docker.

Setting `PLAYWRIGHT_BASE_URL` omits the `webServer` block, so no Vite dev server starts on `8899`.
Four things must all be true or tests fail in ways that look like application bugs:

1. **`127.0.0.1`, not `localhost`.** Docker publishes IPv4-only; Chromium tries `::1` first and
   `page.goto` times out after 30s with a blank screenshot. Alternatively map it in launch args:
   `args: ['--host-resolver-rules=MAP localhost 127.0.0.1']`.
2. **CORS must list that exact origin.** Chrome 103+ sends `Origin` on same-origin POSTs and Tomcat's
   `CorsFilter` 403s anything unlisted — which empties every list view while GETs still work.
   `https://127.0.0.1:9443` is already in the Path A default. After adding an origin you must
   `up -d` again — **`restart` does not re-read the compose file.**
3. **Stub the WebSocket.** nginx doesn't forward the session cookie on the WS upgrade, so Tomcat
   closes it; 1000ms later `pageClient.js reconnect()` calls `forceLogin()` and redirects to
   `#!/sig`. Call `page.addInitScript()` **before** `page.goto()` with a `window.WebSocket` stub that
   fires `onopen` and never `onclose` — canonical pattern in `loginAsSharedUser()`.
4. **`dist` must be current** — see §7.

Port matters for `applicationPath` (`core/config.js:18-21`): port `8899` maps to the absolute
`https://localhost:8443`; **any other port, including 9443, uses the relative
`/AccountManagerService7`** — which is what nginx wants.

### Vite-source specs: the `chromium-vite` project and the 8898 dev server ("Path C")

Twenty-three specs `import('/src/...')` inside `page.evaluate` (`rg -l "import\(['\"]/src/" e2e/*.spec.js`).
The baked `dist` has no `/src/`, so they can only run against a Vite dev server — and not the usual
8899 one when the target is Docker, because of the `config.js` port rule above (a page on 8899 talks
to the local Tomcat on 8443, not the stack under test). `playwright.config.js` therefore splits them
into a `chromium-vite` project whose `baseURL` is `https://127.0.0.1:8898` whenever `PLAYWRIGHT_BASE_URL`
is set (`PLAYWRIGHT_VITE_URL` overrides; with `PLAYWRIGHT_BASE_URL` unset both projects use 8899), and
`testIgnore`s them in `chromium`. Start that second server before the run — it proxies to the stack:

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src\AccountManagerUx752
$env:AM7_BACKEND = "https://127.0.0.1:9443"; npx vite --port 8898
```

`https://localhost:8898` and `https://127.0.0.1:8898` are in the Path A CORS default and in
`am7-docker-up.bat`/`.sh` (added 2026-10-10). The gate's bare `npx playwright test` then covers both
projects; `--project=chromium` alone silently skips the 23. Verified 2026-10-10: `charGallery`,
`sdConfigLandscapePersist` (`chromium-vite`, 8898→9443) and `breadcrumbNav` (`chromium`, 9443) in one
run, `8 passed (51.9s)`.

**Never test as `admin`.** Use `ensureSharedTestUser()` / `ensureIso42001TestUser()` from
`e2e/helpers/api.js`. Admin is only ever used to *provision* those users.

---

## 10. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `exec /usr/local/bin/entrypoint.sh: no such file or directory` | CRLF shebang — the kernel is reporting interpreter `/bin/bash\r` missing | rebuild (Dockerfile strips CR); check `core.autocrlf` |
| Container restart-loops with `SAXParseException` | malformed rendered XML — an env value containing `"`/`<`/`>`/`&` corrupts `envsubst` output | quote/clean the env value (escaping is a known unaddressed follow-up) |
| `entrypoint.sh: refusing CORS_ALLOWED_ORIGINS containing '*'` | wildcard origin + `cors.support.credentials=true` | list explicit origins |
| Every REST request returns 500 | `NoClassDefFoundError: BouncyCastleProvider` during `IOSystem.open` — it's an `Error`, so it slips past `catch(Exception)` and only appears in Tomcat's JULI `localhost.<date>.log` | the Dockerfile already supplies `bcprov` into `WEB-INF/lib`; if you changed that, restore it |
| "No setup token" after `up --build -d` | `-d` detaches, so the `FIRST-RUN SETUP REQUIRED` banner only reaches the container log — and the token value is never printed anywhere by design | the file is there: read `docker-data/am7/store/.setup.token` (§3). Confirm with `logs am7 \| grep FIRST-RUN` |
| `POST /rest/setup/` → 404 | latched **or** bad token **or** no token — identical by design | `docker logs` distinguishes them |
| Setup page never appears; UI goes to sign-in | latch already closed, or `/rest/setup/state` unreachable | check `GET .../rest/setup/state`; a `true` answer is cached in `sessionStorage` under `am7.setupComplete` |
| `HTTP 000` from Windows `curl` | schannel TLS renegotiation loop vs the self-signed cert | use a browser or WSL |
| `Blocked request. This host is not allowed.` | Vite preview rejecting a real domain name in `Host` | already handled — nginx pins upstream `Host` to `localhost:8899` |
| `Organization already exists` + `Failed to initialize key stores` | orphan state: `/data/am7` lost, DB intact | restore the keystores or reset both together (§7) |
| Long SD render / extraction aborts around 60 min with a bare 504 | `nginx.conf` caps `/AccountManagerService7/` at **3600s** (raised from 900s on 2026-09-13); Tomcat keeps working and logs nothing | use the async job layer (`?async=true` + `GET /rest/job/{jobId}`, see `PictureBookAsyncJobDesign.md`) rather than raising the cap again |
| SD/LLM calls silently do nothing | **Not** a LAN-routing problem — Docker reaches `192.168.1.x` (§0). Check the `*_SERVER` values actually configured (`SD_SERVER` in `docker-compose.yml` defaults to `.39:7801` since 2026-10-07) | fix the config; verify reachability with the `docker exec ... curl` one-liner in §0 |
| Tomcat download 404s during build | `dlcdn.apache.org` only serves the current patch release; `TOMCAT_VERSION=11.0.25` (`Dockerfile:71`) will eventually be superseded | bump `TOMCAT_VERSION`. Do **not** add `curl -k` — that would MITM-expose the Tomcat binary |
| Rolling log files not where you expect | `log4j2.xml` resolves `log-path` to `${sys:log.dir}`, falling back to `${catalina.base}/logs` (the Windows hardcode was removed 2026-10-07) | look under Tomcat's `logs/`; app logs also reach `docker logs` via the console appender |
| `npm ci` / `EUSAGE` if you edit the Dockerfile | committed `package-lock.json` is out of sync with `package.json` | the Dockerfile uses `npm install` on purpose; regenerating the lock file is an open follow-up |

---

## 11. Provenance — what is verified how

- **Read directly from current source** (this session): every path, port, env var, container name,
  URL prefix, file location, token mechanic, setup wire contract and password rule above.
- **Verified by actual runs** recorded in `DockerComposeDesign.md`: Path B end-to-end 2026-07-15
  (132 tables created, nginx GET/POST/JAAS through the double-TLS hop, key persistence across
  container recreation, and the orphan-state failure mode reproduced deliberately); Path A
  end-to-end 2026-08-05 (first-run setup from a genuine 3-org/0-credential state, admin login
  confirmed with a wrong-password negative control, initial user restricted out of `/System`, all six
  `system.connection` records written, latch confirmed held across a restart).
- **Not re-run for this document.** No container was built or started while writing it. The two
  shipped-config defects it originally called out (`SD_SERVER` host in `docker-compose.yml`, nginx
  900s vs the 1200s app default) have since been fixed (`.39:7801` on 2026-10-07; 3600s on 2026-09-13).
- **§12 (`llmproxy` profile) is different:** that profile was **actually run for the first time on
  2026-09-14**, and §12 plus the measurements in `LiteLLMLangfuseIntegrationDesign.md` §6 come from
  that run — including the LAN reachability numbers that retire the old §0 "hard constraint".
  Measured in that same run and reported in §12: with `langfuse-minio` and `langfuse-redis` stopped a
  traced call did **not** appear in Langfuse, and after restarting both the same call landed on poll
  attempt 2 (so neither is padding); and after LiteLLM was pointed at `litellmdb`, `POST /login`
  returned `303 → /ui?login=success` with a `proxy_admin` token while a wrong password 401'd. The
  AM7-side configuration values in §12.4 (`dialect`, `serverUrl` forms, timeout ordering, alias
  constraints, the `name`-in-PATCH rule) were read from current source — `ChatUtil.resolveServiceType`,
  `Chat.getServiceUrl` (`Chat.java:4509-4522`), `connectionModel.json`, `litellm/config.yaml`, `docker-compose.test.yml`,
  `core/model.js`.
- **The `am7-docker-up.bat` flag behaviour in §12.2** (`--llmproxy`, `--llmproxy-only`, `--app-only`,
  the rejected combination, the automatic `--env-file`) was implemented and **run** by the author of
  that change, not re-tested while writing this section: `--llmproxy-only` measured 8 containers up
  with `am7test-am7-1` **not** running and a proxied chat completion traced end-to-end; `--app-only`
  measured all sidecars exited with `am7` + `am7-pg` still running, exit 0.

---

## 12. Optional LLM-proxy stack — the `llmproxy` profile (LiteLLM + Langfuse)

Opt-in sidecars in the **same** `docker-compose.test.yml`, behind compose profile **`llmproxy`**:
`litellm` (an OpenAI-compatible proxy in front of the LAN Ollama / Azure) plus **Langfuse v4**
(tracing). Two things it buys you: a **single queue** in front of the one physical GPU, and a
**trace of every LLM call** with prompt, completion, latency and token counts.

**Nothing in this profile starts with the default stack**, and the `am7` service deliberately has no
`depends_on` on it — so a `chatConfig` pointing at `http://litellm:4000` **fails closed** when the
profile is down. That is intended: it never silently half-works.

This section is the **how**. The **why** — why the concurrency cap is the whole point, why the image
is digest-pinned, why the timeout ladder is ordered the way it is — lives in
[`LiteLLMLangfuseIntegrationDesign.md`](LiteLLMLangfuseIntegrationDesign.md) §6, along with the
measurements behind it.

First time through, read in order: **12.1** what you are starting → **12.2** start it → **12.3**
prove it works → **12.4** point AM7 at it → **12.5** read the metrics → **12.6** when it misbehaves.
**12.7** is the checklist for bumping the litellm image — mandatory before trusting a new one.

### 12.1 What the seven containers are for — and the eighth database

`--profile llmproxy` adds **seven** containers. None replaces anything in the default stack; they all
sit alongside it, and all are named `am7test-<service>-1`.

| Service | Role | Why it is there |
|---|---|---|
| `litellm` | **The proxy itself.** Single ingress for chat completions; enforces the per-model concurrency cap; emits Langfuse traces. | This is the actual feature — the other six exist to support tracing. |
| `langfuse-web` | Langfuse UI + public API (`/api/public/*`). | Where you read traces (host port 3001). |
| `langfuse-worker` | Drains the ingestion queue into Clickhouse. | **Not optional.** Without it the API accepts events (HTTP 202) and the UI stays **permanently empty** — which looks exactly like "tracing is broken". |
| `langfuse-clickhouse` | Columnar store holding the traces/observations themselves. | Langfuse v3+ moved trace storage off Postgres. `langfuse-web` **refuses to start** if its Clickhouse migrations fail. |
| `langfuse-db` (Postgres) | Langfuse **metadata only** — orgs, projects, API keys, users. | Not where traces live. Separate from AM7's `am7-pg`. |
| `langfuse-redis` | Queue between the ingestion API and the worker. | Measured required — see below. |
| `langfuse-minio` | S3-compatible blob store for raw ingestion events and media. | Measured required — see below. Publishes no host port. |

**All seven are OFF by default.** They start only when you ask for the profile — `--profile llmproxy`
(12.2) or `am7-docker-up.bat --llmproxy`. Nothing in the default stack pulls them in. If you have
been running with them and want the resources back, **`am7-docker-up.bat --app-only`** stops them
while leaving the app and `am7-pg` up; because it uses `stop` rather than `down`, the containers and
their data stay in place and a later `--llmproxy` restarts them in seconds.

**Six of these are simply what Langfuse v4 *is*.** v4 is a six-service deployment; that weight is the
direct cost of running the current supported major ("latest stable", chosen deliberately). There is
no supported way to run v4 with fewer parts.

**None of them is padding — measured 2026-09-14.** With `langfuse-minio` and `langfuse-redis`
**stopped**, a traced call did **not** appear in Langfuse at all. After restarting both, the same
call landed on **poll attempt 2**. The blob store and the queue are on the live ingestion path, not
decoration.

**The lighter alternative, stated honestly.** **Langfuse v2 was two containers** (web + Postgres) and
is sufficient for the Tier-A tracing this stack actually uses; it would also let LiteLLM drop the
`LANGFUSE_MIGRATION_V4_WRITE_MODE=dual` workaround (12.6). The trade is running a superseded major.
This is a **standing option, not a recommendation** — raise it if the seven-container footprint
becomes a problem on this workstation.

**The eighth thing is a database, not a container.** `litellm` also uses **`litellmdb`**, created
inside the **existing `am7-pg` container** — no new container, and deliberately its own database
rather than a schema inside `am72db`, so LiteLLM's Prisma migrations can never touch the AM7 schema.
It backs the **LiteLLM admin UI, virtual keys and spend tracking** only. Without `DATABASE_URL` the
proxy path (completions, model list, the queue) still works perfectly, but **every admin-UI request
500s with `Not connected to DB!`** — that was the state until 2026-09-14 and is the answer to "I
can't log in to the proxy web page" (12.5).

`litellmdb` is created by `docker/postgres/initdb.d/10-litellm-db.sh`, which the Postgres entrypoint
runs **only on a fresh PGDATA**. On an already-provisioned cluster create it once by hand —
non-destructive, and it touches nothing in `am72db`:

```powershell
docker exec am7-pg psql -U am7user -d postgres -c "CREATE DATABASE litellmdb"
```

### 12.2 Bring up and tear down

```powershell
Set-Location C:\Projects\GitHub\AccountManager7\src

# Same helper as §7, plus the profile and env file. A PowerShell FUNCTION, not a string variable.
function dcp { docker compose -p am7test -f docker-compose.test.yml --env-file .\volatile\llmproxy.env --profile llmproxy @args }

dcp up -d                    # start the default stack AND the seven proxy containers
dcp ps                       # health of all of them
dcp logs -f litellm          # proxy log: upstream errors, Langfuse callback errors
dcp logs -f langfuse-worker  # ingestion log: why traces are or aren't landing
```

Git Bash equivalent:

```bash
cd C:\Projects\GitHub\AccountManager7\src
docker compose -p am7test -f docker-compose.test.yml \
  --env-file ./volatile/llmproxy.env --profile llmproxy up -d
```

`src/volatile/llmproxy.env` is git-ignored (root `.gitignore` `volatile*`) and carries the runtime
secrets/values. `src/litellm/config.yaml` is committed and secret-free — every credential is an
`os.environ/<VAR>` reference.

> **`--env-file` feeds docker-compose *interpolation only*.** It puts nothing inside a container. A
> variable litellm's own process must see has to **also** appear in the service's `environment:`
> block. That is why `OLLAMA_API_BASE` is declared there; without it litellm silently fell back to
> `localhost:11434` on the first-ever run of this profile.

> **Omitting `--env-file` no longer does so silently.** Compose still starts on the committed
> throwaway defaults, but the `litellm` entrypoint now **announces** it: a `[am7] WARNING:` banner in
> `dcp logs litellm` naming each credential that is a committed well-known value. And if
> **litellm's** port is published anywhere other than loopback while those defaults are in use, it
> **refuses to start** (`[am7] FATAL`, exit 1). Note that is a restart loop, not a failed `up` —
> `docker compose up -d` still returns 0, so read `dcp logs litellm`.
>
> **It guards the LiteLLM admin surface only — NOT Langfuse.** Langfuse has its own
> `LANGFUSE_BIND_HOST` (default `127.0.0.1`), no assertion, and widening `LLMPROXY_BIND_HOST` does
> not touch it. See 12.5.

#### Bring-up via the dev script

`src/am7-docker-up.bat` (introduced in §2a) knows about the profile, so you do not have to remember
the compose incantation. Flags are **combinable and order-independent**; `--help` / `-h` / `/?`
prints usage.

| Command | Starts | Sidecars |
|---|---|---|
| `am7-docker-up.bat` | app + `am7-pg` | **not started** (default) |
| `am7-docker-up.bat --llmproxy` | app + `am7-pg` + all seven sidecars | started |
| `am7-docker-up.bat --llmproxy-only` | **only** the proxy/observability stack — no app, no build, no Olio seed staging | started |
| `am7-docker-up.bat --app-only` | **only** app + `am7-pg` | **stopped** (reclaims the overhead; also stops `ollama`/`ollama-init`) |
| `am7-docker-up.bat --ollama` | app + `am7-pg` **+ `ollama` + `ollama-init`** — no LiteLLM/Langfuse (add `--llmproxy` for those) — see §13 | started |
| `am7-docker-up.bat --ollama --llmproxy` | app + `am7-pg` + all seven sidecars + `ollama` + `ollama-init` | started |
| `am7-docker-up.bat --llmproxy-only --ollama` | proxy/observability stack + the Ollama container, no app | started |

- **`--llmproxy-only`** names `litellm langfuse-web langfuse-worker` explicitly and lets compose pull
  in each one's `depends_on`, which drags along `am7-pg` (it hosts `litellmdb`), `langfuse-db`,
  `langfuse-clickhouse`, `langfuse-minio` and `langfuse-redis`. `langfuse-worker` has to be named
  because **nothing `depends_on` it** — the same reason it is the first thing to check in 12.6. On
  completion it prints the two UI URLs and the health endpoint. Measured: 8 containers up,
  `am7test-am7-1` **not** running, and a chat completion through the proxy returned correctly with
  the trace landing in Langfuse.
- **`--app-only`** is the reverse, and it **stops** running sidecars rather than merely not starting
  them — that is the point of the flag. It uses `stop`, not `down`, so containers and data stay put
  and a later `--llmproxy` brings them back in seconds. Measured: sidecars all exited, `am7` +
  `am7-pg` running, exit code 0.
- `--app-only` together with `--llmproxy-only` is **rejected with an error** — they are opposites.
  So is `--app-only` with `--ollama`.
- Combines with the build flags: `am7-docker-up.bat --no-build --llmproxy`.
- **Lifecycle flags act on every profile.** `--stop` / `--start` / `--ps`, the `--app-only` stop list
  and the printed `down` advice all name `--profile llmproxy --profile ollama` (the script's
  `ALL_PROFILES`). This is load-bearing, not cosmetic: compose only touches services whose profile is
  active, so a `stop` issued without the profiles leaves the sidecars and the Ollama container running
  and a `down` without them orphans them (`docker ps` still shows them, compose no longer owns them).
  If you drive compose by hand, always pass both profiles for lifecycle verbs.
- If `src/volatile/llmproxy.env` exists, the script passes `--env-file .\volatile\llmproxy.env`
  automatically whenever a profile flag is used. If it is absent you silently get the committed
  throwaway defaults (12.5).
- The startup banner reports **`llmproxy : ON/off`**, so you can see which mode you launched.

#### Tear down

```powershell
dcp down        # stop; Langfuse trace data KEPT
dcp down -v     # stop AND wipe the Langfuse named volumes (traces gone)
```

**This profile is the one place in this compose file that uses NAMED volumes** —
`langfuse-clickhouse-data`, `langfuse-clickhouse-logs`, `langfuse-minio-data`. So the §7 full-reset
recipe ("stop, then delete `.\docker-data`") does **not** clear trace data; **`down -v` is required**
for that. They are named rather than bind-mounted because Clickhouse and MinIO commit by atomic
rename, which fails on a Docker Desktop for Windows bind mount (`filesystem error: in rename:
Permission denied`) — surfacing as `langfuse-web` crash-looping with the misleading "Applying
clickhouse migrations failed / the database is unavailable". Hit on the first real run, 2026-09-14.

`langfuse-db` (Langfuse's Postgres) is an ordinary bind mount under `${AM7_DATA_DIR}/langfuse-pg` and
holds only metadata. `litellmdb` lives inside `am7-pg` and survives everything short of a full
`docker-data` reset.

### 12.3 Smoke-test it before blaming AM7

| Check | Command / URL | Expect |
|---|---|---|
| All seven up, none restart-looping | `dcp ps` | `running` / `healthy` |
| Proxy alive | `curl.exe -s -o NUL -w "%{http_code}" http://127.0.0.1:4000/health/liveliness` | `200` |
| Proxy sees its models | `curl.exe -H "Authorization: Bearer sk-am7-litellm-test" http://127.0.0.1:4000/v1/models` | `qwen3:8b`, `gpt-5.6-terra` |
| Upstream reachable from inside the proxy | `docker exec am7test-litellm-1 python -c "import urllib.request;print(urllib.request.urlopen('http://192.168.1.42:11434/api/tags',timeout=5).status)"` | `200` (measured 24ms, 2026-09-14) |
| Langfuse API answering | `curl.exe -u pk-lf-am7-test:sk-lf-am7-test http://127.0.0.1:3001/api/public/traces` | JSON with a `data` array |

In **PowerShell use `curl.exe`**, not bare `curl` — that is an alias for `Invoke-WebRequest` and does
not take `-u` / `-H` / `-w`. These endpoints are plain HTTP on loopback, so the self-signed-TLS
`HTTP 000` problem from §10 does not apply. There is **no `curl` or `wget` inside the litellm image**
— use its bundled `python`, as the container healthcheck does.

### 12.4 Point AM7 at the proxy — `system.connection` + `olio.llm.chatConfig`

AM7 reaches an LLM through a **`system.connection`** record (URL, key, timeout, **dialect**) that an
**`olio.llm.chatConfig`** references. To use the proxy you create/edit a connection and point a
chatConfig at it. Nothing else changes.

| Record | Field | Value for the proxy |
|---|---|---|
| `system.connection` | **`dialect`** | **`OPENAI_COMPAT`** |
| `system.connection` | `serverUrl` | `http://litellm:4000` (caller inside the compose network) **or** `http://127.0.0.1:4000` (caller on the Windows host) |
| `system.connection` | `apiKey` | the LiteLLM **master key** — `LITELLM_MASTER_KEY`, test default `sk-am7-litellm-test` |
| `system.connection` | **`upstream`** | **`OLLAMA`** — the upstream behind this proxy IS Ollama. See the note below; without this the Ollama extension parameters and `think` are suppressed. For an Azure-fronting proxy entry leave it `UNKNOWN`. |
| `system.connection` | `requestTimeout` | **300** |
| `olio.llm.chatConfig` | `connection` | picker → the connection above |
| `olio.llm.chatConfig` | `model` | a `model_name` **alias declared in `src/litellm/config.yaml`** — `qwen3:8b` or `gpt-5.6-terra` |
| `olio.llm.chatConfig` | `serviceType` | **leave it alone** — deprecated, fallback only. But see the note below: its default is `OPENAI`, and a few remaining call sites still read it directly. |

In the UI: connections live at **`#!/list/system.connection`**; the chatConfig form has a
**Connection** picker.

**The dialect lives on the connection, not on the chatConfig.** `system.connection.dialect` is
authoritative: `ChatUtil.resolveServiceType` maps a non-`UNKNOWN` dialect by name onto the transport,
and **only** falls back to the deprecated `chatConfig.serviceType` when `dialect` is `UNKNOWN` (or
the connection is absent). Setting `serviceType = OPENAI_COMPAT` while leaving `dialect = UNKNOWN`
appears to work but is exercising the legacy path.

**`serverUrl` — do not mix the two forms.**
- **`http://litellm:4000`** when the caller is inside the compose network — the Service7 container,
  i.e. normal app use. This is the one you want for chatting in the UI.
- **`http://127.0.0.1:4000`** when the caller is on the Windows host — Objects7 JUnit
  (`TestLiteLLMRoundTrip`, `TestLiteLLMOllamaProxy`).
- The compose service name does not resolve on the host, and `127.0.0.1` inside the Service7
  container is the container itself. Either mistake looks like the proxy being down.
- **Base URL only** — no trailing slash, no `/v1`. AM7 appends `/v1/chat/completions` itself for the
  `OPENAI_COMPAT` dialect (`Chat.getServiceUrl`, `Chat.java:4509-4522`).

**`apiKey`** is the proxy's own client-facing key, distinct from any upstream Azure key. It is stored
**vault-encrypted** via `EncryptFieldProvider` like every other connection secret, and nothing logs
it (`Chat.java:4058` prints `authToken=present(<length>)` only).

**`requestTimeout: 300` — and it must stay ABOVE the LiteLLM per-model `timeout` (240s).** Two
measured facts fix that ordering:
- **A client disconnect does NOT release LiteLLM's queue slot.** When AM7's latch expires and
  `Chat.cancelOutbound()` fires, the slot stays held for the remainder of that generation — with the
  cap at 1, one timed-out AM7 caller blocks the whole queue, and **nothing in AM7 can free it**.
- **LiteLLM's own timeout DOES release it, promptly.** So LiteLLM has to be the layer that gives up
  first. If AM7 gives up first you get exactly the wedge the proxy exists to prevent.

Also: with a queue in front, `requestTimeout` now has to cover **queue wait + generation**, not just
generation — LiteLLM's `timeout` clock starts *after* the slot is acquired. With cap `N=1` and queue
depth `D`, the last caller needs roughly `D × timeout` of AM7 budget. **Raise `requestTimeout` rather
than lowering LiteLLM's `timeout`.** Full ladder: design doc §6.5.

**`chatConfig.model` must be an alias declared in `src/litellm/config.yaml`** — currently `qwen3:8b`
(proxied to the LAN Ollama) or `gpt-5.6-terra` (Azure; needs `AZURE_API_KEY` / `AZURE_API_BASE`,
which are **not** supplied by default, so that route fails until you add them). **The alias name is
load-bearing:** AM7 branches on the **model-string prefix before it looks at the dialect**, so an
alias starting with `o` or `gpt-5` is misread as an o-series reasoning model — sampling params get
stripped and the max-token field is swapped. `qwen3:8b` trips neither, and matching the upstream
model name verbatim is what lets a chatConfig be repointed by swapping only its connection.

**Editing an existing connection over raw REST/curl:** a `PATCH /rest/model` must include **`name`**
plus identity, or it **fails validation silently** and the update is discarded — `system.connection`
inherits `common.nameId`, whose `\S` rule is validated against the *patch record itself*, not the
merged result. The Ux752 form already carries `name` on every patch for exactly this reason
(`core/model.js`); hand-rolled scripts must do it themselves.

**`upstream` — set it to `OLLAMA`, or the proxied model behaves differently from the direct one.**
This is the fix for **KI-72** (resolved 2026-09-15) and it is the one field that is easy to miss.
AM7 used to decide whether to send Ollama's extension parameters from the **dialect**, so the
`OPENAI_COMPAT` path silently dropped `num_ctx`, `top_k`, `repeat_penalty`, `typical_p`, `min_p`,
`repeat_last_n`, `num_gpu` and `think` — a config that set `think:false` got thinking back **ON** —
and halved the memory-extraction token floor. That decision now comes from
`system.connection.upstream`, which says what the endpoint's model server actually **is**: Ollama
behind a proxy is still Ollama.

- **`upstream = OLLAMA`** — the extensions and `think` are sent. Use this for the `qwen3:8b` entry.
- **`upstream = UNKNOWN`** (the default, and what every pre-existing row reads) — suppressed.
- **`upstream = OPENAI`** — the upstream is OpenAI-family. Behaviourally identical to `UNKNOWN`
  today; it exists so you can assert it positively rather than leaving the field unset.
- **Left unset, `upstream` is inferred from `dialect`:** `OLLAMA`→`OLLAMA`, `OPENAI`→`OPENAI`, and
  **`OPENAI_COMPAT`→`UNKNOWN`**. That last one is deliberate and must never change: the same dialect
  fronts Azure, which must not be sent Ollama-only parameters. So a proxied-Ollama connection
  **requires the explicit `OLLAMA`** — no inference can distinguish LiteLLM-fronting-Ollama from
  LiteLLM-fronting-Azure, only you can. `Chat.configureChat` logs a WARN naming the chatConfig when
  it sees `OPENAI_COMPAT` + `UNKNOWN`, so check the app log if extensions seem to be missing.

> ⚠️ **`upstream` is NOT the same axis as `dialect`, and its `OPENAI` value does not mean what
> `dialect`'s does.** `dialect = OPENAI` is a *wire scheme* (Azure's `/openai/deployments/...` URL
> layout). `upstream = OPENAI` is a *model-server family*. Do not map the two enums 1:1.

> **Repointing an existing `OLLAMA` chatConfig at the proxy is now supported** — swap its connection
> and set `upstream = OLLAMA`. **Restart required:** the `upstream` column and the in-process schema
> are both derived from the model resource at boot (`IOSystem.open` patches missing columns), so a
> running container will not see the field until it restarts. See [`KnownIssues.md`](KnownIssues.md)
> **KI-72** and design doc §6.6.

**One real behaviour change to expect when you repoint.** `num_ctx` on the LiteLLM model entry is
**no longer the authority** — measured 2026-09-15, a request-body `num_ctx` always wins over it, and
`drop_params: true` does not drop it (confirmed both with and without the pin). So once AM7 emits
`num_ctx` again, the **chatConfig's** value governs, and `ChatUtil.applyChatOptions` defaults it to
**8192** when `chatOptions` leaves it unset. A proxied config that never set `num_ctx` therefore runs
at 8192 rather than the 40960 it effectively got while the pin was the only source. **Set `num_ctx`
on the chatConfig** — raising the pin cannot override the body.

**`serviceType` is deprecated but not yet inert — and its default is `OPENAI`, not `UNKNOWN`.**
`system.connection.dialect` and `upstream` are authoritative for transport and for the Ollama
extensions, so you do not need to set `serviceType`. But a handful of call sites still read
`chatConfig.serviceType` **directly**, bypassing both axes, and on a brand-new chatConfig that field
is `OPENAI` unless you change it. Found 2026-09-15 while closing KI-72: `PageIndexUtil`'s LLM-TOC /
summary path gated `think:false` on `serviceType == OLLAMA`, which a proxied config created by
following this table's advice never satisfies. **Scope of that one, stated precisely after
measuring** — it bites only when the chatConfig sets `chatOptions.think = true`. With `think` at its
default (`false`) the request already carries `think:false`, because `openai.openaiRequest` declares
the field with a `false` default and `BaseRecord` materialises it, so `Chat`'s `keepThink` forwards
it once the upstream is Ollama. Where `chatOptions.think = true`, `applyOllamaUpstreamOptions` sets
`think:true` and that gate was the only thing forcing it back off for the strict-JSON/summary calls
— so those returned chain-of-thought prose and broke parsing. The site is fixed (it now reads
`upstream`), but the class of problem is not fully retired — retiring `chatConfig.serviceType` is a tracked follow-up (design doc §5.1/§6.10).

⇒ If a proxied chatConfig misbehaves in a way that looks like the dialect is being ignored, grep for
`getEnum("serviceType")` before assuming the connection is wrong. Setting `serviceType = OLLAMA` on a
proxied-Ollama config is a harmless belt-and-braces workaround in the meantime — `dialect` still wins
for transport selection, so it changes nothing about routing.

**Fail-closed, by design.** Because `am7` has no `depends_on` on the profile, a chatConfig pointing at
`http://litellm:4000` simply fails when the profile is down — it does not silently fall back to
talking to Ollama directly. If chats break the moment you stop the profile, that is the mechanism
working.

### 12.5 Reviewing the metrics — two separate UIs

#### LiteLLM admin UI — `http://127.0.0.1:4000/ui/`

**Login: `admin` / the master key** (`sk-am7-litellm-test` by default). Overridable via
`LITELLM_UI_USERNAME` / `LITELLM_UI_PASSWORD` (seen inside the container as `UI_USERNAME` /
`UI_PASSWORD`).

**Why this used to fail, and what changed.** The admin UI is Postgres-backed. With no `DATABASE_URL`
set, `/login` and `/get/ui_settings` returned **500 `Not connected to DB!`** while the proxy path
itself was perfectly healthy — chats worked, the UI was unusable. Fixed 2026-09-14 by pointing
LiteLLM at **`litellmdb`** on the existing `am7-pg` (12.1). Verified after the fix: `POST /login`
returns **`303` → `/ui?login=success`** with a `proxy_admin` token, and a wrong password correctly
**401s**.

What it gives you: **virtual keys, per-key spend, and request logs / usage.**

> **The "Models" tab is EMPTY, and that is a config gap, not a broken proxy.** Measured 2026-09-15.
> The UI's model pages read the **`LiteLLM_ProxyModelTable`** table in `litellmdb`, not
> `litellm/config.yaml`, and `general_settings.store_model_in_db` is **not** set here — so the
> config-declared `qwen3:8b` and `gpt-5.6-terra` never appear in the UI even though they are live and
> serving. Confirm the route is healthy from the API instead, which is authoritative:
>
> ```
> curl.exe -H "Authorization: Bearer sk-am7-litellm-test" http://127.0.0.1:4000/v1/models
> curl.exe -H "Authorization: Bearer sk-am7-litellm-test" http://127.0.0.1:4000/health
> docker exec am7-pg psql -U am7user -d litellmdb -c "select model, count(*) from \"LiteLLM_SpendLogs\" group by model"
> ```
>
> **`/health` is the real model-health oracle** and it works fine — it actually probes each upstream.
> Measured 2026-09-15: `healthy_count=1` with `ollama_chat/qwen3:8b` at `http://192.168.1.42:11434`
> HEALTHY, and `azure/gpt-5.6-terra` UNHEALTHY with an empty `api_base` — which is the expected state
> when `AZURE_API_KEY`/`AZURE_API_BASE` are not supplied (12.4), not a fault. On the same date
> `/v1/models` showed both aliases and the spend query showed **46 completions attributed to
> `ollama_chat/qwen3:8b`**, while the UI's Models tab showed nothing. **Spend/usage DOES populate** —
> `LiteLLM_SpendLogs` is written without any extra config — so look at Usage/Logs, not Models.
>
> Setting `general_settings.store_model_in_db: true` would populate the tab, but it also makes the DB
> a model-definition source that the UI can write to, which is a behaviour change to how models
> resolve — a deliberate decision, not a display tweak. Not enabled.

> **Most Objects7 tests do NOT route through this proxy, by design** — so an idle UI during a test run
> proves nothing. `TestUpstreamWireEmission` captures the wire with a local `HttpServer` (deterministic,
> no GPU). Only `TestLiteLLMOllamaProxy`, gated behind `LITELLM_LIVE=1`, uses the real proxy.

#### Langfuse UI — `http://127.0.0.1:3001`

**Login: `LANGFUSE_INIT_USER_EMAIL` / `LANGFUSE_INIT_USER_PASSWORD`** — defaults `am7@example.com` /
`am7-langfuse-pw-test`. The org (`AM7`), the project (**`AM7 Test`**) and the API key pair are seeded
**headlessly** through the `LANGFUSE_INIT_*` variables, so there is no manual bootstrap wizard.

What it gives you: **per-call traces** — full input and output text, latency, token counts and cost.
This is the one to open when you want to see what AM7 actually sent.

#### API access (scripting / CI)

```bash
curl -u pk-lf-am7-test:sk-lf-am7-test http://127.0.0.1:3001/api/public/traces
curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:4000/health/liveliness
curl -H "Authorization: Bearer sk-am7-litellm-test" http://127.0.0.1:4000/v1/models
```

(PowerShell: `curl.exe`, and `-o NUL` instead of `-o /dev/null`.) The ISO 42001 metrics client reads
`/api/public/observations` over this same API for `promptTokens` / `completionTokens`.

#### Both UI ports are bound to `127.0.0.1` only — deliberately

`litellm` (4000) and `langfuse-web` (3001) publish to loopback only; `langfuse-minio` publishes
nothing. Two reasons, both real: the fallback credentials above are **committed and well-known**, and
they apply if `--env-file` is omitted or mistyped; and **traces contain full prompt and
completion text** — on AM7 paths that means conversation content, character/narrative material, and
text extracted from user-uploaded documents. **These credentials are dev-workstation-only.** Never
run this profile on a shared or LAN-reachable host without overriding every value in design doc §6.9.
If you want metrics without the bodies, LiteLLM's `turn_off_message_logging: true` keeps token counts
and latency while suppressing content.

**Both binds come from one variable, and it is enforced, not just documented.**
`LLMPROXY_BIND_HOST` (default `127.0.0.1`) renders **both** published ports, and the same variable is
handed to the `litellm` container so its entrypoint assertion judges the real exposure rather than a
separately-maintained copy of it. On every start that entrypoint:

- checks `LITELLM_MASTER_KEY`, `LITELLM_UI_PASSWORD`, `LANGFUSE_PUBLIC_KEY` and `LANGFUSE_SECRET_KEY`
  against their committed values and **prints a `[am7] WARNING:` banner naming each one that matches**
  — so running on published secrets is never silent again;
- **exits 1 with `[am7] FATAL`** if any of them is a committed default **and** `LLMPROXY_BIND_HOST` is
  not loopback.

**What that assertion does and does not protect — stated precisely, because an earlier revision of
this section overclaimed it.** It covers the **LiteLLM admin surface**: the master key
(`/key/generate`, spend, model list) and use of the GPU. **It does not cover Langfuse, and it
cannot.** `litellm` waits on `langfuse-web` being *healthy*, so Langfuse is already serving before
the check runs; nothing depends on litellm in the other direction; and `langfuse-web` has
`restart: unless-stopped`, so litellm's `exit 1` kills only litellm's own port.

That is why the two binds are **separate variables**: `LLMPROXY_BIND_HOST` (litellm, gated by the
assertion) and `LANGFUSE_BIND_HOST` (langfuse-web, **not** gated). Both default to `127.0.0.1`, and
widening the first does not widen the second — verified: with `LLMPROXY_BIND_HOST=0.0.0.0`,
`docker compose config` renders litellm at `host_ip: 0.0.0.0` and langfuse-web still at
`host_ip: 127.0.0.1`. **Overriding `LANGFUSE_BIND_HOST` exposes full prompt and completion bodies
with nothing to stop you** — treat it as a deliberate data-export decision and override the three
Langfuse credentials first.

It deliberately does **not** fail merely because a default is in use: `src/volatile/llmproxy.env` on
this workstation legitimately carries the throwaway values, which §6.9 sanctions for a loopback-bound
dev box, and an unconditional failure would only teach everyone to set an override flag by reflex.

It cannot see `LANGFUSE_INIT_USER_PASSWORD`, `LANGFUSE_SALT` or `LANGFUSE_ENCRYPTION_KEY` — those are
not copied into the litellm container just to be asserted on, since that would spread secrets into a
container with no use for them. In practice they are defaulted together with the four above (same env
file, or none at all). **Check them yourself before exposing this stack.**

Verified 2026-09-15, all five branches: defaults+loopback → warn and start; defaults+`0.0.0.0` → FATAL
exit 1; real credentials+loopback → `no committed defaults in use`, exit 0; real credentials+`0.0.0.0`
→ starts (nothing well-known to leak); **one** defaulted credential among real ones + a LAN address →
FATAL naming that one variable.

### 12.6 When it misbehaves

**"Traces aren't appearing in Langfuse."** Work down this list — the first three are the ones that
have actually happened:

1. **Is `langfuse-worker` running?** (`dcp ps`). Without it the API returns 202 and the UI stays
   empty forever. Not optional in v4.
2. **Is `LANGFUSE_MIGRATION_V4_WRITE_MODE=dual` set?** A stock `langfuse:4` runs in `events_only`
   mode and **silently rejects** the legacy `/api/public/ingestion` endpoint that LiteLLM's bundled
   SDK v2 writes to; `GET /api/public/traces` also refuses to answer in that mode. **LiteLLM logs
   only a generic `API errors occurred: Bad request`, and chats keep returning 200** — nothing
   visibly fails.
3. **Did the call actually go through the proxy?** A chatConfig still pointed at Ollama directly
   produces no trace by definition. Check `dcp logs litellm` for the request, and re-check the
   connection's `serverUrl` / `dialect` (12.4).
4. Are `langfuse-redis` and `langfuse-minio` up? With both stopped, a traced call did not appear at
   all (measured — 12.1).
5. Re-poll: ingestion is asynchronous. In the measured run the call landed on poll attempt 2.

**Other gotchas that cost time on the first run:**

- **Changing `LITELLM_LOCAL_MAX_PARALLEL` needs a container RECREATE, not a `restart`.**
  `docker-compose restart` does not re-read the compose file, and the value is `sed`-rendered into
  the LiteLLM config by the container entrypoint at start. Use `dcp up -d --force-recreate litellm`.
- **`ENCRYPTION_KEY` must be exactly 64 hex characters** or `langfuse-web` refuses to boot.
- **`langfuse-web` crash-looping on "Applying clickhouse migrations failed"** is usually the named
  volumes having been replaced by bind mounts (12.2), not a genuinely unavailable database.
- **Proxy healthy but every admin-UI request 500s** → `Not connected to DB!` → `litellmdb` missing
  (12.1).
- **On any litellm image bump:** re-run the streaming concurrency-cap test before trusting the queue,
  and re-check the bundled Langfuse SDK major. The image is **digest-pinned to 1.102.0** because the
  cap is **inert for streaming** on `main-stable` (1.100.1) and AM7 always streams. Design doc §6.3.

### 12.7 Bumping the litellm image — the checklist

Two independent behaviours ride on the image and **both fail silently**, so neither can be taken on
trust from a version number or a release note. Work through this in order; do not skip step 1.

**Current state, verified 2026-09-15:** litellm **1.102.0**, bundled Langfuse Python SDK **2.59.7**
(= SDK **v2**), so `LANGFUSE_MIGRATION_V4_WRITE_MODE=dual` **is still required**.

**1. Establish what you actually have.** Image labels carry no version, and `pip show litellm` prints
**nothing** in this image. Use `importlib.metadata`:

```powershell
docker exec am7test-litellm-1 python -c "import importlib.metadata as m; print(m.version('litellm'), m.version('langfuse'))"
```

Never read the version off a comment — a stale comment claiming the pin was 1.100.1 is exactly what
sent someone chasing an inert concurrency cap on 2026-09-15.

**2. Re-measure the streaming concurrency cap.** This is the reason the proxy exists, and it broke
between 1.100.1 and 1.102.0 in the direction that makes the cap do nothing. **AM7 always streams**
(`Chat.java` sets `setStream(true)` unconditionally), so a buffered test proves nothing.

The isolating experiment — a real mock upstream, not the live GPU, because Ollama serialises this
model by itself and a real-model run cannot isolate the cap:

- a threaded mock upstream that answers `/v1/chat/completions` with **fast first byte** and takes
  ~5s to complete, and that counts **its own** peak in-flight (the upstream's view is ground truth);
- a throwaway litellm on the candidate digest, one model entry pointing at the mock;
- **K=3 concurrent streaming requests, run twice — once at `max_parallel_requests: 1`, once at `3`.**

| | completion times | mock peak in-flight | verdict |
|---|---|---|---|
| cap=1 | ≈ 5.9 / 10.9 / 15.9s | **1** | queued — GOOD |
| cap=1 | ≈ 5.0 / 5.1 / 5.1s | **3** | **INERT — REJECT THE IMAGE** |
| cap=3 | ≈ 5.3 / 5.3 / 5.3s | **3** | control: proves the harness can show concurrency |

**Run the cap=3 control.** Without it, a serialised cap=1 result is not evidence — it could be the
mock or the client serialising. Measured on the current pin 2026-09-15: cap=1 → 5.86 / 10.87 / 15.88s
peak 1; cap=3 → 5.32 / 5.32 / 5.32s peak 3. Under cap=1 the **first-byte** times were staggered
0.87 / 5.87 / 10.88 — each request's first byte arrives only after the previous one *finishes*, which
is precisely the property 1.100.1 lacks.

**3. Re-check the bundled Langfuse SDK major**, from step 1's output:

| Bundled SDK | `litellm/config.yaml` `success_callback` | `LANGFUSE_MIGRATION_V4_WRITE_MODE` |
|---|---|---|
| **v2** (today: 2.59.7) | `["langfuse"]` | **`dual` — REQUIRED.** Without it a stock `langfuse:4` runs `events_only`, silently rejects the legacy `/api/public/ingestion` endpoint the v2 SDK posts to, and `GET /api/public/traces` refuses to answer. Chats keep returning 200; the SDK logs only `API errors occurred: Bad request`. |
| **v3+** | switch to `["langfuse_otel"]` | **drop the variable** |

If you change either, prove a trace still lands end-to-end (12.3, then 12.6) — do not assume.

**4. Re-check the numeric-config trap.** `max_parallel_requests` must stay a literal int rendered by
the entrypoint, not `os.environ/`: litellm resolves `os.environ/X` via `get_secret()` → a **string**,
which fails at *request* time (not startup) with `'<' not supported between instances of 'str' and
'int'`. Present in both 1.100.1 and 1.102.0; re-confirm it has not been fixed upstream before
simplifying the template.

**5. Pin deliberately, by digest.** Record the digest **and** the `importlib.metadata` output in the
comment above `image:` in `docker-compose.test.yml`, which is the single authoritative version
statement for this stack. Prefer a `*-stable` tag once one ships ≥ the version whose streaming
behaviour you measured in step 2; until then the digest pin is what stops silent drift.

**6. Re-run the live checks** — 12.3 in full, plus a chat completion through the proxy from inside
the app container and confirmation that the same call appears as a Langfuse trace.

## 13. Optional local Ollama — the `ollama` profile (`--ollama`)

A second opt-in profile in the **same** `docker-compose.test.yml`, added 2026-09-29. It runs an
Ollama server **inside the stack** so LLM tests and the app's embeddings no longer depend on the
DGX Spark at `192.168.1.42` or on Azure. Two services:

| Service | Image | Role |
|---|---|---|
| `ollama` | `ollama/ollama:latest` | the server; `http://ollama:11434` on the compose network, published **loopback-only** at `http://127.0.0.1:11435` (`OLLAMA_BIND_HOST` / `OLLAMA_HOST_PORT`; 11434 is deliberately left free for a host-installed Ollama) |
| `ollama-init` | same image | one-shot; waits for `ollama` healthy, then `ollama pull` for each name in `OLLAMA_PULL_MODELS` (default `nomic-embed-text qwen3:8b goekdenizguelmez/JOSIEFIED-Qwen3:8b`), prints `ollama list`, exits 0 only if every pull succeeded (`restart: "no"`) |

Nothing in the default stack `depends_on` either of them; the app boots whether or not the models
have arrived (the embedding startup probe WARNs and continues). Models land in the **named volume
`ollama-models`** (~11 GB for the three defaults) and survive `docker-data` deletion — `down -v` with
the profile active is what removes them.

### 13.1 Bring it up

```powershell
cd C:\Projects\GitHub\AccountManager7\src
.\am7-docker-up.bat --ollama                   # build + app + am7-pg + llmproxy sidecars + ollama + ollama-init
.\am7-docker-up.bat --no-build --ollama        # same, skip the image build
.\am7-docker-up.bat --llmproxy-only --ollama   # proxy stack + Ollama, no app
```

`--ollama` **does not start LiteLLM/Langfuse** (it implied `--llmproxy` until 2026-12-22). Without the
proxy, the app embeds against `http://ollama:11434` directly and `LlmTestGate` / `resolveChatRoute()`
use the container directly on `127.0.0.1:11435`. Add `--llmproxy` to front it with LiteLLM so every test
call is traced in Langfuse. `litellm/config.yaml` carries three container-backed aliases, all with
`api_base: os.environ/OLLAMA_CONTAINER_API_BASE` (default `http://ollama:11434`):

| Alias | Upstream model | For |
|---|---|---|
| `qwen3:8b-ctr` | `ollama_chat/qwen3:8b` | analysis / general chat |
| `qwen3:8b-jos-ctr` | `ollama_chat/goekdenizguelmez/JOSIEFIED-Qwen3:8b` | PictureBook / ChapBook |
| `nomic-embed-text-ctr` | `ollama/nomic-embed-text` | embeddings via the proxy (tests only — the app embeds directly, 13.3) |

The existing `qwen3:8b` / `qwen3:8b-jos` aliases still point at `.42`; nothing was renamed.

First boot pulls ~11 GB. Follow it, and do not expect the `-ctr` aliases to answer until it exits 0:

```powershell
docker compose -p am7test -f docker-compose.test.yml --profile llmproxy --profile ollama logs -f ollama-init
```

By hand, without the wrapper:

```powershell
docker compose -p am7test -f docker-compose.test.yml --env-file .\volatile\llmproxy.env `
  --profile llmproxy --profile ollama up -d
```

### 13.2 Verify

| Check | Command | Expect |
|---|---|---|
| Server up | `curl.exe -s http://127.0.0.1:11435/api/tags` | JSON `models[]` listing the three names once `ollama-init` is done |
| Pull finished | `docker compose -p am7test -f docker-compose.test.yml --profile llmproxy --profile ollama ps -a ollama-init` | `Exited (0)` |
| Proxy sees the aliases | `curl.exe -s -H "Authorization: Bearer sk-am7-litellm-test" http://127.0.0.1:4000/v1/models \| findstr -- -ctr` | the three `-ctr` ids |
| Completion through the proxy | `curl.exe -s http://127.0.0.1:4000/v1/chat/completions -H "Authorization: Bearer sk-am7-litellm-test" -H "Content-Type: application/json" -d "{\"model\":\"qwen3:8b-ctr\",\"messages\":[{\"role\":\"user\",\"content\":\"Say hi\"}],\"max_tokens\":20}"` | a `choices[0].message` — and a new trace at `http://127.0.0.1:3001` |
| App can reach it | `docker exec am7test-am7-1 curl -s -o /dev/null -w "%{http_code}" http://ollama:11434/api/tags` | `200` |
| App is embedding through it | `docker logs am7test-am7-1 2>&1 \| findstr /i embedding` | a boot line naming `http://ollama:11434/v1/embeddings`, type `OPENAI_COMPAT`, model `nomic-embed-text`, and **no** `Unhandled service type` |
| Direct embedding, 768-wide | `curl.exe -s http://127.0.0.1:11435/v1/embeddings -H "Content-Type: application/json" -d "{\"model\":\"nomic-embed-text\",\"input\":\"hello\"}"` | `data[0].embedding` with 768 floats |

**CPU inference.** The dev box is an AMD Strix Halo iGPU with no Docker passthrough, so the default
is CPU-only: an 8B model answers a short prompt in tens of seconds and a PictureBook extraction
prompt can run for minutes. `OLLAMA_MAX_LOADED_MODELS=1` and `OLLAMA_KEEP_ALIVE=5m` keep the two 8B
models from both sitting in RAM next to Langfuse and an 8 GB Tomcat. On an NVIDIA host:

```powershell
$env:AM7_OLLAMA_GPU = "nvidia"; .\am7-docker-up.bat --ollama     # layers in docker-compose.ollama-gpu.yml
docker exec am7test-ollama-1 nvidia-smi                          # verify
```

That override lives in its own file because `deploy.resources.reservations.devices` makes `up` fail
outright on a host without the NVIDIA runtime.

### 13.3 What it changes for the app — embeddings

With `--ollama` (unless `AM7_OLLAMA_EMBED=0`, or you set them yourself) the wrapper exports:

```
EMBEDDING_SERVER=http://ollama:11434/v1/embeddings
EMBEDDING_TYPE=openai_compat
EMBEDDING_MODEL=nomic-embed-text
```

`EMBEDDING_TYPE=openai_compat` is the OpenAI-shaped `/v1/embeddings` path: `model` is sent (required
by Ollama), `dimensions` is **not** (Ollama ignores or rejects it; `nomic-embed-text` is natively 768,
matching `embedding.dimensions` and the fixed-width `common.vectorExt.embedding` column).
`EMBEDDING_MODEL` is forwarded by compose → `entrypoint.sh` → `web.xml` `embedding.model`.

**The sticky part (read before switching providers on an existing volume).** `embedding.type` and
`embedding.model` are re-read from `web.xml` on every boot, but `embedding.server` can be overridden
at runtime by a stored `system.connection` named `embedding` in `/System`'s `/Library/Connections`
(`ServerConfigUtil`, §8). If such a record exists, changing `EMBEDDING_SERVER` in env changes nothing
while the type/model do change, and the three disagree. And stored vectors carry no model provenance,
so switching embedding models on a populated DB silently mixes incomparable vectors. The wrapper keeps
`docker-data\.embedding-provider` (`server type model`) and prints a **WARN** when the effective
triple differs from the previous boot; it never refuses to start. The app also WARNs at boot when the
type and the URL shape disagree (e.g. `local` with a `/v1/embeddings` URL).

**Remedy when the stored record wins.** The tell in `docker logs am7test-am7-1` is the boot INFO
`Embedding configuration: server=<old URL> type=OPENAI_COMPAT model=nomic-embed-text` followed by the
type/URL-shape WARN and `EmbeddingUtil - Len: 1536` (Azure's native width) instead of `Len: 768`.
Repoint the record in the **stack's own database** — `am7-pg`, host port `15433`, database `am72db`
(same name as, but not, the Eclipse-Tomcat `am72db` on the host postgres at `15432`) — then recreate
the app container so the boot probe re-runs:

```powershell
docker exec am7-pg psql -U am7user -d am72db -c "SELECT id, serverurl, (apikey IS NOT NULL) AS has_apikey FROM a7_system_connection_0_1 WHERE name='embedding';"
docker exec am7-pg psql -U am7user -d am72db -c "UPDATE a7_system_connection_0_1 SET serverurl='http://ollama:11434/v1/embeddings' WHERE name='embedding';"   # UPDATE 1
.\am7-docker-up.bat --ollama
```

If `has_apikey` is `t`, clear the key through the UI (`#!/list/system.connection`) or a `PATCH` with
`apiKey:""` rather than SQL — `crypto.vaultExt` bookkeeping lives on the row, and Ollama would
otherwise receive the old provider's key as a `Bearer` header. Expect the next boot to log
`server=http://ollama:11434/v1/embeddings type=OPENAI_COMPAT model=nomic-embed-text`, then `Len: 768`
and `Embedding width baseline for this process established at 768`, with no shape WARN.

### 13.4 What it changes for tests — the local → Azure → `.42` order

LLM tests now resolve their target **once per JVM/process** instead of hardcoding `.42`:

1. **local** — the Ollama container, if `http://127.0.0.1:11435/api/tags` lists both `qwen3:8b` and
   `goekdenizguelmez/JOSIEFIED-Qwen3:8b`;
2. **azure** — `gpt-5.6-terra` through LiteLLM, only when `LITELLM_LIVE` is set and
   `GET /health?model=gpt-5.6-terra` reports the deployment healthy (one small paid call, logged at
   INFO); applies to the *analysis* model only — PictureBook/ChapBook stay on the JOSIEFIED alias;
3. **remote** — the DGX Spark at `192.168.1.42`.

Independently, **route** is `litellm` whenever `http://127.0.0.1:4000/health/liveliness` answers
(connection `dialect=OPENAI_COMPAT`, `upstream=OLLAMA`, master key, alias names such as
`qwen3:8b-ctr`), otherwise `direct` (native Ollama, `dialect=OLLAMA`, real model names). Objects7's
`LlmTestGate` (called from `BaseTest.setup()`) prints one line —
`[LLM-GATE] route=litellm tier=local analysis=qwen3:8b-ctr pb=qwen3:8b-jos-ctr server=http://127.0.0.1:4000`
— and writes the result back into the existing property keys (`test.llm.ollama.server` keeps its
native-URL meaning; new `test.llm.connection.*`, `test.llm.model.analysis`, `test.llm.model.pb`).
`-Dtest.llm.ollama.server=<url>` bypasses the probes. The Playwright helper
(`e2e/helpers/api.js` `resolveChatRoute()`) does the same for E2E and logs `[e2e-llm] route=…`.
Because every routed call goes through LiteLLM, **debug an LLM test by opening its trace in Langfuse
(`http://127.0.0.1:3001`) or `docker logs am7test-litellm-1`** before reading AM7 logs.

`resource.properties` keys involved (all ADD-only; nothing was renamed): `test.llm.ollama.local.server`,
`test.llm.pb.model`, `test.llm.litellm.azure.model`, `test.embedding.model` (blank keeps the `.42:8123`
LOCAL embedding service for JUnit; the container alternative is documented inline).

### 13.5 Stop / remove

```powershell
.\am7-docker-up.bat --stop     # stop all 11 containers, keep everything
.\am7-docker-up.bat --start
.\am7-docker-up.bat --app-only # stop the sidecars AND ollama/ollama-init, keep app + am7-pg
docker compose -p am7test -f docker-compose.test.yml --profile llmproxy --profile ollama down      # remove; models kept
docker compose -p am7test -f docker-compose.test.yml --profile llmproxy --profile ollama down -v   # also wipe models + traces
```

### 13.6 Corporate TLS interception — `volatile/extra-ca.pem` + `docker-compose.extra-ca.yml`

**Symptom.** `ollama-init` exits 1 with every pull ending in
`Error: pull model manifest: ... x509: certificate signed by unknown authority` (after downloading
gigabytes — the manifest is verified late), and `docker logs am7test-litellm-1` shows
`CERTIFICATE_VERIFY_FAILED` on any Azure call. Both are the same thing: with the corporate VPN up,
Microsoft Global Secure Access re-signs every HTTPS site with a chain the `ollama` and `litellm`
images do not trust —

```
leaf (registry.ollama.ai)  <-  CN=Microsoft Global Secure Access Intermediate CA2
                           <-  <corporate issuing CA>
                           <-  <corporate root CA>           (root; in LocalMachine\Root)
```

Confirm it is interception and not a real bad cert before doing anything. Use the `openssl` that
ships with Git for Windows (`C:\Program Files\Git\mingw64\bin\openssl.exe`; plain `openssl` in Git
Bash) — do **not** `apk add openssl` inside a container for this, since that download is itself
intercepted and fails the same way:

```powershell
$openssl = 'C:\Program Files\Git\mingw64\bin\openssl.exe'
'' | & $openssl s_client -connect registry.ollama.ai:443 -servername registry.ollama.ai 2>$null | & $openssl x509 -noout -issuer
# issuer=CN=Microsoft Global Secure Access Intermediate CA2      <- intercepted
# issuer=C=US, O=Google Trust Services, CN=WE1                    <- not intercepted (measured 2026-09-29, VPN off); look elsewhere
```

**Fix = one PEM file, mounted by an override the wrappers layer for you.** Build
`src\volatile\extra-ca.pem` once, **while the VPN is on** (git-ignored via `.gitignore` `volatile*`;
it is public CA material but environment-specific, so it never goes in the repo):

```powershell
cd C:\Projects\GitHub\AccountManager7\src
$openssl = 'C:\Program Files\Git\mingw64\bin\openssl.exe'
# 1. the corporate root, from the Windows machine store — its thumbprint is environment-specific
#    and deliberately not recorded here; find it as described below this block
$c = Get-ChildItem Cert:\LocalMachine\Root | Where-Object Thumbprint -eq '<ROOT-THUMBPRINT>'
"-----BEGIN CERTIFICATE-----`n" + [Convert]::ToBase64String($c.RawData, 'InsertLineBreaks') + "`n-----END CERTIFICATE-----" |
  Set-Content -Encoding ascii .\volatile\extra-ca.pem
# 2. the intermediates the proxy serves (they are NOT in the Windows store): every block except the first (the leaf)
$show = ('' | & $openssl s_client -connect registry.ollama.ai:443 -servername registry.ollama.ai -showcerts 2>$null) -join "`n"
[regex]::Matches($show, '(?s)-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----') |
  ForEach-Object Value | Select-Object -Skip 1 | Add-Content -Encoding ascii .\volatile\extra-ca.pem
# 3. verify: 3 certs, and the bundle validates the served leaf
(Select-String -Path .\volatile\extra-ca.pem -Pattern 'BEGIN CERTIFICATE').Count          # 3
'' | & $openssl s_client -connect registry.ollama.ai:443 -servername registry.ollama.ai -CAfile .\volatile\extra-ca.pem 2>$null | Select-String 'Verify return code'
# Verify return code: 0 (ok)
```

To find the root's thumbprint: the last `i:` line of the served chain is the root's subject —
`'' | & $openssl s_client -connect registry.ollama.ai:443 -servername registry.ollama.ai -showcerts 2>$null | Select-String '^ i:' | Select-Object -Last 1`
— then look it up in the store by a distinctive part of that DN:
`Get-ChildItem Cert:\LocalMachine\Root | Where-Object Subject -like '*<part of the root DN>*' | Format-List Subject,Thumbprint,NotAfter`.

**What the wrappers then do.** When `.\volatile\extra-ca.pem` exists — or `AM7_EXTRA_CA_FILE`
points at a bundle (the wrapper errors out if that path is missing) — `am7-docker-up.bat`/`.sh`
add `-f docker-compose.extra-ca.yml` to **every** compose call (up, stop, start, ps, sidecar stop)
and the banner prints `extra CA : .\volatile\extra-ca.pem -> ollama + litellm`. The override:

| Service | What it does | Why that way |
|---|---|---|
| `ollama` | mounts the PEM at `/etc/ssl/certs/am7-extra-ca.pem` | Go's x509 loader reads every file in `/etc/ssl/certs`, so no `update-ca-certificates` and no command override; the pull runs in the **server**, so the mount is here, not on `ollama-init` |
| `litellm-ca-init` (new, `llmproxy` profile, one-shot) | `cat` alpine's shipped `/etc/ssl/certs/ca-certificates.crt` + the PEM into the named volume `litellm-ca` as `ca-bundle.pem` | Python/httpx honour `SSL_CERT_FILE` but it **replaces** the trust store, so it must be a complete bundle (public roots + corporate CA) or trust breaks the moment the proxy is off. No `apk add` — that would itself have to cross the proxy |
| `litellm` | `depends_on: litellm-ca-init` (completed), mounts `litellm-ca:/etc/am7-ca:ro`, sets `SSL_CERT_FILE` / `REQUESTS_CA_BUNDLE=/etc/am7-ca/ca-bundle.pem` | trust for Azure / Langfuse callbacks / anything else LiteLLM calls out to |

The file is layered with `-f` rather than `include:`d so the plain
`docker compose -f docker-compose.test.yml …` commands elsewhere in this runbook keep working on a
network with no interception. Two consequences: (a) if you run compose **by hand** with the override
active you must add `-f docker-compose.extra-ca.yml` too, or `up` recreates `ollama`/`litellm`
without the mount; (b) `down` without it leaves `litellm-ca` and `am7test-litellm-ca-init-1` behind
as harmless orphans. The mount is inert when the proxy is off — the containers just carry one extra
trusted CA — so there is no need to remove the PEM when the VPN goes down.

Verify (after `up`):

```powershell
docker logs am7test-litellm-ca-init-1                     # [am7] litellm CA bundle - 148 certs
docker exec am7test-ollama-1 ollama pull nomic-embed-text # success (was x509 before)
docker exec am7test-litellm-1 python -c "import httpx;print(httpx.get('https://login.microsoftonline.com/',timeout=10).status_code)"   # 200
```

### 13.7 Provenance

Written 2026-09-29 off `docker-compose.test.yml`, `docker-compose.ollama-gpu.yml`,
`docker-compose.extra-ca.yml`, `am7-docker-up.sh/.bat`, `litellm/config.yaml`, `.env.example`.
Measured the same day on the Windows dev box (corporate VPN **on** for the first part):
`--ollama --no-build` brought up all 11 containers, `ollama` healthy in ~10 s, `ollama-init` pulling
at ~10–12 MB/s and then **failing** all three pulls with `x509: certificate signed by unknown
authority` — the 13.6 diagnosis. With `extra-ca.pem` mounted, `ollama pull nomic-embed-text`
succeeded immediately and a re-run of `ollama-init` pulled `qwen3:8b` (cached layers) and JOSIEFIED;
`/api/tags` lists all three. Through LiteLLM: `nomic-embed-text-ctr` returned 768 floats;
`qwen3:8b-ctr` with `max_tokens: 400` answered `PONG` in 34.7 s on CPU (with `max_tokens: 40` the
reply was **empty** — qwen3's thinking tokens go to `reasoning_content` and exhaust a small budget
first, so give it a few hundred). `litellm-ca-init` printed `148 certs`; litellm's `httpx` reached
`login.microsoftonline.com` → 200. Marker file written as `http://ollama:11434/v1/embeddings
openai_compat nomic-embed-text`.

Later the same day (VPN **off**), the two rows that were still open were closed:

- **App is embedding through it.** The stack's `am72db` (in `am7-pg`) held a `/System`
  `system.connection` `embedding` (id 6, no `apiKey`) still pointing at the Azure deployment URL,
  so the app booted with `type=OPENAI_COMPAT` against Azure and logged `Len: 1536` plus the
  shape WARN — the 13.3 sticky case, live. Repointed it with the `UPDATE` in 13.3 (`UPDATE 1`).
  The first recreate used `--ollama --no-build` and booted an **older WAR** (`EmbeddingUtil -
  Unhandled service type: OPENAI_COMPAT`, no `Embedding configuration:` line): the image was from
  2026-09-26 and the previous container had only been hot-patched with `docker cp`, which a
  recreate discards. `--ollama` (with build) rebuilt `am7:latest` and the fresh boot logged
  `Embedding configuration: server=http://ollama:11434/v1/embeddings type=OPENAI_COMPAT
  model=nomic-embed-text`, `EmbeddingUtil - Len: 768`, `Embedding width baseline for this process
  established at 768`, no shape WARN, `Server startup in [12924] milliseconds`; the container's
  `EMBEDDING_AUTH_TOKEN` was empty (the `.env` Azure token line is commented out).
- **Wrapper-driven `--ollama` bring-up.** Same run: `ollama-init` `Exited (0)` on the first
  attempt (all three models already in the `ollama-models` volume), `ollama` and `litellm`
  healthy, all 11 containers up.

Lesson recorded: if a container was hot-patched (`docker cp` of a jar/classes), **any** recreate —
including `--no-build` — reverts it to the image. Rebuild before trusting a post-recreate boot log.

---

## 14. Optional Python media/AI sidecars — profiles `embed` `tag` `face` `tts` `wordscore` (2026-11-28)

These replace the DGX Spark's systemd user units (`volatile/services/*.service`: embed, tag,
face, tts; app + ux were already the `am7` container) and add `wordScore.py`. With them, the whole
stack except SwarmUI runs as containers. SwarmUI is **not** a container and is no longer a systemd
unit either: `uninstall.sh` retires `swarm.service` with the rest, so nothing auto-starts it — launch
it by hand (`~/ai/SwarmUI/launch-linux.sh --launch_mode none --host 0.0.0.0`).

| Service | Script (`src/Tools`) | Host port | GPU | First-start download |
|---|---|---|---|---|
| `embed` | `embedApiMini.py` (all-mpnet-base-v2, 768-d) | 8123 | yes | ~420 MB |
| `tag` | `tagger/image_tagger_api_lg.py` (JoyCaption + WD v3 + NSFW) | 8000 | yes | ~17 GB |
| `face` | `faceScanMini.py` (DeepFace) | 8003 | no — the script forces CPU | ~1 GB |
| `tts` | `ttsApi.py` (XTTS v2 + Piper) | 8001 | yes | ~1.9 GB |
| `wordscore` | `wordScore.py` (distilgpt2) | 8004 | no — the script never moves the model to CUDA | ~350 MB |

**The app reaches the sidecars by compose service name (2026-12-22).** The compose / entrypoint / `.env`
defaults are `http://face:8003`, `http://tag:8000`, `http://tts:8001`, `http://embed:8123` and
`http://wordscore:8004`. They resolve inside `am7-test-net` on any host, and they bypass the published
port, so they also work when `PYSVC_BIND_HOST=127.0.0.1`. `VOICE_STT_SERVER` stays `http://192.168.1.42:8002`
because no STT sidecar exists, and `SD_SERVER` stays on `.39`. The default only resolves when that
sidecar's profile is running (e.g. `--tts`). Otherwise override it in `src/.env`. **These are boot
defaults only:** face/tag/voice/embedding are DB-backed `system.connection` rows seeded on a volume's
first boot, so an existing stack keeps whatever its rows say (older volumes say
`http://192.168.1.42:<port>`) until you repoint the rows (initial-setup server config, or §13.3's
`UPDATE`). `word.server` is boot-pinned and follows the default on the next boot.

**Same host ports as the old units, on purpose.** LAN clients keep using `http://192.168.1.42:<port>`.
They publish on `0.0.0.0` like the units did; these APIs are
unauthenticated, so set `PYSVC_BIND_HOST=127.0.0.1` on an untrusted network. **Docker-published ports
bypass UFW / iptables INPUT rules on Linux**, so any firewall rule that protected these ports under
systemd no longer applies. `am7-docker-up.bat` (the Windows dev box) defaults to `127.0.0.1`.

**wordScore needed one app change.** `WordService` hardcoded `http://localhost:8004`, which inside the
`am7` container is the container itself. It now reads the boot-pinned init-param `word.server`
(`WORD_SERVER`, compose default `http://wordscore:8004`; host-Tomcat `web.xml` keeps
`http://localhost:8004`). It is not a DB-backed connection.

### 14.1 Moving the Spark over

```bash
# 0. volatile/ is gitignored: `git pull` does NOT deliver uninstall.sh.
#    Copy volatile/services/ from the dev box first, e.g.
#    scp -r volatile/services spark:~/Projects/GitHub/AccountManager7/volatile/
# 1. retire ALL the systemd user units, swarm included (dry run first; STOPS
#    SwarmUI - any generation in progress is aborted)
cd ~/Projects/GitHub/AccountManager7/volatile/services
./uninstall.sh            # shows the plan
./uninstall.sh --apply

# 2. bring the stack up with the sidecars (first run builds the images: cu130 torch, multi-GB)
cd ~/Projects/GitHub/AccountManager7/src
AM7_TTS_VOICES=/home/steve/ai/services ./am7-docker-up.sh --pysvc
```

Do not pass `--no-build` on this first run: the `am7` image must be rebuilt to carry the
`WordService` / `word.server` change, and the sidecar images do not exist yet.

Step 1 must come first — the old services hold 8123/8000/8003/8001 and `up` fails with "address
already in use" otherwise. After the first `up`, `restart: unless-stopped` plus the enabled
`docker.service` brings the containers back on every boot; `--stop` is honoured across reboots.

Export `AM7_TTS_VOICES` (or put it in `src/.env`) for **every** later `up` that includes `--tts`;
a run without it recreates `tts` against the default — the staged seed dir — which has no voices
unless `SEED_STAGING/piper_models` exists on that host.

Optional, to skip re-downloading ~20 GB of weights: `AM7_PYSVC_MODELS=/some/host/dir` uses a bind mount
instead of the `am7-pymodels` volume (layout inside: `hf/`, `tts/`, `deepface/`, `tagger/`).

### 14.2 Flags and knobs

`--embed --tag --face --tts --wordscore` (any combination) or `--pysvc` (all five). They combine with
`--no-build`, `--llmproxy`, `--ollama`, `--app-only` (which still stops only the LLM sidecars) and
`--llmproxy-only`. `--stop` / `--start` / `am7-docker-down` cover them (`ALL_PROFILES`).

| Variable | Default | Meaning |
|---|---|---|
| `AM7_PYSVC_GPU` | `auto` | `auto` layers `docker-compose.pysvc-gpu.yml` when host `nvidia-smi -L` lists a GPU **and** an NVIDIA container toolkit is present: an `nvidia` runtime in `docker info`, `nvidia-ctk` / `nvidia-container-cli`, or an NVIDIA CDI spec under `/etc/cdi` or `/var/run/cdi`. (Until 2026-11-28 it required the runtime, which a CDI/hook-configured toolkit does not register, so the Spark reported `gpu=cpu`.) The banner names what it found; with a GPU but no toolkit it prints why it chose CPU. `nvidia` / `cpu` force it. The `.bat` takes `nvidia` / `rocm` / `cpu`; unset, it picks `rocm` when `tag` is requested and the Radeon 8060S (PCI `1002:1586`) is present, else CPU — see §14.6. |
| `AM7_TAG_BASE` | `torch` | the stage `tag` is built from: `torch` (the `AM7_TORCH_INDEX` layer) or `torch-rocm` (AMD gfx1151). The `.bat` sets `torch-rocm` with `AM7_PYSVC_GPU=rocm`. |
| `AM7_TORCH_INDEX` | `.sh`: `…/whl/cu130`; `.bat`: `…/whl/cpu` unless `AM7_PYSVC_GPU=nvidia` | torch (and torchcodec) wheel index for the build. The `.bat` (AMD dev box, CPU sidecars) defaults it to `https://download.pytorch.org/whl/cpu`, since the cu130 default pulled several GB of `nvidia-*` wheels it can never load and `nvidia-cudnn-cu13` (553 MB) hit pip's read timeout (2026-11-28). A value in the shell or `src\.env` wins in both scripts. |
| `AM7_PYSVC_MODELS` | `am7-pymodels` volume | model cache; a path makes it a bind mount |
| `AM7_TTS_VOICES` | `${AM7_DATA_DIR}/am7/datagen` (the staged Olio seed) | mounted at `/voices`: `piper_models/<voice>.onnx(.json)` + `female_speaker_0.mp3` (XTTS default speaker). Since 2026-12-22 the default is the seed staging pattern: keep voices in `SEED_STAGING/piper_models` (speaker sample at `SEED_STAGING/female_speaker_0.mp3`); `assemble-seed` copies them into the datagen dir on every `am7-docker-up`, so the next `up` restores them after an `am7-docker-down --reset`. After adding a voice, run `assemble-seed.bat` by hand. No `tts` restart is needed, because Piper loads each voice on first request. |
| `PYSVC_BIND_HOST` | `0.0.0.0` (`.sh`), `127.0.0.1` (`.bat`) | publish address for all five |
| `WORD_SERVER` | `http://wordscore:8004` | app → wordScore URL (`word.server`), by service name. Needs the `wordscore` profile up. |
| `EMBED_/TAG_/FACE_/TTS_/WORDSCORE_HOST_PORT` | 8123/8000/8003/8001/8004 | host ports |

Images: `docker/pysvc/Dockerfile`, one target per service, build context `docker/pysvc` with the scripts
supplied as the named context `tools` (`src/Tools`). By hand:
`docker buildx build --build-context tools=src/Tools --target tts src/docker/pysvc`. Each target ends
with an import smoke test, so a missing or mismatched module fails the build rather than crash-looping
the container.

### 14.3 Pins and why (each measured 2026-11-28)

- **torch trio pinned for every later `pip install`** (`PIP_CONSTRAINT`) so no dependency can swap the
  CUDA build for a PyPI one.
- **torchcodec from `TORCH_INDEX`, not PyPI.** `coqui-tts` refuses to import without it on torch ≥ 2.9,
  and PyPI's `torchcodec 0.17.0` is a CUDA 13 build that cannot load against a CPU torch
  (`Could not load this library: …/libtorchcodec_image.so`).
- **`transformers<5` in `tts`.** `coqui-tts 0.28` declares only `>=4.57`; on 5.x every XTTS request
  500s with `'NoneType' object has no attribute 'get_seq_length'`. 4.57.6 works.
- **`six` in `tts`.** `coqui-tts 0.28` imports it without declaring it.
- **A compiler in `tts`, for the pip step only.** `monotonic-alignment-search` (a `coqui-tts` dependency)
  has no linux/aarch64 wheel, so on the Spark pip builds it from source and fails with
  `No such file or directory: 'gcc'` on `python:3.12-slim`. x86 gets a wheel, which is why the x86 build
  never showed it; a `--platform linux/arm64` cross-build did. `build-essential` is installed and
  purged in the same layer.
- **`coqui-tts` without `[all]`.** The extra adds ja/ko/zh/bn tokenizers `ttsApi.py` never uses — the
  likeliest packages to lack aarch64 wheels.
- `tag` and the others are **unpinned** beyond torch. If the Spark's working tagger venv uses a different
  `transformers` than the image picks, pin it to match:
  `~/ai/services/tagger/venv/bin/pip freeze | grep -E '^(transformers|accelerate|timm)=='`.

### 14.4 What was verified, and where

On the Windows dev box (x86, AMD iGPU → CPU, `AM7_TORCH_INDEX=…/cpu`), 2026-11-28:

- All five images build; all five import smoke tests pass.
- `embed`: `/generate_embedding` → 768-d vector. `wordscore`: `/score` ranks "the quick brown fox"
  below "fox brown quick the" (10.18 vs 11.55). `face`: `/analyze/` on `e2e/media/faceTest.jpg` → full
  age/gender/race/emotion payload. `tts`: Piper (`en_US-lessac-medium`) → 200, 3.7 s MP3 in 0.7 s;
  XTTS cloning from that sample → 200, 2.7 s MP3 in 4.7 s (CPU).
- App path: `POST /rest/word/analyze` as `e2etest_shared` → `am7` → `word.server` → `wordscore`
  container → 200 with both scores (`scratch/pysvc/wordscore-live.mjs`). **This ran with
  `WORD_SERVER=http://wordscore:8004`** — the compose default (`.42:8004`) is the Spark, which is not
  this box, so on the dev box the default returns 404. The rendered `web.xml` carried the override.
- `am7-docker-up.sh` (run under Git Bash) and `am7-docker-up.bat` both start the requested sidecars;
  `auto` GPU resolved to `cpu`; a `--stop` dry run with `ALL_PROFILES` reaches every sidecar container.

**arm64, under QEMU on the same box** (`docker buildx build --platform linux/arm64 … TORCH_INDEX=…/cpu`):
all five targets build and pass their import smoke tests — after the compiler fix above, which this
run is what found. That proves aarch64 wheel resolution for everything except the cu130 torch/torchcodec
wheels themselves; it does not run anything on a GPU.

**Not verified here — check on the Spark:** the cu130 torch/torchcodec wheels on aarch64; GPU visibility in the containers
(`docker exec am7test-embed-1 python -c "import torch; print(torch.cuda.is_available())"`); `tag`
model load and `/tag` (JoyCaption needs ~32 GB in fp32 on CPU, more than this box's Docker VM has);
XTTS with the real `female_speaker_0.mp3`; `uninstall.sh --apply` itself.

### 14.5 Gotchas

- **Docker Desktop lists an `nvidia` runtime on hosts with no NVIDIA GPU.** Layering the GPU file there
  fails at container start: `nvidia-container-cli: initialization error: WSL environment detected but no
  adapters were found`. That is why `auto` also requires host `nvidia-smi -L`.
- **`docker compose build` fails on the Windows box** for every service whose Dockerfile is in a
  subdirectory — `am7-pg` included, so it predates this change: `additional privileges requested: pass
  "--allow=fs.read=docker\\postgres\\Dockerfile"` (compose v5.6.1 bake). `COMPOSE_BAKE=false` does not
  avoid it. Build with `docker buildx build` (command in 14.2), then `up --no-build`. Linux is unaffected.
- `--env-file ./volatile/llmproxy.env` **replaces** compose's default `src/.env`; the wrapper passes it
  only with `--llmproxy` / `--ollama`, so pysvc-only runs still read `src/.env`. With either of those
  flags, export pysvc settings in the shell instead.
- `am7-docker-down --reset --with-models` also deletes `am7test_am7-pymodels`; plain `--reset` keeps it.
- On native Linux (the Spark) `docker-data/` holds files owned by the containers' users — root
  (`certs/`, `am7/store` keystores) and postgres uid 999 (`pg/`, which `ls` may show as `dnsmasq`) — so a
  plain `rm` by your user fails. `am7-docker-down.sh --reset` falls back to deleting them from a throwaway
  root container (a local image, `am7-pg` first, so nothing is pulled); no sudo needed.
- First boot of `tag`/`tts` is slow (downloads); their healthchecks allow 30 / 15 min `start_period`.
  Nothing `depends_on` the sidecars — a feature whose sidecar is down gets a connection error.

### 14.6 `tag` on the AMD GPU (GTR9 dev box: Radeon 8060S, gfx1151) — 2026-12-01

On CPU, `tag` loads JoyCaption (~8B) — formerly in fp32, ~32 GB, the whole WSL VM; it crash-looped 70+ times
under `restart: unless-stopped` and froze Docker until `wsl --shutdown`. It now runs on the iGPU through
WSL2's DirectX bridge, with no ROCm install on the host (only the Adrenalin driver) and under Docker
Desktop's own engine:

- **Selection:** `am7-docker-up.bat --tag` (or `--pysvc`) auto-selects `AM7_PYSVC_GPU=rocm` when
  PCI `1002:1586` is present; the banner reads `gpu=rocm (tag only; others cpu)`. That builds `tag` from the
  `torch-rocm` stage (`AM7_TAG_BASE=torch-rocm`) and layers `docker-compose.pysvc-rocm.yml`
  (`/dev/dxg` + `/usr/lib/wsl:/usr/lib/wsl:ro`). The NVIDIA/Spark path is unchanged: `TAG_BASE` defaults to
  `torch`, and BuildKit never builds the unreferenced `torch-rocm` stage.
- **Only `tag`:** `tts` needs a `torchcodec` matching torch, which AMD's index does not serve.
- **The `torch-rocm` stage** (`docker/pysvc/Dockerfile`, all measured): AMD's
  `torch[device-gfx1151]==2.12.0+rocm7.14.1` from `https://repo.amd.com/rocm/whl-multi-arch/` bundles the
  ROCm runtime and the DXG bridge; `python:3.12-slim-trixie` because the bundled `librocdxg.so.1` needs
  glibc 2.38; **the bundled `librocdxg` hangs the first `hipLaunchKernel` forever** (enumeration and
  `hipMalloc` work; `HSA_ENABLE_INTERRUPT` / `HSA_ENABLE_SDMA` / `GPU_MAX_HW_QUEUES` change nothing), and
  `librocdxg` v1.2.2 from its GitHub release (pinned by sha256) fixes it; the runtime `dlopen()`s
  unversioned names (`librocdxg.so`, `libhsa-runtime64.so`, `libnuma.so`), hence the symlinks.
- **Two tagger bugs that hit every container build, NVIDIA included** (unpinned `transformers` is 5.x):
  JoyCaption's chat template needs string content (`'list object' has no attribute 'replace'` → 500), and
  transformers' hub kernels download Triton code and compile it on the first request
  (`Failed to find C compiler` → 500). Fixed in `image_tagger_api_lg.py` and with `USE_HUB_KERNELS=NO`.
- **Verified:** model load `on device: cuda (rocm, torch.float16)` / `AMD Radeon(TM) 8060S Graphics`,
  0 restarts, `tag` RAM 2.6 GiB (weights on the GPU), a real `/tag` of
  `media/flux/qa/p52-t01-direct.png` → 200 in 28.4 s with correct captions; the default `TAG_BASE=torch`
  target still builds (`torch 2.15.0+cpu`, `tag imports ok`). The NVIDIA image itself was not run here.
- **Known cost:** a ROCm-over-DXG process polls on two threads — ~200% CPU at idle, also measured for a
  bare torch process after one GPU op. The VM's large working set after load is reclaimable page cache
  from reading the weights (`MemAvailable` 27.9 of 32.7 GB).
- **CPU fallback** now loads in bf16 with `low_cpu_mem_usage` (`TAG_CPU_DTYPE=float32` restores fp32);
  untested here, because a ~16 GB CPU load would still squeeze the 32 GB VM.
