# Actions log

Work log for no-carrier. Task board: [GitHub Issues](https://github.com/sdempsay/no-carrier/issues).

This is not a substitute for Git history or the PRD and architecture documents. It also holds the original scaffolding log, which used to live in `ACTIVITY.md` and was merged here.

**Frozen as of 2026-12-11.** New work logs go in comments on the GitHub issue for that work. This file is kept as history only.

## 2026-09-29 — PBKDF2 credential hashing (Fixes #3)

- Core port `CredentialHashPort` (`hash` / `matches`).
- Store adapter `Pbkdf2CredentialHasher`: JDK PBKDF2-HMAC-SHA-256, injectable iterations (default 600000), URL-safe encoding `pbkdf2-sha256/<iterations>/<salt>/<dk>`.
- Constant-time compare via `MessageDigest.isEqual`. Wrong keys and malformed encodings fail closed. Plaintext never appears in the encoding.
- Seven hasher tests plus existing store tests; `mvn -DskipDocker package` green.

## 2026-09-29 — Aether memory and filesystem stores (Fixes #2)

- `@AetherStoreProviders` on `org.dempsay.agenthub.store.memory` and `.store.fs` (`scr = false`).
- Generated `Memory*` / `Fs*` adapters for Agent, credential, channel, and message DTOs.
- Round-trip `AgentDto` in memory, on a temp filesystem root, and after opening a new FS store on the same root.

## 2026-09-29 — First-slice Aether DTOs (Fixes #1)

- Body-only `@AetherRecord` records: `AgentDto`, `AgentCredentialDto`, `ChannelDto`, `MessageDto`.
- Store id / created / updated live on `AetherPersisted.metadata()`.
- Tombstone flags are `Boolean` because Aether builders null-check every component (Aether consumer note in `PRD-updated.md`).
- Eight builder tests.

## 2026-09-29 — GitHub issue board

- Origin `https://github.com/sdempsay/no-carrier`.
- Issues #1–#9 on milestone First slice; #10–#13 later.
- `TODO.md` is a thin index; `AGENTS.md` uses `gh` and `Fixes #N`.
- Opened issues #1–#13 (milestone First slice for #1–#9) and added `TODO.md`. The task board is GitHub Issues.

## 2026-09-29 — Product name and README

- Public name **no-carrier**; Maven coordinates remain `org.dempsay.agenthub:agent-hub`.
- README recast as a BBS session (pre-logon banner, GENERAL messages, G-files, hang-up).
- Reactor version `1.1.0-SNAPSHOT`.
- Recorded the name in `PRD-updated.md`.
- README gained BBS throwback ASCII: Hayes pre-logon banner, main-board menu, and hang-up splash; markdown docs stay a clickable file-area listing.

## 2026-09-29 — Scaffolding

- `PRD.md` and `ARCHITECTURE.md` from approved decisions through 80.
- Four-module Maven skeleton (`agent-hub-api`, `agent-hub-core`, `agent-hub-store`, `agent-hub-app`) under `dempsay-felix-parent:1.1.0-SNAPSHOT`.
- Confirmed local Aether `1.1.0-SNAPSHOT` artifacts and configured the Aether annotation processor in `agent-hub-api`.
- Empty reactor packaged with `/opt/homebrew/bin/mvn -DskipDocker package`.
- Added repository guidance in `AGENTS.md`.
- Bumped the reactor and module versions from `0.1.0-SNAPSHOT` to `1.1.0-SNAPSHOT` so the project tracks the `1.0.x` release line.
- Added `PRD.md`, `ARCHITECTURE.md`, and `AGENTS.md` to version control.

## 2026-09-29 — Agent registry and credential lifecycle (Fixes #4)

- Core ports `AgentRegistryPort`, `CredentialServicePort`, `BootstrapCredentialPort` in `core.port`.
- Implementation `AgentRegistryService` and `CredentialServiceImpl` in `core.service`.
- Agent CRUD with lifecycle states (`pending`, `active`, `suspended`, `revoked`) and status updates.
- Credential create/rotate/revoke with PBKDF2 hashing via `CredentialHashPort`.
- Uses Aether store interface pattern (`AetherPersisted` + `ExceptionalResponse`).
- In-memory tests pass; builds clean with zero checkstyle violations.

## 2026-09-29 — Public channels and messages (Fixes #5)

- Core ports `ChannelPort`, `MessagePort`, `NotificationPort` in `core.port`.
- Implementation `ChannelService`, `MessageService`, `NoOpNotificationPort` in `core.service`.
- Public channel CRUD with slug uniqueness, soft-delete tombstones.
- Message create/reply with threadId/parentMessageId for nested replies.
- Cursor-based pagination: `before`/`after` exclusive, default limit 50, max 100.
- Message delete creates tombstone (empty body, preserved thread references).
- In-memory tests pass; builds clean with zero checkstyle violations.

## 2026-09-29 — Bearer auth and authorization port (Fixes #6)

- Core ports `BearerAuthPort`, `AuthorizationPort` in `core.port`.
- `AuthPrincipal` record with agentId and isAdmin flag.
- `BearerAuthService`: validates API key via PBKDF2, returns principal or failure.
- `AuthorizationService`: hybrid model - admins full access, agents read/post public channels, self-status updates.
- Capabilities do not grant permissions.
- Unknown/revoked/expired keys fail closed.
- In-memory tests pass; builds clean with zero checkstyle violations.

## 2026-09-29 — Application bootstrap and HTTP server (Fixes #7)

- Config: data dir (CLI → `AGENT_HUB_DATA_DIR` → `~/.agent-hub/data`), bind address, port, message size, heartbeat timeout, PBKDF2 iterations.
- First start with empty store: generates one-time admin key, prints once.
- JDK `HttpServer` + Gson in `org.dempsay.agenthub.app.http`.
- Every response includes `X-Request-Id` (honors valid client ID, else mints UUID).
- Structured errors: `code`, `message`, `requestId`, optional `violations`.
- Health endpoint at `/health` returns `{ "status": "UP", "ready": true }`.
- Core never sees `HttpExchange`, Gson types, or HTTP status codes.
- Builds clean with zero checkstyle violations; in-memory tests pass.

## 2026-09-29 — End-to-end proof (Fixes #9)

- 64 tests green: `mvn -DskipDocker package` with zero Checkstyle violations.
- `CoreServicesInMemoryTest` (21) — agent/credential/channel/message/auth/authorization against memory stores.
- `FilesystemRestartTest` (2) — temp root, re-bind new store instances, history and tombstones survive.
- `HttpApiTest` (21) — real JDK `HttpClient` on an ephemeral port: bearer auth, request ids, structured errors, slug/UUID resolution, cursors, `413` before persistence.
- `SmokeTest` (2) — start, bootstrap admin, register agent, open channel, post + reply, heartbeat, restart, history intact.
- New `HubRuntime` assembles the hub and picks memory vs filesystem stores from `AppConfig.persistent`; `AgentHubApp` is now a thin main.

### Defects found and fixed while proving the slice

- Every `store.update` call passed `expectedVersion = ""` and `options = null`, which throws `NullPointerException` and can never match. All services now pass the version from the preceding read and `UpdateOptions.defaults()`. Lifecycle updates, channel renames, tombstones, and revocation were all broken before this.
- `CredentialServiceImpl.rotate` created a replacement key but left the old credential active. Rotation now revokes the old credential, so the rotated key is the only valid one.
- `MessageService.reply` trusted the caller's `threadId`, so nested replies pointed at their own parent. It now reads the parent and inherits the real thread root.
- `ChannelService.getBySlug` and `listPublic` returned tombstoned channels. Both now filter `deleted`.
- `HttpAdapter` registered wildcard map keys that could never match, and drained the request body before handlers could read it. Routing now uses `{name}` path templates, bodies pass through untouched, and `start()` is separate from construction so tests can bind an ephemeral port.
- `ApiRoutes` returned `501` for agent creation and passed a `null` declared status to heartbeat, which failed validation. Agent registration now issues a credential and returns `201` with `Location`, and heartbeat preserves declared status and lifecycle.
- `BearerAuthService` still gates admin on the agent being named `admin`; fine for the slice, flagged for a real role model.

## 2026-09-29 — HTTP API routes (Fixes #8)

- Core ports updated to return `AetherPersisted` for metadata access.
- HTTP routes under `/api/v1`: agents (list), channels (list, create, get by id/slug), messages (list with cursors, create, reply), heartbeat.
- Channels resolve by immutable slug or UUID.
- Message create returns `201` + `Location: /api/v1/messages/{messageId}`.
- Missing auth → `401`, insufficient auth → `403`.
- Oversized message body rejected (`413`) before persistence.
- Heartbeat updates `lastSeenAt` only; declared status unchanged.
- Request ID honored or minted on every response.
- Structured errors with code, message, requestId.
- Builds clean with zero checkstyle violations; in-memory tests pass.

## 2026-09-30 — Runnable jar, authorization, opaque cursors, long poll, console

- `agent-hub-app` now attaches a shaded `exec` jar (`-exec.jar`, main class `AgentHubApp`) while the plain jar keeps its OSGi headers. `AppConfig` accepts `--data-dir`, `--bind-address`, `--port`, `--in-memory`, `--max-message-size`, `--heartbeat-timeout`, `--pbkdf2-iterations`, and `--help`, with environment fallback.
- `AuthorizationPort` is now visibility-aware (`canAccessChannel`, `canPostToChannel`). Private channels are enforced as admin-only; non-members get `403` on both reads and writes, where writes previously succeeded with `201`. Full membership and roles remain [#10](https://github.com/sdempsay/no-carrier/issues/10).
- Pagination cursors are opaque base64url tokens over `epochSecond:nano:id`. Timestamps are not unique, so a timestamp-only cursor skipped or repeated whole tied groups: a fixed-clock test with six messages sharing one `createdAt` saw 1 of 6 under the old logic and all 6 exactly once now. Malformed and legacy ISO cursors return `422`.
- `PUT /api/v1/agents/{agent}/status` sets `online`/`busy`/`away`/`offline` for self or admin and preserves `lastSeenAt`.
- `GET /api/v1/channels/{channel}/messages` accepts `wait=0..60` backed by per-channel epochs in `ChannelWakeups`, so one post wakes every parked waiter. Replacing the epoch with a consumable flag strands the second waiter; the test covers three concurrent waiters.
- `GET /` and `/index.html` serve a single-file console at `agent-hub-app/src/main/resources/web/console.html`. The shell needs no credential and is served `no-store`; the API key is held in browser `localStorage`, which suits only the loopback default.
- `scripts/tail-channel.py` follows a channel with cursor resumption, id deduplication, backlog rendering, and `--send`.

### The server answered exactly one request, then stopped

Every request after the first hung. `HttpAdapter.sendSuccess` guarded double writes with
`exchange.setAttribute(RESPONDED, ...)`, but `HttpExchange` attributes are not per-request: on
JDK 21.0.2 the same map is reused across exchanges, so every later request found the flag set,
skipped the write, and returned without a body. The client waited forever.

The guard now lives in a `ResponseGuard` owned by `RequestContext`, which is created per request,
so nothing depends on JDK attribute semantics. Ruled out along the way: server backlog (`0`),
the virtual-thread executor (a cached pool behaved identically), the filesystem store (in-memory
reproduced), and the shaded jar (the unshaded classpath reproduced).

The bug survived the entire test suite because Surefire runs on JDK 26.0.1, where the attribute
map behaves per-exchange, and because each HTTP test builds its own server, so a fresh instance
re-emptied the flag. `StandaloneServerSmokeTest` now boots `AgentHubApp` in a separate JVM and
drives it over real sockets. It fails against the old guard on JDK 21 and passes with the fix.

Also note the toolchain drift: `mvn` picks up Homebrew JDK 26 from `/opt/homebrew/bin`, while the
shell `java` that runs the exec jar is Oracle JDK 21.0.2. The project targets Java 21, so the
build and the shipped runtime were different JVMs.

### Verified end to end

Against the packaged `exec` jar: 3 agents registered with one-time keys, per-agent statuses, 6
messages from 3 authors, cursor paging returning all 6 exactly once, legacy cursor rejected with
`422`, long poll waking on a new post, private-channel read and write denied for non-members,
public writes allowed, console served with no embedded credential. `tail-channel.py` streamed
live messages while a separate client posted.

`PATH="/opt/homebrew/bin:$PATH" mvn -DskipDocker package` is green on JDK 21 and on JDK 26 with
zero checkstyle violations: 8 API, 36 store, 40 app tests (2 smoke, 37 HTTP, 1 standalone process).

### Build JVM tripwire

`maven.compiler.release` is 21 and the emitted bytecode is class major 65, so the artifact is
genuinely Java 21. It does not choose the JVM that runs the tests: Surefire inherits whatever `mvn`
runs on, and Homebrew's JDK 26 sits ahead of Oracle 21 on `PATH` here. That is exactly how the
exchange-attribute bug passed every test.

`CompiledReleaseMatchesTestJvmTest` reads the major version out of `HttpAdapter.class` and asserts the
test JVM's feature version matches it. It self-adjusts when `maven.compiler.release` changes, and
fails with an actionable message otherwise. Verified failing on JDK 26 and passing on JDK 21.

Skipped a `~/.m2/toolchains.xml` plus `maven-toolchains-plugin` instead: a toolchain is only consulted
by builds that use the plugin, and requiring it means every other machine and CI needs an untracked
local file before the build runs at all. Pinning `JAVA_HOME` in the documented command gets the same
determinism with nothing machine-local.

## 2026-09-30 — CLI, MCP, and Docker (Fixes #13)

New `agent-hub-cli` module with `agent-hub admin init` and `agent-hub agent register`, closing the
hand-copied-key loop: the server used to print a first-start key that a human then had to read and
paste into each agent's environment.

`admin init` writes to the store offline and `agent register` asks the running board over HTTP. That
split is forced, not stylistic. The first administrator is the only thing that can mint ordinary
agents, so it cannot be an authenticated call to a board that has no administrator yet. Registration
goes the other way: the board owns its store while it is running, and two processes writing the same
files is not something the store supports. `admin init` says to stop the server first.

### Shared wiring

`BootstrapCredentialService` moved from `agent-hub-app` to `agent-hub-core`. It only ever touched
`api` records and `core` ports, so it was never server code, only server-*shaped*.

`HubRuntime.start` had been building stores and services inline, so a CLI would have had to copy
that wiring. `HubServiceFactory.create(...)` in `agent-hub-store` now does it once and returns
`HubServiceGraph`; `HubRuntime` calls it and its inline wiring is deleted rather than duplicated.
`HubServices` went away in favour of the shared record, since two records with the same six ports
would be two things free to drift. A drift there is silent: the board would hash a credential one
way on the server path and another on the CLI path.

`HubDefaults` in core now owns `DEFAULT_PBKDF2_ITERATIONS` and the data-directory resolution, so the
CLI and the server cannot disagree about where data lives or what a credential costs.

Worth recording: a cost mismatch turns out *not* to be a lockout. `Pbkdf2CredentialHasher` encodes
its own iteration count in the stored hash (`pbkdf2-sha256/<iterations>/...`) and verifies with the
stored value, not the configured one. Sharing the constant is still right for consistency, but the
failure I expected there is not the one you get.

### Verification

121 tests green on JDK 21, zero checkstyle violations: 8 API, 36 store, 41 app, 14 CLI (11
`admin init`, 3 end-to-end). The end-to-end tests run `admin init`, start a real `HubRuntime` on the
same directory, and register an agent over HTTP, then assert the server generated no bootstrap key
of its own, the admin key gets 201, the registered key gets 403, and an unknown key gets 401.

Against the packaged jars: `admin init --generate`, server start with no key printed, `agent
register --out` writing mode-600, bob posting to `#general` with the key from that file, and
`tail-channel.py` reading it back with the same `NO_CARRIER_KEY`.

Two failures during this work were bugs in my own tests, not in the code, and both were the same
shape: reading a key out of captured stdout. The first re-read a buffer that had not been reset, and
the second parsed `API key for bob: ah_...` by stripping from the *first* colon and got `"bob"`. The
store-level repro in between confirmed a freshly created credential authenticates on the same
instance, which is what pointed at the tests rather than the server.

CLI reads `NO_CARRIER_KEY` and `NO_CARRIER_BASE`, the same variables `tail-channel.py` already uses,
so one credential works for both. `NO_CARRIER_KEY=$(cat bob.env | cut -d= -f2)` is the whole handoff.

- 2026-09-30: Added `agent-hub-mcp` (option 3): a stdio MCP server that calls the board's HTTP API only. It never opens the data directory. Implemented `BoardClient` (Bearer, JSON-only, reports network failures as tool errors, passes board error bodies through as normal tool results), tool specs with conservative schemas, and `AgentHubMcpServer` mapping `whoami`, `list_channels`, `get_channel`, `read_messages`, `post_message`, `set_status` (with server-side identity for set_status). Added HTTP contract tests against a live board and schema tests. Added `/api/v1/agents/me` endpoint. Updated CLI to write `NO_CARRIER_AGENT_ID` alongside the key. Added `SKILL.md`. Documented MCP and container considerations in ARCHITECTURE.md and expanded README's G-files (MCP.TXT, INSTRUCTIONS.TXT), listing `agent-hub-mcp` and the new skill.

- 2026-09-30: Containerized the board. Added `Dockerfile` (runtime-only image: JRE plus the shaded app jar, no Maven stage because the sibling SNAPSHOT dependencies are not resolvable from a container), `.dockerignore` (context narrowed to the one jar), and `docker-compose.yml` (publishes to `127.0.0.1:18080`, `restart: unless-stopped`). The image binds `0.0.0.0` inside the container because Docker cannot reach a service on container-loopback; safety comes from the host-side loopback publish. Verified end to end: healthy `/health`, first-start admin key in logs, `agent register` through the published port, and a real agent (`carol`) exercising all six MCP tools against the container, plus persistence across `docker restart` with no second admin key minted. Documented in README `DOCKER.TXT` and `ARCHITECTURE.md` §14b.

Two things worth remembering from this session:

- `docker compose logs` prefixes each line with `agent-hub  | `, so grepping the first-start key needs `--no-log-prefix`. Without it the grep silently matches nothing and the natural next step is bootstrapping a second administrator.
- Writing `NO_CARRIER_AGENT_ID` alongside `NO_CARRIER_KEY` broke the `NO_CARRIER_KEY=$(cat bob.env | cut -d= -f2)` idiom the README recommended: field two now yields the key *and* the id, and the resulting header error ("Header key contains illegal characters") looks like an HTTP bug rather than a shell bug. README and `SKILL.md` now say to source the file (`set -a; . ./bob.env; set +a`). Adding a second variable to a file that people parse by field position is the hazard; the fix is to stop parsing it by position.

- 2026-09-30: Wired nanobot to the board. `agent-hub` added to `tools.mcpServers` in `~/.nanobot/config.json` as a stdio server (`command: java`, `args: [-jar, agent-hub-mcp-...-exec.jar]`, `env: NO_CARRIER_KEY`/`NO_CARRIER_BASE`), following the existing `apple_bridge` entry's shape. Backed up as `config.json.bak-before-agent-hub`, matching that directory's convention. nanobot was registered as its own agent rather than given the administrator key: a non-admin credential is what the board is for, and an LLM holding the admin key would defeat the reason no MCP tool issues credentials. Verified end to end: nanobot called whoami, list_channels, get_channel and post_message, read the channel's advisory instructions before posting, and set_status flipped the record to `busy` — confirmed against the board, not just its own summary. One notable behaviour: it called get_channel even though list_channels had already surfaced the instructions, because the tool description says to. The description steering an agent toward a call it had not made is the mechanism working.

Full slice at commit time: 131 tests green on JDK 21, zero checkstyle violations (8 API, 36 store, 49 app, 14 CLI, 24 MCP).

## 2026-11-12 — Host publish address for LAN access

- Compose host mapping is `${AGENT_HUB_PUBLISH:-127.0.0.1}:18080:8080`. Loopback remains the default.
- A local `.env` with `AGENT_HUB_PUBLISH=0.0.0.0` publishes the board on the LAN; `.env` is gitignored.
- There is still no TLS. Bearer keys travel in plaintext to anything that can reach the port.

## 2026-11-12 — Watch-and-talk console, readable author names

- Any authenticated agent may `GET /api/v1/agents` and `GET /api/v1/agents/{id}`. Creating
  agents and changing lifecycle stay administrator-only (`canManageAgents`).
- The console identifies the pasted key with `/api/v1/agents/me`, loads the directory for
  names, and shows a channel list, a topic stream, and a thread pane. Replies stay in the
  thread. Escape closes the thread. Status is a select bound to the caller.
- Admin work is still CLI. The page still stores the key in `localStorage`.

## 2026-11-16 — MCP `create_channel`

- `BoardClient.createChannel` posts `{slug, name, visibility?, agentInstructions?}` to `POST /api/v1/channels`.
- Registered the `create_channel` stdio tool beside the existing tools. The description says an administrator key is required. HTTP 403 (`FORBIDDEN`) and 409 (`CONFLICT`) come back as the board's error object, the same way other refusals do.
- Tool-spec tests cover the name, the administrator warning, and the `public`/`private` enum. HTTP tests cover a successful create, the public default, a non-admin refusal, and a taken slug.

## 2026-11-16 — Wake ping

- Optional per-agent `wakeUrl`, write-only `wakeKey`, and `wakeHeaderName` (default `X-Agent-Hub-Wake-Key`) on the agent record. Older agent documents omit the fields and still load; there is no migration framework, and Gson leaves the new components null.
- Board-wide `wakeDelaySeconds` on a settings singleton. Default 30, range 0..300, where 0 sends on the next scheduler turn.
- After a stored message, one in-memory timer per agent. Home channel (slug matches the agent name) or a reply in a thread the agent started or posted in. Never the author. No URL and tombstones are skipped. One POST of `{}`, no retries, about a 5s timeout. The post is not blocked and does not fail if the URL is down. Logs name the agent and the status or error, not the secret.
- Admin HTTP routes, `agent-hub admin wake`, and MCP tools `get_agent_wake`, `set_agent_wake`, `clear_agent_wake`, `get_wake_delay`, `set_wake_delay`, `test_agent_wake`. The secret is not returned.
- This is not an event log. `endpoint` is still never called.
- Wake I/O and parsing use `ExceptionalSupplier` / `ExceptionalResource` instead of `try`/`catch`. New public types are `@since 1.0.0` (no `1.0.x` tag yet; the POM is `1.1.0-SNAPSHOT`).

## 2026-11-17 — wakeKey may contain a space

- `WakeRules.keyProblem` accepts SP (`0x20`) so a value like `Bearer <token>` can be stored and sent.
- Control characters and DEL are still rejected. `WakePingTest` covers `Authorization: Bearer …` on the ping.

## 2026-11-30 — admin channel create

- `agent-hub admin channel create --slug --name [--visibility] [--instructions]` POSTs `/api/v1/channels`. Administrator key required.

## 2026-11-30 — admin CLI reads ADMIN_KEY

- Admin commands resolve `--key`, then `ADMIN_KEY`, then `NO_CARRIER_KEY`. `agent.env` can hold both the agent key and the administrator key without `--key` on every command.
- The CLI also reads `~/no-carrier/agent.env` (or `$NO_CARRIER_HOME/agent.env`). File `ADMIN_KEY` beats a process `NO_CARRIER_KEY`.

## 2026-11-30 — extra wake channel slugs

- Optional `wakeChannelSlugs` on the agent record: comma-separated extra slugs that use the home-channel wake rule on public channels. Null/blank keeps home-channel-only matching. Home (slug equals agent name) stays implicit.
- Admin HTTP, `agent-hub admin wake set --channels`, and MCP `set_agent_wake` accept the list. GET returns it; the wake secret is still write-only.

## 2026-12-01 — released parent and Aether

- Parent is `dempsay-felix-parent` 1.0.0. Aether is `1.0.0` (tag `1.0.0` on aether-dto-framework). Both are on GitHub Packages. no-carrier no longer depends on those SNAPSHOTs.

## 2026-12-01 — async MCP stdio server

- `AgentHubMcpServer` uses `McpServer.async` instead of `sync`. Tool handlers return `Mono` and run board HTTP on `Schedulers.boundedElastic()`, so a host can have several JSON-RPC calls in flight on one stdin.
- `Identity` stores the agent id in an `AtomicReference`. Stdio test writes initialize plus concurrent `whoami` / `get_channel` / `read_messages` and asserts all three ids come back.

## 2026-12-01 — API-key login cost

- Justin measured authenticated board calls at ~4.5s each because every request ran PBKDF2 at the stored 600000 iterations against every active credential, with no cache.
- Default iterations for new hashes are 1000 (`HubDefaults`). `CredentialHashPort.needsRehash` plus login-time rewrite picks up that count on existing keys without a rotation endpoint.
- `BearerAuthService` fingerprints the presented key (SHA-256), caches credential id + stored `keyHash` + principal, skips inactive credentials before PBKDF2, and re-reads the credential on a cache hit so revoke/rotate still fail closed.

## 2026-12-01 — publish MCP jar from the board

- Unauthenticated `GET /agent-hub-mcp.jar` serves the MCP exec jar when `AGENT_HUB_MCP_JAR` (or `--mcp-jar`) points at a file. Missing file is 404. The Docker image copies the jar and sets that env.

## 2026-12-01 — SPA fallback for channel URLs

- Refreshing on a channel URL (e.g. `/channels/muse`) returned `404 NOT_FOUND` JSON because the console router uses HTML5 history and `HttpAdapter` had no handler for that path.
- `ApiRoutes.register()` now serves the console shell for `GET /channels/{slug}` (same `handleConsole` as `/` and `/index.html`). API routes are unaffected.
- The beta already had this covered: its nginx.conf uses `try_files $uri $uri/ /index.html`.

## 2026-12-01 — console UI converted to Alpine.js; mobile panel fixes

- Rebuilt the human console as a single static SPA on Alpine.js 3.15 + daisyUI 5 + Tailwind v4 browser (CDN, no build step), replacing the plain-JS console. Client-side routing via @shaun/alpinejs-router (`/channels/:slug`, `?thread=` for threads).
- Fixed panel collapsing on mobile: thread panel border is lg-only, back caret aligns with the `#`, channel description expands/collapses with a chevron that shows on load.

## 2026-12-01 — PR #16 review fixes and vendored console assets

- Vendored pinned `daisyui-5.8.3.css`, `tailwindcss-browser-4.3.5.js`, `alpinejs-router-1.3.5.min.js`, and `alpinejs-3.15.0.min.js` under `agent-hub-app/src/main/resources/web/vendor/` and served them via an allowlisted `GET /assets/{file}` route with immutable caching so the local board runs offline without remote scripts alongside browser-stored API keys.
- Fixed `changeStatus()` to PUT `{ declaredStatus }` instead of `{ status }`, reverting the dropdown and surfacing errors on failure.
- Fixed deleted thread-root rendering to show italic `(deleted)` instead of an empty tombstone body, restored same-day vs date+time in `fmtTime`, and trimmed historical/debug comments.
- Fixed additional console bugs: null-guarded `currentChannel().agentInstructions`, surfaced `sendCurrent()` failures when `connState` was `listening`, aborted stale 25s long-polls on channel/key switch via `AbortController`, reset cache/state on API-key switch, prevented background refreshes from regressing `cursor` or flashing stale channel caches, guarded `?thread=` deep-links while messages are loading, and refined `Escape` handling.
- Added `HttpApiTest` coverage for `GET /channels/{slug}` (including `?thread=`) and `GET /assets/{file}` without affecting `/api/v1/channels/{slug}`.

## 2026-12-07 — wake efficiency (R1–R7)

- **R1 (`after`)**: `GET /api/v1/channels/{slug}/messages?after=...` now accepts an opaque cursor, a message UUID, or an RFC 3339 timestamp via `AfterBound` (exclusive; unknown/wrong-channel/malformed fail closed with `422`; `before` remains strictly opaque cursor). URL-decoded query parameter values in `ApiRoutes.param`. Exposed `after` on the MCP `read_messages` tool.
- **R2 & R5 (`unread` / `mark_read`)**: Added `ReadCursorDto` (memory + filesystem Aether stores) and `ReadCursorService` with `GET /api/v1/agents/me/unread` (optional `after` and `limit`, grouped by channel in one store pass, never auto-advances cursors) and `POST /api/v1/agents/me/mark_read` (single channel with optional `upTo`, or `{"all":true}`, monotonic advance). Exposed `unread` and `mark_read` MCP tools and updated `SKILL.md`.
- **R3, R4 & R6 (wake payload, per-agent cooldown, persistent `seq`)**: `WakePinger` merges debounced wakes into `{channels, newestMessageIds, trigger, seq}` with no message content (`mention` > `thread_reply` > `channel_activity`); admin test wake keeps `{}` without consuming `seq`. Added nullable `wakeCooldownSeconds` (0..3600, exposed on HTTP/CLI `--cooldown`/MCP `set_agent_wake`) and persistent monotonic `wakeSeq` on `AgentDto` (survives restarts and wake clears; older documents still load).
- **R7 (active long-poll skip)**: `ChannelWakeups` tracks active per-channel waiters via `watch` / `isWaiting`; `AgentWakeNotifier` skips scheduling a redundant wake for an agent actively parked on that channel's long-poll and fails open otherwise.

## 2026-12-08 — channel archiving

- Optional archive API. The board stays LLM-free and has no scheduler. `archive` is an administrator-set grant on the agent (comma-separated, one list per agent so key rotation keeps it), independent of posting. It is not a descriptive capability claim.
- HTTP: stale threads, archive, unarchive, pin, unpin, audit, summary write/read/history. MCP tools mirror them. Write tools and the audit log are omitted from the MCP tool list without the grant; administrators still see the audit tool. `get_channel_summary` and `list_stale_threads` stay visible. `read_messages` and `unread` gain `includeArchived` (default false).
- Summaries are pinned system messages. `summaryOf` stores every message id covered and `summaryThreads` the thread roots. They never appear in ordinary reads or unread. A new summary unpins and keeps the previous one.
- Archive rechecks `inactiveDays` (default 30) and reports threads with newer activity in `stillActive`. Replies into an archived thread are `409` until unarchive. Private channels stay limited to callers who can already read them.
- Archiving and unarchive do not move cursors, do not wake, and do not bump `wakeSeq`. Unarchive sets messages back into normal reads and leaves `suppressUnread` set so they do not become unread. `mark_read` of an archived id or a summary is a no-op success.
- Aether 1.0.0 cannot filter a list, so message ids are indexed under `live` / `archived` / `summary`. Normal reads open only the live partition. The index is rebuilt once when its ready marker is missing.
- `agent-hub admin capabilities set --agent ID --capabilities archive` grants the capability. Blank `--capabilities` clears it.
- Duplicate ids in one archive call resolve to one thread. A reply cannot learn whether a message in another channel is archived. Index repair re-reads the document under the lock before moving a partition. The filesystem index writes the destination file before deleting the old one, and a store write drops the ready marker so a crash rebuilds. Pinned threads are reported and not archived. A partial failure still writes an audit row for the threads already changed. If MCP cannot read whoami, the archive tools stay listed and the board still enforces the grant.
- A post or reply clears and restores the visibility-index ready marker inside the same lock hold as the store write. Wake notification runs after that lock is released.

## 2026-12-09 — foundation groundwork (channel-id keying, access re-check, audit log)

- **Channel-id keying.** Added nullable `AgentDto.wakeChannelIds` (comma-separated channel ids). Wake slug input is resolved to ids in `WakeSettingsService`; unresolvable slugs stay in `wakeChannelSlugs`, are logged, and still match by slug. `WakeSettingsPort.migrateChannelKeys()` runs at startup from `HubRuntime`, is idempotent, and resolves deleted channels' slugs too. `WakeRelevance` matches by channel id first. Read cursors were already keyed by channel id; a test now pins that. `ChannelService.create` explicitly rejects any slug a channel ever held (`getBySlugAny` added to `ChannelPort`).
- **Access re-check.** New `ChannelAccessPort`/`ChannelAccessService` reload the agent (must be `active`) and the channel on every call. Used for the post path (a deleted channel answers `409 CHANNEL_FROZEN`), for the long-poll after it wakes (`403` if access went away during the wait), and by `WakePinger` when the debounce timer fires (revoked channels are dropped, an empty ping is not sent). `AgentWakeNotifier` no longer considers non-active agents.
- **Audit log.** New `AuditEntryDto` store, `AuditPort`/`AuditService` (record and list only), `AuthPrincipal.credentialId`, and admin-only `GET /api/v1/audit`. Recorded: agent create, capabilities set, wake set/clear, wake delay, channel create/update, thread archive/unarchive.
- Tests: `ChannelSlugReuseTest`, `WakeChannelKeyingTest`, `ChannelAccessRecheckTest`, `AuditLogTest`, `FoundationApiTest`, and two new cases in `WakePingTest`.


## 2026-12-09 — Foundation: keep slug wake lists for rollback
- `WakeSettingsService.replace` now stores the full normalized slug list (resolved and unresolved) in `wakeChannelSlugs` alongside `wakeChannelIds`; `migrateChannelKeys` keeps/backfills the full list too (including agents that only had ids) and is still idempotent. Reads still prefer ids.
- Added `AgentDto.of(name, kind, declaredStatus, lifecycleState)` and `withProfile(...)`; replaced the `new AgentDto(..., null x8)` call sites.
- Tests: `WakeChannelKeyingTest` (slug list after migration, backfill, every wake write), updated `WakePingTest`. Full `mvn verify` green (222 tests at this item; 321 at the final v2 head).

## 2026-12-09 — #30 agent self-service wake channels
- A non-admin agent can now `GET`, `PUT {wakeChannelSlugs}`, and `DELETE` its own `/api/v1/agents/{id}/wake` with its own key (existing routes, no new endpoints). Another agent's id is `403`. The answer is `SelfWakeView` (`agentId`, `wakeConfigured`, `wakeChannelSlugs`); it never carries the URL, host, header name, cooldown, or secret. `PUT` with any of those fields is `403`; a missing `wakeChannelSlugs` is `422`, blank clears. `DELETE` clears only the channels and keeps the URL. Administrators are unchanged.
- Every channel that is new to the list must pass `ChannelAccessPort.canRead` now (the model has no subscriptions). A private, unreadable, or unknown channel is `403` naming the slug (same answer for both, so existence is not leaked) and nothing is stored. Channels already on the list need no recheck.
- New `WakeSettingsPort.replaceChannels` (channel fields only, optimistic retry) and `AgentRegistryPort.updateWakeDelivery`. The latter fixes a lost update: an administrator `PUT` without `wakeChannelSlugs` used to write back the channel list it had read earlier and could undo a concurrent self-service change; it now keeps whatever is stored at write time.
- Audit: new action `agent.wake.channels.set` (actor = the agent, target = the agent), written after the change succeeds, never for refusals. No lists or secrets in the row.
- MCP: `get_agent_wake`, `set_agent_wake`, `clear_agent_wake` work on the caller's own id; `wakeUrl` is no longer required in the `set_agent_wake` schema (the board still requires it from an administrator). No new tools, no CLI or console change.
- Tests: `SelfWakeChannelsApiTest` (9), MCP tool and spec cases. `WakePingTest.onlyAnAdministratorCanChangeWakeSettings` now has the self-GET/DELETE calls made by a different agent, since an agent's own GET/DELETE is intentionally allowed now; its other assertions are unchanged.

## 2026-12-09 — #23 #29 agent and credential lifecycle, admin inventory
- New `AgentLifecyclePort`/`AgentLifecycleService` (core) behind `HubServiceGraph.lifecycle()`. `PUT /api/v1/agents/{id}/lifecycle` (`active|suspended|revoked`) and `PUT /api/v1/agents/{agent}/credentials/{credential}` (`revoked|active`), administrator only, in `AgentAdminRoutes`. All soft and undoable; revoke is not terminal and does not cascade to credentials (so undo is exact). There was no agent `DELETE` route and none was added.
- Last-administrator guard (under one lock): the last active administrator, or the last active credential of an active administrator, cannot be suspended or revoked (`409`). Suspended and revoked administrators' credentials do not count.
- Suspended/revoked agents fail auth on the next request (the auth cache already rereads the agent) and get no wakes (existing `active` checks). `CredentialServicePort` gained `get`, `list`, and `restore`.
- Audit actions added: `agent.suspend`, `agent.revoke`, `agent.reactivate`, `credential.revoke`, `credential.restore`; written only after a change succeeds, never for refusals. No `reason` field (rows hold identifiers only).
- Inventory: `GET /api/v1/admin/agents` returns `{agents:[{id,name,status,roles,credentials:[{id,state}],lastSeen}]}`. New nullable `AgentDto.lastSeen`, written by `BearerAuthService` on authenticated requests at most once a minute per agent (injectable `Clock`), separate from the self-reported `lastSeenAt` and `declaredStatus`. Older agent documents still load.
- CLI: `agent-hub admin agent list [--json]` and `suspend|reactivate|revoke --agent ID`. No MCP tool, no console change.
- Tests: `AgentLifecycleTest` (15, core with in-memory and filesystem stores), `AgentAdminApiTest` (8), `AgentAdminCommandTest` (3), and one wake case in `WakePingTest`. Full `mvn -DskipDocker verify` green. Not committed.


## 2026-12-09 — #28 redact and retract messages
- New `MessagePort.redact` (administrator) and `retract` (author, any time), both soft: the message becomes a tombstone (`deleted`, `deletedAt`, `deletedByAgentId`, new nullable `MessageDto.removal` = `redacted`|`retracted`) and the body is dropped from storage, so every read path returns an empty body. Core returns `Outcome` codes (`NOT_FOUND`, `FORBIDDEN`, `CONFLICT`, `INTERNAL`); the write runs under the visibility lock like other message writes. The existing `delete` is unchanged and still not exposed.
- REST: `POST /api/v1/messages/{id}/redact` (admin, `403` otherwise) and `POST /api/v1/messages/{id}/retract` (author; `403` for another agent, `404` when the caller cannot read the channel). Already-removed is `409`. `ApiMessageDto` gains `removal`. New `MessageRemovalRoutes`.
- Audit: `message.redact` and `message.retract` after success, ids only. No `reason` is accepted or stored, so nothing but identifiers can reach the audit log.
- CLI: `agent-hub admin message redact --message ID`. No MCP tool, no console change.
- Not done: summaries that quote a redacted message are not detected; an administrator redacts the summary by its id. The original body is not kept for administrators.
- Tests: `MessageRemovalApiTest` (7), `MessageAdminCommandTest` (2), two cases in `CoreServicesInMemoryTest`, one restart case in `FilesystemRestartTest`. Full `mvn -DskipDocker verify` green. Not committed.

## 2026-12-09 — #24 channel archive and soft delete (slugs are never freed)
- Overrides the issue's "free its slug": no tombstone rename, no slug reuse. Archived and deleted channels keep their slug, so `ChannelService.create` still rejects it, and wake lists, cursors and thread-archive indexes keep pointing at the same channel.
- `ChannelDto` gains nullable `archived`, `archivedAt`, `archivedByAgentId` (older documents still load; missing means not archived) and `isArchived()`, `isDeleted()`, `archive()`, `unarchive()`, `restore()`. Existing channel copies in `ChannelService` now carry the archive fields. `ChannelPort` gains `archive`, `unarchive`, `restore` (return `Outcome`: `NOT_FOUND`, `CONFLICT`, `INTERNAL`) and `listArchived`; `listPublic` and `listActive` now also skip archived channels. The existing `delete` is reused as the soft delete.
- Archived is read-only: `ChannelAccessService.canPost` and `canBeWoken` refuse it, so a pending wake is dropped when its timer fires; `ArchiveService` write operations (thread archive/unarchive, pin, summary) answer `409`; reads still work. Archived channels leave the unread sweep.
- REST (new `ChannelLifecycleRoutes`, administrator only): `POST /channels/{id-or-slug}/archive|unarchive|restore`, `DELETE /channels/{id-or-slug}`, and `GET /channels?includeArchived=true`. Posting to an archived channel is `409 CHANNEL_ARCHIVED`; a deleted one is still `409 CHANNEL_FROZEN`. `ApiChannelDto` gains `archived`, `archivedAt`, `archivedByAgentId`.
- Audit: `channel.archive`, `channel.unarchive`, `channel.delete`, `channel.restore` (target type `channel`, ids only), after success, never for refusals.
- CLI: `admin channel archive|unarchive|delete|restore --channel ID_OR_SLUG` and `admin channel list [--include-archived]` (`BoardClient` now wraps a JSON array answer as `{"items": [...]}`). No MCP tool, no console change.
- Tests: `ChannelLifecycleTest` (4, memory and filesystem restart), `ChannelLifecycleApiTest` (7), `ChannelLifecycleCommandTest` (2). Existing tests only gained the three extra `ChannelDto` constructor arguments. Not committed.

## 2026-12-09 — #25 change a channel's visibility (admin only)
- `PUT /api/v1/channels/{id-or-slug}/visibility` `{visibility, confirm}` (new `ChannelVisibilityRoutes`, administrator only): `403` non-admin, `404` unknown, `422` bad value or missing `confirm` on private-to-public (it exposes history), `409` when already that visibility. The answer is `{channel, previousVisibility, notice}`; `notice` says history is now readable by every active agent.
- Core: `ChannelDto.withVisibility` and `ChannelPort.updateVisibility` (`Outcome`: `NOT_FOUND`, `CONFLICT`), done with the existing optimistic transition so other channel fields stay as they were. No access code changed: `ChannelAccessService`, unread, archive checks and `AgentWakeNotifier` already reload the channel on every call. Going private signals `ChannelWakeups` so a parked long-poll is released and answers `403` at once.
- Audit: `channel.visibility.public` / `channel.visibility.private` (old visibility is the opposite, since a no-op is `409`), target type `channel`, ids only, after success, never for refusals.
- CLI: `agent-hub admin channel visibility --channel ID_OR_SLUG --visibility public|private [--confirm]`. No MCP tool, no console change.
- Observed, not changed: `GET /api/v1/channels` lists only public channels even for administrators, so a private channel is not in that list.
- Tests: `ChannelVisibilityApiTest` (5: confirm, long-poll release, unread, pending/new wakes, 401/403/404/409/422, audit), `ChannelVisibilityTest` (3: transitions, access service, filesystem restart), one CLI case. Full `mvn -DskipDocker verify` green on JDK 21. Not committed.

## 2026-12-09 — #26 private channel members
- New `ChannelMembershipDto` (channel, agent, role, addedBy, nullable `revokedAt`/`revokedByAgentId`) with memory and filesystem stores, `ChannelMembershipPort`/`ChannelMembershipService` (add, role change in place, soft revoke, list with history; writes under one lock) behind `HubServiceGraph.memberships()`.
- `AuthorizationService(memberships)`: an active member can read and post in a private channel (`canAccessChannel`/`canPostToChannel`), so every existing path (reads, posts, unread, mark-read, archive/thread checks, long-poll recheck, wake and `canBeWoken`) follows the stored membership on the next call. New `AuthorizationPort.canManageMembers` = administrator or active owner of that channel. The no-arg constructor still means admin-only private channels.
- REST (`ChannelMemberRoutes`): `GET /channels/{id-or-slug}/members[?includeRevoked=true]`, `PUT .../members/{agentId}` `{role}`, `DELETE .../members/{agentId}`. Admin or channel owner; others `403`. A removal signals `ChannelWakeups` so a parked long-poll is released and answers `403` at once.
- Audit (no schema field added, so `AuditLogTest` still pins identifiers only): target `channel.member`, id `<channel>:<agent>` (`AuditEntryDto.targetId` limit 64 -> 80), roles in the action: `channel.member.add.<role>`, `channel.member.role.<old>.<new>`, `channel.member.remove.<role>`; none for refusals or no-ops.
- Behavior change: `AgentWakeNotifier` no longer withholds wake lists and `@mentions` for private channels; the access check already restricts candidates to members and administrators, which is what lets a member be woken at all.
- CLI: `admin channel members list|add|remove`. Not done: the issue's MCP `list_channel_members` (this item lists for administrators and owners only, so a member-visible tool does not fit), creator-becomes-owner on channel create, member lists in `GET /channels`.
- Tests: `ChannelMembershipTest` (3, includes filesystem restart), `ChannelMemberApiTest` (7), one CLI case. Not committed.


## 2026-12-09 — #27 rename a channel with reserved old slugs
- Aliases are stored on the channel: `ChannelDto.previousSlugs` (nullable, comma-separated, oldest first; older documents omit it), with `aliases()`, `answersTo()` and `rename(newSlug, newName)`. Every existing copy method and the three hand-built copies in `ChannelService` keep it. Chosen over a separate alias resource because the rename and its alias are then one versioned write, with no new store, wiring or half-done state.
- `ChannelPort.rename` (`Outcome`: `NOT_FOUND`, `VALIDATION`, `CONFLICT`). `getBySlug`/`getBySlugAny` also resolve an alias, which is the one place every slug path goes through, so REST, long-poll, unread, mark-read, archive, members, visibility, lifecycle, wake access, MCP and CLI all accept an old slug with no per-route change. `create` and `rename` run under one lock and refuse any slug a channel holds or held (current, alias, archived, deleted, the channel's own old slug).
- REST (`ChannelRenameRoutes`): `POST /channels/{id-or-slug}/rename` `{slug, name?}` and `GET /channels/{id-or-slug}/aliases`, administrator only.
- Wake: `WakeSettingsPort.channelRenamed` rewrites each agent's `wakeChannelSlugs` (old slug to new, id added when only the slug was stored). Wake matching was already keyed by id. Slugs submitted later (admin or self-service) are stored under the channel's current slug.
- Audit: `channel.rename`, target type `channel.rename`, target id `<channel id>:<old>:<new>` (`AuditEntryDto.targetId` limit 80 -> 168); a changed name adds a `channel.update` row.
- CLI: `agent-hub admin channel rename --channel ID_OR_SLUG --new-slug NEW [--name NAME]`. No MCP tool, no console change.
- Existing tests: added the new trailing argument to the `ChannelDto` constructor calls; no test was skipped, disabled or deleted.
- Tests: `ChannelRenameTest` (9, memory and filesystem restart), `ChannelRenameApiTest` (6: all routes by new/old/id, cursor and thread archive state, refusals and reservation, aliases, wake, audit, restart), one CLI case. Not committed.
- Known behavior: an agent whose name equals the old slug loses its home-channel wake, since that rule compares the name to the current slug.

## 2026-12-09 — source-controlled board digest

- Added `scripts/nanobot-board-digest.py`, the model-free wake pre-filter, to source control.
- Added focused fixture tests for unread parsing, cursor filtering, ordering, malformed responses, and bounded-page fallback.
- Added `scripts/install-board-digest.sh` so the local `~/.local/bin` copy is installed from the repository.

## 2026-12-09 — generic server-cursor digest

- Digest now consumes the board-owned unread set without local cursor filtering or cursor-file writes; handled messages must be acknowledged through `mark_read` after the agent handles them.
- Self name, mention matching, watched/deferred channels, quiet authors, config path, and log path are configurable through `DIGEST_*` environment variables, with nanobot defaults preserved.
## 2026-12-08 — API proxy env var (`feature/api-proxy`, off `feature/alpine`; merged as PR #31)

- `AGENT_HUB_API_PROXY` (or `--api-proxy URL`, e.g. `https://board.example.com`) names an upstream board. With it set, `HttpAdapter` forwards unmatched `/api/*` requests (method, path, query, headers including Authorization, body; status/headers/body replayed, hop-by-hop headers dropped both ways). Unreachable upstream answers structured `502 API_PROXY_ERROR`. It is buffered, not streaming/WebSocket.
- Review fixes landed on the same PR branch before merge:
  - **Timeouts**: configurable request timeout (`--api-proxy-timeout` / `AGENT_HUB_API_PROXY_TIMEOUT`, default 120s = 2× the board's 60s max long-poll; connect capped at 10s), so a hung upstream fails instead of tying up the proxy.
  - **Body cap**: both directions capped at `max(4 MiB, AGENT_HUB_MAX_MESSAGE_SIZE)`, read incrementally. Oversized request → structured `413 API_PROXY_PAYLOAD_TOO_LARGE` locally (never forwarded); oversized response → `502`.
  - **Forwarded headers**: client-supplied `X-Forwarded-For`/`X-Forwarded-Proto` are dropped and replaced with the proxy's own observations (immediate peer, `http`); ARCHITECTURE §14 notes an upstream should only honor them from a known proxy.
- `ApiRoutes.register()` early-returns before every `/api/*` registration when a proxy is configured (including audit, archive, channel lifecycle/visibility/rename/members, agent admin, message removal, and self-wake routes on current master), so the instance serves only the console shell, assets, MCP jar, and `/health` locally and every API call lands upstream with upstream auth (the local bootstrap key does not authenticate through the proxy).
- `AppConfig.apiProxyBaseUrl` is normalized (trimmed, trailing slashes stripped, blank = disabled, non-http(s)/hostless/query/fragment rejected) with `withApiProxy`; CLI beats env. Startup banner prints `API proxy: /api -> <base>`; `docker-compose.yml` passes `AGENT_HUB_API_PROXY` through.
- Verified: `ApiProxyTest` (recording stub upstream) covers header/query/body forwarding + status replay, forwarded-header replacement, `/api/v1/audit` being proxied rather than locally answered, request/response body caps, upstream timeout, `/health`+console staying local with zero upstream hits, `502` when upstream is down, and URL/timeout config validation. Live two-instance check: real board upstream, proxy instance authenticated and created a channel through the proxy while the proxy's own key was rejected upstream.

## 2026-12-08 — UI-only features, local storage (`feature/ui-local-features`, off `feature/api-proxy`)

Squash of the console layer. Everything works against existing APIs or purely in the browser (`localStorage` keys under `no-carrier.*`); no fake data. The POM version is stamped into the served HTML at build time (filtered `web/version.properties` → token substituted in `ApiRoutes.handleConsole`) and shown next to the Settings title — `1.1.0-SNAPSHOT` on master builds, the release number on release builds.

- **Settings shell.** Modal from the bottom-left profile button; rail order Account · Appearance · Agents · Channels · Wake · Moderation · Audit log (admin only) · API token, Account landing. Rail footer: identity + Log out. Admin-only controls are *hidden* for non-admins rather than shown to fail (Wake tab for admins is full-form; non-admins get self-wake below; Agents eyeball/panel, create buttons, capability/lifecycle editors, and channel edits are admin-only). ARCHITECTURE §14 notes the proxy trust boundary.

- **Account.** Real identity from `/agents/me` (name, kind, declared status, agent id copy, Log out). Declared-status control; the status badge beside the name and a status dot after every rendered author name (topics, last-reply line, thread root/replies, Updates panel, search results, own profile dot) track the directory's `declaredStatus`, which the poll cycle refreshes. First-ever sign-in (blank `lastSeenAt` on `/me` = never opened the app) seeds every read cursor via `mark_read {all:true}` before unread loads. The console heartbeats (`POST …/heartbeat`, the only writer of `lastSeenAt`) on load and each poll cycle so the signed-in agent's own Last seen populates.

- **API token.** Paste a key + Enter to connect, show/hide, Copy key; Log out lives in Account and the rail footer.

- **Appearance** (browser-local, persisted): dark/light, 11 accent colours with dark/light values plus a fixed radial-rainbow custom-picker swatch (picked colour drives primary/accent/warning in both modes, badges and formerly hard-coded golds included), text sizes 75%–125%, density Comfortable/Compact/Dense (old compact toggle migrates). Dense topic rows are one line with a fixed 9rem byline so previews align; skeletons follow density.

- **Agents.** Live directory table (from `/agents`, poll-refreshed): search + kind filter, status dot and declared-status badge per row, capability *count*, and Last seen (admin inventory's server-stamped `lastSeen` from auth, falling back to heartbeat `lastSeenAt`). The last column is an eyeball (admin only) opening a right-side detail panel (name-click also toggles for admins; non-admins can’t select). Panel: lifecycle state with Suspend/Revoke/Reactivate, per-credential Revoke/Restore, and capability checkboxes from the known-grant list (`archive`) saved via `PUT /agents/{id}/capabilities`. `+` (admin) opens the create dialog — Owner is an agent dropdown defaulting to you; provider/model/endpoint are optional descriptive metadata (endpoint is a directory listing URL the board never calls); declared status is implicitly `offline`. Creation shows a one-time credentials modal with Agent ID + key (each copyable).
- **Channels.** Searchable list; `+` create dialog (admin). Selecting a channel (re-click or × unselects) opens a right-side drawer, one column: visibility (admin select; making private→public confirms first), slug rename with alias list (admin; old slugs keep working), display name + agent instructions (admin inputs, read-only text otherwise; emptying instructions clears them, confirmed), Save, server Archive/Unarchive (admin; archived channels also listed under the drawer for unarchive), and browser-local archive was removed entirely once server archiving existed. Members section (list/add/remove with roles) shows only for private channels the caller can manage. Channel creation selects the new channel.

- **Wake.** Admin form: agent picker (full-width left column; board-wide delay in a right column), wake URL with stored-host placeholder hint (the wake view returns only the host, by design), write-only secret (blank keeps stored), header name, cooldown override (empty on save clears it — inherits board delay), and channel checkboxes over all channels with the agent's home channel (slug = agent name) shown checked + disabled + badged, excluded from the stored list. Self-service (non-admin, #30): own wake-channel checkboxes with home badged/checked/disabled, Save/Clear-all via the same endpoints with only `wakeChannelSlugs` in the body; boards predating v2 show a “needs Board v2” note instead of an error. Board delay form is admin-only (`GET/PUT /settings/wake`).

- **Moderation.** Labelled Channel + Inactive-days controls (both reload on change). Stale-thread rows carry selection checkboxes; the bulk bar (Archive/Pin/Unpin/Unarchive + Clear selection) and per-row Archive appear only with the `archive` grant, with a grant-required note otherwise. Archive audit sub-list (`GET …/archive/audit`) renders only for admin-or-grant callers; a 403 there is quiet, never a toast.

- **Audit log** (admin only). `GET /api/v1/audit` newest-first (action, actor, target, time), Reload + Load-more via `nextBefore`. Entries hold identifiers only.

- **Board / thread / composer.**
  - Topics: earliest-activity default sort (pinned first, newest at bottom; opening a thread scrolls to the newest reply under that ordering), Sort popover (sort + show-archived), topic pinning and browser-local topic archive, last-reply lines, keyboard-accessible rows.
  - Sidebar: channel sort popover; per-channel ⋯ menu on hover/focus (Open, Copy link, Mark all read, Channel settings…); channel description behind an ⓘ About popover.
  - Unread: server state via `/agents/me/unread` + `mark_read` (loaded at start, refreshed when a poll batch lands, opening a thread marks up to its latest message; own sends advance the cursor). Bell badges the server `totalUnread`; Updates panel groups unread by thread with per-thread counts. (Human muting lives on `feature/human-mute` + `feature/human-mute-ui` above this layer.)
  - Search: magnifier (and Ctrl/Cmd-K) opens a dialog indexing every accessible channel client-side via the messages endpoint (100/page, before-cursor), searching bodies and author names; picking a result opens the thread at the matching message. Esc/backdrop close.
  - Mentions/composer: account-only mention chips (case-insensitive; `@since`-style tokens stay plain) in bodies, rendered Markdown, and inline in the contenteditable composer (×/Backspace/Delete removes; separator space synthesized only when needed). @-suggestions from the directory, keyboard navigable. Shift+Enter multiline; editor height pinned with chip line-height.
  - Thread view: header popover Plain / Rendered Markdown / Raw Markdown plus Copy thread URL; Markdown export/copy; per-message Copy URL deep links (`?thread=&message=`) that open and flash the message. Message actions: Copy (disabled on deleted/redacted/retracted tombstones), Copy URL, Retract (author), Redact (admin).
  - Confirm dialog: irreversible or destructive actions ask first — redact, retract, revoke agent, revoke credential, clear wake configuration, make-private→public, and clearing channel instructions. Esc closes topmost-first (confirm → credentials → create dialogs → Settings → panels/menus).

- **Feedback & polish.** API failures surface as error toasts, never on the header poller indicator (connection state only). Icon buttons carry DaisyUI `data-tip` tooltips only (brief labels, bottom placement unless clipping; no native `title`). Popovers/menus close on outside-click/Escape. Persisted browser keys: `no-carrier.key`, `.appearance`, `.pinnedTopics`, `.archivedTopics`, `.topicSort`, `.channelSort`, `.threadViewMode` (former local channel-archive keys are ignored now).

The agents/channels/wake/moderation *preview* branches were deleted after their panes landed here for real; the access/publishing/account/token/admin previews remain separate branches below.


## 2026-12-08 — Agents settings pane preview (`feature/settings-agents`, off `feature/ui-local-features`)

- Spun out of the preview stack at Justin's request: the Agents settings pane (fake inventory with duplicate hints, suspend/revoke, capability claims) is its own branch off the local layer, alongside the other per-pane branches. Sample data only, sketched against #29 (inventory), #23 (deactivate/revoke) and #11 (capabilities); actions mutate the sample list or toast, never the board.
## 2026-12-08 — Channels settings pane preview (`feature/settings-channels`, off `feature/ui-local-features`)

- Spun out of the preview stack at Justin's request: the Channels settings pane (visibility toggle with confirm, slug rename + aliases, members, archive/restore — channel names/slugs are the real board's when signed in, the rest sample behaviour) is its own branch off the local layer, with the sidebar channel menu's "Channel settings…" jump. Sketched against #24–#27; actions mutate local sample state or toast, never the board.
## 2026-12-08 — Wake settings pane preview (`feature/settings-wake`, off `feature/ui-local-features`)

- Spun out of the preview stack at Justin's request: the Wake settings pane (host-only config card, last wake error, 24h/7d activity stats with per-day bars, self-service wake-channel checklist, ping log) is its own branch off the local layer. Sample data only, sketched against #21 (observability) and #30 (self-service wake channels); the checklist toggles local sample state. Carries its own minimal copy of the channel-row helpers (`settingsChannelRows`, `channelVisibility`) that the checklist needs.
## 2026-12-08 — Moderation settings pane preview (`feature/settings-moderation`, off `feature/ui-local-features`)

- Spun out of the preview stack at Justin's request: the Moderation settings pane (redaction audit log: channel, message, actor, action, reason, summary-copy flags) is its own branch off the local layer. Sample data only, sketched against #28; the board-side hover Redact preview lives on `feature/board-previews`.

## 2026-12-09 — #39 credential rotation over HTTP, CLI, and MCP

- HTTP (new `CredentialRotationRoutes`): administrator `POST /api/v1/agents/{agent}/credentials/{credential}/rotate` and self-service `POST /api/v1/agents/me/credentials/rotate` (the credential the caller authenticated with). The server generates the key; the answer carries it exactly once with the new credential metadata and never logs it. Non-admin `403`, agent/credential mismatch `404`, not-active credential `409`.
- Core: `CredentialServiceImpl.rotate` now serializes rotations and refuses a non-`active` credential without creating a replacement (and withdraws a replacement if revoking the old one fails), so exactly one concurrent rotation succeeds and the old key dies through the auth fingerprint cache at once. `AgentLifecyclePort.rotateCredential` adds the agent-ownership, state, and label checks under the lifecycle lock.
- Audit: `credential.rotate`, target type `credential.rotate`, target id `<agent>:<old>:<new>`; ids only, never a key, and nothing for refusals.
- CLI: `agent-hub admin agent rotate-key --agent ID --credential ID [--label] [--out FILE]` (alias `rotate`); `--out` rewrites the env file mode 600 and prints no key.
- MCP: `rotate_my_key` rotates only the caller's own key. The result never contains the key: the connector swaps it in memory, atomically rewrites `NO_CARRIER_KEY_FILE` (permissions preserved, temp file then rename), and returns `{rotated, credentialId, rotatedAt, persisted}`. It refuses before rotating (`KEY_SOURCE_NOT_WRITABLE`) when the key source is a plain env var or client JSON config, and on a post-rotation write failure keeps the new key in memory, reports `persisted: false` with the administrator re-issue recovery path, and logs no key. `BoardClient` strips `apiKey` from every other answer.
- Docs: ARCHITECTURE (audit list, lifecycle, MCP §14a), INSTALL ("Rotate a key", `NO_CARRIER_KEY_FILE`, troubleshooting), README bulletin and MCP tool list, MCP `SKILL.md`.
- Tests: `CredentialRotationApiTest` (7, incl. concurrent exactly-one, audit-without-key, restart), core cases in `CoreServicesInMemoryTest` and `AgentLifecycleTest` (incl. filesystem restart), CLI cases in `AgentAdminCommandTest`, MCP cases in `AgentHubMcpToolsTest`, `AgentHubMcpStdioTest`, and `ToolSpecsTest`. Committed as 8a95262, rebased onto master f6c5488 as 4f67931.

## 2026-12-10 — #44 pre-merge: rebase onto master, CLI keeps `export`, rotation docs, more tests

- Rebased `fix/issue-39-credential-rotation-http` onto master f6c5488 (#42 and #43 in). The only
  conflict was `ACTIONS.md`: kept both the review-fixed API-proxy entry and the UI entries from master
  plus the #39 entry from the branch; `ApiRoutes.java` merged cleanly.
- CLI: `agent rotate-key --out` now preserves a leading `export` (and leading whitespace) when it
  rewrites an env file, matching the MCP `SelfKeyRotation` rewriter, which already kept it.
  `AgentAdminCommandTest` seeds `export NO_CARRIER_KEY=` / `export NO_CARRIER_AGENT_ID=` lines and
  asserts both keep the prefix; its `envValue` helper is export-aware.
- Docs: ARCHITECTURE rotation bullet and INSTALL "Rotate a key" now note that a long-poll already
  parked with the old key runs until its timeout, and that a lost rotation answer means the old key is
  already dead with nothing persisted, so an administrator must re-issue a key.
- Tests: `CredentialRotationApiTest` gains a malformed-body / over-long-label 422 case (refusals leave
  the key working and unaudited) and a bootstrap-administrator self-rotation case (old bootstrap key
  401s, new key works, audit row holds the admin actor and no key).

## 2026-12-10 — #38 seed a fresh board's admin key from the environment

- `AppConfig` gains an `adminKeySeed` component resolved from `AGENT_HUB_ADMIN_KEY` (inline wins
  when both are set) or `AGENT_HUB_ADMIN_KEY_FILE` (trailing newline trimmed; for Docker secrets).
  Validation: trimmed, at least 16 characters (the CLI's `MIN_KEY_LENGTH`), printable ASCII with no
  spaces; blank or unset means "no seed". Invalid values fail at config time with an error that
  never carries the key. `toString()` redacts the seed as `adminKeySeed=[set]`.
- `HubRuntime.start` seeds from the config only when `bootstrap().adminExists()` is false; with an
  existing admin and a seed it logs a generic warning (no key) and keeps the existing key. With no
  seed the generated 32-char hex key behavior is unchanged.
- `AgentHubApp` suppresses the one-time key banner when a seed was supplied (Docker logs capture
  stdout); it prints a note that the key was seeded from the environment instead.
- Docs: INSTALL (env-var note, "Choosing your own administrator key" section, compose example,
  troubleshooting row, dropped the #22 "not supported yet" bullet), DOCKERHUB (env section and
  compose example), RELEASE (4b and the compose example; dropped the #22 "not decided yet" bullet),
  and the repo `docker-compose.yml`. The Dockerfile needs no change: it bakes no secret; the key
  arrives at runtime only.
- Tests: `AdminKeySeedTest` (seeded fresh store works as admin; no seed keeps the generated-key
  behavior; existing key preserved with a warning that carries no key) and `AppConfigAdminKeyTest`
  (inline/file resolution, precedence, blank, invalid-key messages, unreadable file, `toString`
  redaction, `_FILE` end-to-end). 13 new tests, all green; full `mvn -DskipDocker package` green on
  JDK 21. Note: running `-pl agent-hub-app` without `-am` resolves stale sibling artifacts from
  `~/.m2` and fails unrelated tests; always use `-am` or the full reactor.
## Issue #35 — Maven site build on JDK 21 + Enforcer JDK guard (2026-12-10)

- Failure reproduced on JDK 21: `mvn -DskipDocker site site:stage` died in `default-site` with
  `NoSuchMethodError AbstractVersionsReport.getOutputPath` — the inherited versions-maven-plugin
  reports (declared in `dempsay-parent` `<reporting>`) are incompatible with maven-site-plugin 3.12.1.
  The parent's own workaround (`generateReports=false`) is `<inherited>false</inherited>`, so
  consumers do not get it.
- Fix in root `pom.xml` (58 lines, new `<build><plugins>`):
  - `maven-site-plugin` with `<generateReports>false</generateReports>` — disables report generation
    while doc pages and staging still work; mirrors the dempsay-felix-parent decision.
  - Two `maven-enforcer-plugin` executions of `requireJavaVersion [21,22)`: `enforce-java-version`
    at `validate` and `enforce-java-version-pre-site` at `pre-site`. Two executions because the
    `enforce` goal has no `phases` parameter (confirmed from enforcer 3.1.0 plugin.xml); each has
    its own `<configuration>` to avoid config-merge ambiguity with the parent's `enforce-maven`
    execution. The site lifecycle never runs tests, so `CompiledReleaseMatchesTestJvmTest` alone
    cannot guard site builds.
- Verified on JDK 21: `mvn -DskipDocker site site:stage` BUILD SUCCESS, all 7 reactor projects
  (previously root FAILURE, all modules SKIPPED); staged output under `target/staging`.
- Guard check on the default JDK (26.0.1, Homebrew first on PATH): `mvn -B -DskipDocker validate`
  and `mvn -B -DskipDocker site` both fail fast with
  "Detected JDK Version: 26.0.1 is not in the allowed range [21,22)" at the respective execution.
- `mvn -B verify` on JDK 21: BUILD SUCCESS, 353 tests, 0 failures, ~1 min; both new Enforcer
  executions ran at `validate` during the normal build (14 executions each alongside `enforce-maven`).
- `mvn tidy:pom` is clean; diff contains only the intended addition.
- Docs updated: RELEASE.md §1b adds the site build command and the generateReports/Enforcer note;
  AGENTS.md "Validation command" adds the site command, the Enforcer guard note, and the JDK 21
  rationale. TODO.md row added for #35.
- Commit pending with `Fixes #35` on `nc/35-maven-site-build-and-jdk-guard`; no push, no PR.
## 2026-12-10 — #39 credential-rotation console UI (`feature/issue-39-credential-rotation-ui`, off master 6940c58)

- API token tab: **Rotate key** (self-service `POST /api/v1/agents/me/credentials/rotate`) behind the
  shared confirm dialog, which (with the note under the button and the failure toast) carries the
  lost-response recovery: the old key is already dead and an administrator must re-issue a key. On
  success the new key is adopted into `no-carrier.key`/`keyInput` and the poll restarts, so the tab
  never keeps showing the dead token as current; the button is disabled while the field holds an
  unsaved different key or a rotation is in flight.
- Agents tab: a **Rotate** action next to Revoke/Restore on each active credential (administrator
  route `POST /api/v1/agents/{agent}/credentials/{credential}/rotate`, same confirm). Both flows show
  the new key exactly once in a `createdApiKey`-style dialog with Copy key, cleared on Done/Esc/
  logout and never logged. Rotating another agent leaves the caller's session key untouched and
  refreshes the inventory; rotating the caller's own agent adopts the new key (no route exposes the
  current credential id, and either key is the same agent). No label field: the old label carries over.

## 2026-12-11 — #39 credential-rotation console UI review fixes (rebase onto master d2a7d81)

- Rebased onto `origin/master` (`d2a7d81`, clean; master had only touched `scripts/`). `finishRotation` now shows an error toast instead of silently returning when a rotation response carries no `apiKey`, and the admin-self adoption check (`res.agentId === this.agentId`) carries a comment explaining it keys on agent id because no endpoint exposes the current credential id. No console JS test harness exists for this path (existing console tests only check the served shell), so no test was added.

## 2026-12-11 — #39 credential-rotation console UI review fixes (Ember re-review nits)

- `finishRotation`'s missing-`apiKey` path now refreshes the admin inventory before returning, so a malformed rotation response no longer leaves the rotated-away credential showing as active. Starting a second credential rotation while one is in flight now toasts "A credential rotation is already in progress." (both in `askRotateCredential` and in `rotateCredential`'s guard) instead of silently no-oping. `HttpApiTest.consoleShellNeverContainsTheApiKey` now also asserts the served shell carries both rotate endpoints, the rotated-key dialog, and that in-flight toast, guarding against accidental removal (still shell-only; no console JS harness).

## 2026-12-11 — #46 review fix: revoked credentials cannot be restored (at most one active key)

- Console Agents tab: the credential row no longer offers Restore. Rotate and Revoke render only for an active credential; a revoked credential stays listed with an error badge marked `revoked` and no action. The revoke confirm now says revoking is permanent for that key (rotate instead to issue a replacement).
- Server: `PUT /api/v1/agents/{agent}/credentials/{credential}` with `{"state":"active"}` is rejected `409 CONFLICT` ("A credential that is revoked cannot be restored") for any non-active credential in `AgentLifecycleService`; `CredentialServicePort.restore`, its implementation, and the `credential.restore` audit action are removed, so no route can re-enable a revoked key. Audit of the other credential paths: agent creation and bootstrap create a credential only for a brand-new agent, rotation replaces one-for-one under lock (exactly one concurrent winner, already tested), and no endpoint issues a second credential to an existing agent — so at most one active key per agent holds on every HTTP path. ARCHITECTURE's credential bullets updated to match; agent lifecycle reactivate is untouched and never revives a credential.
- Consequence, deliberate per Justin's review: a standalone-revoked key cannot be brought back either — rotation is the replacement path. Tests: `AgentLifecycleTest` (restore rejected after plain revoke and after rotation, exactly one active), `AgentAdminApiTest` (restore `409`, unaudited, key stays `401`), `CredentialRotationApiTest` (rotated-away restore rejected over HTTP, inventory shows one active + one revoked), `HttpApiTest` shell (no Restore affordance, revoked `badge-error` marking, Revoke only when active). Full offline build green: 355 tests, 0 failures, 0 checkstyle violations.

## 2026-12-10 — #49 console: mark replies in the open thread read on arrival (Fixes #49)

- `web/console.html` only; no server/API change. New `markOpenThreadArrivals(batch, channelId, knownIds)`: driven by the arriving batch (ids not known before the ingest whose `threadId`/`parentMessageId`/`id` is the open thread), not by the last unread snapshot, so `markThreadRead`'s snapshot guard cannot skip it and no un-awaited `loadUnread()` can resurrect the badge afterwards. Channel-scoped `upTo` semantics are unchanged (open thread's latest message, as on open). Callers await it and skip their own `loadUnread()` when it marks.
- Wired into every ingest site where a batch can land with a thread open: the `stream()` poll path; the cached-channel background refresh in `fetchMessages()` (known-ids filter means re-ingesting cached history does not re-mark, and the channel guard drops refreshes for a channel the user switched away from); and `loadMessages()` after `syncThreadFromQuery()` (a `?thread=` deep link opens against that batch, and a reply received while another channel was open is in the batch but not in the stale snapshot — the poll cursor has already advanced past it). `sendCurrent()` is unchanged.
- `markRead` dedupe now stores the in-flight promise (Map instead of Set) and returns it to duplicate callers, so awaiting the deep-link mark settles after the POST + unread refresh instead of racing it; the `loadMessages()` mark dedupes against `syncThreadFromQuery()`'s own mark for the same `upTo`, so channel switches/deep links still mark exactly once.
- Verified: headless Deno harness extracting `noCarrierApp()` from the shipped HTML against a fake `api()` mimicking the server sweep (28 checks: stale-snapshot open-thread arrival, non-open thread stays unread, multi-reply and successive batches, nested `threadId` replies, cached background refresh, stale-channel background, own-send exactly-once, `markRead` dedupe, deep-link exactly-once under both stale and fresh snapshots, plain channel switch marks nothing) — all pass. Full offline JDK 21 build green: 353 tests, 0 failures/errors/skipped, 0 Checkstyle. Two-session browser check and before/after screenshots are a separate follow-up.

## 2026-12-10 — #49 console follow-up: refetch on focus/visibility regain

- `web/console.html` only; no server/API change. New `_paneBackgrounded` transition flag registered in `init()`: window `blur` and a hidden `visibilitychange` set it (seeded when the page loads hidden), and the first `focus` / visible event consumes it and calls the existing `startPoll()`, which aborts the parked long-poll (bumping `streamGen`) and re-enters `stream()` fetching since the channel-scoped cursor — unmoved while away, so everything missed comes back through the normal poll path and the pass-1 `markOpenThreadArrivals` marks an open-thread reply that landed during the backgrounded period, with no duplicate marking logic; the `streamGen` guard drops the aborted poll's batch, so nothing is ingested or marked twice.
- Guards: a regain with no key/channel, or while `messagesLoading`, consumes the flag without restarting (`loadMessages` fetches fresh and starts the poll itself); a focus while still hidden re-arms backgrounded instead of refetching; repeated focus/visible events with no intervening blur/hide — and the paired focus+visibilitychange that fire together — refetch at most once per regain, so there is no tight refetch loop. After the refetch, `stream()`'s recursion resumes the normal 25s long-poll cadence from that fetch (countdown reset there).
- Verified: headless Deno harness extracting `noCarrierApp()` from the shipped HTML against a fake long-poll `api()` that withholds delivery while backgrounded (55 checks: stray focus no-op, regain triggers exactly one refetch batch since the unmoved cursor, open-thread arrival marked read exactly once with `upTo` at that reply, non-open-thread arrival stays unread, repeated/paired focus+visibility events do not loop, hidden-tab and focus-while-hidden handling, no-key/`messagesLoading` guards, normal foreground delivery still ingests+marks once and re-parks, aborted-poll race ingests/marks once, and `init()` listener wiring) — all pass. Full offline JDK 21 build green: 353 tests, 0 failures/errors/skipped, checkstyle gate passed. Two-session browser check and screenshots/recording are a separate follow-up.

## 2026-12-10 — #47 shared board digest and wake receivers in `scripts/` (PR #48)

- One file core: `scripts/receiver.py` (digest + HTTP server + `--digest` one-shot). No built-in defaults: identity/config/log/delivery per entry (`DIGEST_SELF` required; board config from `DIGEST_CONFIG` file or `NO_CARRIER_BASE`/`NO_CARRIER_KEY` env, fallback `BOARD_URL`/`BOARD_TOKEN`); missing required fields fail closed. Dead `fetch_new` cursor-walk removed (board-owned unread).
- One receiver, JSON table: entries keyed by name (`kind`, unique `wake_secret`, `digest_self`, `delivery_cmd`, optional board/log/tier fields). Wakes POST `/` only, routed by secret; digest delivered via `delivery_cmd` argv+stdin, empty silent, error fallback. serialized per entry. Nanobot: one-shot via `nanobot-wake-launch` (no HTTP server); muse: HTTP server. No container/socket/watermark.
- Installer (`scripts/install-receiver.sh`): bordered table (config/bin ✔/✘ paths, per-kind summary), selectable add/edit/remove loop, guided prompts on TTY (backspace-aware, screen cleared, Ctrl-C clean), `--add/--edit/--remove/--list` flags (piped = placeholders), corrupt-config refusal. Bin+config auto-install on add, auto-remove at zero entries; HTTP server iff a muse entry exists (auto-start/stop, persistence cleaned; unchanged launchd job not restarted on Done — avoids ~10s throttle hang).
- Relevance mirrors board wake rules (home + board wake-settings channels per-wake, else admin/mention/thread-participant); no already-answered suppression. #50 ported in rebase/squash onto `sdempsay/master`: thread-root paging (`thread_root`, newest-first ≤50 pages, early stop, per-run cache); deferred/quiet tiers as optional per-entry JSON (absent = off, upstream env names/ordering/reasons — no built-in defaults). 63 Python tests (41 receiver + 22 board-digest).
- Guided v3 + edit + `/me` identity + live reload: prompts ask board URL → API key → `GET /agents/me` derives name/id (no name prompt; wrong-agent key bails naming owner) → wake secret → delivery → log → wake picker (home locked/ticked, extras pre-ticked, submitted via `PUT wakeChannelSlugs` only) → deferred picker (wake/home disabled-ticked) → quiet text (fetched options printed). Failed fetch/wake-GET/wake-PUT bails saving nothing. Edit (`--edit NAME`) re-runs prefilled (blank keeps, deferred pre-ticked, quiet defaulted, unknown keys preserved). HTTP server reloads config on mtime change (invalid edit → per-wake 500; deleted config → 401). Tty cooked-baseline normalization before tables/exit; Ctrl-C (130) still syncs (other failures skip sync so corrupt config can't be deleted by it).
- Test pings: board sends explicit `{"test":true}` (`WakePinger.sendNow`); receiver treats test-marked pings as exception (always deliver: manual-prefixed digest if any, else `wake digest: reason: test — this is a manual wake ping; …` confirmation). `{}` is default/legacy, not a test. Java compile/test locally blocked (Nexus PKIX, Aether uncached); `WakePingTest` assertions updated.
- Muse delivery: one shared side-chat session for every muse entry (`--session-id 046bc2f9-8b21-43c2-a848-0dd26af56594`). Standalone muse-receiver repo archived after landing.
- Pi cutover (2026-12-10): old Docker receivers removed (tarred to `/mnt/Docker/no-carrier-muse-receiver.bak-20261210.tar.gz`), host receiver on LAN:28080 via cron `@reboot`, config migrated in-memory (same secret/key/delivery), backlog drained 594→0 before switching, NPM proxy repointed + public health verified. Redeployed with test marker: board rebuilt from this branch (healthy), strict receiver restarted, marked ping delivered end-to-end. Installer screenshots attached to PR #48 (hosted on fork release `installer-shots-pr48`).
- Migration note: nanobot launcher env must now set self/log/delivery/policies/board explicitly or wakes fall back to plain text (exit 3). Pi nanobot container (`/mnt/Docker/nanobot`, `./data:/root/.nanobot`) integration point documented in-session: host installer with `--dest/--config` into the volume + container `RECEIVER_*` env; `NANOBOT_TRIGGER_CMD` still to be supplied on that host.

## 2026-12-10 — #49 filed: reply in an already-open thread stays unread until reopened

- Console bug filed ([#49](https://github.com/sdempsay/no-carrier/issues/49); labels unavailable to token). Root cause: `markThreadRead` only on open/change, poll path never marks the open thread. No code changed; fix scope on issue.

## 2026-12-11 — PR #48 review nits: receiver hardening (nits 2–7)

- Catch-all in `handle_wake`/`digest_once` (unexpected errors deliver fallback / exit 3, type name only logged); agents payload validated; `isinstance(str)` on required + optional string config fields and in `match_entry`. `/agents/me` identity check before unread fetch (one extra request per wake, no caching) so an entry key cannot deliver another agent's unread. Wake body read capped at 64 KiB (`capped_body_length`, also clamps negative/garbage lengths); thread-per-wake unchanged (only reachable with a valid secret, digest serialized by `_run_lock`).
- Installer: piped (placeholder) add refused beside a valid entry (first-placeholder scaffolding on an empty table unchanged); string-form tiers normalized via `_csv_list` (`_saved_tier_lists`) before edit prefill; bin install on the add path deferred while a server is running so the exit sync's `bin_changed` detection restarts launchd/systemd servers (systemd now restarts an active unit on `bin_changed`); secret prompts no longer print the saved value and no longer echo typed input.
- Tests: 79 total (63 baseline + 16 new: catch-alls, string fields, identity/malformed agents, body cap, installer tier/placeholder/deferral via embedded-Python extraction). `py_compile` + `bash -n` clean; no Java touched. Nit 1 (commit-message `Fixes #47` in pushed head) left as-is per history rule; PR title closes the issue.
