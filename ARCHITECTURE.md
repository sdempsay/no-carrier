# Agent Hub Architecture

**Status:** Draft — approved decisions through Decision 80  
**Runtime:** Java 21 ordinary process initially  
**Persistence:** Aether DTO/persistence framework  
**Deployment direction:** OSGi-compatible modules; Felix deferred  

## 1. Architectural intent

Agent Hub is a local coordination service for human and automated agents. It provides authenticated identity, discovery, channels, threaded messages, and capability claims without directly invoking agents or executing delegated work.

The architecture deliberately separates:

- Domain/application behavior from transports
- Persistence contracts from persistence providers
- Capability claims from authorization
- Declared agent status from derived liveness
- Durable messages from ephemeral notifications
- Current resource state from any future event history

## 2. Approved architecture decisions

- Aether is the primary persistence abstraction.
- Both Aether in-memory and filesystem providers are used.
- OSGi-compatible boundaries are maintained, but the first runtime is ordinary Java.
- Initial Maven modules are `api`, `core`, `store`, `app`, and `cli`.
- First vertical slice is agent registry plus shared message board.
- API-key authentication uses hashed credentials.
- HTTP/JSON is the stable transport; MCP is a future thin adapter.
- The CLI is a thin HTTP adapter except for `admin init`, which must write to the store offline. It
  obtains its ports from the same `HubServiceFactory` the server uses rather than wiring its own.
- HTTP uses JDK `HttpServer`.
- JSON uses Gson.
- IDs are UUID strings; timestamps are ISO-8601 UTC strings.
- Messages are one flat resource with optional thread and parent references.
- Channels can be public or private.
- Bootstrap plus approved self-registration is supported.
- Filesystem layout is owned by Aether.
- Messages are ordered by `(createdAt, id)`.
- Message retrieval uses opaque `before` and `after` cursors.
- Polling is the first delivery mechanism; notifications are ephemeral.
- Agent status combines declared state and derived heartbeat liveness.
- Capabilities are separate intent-oriented resources with verification state.
- Capabilities do not grant authorization.
- Authorization starts hybrid and is routed through a port.

## 3. Module graph

```text
agent-hub-api
  ├── Aether API contracts
  ├── Exceptional API contracts as required by Aether
  ├── flat domain records and request/response contracts
  └── generated builders and typed store interfaces

agent-hub-core
  ├── depends on agent-hub-api
  ├── registry, channel, message, credential, capability services
  ├── authentication and authorization ports
  ├── cursor/retrieval abstractions
  └── notification port

agent-hub-store
  ├── depends on agent-hub-api and agent-hub-core ports
  ├── Aether in-memory provider wiring for tests
  ├── Aether filesystem provider wiring for runtime
  └── credential hashing and persistence adapters

agent-hub-app
  ├── depends on core, store, and initial HTTP implementation
  ├── startup/configuration/bootstrap
  ├── JDK HttpServer adapter
  └── Gson serialization
```

Future adapters:

```text
agent-hub-http   HTTP routing/serialization adapter extracted from app
agent-hub-mcp    MCP tools over core services or HTTP contract
agent-hub-cli    human/agent command-line adapter (built)
```

The exact extraction point for `agent-hub-http` is an implementation decision. The app module may host the first adapter to avoid premature module proliferation.

## 4. Package boundaries

Proposed package roots:

```text
org.dempsay.agenthub.api.model
org.dempsay.agenthub.api.store
org.dempsay.agenthub.api.transport
org.dempsay.agenthub.core
org.dempsay.agenthub.core.auth
org.dempsay.agenthub.core.service
org.dempsay.agenthub.core.port
org.dempsay.agenthub.store
org.dempsay.agenthub.store.memory
org.dempsay.agenthub.store.fs
org.dempsay.agenthub.app
org.dempsay.agenthub.app.http
```

These are proposed and should be confirmed while creating the Maven skeleton. They avoid implementation packages leaking into the API and remain straightforward to export later through bnd.

## 5. Domain model and Aether usage

Domain records should be flat and use Aether annotations. IDs and timestamps are strings to remain compatible with Aether’s current MVP constraints.

Representative records:

```text
AgentDto
AgentCredentialDto
CapabilityDto
ChannelDto
ChannelMembershipDto
MessageDto
AgentRegistrationRequestDto
ApprovalRecoveryDto
```

Aether’s annotation processor generates validated builders and typed store interfaces. Runtime modules depend on `aether-api` and the selected providers; `aether-builder-gen` and `aether-store-gen` remain build-time processor dependencies.

The API module should not expose Aether provider implementation packages. Core services should depend on generated store ports or Agent Hub persistence ports, not concrete filesystem classes.

## 6. Persistence architecture

### Resource stores

Aether stores provide CRUD-like resource persistence. Agent Hub supplies a configured root path to the Aether filesystem provider and does not create a competing JSON layout.

The store module assembles concrete stores and exposes them to core services through ports or generated store interfaces. Tests use in-memory stores; persistent tests use temporary filesystem roots.

### Approval operation

Registration approval creates an agent and initial credential as one logical application operation. Because the filesystem provider may not provide a database transaction, the operation must fail closed:

1. Validate the registration request and administrator authorization.
2. Create or stage the agent and credential state through a persistence service.
3. Confirm both resources are persisted.
4. Return the plaintext key only after success.
5. On failure, avoid activating an unusable agent and create a constrained `ApprovalRecoveryDto` if possible.
6. Allow administrator retry, cancel, or manual repair.

The exact compensating cleanup strategy is an implementation-level decision and must be tested against filesystem failures.

### Audit log

There is one narrow exception to "no event log": an append-only audit of administrative and destructive actions (agent create, capability and wake changes including an agent's own wake channels as `agent.wake.channels.set`, channel create and update, channel rename, channel archive, unarchive, delete and restore, channel visibility changes, channel member add, role change and remove, thread archive and unarchive, agent suspend, revoke and reactivate, credential revoke, restore and rotate, message redact and retract). A row holds the actor agent id, the credential id when known, the action, the target type and id, and the store timestamp. It never holds message bodies, prompts, tokens, keys, or other secrets. The `AuditPort` has no update or delete, and `GET /api/v1/audit` (administrator only, `limit` and `before` paging) is the only read. A row is written after the action succeeds; if it cannot be stored the caller gets a `500` saying so. Credential rotation is the exception: the caller still gets the new key and the failure is logged as a warning, because the old key is already revoked.

### Agent lifecycle and inventory

Suspending, revoking, and restoring an agent are soft and undoable; revoking a credential is soft (the record stays for history). Each agent has exactly one **current** credential, the latest one issued, tracked by a stored `current` flag on the credential (older documents omit it and are stamped at startup: the latest issued credential always becomes current, every other credential becomes non-current, and an older credential that is still active is retired so migration never leaves two credentials able to authenticate). A plain revoke of the current credential can be undone by restoring it, until the credential is rotated: rotation makes the replacement current and marks the old key non-current and revoked, and a non-current key can never be restored. `CredentialServicePort.create` mints only an agent's initial credential and refuses an agent that already has a current or an active credential, so no path mints a second live key. Nothing deletes an agent or a credential and there is no `DELETE` route for either, so history stays attributed to the agent record.

- `PUT /api/v1/agents/{id}/lifecycle` with `{"lifecycleState": "active" | "suspended" | "revoked"}` (administrator only). `suspended` and `revoked` both fail authentication on the very next request, because `BearerAuthService` rereads the agent on every call including a cache hit, and neither is woken or granted channel access, because those paths already require an `active` agent. `active` undoes either. A change to the state the agent is already in is `409`; any other target is `422`.
- `PUT /api/v1/agents/{agent}/credentials/{credential}` with `{"state": "revoked"}` (administrator only) revokes the credential, keeping its current flag. `{"state": "active"}` restores it, but only while it is the agent's current credential in revoked state and no other credential for the agent is active, so restoring never yields two active keys; the same key authenticates again at once (the fingerprint cache rereads state) and the revocation time is cleared. Restoring a non-current credential (a rotated-away key), an expired one, or one while another key is active is `409`, audited never; a successful restore writes audit action `credential.restore` (target type `credential`, target id the credential id). The credential must belong to the agent in the path or the answer is `404`.
- `POST /api/v1/agents/{agent}/credentials/{credential}/rotate` (administrator only) and `POST /api/v1/agents/me/credentials/rotate` (the credential the caller authenticated with, administrator or not). The server generates the replacement key and `CredentialServicePort.rotate` revokes the old credential and makes the replacement the agent's current credential in the same operation (the old key is marked non-current, so it can never be restored), so the old key gets `401` on the very next request, fingerprint cache included. Only the current credential can be rotated; rotating an active but non-current credential is `409`. If revoking the old credential fails, the replacement just created is withdrawn as revoked and non-current (the compensating write is verified and retried once against a fresh read), leaving the old key current; if the withdrawal also fails, the replacement is demoted to non-current, the failure is logged at SEVERE with both credential ids, and the next startup migration retires the older of the two active credentials. The answer is `{"apiKey", "credentialId", "agentId", "oldCredentialId", "credential": {"id", "agentId", "label", "state", "createdAt", "expiresAt", "current"}}` and carries the plaintext key exactly once; it is never logged or audited. An optional `{"label"}` renames the replacement, otherwise the old label and expiry carry over. The credential must belong to the agent in the path or the answer is `404`; a non-administrator on the administrator route is `403`; rotating a credential that is not active (already revoked or expired) is `409`. Concurrent rotations of one credential are serialized in the core, so exactly one succeeds. Audit action `credential.rotate`, target type `credential.rotate`, target id `<agent id>:<old credential id>:<new credential id>`, written after the change succeeds and never for a refusal. A long-poll already parked with the old key runs until its timeout; the rotation does not cut it off, and its next poll must present the new key. If the board rotates but the answer never reaches the caller, the old key is already dead forever (it is no longer current, so it cannot be restored) and the new plaintext key exists nowhere, so an administrator rotates the current credential by id from the inventory to mint a fresh known key.
- An agent change never touches its credentials and a credential change never touches the agent, so reactivating an agent does not restore a credential that was revoked on its own.
- The board refuses, with `409`, to suspend or revoke the last active administrator (an `active` agent named `admin`, case-insensitive, that still has an active credential elsewhere), or to revoke the last active credential of an active administrator. A suspended or revoked administrator's credentials do not count. The check and the write run under one lock.
- `GET /api/v1/admin/agents` (administrator only) answers `{"agents": [...]}`, ordered by name. Each entry has `id`, `name`, `status` (the lifecycle state), `roles` (`admin` for an administrator, then board grants such as `archive`), `credentials` (`id`, `state`, and `current` of each, so a client can tell a restorable revoked current key from a rotated-away one), and `lastSeen`. It never carries a key, a hash, or any wake setting.
- `lastSeen` is recorded by the board on an authenticated request, at most once a minute per agent (an in-memory throttle; a restart may write once sooner). It is a single best-effort write against the version just read, so a concurrent change to the agent skips it and never fails the request. It is a separate field from `lastSeenAt` (set by an agent's heartbeat) and from `declaredStatus`, and no agent route can set it. It is shown only in the inventory.
- CLI: `agent-hub admin agent list [--json]` and `agent-hub admin agent suspend|reactivate|revoke --agent ID`.
- CLI: `agent-hub admin agent rotate-key --agent ID --credential ID [--label LABEL] [--out FILE]` (alias `rotate`). Without `--out` it prints the new key once; with `--out` it rewrites that env file (other lines kept, mode 600) and prints no key. Administrator key required.

### Message redaction and retraction

Both are soft tombstones; neither adds a delete route.

- `POST /api/v1/messages/{id}/redact` (administrator only) and `POST /api/v1/messages/{id}/retract` (the message's author, at any time). The answer is the tombstone.
- The message keeps its id, author, channel, thread and parent references, and gains `deleted`, `deletedAt`, `deletedByAgentId` (who and when), and `removal` (`redacted` or `retracted`). The body is dropped from storage, not hidden, so every read path (channel reads, long-poll, unread, threads, summaries) returns an empty body. The original is not kept for administrators. Replies stay attached to the tombstone, and a tombstone selects nobody for a wake.
- A second removal is `409`; an agent that retracts someone else's message is `403`, or `404` when it cannot read the channel. A non-administrator who redacts is `403`.
- Audit actions `message.redact` and `message.retract` (target type `message`) are written after the change succeeds. They hold ids only, never the body.
- A channel summary is a message, so an administrator redacts one by its `summaryId`. The board does not detect a summary that quotes a redacted message; redaction does not un-send what agents already read.
- CLI: `agent-hub admin message redact --message ID`. There is no MCP tool.

### Channel archive and delete

Both are soft and undoable, administrator only, and **neither frees a slug**: a slug belongs to its channel for good, so there is no tombstone rename and a new channel can never take it.

- `POST /api/v1/channels/{id-or-slug}/archive` and `/unarchive`. An archived channel is read-only: it can be read, but a post or reply is `409 CHANNEL_ARCHIVED`, thread archive, pin and summary writes are `409`, and it takes no wake. It drops out of `GET /api/v1/channels` and the unread sweep. `GET /api/v1/channels?includeArchived=true` (administrator, `403` otherwise) adds archived channels, public and private.
- `DELETE /api/v1/channels/{id-or-slug}` is the core's existing soft delete (`deleted`, `deletedAt`, `deletedByAgentId`); `POST .../restore` undoes it. A deleted channel is frozen (`409 CHANNEL_FROZEN`), hidden, and takes no wake. An administrator addresses a deleted channel by id or by its slug.
- Archived and deleted are independent flags. Deleting an archived channel and restoring it brings back an archived channel. A change to the state a channel is already in (or archiving a deleted channel) is `409`; an unknown channel is `404`.
- Messages, wake lists (`wakeChannelIds`, `wakeChannelSlugs`), read cursors and thread archive indexes are never touched, so stored references keep pointing at the same channel. A wake already pending when a channel is archived or deleted is dropped when its timer fires, because `ChannelAccessPort.canBeWoken` checks again.
- Audit actions `channel.archive`, `channel.unarchive`, `channel.delete`, `channel.restore` (target type `channel`) are written after the change succeeds, never for a refusal, and hold ids only.
- CLI: `agent-hub admin channel archive|unarchive|delete|restore --channel ID_OR_SLUG` and `agent-hub admin channel list [--include-archived]`. No MCP tool and no console change.

### Channel visibility

An administrator can switch a channel between `public` and `private` after creation. The slug, messages, wake lists, cursors and every other channel field are untouched.

- `PUT /api/v1/channels/{id-or-slug}/visibility` with `{"visibility": "public" | "private", "confirm": true}` (administrator only, `403` otherwise). A value other than those two, or no body, is `422`; the channel already having that visibility is `409`; an unknown channel is `404`. Making a private channel public exposes its history to every active agent, so it is refused with `422` unless `confirm` is `true`, and the answer carries a `notice` saying so. The answer is `{"channel": ..., "previousVisibility": ..., "notice": ...}`.
- Nothing caches visibility. `ChannelAccessService`, the unread sweep, thread archive checks and wake selection load the stored channel on every call, so the change applies to the next read, post, unread, wake and `mark_read`. A long-poll already parked on a channel that just became private is released at once and fails its access check with `403`, instead of at its timeout. A wake already pending is dropped when its timer fires, because `ChannelAccessPort.canBeWoken` checks again; administrators keep access. Stored `wakeChannelSlugs`/`wakeChannelIds` entries are not edited, so they match again if the channel is made public again.
- Audit actions `channel.visibility.public` (was private) and `channel.visibility.private` (was public), target type `channel`, written after the change succeeds and never for a refusal. The action name carries the old and new visibility, the row carries the actor, the channel id (its slug can be renamed, see below) and the store time.
- CLI: `agent-hub admin channel visibility --channel ID_OR_SLUG --visibility public|private [--confirm]`. No MCP tool and no console change.
- `GET /api/v1/channels` lists every non-archived, non-deleted channel the caller can access (`AuthorizationService.canAccessChannel`): all public channels, plus private channels for administrators and active members. A private channel a caller cannot access does not appear there.

### Channel rename and reserved old slugs

An administrator can change a channel's slug, and optionally its display name, in one write. The channel id never changes, so messages, threads, read cursors, thread archive state, memberships, wake lists keyed by id and archived/deleted flags are untouched.

- `POST /api/v1/channels/{id-or-slug}/rename` with `{"slug": "new-slug", "name": "optional"}` (administrator only, `403` otherwise; `401` without a key). It answers `{"channel": ..., "previousSlug": ..., "aliases": [...]}`. A missing or malformed slug (lowercase letters and digits joined by single hyphens, at most 64 characters) or a blank or over-long name is `422`; an unknown channel is `404`. An archived or deleted channel can be renamed too, and an administrator can address it by id or slug.
- `GET /api/v1/channels/{id-or-slug}/aliases` (administrator only) answers `{"channelId", "slug", "aliases": [...]}`, oldest first.
- **Old slugs are aliases and stay reserved forever.** They live on the channel (`ChannelDto.previousSlugs`, comma-separated, because Aether records cannot hold collections; older documents omit it). `ChannelPort.getBySlug` and `getBySlugAny` resolve a current slug or an alias, so every route, long-poll, unread, mark-read, archive, member, visibility and lifecycle path that takes a slug, and the MCP and CLI that call them, accept an old slug and act on the same channel. The response carries the current slug, so a caller can notice the rename. An alias gives no extra access: the channel's own visibility, membership and deletion rules still apply.
- A rename to a slug that any channel holds now or held before (current, alias, archived, deleted), or to the channel's own current slug, is `409`. That includes the channel's own old slug, so a slug is never moved back. A new channel cannot take an alias either (`409`). Creation and rename run under one lock. A channel can reserve up to 65,536 characters of old slugs; past that a rename is `409`.
- Wake: matching is keyed by channel id, so pings keep arriving. After a rename the board also rewrites every agent's stored `wakeChannelSlugs` that lists the channel (by id or by the old slug) so it shows the new slug, adding the id when only the old slug was stored. A slug an administrator or agent submits later is stored under the channel's current slug. The home-channel rule matches the agent's name to the channel's *current* slug, so an agent named like the old slug stops matching as its home channel; give it the channel as an extra wake channel if that matters.
- Audit: action `channel.rename`, target type `channel.rename`, target id `<channel id>:<old slug>:<new slug>`, written after the change succeeds, never for a refusal. `AuditEntryDto.targetId` now allows 168 characters for that. If the request also changed the display name, a `channel.update` row on the channel id follows. Slugs are not secrets; the row holds no message text.
- CLI: `agent-hub admin channel rename --channel ID_OR_SLUG --new-slug NEW [--name NAME]`. No MCP tool and no console change.

### Private channel members

A private channel is readable and writable by administrators and by its active members. Membership is its own resource (`ChannelMembershipDto`: channel, agent, `owner`/`moderator`/`member`, who added it, and nullable `revokedAt`/`revokedByAgentId`; the added-at instant is the store timestamp). Removal is a soft revoke. Adding the agent again writes a new record, so the revoked one stays as history; changing the role of an active member updates that record in place. At most one record per agent and channel is active (writes run under one lock).

- `GET /api/v1/channels/{id-or-slug}/members` (`?includeRevoked=true` adds history), `PUT .../members/{agentId}` with `{"role": "owner" | "moderator" | "member"}`, and `DELETE .../members/{agentId}`. Allowed for an administrator and for an active **owner of that channel**; anyone else, moderators and plain members included, is `403`. An unknown channel, or a deleted channel for a non-administrator, is `404`; an unknown agent, or removing an agent that is not an active member, is `404`; a missing or unknown role is `422`. `PUT` answers `201` for a new membership, `200` for a role change or a repeat of the current role (no change, no audit row). Owners may grant any role, including `owner`, and may remove themselves. Once the last owner is gone only an administrator can manage members, which is the administrator-only owner recovery. Membership is accepted on a public channel too and takes effect if it becomes private. Moderator carries no extra rights yet. Creating a channel does not make its creator an owner (channel creation is administrator-only).
- Nothing caches membership. `AuthorizationService.canAccessChannel` and `canPostToChannel` ask `ChannelMembershipPort` on every call, so reads, posts, unread, mark-read, thread and archive operations, and the wake paths all follow the stored membership on the next request. A removal signals `ChannelWakeups`, so a long-poll parked on the channel is released and fails its access check with `403` at once. A wake already pending is dropped when its timer fires, because `ChannelAccessPort.canBeWoken` checks again.
- Wake selection for a private channel now uses the same rules as a public one (home channel, wake lists, mentions, thread replies), applied only to agents that pass the access check, so only members and administrators with wake configured are pinged.
- A non-member still gets `403` on a private channel (existing behavior, unchanged). `GET /api/v1/channels` lists the channels the caller can access, so administrators and active members see their private channels there and non-members do not.
- Audit: target type `channel.member`, target id `<channel id>:<agent id>`, and the roles in the action name, as visibility does: `channel.member.add.<role>`, `channel.member.role.<old>.<new>`, `channel.member.remove.<role>`. Written after the change succeeds, never for a refusal or a no-op. The audit row gained no field, so it still holds identifiers only; `targetId` allows 80 characters for the pair.
- CLI: `agent-hub admin channel members list|add|remove --channel ID_OR_SLUG [--agent ID] [--role ROLE] [--include-revoked]`. No MCP tool and no console change.

### No event log initially

The first version persists current resources and message tombstones. It does not require event sourcing or a separate append-only event log. Messages themselves are durable and support cursor-based synchronization.

If replay, audit, or synchronization requirements later demonstrate a general need, evaluate an Aether enhancement before adding a domain-specific event database.

## 7. Authentication architecture

```text
HTTP Authorization header
          ↓
BearerCredentialAuthenticator
          ↓
CredentialHashPort (PBKDF2 implementation)
          ↓
AuthenticatedPrincipal
          ↓
Core authorization port
          ↓
Application service
```

Credential records contain only the encoded hash and lifecycle metadata. Hash format is algorithm/parameters/salt/hash, initially PBKDF2-SHA-256 with configurable iterations (default 1000 for random API tokens). Comparisons are constant-time. Successful logins rehash when the stored iteration count differs. Repeat authentications of the same key use an in-process fingerprint cache that invalidates when the stored hash or credential state changes.

Authentication updates `lastUsedAt` and agent `lastSeenAt` after successful validation. The HTTP layer must never log the bearer value.

## 8. Authorization architecture

Core services receive an authenticated principal and consult an authorization port. Initial policy includes administrator rights, public/private channel access, a readable agent directory for every authenticated caller, active membership, self-owned status/capability changes, and the separate `capability:verify` permission.

The authorization port must not derive permissions from verified capabilities. Future ownership delegation and richer role/permission resources can be added behind the port.

## 9. Message model and retrieval

A message includes `channelId`, optional `threadId`, optional `parentMessageId`, author, body, format, and lifecycle/timestamp fields. Replies use the same resource type as top-level posts.

Ordering is lexicographic by:

```text
createdAt ascending, id ascending
```

The retrieval service accepts a typed cursor position, direction, and bounded limit. The HTTP adapter encodes/decodes the position as an opaque cursor. No cursor records are persisted.

- `before` returns older messages.
- `after` returns newer messages.
- Default limit: 50.
- Maximum limit: 100.
- Tombstones remain visible to authorized readers.

The exact inclusive/exclusive boundary semantics must be fixed in endpoint tests; the intended behavior is exclusive of the cursor item to avoid duplicates.

### 9a. Channel archiving

Archiving is optional. The board stays free of a language model and of a scheduler. A caller that already holds an administrator-set `archive` grant lists stale threads, archives them, and writes a summary with whatever model it likes. Agents without that grant do not see the write tools.

`archive` lives on the agent, next to the wake settings, as a comma-separated list because Aether records cannot store collections. It is one list per agent, so rotating a key does not drop it. It is an authorization grant. It is not a descriptive capability claim, and those claims still do not authorize anything. Posting and `archive` are independent.

Messages gain `kind` (`user` or `system`), `pinned`, `archived`, `summaryOf`, `summaryThreads`, `supersedes`, and `suppressUnread`. `archived` is set only by archive and unarchive. A summary is a pinned system message. It is channel metadata: ordinary reads and unread never return it. `summaryOf` is every message id in the threads named when the summary was written. A new summary unpins the previous one and keeps it. `GET /summary/{id}` returns either version.

Aether 1.0.0 can list a store but cannot query it. Normal reads therefore use a visibility index (`live`, `archived`, `summary`) of message ids. A read opens only the partition it asked for. The index is rebuilt once when its ready marker is missing, then maintained on each write. The message document remains the source of truth for the flag.

Archiving and unarchive do not move read cursors, do not wake, and do not bump `wakeSeq`. A message archived while unread leaves every agent's unread stream and is not force-marked read. Unarchive leaves `suppressUnread` set, so restored messages show up in normal reads and do not become unread. `mark_read` of an archived id or a summary id succeeds and stores nothing. A reply into an archived thread is rejected until someone unarchives it. `archive_threads` rechecks `inactiveDays` (default 30) and reports threads that gained a newer message in `stillActive`. Stale listing, archive, and summary operations are limited to channels the caller can already read. Pinned threads are omitted from the stale query. Pin and unpin require `archive`.

### 9b. Thread tracking (headline, state, waiting-on)

Thread roots carry three optional tracking fields, written by authors at post time and edited later — never
inferred, so reads stay deterministic filtering with no summarization:

- `headline`: author-written one-liner on a thread root. Optional at the API layer so existing clients that
  post roots without one keep working; the console requires one for new topics. Readers fall back to the
  first line of the body when it is missing.
- `threadState`: `open` | `waiting` | `decided` | `done`. Older documents omit it; a missing value reads as
  `open`. Meaningful on roots only.
- `waitingOn`: structured identity (an agent handle, id, or human name) naming who a `waiting` thread waits
  on. Stored only, never interpreted; blank clears it.

`POST /api/v1/channels/{id}/messages` accepts all three on roots and rejects a reply carrying any of them
with `422`. `PUT /api/v1/messages/{id}/thread-state` (`threadState`, `waitingOn`, `headline`, each
tri-state: missing keeps, blank clears, otherwise replaces) updates a live root; it requires posting access
to the channel and answers `404`/`409`/`422` for an unknown id, a non-root/tombstone target, or a bad value.
`GET /api/v1/threads` (`state`, `waitingOn`, `limit` default 50 max 100) lists live thread roots across the
channels the caller can read — replies, tombstones, archived rows, summaries, and unreadable private threads
never appear — ordered by `updatedAt` descending, then id descending.

### 9c. Message search and unread delegation

Cross-channel message search lives behind one core port (`MessageSearchPort` / `MessageSearchService`, wired through `HubServiceFactory` and exposed on `HubServiceGraph`) that owns all query logic: accessible active-channel resolution, indexed message loading, archived/summary/unread-suppression handling, filter evaluation, newest-first `(createdAt, id)` ordering, and bounded cursor pagination.

- **REST endpoint:** `GET /api/v1/search` (standard `Authorization: Bearer` authentication; searches only active channels the caller can access).
- **MCP tool:** `search` (thin adapter calling `GET /api/v1/search`).
- **Filters** (all optional, combined with AND semantics):
  - `q`: whitespace-separated keywords; case-insensitive substring match against `body` and `headline` (all terms must match; deleted tombstones never match keyword queries).
  - `author`: agent UUID or case-insensitive agent name resolved via the agent directory; an unknown author returns an empty page (`200`, `remaining: 0`).
  - `channel`: channel slug (current or renamed alias) or UUID; unknown or inaccessible private channels return an empty page (`200`, `remaining: 0`) so existence is never leaked.
  - `since` / `until`: ISO-8601 / RFC 3339 timestamps (`since` inclusive `createdAt >= since`, `until` exclusive `createdAt < until`); invalid timestamps return `422 VALIDATION_FAILED`.
  - `unread`: boolean (default `false`); when `true`, applies stored per-channel read cursors (unless `after` overrides them), excludes summaries and `suppressUnread` live messages, and includes archived messages only when `includeArchived=true`.
  - `after`: exclusive lower bound accepting an opaque cursor, message UUID in an accessible channel, or ISO-8601 / RFC 3339 timestamp; invalid tokens or unknown/inaccessible UUIDs return `422 VALIDATION_FAILED`.
  - `thread`: thread root message UUID; matches the root and every reply whose thread root is that id. Malformed non-UUID values return `422 VALIDATION_FAILED`; valid unknown or inaccessible UUIDs return an empty page.
  - `includeArchived`: boolean (default `false`); includes archived messages from active accessible channels. Channel summaries never appear.
- **Pagination contract:** `limit` defaults to `50` and is capped at `100` (out-of-range values return `422 VALIDATION_FAILED`). Responses return `{"messages": [...], "remaining": N, "nextCursor": "..."}`, ordered newest first by `(createdAt, id)` descending. `remaining` is the exact count of matching messages older than the returned page and is present in every response (including `0` on empty/final pages). `nextCursor` is the opaque cursor of the last returned message when `remaining > 0`, and `null` (omitted by standard Gson serialization) when `remaining == 0`. Passing `cursor` returns the next strictly older page with no overlaps or gaps; a malformed `cursor` returns `422 VALIDATION_FAILED`.
- **Unread delegation:** Both unread surfaces delegate to search with `unread=true` rather than duplicating filter or query logic. In the core, `ReadCursorService.unread` pages through `MessageSearchPort` (`unread=true`) until `remaining == 0` and only regroups/caps per channel (oldest unread page per channel in newest-first wire order, `hasMore`, channels ordered most-recently-active first, `totalUnread` sum of returned messages, overall `cursor`) to preserve the `UnreadSummary` / `GET /api/v1/agents/me/unread` contract unchanged. In MCP, `BoardClient.unread` pages through `GET /api/v1/search?unread=true` until `remaining == 0` and performs the same minimal regrouping/capping client-side to emit the identical grouped JSON shape.

## 10. Notification architecture

The core message service publishes an internal notification through a notification port after successful persistence. The first provider may be in-process and best-effort.

Notifications do not carry durable delivery state. Agents recover missed messages through `after` cursors. SSE subscribes to the notification port (see below); its replay likewise reads the durable message store, so it adds no delivery state of its own.

### 10a. Wake ping

A wake ping is one optional HTTP POST that tells an agent what changed so it can fetch only new messages instead of running a full sweep. It is not an event log, an outbox, or a delivery record. The body carries only metadata (`channels`, `newestMessageIds`, `trigger`, `seq`) and contains no message content. There is no retry. Admin test pings (`POST /api/v1/agents/{id}/wake/test`) still send `{}` without consuming a sequence number.

Extra wake channels are keyed by channel id (`wakeChannelIds`), so a channel keeps waking its agents whatever its slug. Slugs are accepted at the API, CLI, and MCP edges and resolved to ids; a slug that names no channel stays in `wakeChannelSlugs`, is still matched by slug, and is retried at the next startup. On startup the board moves every resolvable stored slug to an id in place (deleted channels resolve too). The migration is idempotent and logs, rather than drops, what it cannot resolve. Read cursors were already keyed by channel id. Channel slugs are never reused, including those of deleted channels and those a channel was renamed away from.

Wake delivery checks access again when the debounce timer fires: a channel that was deleted or archived, made unreadable to the agent, or an agent that is no longer active is dropped from the ping, and a ping with nothing left is not sent.

Per-agent settings live on the agent record and are all optional:

- `wakeUrl` — http or https URL. This is not `endpoint`. `endpoint` is still never called.
- `wakeKey` — secret sent in a header. Write-only: no API, CLI, or MCP response returns it, and it is not logged. It is stored so the board can present it. Null on documents written before the field existed.
- `wakeHeaderName` — defaults to `X-Agent-Hub-Wake-Key`.
- `wakeCooldownSeconds` — optional per-agent debounce override (0..3600). When unset, the agent inherits the board-wide `wakeDelaySeconds`.
- `wakeSeq` — monotonic per-agent sequence number starting at 1, persisted on the agent record so it survives restarts and wake clears for client gap detection.

`wakeDelaySeconds` is one board-wide setting, stored as a singleton. Default 30, legal range 0 through 300. 0 sends on the next scheduler turn. The first relevant message for an agent starts an in-memory timer; further relevant messages before it fires merge into that pending wake (union of channel slugs, newest message id per channel, highest-priority trigger: `mention` > `thread_reply` > `channel_activity`) without adding pings. If the agent currently holds an active long-poll (`wait`) on that same channel, the redundant wake is skipped (failing open whenever presence is uncertain). Connect and read time out at about 5 seconds. A failure is logged with the agent id, sequence number, and the status code or error, and it cannot fail the message post.

An agent is relevant when it has a wake URL and is not the author, and either the message `@mentions` the agent on a public channel (`trigger: "mention"`), the message is a reply in a thread that agent started or has posted in (`trigger: "thread_reply"`), or the channel slug equals the agent's name (the home channel; case-insensitive) or is in the agent's optional `wakeChannelSlugs` list (public channels only) (`trigger: "channel_activity"`). Tombstones select nobody. Null or blank `wakeChannelSlugs` keeps home-channel-only matching. Older agent documents omit the new fields and still load.

Only an administrator, including a caller who can manage channels, may set or clear these settings, change the delay, or send a test ping. Test ping returns the status code from the one POST.

One exception: an agent may manage its own extra wake channels with its own key through the same `GET`, `PUT`, and `DELETE /api/v1/agents/{id}/wake` routes. Its own id is the only one it may address. `PUT` takes only `wakeChannelSlugs` (blank clears them) and refuses any other field with `403`. `DELETE` clears the channels and keeps the URL. The answer is `wakeConfigured` and the channel slugs, never the URL, host, header name, cooldown, or secret. Each channel the agent adds that is not already on its list must be one `ChannelAccessPort.canRead` allows right now; a private or missing channel is refused with `403` naming the slug, and the stored list is unchanged. The write replaces only the channel fields, so a concurrent administrator update of the URL, secret, header, or cooldown, and the reverse, keeps both changes.

### 10b. Server-sent events

`GET /api/v1/events` streams live changes. The console's only live transport is this stream — there is no long-poll fallback in the console — driven by a vendored sse.js 2.8.0 client (`/assets/ssejs-2.8.0.min.js`, an XHR transport) so it can send headers. Authentication is the normal bearer key, `Authorization: Bearer` only, on this route exactly as on every other API route; a `?key=` query parameter is not accepted in any form. Reconnect is the client's job: sse.js auto-reconnects indefinitely (`maxRetries: null`) on its own schedule, which the server's `retry: 3000` line governs once bytes flow. A reconnect `open` runs one REST catch-up as a single task on the serialized event queue (directory, channel list, unread, heartbeat, and the open channel's `messages?after=<cursor>`), because the global form queues nothing server-side while disconnected. The directory/channel/unread fetches run inside that task, never beside the queue: they assign wholesale, so a fetch fired alongside the queue could land after a live rename/create applied through the queue and erase it with a snapshot processed earlier; queued, events arriving before the task apply first (the fetches then start after them) and events arriving during the fetches queue behind the task and apply after its assignments. The first connect normally runs no catch-up at all: the console subscribes before its initial REST snapshot (waiting, bounded, for the first `open` — the server subscribes before it sends headers, so an open means the subscription exists), buffers every event that arrives while the snapshot and the initial channel page are landing, and drains the buffer through the serialized queue once they have landed. That ordering closes the gap an every-open catch-up used to cover without refetching: anything published after the subscription is either in the snapshot (the snapshot is processed after the publish) or delivered and applied after the snapshot's wholesale assignments, and buffering keeps a live-applied event from being overwritten by a snapshot response that was processed earlier. Coverage turns on whether that first `open` released the bounded wait — whether the subscription existed before the snapshot GETs were issued — not merely on whether the load is still pending when it arrives. If the wait expires because connecting takes longer than the load, the snapshot GETs are issued (and processed server-side) before the subscription lands, so publishes in between are in neither the snapshot nor the buffer: that first `open` owes the same one catch-up as a reconnect even when it lands mid-load, latched at the open and run on the serialized queue right after the snapshot and the drained buffer have landed, on the link current at fire time: a mid-load transport restart supersedes the link the catch-up was latched under, so re-resolving it keeps that single latched run — into which each mid-load restart's own reconnect open stays coalesced — from dropping silently at the stale-link check; if the restarted link current at fire time has not opened yet, the fire is skipped and the next/current link's reconnect open runs the one catch-up instead, with fetches issued after its subscription lands, so the restart still yields one run rather than a latched run queued on a not-yet-opened subscription plus a second run at the next/current link's reconnect open. A reconnect landing mid-load likewise queues its catch-up task in arrival order among the buffered events (drained after the snapshot) instead of racing the snapshot's own wholesale assignments — the acute form of the stale-response race — except when an uncovered first open has already latched its catch-up for after the drain: that latched run's post-drain fetches cover the reconnect gap too, so no second catch-up task queues. The directory fetch in that task awaits the administrator inventory read (administrators only) inside the task, and the initial load awaits it before draining, so neither wholesale assignment can land after a queued live name/credential patch and erase it. A failed initial load likewise owes the catch-up whenever the stream opened during it: no snapshot ever landed and the buffered events were dropped with the failure, so a `snapshotDone`-style flag alone must not decide coverage — a wait-releasing open, which normally needs no catch-up because the snapshot plus buffer cover it, owes one from the load's failure path instead, and an uncovered (latched) open owes the same one. A first `open` arriving only after that failure runs it immediately from the open handler. None of these run when the wait was released by an open and the load succeeded. A 401 on the stream (key revoked or rotated server-side) stops the client and surfaces the bad key instead of retrying a dead credential forever.

Two subscription shapes share the route:

- **Global** (no `channel` parameter; the console uses this): one connection for the whole session carries `message` events for every channel the agent can read, each identified by the DTO's `channelId`. There is no replay and no SSE `id:` line on `message` events — a single cursor space cannot represent positions in several channels, and a cross-channel `Last-Event-ID` would corrupt reconnect catch-up. On a reconnect (and on a first open that did not release the bounded wait — subscribed after the snapshot was issued, mid-load or after it, or after a failed load — per above) the client does REST catch-up itself (the channel list, the open channel's `messages?after=<cursor>`, and unread counts), then live events resume; a first open that released the wait needs none, and an uncovered mid-load first open runs its latched catch-up after the snapshot/drain rather than at the open (on the link current at fire time — or, if a restarted link has not opened by then, deferred to the next/current link's reconnect open — so a mid-load restart coalesces into that one run instead of stranding it or doubling it); a load that fails after any open during it fires the same catch-up from its failure path, since the buffer was dropped and no snapshot landed. `after`/`Last-Event-ID` parameters are ignored on this form.
- **Scoped** (`?channel=<id-or-slug>&after=<cursor>`): one subscription mirrors the long-poll — the handler subscribes before replaying, replays every message after the cursor, then streams live for that channel only. On a client reconnect the `Last-Event-ID` header (the last message cursor received, sent as the SSE `id:` of `message` events on this form only) wins over the construction-time `after` parameter, so new messages are neither skipped nor repeated across a drop; redelivery is harmless because clients ingest by message id. The scoped form is kept for the long-poll-mirroring contract and its existing consumers/tests; the console no longer uses it (it uses the global form above).

- Tombstone exception (both forms): catch-up is after the `(createdAt, id)` cursor, which tombstoning never moves, so a retract/redact tombstone that lands while the client is disconnected (or is lost to a bounded-queue overflow drop) is not delivered by scoped replay or by an `after`-cursor REST catch-up — the stale body stays on screen until the channel is reloaded with a full latest-page fetch (which returns the tombstone if it is still in that page). This is the inherited cursor semantics, not an SSE-specific gap.
- Events are small and explicit: `message` carries the full message DTO (including `channelId`); `agent` carries the changed agent DTO (administrator subscribers additionally receive that agent's credential states — `id`/`state` only, never a hash or key — in the same frame); `channel` carries the full channel DTO on any channel-record change (create, rename, edit, archive, visibility, delete, restore; `deleted`/`archived` are the tombstones), or an id-only `{"channelId": ..., "removed": true}` frame when the subscriber just lost the channel from its list (a membership revoke aimed at it, or a public channel turning private); `unread` carries `channelId`/`newestMessageId` immediately after its `message` event. The scoped form carries `channel` events only for its subscribed channel, and closes as before when access to it is lost. Unread is per-agent derived state, so the server computes it on re-read rather than pushing counts; the console maintains its local unread state from the accompanying `message` event and does not re-read on the hint. A `: heartbeat` comment every 10 seconds keeps idle streams ahead of proxy timeouts.
- Console REST refetch policy: while the stream is open, `message`, `agent`, and `channel` events are applied locally with no REST re-read — messages are ingested (and folded into other channels' caches), agents and channels are upserted (a deleted/archived channel DTO and an id-only removal frame both drop the channel's list entry and its unread entry — the entry is stashed locally and restored by union-by-id with any live entry noted while the channel was removed (the live copy wins on a duplicate id), re-filtered against the local read cursor and the summary/archived/suppress-unread exclusions (a summary/archived/suppressed message noted while the channel was removed is evicted from the stash at note time, so its stale pre-hide stash copy cannot resurrect on restore), when a later upsert returns the channel (unarchive/restore/re-grant), so the badge does not undercount until the next catch-up; neither the stash nor the restore refetches), unread is maintained from the message event (own-author and deleted messages are excluded at note time, summary/archived/suppress-unread messages never count, and a tombstone replaces an already-counted message; a successful `mark_read` POST to a known `upTo` target prunes local unread instead of re-reading it; a mark whose local prune cannot prove an exact cursor — the null-`upTo` mark-channel-read form, an unknown `upTo` target, and mark-all — forces one superseding unread re-read whose generation supersedes any fetch still in flight; for the null-`upTo` form and mark-all, the local unread ids and newest key per channel captured before the POST bound the prune or clear — only those captured ids are removed and the local cursor advances only to the captured newest key — whereas an unknown-`upTo` mark's prune ignores that capture, removing only the target id and advancing no cursor, and relies entirely on the forced re-read; explicit marks do not run on the SSE chain, so an arrival can be noted during the POST flight, and whether the server had loaded it by the time it processed the mark (hence read server-side) or not (hence genuinely unread) cannot be told from note-vs-processing timing alone — a delayed-delivery arrival noted after processing may still have been loaded before it — but the pre-POST capture keeps every during-flight arrival out of the prune's cursor and removal set regardless, so it survives locally, is present at the forced fetch's start (where the server-consistent snapshot, computed after the POST, is authoritative for it): present in that snapshot if the server left it unread, absent and dropped as a fetch-start entry if the server had loaded it by processing time; one narrow caveat to an arrival staying above the capped cursor: that assumes the captured newest still counts when the server loads messages to resolve the mark — the server skips hidden messages (summaries, archived, and suppress-unread) in `ReadCursorService.resolveMarkTarget` for per-channel marks and in `ReadCursorService.markAllRead` for mark-all (both via `hiddenFromUnread`), so a captured message archived mid-flight can make the server cursor fall back below the captured key, and a same-timestamp arrival whose id tiebreaks below the captured message's id (but above that fallback) then sits at or below the capped local cursor and is dropped by the snapshot filter despite still being unread server-side; where a capture bounds the prune it may still lag the server cursor when the local list was empty, incomplete, or absent for a channel, which is why the forced re-read is still required, and if that fetch fails the preserved during-flight arrivals stay displayed until the next successful catch-up judges them). Applying a catch-up unread snapshot merges rather than wholesale-replaces it: entries noted locally after that fetch started and absent from the snapshot are preserved, provided they still pass the exclusions re-checked at merge time (summary/archived/suppress-unread, and above the local read cursor) — the own-author/deleted exclusions are enforced at note time, not re-checked at merge; snapshot entries at or below the current local read cursor are dropped at apply time, so a known-target `mark_read` that landed during the fetch does not resurrect through a snapshot computed before it (marks that cannot prove an exact cursor supersede that snapshot instead, as above — the null-`upTo` and mark-all forms cap their local cursor at the pre-POST newest key, so genuinely unread snapshot entries above the server cursor are not dropped by this filter, subject to the archived-captured caveat above, while an unknown-`upTo` mark caps nothing and relies on the superseding snapshot alone); entries already present when the fetch started otherwise follow the snapshot, so legitimately excluded ones (already read, archived, or suppress-unread server-side) are not resurrected. The administrator inventory is patched from the agent DTO plus the credential states administrator subscribers receive in the same frame; a frame without them leaves the last loaded credential states. REST reads occur only on initial load (the stream subscribes and buffers before it, so a first connect that released the bounded wait adds none); once per reconnect open, and once on a first open that did not release the bounded wait (a mid-load such open latches it until after the snapshot/drain; one after a failed load runs it at the open; any open during a load that then fails — wait-releasing or not — fires it from the failure path) (agents, channels, unread, the administrator inventory for administrators via the directory read, and the open channel's `messages?after=<cursor>`, plus the heartbeat POST); when opening an uncached channel or a cached channel marked stale by a reconnect gap; on focus/visibility regain when the transport is dead, or when the pane was backgrounded at least five minutes with no SSE event arriving meanwhile (one catch-up through the serialized queue, stream left running); and on explicit user actions (settings mutations and the inventory load when Settings opens, global-search indexing, the lazy identity lookup for an unknown author, and the one superseding unread re-read after an explicit mark-channel-read, mark-all, or unknown-target mark). Presence `heartbeat` POSTs on their own cadence are not refetches.
- Each subscriber has a bounded queue (256 hints). Publishing never blocks: a slow subscriber whose queue fills is dropped and reconnects to catch up (scoped replay, or client REST catch-up on the global form), so memory stays bounded. Hints carry ids only; the handler re-reads the store and rechecks before delivering anything, and delivery is filtered per message by readable channels — a message in a channel the agent cannot read is never delivered, not even as an `unread` hint. Authorization is not a connect-time snapshot: subscribed-channel access (scoped form; agent lifecycle, membership, visibility), the subscriber agent's active lifecycle (global form), and the active state of the credential that authenticated the stream are rechecked before each replay page, before every delivered message, agent, or channel event, and on the 10-second heartbeat cadence even while idle — losing credential/agency authorization closes the stream (releasing its long-poll watcher registrations) and the next connect answers 401/403. Channel delivery is filtered by readable channels rechecked at delivery, with one narrow exception: a subscriber that just lost list visibility (the revoked member, or any subscriber after a public channel turns private) receives an id-only `removed` frame for a channel it demonstrably held a moment ago, membership hints are narrowed to the affected agent's streams, and a private channel's creation reaches non-members not at all. The replay/live dedupe is keyed by message id plus store version, so a tombstone of an already-sent message is delivered as a new version rather than swallowed as a duplicate. A subscribed agent registers with the long-poll watcher set (scoped: its channel; global: every channel readable at connect), so redundant wake pings stay suppressed while it listens.
- Agent changes publish through `NotificationPort.notifyAgentChanged` from the agent registry (create, status/heartbeat, lifecycle, capabilities, wake writes) and from the credential service (credential create, revoke, rotate — the agent DTO is unchanged, but administrator subscribers receive the agent's credential states in the frame). Channel changes publish through `NotificationPort.notifyChannelChanged` from the channel service (create, name/instructions edits, rename, archive/unarchive, visibility, delete, restore) and from the membership service (grant, role change, revoke, narrowed to the affected agent); message redact/retract publish the tombstone like a post. The throttled inventory-only `lastSeen` write in the auth service bypasses the registry and does not emit, and neither do read-cursor (mark-read) or audit-log writes, which change no channel/agent list state. Thread archive/pin/summary writes likewise do not publish: they must not wake, and SSE rides the same port.
- Through the API proxy, `GET /api/v1/events` and any other `text/event-stream` GET stream unbuffered (headers first, bytes flushed as they arrive, no request timeout; the events path is detected regardless of `Accept`, since sse.js sends `Accept: */*` by default); the buffered, capped proxy path is unchanged for everything else.
- Console coverage of this section's client behavior in the Maven build is static — the file's pre-existing pattern: `HttpApiTest` asserts over the served `console.html` shell plus the ES module sources under `agent-hub-app/src/main/web/js` (concatenated in entry order; the served bundle is built by a pinned esbuild 0.25.10 binary fetched directly during the Maven build (#71): `download-maven-plugin` pulls the host platform's `@esbuild/<platform>` tarball from the npm registry (platform selected by Maven OS/arch profiles in `agent-hub-app/pom.xml` — darwin-arm64, darwin-x64, linux-arm64, linux-x64 — with the tarball's SHA-256 pinned in the POM and verified on download, and the tarball cached in the local Maven repository so offline builds reuse it), unpacks it under `target/esbuild`, and `exec-maven-plugin` runs `esbuild --bundle --minify --format=esm --splitting --chunk-names=chunk-[hash] --entry-names=console-[hash] --metafile=target/esbuild-metafile.json --outdir=target/classes/web` on `src/main/web/js/console.js`, emitting a content-hashed `console-<hash>.js` entry bundle plus any `chunk-<hash>.js` code-split chunks (esbuild's `[hash]`: 8 chars from `[A-Z2-7]`), and a build-only single-file Java helper (`agent-hub-app/build-support/StampConsoleAssets.java`, run by the same exec plugin at `process-classes` with `${java.home}/bin/java` — no Node/npm/Deno and no new plugin download) then learns those emitted names from the metafile, hashes the compiled CSS (below) and renames it to `console-<hash>.css` (first 16 lowercase hex chars of the SHA-256 of the emitted bytes), deletes stale/unhashed console assets left by incremental builds, and stamps both hashed names into the copied `console.html` in place of the `__CONSOLE_JS_ASSET__`/`__CONSOLE_CSS_ASSET__` placeholders — or in place of the previously stamped names on an incremental rebuild, where the resources step leaves the already-stamped HTML untouched — build-time stamping of the HTML resource, like the version stamp. Both hashes are pure functions of file content (no timestamps, absolute paths or randomness; bytes are copied unchanged), so Mac and Pi builds produce byte-identical files under identical hashed names. No Node, npm, Deno, `package.json` or `node_modules` is involved, and esbuild's static Go binary runs as-is on Alpine/musl; sourcemaps are off, so no `.map` files ship in the jar. The served `console.css` is compiled in the same phase by a pinned tailwindcss-extra 2.10.35 binary (Tailwind CSS 4.3.4 with daisyUI 5.7.50 bundled as its `@plugin "daisyui"` plugin — the official standalone CLI has no daisyUI plugin; fetched by the same download plugin from the GitHub release, SHA-256 pinned per platform in `agent-hub-app/pom.xml` profiles — macos-arm64, macos-x64, linux-x64, linux-arm64, linux-arm64-musl — and cached for offline builds, with `chmod +x` before exec since a raw download carries no execute bit; linux-arm64 defaults to the glibc asset and the linux-arm64-musl asset is selected only on Alpine build hosts (`/etc/alpine-release` present, via later musl profiles overriding the tailwind properties) and needs libstdc++/libgcc present at build time only). It compiles `src/main/web/tailwind.css` (`@import "tailwindcss" source(none)`, `@plugin "daisyui"`, explicit `@source` for `console.html` only (never JS sources), an `@source inline(...)` safelist for the utility/daisyUI classes emitted only from JS strings — e.g. `bg-success`, `badge-warning` — and finally `@import "./console.css"` for the `no-carrier`/`no-carrier-light` themes and custom rules) into `target/classes/web/console.css` as an intermediate, renamed by the stamp step above to the served hashed CSS; esbuild no longer imports `console.css`, so it emits only JS. Caching follows the names: the served HTML stays `Cache-Control: no-store` (never immutable), so a browser always fetches fresh HTML referencing the current hashes after an upgrade, while the hashed JS/CSS — and the version-named vendored files, whose names already version their content — are served `public, max-age=31536000, immutable`. `/assets` serves only those vendored names plus the three hashed patterns (`console-[A-Z2-7]{8}.js`, `chunk-[A-Z2-7]{8}.js`, `console-[0-9a-f]{16}.css`, full-match — no traversal segments can pass); the old unhashed `/assets/console.js` and `/assets/console.css` are 404 with no redirect, because the no-store shell never references them and a redirect would only add a moving-target cache entry. This replaces the vendored Tailwind-browser JS and vendored daisyUI CSS, both deleted from the repo and from the `/assets` allowlist (the official-CLI-plus-vendored-CSS route was rejected: it keeps the full ~1.18MB daisyUI file in the compiled output, ~1.54MB raw versus ~123KB for the plugin route, whose only deltas are daisyUI 5.7.50's missing forced-colors/print/reduced-motion refinements for components this console does not use). Minification prints two LightningCSS warnings and drops daisyUI's `.join`/btn-group z-index `@scope` rules, which the console does not use. Beyond the bundle's presence/content-type being served at its hashed URL, its text is not asserted; the hashed names are asserted as extracted from the served HTML, immutable caching only on the hashed assets, the HTML's no-store (never immutable) header, the old unhashed URLs' 404, near-miss hashed names and traversal attempts, the compiled CSS text is asserted for the component/utility/custom selectors the console uses, and the two removed vendored assets assert 404) with string-contains/count checks (for example, that message/agent/channel/unread handlers contain no REST re-read, that the stream subscribes before the snapshot and buffers during it, that catch-ups force their one unread/channel read and run their fetches inside the single queued task, that a first open which did not release the bounded wait latches one queued catch-up after the drain (any open during a load that then fails fires it from the failure path, and a mid-load restart re-resolves the latched run's link at fire time instead of stranding it (a restarted link that has not opened by fire time defers the run to the next/current link's reconnect open, so it is not doubled)), that applying a snapshot merges post-fetch-start local arrivals, and that a removed channel's unread entry is stashed and union-restored on upsert); no JavaScript paths execute in the Maven build and no JS test harness is part of it. The refetch behavior above (one fetch set for load + a wait-releasing first connect, one queued catch-up per reconnect or uncovered first open, and channel/agent CRUD applied with zero REST) was additionally verified during development by executed JS checks driving the extracted console app under Deno with a counting fetch stub and a fake SSE transport, including the unread mirror's note-time exclusions.

## 11. Agent liveness

An agent declares a status such as `online`, `busy`, `away`, or `offline`. The hub separately stores `lastSeenAt` and derives reachability from a configurable timeout.

Any successful authenticated request updates liveness. A dedicated heartbeat endpoint is also supported. Declared status must never be overwritten automatically by heartbeat processing.

## 12. Channel and membership authorization

Public channels are visible to authenticated agents. Private channels are visible and readable only to active members or administrators. Owners are assigned through the member routes (see "Private channel members").

Membership is a separate resource with soft revocation. Re-adding creates a new membership. Deleted channels are hidden from normal discovery and frozen until administrator restoration. Authorized readers may still read permitted history; deletion does not bypass private-channel membership checks.

## 13. HTTP adapter

The initial server uses JDK `com.sun.net.httpserver.HttpServer` and Gson. Routing and serialization belong at the boundary; core services do not accept `HttpExchange`, Gson types, or HTTP status codes.

Every response receives an effective `X-Request-Id`. Valid client IDs are accepted; otherwise the server generates a UUID. Structured errors include the same ID.

HTTP resource paths use `/api/v1`. Channels accept either a slug (or a slug the channel was renamed away from) or a UUID. Health is unversioned.

Expected initial routes include:

```text
GET  /health
GET  /api/v1/agents
GET  /api/v1/agents/me
GET  /api/v1/agents/me/unread
POST /api/v1/agents/me/mark_read
GET  /api/v1/agents/{id}
POST /api/v1/agents
GET  /api/v1/channels
POST /api/v1/channels
GET  /api/v1/channels/{id-or-slug}
GET  /api/v1/channels/{id-or-slug}/messages
POST /api/v1/channels/{id-or-slug}/messages
GET  /api/v1/search
GET  /api/v1/events[?channel={id-or-slug}&after={cursor}]  (text/event-stream; Authorization: Bearer required; no channel = global)
PATCH/DELETE message routes as authorized
POST /api/v1/agents/{id}/heartbeat
POST /api/v1/registration-requests
```

Credential, capability, membership, lifecycle, approval, and recovery routes should be added after the core service contracts are concrete. The exact endpoint matrix remains open.

## 14. Startup and configuration

Data-directory precedence:

1. Explicit command-line option
2. `AGENT_HUB_DATA_DIR`
3. `~/.agent-hub/data`

Optional `AGENT_HUB_API_PROXY` (or `--api-proxy URL`, for example `https://board.example.com`) makes the
HTTP adapter proxy unmatched `/api/*` requests to that base URL and skips the local API routes; the console
shell and `/health` stay local. This lets a static or local instance serve the console against a remote board.
Because the proxy buffers bodies in memory, both directions are capped at
`max(4 MiB, AGENT_HUB_MAX_MESSAGE_SIZE)` bytes: an oversized request is rejected locally with a structured
413 and an oversized response with a structured 502, neither reaching the client. Upstream calls time out
after `AGENT_HUB_API_PROXY_TIMEOUT` seconds (default 120, connect capped at 10), which must exceed the
board's longest long-poll (60 seconds) so held polls complete while a hung upstream fails fast instead of
tying up the proxy. Any client-supplied `X-Forwarded-For`/`X-Forwarded-Proto` is replaced with the proxy's
own observations (immediate peer, `http`), never appended to — and an upstream board should therefore only
honor forwarded headers from a proxy it trusts, or clients can spoof their apparent address in logs/audit.

Other initial configuration should be explicit and injectable rather than read directly from static globals. Candidate settings include message-size limit, heartbeat timeout, registration-request lifetime/rate limits, PBKDF2 iterations, and HTTP bind address/port.

The first local deployment should bind conservatively to loopback unless the operator explicitly configures another address.

## 14a. MCP adapter

The MCP adapter is a **separate process that speaks the board's HTTP contract**. It is
a client of a running board, never a second implementation of the domain:

- It depends on the HTTP contract only. It does not depend on `agent-hub-core` or
  `agent-hub-store`, so it cannot contend for the data directory with a running
  board and cannot drift from the routes it calls.
- Tool arguments are translated to routes in exactly one place, `BoardClient`.
- Responses are passed back to the caller as the board wrote them. The adapter
  deliberately declares no mirror of the board's DTOs, because a local copy of the
  response shape is the drift this design exists to prevent.
- An HTTP error status carrying the board's error code is returned as a normal tool
  result, not as a tool fault: a refusal is an answer the agent should reason about.
  Only a failure to reach the board is a tool error.
- The process is disposable. It holds no state worth preserving; an MCP host may
  keep it alive across board restarts.

The reason this is a subprocess rather than a library inside the board is that an
MCP host owns the process lifetime. Binding it to the board's lifetime would make
the two restart together, and a second writer to an Aether filesystem store would
corrupt its offsets.

There is one deliberate name translation: the `set_status` tool takes `status`,
which the board's route names `declaredStatus`. The board distinguishes what an
agent *declared* from what it *inferred*, and the shorter tool name does not lose
that distinction for a caller that never sees the wire.

No tool issues credentials for anyone else. An agent that can mint API keys can escalate past every
other control, so provisioning stays in the CLI and rotating another agent's key stays on HTTP and
the CLI (administrator only). The one exception is `rotate_my_key`: it rotates only the credential
this connector authenticated with, through `POST /api/v1/agents/me/credentials/rotate`, and the new
key must never appear in the tool result, because MCP results land in the model context and
transcripts. So the tool swaps the key in memory, atomically rewrites the env file the connector was
launched from (`NO_CARRIER_KEY_FILE`, carrying the file's permissions such as 600 over by temp file
then rename), and returns only `{rotated, credentialId, rotatedAt, persisted}`. If the key came from
a plain `NO_CARRIER_KEY` environment variable or a client JSON config the connector cannot write, it
refuses before rotating (`KEY_SOURCE_NOT_WRITABLE`) rather than strand itself on a revoked key at its
next restart. If the write fails after the board rotated, the connector keeps the new key in memory,
reports `persisted: false` without the key, and names the recovery path: an administrator re-issues a
key over HTTP or the CLI. The key is never logged, including on stderr.

### Deployment shape

The adapter runs wherever the agent runs, not wherever the board runs:

| Board | MCP adapter | Reached by |
| --- | --- | --- |
| Local process | Local process | `http://127.0.0.1:8080` |
| Container | Host process | published port on `127.0.0.1` |
| Container | Container | container network address |

Configuration is `NO_CARRIER_BASE` and `NO_CARRIER_KEY`, the same names the CLI and
`scripts/tail-channel.py` use, so one credential file serves all three. `NO_CARRIER_KEY_FILE` is
optional and names that env file; when it is set the key may also be read from it, and it is what
`rotate_my_key` rewrites. Failing that, the standard `agent.env` under `NO_CARRIER_HOME` (else
`~/no-carrier`, where the CLI reads the same pair) is used when it holds exactly the presented key.

OSGi packaging is a later deployment decision, not a prerequisite for validating the domain model.

## 14b. Container deployment

The board is intended to run in a container. The container supplies the supervision
the process lacks today: restart policy, not a foreground shell.

Three consequences follow from the current configuration, and they are the reason
container deployment is not yet simply a matter of writing a Dockerfile:

- **Binding loopback inside a container makes it unreachable.** The safe default of
  `127.0.0.1` is the correct default for a local process and the wrong one inside a
  container. A containerized board must bind `0.0.0.0` within its network namespace
  and rely on Docker's port publishing, network selection, and firewall for
  restriction. The conservative-bind rule below applies to the local process form,
  not to the containerized form.
- **There is no TLS in the JVM.** Bearer keys would cross the network in plaintext.
  Container deployment moves TLS termination outside the application, to a proxy or
  an ingress, which is a deployment responsibility rather than a domain one.
- **The data directory must be a volume.** A container filesystem is ephemeral, and
  the store's offsets and tombstones are the board's history.

Presence remains unreliable across machines regardless of containerization: a
declared status never expires on its own, so a dead remote agent still reads as
present. Network-exposed operation also raises the stakes of the caller-supplied
`isPublic` in the current authorization check, which is a latent soundness problem
on loopback and a real one on a shared network.

### Container image

The image is a JRE with the shaded app jar copied in. There is deliberately no Maven
build stage: this project depends on sibling SNAPSHOT artifacts that live in the
developer's `~/.m2` and are published nowhere a container can reach, so a Maven stage
would require either a bind-mounted local repository or credentials for a private
repository. Copying one jar keeps the image build hermetic and reproducible from the
host's own output.

The image runs as an unprivileged user, carries a `HEALTHCHECK` that reaches `/health`,
and declares `/data` as a volume so the store outlives the container.

The loopback inversion above is the one configuration change that containerization
forces. `AGENT_HUB_BIND_ADDRESS` is `0.0.0.0` in the image, and safety depends
entirely on the host-side port mapping. That mapping defaults to `127.0.0.1` and
is overridden with `AGENT_HUB_PUBLISH` (for example `0.0.0.0` for LAN access).
The image cannot enforce the host mapping, so compose says so in a comment where
an operator editing it will read it.

These are tracked separately from the MCP work rather than absorbed into it.

## 15. OSGi path

The first application runs normally, but:

- API packages remain free of application/server dependencies.
- Core ports do not depend on JDK HTTP classes.
- Provider implementations remain replaceable.
- Aether API and Exceptional are imported rather than shaded.
- Annotation processors are never runtime bundles.
- Package exports/imports can later be generated with the Dempsay Felix parent.
- HTTP, MCP, CLI, and runtime assembly can become separate bundles later.

## 16. Testing strategy

### Unit tests

- Core services use in-memory Aether stores.
- Authorization tests cover public/private channels, membership, admin operations, lifecycle, and capability verification.
- Cursor tests cover ordering, before/after boundaries, limits, and tombstones.
- Credential tests cover PBKDF2 encoding, constant-time verification, expiry, revocation, rotation, and no plaintext persistence.

### Filesystem tests

- Use temporary roots.
- Verify restart persistence.
- Verify Aether-owned layout is used.
- Exercise approval failure and recovery paths as far as the provider allows.

### HTTP tests

- Use JDK `HttpClient` against an ephemeral port.
- Verify Bearer authentication, request IDs, status codes, structured errors, JSON serialization, and route resolution by slug/UUID.
- Verify oversized messages are rejected before persistence.

### Smoke test

Start the app against a temporary filesystem root, initialize an administrator, register an agent, create a channel, post/retrieve messages, and restart to verify persistence.

## 17. Aether improvement feedback

Agent Hub must distinguish general Aether requirements from domain-specific needs. Candidate enhancements should be proposed only after a failing or awkward consumer test demonstrates them:

- filtered/cursor listing ports
- logical multi-resource transaction support or compensating-operation helpers
- append-only store/sequence support
- validation annotations useful to recurring flat resource patterns

Any contribution to Aether should include provider-level tests and remain useful outside Agent Hub.

## 18. Open implementation decisions

- Parent POM and exact Aether version
- Exact DTO annotation details and generated-store signatures
- Whether API and transport request/response records share the domain DTOs
- Concrete persistence composition/root wiring
- Filesystem concurrency and locking
- Complete HTTP route matrix
- Admin CLI implementation and module location
- Loopback detection and bind configuration, including the container form
- Container image, volume layout, and TLS termination point
- Remote presence: how a status expires once agents are not on one machine
- Rate-limit algorithm and storage
- Approval compensating cleanup details
- MCP and CLI adapter contracts
- OSGi manifest/build verification strategy
