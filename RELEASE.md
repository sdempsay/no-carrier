# RELEASE.md: Mac Studio Docker release workflow

Refs #22.

This is how a no-carrier release is built and published. Shawn's decisions are recorded in
issue #22:

1. **No CI.** Every release is built and pushed from the Mac Studio. Nothing runs on GitHub
   Actions or any other CI runner.
2. **Multi-arch.** Every release image is built for `linux/amd64` and `linux/arm64` with
   `docker buildx`.
3. **Docker Hub, not GHCR.** Tagged images go to Docker Hub, under Shawn's Docker Hub
   account, signed in on the Mac Studio.
4. **Repository name `no-carrier`:** `sdempsay/no-carrier`.

5. **Releases go from release branches.** A release is cut from a branch named for the
   release line (for example `1.0-release`), not from master. See step 0.

The `Dockerfile` is runtime-only. It compiles nothing and only copies in the pre-built exec
jars, so the Maven build always runs first.

Variables used below:

- `NO_CARRIER_VERSION`: a Compose variable chosen for this document. It picks the image tag
  on the target host and is not an application setting.
- `VERSION`: the bare release version, such as `1.0.2`; use the same value for Maven,
  Git, GitHub Packages, Docker Hub, and the optional GitHub release.

## 0. Before starting: Mac Studio and SSH prerequisites

Run the release from the Mac Studio checkout. If GitHub access uses SSH, unlock the
macOS login keychain before the first fetch, pull, or push:

```bash
security -v unlock-keychain ~/Library/Keychains/login.keychain-db
```

This may prompt for the macOS login-keychain password. Do not put that password in the
repository, shell history, or automation configuration. The command may be unnecessary
when the keychain is already unlocked.

The release commands below assume the repository is at `/path/to/no-carrier` and that
`origin` points to `https://github.com/sdempsay/no-carrier.git` (or the equivalent SSH
remote). Keep unrelated untracked files out of release commits; `git commit -am` does
not include them.

---

## 0. Cut the release branch and tag

Master carries the next development version (a `-SNAPSHOT`, such as `1.1.0-SNAPSHOT`).
Releases are cut from a release branch:

1. Create or update the release branch (for example `1.0-release`) and merge master into it,
   so everything that should ship is in it.
2. Renumber the Maven version to the release version (a "Renumber to 1.0.1" commit). Use the bare
   version for the git tag, with no `v` (`1.0.1`, not `v1.0.1`). The image tag and the GitHub
   release use the same bare version.
3. Publish the release jars to GitHub Packages, then tag that same commit and push the
   release branch and tag.
4. Check the tag contains what you expect before building an image from it:
   `git merge-base --is-ancestor <commit> <tag>`. An image built from a branch that is cut
   before a feature merged will not contain that feature.

Build the image from a clean worktree at the tag (for example
`git worktree add --detach ../nc-release-<version> <version>`), so master is not disturbed.

For the normal in-place release workflow, the version-bump and publication sequence is:

```bash
# Start on the release branch, after pulling it up to date.
git checkout 1.0-release
git pull origin 1.0-release

# Set the next bare release version, and replace PREVIOUS_VERSION in the commit message.
VERSION=1.0.2
PREVIOUS_VERSION=1.0.1
mvn versions:set -DgenerateBackupPoms=false -DnewVersion="$VERSION"
git diff --check
git commit -am "Renumber $PREVIOUS_VERSION -> $VERSION"

# Build and publish Maven artifacts before publishing the Git tag.
mvn clean install | tee "/tmp/oc-${VERSION//./}-build.txt"
mvn -DskipTests deploy | tee "/tmp/oc-${VERSION//./}-deploy.txt"

git tag "$VERSION"
git show -s --format='%H %D %s' "$VERSION"
git push origin 1.0-release
git push origin --tags
git ls-remote --heads --tags origin 1.0-release "refs/tags/$VERSION"
```

Build and push the Docker image using the commands in step 2c, then verify it using
step 3. If a complete Docker log is needed, capture both output streams explicitly:

```bash
docker buildx build --progress=plain \
  --builder no-carrier-builder \
  --platform linux/amd64,linux/arm64 \
  -t sdempsay/no-carrier:"$VERSION" \
  -t sdempsay/no-carrier:latest \
  --push . > "/tmp/nc-${VERSION//./}-docker.txt" 2>&1
```

Do not use `| > file`: Docker build progress is normally written to stderr, and that
pipeline form creates an empty file instead of capturing the build output. The `oc-`
prefix used for the Maven logs in the example is historical; `nc-` is the clearer name.

After the image push and verification, return the working checkout to master:

```bash
git checkout master
git status --short --branch
```

The release branch should contain only the intentional version-bump commit plus its tag;
unrelated untracked files must remain uncommitted.

## 1. Build the Java artifacts (Mac Studio)

### 1a. GitHub Packages read auth (one-time)

`pom.xml` resolves `aether` and `dempsay-felix-parent` from GitHub Packages. The repository
id is `github`:

```xml
<repositories>
  <repository>
    <id>github</id>
    <url>https://maven.pkg.github.com/sdempsay/maven-repository</url>
```

GitHub Packages requires authentication even for reads. Add a server entry to
`~/.m2/settings.xml` whose `<id>` matches the pom's repository id, `github`. Use your GitHub
username and a **classic** personal access token with the `read:packages` scope:

```xml
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <servers>
    <server>
      <id>github</id>
      <username>sdempsay</username>
      <password>YOUR_CLASSIC_PAT_WITH_read:packages</password>
    </server>
  </servers>
</settings>
```

Keep this file out of the repo and do not commit it. The placeholder text above is not a
real token.

### 1b. Build and test

This is the build command the repo uses (`Dockerfile`, `README.md` BUILD.TXT, `AGENTS.md`).
`JAVA_HOME` points at JDK 21, because Homebrew's newer JDK comes first on `PATH`.

```bash
cd /path/to/no-carrier
JAVA_HOME=$(/usr/libexec/java_home -v 21) PATH="/opt/homebrew/bin:$PATH" mvn -DskipDocker verify
```

`verify` runs the tests and packages the artifacts. It produces the two exec jars that the
image copies:

- `agent-hub-app/target/agent-hub-app-<version>-exec.jar`, which becomes `/home/agenthub/agent-hub.jar`
- `agent-hub-mcp/target/agent-hub-mcp-<version>-exec.jar`, which becomes `/home/agenthub/agent-hub-mcp.jar`

The `Dockerfile` matches them with `*-exec.jar`, so a version bump does not require editing it.

The site build must pass too (Refs #35). It generates the documentation site and stages it
under `target/staging`:

```bash
JAVA_HOME=$(/usr/libexec/java_home -v 21) PATH="/opt/homebrew/bin:$PATH" mvn -DskipDocker site site:stage
```

Site report generation is off (`generateReports=false`, mirroring `dempsay-felix-parent`)
because the inherited versions-maven-plugin reports crash maven-site-plugin 3.12.1
(`NoSuchMethodError AbstractVersionsReport.getOutputPath`); the site still builds and stages,
and the report pages return when the parent is fixed. A Maven Enforcer `requireJavaVersion
[21,22)` rule runs at both `validate` and `pre-site`, so both commands stop early on a wrong
JDK: the site lifecycle never runs tests, so `CompiledReleaseMatchesTestJvmTest` alone cannot
guard site builds.

### 1c. Read the version

The image tag uses the same version as the Maven artifacts, set by `<version>` in the root
`pom.xml`. On a release branch or tag that is the release version (for example `1.0.1`). On master it
is a `-SNAPSHOT` and is **not** a version to release or tag as an image. Build releases from the
release branch or tag.

```bash
VERSION=$(JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn help:evaluate -Dexpression=project.version -q -DforceStdout)
echo "$VERSION"
ls agent-hub-app/target/*-exec.jar agent-hub-mcp/target/*-exec.jar   # names should carry $VERSION
```

**Alternative to a local build:** if the release's jars are already in GitHub Packages, you can
copy them instead of rebuilding. This uses the `github` server in `~/.m2/settings.xml`, so no token
appears on the command line. Run it from the worktree at the tag:

```bash
mkdir -p agent-hub-app/target agent-hub-mcp/target
for m in app mcp; do
  JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q -B dependency:copy \
    -Dartifact=org.dempsay.agenthub:agent-hub-$m:"$VERSION":jar:exec \
    -DoutputDirectory=agent-hub-$m/target -Dmdep.useBaseVersion=true \
    -DremoteRepositories=github::::https://maven.pkg.github.com/sdempsay/no-carrier
done
shasum -a 256 agent-hub-*/target/*-exec.jar   # record the hashes
```

---

## 2. Build and push the multi-arch image (Mac Studio)

### 2a. One-time buildx setup

```bash
docker buildx create --name no-carrier-builder --driver docker-container --use
docker buildx inspect --bootstrap
```

The `--driver docker-container` matters. The default Docker Desktop builder cannot push a
multi-platform image. If the builder already exists, skip this and pass
`--builder no-carrier-builder` in 2c, which leaves your default builder untouched.

### 2b. Log in to Docker Hub

```bash
docker login   # Shawn's Docker Hub account
```

### 2c. Build both architectures and push

Run this from the repo root, **after** step 1b. The `Dockerfile` has no Maven stage, so
without the exec jars the `COPY` steps fail.

```bash
docker buildx build \
  --builder no-carrier-builder \
  --platform linux/amd64,linux/arm64 \
  -t sdempsay/no-carrier:"$VERSION" \
  -t sdempsay/no-carrier:latest \
  --push .
```

Issue #22 also proposes a git-sha tag. To add one, append
`-t sdempsay/no-carrier:"$VERSION-$(git rev-parse --short HEAD)"`.

---

## 3. Check the pushed image

```bash
docker buildx imagetools inspect sdempsay/no-carrier:"$VERSION"
```

The manifest list should include both `linux/amd64` and `linux/arm64`. Attestation entries
(`unknown/unknown`) are normal and can be ignored.

Check that no secret is baked into the layers:

```bash
docker buildx imagetools inspect sdempsay/no-carrier:"$VERSION" --raw
docker history --no-trunc sdempsay/no-carrier:"$VERSION"
docker image inspect sdempsay/no-carrier:"$VERSION" --format '{{json .Config.Env}}'
```

None of these should show an administrator key, an agent key, or a wake secret.

---

## 3a. GitHub release (optional)

A GitHub release is a convenient place for notes. It is **not required** to install the MCP
client: the board serves its own MCP jar at `GET /agent-hub-mcp.jar` (no login), and the image
already contains that jar (see "Installing the MCP client jar on a host" below).

If you do publish a release, create it for a tag that already exists, and do not edit or delete
earlier releases or tags:

```bash
gh release create "$VERSION" --verify-tag --title "$VERSION" --generate-notes \
  --notes "<short summary and the image sdempsay/no-carrier:$VERSION>"
```

Attaching assets is optional. The 1.0.1 release also carries `agent-hub-mcp.jar` (a renamed copy of
`agent-hub-mcp/target/agent-hub-mcp-<version>-exec.jar`) and the app jar. `scripts/install-mcp.sh`
does not use them: it downloads the jar from the board. They only matter if someone sets `MCP_URL`
to the release asset.

---

## 4. Deploy on the target host (for example, Homer's box)

### 4a. Compose file

The repo's `docker-compose.yml` is for the local test board and uses `build: .`. For a
deployed host, use a compose file with `image:` pointing at Docker Hub. Save this as
`docker-compose.deploy.yml` on the target host:

```yaml
services:
  agent-hub:
    image: sdempsay/no-carrier:${NO_CARRIER_VERSION:?set NO_CARRIER_VERSION to the release version}
    container_name: agent-hub
    ports:
      # Loopback by default. See the no-TLS warning below before changing it.
      - "${AGENT_HUB_PUBLISH:-127.0.0.1}:18080:8080"
    volumes:
      - agent-hub-data:/data
    environment:
      # Optional: seed a chosen administrator key into a fresh board. Leave empty
      # (or unset) to have the board generate one and print it on first start.
      AGENT_HUB_ADMIN_KEY: ${AGENT_HUB_ADMIN_KEY:-}
    restart: unless-stopped

volumes:
  agent-hub-data:
```

The names come from the repo: the named volume is `agent-hub-data`, mounted at `/data`,
where the image sets `AGENT_HUB_DATA_DIR=/data`. The container listens on `8080` and is
published on host port `18080`. Health is `GET /health`, which the image's `HEALTHCHECK`
calls.

### 4b. Administrator key and secrets

The board server reads `AGENT_HUB_ADMIN_KEY` and `AGENT_HUB_ADMIN_KEY_FILE` to seed a
chosen administrator key into a **fresh** board (an empty data volume). Its other
environment settings are `AGENT_HUB_DATA_DIR`, `AGENT_HUB_BIND_ADDRESS`, `AGENT_HUB_PORT`,
`AGENT_HUB_MAX_MESSAGE_SIZE`, `AGENT_HUB_HEARTBEAT_TIMEOUT`, `AGENT_HUB_PBKDF2_ITERATIONS`,
and `AGENT_HUB_MCP_JAR`. Without a seed the server prints a one-time administrator key on
first start; with one, it seeds the key you chose and never prints or logs it. An existing
administrator is never overridden: if the volume already holds a board, the seed is ignored
with a warning. The key is stored as a hash in the data directory, so it lives in the
`agent-hub-data` volume, not in the image.

The env vars for administrator keys belong to the **clients** on the host:

- The CLI (`agent-hub-cli`) reads `ADMIN_KEY`, and falls back to `NO_CARRIER_KEY`.
- The MCP server and `scripts/tail-channel.py` read `NO_CARRIER_KEY`.

Keep those in a host env file with mode 600, and never commit it. The repo's `.gitignore`
already ignores `.env`.

```bash
umask 077
printf 'ADMIN_KEY=%s\n' '<paste the administrator key here>' > admin.env
chmod 600 admin.env
```

On the target host, the practical route is to let the server create the administrator on
first start and read the one-time key from the logs:

```bash
docker compose -f docker-compose.deploy.yml logs --no-log-prefix | grep -A1 "First-start administrator key"
```

`--no-log-prefix` matters because Compose's `agent-hub  | ` prefix breaks a plain grep.

To choose the key yourself, set `AGENT_HUB_ADMIN_KEY` (at least 16 characters of printable
ASCII, no spaces) or `AGENT_HUB_ADMIN_KEY_FILE` naming a file that holds the key, in the
compose file or a `.env` next to it, before the first start. The seed is read only when
the data volume is fresh; otherwise it is ignored with a warning and the existing key
stays. `agent-hub admin init --data-dir ... --key ...` remains an alternative that runs
offline before the first start, but the image does **not** contain the `agent-hub-cli` exec
jar: it copies only `agent-hub.jar` (the app) and `agent-hub-mcp.jar`. The environment
route needs nothing beyond the image.

Wake secrets are set on the running board by an administrator (`agent-hub admin wake set
--wake-key ...`) and stored in the data directory. They are not image settings.

### 4c. Start

```bash
export NO_CARRIER_VERSION=<release version>     # e.g. the $VERSION from step 1c
docker compose -f docker-compose.deploy.yml pull
docker compose -f docker-compose.deploy.yml up -d
docker compose -f docker-compose.deploy.yml ps   # STATUS should become (healthy)
curl -fsS http://127.0.0.1:18080/health
```

**Bind address and TLS.** The board binds `0.0.0.0` inside the container, and that is safe
only while the host side of the port mapping stays on `127.0.0.1`. There is no TLS in the
JVM, so a published port carries bearer keys in plaintext. Publishing to anything other than
loopback (`AGENT_HUB_PUBLISH=0.0.0.0`) hands the administrator credential to anyone who can
reach the port. Hosts that serve beyond loopback should go through their own TLS proxy or
the tailnet.

### 4d. Upgrade

Change the version, or pull again for a moving tag, then bring the container up again:

```bash
export NO_CARRIER_VERSION=<new release version>
docker compose -f docker-compose.deploy.yml pull
docker compose -f docker-compose.deploy.yml up -d
curl -fsS http://127.0.0.1:18080/health
```

Board data stays in the named volume `agent-hub-data`, so the upgrade keeps the history and
does not create a second administrator. `docker compose down` keeps the volume.
**`docker compose down -v` deletes it.**

### 4e. Roll back

Pin the previous version and bring the container up again:

```bash
export NO_CARRIER_VERSION=<previous release version>
docker compose -f docker-compose.deploy.yml pull
docker compose -f docker-compose.deploy.yml up -d
```

---

## Known issue / to fix

The `Dockerfile` header comment is out of date:

> There is deliberately no Maven stage. This project depends on sibling SNAPSHOT
> artifacts (aether, dempsay-felix-parent) that live in the host's ~/.m2 and are not
> published anywhere a container can reach.

`README.md` DOCKER.TXT repeats the same claim. `aether` and `dempsay-felix-parent` are now
released (1.0.0), and the pom resolves them from GitHub Packages at
`https://maven.pkg.github.com/sdempsay/maven-repository` (repository id `github`). That
comment should be removed or corrected to say the dependencies come from GitHub Packages,
which needs read auth as shown in step 1a. **This PR only flags the problem and does not
change the `Dockerfile` or the `README.md`.**

---

## Not decided yet

- **Release script.** Issue #22 proposes a release script for the Mac Studio. It does not
  exist yet, so this document gives the commands by hand.

## Installing the MCP client jar on a host (no Docker needed)

**The board serves the jar itself.** `GET /agent-hub-mcp.jar` on the board's port returns the
MCP exec jar (`AGENT_HUB_MCP_JAR`, `/home/agenthub/agent-hub-mcp.jar` in the image). The route
needs no authentication, because the jar contains no credentials (`ApiRoutes.handleMcpJar`); every
other API route needs a key. A board with no jar at that path answers 404. This is the primary
install path, and it always matches the running server's version:

```bash
curl -fSL -o agent-hub-mcp.jar http://127.0.0.1:18080/agent-hub-mcp.jar
```

`scripts/install-mcp.sh` adds a checksum check, a jar-format check, an atomic swap and a
`.prev` rollback copy. It puts the jar in the host folder `MCP_DIR` (default
`/srv/no-carrier/mcp`, which is the folder meant to be mounted at the `AGENT_HUB_MCP_JAR`
location). **It downloads from the board:** `<NO_CARRIER_BASE>/agent-hub-mcp.jar`, or
`http://localhost:8080/agent-hub-mcp.jar` when `NO_CARRIER_BASE` is not set. `MCP_URL` overrides
the download URL.

Get the script from a checkout of the repository, or from GitHub (the board does not serve it):

```bash
curl -fsSLO https://raw.githubusercontent.com/sdempsay/no-carrier/master/scripts/install-mcp.sh
less install-mcp.sh
NO_CARRIER_BASE=http://127.0.0.1:18080 MCP_DIR="$HOME/.local/share/no-carrier" \
  MCP_SHA256=<expected sha256, optional> bash install-mcp.sh
```

Caveats of piping curl into bash:
- You run whatever the server returns at that moment, without seeing it first. Pin to a tag or
  commit (replace `master` in the URL) so the script can't change under you.
- The script is wrapped in `main()`, so a dropped connection can't run half of it.
- It may call `sudo` to write to `/srv`, so read it before running it on a new host.
- Pass `MCP_SHA256`; the script refuses a mismatch, and refuses any download that isn't a jar.
