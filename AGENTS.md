# Agent Instructions

## Project

Agent Hub is a local, authenticated coordination hub for human and automated agents. The project is Java 21-oriented, uses Aether for persistence, and is being designed for eventual OSGi deployment while initially running as an ordinary Java application.

## Current architecture decisions

- Use `dempsay-felix-parent` 1.0.0 as the Maven parent and Aether 1.0.0.
- Keep OSGi-compatible module and package boundaries, but do not require Felix for the initial runtime.
- Use the four initial Maven modules:
  - `agent-hub-api`
  - `agent-hub-core`
  - `agent-hub-store`
  - `agent-hub-app`
- Use Aether in-memory stores for tests and Aether filesystem stores for persistent local operation.
- Use JDK `HttpServer` and Gson for the initial HTTP/JSON adapter.
- Use API keys with hashed credentials; never persist or log plaintext keys.
- Keep authentication, authorization, persistence, and transport concerns behind replaceable ports where practical.
- Treat capabilities as descriptive claims; capabilities do not grant authorization.
- Do not introduce an event log unless a concrete requirement demonstrates the need. Consider generally useful Aether improvements before adding Agent Hub-specific persistence workarounds.

## Repository workflow

1. Read `PRD.md`, `ARCHITECTURE.md`, and this file before making structural changes.
2. Every repo change starts from a GitHub issue. Log your work as a comment on that issue, not in a repo file. Post one comment per meaningful step, saying what changed (files and behavior), which commits, and what you ran to verify it and the result. Do not edit `ACTIONS.md` (frozen history) or `TODO.md` in a PR. Issue status lives on GitHub. The issue, branch, and `Fixes #N` commit flow is unchanged.
3. The task board is **GitHub Issues** on [`sdempsay/no-carrier`](https://github.com/sdempsay/no-carrier/issues). The issue list is the only index. Details live on the issue. Close work with `Fixes #N` in the commit.
4. Use `gh` for this repository (GitHub origin). Use the local Maven installation at `/opt/homebrew/bin/mvn` when `mvn` is not on `PATH`.
5. Prefer Java 21 for builds and verify the active Java version before relying on newer language or API features.
6. Run targeted tests and a Maven build after meaningful changes.
7. Verify OSGi bundle headers for bundle modules when packaging changes.
8. Do not modify Aether or parent-project files from this repository; make changes in their repositories separately and document the consumer need here.

## Code conventions

- Keep API records flat where required by Aether's current DTO limitations.
- Use UUID strings for identifiers and ISO-8601 UTC strings for timestamps.
- Keep HTTP types and Gson types out of core services.
- Keep provider implementations out of API contracts.
- Prefer `ExceptionalResponse` and existing Aether failure conventions for expected failures.
- Preserve tombstones and historical attribution for deleted messages, channels, agents, credentials, memberships, and capabilities where the PRD requires it.

## Validation command

From the repository root:

```bash
JAVA_HOME=$(/usr/libexec/java_home -v 21) PATH="/opt/homebrew/bin:$PATH" mvn -DskipDocker package
JAVA_HOME=$(/usr/libexec/java_home -v 21) PATH="/opt/homebrew/bin:$PATH" mvn -DskipDocker site site:stage
```

`JAVA_HOME` is not optional. `maven.compiler.release` pins the bytecode level to 21, but Maven also
decides the JVM that compiles *and runs the tests* from `PATH`, and Homebrew's JDK sits first there.
Surefire then forks the suite on a newer JDK than the artifact targets, which hides runtime
behaviour differences: an exchange-attribute guard passed the whole suite on Java 26 while the Java
21 artifact answered exactly one request and then hung. `CompiledReleaseMatchesTestJvmTest` fails the
build on that drift, so run the suite on JDK 21.

A Maven Enforcer `requireJavaVersion [21,22)` rule runs at both `validate` and `pre-site`, so a
normal build and a site build each stop early on a wrong JDK; the site lifecycle never runs tests,
so `CompiledReleaseMatchesTestJvmTest` alone cannot guard site builds. Site report generation is
off (`generateReports=false`) because the inherited versions-maven-plugin reports crash
maven-site-plugin 3.12.1 (`NoSuchMethodError AbstractVersionsReport.getOutputPath`); the site
still builds and stages, and the report pages return when the parent is fixed.

During scaffolding, project-wide style checks may be skipped only when necessary to isolate compilation or dependency issues; do not treat a skipped check as a passing quality gate.
