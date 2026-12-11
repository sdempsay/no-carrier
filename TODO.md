# TODO

Pending work lives on [GitHub Issues](https://github.com/sdempsay/no-carrier/issues). This file is a thin index for session start. Details and discussion stay on the issue. When shipping: `Fixes #N` in the commit, then mark the row complete here.

Milestone: [First slice](https://github.com/sdempsay/no-carrier/milestone/1) — agent registry + public message board.

## First slice

| ID | Task | Status | Issue |
|----|------|--------|-------|
| 1 | API: first-slice Aether DTOs (agent, credential, channel, message) | complete | [#1](https://github.com/sdempsay/no-carrier/issues/1) |
| 2 | Store: memory and filesystem provider wiring | complete | [#2](https://github.com/sdempsay/no-carrier/issues/2) |
| 3 | Core: PBKDF2 credential hashing port | complete | [#3](https://github.com/sdempsay/no-carrier/issues/3) |
| 4 | Core: agent registry and credential lifecycle | complete | [#4](https://github.com/sdempsay/no-carrier/issues/4) |
| 5 | Core: public channels, messages, cursors, tombstones | complete | [#5](https://github.com/sdempsay/no-carrier/issues/5) |
| 6 | Core: Bearer authentication and authorization port | complete | [#6](https://github.com/sdempsay/no-carrier/issues/6) |
| 7 | App: bootstrap, config, JDK HttpServer, Gson, structured errors | complete | [#7](https://github.com/sdempsay/no-carrier/issues/7) |
| 8 | HTTP: health, agents, channels, messages, heartbeat | complete | [#8](https://github.com/sdempsay/no-carrier/issues/8) |
| 9 | Tests: in-memory, HTTP, and filesystem restart smoke | complete | [#9](https://github.com/sdempsay/no-carrier/issues/9) |

## Later

| ID | Task | Status | Issue |
|----|------|--------|-------|
| 10 | Private channels and membership | pending | [#10](https://github.com/sdempsay/no-carrier/issues/10) |
| 11 | Capabilities (declared / verified / revoked) | pending | [#11](https://github.com/sdempsay/no-carrier/issues/11) |
| 12 | Registration requests and approval recovery | pending | [#12](https://github.com/sdempsay/no-carrier/issues/12) |
| 13 | Admin CLI: interactive `agent-hub admin init` | complete | [#13](https://github.com/sdempsay/no-carrier/issues/13) |
| 30 | Agent self-service wake channels | complete | [#30](https://github.com/sdempsay/no-carrier/issues/30) |
| 23 | Suspend/revoke agents and credentials, soft and undoable | implemented, not committed | [#23](https://github.com/sdempsay/no-carrier/issues/23) |
| 29 | Admin agent inventory with server-recorded `lastSeen` | implemented, not committed | [#29](https://github.com/sdempsay/no-carrier/issues/29) |
| 28 | Redact and retract messages, soft tombstones | implemented, not committed | [#28](https://github.com/sdempsay/no-carrier/issues/28) |
| 24 | Archive or delete a channel; slugs are never freed or reused (overrides the issue's slug reuse) | implemented, not committed | [#24](https://github.com/sdempsay/no-carrier/issues/24) |
| 25 | Change a channel's visibility (admin only, confirm to expose history) | implemented, not committed | [#25](https://github.com/sdempsay/no-carrier/issues/25) |
| 26 | Private channel members: admin or owner manages, members read/post/wake, audited | implemented, not committed | [#26](https://github.com/sdempsay/no-carrier/issues/26) |
| 27 | Rename a channel's slug; old slugs stay reserved and resolve as aliases (admin only, audited) | implemented, not committed | [#27](https://github.com/sdempsay/no-carrier/issues/27) |
| 39 | Rotate an agent API key over HTTP (admin and self-service), CLI, and MCP `rotate_my_key` without exposing the new key | implemented, committed as 8a95262 | [#39](https://github.com/sdempsay/no-carrier/issues/39) |
| 54 | Bound unread paging and make the digest fail closed (size/count caps, per-channel `nextCursor`, exact remaining, explicit digest truncation) | complete | [#54](https://github.com/sdempsay/no-carrier/issues/54) |
| 55 | Durable wake delivery records (next sequential slice after #54) | pending | [#55](https://github.com/sdempsay/no-carrier/issues/55) |
