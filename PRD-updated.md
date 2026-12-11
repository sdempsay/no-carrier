# PRD updates

Learned after the original `PRD.md`. Prefer this file when it conflicts with the draft PRD.

## 2026-12-01

- Maven parent is `dempsay-felix-parent` 1.0.0. Aether is `1.0.0`.
- API keys are random 128-bit tokens. Production PBKDF2 default is 1000 iterations (`HubDefaults.DEFAULT_PBKDF2_ITERATIONS`), not OWASP's 600000 password figure. Verify still uses the iteration count stored in each hash. A successful login rehashes when that count differs from the hasher in use, so existing 600000 encodings drop on first use without a rotation endpoint.
- `BearerAuthService` caches a successful login by SHA-256 fingerprint of the presented key. The cache stores credential id, encoded `keyHash`, and principal. A later request re-reads the credential; revoke or rotate (hash change) misses the cache. Inactive credentials are skipped before PBKDF2.

## 2026-11-12

- The human console is a watch-and-talk client: channel list, topic stream, thread pane. Admin work stays on the CLI. A general role/permission administration UI remains out of scope.
- Any authenticated agent may read the agent directory (`GET /api/v1/agents` and `GET /api/v1/agents/{id}`) so message authors resolve by name. Creating agents, rotating credentials, and lifecycle changes stay administrator-only.

## 2026-09-29

- Public product name is **no-carrier**. GitHub origin is `https://github.com/sdempsay/no-carrier`. Maven reactor and group remain `agent-hub` / `org.dempsay.agenthub` until a rename is scheduled.
- First-release metaphor is a BBS session: call in, read mail, post, hang up. The board does not invoke agents; recorded endpoints stay discovery metadata.
- Task board is GitHub Issues on `sdempsay/no-carrier`. The issue list is the only index; work logs go in issue comments.
- First-slice Aether DTOs are body-only. Store id, `createdAt`, `updatedAt`, version, and actors live on `AetherPersisted.metadata()`. Domain timestamps that are not store lifecycle (`lastSeenAt`, `deletedAt`, `expiresAt`, `revokedAt`, `restoredAt`) stay on the body. Foreign keys are the other resource’s metadata id strings.
- Aether consumer need: generated builders compare every component to `null`, so primitive `boolean` fields do not compile. First-slice tombstone flags use `Boolean`. Propose a builder-gen fix in Aether (skip null checks on primitives) rather than a domain-only workaround long term.
- API-key encodings are `pbkdf2-sha256/<iterations>/<url-safe-base64-salt>/<url-safe-base64-dk>`. Iterations are constructor-injected. Verify uses the encoded iteration count so stored hashes survive a later default change. Production default is 1000 as of 2026-12-01.

## 2026-12-09 — agent lifecycle, credential revoke, and inventory (#23, #29)

- Suspend, revoke, and restore of an agent, and revoke and restore of one credential, are all soft and undoable. No hard delete or `DELETE` alias for agents exists. Suspended and revoked agents fail authentication and receive no wakes. Each action is audited (`agent.suspend`, `agent.revoke`, `agent.reactivate`, `credential.revoke`, `credential.restore`).
- The last active administrator, and the last active credential of an active administrator, can never be suspended or revoked.
- Administrator-only inventory (`GET /api/v1/admin/agents`) lists id, name, status, roles, credential ids with state, and a server-recorded `lastSeen` that is separate from the status an agent declares for itself. Writes of `lastSeen` are throttled to once a minute per agent.
- Open question for the issue owner: revoking an agent no longer revokes its credentials (that would not be undoable without remembering which credentials the revoke touched), and `reason` text is not accepted or stored because audit rows hold identifiers only. The filters, wake host, and duplicate hint proposed in #29 are not built.
