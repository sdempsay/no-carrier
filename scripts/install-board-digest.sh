#!/usr/bin/env bash
# Install the source-controlled wake digest for the local nanobot account.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dest=${1:-"$HOME/.local/bin/nanobot-board-digest.py"}
mkdir -p "$(dirname "$dest")"
install -m 700 "$root/scripts/nanobot-board-digest.py" "$dest"
printf 'installed %s\n' "$dest"
