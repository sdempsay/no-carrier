#!/usr/bin/env python3
"""Tests for Claude Code harness CLI delivery integration (receiver + installer)."""
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).parents[1]
sys.path.insert(0, str(SCRIPTS))


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


receiver = _load("receiver", "receiver.py")
INSTALLER = SCRIPTS / "install-receiver.sh"


def _load_installer(config_path, dest_dir):
    text = INSTALLER.read_text(encoding="utf-8")
    start = text.index("<<'PY'\n") + len("<<'PY'\n")
    end = text.index("\nPY\n", start)
    source = text[start:end]
    trailer = source.index("\ntry:\n    _rc = main()")
    namespace = {"__name__": "installer_embedded", "__file__": str(INSTALLER)}
    argv = ["install-receiver.py", config_path]
    env = {"INSTALLER_GUIDED": "0", "RECEIVER_DEST_DIR": dest_dir}
    with mock.patch.object(sys, "argv", argv), mock.patch.dict(os.environ, env):
        exec(compile(source[:trailer] + "\n", str(INSTALLER), "exec"), namespace)
    return namespace


class ClaudeCodeDeliveryArgvTests(unittest.TestCase):
    def test_preset_argv_minimal(self):
        entry = {"harness": "claude-code"}
        nudge = "hello world; $(echo nope)\nline2"
        self.assertEqual(
            ["claude", "-p", nudge],
            receiver.delivery_argv(entry, nudge),
        )

    def test_preset_argv_with_model_and_session(self):
        entry = {
            "harness": "claude-code",
            "harness_model": "claude-sonnet-4-6",
            "session_id": "sess-123 with spaces",
        }
        self.assertEqual(
            ["claude", "-p", "--model=claude-sonnet-4-6",
             "--resume=sess-123 with spaces", "wake text"],
            receiver.delivery_argv(entry, "wake text"),
        )

    def test_dash_leading_model_and_session_bound_as_flag_values(self):
        # --model=/--resume= single tokens: a dash-leading value must not
        # be parsed as a separate CLI flag (--resume's argument is
        # optional, so a separate token could be swallowed as a flag).
        entry = {
            "harness": "claude-code",
            "harness_model": "--evil-model",
            "session_id": "--evil-session",
        }
        self.assertEqual(
            ["claude", "-p", "--model=--evil-model",
             "--resume=--evil-session", "wake text"],
            receiver.delivery_argv(entry, "wake text"),
        )

    def test_dash_leading_values_and_dash_leading_prompt(self):
        entry = {
            "harness": "claude-code",
            "harness_model": "-m",
            "session_id": "-s",
        }
        self.assertEqual(
            ["claude", "-p", "--model=-m", "--resume=-s", "--", "-prompt"],
            receiver.delivery_argv(entry, "-prompt"),
        )

    def test_explicit_delivery_cmd_wins_over_harness(self):
        entry = {
            "harness": "claude-code",
            "harness_model": "sonnet",
            "session_id": "s-1",
            "delivery_cmd": "/usr/local/bin/custom --sid {session_id} {text}",
        }
        self.assertEqual(
            ["/usr/local/bin/custom", "--sid", "s-1", "hi there"],
            receiver.delivery_argv(entry, "hi there"),
        )

    def test_malformed_delivery_cmd_returns_none_even_with_harness(self):
        entry = {"harness": "claude-code", "delivery_cmd": "echo 'unterminated"}
        self.assertIsNone(receiver.delivery_argv(entry, "hi"))

    def test_no_delivery_and_no_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({}, "hi"))
        self.assertIsNone(receiver.delivery_argv({"delivery_cmd": ""}, "hi"))

    def test_unknown_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({"harness": "unknown-cli"}, "hi"))


class ClaudeCodeConfigTests(unittest.TestCase):
    def write_config(self, receivers):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = os.path.join(tmp.name, "receivers.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"receivers": receivers}, handle)
        return path

    def harness_entry(self, **overrides):
        base = {
            "wake_secret": "cc-secret",
            "digest_self": "cc-agent",
            "harness": "claude-code",
        }
        base.update(overrides)
        return base

    def test_harness_entry_loads_without_delivery_cmd(self):
        entries = receiver.load_config(self.write_config({
            "cc": self.harness_entry(harness_model="sonnet", harness_cwd="/tmp"),
            "cc-confucius": {
                "app": "confucius",
                "wake_secret": "cc-conf-secret",
                "confucius_base": "https://confucius.example.com",
                "confucius_token": "tok",
                "harness": "claude-code",
            },
        }))
        self.assertEqual("claude-code", entries["cc"]["harness"])
        self.assertNotIn("delivery_cmd", entries["cc"])
        self.assertEqual("claude-code", entries["cc-confucius"]["harness"])
        self.assertNotIn("delivery_cmd", entries["cc-confucius"])

    def test_unknown_harness_rejected_by_load_config(self):
        path = self.write_config({"cc": self.harness_entry(harness="unknown-cli")})
        with self.assertRaises(SystemExit) as raised:
            receiver.load_config(path)
        self.assertIn("unknown harness", str(raised.exception))

    def test_no_harness_still_requires_delivery_cmd(self):
        for app_entry in (
            {"wake_secret": "s1", "digest_self": "muse"},
            {"app": "confucius", "wake_secret": "s2",
             "confucius_base": "https://confucius.example.com",
             "confucius_token": "tok"},
        ):
            with self.subTest(app=app_entry.get("app", "no-carrier")), \
                    self.assertRaises(SystemExit) as raised:
                receiver.load_config(self.write_config({"entry": app_entry}))
            self.assertIn("delivery_cmd", str(raised.exception))

    def test_harness_fields_must_be_strings(self):
        for field, bad in (("harness", 123), ("harness", ["claude-code"]),
                           ("harness_model", 42), ("harness_model", ["sonnet"]),
                           ("harness_cwd", 99), ("harness_cwd", {"dir": "/tmp"})):
            with self.subTest(field=field, bad=bad):
                entry = self.harness_entry()
                entry[field] = bad
                with self.assertRaises(SystemExit) as raised:
                    receiver.load_config(self.write_config({"cc": entry}))
                self.assertIn("must be a string", str(raised.exception))


class ClaudeCodeSendNudgeTests(unittest.TestCase):
    def test_send_nudge_uses_preset_argv_and_cwd(self):
        entry = {
            "harness": "claude-code",
            "harness_model": "opus",
            "session_id": "sess-42",
            "harness_cwd": "/work/repo",
        }
        with mock.patch.object(receiver.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0, stdout="ok", stderr="")
            receiver.send_nudge(entry, "wake prompt")
        run.assert_called_once()
        args, kwargs = run.call_args
        self.assertEqual(
            ["claude", "-p", "--model=opus", "--resume=sess-42", "wake prompt"],
            args[0],
        )
        self.assertEqual("wake prompt", kwargs["input"])
        self.assertEqual("/work/repo", kwargs["cwd"])

    def test_send_nudge_passes_cwd_none_when_unset(self):
        entry = {"harness": "claude-code"}
        with mock.patch.object(receiver.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0, stdout="", stderr="")
            receiver.send_nudge(entry, "ping")
        self.assertIsNone(run.call_args.kwargs["cwd"])

    def test_send_nudge_skips_subprocess_on_unknown_harness(self):
        with mock.patch.object(receiver.subprocess, "run") as run:
            receiver.send_nudge({"harness": "nope"}, "ping")
        run.assert_not_called()


class ClaudeCodeInstallerTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.config_path = os.path.join(self._tmp.name, "receivers.json")
        self.dest_dir = os.path.join(self._tmp.name, "bin")
        os.makedirs(self.dest_dir)
        self.source_path = os.path.join(self._tmp.name, "receiver-src.py")
        Path(self.source_path).write_text("#!/usr/bin/env python3\n", encoding="utf-8")
        self.ns = _load_installer(self.config_path, self.dest_dir)
        self.ns["PATH"] = self.config_path
        self.ns["BIN_PATH"] = os.path.join(self.dest_dir, "no-carrier-receiver.py")
        self.ns["GUIDED"] = False
        self.ns["server_running"] = lambda: False
        self.started = []
        self.ns["do_start_receiver"] = lambda: self.started.append(True)
        patcher = mock.patch.dict(os.environ, {"RECEIVER_SOURCE": self.source_path})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_harness_kinds_and_default_delivery(self):
        self.assertIn("claude-code", self.ns["HARNESS_KINDS"])
        self.assertEqual("", self.ns["default_delivery"]("claude-code"))

    def test_placeholder_and_entry_valid_for_claude_code(self):
        name, entry = self.ns["placeholder"]("claude-code", {})
        self.assertEqual("claude-code", name)
        self.assertEqual("claude-code", entry["kind"])
        self.assertEqual("claude-code", entry["harness"])
        self.assertNotIn("delivery_cmd", entry)
        self.assertFalse(self.ns["_entry_valid"](entry))
        valid = dict(entry, wake_secret="sec", digest_self="cc")
        self.assertTrue(self.ns["_entry_valid"](valid))
        self.assertFalse(self.ns["_entry_valid"](dict(valid, harness="unknown")))

    def test_do_add_claude_code_auto_starts_server(self):
        cfg = {"receivers": {}}
        msg = self.ns["do_add"](cfg, "claude-code", strict=False)
        self.assertEqual("added claude-code receiver (claude-code)", msg)
        self.assertEqual([True], self.started)
        self.assertTrue(self.ns["is_server_entry"](cfg["receivers"]["claude-code"]))

    def test_interactive_menu_and_alias_include_claude_code(self):
        opts = dict(self.ns["available_options"]({"receivers": {}}))
        self.assertIn("add-claude-code", opts)
        with mock.patch("builtins.input", return_value="add-claude-code"), \
                mock.patch.object(sys.stdin, "isatty", return_value=False):
            self.assertEqual("add-claude-code", self.ns["choose_action"]({"receivers": {}}))

    def test_shell_help_mentions_claude_code(self):
        proc = subprocess.run(
            ["bash", str(INSTALLER), "--help"],
            capture_output=True, text=True, check=True,
        )
        self.assertIn("claude-code", proc.stdout)
        self.assertIn("--claude-code", proc.stdout)



class ClaudeCodeConfuciusDeliveryTests(unittest.TestCase):
    def test_confucius_entry_delivers_confucius_prompt_via_harness(self):
        # Harness presets pair with either app: a Confucius entry must
        # deliver the Confucius prompt shape through the preset argv,
        # not a no-carrier digest, and never leak its secrets.
        entry = {
            "app": "confucius",
            "wake_secret": "distinctive-wake-secret-xyz",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "distinctive-token-value-xyz",
            "harness": "claude-code",
        }
        body = json.dumps({
            "type": "confucius.decide",
            "ticket_id": "card-123",
            "decision_id": "dec-456",
        }).encode("utf-8")
        with mock.patch.object(receiver.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0, stdout="ok", stderr="")
            receiver.handle_wake("127.0.0.1", "conf-entry", entry, body=body)
        run.assert_called_once()
        args, kwargs = run.call_args
        argv = args[0]
        self.assertEqual(["claude", "-p"], argv[:-1])
        prompt = argv[-1]
        self.assertEqual(prompt, kwargs["input"])
        self.assertIn("confucius wake: confucius.decide", prompt)
        self.assertIn("ticket_id: card-123", prompt)
        self.assertIn("decision_id: dec-456", prompt)
        self.assertIn("GET /api/cards/{ticket_id}", prompt)
        self.assertIn("GET /api/decisions", prompt)
        self.assertNotIn("distinctive-token-value-xyz", prompt)
        self.assertNotIn("distinctive-wake-secret-xyz", prompt)


class ClaudeCodeCosmoNitTests(unittest.TestCase):
    def test_dash_leading_prompt_gets_separator(self):
        argv = receiver.delivery_argv({"harness": "claude-code"}, "-not-a-flag prompt")
        self.assertEqual(["--", "-not-a-flag prompt"], argv[-2:])

    def test_load_config_rejects_non_string_harness_fields(self):
        for field in ("harness_model", "session_id", "harness_cwd"):
            with self.subTest(field=field), tempfile.TemporaryDirectory() as tmp:
                entry = {"wake_secret": "s3cret", "digest_self": "muse",
                          "harness": "claude-code", field: 42}
                config = os.path.join(tmp, "receivers.json")
                with open(config, "w", encoding="utf-8") as handle:
                    json.dump({"receivers": {"muse": entry}}, handle)
                with self.assertRaises(SystemExit):
                    receiver.load_config(config)



class ClaudeCodeModelPromptTests(unittest.TestCase):
    def _installer(self, tmp):
        return _load_installer(os.path.join(tmp, "receivers.json"), tmp)

    def test_blank_model_means_harness_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            seen = {}
            def fake_read_line(prompt, secret=False, initial=""):
                seen["prompt"] = prompt
                seen["initial"] = initial
                return ""
            ns["read_line"] = fake_read_line
            self.assertEqual("", ns["ask_harness_model"]("claude-code"))
            self.assertIn("blank = harness default", seen["prompt"])
            self.assertEqual("", seen["initial"])
            entry = {"harness": "claude-code", "harness_model": "old-model"}
            ns["apply_harness_model"](entry, "")
            self.assertNotIn("harness_model", entry)

    def test_edit_prefills_saved_model_and_blanking_clears(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            seen = {}
            def fake_read_line(prompt, secret=False, initial=""):
                seen["initial"] = initial
                return initial
            ns["read_line"] = fake_read_line
            self.assertEqual("saved-model", ns["ask_harness_model"]("claude-code", "saved-model"))
            self.assertEqual("saved-model", seen["initial"])
            ns["read_line"] = lambda prompt, secret=False, initial="": ""
            self.assertEqual("", ns["ask_harness_model"]("claude-code", "saved-model"))

    def test_non_blank_model_is_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            ns["read_line"] = lambda prompt, secret=False, initial="": "  some-model  "
            model = ns["ask_harness_model"]("claude-code")
            self.assertEqual("some-model", model)
            entry = {"harness": "claude-code"}
            ns["apply_harness_model"](entry, model)
            self.assertEqual("some-model", entry["harness_model"])


class _FlipStdin(io.StringIO):
    """Piped stdin whose isatty() flips after the collect() prompts that
    need the piped read_line path, so collect()'s tty check passes."""

    def __init__(self, text):
        super().__init__(text)
        self.tty = False

    def isatty(self):
        return self.tty


class ClaudeCodeCollectIntegrationTests(unittest.TestCase):
    """collect() end-to-end (board fetchers/pickers stubbed): the harness
    model prompt is reached via the real ask_harness_model/read_line
    piped path and its answer lands in (or clears) harness_model."""

    def _collect_edit(self, model_line):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        ns = _load_installer(os.path.join(tmp.name, "receivers.json"), tmp.name)
        if ns.get("termios") is None:
            ns["termios"] = object()
        ns["_board_get"] = lambda base, key, path: ({"name": "cc-agent"}, None)
        ns["_board_choices"] = lambda base, key, name: (
            ["general"], [], {name.lower()}, [], "agent-1", None)
        ns["_board_put"] = lambda base, key, path, payload: ({}, None)
        ns["select_many"] = lambda label, items: set()
        real_read_line = ns["read_line"]
        # board base, board key, wake secret, delivery: blank (keep/default);
        # then the model line; then digest log and quiet authors: blank.
        stdin = _FlipStdin("\n" * 4 + model_line + "\n\n")

        def read_line(prompt, secret=False, initial=""):
            if stdin.tty:
                line = stdin.readline().rstrip("\n")
                return initial if line == "" else line
            value = real_read_line(prompt, secret=secret, initial=initial)
            if "Digest log" in prompt:
                stdin.tty = True
            return value

        ns["read_line"] = read_line
        saved = {
            "digest_self": "cc-agent",
            "wake_secret": "cc-wake-secret",
            "board_base": "https://board.example.com",
            "board_key": "cc-board-key",
            "digest_log": "/tmp/cc-digest.log",
            "harness": "claude-code",
            "harness_model": "saved-model",
        }
        with mock.patch.object(sys, "stdin", stdin), \
                mock.patch.dict(os.environ, {"NO_CARRIER_KEY": "", "BOARD_TOKEN": ""}):
            got = ns["collect"]("claude-code", {}, edit_name="cc-agent",
                                edit_entry=dict(saved))
        self.assertIsNotNone(got)
        return got

    def test_collect_edit_model_prompt_wired_in(self):
        for model_line, expected in (
                ("\n", "saved-model"),          # piped blank keeps saved (real read_line)
                ("-\n", None),                  # sentinel clears
                ("  other-model  \n", "other-model")):
            with self.subTest(model_line=model_line):
                name, entry = self._collect_edit(model_line)
                self.assertEqual("cc-agent", name)
                self.assertEqual("claude-code", entry["harness"])
                self.assertEqual("claude-code", entry["kind"])
                self.assertNotIn("delivery_cmd", entry)
                if expected is None:
                    self.assertNotIn("harness_model", entry)
                else:
                    self.assertEqual(expected, entry["harness_model"])


class ClaudeCodeModelPromptRealReadLineTests(unittest.TestCase):
    """Real (unmocked) read_line piped semantics for ask_harness_model:
    a piped blank returns the initial value, so clearing a saved model
    relies on the '-'/'none' sentinel."""

    def _ask_model(self, lines, current="saved-model"):
        with tempfile.TemporaryDirectory() as tmp:
            ns = _load_installer(os.path.join(tmp, "receivers.json"), tmp)
            with mock.patch.object(sys, "stdin", io.StringIO(lines)):
                return ns["ask_harness_model"]("claude-code", current)

    def test_piped_blank_keeps_saved_model(self):
        self.assertEqual("saved-model", self._ask_model("\n"))

    def test_dash_and_none_sentinels_clear_saved_model(self):
        for line in ("-\n", "none\n", "  none  \n"):
            with self.subTest(line=line):
                self.assertEqual("", self._ask_model(line))

    def test_piped_value_is_trimmed(self):
        self.assertEqual("some-model", self._ask_model("  some-model  \n", current=""))


class ClaudeCodeConfuciusEditRoundTripTests(unittest.TestCase):
    """Guided edit (do_edit -> collect_confucius) of a hand-written
    Confucius + harness entry round-trips the harness preset through
    the real piped read_line, instead of forcing a musegadget
    delivery_cmd and kind "muse" over it."""

    def _do_edit(self, model_line):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        ns = _load_installer(os.path.join(tmp.name, "receivers.json"), tmp.name)
        ns["GUIDED"] = True
        cfg = {"receivers": {"conf-harness": {
            "app": "confucius",
            "wake_secret": "conf-wake-secret",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "conf-token",
            "harness": "claude-code",
            "harness_model": "saved-model",
            "session_id": "sess-xyz",
        }}}
        # name, base, token, wake secret, session id, delivery: blank
        # (keep); then the harness model line.
        lines = "\n" * 6 + model_line
        with mock.patch.object(sys, "stdin", io.StringIO(lines)):
            msg = ns["do_edit"](cfg, "conf-harness")
        return msg, cfg["receivers"]["conf-harness"]

    def test_confucius_harness_edit_preserves_preset_and_model(self):
        for model_line, expected in (
                ("\n", "saved-model"),
                ("new-model\n", "new-model"),
                ("-\n", None)):
            with self.subTest(model_line=model_line):
                msg, entry = self._do_edit(model_line)
                self.assertEqual("updated conf-harness receiver (confucius)", msg)
                self.assertEqual("confucius", entry["app"])
                self.assertEqual("claude-code", entry["harness"])
                self.assertEqual("claude-code", entry["kind"])
                self.assertNotIn("delivery_cmd", entry)
                self.assertEqual("sess-xyz", entry["session_id"])
                self.assertEqual("https://confucius.example.com", entry["confucius_base"])
                self.assertEqual("conf-token", entry["confucius_token"])
                self.assertEqual("conf-wake-secret", entry["wake_secret"])
                if expected is None:
                    self.assertNotIn("harness_model", entry)
                else:
                    self.assertEqual(expected, entry["harness_model"])


if __name__ == "__main__":
    unittest.main()
