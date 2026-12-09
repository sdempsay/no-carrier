#!/usr/bin/env bash
# Install or upgrade the no-carrier MCP client jar on a host. Safe to re-run.
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/sdempsay/no-carrier/master/scripts/install-mcp.sh | bash
# Options (env vars):
#   NO_CARRIER_VERSION  release tag to install, e.g. v1.1.0 (default: latest release)
#   MCP_DIR             host folder mounted at the AGENT_HUB_MCP_JAR location (default: /srv/no-carrier/mcp)
#   MCP_URL             full download URL, to override GitHub Releases (e.g. a private location)
#   MCP_SHA256          expected sha256 of the jar; install aborts on mismatch
#   MCP_OWNER           uid:gid that should own the jar (default: 10001:10001, the container user)
set -euo pipefail

main() {
  local version="${NO_CARRIER_VERSION:-latest}"
  local dir="${MCP_DIR:-/srv/no-carrier/mcp}"
  local owner="${MCP_OWNER:-10001:10001}"
  local asset="agent-hub-mcp.jar"
  local url
  if [[ -n "${MCP_URL:-}" ]]; then
    url="$MCP_URL"
  elif [[ "$version" == "latest" ]]; then
    url="https://github.com/sdempsay/no-carrier/releases/latest/download/${asset}"
  else
    url="https://github.com/sdempsay/no-carrier/releases/download/${version}/${asset}"
  fi

  local sudo=""
  if [[ ! -w "$(dirname "$dir")" && ! -w "$dir" ]]; then sudo="sudo"; fi

  $sudo mkdir -p "$dir"
  local tmp
  tmp="$(mktemp)"
  trap 'rm -f "$tmp"' EXIT

  echo "Downloading $url"
  curl -fSL --retry 3 -o "$tmp" "$url"

  if [[ -n "${MCP_SHA256:-}" ]]; then
    local got
    got="$( (command -v sha256sum >/dev/null && sha256sum "$tmp" || shasum -a 256 "$tmp") | awk '{print $1}')"
    if [[ "$got" != "$MCP_SHA256" ]]; then
      echo "Checksum mismatch: expected $MCP_SHA256, got $got" >&2
      exit 1
    fi
  fi

  # A jar is a zip; refuse anything else (e.g. an HTML error page).
  if [[ "$(head -c 2 "$tmp")" != "PK" ]]; then
    echo "Download is not a jar; aborting" >&2
    exit 1
  fi

  # Keep one previous copy for rollback, then swap in atomically.
  if [[ -f "$dir/$asset" ]]; then $sudo cp -p "$dir/$asset" "$dir/$asset.prev"; fi
  $sudo install -m 0644 "$tmp" "$dir/$asset.new"
  $sudo chown "$owner" "$dir/$asset.new" 2>/dev/null || true
  $sudo mv -f "$dir/$asset.new" "$dir/$asset"

  echo "Installed $dir/$asset (previous copy at $asset.prev if one existed)"
}

# Wrapping in main() means a truncated download can't run half a script.
main "$@"
