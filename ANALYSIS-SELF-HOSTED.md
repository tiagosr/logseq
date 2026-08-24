# Self-Hosted Sync — Change Analysis & Mainline Sync Guide

This document records **every change** made to let a Logseq client connect to a
**self-hosted db-sync server and authenticate with a locally-minted token**
instead of the official Cognito IdP. Its main purpose is to act as a **merge
playbook**: when we rebase/sync this tree against upstream mainline Logseq, use
this file to (a) know exactly which lines are "ours", (b) know which of those
are conflict-prone, and (c) re-apply the invasive ones correctly.

> Line numbers below are "as of this writing". Symbol names are the stable
> anchor — always locate by symbol, not by line.

---

## 1. What this enables

A self-hosted deployment today already had a *partial* foundation (pre-existing,
**not** part of this change):

- `config/get-custom-sync-server-url` — a user-settable sync server URL.
- `config/db-sync-ws-url` / `config/db-sync-http-base` — route sync WS/HTTP to that URL.
- `user-handler/rtc-group?` — returns `true` when a custom URL is set, which
  unlocks the sync/RTC feature gate that otherwise requires a paid "rtc" group.
- `settings/sync-server-url-settings-container` — the UI to set that URL.

What was **missing** was authentication: the client and the server both assumed
a Cognito-issued JWT. This change closes that gap by introducing a **static
sync token** — a self-minted JWT that the server accepts verbatim when it is on
an operator-configured allowlist (`DB_SYNC_STATIC_TOKENS`), and that the client
can be handed from its settings UI.

Net effect: **no Cognito, no AWS, no external IdP** is required to run and use
self-hosted sync.

---

## 2. End-to-end flow

```
mint token (script)          operator sets server env           client settings
─────────────────────        ─────────────────────────          ───────────────
make_static_sync_token.js  →  DB_SYNC_STATIC_TOKENS=<jwt>    →  paste token, Save
  (HS256 JWT: sub,email,
   cognito:username, exp)
```

**Client startup / login:**

1. `config/get-custom-sync-token` reads the token from `localStorage["sync-token"]`.
2. `user-handler/restore-tokens-from-localstorage` sees a static token and calls
   `set-tokens! token token token` (id = access = refresh = the same JWT), then
   publishes `:user/fetch-info-and-graphs`.
3. `user-handler/logged-in?` returns true because a static token is set.
4. `:user/fetch-info-and-graphs` (in `handler/events/ui.cljs`) fetches cloud
   `<user-info` **best-effort** (it will fail for a static identity — that's now
   fine), then fetches remote graphs and starts RTC.
5. Every sync request signs with the static token; the Cognito refresh path is
   short-circuited (see §4 Invariant 2).

**Server request auth:**

1. `worker/auth.cljs` `auth-claims` reads the bearer token from the request.
2. If the token is on the `DB_SYNC_STATIC_TOKENS` allowlist → decode claims
   verbatim (`unsafe-jwt-claims`), **no signature check, no expiry check**.
3. Otherwise → the original Cognito path (`expired-token?` → `verify-jwt`).

**Why id = access = refresh = token matters:** `user-uuid` reads `:sub` from the
*id-token*; the server reads the token from the *Authorization* header. Using the
same JWT in all three slots makes both work without any Cognito-shaped trio.

---

## 3. Change inventory

### 3a. ADDITIVE changes (new symbols/files — low merge risk)

These only *add* definitions. They survive a merge cleanly unless upstream adds
a symbol with the exact same name.

| File | Added |
|------|-------|
| `src/main/frontend/config.cljs` | `get-custom-sync-token`, `set-custom-sync-token!` |
| `src/main/frontend/handler/user.cljs` | `apply-static-sync-token!`, `clear-static-sync-token!` |
| `src/main/frontend/components/settings.cljs` | `sync-token-settings-container`, `self-hosted-sync-settings-container` |
| `deps/db-sync/src/logseq/db_sync/worker/auth.cljs` | `static-token-allowlist`, `static-token-claims` |
| `deps/db-sync/src/logseq/db_sync/node/server.cljs` | 2 `aset` lines wiring `DB_SYNC_STATIC_TOKENS` into `make-env` |
| `deps/db-sync/package.json` | `"make-static-sync-token"` script |
| `deps/db-sync/worker/scripts/make_static_sync_token.js` | **new file** — JWT minter |
| `deps/db-sync/test/logseq/db_sync/worker_auth_test.cljs` | 2 new `deftest`s |
| `src/resources/dicts/en.edn` | 4 i18n keys (`settings.sync-server/token*`) |
| `src/resources/dicts/zh-cn.edn` | 4 i18n keys (zh translations) |

### 3b. INVASIVE changes (existing symbols wrapped/restructured — HIGH merge risk)

These **modify the body of an upstream-owned function**. Every one of them
follows the same shape: *wrap the original body in a static-token guard*. These
are the ones that will conflict on a mainline sync, and the ones you must
re-apply by hand.

| File | Symbol | What we did |
|------|--------|-------------|
| `deps/db-sync/.../worker/auth.cljs` | `auth-claims` | Prepended an `if-let [claims (static-token-claims …)] (p/resolved claims) …` before the expired/verify logic |
| `src/main/frontend/handler/user.cljs` | `logged-in?` | `or`-ed `(seq (config/get-custom-sync-token))` in front of the refresh-token check |
| `src/main/frontend/handler/user.cljs` | `<refresh-id-token&access-token` | Wrapped the whole `go` body in `(if (seq (config/get-custom-sync-token)) (p/resolved nil) <original>)` |
| `src/main/frontend/handler/user.cljs` | `restore-tokens-from-localstorage` | Wrapped the `let` in `(if-let [static-token …] (do … nil) <original let>)` |
| `src/main/frontend/handler/user.cljs` | `<ensure-id&access-token` | Wrapped the `let`/`go` in `(if (seq …) (p/resolved nil) <original>)` |
| `src/main/frontend/handler/user.cljs` | `<ensure-id&access-token!` | Same wrap as above |
| `src/main/frontend/handler/events/ui.cljs` | `:user/fetch-info-and-graphs` | Made cloud `<user-info` best-effort (a `when (map? result …)` guard) so a failed cloud lookup doesn't block graph fetch |
| `src/main/frontend/handler/events/ui.cljs` | `:go/sync-server-settings` | 1-line: open `self-hosted-sync-settings-container` instead of `sync-server-url-settings-container` |

> **Note:** `:user/fetch-info-and-graphs` is the single most likely to drift,
> because upstream frequently touches login/feature-gating logic there. Treat it
> as the #1 merge hotspot.

---

## 4. The invariants (what MUST remain true)

If a merge breaks any of these, self-hosted sync silently stops working.

1. **id = access = refresh = token.** Wherever a static token is applied, all
   three token slots are set to the same value (`set-tokens! t t t`). Do not let
   a refactor split these.

2. **Every Cognito touchpoint short-circuits when a static token is present.**
   The Cognito leaf is `<refresh-tokens` (the HTTP call). The protected
   wrappers are `<refresh-id-token&access-token`, `<ensure-id&access-token`,
   `<ensure-id&access-token!`, and `restore-tokens-from-localstorage`. Because
   all `sync.cljs` callers go through `<ensure-id&access-token!`, guarding that
   one function covers the sync request path. If upstream introduces a **new**
   function that calls `<refresh-tokens` or hits the token endpoint, guard it too.

3. **Cloud `<user-info` is best-effort.** A static identity has no cloud account,
   so the `remoteapi` `user_info` call fails. `:user/fetch-info-and-graphs` must
   not let that failure abort the graph fetch / RTC start.

4. **Server checks the allowlist *before* verification.** In `auth-claims`, the
   `static-token-claims` branch must run before `expired-token?` and
   `verify-jwt`. Reordering it behind `verify-jwt` breaks static tokens (they
   aren't Cognito-signed).

5. **`rtc-group?` stays true for self-hosted.** Pre-existing, but load-bearing:
   `(some? (config/get-custom-sync-server-url))` in `rtc-group?` is the gate that
   lets a self-hosted user into sync at all. If upstream rewrites `rtc-group?`,
   preserve the custom-URL bypass.

6. **Token claims.** A usable token must carry `sub`, `email`, and
   `cognito:username` (the server decodes `cognito:username` for presence; the
   client decodes `:sub` for `user-uuid`). The minter emits all of these plus
   `preferred_username`/`username` fallbacks.

---

## 5. Syncing with mainline — the workflow

`deps/db-sync` is **part of this repo** (not a git submodule), so a mainline sync
is a normal rebase/merge of one tree.

### Step 1 — Classify the conflict

For each conflicted hunk, ask: is the symbol in **§3a (additive)** or **§3b
(invasive)**?

- **Additive** → almost always resolve by **keeping both** (upstream's change +
  our added symbol). Our symbols are new, so there is usually nothing to choose
  between.
- **Invasive** → do **not** blindly take either side. Take **upstream's new body**
  as the base, then **re-apply our wrap** around it (recipes in §6).

### Step 2 — Re-apply the invasive wraps

The universal pattern is:

```clojure
(defn <some-refresh-fn [...]
  (if (seq (config/get-custom-sync-token))     ; ← our guard
    (p/resolved nil)                            ; ← our short-circuit
    ...upstream's (possibly new) body...))      ; ← keep upstream's logic
```

For `auth-claims`, the guard is first and *resolves* rather than returning nil:

```clojure
(if-let [claims (static-token-claims token env)]
  (p/resolved claims)
  ...upstream's expired/verify body...)
```

### Step 3 — Watch for *new* Cognito touchpoints

Upstream may add new functions that call `<refresh-tokens` or read
`get-auth-refresh-token`/`get-auth-id-token` and assume a real IdP. Grep after
every sync:

```
grep -rn "<refresh-tokens\|get-auth-refresh-token\|<user-info\|cognito" src/main/frontend
```

Any new caller on a path a static-token user will hit needs a §4-Invariant-2 guard.

### Step 4 — Verify (see §7)

---

## 6. Per-function re-apply recipes

Copy-paste starting points for each invasive symbol. Replace `<UPSTREAM BODY>`
with whatever upstream's current body is.

**`logged-in?`**
```clojure
(defn logged-in? []
  (or (seq (config/get-custom-sync-token))
      <UPSTREAM BODY>))
```

**`<refresh-id-token&access-token`** (guard returns a resolved promise)
```clojure
(defn <refresh-id-token&access-token []
  (if (seq (config/get-custom-sync-token))
    (p/resolved nil)
    <UPSTREAM BODY>))
```

**`<ensure-id&access-token`** and **`<ensure-id&access-token!`**
```clojure
(defn <ensure-id&access-token []
  (if (seq (config/get-custom-sync-token))
    (p/resolved nil)
    <UPSTREAM BODY>))
```

**`restore-tokens-from-localstorage`** (guard is an `if-let`; the else is upstream's `let`)
```clojure
(defn restore-tokens-from-localstorage []
  (println "restore-tokens-from-localstorage")
  (if-let [static-token (config/get-custom-sync-token)]
    (do
      (set-tokens! static-token static-token static-token)
      (state/pub-event! [:user/fetch-info-and-graphs])
      nil)
    <UPSTREAM let-body>))
```
> ⚠️ Paren-count gotcha: wrapping the original `let` in an `if-let` adds **one**
> open paren that must be closed at the very end of the function. When re-applying,
> verify the whole function balances (a missing `)` here is a compile-time EOF
> error, not a runtime one).

**`auth-claims`** (server)
```clojure
(defn auth-claims [request env]
  (let [token (token-from-request request)]
    (if (string? token)
      (if-let [claims (static-token-claims token env)]
        (p/resolved claims)
        <UPSTREAM expired/verify body>)
      (p/resolved nil))))
```

**`:user/fetch-info-and-graphs`** (most drift-prone)
Keep the invariant (§4.3): wrap the cloud `<user-info` result handling so a
non-map / `ExceptionInfo` result is simply skipped, and the graph-fetch block
(`logged-in?` + `rtc-group?`/`welcome`) still runs.

**`:go/sync-server-settings`**
Point the dialog at `settings/self-hosted-sync-settings-container` (which renders
both the URL and token sections).

---

## 7. Verification checklist (run after EVERY mainline sync)

**Server (in `deps/db-sync/`):**
```bash
clojure -M:test run            # worker_auth_test + rest; expect 0 failures
# E2E: mint a token, start the adapter, hit /graphs
node worker/scripts/make_static_sync_token.js --username alice --email a@x.com
DB_SYNC_PORT=8899 DB_SYNC_DATA_DIR=/tmp/x \
  DB_SYNC_STATIC_TOKENS=<token> node worker/dist/node-adapter.js &
curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer <token>" http://127.0.0.1:8899/graphs   # want 200
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:8899/graphs                                     # want 401
```

**Client (repo root):**
```bash
clojure -M:test compile test   # must be 0 errors (catches the paren/EOF class of bugs)
# Targeted tests (each in its own node process):
LOGSEQ_STABLE_IDENTS=1 node static/tests.js -n frontend.handler.user-test
LOGSEQ_STABLE_IDENTS=1 node static/tests.js -n frontend.config-test
LOGSEQ_STABLE_IDENTS=1 node static/tests.js -n frontend.handler.auth-test
LOGSEQ_STABLE_IDENTS=1 node static/tests.js -n frontend.handler.db-based.sync-test
```

**Manual smoke test (the real acceptance test):**
1. Start a self-hosted adapter with `DB_SYNC_STATIC_TOKENS=<token>`.
2. In the client, Settings → *Self-Hosted Sync*: set the server URL **and** paste
   the token, Save.
3. Confirm the graph list loads and RTC starts **without** any Cognito login.
4. Clear the token → confirm it falls back to the normal (logged-out) state.

> Note on running the *full* client suite: running all namespaces in a **single**
> node process can crash on a stray DOM timer from an unrelated test (e.g.
> `frontend.components.block.reactivity-test`). That is a harness artifact, not a
> real failure — the real runner isolates each namespace in its own process.

---

## 8. Operational guide (how to actually use it)

**1. Mint a token** (one per user/identity):
```bash
cd deps/db-sync
node worker/scripts/make_static_sync_token.js --username alice --email alice@example.com --print-env
# → prints the JWT, plus a DB_SYNC_STATIC_TOKENS=... line
```
Options: `--sub <uuid>` (fix the user id), `--days <n>` (lifetime, default
100y), `--secret <s>` (HS256 key — not verified server-side, any value works).

**2. Configure the server:**
```bash
export DB_SYNC_STATIC_TOKENS="<token1>,<token2>,..."   # comma-separate multiple users
```

**3. Configure the client:** Settings → *Self-Hosted Sync* → set the server URL
and paste the matching token, then Save. The token is stored only in that
browser's `localStorage["sync-token"]`.

---

## 9. Known limitations / follow-ups

- **Invalid (non-allowlisted, non-JWT) tokens return HTTP 500, not 401.**
  Pre-existing: `authorization/verify-jwt` throws synchronously for a
  non-3-part token, before `p/catch` can map it to a recoverable error. Out of
  scope here, but worth a separate fix.
- **The token is a bearer secret in `localStorage`.** Anyone with browser access
  can read it. Acceptable for a self-hosted/trusted deployment; document it for
  users.
- **No per-token revocation.** Revoking = removing the token from
  `DB_SYNC_STATIC_TOKENS` and restarting the server.
- **CLI (`logseq` command) is a separate OCaml codebase with separate token
  storage.** It does **not** read the app's `localStorage["sync-token"]`. It can
  still do the same self-hosted flow, but configured independently via
  `~/.logseq/cli.edn` — see §9.1.
- **`cognito:username` decoding** on the server assumes the claim is present;
  the minter always sets it, but a hand-rolled token that omits it will break
  presence display.

### 9.1 CLI self-hosted flow (reference / bookkeeping)

The CLI (`cli/lib/*.ml`, OCaml) is **independent** of the ClojureScript
desktop/web client: different language, different token store, different config
surface. It does **not** share `localStorage`. But it already has the two
capabilities the static-token flow needs, so **no CLI code change is required**
for this feature — it only needs configuration.

**Token + endpoint storage (CLI side):** `~/.logseq/cli.edn`
```edn
{:ws-url     "ws://your-server/sync/%s"   ; or wss://
 :http-base  "https://your-server"
 :id-token     "<your-static-jwt>"
 :access-token "<your-static-jwt>"
 :refresh-token "<your-static-jwt>"}
```
- `:ws-url` / `:http-base` point the sync traffic at the self-hosted server
  (defaults are the official `api.logseq.io`, `cli/lib/cli_config.ml:53-54`).
- `:id-token` / `:access-token` / `:refresh-token` supply the bearer token
  directly (`cli/lib/cli_config.ml:344-355`, stored on the config at `:438-440`).
  Setting **any one** is enough; setting all three to the same JWT mirrors the
  client's `set-tokens! t t t` and is the cleanest.
- Env-var equivalents exist for the endpoints (`LOGSEQ_CLI_WS_URL`,
  `LOGSEQ_CLI_HTTP_BASE`) but **not** for the tokens — tokens are file-only.

**Why a config token skips Cognito (the short-circuit):**
- `cli/lib/sync.ml:309-316` `should_resolve_auth_file` returns `false` when a
  runtime auth state (the config tokens) is present, so the CLI never reads
  `~/.logseq/auth.json` and never runs `logseq login` / a token refresh.
- `cli/lib/auth_state.ml:209-226` `config_auth` + `:584-596` `resolve_auth`
  return the config token immediately, bypassing the Cognito token endpoint
  (`refresh_auth`, `auth_state.ml:382`).
- `cli/lib/sync.ml:329-338` `prepare_worker_runtime` forwards the auth state to
  the db-worker-node (`thread_api_sync_app_state`), which uses it as the bearer
  on sync requests.

**Server side is shared:** the same `deps/db-sync` server accepts the CLI's
token via `DB_SYNC_STATIC_TOKENS` exactly as it does the app's. No CLI-specific
server work.

**Bookkeeping caveat — two independent token stores:**

| Surface | Where the token lives | How it's set |
|---------|----------------------|-------------|
| Desktop / Web | `localStorage["sync-token"]` | Settings → *Self-Hosted Sync* UI |
| CLI | `~/.logseq/cli.edn` (`:id-token`/`:access-token`/`:refresh-token`) | Edit the file (or `logseq config`) |

They do **not** share state. Both must be on the server's
`DB_SYNC_STATIC_TOKENS` allowlist (or be the same token). When minting, either
issue one token and reuse it in both places, or issue one per surface and list
them comma-separated on the server.

---

## Appendix — full file list

```
deps/db-sync/package.json
deps/db-sync/src/logseq/db_sync/node/server.cljs
deps/db-sync/src/logseq/db_sync/worker/auth.cljs
deps/db-sync/test/logseq/db_sync/worker_auth_test.cljs
deps/db-sync/worker/scripts/make_static_sync_token.js   (new)
src/main/frontend/components/settings.cljs
src/main/frontend/config.cljs
src/main/frontend/handler/events/ui.cljs
src/main/frontend/handler/user.cljs
src/resources/dicts/en.edn
src/resources/dicts/zh-cn.edn
```
