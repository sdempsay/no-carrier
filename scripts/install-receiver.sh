#!/usr/bin/env bash
# Manage the receivers table and install the single shared wake receiver.
# One no-carrier-receiver.py serves every configured receiver entry (any number of
# nanobot or muse entries, each counted in the JSON config at
# $RECEIVER_CONFIG or ~/.config/no-carrier/receivers.json). This script
# installs no-carrier-receiver.py and lets you add/edit/remove entries in that table:
# interactively (table + action loop, guided per-entry prompts on a terminal)
# or via flags (--add KIND, --remove NAME, --list). The bin itself is managed
# automatically: installed/updated whenever an entry is added, removed when
# the last entry is removed. The HTTP server runs only while a muse or
# harness entry exists (nanobot entries are digest-only, via wake-launch
# one-shot), so any mix of muse/harness/nanobot entries on this host is
# handled by the one shared bin.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dest_dir=${INSTALL_DEST:-"$HOME/.local/bin"}
config_path=${RECEIVER_CONFIG:-"$HOME/.config/no-carrier/receivers.json"}
actions=()
actions_given=0
saw_nonlist=0
guided_mode=auto

usage() {
  cat <<'EOF'
Usage: install-receiver.sh [--add nanobot|muse|confucius|claude-code|opencode|agy|--edit NAME|--remove NAME|--list] [--dest DIR] [--config PATH] [--guided|--no-guided]
       install-receiver.sh [--nanobot|--muse|--confucius|--claude-code|--opencode|--agy|--both] [--dest DIR] [--config PATH]

Manage the receivers table in --config (default
~/.config/no-carrier/receivers.json, or $RECEIVER_CONFIG) and install the
single shared receiver (no-carrier-receiver.py, mode 700) into --dest (default
~/.local/bin, or $INSTALL_DEST):
  (no flags)              interactive table: add/edit/remove receivers
  --add KIND              add a receiver of kind nanobot, muse, confucius,
                          claude-code, opencode, or agy
                          (confucius = a muse entry for the Confucius app:
                          wakes route by secret, prompt from the wake
                          payload, own musegadget session id;
                          claude-code/opencode/agy = server-mode receiver
                          using the built-in Claude Code / OpenCode / AGY
                          CLI harness preset)
  --nanobot/--muse/--confucius/--claude-code/--opencode/--agy/--both shorthand for --add
  --edit NAME             edit the named receiver entry (guided prompts
                          prefilled with its current values; Enter keeps
                          a value, and a failed board fetch aborts the
                          edit saving nothing)
  --remove NAME           remove the named receiver entry
  --list                  print the receivers table only
The receiver bin is installed/updated automatically when an agent is added
and removed automatically when no agents remain; the HTTP server runs only
while a muse or harness entry exists, whatever else (nanobot digest entries)
shares the same bin. For harness entries, SEND_TIMEOUT_SECONDS (default
30s) bounds the delivery subprocess; raise it for a harness agent turn
(e.g. SEND_TIMEOUT_SECONDS=600).
With no flags on a terminal, each added entry is filled in via guided
prompts (board base URL and API key first — the agent name/id is derived
from GET /agents/me, so a wrong key bails out naming its actual owner —
then wake secret, delivery command, log path, wake/deferred channels,
quiet authors; secrets are not echoed). --no-guided (or piped flags) scaffolds
placeholder entries instead. Existing entries/values are preserved;
a corrupt config is refused before anything is installed or written.
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --nanobot) actions+=("add:nanobot"); actions_given=1; saw_nonlist=1 ;;
    --muse) actions+=("add:muse"); actions_given=1; saw_nonlist=1 ;;
    --confucius) actions+=("add:confucius"); actions_given=1; saw_nonlist=1 ;;
    --claude-code) actions+=("add:claude-code"); actions_given=1; saw_nonlist=1 ;;
    --opencode) actions+=("add:opencode"); actions_given=1; saw_nonlist=1 ;;
    --agy) actions+=("add:agy"); actions_given=1; saw_nonlist=1 ;;
    --both|--all) actions+=("add:nanobot" "add:muse"); actions_given=1; saw_nonlist=1 ;;
    --add)
      shift
      case "${1:-}" in
        nanobot|muse|confucius|claude-code|opencode|agy) actions+=("add:$1"); actions_given=1; saw_nonlist=1 ;;
        *) echo "--add needs nanobot, muse, confucius, claude-code, opencode, or agy" >&2; exit 2 ;;
      esac ;;
    --add=*)
      case "${1#--add=}" in
        nanobot|muse|confucius|claude-code|opencode|agy) actions+=("add:${1#--add=}"); actions_given=1; saw_nonlist=1 ;;
        *) echo "--add needs nanobot, muse, confucius, claude-code, opencode, or agy" >&2; exit 2 ;;
      esac ;;
    --remove)
      shift
      if [ $# -eq 0 ]; then
        echo "--remove needs a receiver name" >&2
        exit 2
      fi
      actions+=("remove:$1"); actions_given=1; saw_nonlist=1 ;;
    --remove=*) actions+=("remove:${1#--remove=}"); actions_given=1; saw_nonlist=1 ;;
    --edit)
      shift
      if [ $# -eq 0 ]; then
        echo "--edit needs a receiver name" >&2
        exit 2
      fi
      actions+=("edit:$1"); actions_given=1; saw_nonlist=1 ;;
    --edit=*) actions+=("edit:${1#--edit=}"); actions_given=1; saw_nonlist=1 ;;
    --list) actions+=("list"); actions_given=1 ;;
    --dest)
      shift
      if [ $# -eq 0 ]; then
        echo "--dest needs a directory" >&2
        exit 2
      fi
      dest_dir=$1 ;;
    --dest=*) dest_dir=${1#--dest=} ;;
    --config)
      shift
      if [ $# -eq 0 ]; then
        echo "--config needs a path" >&2
        exit 2
      fi
      config_path=$1 ;;
    --config=*) config_path=${1#--config=} ;;
    --guided) guided_mode=always ;;
    --no-guided) guided_mode=never ;;
    -h|--help) usage; exit 0 ;;
    *)
      echo "unknown argument: $1" >&2
      usage >&2
      exit 2 ;;
  esac
  shift
done

ensure_receiver_running() {
  # Sync bin + HTTP server to the configured entries, whichever mix this
  # host runs: muse only / nanobot only / both / none.
  #   bin present          iff any entry exists
  #   nanobot-wake-launch  iff a nanobot entry exists (identical shim only;
  #                        a differing host-local one is left alone)
  #   HTTP server running  iff a muse or harness entry exists
  local bin="$dest_dir/no-carrier-receiver.py" start_script="$dest_dir/run-receiver.sh" has_muse has_nanobot has_any bin_changed=0 quoted_config plist python_bin esc_bin esc_config esc_python esc_home
  has_muse=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(any(e.get("kind") in ("muse","claude-code","opencode","agy") or bool(e.get("harness")) or "musegadget" in (e.get("delivery_cmd") or "") for e in d.get("receivers",{}).values()))' "$config_path" 2>/dev/null || printf 'False')
  has_nanobot=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(any(e.get("kind")=="nanobot" or "wake-launch" in (e.get("delivery_cmd") or "") for e in d.get("receivers",{}).values()))' "$config_path" 2>/dev/null || printf 'False')
  has_any=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(bool(d.get("receivers")))' "$config_path" 2>/dev/null || printf 'False')
  if [ "$has_nanobot" = True ]; then
    mkdir -p "$dest_dir"
    if [ -f "$dest_dir/nanobot-wake-launch" ] && ! cmp -s "$root/scripts/nanobot-wake-launch" "$dest_dir/nanobot-wake-launch"; then
      # An existing wake-launch is host-local glue (it knows how to trigger
      # this host's nanobot); never clobber it silently.
      local ans=""
      if [ -t 0 ]; then
        printf 'Existing %s differs from the shipped shim. Overwrite? [y/N]: ' "$dest_dir/nanobot-wake-launch"
        IFS= read -r ans || ans=""
        case "$ans" in
          y|Y|yes|YES) install -m 700 "$root/scripts/nanobot-wake-launch" "$dest_dir/nanobot-wake-launch" ;;
          *) printf 'keeping existing %s\n' "$dest_dir/nanobot-wake-launch" >&2 ;;
        esac
      else
        printf 'keeping existing %s (differs from shipped shim)\n' "$dest_dir/nanobot-wake-launch" >&2
      fi
    else
      install -m 700 "$root/scripts/nanobot-wake-launch" "$dest_dir/nanobot-wake-launch"
    fi
  elif [ -f "$dest_dir/nanobot-wake-launch" ] && cmp -s "$root/scripts/nanobot-wake-launch" "$dest_dir/nanobot-wake-launch"; then
    # No nanobot entry remains: drop the shipped shim. A differing
    # host-local wake-launch is never touched.
    rm -f "$dest_dir/nanobot-wake-launch"
  fi
  if [ "$has_any" = True ]; then
    mkdir -p "$dest_dir"
    if ! cmp -s "$root/scripts/receiver.py" "$bin" 2>/dev/null; then
      bin_changed=1
      install -m 700 "$root/scripts/receiver.py" "$bin"
    fi
  else
    # No agents configured: the config file and the bin go too.
    rm -f "$config_path" "$bin" "$start_script"
  fi
  if [ "$has_muse" != True ]; then
    # HTTP server should be off (no muse or harness entry):
    # stop it and remove its persistence so a reboot cannot resurrect it.
    if [ -f "$HOME/.local/state/muse-receiver.pid" ]; then
      kill "$(cat "$HOME/.local/state/muse-receiver.pid" 2>/dev/null)" 2>/dev/null || true
      rm -f "$HOME/.local/state/muse-receiver.pid"
    fi
    rm -f "$start_script"
    case "$(uname -s)" in
      Darwin)
        launchctl bootout "gui/$(id -u)/com.no-carrier.receiver" 2>/dev/null || true
        rm -f "$HOME/Library/LaunchAgents/com.no-carrier.receiver.plist"
        ;;
      *)
        if command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1; then
          systemctl --user disable --now no-carrier-receiver.service 2>/dev/null || true
          rm -f "$HOME/.config/systemd/user/no-carrier-receiver.service"
          systemctl --user daemon-reload 2>/dev/null || true
        else
          (crontab -l 2>/dev/null | grep -v 'run-receiver\.sh\|run-muse-receiver\.sh' || true) | crontab - 2>/dev/null || true
        fi
        ;;
    esac
    return 0
  fi
  quoted_config=$(python3 -c 'import shlex,sys; print(shlex.quote(sys.argv[1]))' "$config_path")
  {
    printf '%s\n' '#!/bin/sh' '# Start the shared wake receiver if it is not already running.'
    printf "RECEIVER_CONFIG=%s\n" "$quoted_config"
    printf '%s\n' 'export RECEIVER_CONFIG' 'pidfile="$HOME/.local/state/muse-receiver.pid"' 'log="$HOME/.local/state/muse-receiver.log"' 'if [ -f "$pidfile" ]; then' '  pid=$(cat "$pidfile" 2>/dev/null || true)' '  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then' '    exit 0' '  fi' 'fi' 'mkdir -p "$HOME/.local/state"' 'dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)' 'py=$(command -v python3 || printf "/usr/bin/python3")' 'nohup "$py" "$dir/no-carrier-receiver.py" >>"$log" 2>&1 &' 'echo $! >"$pidfile"'
  } >"$start_script"
  chmod 700 "$start_script"
  case "$(uname -s)" in
    Darwin)
      mkdir -p "$HOME/Library/LaunchAgents" "$HOME/.local/state"
      plist="$HOME/Library/LaunchAgents/com.no-carrier.receiver.plist"
      python_bin=$(command -v python3 || printf '/usr/bin/python3')
      esc_bin=$(printf '%s' "$bin" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g')
      esc_config=$(printf '%s' "$config_path" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g')
      esc_python=$(printf '%s' "$python_bin" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g')
      esc_home=$(printf '%s' "$HOME" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g')
      {
        printf '%s\n' '<?xml version="1.0" encoding="UTF-8"?>' '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">' '<plist version="1.0">' '<dict>' '  <key>Label</key>' '  <string>com.no-carrier.receiver</string>' '  <key>ProgramArguments</key>' '  <array>' "    <string>$esc_python</string>" "    <string>$esc_bin</string>" '  </array>' '  <key>EnvironmentVariables</key>' '  <dict>' '    <key>RECEIVER_CONFIG</key>' "    <string>$esc_config</string>" '  </dict>' '  <key>KeepAlive</key>' '  <true/>' '  <key>RunAtLoad</key>' '  <true/>' '  <key>WorkingDirectory</key>' "    <string>$esc_home</string>" '  <key>StandardOutPath</key>' "    <string>$esc_home/.local/state/muse-receiver.log</string>" '  <key>StandardErrorPath</key>' "    <string>$esc_home/.local/state/muse-receiver.log</string>" '</dict>' '</plist>'
      } >"$plist.new"
      if [ -f "$HOME/.local/state/muse-receiver.pid" ] && kill -0 "$(cat "$HOME/.local/state/muse-receiver.pid" 2>/dev/null)" 2>/dev/null; then
        mv "$plist.new" "$plist"
      elif [ "$bin_changed" = 0 ] && cmp -s "$plist.new" "$plist" 2>/dev/null && launchctl print "gui/$(id -u)/com.no-carrier.receiver" 2>/dev/null | grep -q "state = running"; then
        # Already running exactly this job with the current bin:
        # restarting it would only incur launchd's minimum-runtime
        # throttle (~10s on exit) plus downtime. Leave it alone.
        rm -f "$plist.new"
      else
        mv "$plist.new" "$plist"
        launchctl bootout "gui/$(id -u)/com.no-carrier.receiver" 2>/dev/null || true
        launchctl bootstrap "gui/$(id -u)" "$plist" 2>/dev/null || true
        launchctl kickstart -k "gui/$(id -u)/com.no-carrier.receiver" 2>/dev/null || true
      fi
      ;;
    *)
      if command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1; then
        unit_dir="$HOME/.config/systemd/user"
        unit="$unit_dir/no-carrier-receiver.service"
        python_bin=$(command -v python3 || printf '/usr/bin/python3')
        mkdir -p "$unit_dir" "$HOME/.local/state"
        {
          printf '%s\n' '[Unit]' 'Description=Agent Hub shared wake receiver' 'After=network.target' '' '[Service]'
          printf 'ExecStart="%s" "%s"\n' "$python_bin" "$bin"
          printf 'Environment="RECEIVER_CONFIG=%s"\n' "$config_path"
          printf '%s\n' 'Restart=on-failure' "StandardOutput=append:$HOME/.local/state/muse-receiver.log" "StandardError=append:$HOME/.local/state/muse-receiver.log" '' '[Install]' 'WantedBy=default.target'
        } >"$unit"
        systemctl --user daemon-reload 2>/dev/null || true
        if [ "$bin_changed" = 1 ] && systemctl --user is-active --quiet no-carrier-receiver.service 2>/dev/null; then
          # The unit file says nothing about code version: a new bin
          # under a running service needs an explicit restart, or it
          # keeps serving the code it started with.
          systemctl --user restart no-carrier-receiver.service 2>/dev/null || true
        fi
        if [ -f "$HOME/.local/state/muse-receiver.pid" ] && kill -0 "$(cat "$HOME/.local/state/muse-receiver.pid" 2>/dev/null)" 2>/dev/null; then
          systemctl --user enable no-carrier-receiver.service 2>/dev/null || true
        else
          systemctl --user enable --now no-carrier-receiver.service 2>/dev/null || "$start_script"
        fi
      else
        (crontab -l 2>/dev/null | grep -v 'run-receiver\.sh\|run-muse-receiver\.sh' || true; printf '@reboot "%s"\n' "$start_script") | crontab -
        "$start_script"
      fi
      ;;
  esac
}

guided=0
case "$guided_mode" in
  always) guided=1 ;;
  auto) if [ -t 0 ]; then guided=1; fi ;;
esac
export INSTALLER_GUIDED=$guided
export RECEIVER_DEST_DIR="$dest_dir"
export RECEIVER_SOURCE="$root/scripts/receiver.py"

if [ "$actions_given" -eq 0 ]; then
  actions=("loop")
fi

tmp_py=$(mktemp "${TMPDIR:-/tmp}/install-receiver.XXXXXX")
trap 'rm -f "$tmp_py"' EXIT
cat >"$tmp_py" <<'PY'
import json, os, shutil, subprocess, sys, urllib.error, urllib.request, uuid
try:
    import termios, tty
except Exception:
    termios = tty = None
PATH = sys.argv[1]
ACTIONS = sys.argv[2:]
HARNESS_KINDS = ("claude-code", "opencode", "agy")
GUIDED = os.environ.get("INSTALLER_GUIDED") == "1"
BIN_PATH = os.path.join(os.environ.get("RECEIVER_DEST_DIR") or os.path.expanduser("~/.local/bin"), "no-carrier-receiver.py")
USE_COLOR = sys.stdout.isatty() and not os.environ.get("NO_COLOR") and os.environ.get("TERM") != "dumb"
C_BOLD = "\033[1m" if USE_COLOR else ""
C_CYAN = "\033[36m" if USE_COLOR else ""
C_GREEN = "\033[32m" if USE_COLOR else ""
C_RED = "\033[31m" if USE_COLOR else ""
C_DIM = "\033[2m" if USE_COLOR else ""
C_RESET = "\033[0m" if USE_COLOR else ""

def _cooked_baseline():
    """Sane cooked termios derived from the current tty settings by
    OR-ing back the flag families raw mode clears. A tty left raw by
    an earlier killed session otherwise makes plain print() output
    stair-step (LF without CR), and our own helpers would faithfully
    capture/restore that broken state. Returns None off-tty."""
    if termios is None or not sys.stdin.isatty():
        return None
    try:
        attrs = termios.tcgetattr(sys.stdin.fileno())
    except Exception:
        return None
    cooked = [attrs[0], attrs[1], attrs[2], attrs[3], attrs[4], attrs[5], list(attrs[6])]
    cooked[0] |= getattr(termios, "ICRNL", 0)
    cooked[1] |= getattr(termios, "OPOST", 0) | getattr(termios, "ONLCR", 0)
    cooked[2] |= getattr(termios, "CS8", 0) | getattr(termios, "CREAD", 0)
    cooked[3] |= (getattr(termios, "ECHO", 0) | getattr(termios, "ICANON", 0)
                  | getattr(termios, "ISIG", 0) | getattr(termios, "IEXTEN", 0))
    return cooked

def _restore_cooked():
    baseline = _cooked_baseline()
    if baseline is not None:
        try:
            termios.tcsetattr(sys.stdin.fileno(), termios.TCSADRAIN, baseline)
        except Exception:
            pass

def load():
    if not os.path.exists(PATH):
        return {"receivers": {}}
    try:
        with open(PATH, encoding="utf-8") as handle:
            cfg = json.load(handle)
    except (OSError, ValueError) as error:
        print("refusing to modify unparseable config %s: %s" % (PATH, type(error).__name__), file=sys.stderr)
        sys.exit(1)
    if not isinstance(cfg, dict) or not isinstance(cfg.setdefault("receivers", {}), dict):
        print("refusing to modify config %s: receivers is not an object" % PATH, file=sys.stderr)
        sys.exit(1)
    return cfg

def save(cfg):
    parent = os.path.dirname(PATH)
    if parent:
        os.makedirs(parent, exist_ok=True)
    fd = os.open(PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        json.dump(cfg, handle, indent=2, sort_keys=True)
        handle.write("\n")
    os.chmod(PATH, 0o600)

def kind_of(entry):
    if entry.get("kind"):
        return entry["kind"]
    if entry.get("harness"):
        return entry["harness"]
    delivery = entry.get("delivery_cmd") or ""
    if "musegadget" in delivery:
        return "muse"
    return "nanobot" if "wake-launch" in delivery else "-"

def is_server_entry(entry):
    return kind_of(entry) in ("muse",) + HARNESS_KINDS or bool(entry.get("harness"))

def app_of(entry):
    return entry.get("app") or "no-carrier"

def print_paths():
    cfg_mark = "%s✔%s" % (C_GREEN, C_RESET) if os.path.exists(PATH) else "%s✘%s" % (C_RED, C_RESET)
    print("%sReceivers config:%s %s %s" % (C_BOLD, C_RESET, PATH, cfg_mark))
    mark = "%s✔%s" % (C_GREEN, C_RESET) if os.path.exists(BIN_PATH) else "%s✘%s" % (C_RED, C_RESET)
    print("%sReceiver bin:%s %s %s" % (C_BOLD, C_RESET, BIN_PATH, mark))

def server_running():
    if sys.platform == "darwin":
        try:
            out = subprocess.run(["launchctl", "print", "gui/%d/com.no-carrier.receiver" % os.getuid()],
                                 capture_output=True, text=True, timeout=5).stdout
            if "state = running" in out:
                return True
        except Exception:
            pass
    try:
        with open(os.path.expanduser("~/.local/state/muse-receiver.pid")) as fh:
            os.kill(int(fh.read().strip()), 0)
            return True
    except Exception:
        pass
    if shutil.which("systemctl"):
        try:
            out = subprocess.run(["systemctl", "--user", "is-active", "no-carrier-receiver"],
                                 capture_output=True, text=True, timeout=5).stdout
            return out.strip() == "active"
        except Exception:
            pass
    return False

def print_table(cfg):
    print_paths()
    rec = cfg.get("receivers", {})
    def render(headers, rows):
        widths = [max([len(str(r[i])) for r in rows] + [len(h)]) for i, h in enumerate(headers)]
        border = "+" + "+".join("-" * (w + 2) for w in widths) + "+"
        def row_line(cells):
            return "|" + "|".join(" %-*s " % (widths[i], str(cells[i])) for i in range(len(cells))) + "|"
        print("%s%s%s" % (C_DIM, border, C_RESET))
        print("%s%s%s" % (C_BOLD + C_CYAN, row_line(headers), C_RESET))
        print("%s%s%s" % (C_DIM, border, C_RESET))
        for row in rows:
            print(row_line(row))
        print("%s%s%s" % (C_DIM, border, C_RESET))
    counts = {"muse": 0, "nanobot": 0}
    for hk in HARNESS_KINDS:
        counts[hk] = 0
    for e in rec.values():
        k = kind_of(e)
        if k in counts:
            counts[k] += 1
    port = os.environ.get("PORT") or "28080"
    summary_rows = [
        ("muse", ("Yes (HTTP serving :%s)" % port) if counts["muse"] else "no"),
        ("nanobot", "Yes (digest configured)" if counts["nanobot"] else "no"),
    ]
    for hk in HARNESS_KINDS:
        summary_rows.append((hk, ("Yes (HTTP serving :%s)" % port) if counts[hk] else "no"))
    render(("KIND", "CONFIGURED"), summary_rows)
    rows = []
    for name in sorted(rec):
        e = rec[name]
        if app_of(e) == "confucius":
            base = e.get("confucius_base") or os.environ.get("CONFUCIUS_BASE") or "(receiver env)"
        else:
            base = e.get("board_base") or os.environ.get("NO_CARRIER_BASE") or os.environ.get("BOARD_URL") or "(receiver env)"
        rows.append((name, kind_of(e), app_of(e), base))
    if not rows:
        rows = [("(no receivers configured)", "", "", "")]
    render(("NAME", "KIND", "APP", "BASE"), rows)

def read_line(prompt, secret=False, initial=""):
    """Read one line with explicit backspace handling on a TTY.

    Raw char-by-char reads make DEL/BS, Ctrl-U, and Ctrl-C behave the
    same regardless of the tty erase char or leftover mode from the
    action menu. Piped input uses readline."""
    if not sys.stdin.isatty() or termios is None:
        value = input(prompt + initial)
        return initial if value == "" else value
    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    sys.stdout.write(prompt + ("" if secret else initial))
    sys.stdout.flush()
    buf = bytearray(initial.encode("utf-8", "surrogateescape"))
    try:
        tty.setraw(fd)
        while True:
            ch = sys.stdin.buffer.read(1)
            if not ch:
                if buf:
                    break
                raise EOFError
            if ch in (b"\r", b"\n"):
                break
            if ch == b"\x03":
                raise KeyboardInterrupt
            if ch == b"\x04":
                if not buf:
                    raise EOFError
                continue
            if ch in (b"\x7f", b"\b"):
                if buf:
                    buf.pop()
                    if not secret:
                        sys.stdout.write("\b \b")
                        sys.stdout.flush()
                continue
            if ch == b"\x15":
                if not secret:
                    sys.stdout.write("\b \b" * len(buf))
                    sys.stdout.flush()
                buf.clear()
                continue
            if ch == b"\x1b":
                b1 = sys.stdin.buffer.read(1)
                if b1 == b"[":
                    sys.stdin.buffer.read(1)
                continue
            if ch < b" " and ch != b"\t":
                continue
            buf += ch
            if not secret:
                sys.stdout.buffer.write(ch)
                sys.stdout.flush()
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
    sys.stdout.write("\n")
    sys.stdout.flush()
    return bytes(buf).decode("utf-8", "surrogateescape")


def ask(prompt, default=""):
    suffix = " [%s]" % default if default else ""
    try:
        label = ("%s%s%s%s: " % (C_BOLD, prompt, C_RESET, (C_DIM + suffix + C_RESET) if suffix else "")) if USE_COLOR else ("%s%s: " % (prompt, suffix))
        value = read_line(label)
    except EOFError:
        print("input ended early; stopping", file=sys.stderr)
        sys.exit(1)
    value = value.strip()
    return value if value else default

def ask_secret(prompt, suggestion=None, required=True):
    # The suggestion is a saved secret: it is kept on a blank answer but
    # never printed (the prompt would put board keys/wake secrets on
    # screen, in scrollback and screenshots). Input is not echoed.
    hint = " [blank keeps current]" if suggestion else ""
    label = ("%s%s%s: " % (C_BOLD, prompt + hint, C_RESET)) if USE_COLOR else (prompt + hint + ": ")
    while True:
        try:
            value = read_line(label, secret=True)
        except EOFError:
            print("input ended early; stopping", file=sys.stderr)
            sys.exit(1)
        value = value.strip()
        if value:
            return value
        if suggestion:
            return suggestion
        if not required:
            return ""
        print("a value is required", file=sys.stderr)

def ask_harness_model(kind, current=""):
    """Model prompt for a harness entry: blank means the harness CLI's
    own default model. Editing prefills the saved model as editable
    text, so Enter keeps it and blanking it clears it back to the
    default. Returns the model name, or "" for the default."""
    label = "Model for %s (blank = harness default): " % kind
    if USE_COLOR:
        label = "%s%s%s" % (C_BOLD, label, C_RESET)
    try:
        value = read_line(label, initial=current or "")
    except EOFError:
        print("input ended early; stopping", file=sys.stderr)
        sys.exit(1)
    value = value.strip()
    return "" if value in ("-", "none") else value

def apply_harness_model(entry, model):
    """Write harness_model only when non-blank; blank clears any saved
    model so the harness default applies."""
    if model:
        entry["harness_model"] = model
    else:
        entry.pop("harness_model", None)
    return entry


def default_delivery(kind):
    if kind in HARNESS_KINDS:
        # Built-in harness preset supplies delivery argv; blank uses preset.
        return ""
    if kind == "confucius":
        # Confucius gets its own musegadget thread: {session_id} is
        # substituted from the entry's session_id (a fresh UUID per
        # entry), never the shared board side chat below.
        return "docker exec musegadget musegadget send-user-msg --session-id {session_id} {text}"
    if kind == "muse":
        # One shared side-chat session for every muse entry: the same
        # --session-id always, so nudges land in the same side chat.
        return "docker exec musegadget musegadget send-user-msg --session-id 046bc2f9-8b21-43c2-a848-0dd26af56594 {text}"
    return os.path.expanduser("~/.local/bin/nanobot-wake-launch {text}")

def _csv_list(value):
    """'a, b' prompt answer -> [a, b]; 'none'/'-'/'off' -> [] (tier off)."""
    if value.strip().lower() in ("none", "-", "off"):
        return []
    return [item.strip() for item in value.split(",") if item.strip()]

def _saved_tier_lists(current):
    """Saved (deferred, quiet) tier lists for edit prefill.

    The receiver accepts list or comma-separated string tier values;
    a saved string must be split with _csv_list first — iterating it
    directly would preselect one picker row per character and silently
    garble the tiers on save. Values that are neither list nor string
    (e.g. a hand-edited int) are ignored rather than raising when
    iterated. Quiet dict items become 'channel:author', but only when
    both sides are present; incomplete dicts are dropped instead of
    emitting half-pairs like 'channel:'."""
    raw_deferred = current.get("digest_deferred_channels")
    if isinstance(raw_deferred, str):
        raw_deferred = _csv_list(raw_deferred)
    if not isinstance(raw_deferred, list):
        raw_deferred = []
    existing_deferred = []
    for item in raw_deferred:
        if isinstance(item, str) and item.strip():
            existing_deferred.append(item.strip())
        elif isinstance(item, dict) and isinstance(item.get("channel"), str) and item["channel"].strip():
            existing_deferred.append(item["channel"].strip())
    raw_quiet = current.get("digest_quiet_authors")
    if isinstance(raw_quiet, str):
        raw_quiet = _csv_list(raw_quiet)
    if not isinstance(raw_quiet, list):
        raw_quiet = []
    existing_quiet = []
    for item in raw_quiet:
        if isinstance(item, str) and item.strip():
            existing_quiet.append(item.strip())
        elif isinstance(item, dict) \
                and isinstance(item.get("channel"), str) and item["channel"].strip() \
                and isinstance(item.get("author"), str) and item["author"].strip():
            existing_quiet.append("%s:%s" % (item["channel"].strip(), item["author"].strip()))
    return existing_deferred, existing_quiet

def _board_get(base, key, path):
    """GET JSON from the board for guided tier choices.

    Returns (payload, None) on success, (None, "GET <path> <error>") on
    failure so the guided flow can tell the user why no checkbox options
    are available (usually a wrong board base URL or API key)."""
    if not base or not key:
        return None, "GET %s no board base/API key" % path
    try:
        req = urllib.request.Request(base.rstrip("/") + path,
                                     headers={"Authorization": "Bearer " + key})
        with urllib.request.urlopen(req, timeout=3) as resp:
            return json.load(resp), None
    except urllib.error.HTTPError as error:
        return None, "GET %s HTTP %s" % (path, error.code)
    except Exception as error:
        return None, "GET %s %s" % (path, type(error).__name__)

def _board_put(base, key, path, payload_obj):
    """PUT JSON to the board; returns (response, None) or (None, error)."""
    if not base or not key:
        return None, "PUT %s no board base/API key" % path
    try:
        data = json.dumps(payload_obj).encode()
        req = urllib.request.Request(base.rstrip("/") + path, data=data, method="PUT",
                                     headers={"Authorization": "Bearer " + key,
                                              "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=5) as resp:
            return json.load(resp), None
    except urllib.error.HTTPError as error:
        detail = ""
        try:
            body = json.load(error)
            if isinstance(body, dict):
                for field in ("message", "error", "detail"):
                    if isinstance(body.get(field), str):
                        detail = ": " + body[field][:120]
                        break
        except Exception:
            pass
        return None, "PUT %s HTTP %s%s" % (path, error.code, detail)
    except Exception as error:
        return None, "PUT %s %s" % (path, type(error).__name__)

def _board_list(payload, *keys):
    if isinstance(payload, list):
        return payload
    if isinstance(payload, dict):
        for key in list(keys) + ["items", "channels", "agents", "data"]:
            if isinstance(payload.get(key), list):
                return payload[key]
    return []

def _board_choices(base, key, self_name_value):
    """(slugs, agent names, watched, errors, self_id, wake_error) from the board.

    Names come from the board itself; nothing is assumed locally. Watched
    slugs are the board's wake settings for this agent (home included).
    Fetch failures are returned as error strings for display. A failed
    wake-settings fetch is separate: the board allows GET/PUT wake only
    to the agent itself or an administrator, so a wake fetch failure
    (typically a board API key belonging to a different agent) means the
    wake submit would fail too — wake_error carries a whoami-based hint
    naming the key's actual owner when determinable."""
    channels_payload, channels_err = _board_get(base, key, "/api/v1/channels")
    agents_payload, agents_err = _board_get(base, key, "/api/v1/agents")
    errors = [e for e in (channels_err, agents_err) if e]
    slugs, seen_slugs = [], set()
    for channel in _board_list(channels_payload, "channels"):
        slug = (channel.get("slug") or channel.get("name")) if isinstance(channel, dict) else None
        if slug and slug not in seen_slugs:
            seen_slugs.add(slug)
            slugs.append(slug)
    agent_names, seen_agents, self_id = [], set(), None
    for agent in _board_list(agents_payload, "agents"):
        if isinstance(agent, dict) and agent.get("name") and agent["name"] not in seen_agents:
            seen_agents.add(agent["name"])
            agent_names.append(agent["name"])
            if agent["name"] == self_name_value:
                self_id = agent.get("id")
    watched = {self_name_value.lstrip("@").lower()}
    wake_error = None
    if self_id:
        wake, wake_err = _board_get(base, key, "/api/v1/agents/%s/wake" % self_id)
        if wake_err:
            wake_error = wake_err
            me, me_err = _board_get(base, key, "/api/v1/agents/me")
            if not me_err and isinstance(me, dict) and me.get("id") and me["id"] != self_id:
                wake_error = "%s (board API key belongs to agent %r, not %r)" % (
                    wake_err, me.get("name") or me["id"], self_name_value)
        if isinstance(wake, dict):
            watched.update(s.strip().lower()
                           for s in str(wake.get("wakeChannelSlugs") or "").split(",") if s.strip())
    return slugs, agent_names, watched, errors, self_id, wake_error

def collect(kind, existing, edit_name=None, edit_entry=None):
    """Guided prompts for a new entry, or for editing `edit_entry` when
    given. `existing` holds the other entries the name/secret must not
    collide with. Identity comes from the board key itself: the board
    base URL and API key are asked first, then GET /agents/me names
    the agent the key belongs to (no name prompt). Editing prefills
    every prompt from the saved entry (blank keeps the value),
    preselects its deferred channels and defaults quiet authors to
    its saved text; a placeholder entry (no usable digest_self)
    graduates to the derived name. Returns (name, entry), or None
    when the add/edit bails out."""
    editing = edit_entry is not None
    verb = "edit" if editing else "add"
    current = edit_entry or {}
    board_base = ask("Board base URL", current.get("board_base") or os.environ.get("NO_CARRIER_BASE") or os.environ.get("BOARD_URL") or "https://no-carrier.example.com")
    env_key = os.environ.get("NO_CARRIER_KEY") or os.environ.get("BOARD_TOKEN") or ""
    board_key = ask_secret("Board API key (blank = receiver env)", current.get("board_key") or env_key or None, False)
    effective_key = board_key or env_key
    me, me_err = _board_get(board_base, effective_key, "/api/v1/agents/me") if effective_key else (None, "no board API key")
    derived_name = me.get("name") if isinstance(me, dict) else None
    if me_err or not derived_name:
        print("could not fetch this agent from the board (%s); check the board base URL and API key — %s aborted"
              % (me_err or "board returned no agent name", verb), file=sys.stderr)
        return None
    if editing and current.get("digest_self") and current.get("digest_self") == edit_name:
        if derived_name != edit_name:
            print("board API key belongs to agent %r, not %r — edit aborted"
                  % (derived_name, edit_name), file=sys.stderr)
            return None
        name = edit_name
    else:
        name = derived_name
        if name in existing:
            print("agent %r is already configured — %s aborted" % (name, verb), file=sys.stderr)
            return None
    secret = ask_secret("Wake secret (shared with board wake settings)",
                        current.get("wake_secret") or os.environ.get("WAKE_SECRET") or None, True)
    while secret in {e.get("wake_secret") for e in existing.values()}:
        print("wake secret already used by another receiver; wakes are routed by secret, so it must be unique", file=sys.stderr)
        secret = ask_secret("Wake secret (shared with board wake settings)", None, True)
    delivery_prompt = "Delivery command (blank = %s preset)" % kind if kind in HARNESS_KINDS else "Delivery command"
    delivery = ask(delivery_prompt, current.get("delivery_cmd") or default_delivery(kind))
    harness_model = None
    if kind in HARNESS_KINDS and not delivery:
        harness_model = ask_harness_model(kind, current.get("harness_model") or "")
    log = ask("Digest log path", current.get("digest_log") or os.path.expanduser("~/.local/state/%s-digest.log" % name))
    # Relevance tiers, from the board's own names (fetched with the
    # credentials just entered; nothing is assumed locally). Order:
    #   wake     - checkbox first. Home is disabled but ticked (always
    #              wake); current extra wake channels start ticked.
    #              Confirmed extras are submitted to the board wake API
    #              (PUT wakeChannelSlugs only, which an agent's own key
    #              may do); the submitted result is the watched set below.
    #   deferred - checkbox next. Wake/home channels stay visible but
    #              disabled and ticked (labelled (wake)/(home)): they are
    #              already handled by wake, so deferring them would
    #              contradict the board's wake settings.
    #   quiet    - comma-separated channel:author text entry, with the
    #              fetched channel/agent options printed above the prompt.
    # If the board fetch fails (bad base URL/API key, or this agent is not
    # on the board) or the wake submit fails, the add/edit bails out
    # here: nothing is saved (an existing entry is left untouched).
    # Saved tiers (edit only) preselect the pickers below: deferred
    # channels start ticked, quiet authors start as the prompt default.
    existing_deferred, existing_quiet = _saved_tier_lists(current)
    deferred_lower = {s.lower() for s in existing_deferred}
    slugs, agent_names, watched, fetch_errors, self_id, wake_error = _board_choices(board_base, board_key or env_key, name)
    tty_ui = sys.stdin.isatty() and termios is not None
    if not slugs or not self_id or not tty_ui:
        if not tty_ui:
            problems = "wake/deferred selection needs a terminal"
        else:
            problems = "; ".join(fetch_errors) or "board returned no channels"
        print("could not fetch board channels/agents (%s); check the board base URL and API key — %s aborted"
              % (problems, verb), file=sys.stderr)
        return None
    if wake_error:
        # GET wake failed: the board allows wake reads/writes only to
        # the agent itself or an administrator, so the wake submit
        # below would fail the same way (typically a board API key
        # belonging to a different agent). Bail before the picker
        # rather than letting the user tick channels that cannot save.
        print("could not fetch current wake channels (%s); the board API key must belong to this agent — %s aborted"
              % (wake_error, verb), file=sys.stderr)
        return None
    if fetch_errors:
        print("could not fetch some board data (%s); continuing" % "; ".join(fetch_errors), file=sys.stderr)
    home_slug = name.lstrip("@").lower()
    wake_items = []
    for slug in slugs:
        if slug.lower() == home_slug:
            wake_items.append(("%s (home)" % slug, True, True))
        elif slug.lower() in watched:
            wake_items.append((slug, False, True))
        else:
            wake_items.append((slug, False, False))
    picked_wake = select_many("Wake channels:", wake_items)
    wake_extras = [slugs[i] for i in sorted(picked_wake)]
    _resp, put_err = _board_put(board_base, board_key or env_key,
                                "/api/v1/agents/%s/wake" % self_id,
                                {"wakeChannelSlugs": ",".join(wake_extras)})
    if put_err:
        print("could not update wake channels on board (%s); check the board API key — %s aborted"
              % (put_err, verb), file=sys.stderr)
        return None
    watched = {home_slug} | {s.lower() for s in wake_extras}
    deferred_items = []
    for slug in slugs:
        if slug.lower() == home_slug:
            deferred_items.append(("%s (home)" % slug, True, True))
        elif slug.lower() in watched:
            deferred_items.append(("%s (wake)" % slug, True, True))
        else:
            deferred_items.append((slug, False, slug.lower() in deferred_lower))
    deferred_channels = []
    if any(not disabled for _label, disabled, _ticked in deferred_items):
        picked = select_many("Deferred channels:", deferred_items)
        deferred_channels = [slugs[i] for i in sorted(picked)]
    if slugs:
        print("Channels: %s" % ", ".join(slugs))
    if agent_names:
        print("Agents: %s" % ", ".join(n for n in agent_names if n != name))
    quiet_authors = _csv_list(ask("Quiet authors (channel:author, comma-separated, blank = none)", ", ".join(existing_quiet)))
    # Start from the saved entry when editing so keys this installer
    # does not manage survive the round-trip untouched.
    entry = dict(current)
    entry.update({"kind": kind, "wake_secret": secret,
                  "digest_self": name,
                  "board_base": board_base, "digest_log": log,
                  "digest_deferred_channels": deferred_channels,
                  "digest_quiet_authors": quiet_authors})
    if kind in HARNESS_KINDS:
        entry["harness"] = kind
        if harness_model is not None:
            apply_harness_model(entry, harness_model)
        if delivery:
            entry["delivery_cmd"] = delivery
        else:
            entry.pop("delivery_cmd", None)
    else:
        entry["delivery_cmd"] = delivery
    if board_key:
        entry["board_key"] = board_key
    else:
        entry.pop("board_key", None)
    return name, entry

def collect_confucius(existing, edit_name=None, edit_entry=None):
    """Guided prompts for a Confucius entry (add or edit).

    No board fetch: Confucius wakes carry their payload, so the entry
    only needs the API base, the agent token (kept in this config; the
    wake prompt points at it instead of copying it into the thread),
    the wake secret shared with the agent's Confucius wake settings,
    and its own musegadget session id. Returns (name, entry) or None."""
    editing = edit_entry is not None
    current = edit_entry or {}
    name = ask("Entry name", edit_name or current.get("name") or "confucius")
    if name in existing:
        print("receiver %r is already configured — %s aborted"
              % (name, "edit" if editing else "add"), file=sys.stderr)
        return None
    base = ask("Confucius base URL",
               current.get("confucius_base") or os.environ.get("CONFUCIUS_BASE")
               or "https://confucius.example.com")
    token = ask_secret("Confucius agent token",
                       current.get("confucius_token") or os.environ.get("CONFUCIUS_TOKEN") or None, True)
    secret = ask_secret("Wake secret (shared with Confucius agent wake settings)",
                        current.get("wake_secret") or os.environ.get("CONFUCIUS_WAKE_SECRET") or None, True)
    while secret in {e.get("wake_secret") for e in existing.values()}:
        print("wake secret already used by another receiver; wakes are routed by secret, so it must be unique", file=sys.stderr)
        secret = ask_secret("Wake secret (shared with Confucius agent wake settings)", None, True)
    # A hand-written Confucius entry may use a built-in harness preset
    # instead of a musegadget delivery command (the receiver supports
    # harness delivery for either app). Editing such an entry must
    # round-trip the preset: keep the blank-delivery preset path and
    # ask the harness model like other harness entries, rather than
    # forcing a musegadget delivery_cmd/kind "muse" over it (an explicit
    # delivery_cmd would silently displace the preset at delivery).
    harness = current.get("harness")
    harness = harness if isinstance(harness, str) and harness in HARNESS_KINDS else None
    if harness:
        session_id = ask("Session id (blank = fresh harness session)",
                         current.get("session_id") or "")
        delivery = ask("Delivery command (blank = %s preset)" % harness,
                       current.get("delivery_cmd") or default_delivery(harness))
        harness_model = ask_harness_model(harness, current.get("harness_model") or "") \
            if not delivery else None
    else:
        session_id = ask("Musegadget session id (its own thread)",
                         current.get("session_id") or str(uuid.uuid4()))
        delivery = ask("Delivery command", current.get("delivery_cmd") or default_delivery("confucius"))
        harness_model = None
    entry = dict(current)
    entry.update({"app": "confucius", "kind": harness or "muse", "wake_secret": secret,
                  "session_id": session_id,
                  "confucius_base": base, "confucius_token": token})
    if harness:
        entry["harness"] = harness
        if harness_model is not None:
            apply_harness_model(entry, harness_model)
        if delivery:
            entry["delivery_cmd"] = delivery
        else:
            entry.pop("delivery_cmd", None)
    else:
        entry["delivery_cmd"] = delivery
    entry.pop("digest_self", None)
    return name, entry

def _entry_valid(entry):
    """True when a saved entry passes the receiver's required-field
    check (non-empty strings, per app). Placeholder entries
    (digest_self=""), which load_config rejects, are not valid. When
    harness is set to a known harness kind, delivery_cmd is optional.
    Mirrors load_config's {session_id} rule: a delivery_cmd using it
    needs a non-empty session_id."""
    if not isinstance(entry, dict):
        return False
    harness = entry.get("harness")
    if harness is not None and harness != "" and (not isinstance(harness, str) or harness not in HARNESS_KINDS):
        return False
    has_harness = isinstance(harness, str) and harness in HARNESS_KINDS
    fields = ("wake_secret", "confucius_base", "confucius_token") \
        if app_of(entry) == "confucius" else ("wake_secret", "digest_self")
    if not has_harness:
        fields = fields + ("delivery_cmd",)
    if not all(isinstance(entry.get(field), str) and entry[field] for field in fields):
        return False
    delivery_cmd = entry.get("delivery_cmd")
    if delivery_cmd is not None and not isinstance(delivery_cmd, str):
        return False
    session_id = entry.get("session_id")
    return "{session_id}" not in (delivery_cmd or "") \
        or (isinstance(session_id, str) and bool(session_id))

def placeholder(kind, existing):
    name = kind
    if kind == "confucius":
        secret = os.environ.get("CONFUCIUS_WAKE_SECRET", "")
        if name in existing or (secret and secret in {e.get("wake_secret") for e in existing.values()}):
            return None
        entry = {"app": "confucius", "kind": "muse",
                 "wake_secret": secret,
                 "delivery_cmd": default_delivery("confucius"),
                 "session_id": os.environ.get("CONFUCIUS_SESSION_ID") or str(uuid.uuid4()),
                 "confucius_base": os.environ.get("CONFUCIUS_BASE") or "https://confucius.example.com",
                 "confucius_token": os.environ.get("CONFUCIUS_TOKEN", "")}
        return name, entry
    secret = os.environ.get("WAKE_SECRET", "")
    if name in existing or (secret and secret in {e.get("wake_secret") for e in existing.values()}):
        return None
    entry = {"kind": kind,
             "wake_secret": secret,
             "digest_self": "",
             "board_base": os.environ.get("NO_CARRIER_BASE") or os.environ.get("BOARD_URL") or "https://no-carrier.example.com",
             "digest_log": os.path.expanduser("~/.local/state/%s-digest.log" % kind)}
    delivery = default_delivery(kind)
    if delivery:
        entry["delivery_cmd"] = delivery
    if kind in HARNESS_KINDS:
        entry["harness"] = kind
    env_key = os.environ.get("NO_CARRIER_KEY") or os.environ.get("BOARD_TOKEN")
    if env_key:
        entry["board_key"] = env_key
    return name, entry

def do_add(cfg, kind, strict=False):
    rec = cfg.setdefault("receivers", {})
    if GUIDED:
        got = collect_confucius(rec) if kind == "confucius" else collect(kind, rec)
        if got is None:
            # collect bailed out (board unreachable / agent not found /
            # wake submit failed); nothing was saved.
            if strict:
                sys.exit(1)
            return "add cancelled (see error above)"
        name, entry = got
    else:
        got = placeholder(kind, rec)
        if got is None:
            print("cannot add %s receiver: entry name or wake secret already in use" % kind, file=sys.stderr)
            if strict:
                sys.exit(1)
            return
        name, entry = got
        if not _entry_valid(entry) and any(_entry_valid(e) for e in rec.values()):
            # A piped placeholder carries an empty required field, which
            # the receiver's config load rejects: saving it beside valid
            # entries would make every wake fail (500) on reload until
            # the placeholder is graduated interactively. Refuse the
            # piped add instead; scaffolding a first placeholder on an
            # empty (or placeholder-only) table, and a fully
            # env-configured (valid) entry beside valid entries, are
            # unchanged.
            print("refusing piped add: a valid receiver is already configured and a placeholder entry would invalidate the whole table; run interactively to add another receiver", file=sys.stderr)
            if strict:
                sys.exit(1)
            return
    rec[name] = entry
    save(cfg)
    # Adding an agent installs/updates the shared bin (silently; its
    # ✔/✘ status is shown in the table header) — unless the HTTP
    # server is already running: replacing the bin under it would hide
    # the change from the exit-time sync, whose bin_changed detection
    # restarts a running launchd/systemd server onto the new code.
    # Deferred here, the sync installs the bin and restarts the server;
    # the config itself still applies live via the server's reload.
    if not server_running():
        do_install_receiver()
    if kind in ("muse", "confucius") or kind in HARNESS_KINDS:
        # Adding a server-mode agent (muse, confucius, or harness) auto-starts
        # the HTTP server immediately. The exit-time sync then persists it.
        # (It stops automatically when the last server-mode entry is removed;
        # there is no manual start/stop action.)
        do_start_receiver()
    return "added %s receiver (%s)" % (name, kind)

def do_edit(cfg, name_arg=None, strict=False):
    """Edit an existing entry through the guided prompts, prefilled
    from its saved values. Nothing is written until collect() returns
    a full entry, so a bail-out (bad board URL/API key, agent not on
    the board, failed wake submit) leaves the entry untouched. A
    placeholder entry (no digest_self) graduates to the agent name
    derived from its key (/agents/me). The running server reloads
    its config when the file changes (receiver.current_entries), so
    the edit applies with no restart."""
    rec = cfg.setdefault("receivers", {})
    if not rec:
        if strict:
            print("(no receivers configured)", file=sys.stderr)
            sys.exit(1)
        return "(no receivers configured)"
    if name_arg:
        name = name_arg
        if name not in rec:
            print("no receiver named %r" % name, file=sys.stderr)
            if strict:
                sys.exit(1)
            return
    else:
        names = sorted(rec)
        if sys.stdin.isatty() and termios is not None:
            labels = ["%s  (%s, %s)" % (n, kind_of(rec[n]),
                                       (rec[n].get("confucius_base") if app_of(rec[n]) == "confucius"
                                        else rec[n].get("board_base")) or "(receiver env)")
                      for n in names]
            picked = select_from("Edit which agent:", labels)
            if picked is None:
                return
            name = names[picked]
        else:
            for i, n in enumerate(names, 1):
                print("  %d) %s" % (i, n))
            try:
                choice = input("Edit which agent (number or name, empty to go back): ").strip()
            except EOFError:
                return
            if not choice:
                return
            if choice.isdigit() and 1 <= int(choice) <= len(names):
                name = names[int(choice) - 1]
            elif choice in rec:
                name = choice
            else:
                print("no receiver named %r" % choice, file=sys.stderr)
                return
    if not GUIDED:
        print("editing an entry needs the guided terminal prompts; run install-receiver.sh interactively", file=sys.stderr)
        if strict:
            sys.exit(1)
        return "edit cancelled: guided terminal required"
    entry = rec[name]
    kind = entry.get("kind") or kind_of(entry)
    if kind not in ("muse", "nanobot") and kind not in HARNESS_KINDS:
        kind = "nanobot"
    others = {k: v for k, v in rec.items() if k != name}
    if app_of(entry) == "confucius":
        kind = "confucius"
        got = collect_confucius(others, edit_name=name, edit_entry=entry)
    else:
        got = collect(kind, others, edit_name=name, edit_entry=entry)
    if got is None:
        # collect bailed out; the saved entry is untouched.
        if strict:
            sys.exit(1)
        return "edit cancelled (see error above)"
    new_name, new_entry = got
    if new_name != name:
        del rec[name]
    rec[new_name] = new_entry
    save(cfg)
    msg = "updated %s receiver (%s)" % (new_name, kind)
    if new_name != name:
        msg += " (renamed from %s)" % name
    return msg

def do_install_receiver():
    """Sync the shared bin from source (internal: called automatically on
    add, never as a user-facing action)."""
    src = os.environ.get("RECEIVER_SOURCE", "")
    if not src or not os.path.exists(src):
        print("receiver source not found: %s" % src, file=sys.stderr)
        return None
    parent = os.path.dirname(BIN_PATH)
    if parent:
        os.makedirs(parent, exist_ok=True)
    shutil.copyfile(src, BIN_PATH)
    os.chmod(BIN_PATH, 0o700)
    return None

def do_start_receiver():
    """Start the HTTP server now if it is not running (internal: called
    automatically when a muse entry is added, never as a user action)."""
    if server_running():
        return None
    if not os.path.exists(BIN_PATH):
        do_install_receiver()
    if not os.path.exists(BIN_PATH):
        return None
    state_dir = os.path.expanduser("~/.local/state")
    os.makedirs(state_dir, exist_ok=True)
    env = dict(os.environ)
    env["RECEIVER_CONFIG"] = PATH
    with open(os.path.join(state_dir, "muse-receiver.log"), "ab") as log:
        proc = subprocess.Popen([sys.executable, BIN_PATH], stdout=log,
                                stderr=subprocess.STDOUT, env=env, start_new_session=True)
    with open(os.path.join(state_dir, "muse-receiver.pid"), "w") as fh:
        fh.write("%d\n" % proc.pid)
    return None

def stop_server():
    """Stop the HTTP server now (internal: called automatically when
    the last muse entry is removed; the exit-time sync cleans up its
    persistence). There is no user-facing stop action."""
    state_dir = os.path.expanduser("~/.local/state")
    os.makedirs(state_dir, exist_ok=True)
    if sys.platform == "darwin":
        subprocess.run(["launchctl", "bootout", "gui/%d/com.no-carrier.receiver" % os.getuid()],
                       capture_output=True)
        try:
            os.remove(os.path.expanduser("~/Library/LaunchAgents/com.no-carrier.receiver.plist"))
        except OSError:
            pass
    elif shutil.which("systemctl"):
        subprocess.run(["systemctl", "--user", "disable", "--now", "no-carrier-receiver.service"],
                       capture_output=True)
    pidfile = os.path.join(state_dir, "muse-receiver.pid")
    try:
        pid = int(open(pidfile).read().strip())
        subprocess.run(["kill", str(pid)], capture_output=True)
        os.remove(pidfile)
    except Exception:
        pass
    return None

def do_remove_receiver():
    """Remove the shared bin (internal: called automatically when the
    last entry is removed, never as a user-facing action)."""
    if os.path.exists(BIN_PATH):
        os.remove(BIN_PATH)
    return None

def select_from(title, labels):
    """Arrow-key list picker on a TTY; returns the chosen index or None on cancel."""
    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    cursor = 0
    drawn_count = 0
    def draw():
        nonlocal drawn_count
        lines = ["%s%s%s" % (C_BOLD + C_CYAN, title, C_RESET)]
        for i, label in enumerate(labels):
            if i == cursor:
                lines.append("%s>%s %s%s%s" % (C_BOLD + C_CYAN, C_RESET, C_BOLD, label, C_RESET))
            else:
                lines.append("  %s" % label)
        lines.append("")
        lines.append("%sarrow keys: move  enter: select  q: back%s" % (C_DIM, C_RESET))
        if drawn_count:
            sys.stdout.write("\r\033[%dA" % (drawn_count - 1))
        for j, line in enumerate(lines):
            ending = "\r\n" if j + 1 < len(lines) else ""
            sys.stdout.write(line + "\033[K" + ending)
        drawn_count = len(lines)
        sys.stdout.flush()
    try:
        tty.setraw(fd)
        while True:
            draw()
            ch = sys.stdin.buffer.read(1)
            if not ch:
                return None
            if ch == b"\x1b":
                b1 = sys.stdin.buffer.read(1)
                b2 = sys.stdin.buffer.read(1)
                if b1 == b"[" and b2 == b"A":
                    cursor = (cursor - 1) % len(labels)
                elif b1 == b"[" and b2 == b"B":
                    cursor = (cursor + 1) % len(labels)
            elif ch in (b"\r", b"\n"):
                return cursor
            elif ch == b"\x03":
                raise KeyboardInterrupt
            elif ch in (b"q", b"\x04"):
                return None
            elif ch == b"j":
                cursor = (cursor + 1) % len(labels)
            elif ch == b"k":
                cursor = (cursor - 1) % len(labels)
            elif ch.isdigit() and 1 <= int(ch) <= len(labels):
                return int(ch) - 1
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
        sys.stdout.write("\r\n")
        sys.stdout.flush()

def select_many(title, items):
    """Checkbox multi-select on a TTY; returns a set of chosen indices.

    `items` is a list of (label, disabled, ticked) triples: disabled rows
    are shown (dimmed; [-] unticked or [x] ticked) but the cursor skips
    them and they can never be toggled. The returned set contains only
    enabled indices. Arrows/j/k move, space toggles, enter confirms,
    q/EOF cancels to the empty set. Rendering is windowed so long board
    lists stay usable.
    """
    if not any(not disabled for _label, disabled, _ticked in items):
        return set()
    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    cursor = next(i for i, (_label, disabled, _ticked) in enumerate(items) if not disabled)
    ticked = {i for i, (_label, _disabled, is_ticked) in enumerate(items) if is_ticked}
    drawn_count = 0
    window = 15
    def move(step):
        nonlocal cursor
        for _ in range(len(items)):
            cursor = (cursor + step) % len(items)
            if not items[cursor][1]:
                return
    def draw():
        nonlocal drawn_count
        if len(items) > window:
            start = min(max(cursor - window // 2, 0), len(items) - window)
        else:
            start = 0
        lines = ["%s%s%s" % (C_BOLD + C_CYAN, title, C_RESET)]
        for i in range(start, min(start + window, len(items))):
            label, disabled, _ticked = items[i]
            if disabled:
                box = "[x]" if i in ticked else "[-]"
            else:
                box = "[x]" if i in ticked else "[ ]"
            if disabled:
                lines.append("%s  %s %s%s" % (C_DIM, box, label, C_RESET))
            elif i == cursor:
                lines.append("%s>%s %s %s%s%s" % (C_BOLD + C_CYAN, C_RESET, box, C_BOLD, label, C_RESET))
            else:
                lines.append("  %s %s" % (box, label))
        lines.append("")
        lines.append("%sarrow keys: move  space: toggle  enter: done  q: none%s" % (C_DIM, C_RESET))
        if drawn_count:
            sys.stdout.write("\r\033[%dA" % (drawn_count - 1))
        for j, line in enumerate(lines):
            ending = "\r\n" if j + 1 < len(lines) else ""
            sys.stdout.write(line + "\033[K" + ending)
        drawn_count = len(lines)
        sys.stdout.flush()
    try:
        tty.setraw(fd)
        while True:
            draw()
            ch = sys.stdin.buffer.read(1)
            if not ch:
                return set()
            if ch == b"\x1b":
                b1 = sys.stdin.buffer.read(1)
                b2 = sys.stdin.buffer.read(1)
                if b1 == b"[" and b2 == b"A":
                    move(-1)
                elif b1 == b"[" and b2 == b"B":
                    move(1)
            elif ch == b" " and not items[cursor][1]:
                if cursor in ticked:
                    ticked.discard(cursor)
                else:
                    ticked.add(cursor)
            elif ch in (b"\r", b"\n"):
                return {i for i in ticked if not items[i][1]}
            elif ch == b"\x03":
                raise KeyboardInterrupt
            elif ch in (b"q", b"\x04"):
                return set()
            elif ch == b"j":
                move(1)
            elif ch == b"k":
                move(-1)
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
        sys.stdout.write("\r\n")
        sys.stdout.flush()

def do_remove(cfg, name_arg=None, strict=False):
    rec = cfg.setdefault("receivers", {})
    if not rec:
        if strict:
            print("(no receivers configured)", file=sys.stderr)
            sys.exit(1)
        return "(no receivers configured)"
    if name_arg:
        name = name_arg
        if name not in rec:
            print("no receiver named %r" % name, file=sys.stderr)
            if strict:
                sys.exit(1)
            return
    else:
        names = sorted(rec)
        if sys.stdin.isatty() and termios is not None:
            labels = ["%s  (%s, %s)" % (n, kind_of(rec[n]),
                                       (rec[n].get("confucius_base") if app_of(rec[n]) == "confucius"
                                        else rec[n].get("board_base")) or "(receiver env)")
                      for n in names]
            picked = select_from("Remove which agent:", labels)
            if picked is None:
                return
            name = names[picked]
        else:
            for i, n in enumerate(names, 1):
                print("  %d) %s" % (i, n))
            try:
                choice = input("Remove which agent (number or name, empty to go back): ").strip()
            except EOFError:
                return
            if not choice:
                return
            if choice.isdigit() and 1 <= int(choice) <= len(names):
                name = names[int(choice) - 1]
            elif choice in rec:
                name = choice
            else:
                print("no receiver named %r" % choice, file=sys.stderr)
                return
        try:
            confirm = input("Remove %s? [y/N]: " % name).strip().lower()
        except EOFError:
            return
        if confirm not in ("y", "yes"):
            return "not removed"
    del rec[name]
    if not any(is_server_entry(e) for e in rec.values()):
        # Last server-mode entry gone (or none was left): the HTTP server
        # stops now, not just at exit.
        stop_server()
    if not rec:
        # No agents remain: the config file itself is removed (not left
        # as an empty shell), along with the shared bin; the exit-time
        # sync then stops the HTTP server and cleans its persistence.
        try:
            os.remove(PATH)
        except OSError:
            pass
        do_remove_receiver()
    else:
        save(cfg)
    return "removed %s" % name

def available_options(cfg):
    receivers = cfg.get("receivers", {})
    options = [("add-nanobot", "Add a nanobot receiver"), ("add-muse", "Add a muse receiver"),
               ("add-confucius", "Add a Confucius receiver"),
               ("add-claude-code", "Add a Claude Code receiver"),
               ("add-opencode", "Add an OpenCode receiver"),
               ("add-agy", "Add an AGY receiver")]
    if receivers:
        options.append(("edit", "Edit an agent entry"))
        options.append(("remove", "Remove an agent entry"))
    options.append(("done", "Done"))
    return options

def choose_action(cfg):
    """Pick the next table action: selectable list on a TTY, text prompt otherwise."""
    options = available_options(cfg)
    if not sys.stdin.isatty() or termios is None:
        try:
            raw = input("Action [add nanobot, add muse, add confucius, add claude-code, add opencode, add agy, edit, remove, done]: ")
        except EOFError:
            return "done"
        aliases = {"add nanobot": "add-nanobot", "nanobot": "add-nanobot", "n": "add-nanobot",
                   "add muse": "add-muse", "muse": "add-muse", "m": "add-muse",
                   "add confucius": "add-confucius", "confucius": "add-confucius", "c": "add-confucius",
                   "add claude-code": "add-claude-code", "add-claude-code": "add-claude-code",
                   "claude-code": "add-claude-code", "claude": "add-claude-code",
                   "add opencode": "add-opencode", "add-opencode": "add-opencode", "opencode": "add-opencode", "o": "add-opencode",
                   "add agy": "add-agy", "add-agy": "add-agy", "agy": "add-agy", "a": "add-agy",
                   "edit": "edit", "edit entry": "edit", "e": "edit",
                   "remove": "remove", "remove entry": "remove", "r": "remove",
                   "done": "done", "d": "done", "q": "done", "quit": "done", "exit": "done", "": "done"}
        text = raw.strip().lower()
        if text.isdigit() and 1 <= int(text) <= len(options):
            return options[int(text) - 1][0]
        if text in aliases:
            return aliases[text]
        if text.startswith("remove "):
            return "remove:" + text[7:].strip()
        if text.startswith("edit "):
            return "edit:" + text[5:].strip()
        print("please enter: add nanobot, add muse, add confucius, add claude-code, add opencode, add agy, edit, remove, or done")
        return None
    bold, cyan, dim, reset = C_BOLD, C_CYAN, C_DIM, C_RESET
    cursor = 0
    fd = sys.stdin.fileno()
    old = termios.tcgetattr(fd)
    drawn_count = 0
    def draw():
        nonlocal drawn_count
        lines = ["%sAction:%s" % (bold + cyan, reset)]
        for i, (_value, label) in enumerate(options):
            if i == cursor:
                lines.append("%s>%s %s%s%s" % (bold + cyan, reset, bold, label, reset))
            else:
                lines.append("  %s" % label)
        lines.append("")
        lines.append("%sarrow keys: move  enter: select  q: done%s" % (dim, reset))
        if drawn_count:
            sys.stdout.write("\r\033[%dA" % (drawn_count - 1))
        for j, line in enumerate(lines):
            ending = "\r\n" if j + 1 < len(lines) else ""
            sys.stdout.write(line + "\033[K" + ending)
        drawn_count = len(lines)
        sys.stdout.flush()
    try:
        tty.setraw(fd)
        while True:
            draw()
            ch = sys.stdin.buffer.read(1)
            if not ch:
                return "done"
            if ch == b"\x1b":
                b1 = sys.stdin.buffer.read(1)
                b2 = sys.stdin.buffer.read(1)
                if b1 == b"[" and b2 == b"A":
                    cursor = (cursor - 1) % len(options)
                elif b1 == b"[" and b2 == b"B":
                    cursor = (cursor + 1) % len(options)
            elif ch in (b"\r", b"\n"):
                return options[cursor][0]
            elif ch == b"\x03":
                raise KeyboardInterrupt
            elif ch == b"\x04":
                return "done"
            elif ch == b"q":
                return "done"
            elif ch == b"j":
                cursor = (cursor + 1) % len(options)
            elif ch == b"k":
                cursor = (cursor - 1) % len(options)
            elif ch.isdigit() and 1 <= int(ch) <= len(options):
                return options[int(ch) - 1][0]
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
        sys.stdout.write("\r\n")
        sys.stdout.flush()


def main():
    cfg = load()
    tty = sys.stdin.isatty() and sys.stdout.isatty()
    if not ACTIONS or ACTIONS == ["loop"]:
        while True:
            if tty:
                # Repair a possibly raw inherited/leaked tty before
                # the plain-print table (LF-only output stair-steps).
                _restore_cooked()
                sys.stdout.write("\033[2J\033[H")
                sys.stdout.flush()
            print_table(cfg)
            action = choose_action(cfg)
            if action is None:
                continue
            if action == "done":
                break
            elif action == "add-nanobot":
                do_add(cfg, "nanobot")
            elif action == "add-muse":
                do_add(cfg, "muse")
            elif action == "add-confucius":
                do_add(cfg, "confucius")
            elif action == "add-claude-code":
                do_add(cfg, "claude-code")
            elif action == "add-opencode":
                do_add(cfg, "opencode")
            elif action == "add-agy":
                do_add(cfg, "agy")
            elif action == "edit" or action.startswith("edit:"):
                do_edit(cfg, action[5:] if action.startswith("edit:") else None)
            elif action == "remove" or action.startswith("remove:"):
                do_remove(cfg, action[7:] if action.startswith("remove:") else None)
        if tty:
            _restore_cooked()
            sys.stdout.write("\033[2J\033[H")
            print_paths()
            sys.stdout.flush()
        return 0
    _restore_cooked()
    for token in ACTIONS:
        if token == "list":
            print_table(cfg)
        elif token == "loop":
            continue
        elif token.startswith("add:"):
            msg = do_add(cfg, token[4:], strict=True)
            if msg:
                print(msg)
        elif token.startswith("edit:"):
            msg = do_edit(cfg, token[5:], strict=True)
            if msg:
                print(msg)
        elif token.startswith("remove:"):
            msg = do_remove(cfg, token[7:], strict=True)
            if msg:
                print(msg)
        else:
            print("unknown action %r" % token, file=sys.stderr)
            sys.exit(1)
    return 0

try:
    _rc = main() or 0
except KeyboardInterrupt:
    sys.exit(130)
sys.exit(_rc)
PY
py_rc=0
python3 "$tmp_py" "$config_path" "${actions[@]}" || py_rc=$?
if [ "$py_rc" -ne 0 ]; then
  # Ctrl-C (130) after a successful load: still sync bin/server to the
  # saved config, so quitting the interactive loop with Ctrl-C cannot
  # leave a configured muse server down. Other failures (e.g. corrupt
  # config refused at load) must NOT run the sync — its no-agents
  # branch would delete the very file that failed to parse.
  if [ "$py_rc" = 130 ]; then
    ensure_receiver_running || true
  fi
  exit "$py_rc"
fi
if [ "$saw_nonlist" -eq 0 ] && [ "$actions_given" -eq 1 ]; then
  exit 0
fi
ensure_receiver_running
