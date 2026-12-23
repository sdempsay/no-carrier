#!/usr/bin/env python3
"""Tests for the OpenCode harness preset in receiver.py and install-receiver.sh."""
import importlib.util
import json
import os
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


def _load_installer_embedded(config_path, dest_dir):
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


class OpenCodeDeliveryArgvTests(unittest.TestCase):
    def test_preset_argv_minimal(self):
        entry = {"harness": "opencode"}
        text = "wake digest: hello; $(whoami) 'quoted'"
        argv = receiver.delivery_argv(entry, text)
        self.assertEqual(["opencode", "run", text], argv)

    def test_preset_argv_with_model_and_session(self):
        entry = {
            "harness": "opencode",
            "harness_model": "anthropic/claude-sonnet-4-5",
            "session_id": "ses_abc123",
        }
        argv = receiver.delivery_argv(entry, "check board")
        self.assertEqual(
            [
                "opencode",
                "run",
                "--model",
                "anthropic/claude-sonnet-4-5",
                "--session",
                "ses_abc123",
                "check board",
            ],
            argv,
        )

    def test_explicit_delivery_cmd_wins_over_harness(self):
        entry = {
            "harness": "opencode",
            "harness_model": "anthropic/claude-sonnet-4-5",
            "session_id": "ses_abc123",
            "delivery_cmd": "custom-bin --sid {session_id} {text}",
        }
        argv = receiver.delivery_argv(entry, "nudge body")
        self.assertEqual(["custom-bin", "--sid", "ses_abc123", "nudge body"], argv)

    def test_malformed_delivery_cmd_returns_none_even_with_harness(self):
        entry = {"harness": "opencode", "delivery_cmd": "custom-bin 'unterminated"}
        self.assertIsNone(receiver.delivery_argv(entry, "hello"))

    def test_no_delivery_and_no_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({}, "hello"))
        self.assertIsNone(receiver.delivery_argv({"delivery_cmd": ""}, "hello"))

    def test_unknown_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({"harness": "nonexistent"}, "hello"))


class OpenCodeConfigTests(unittest.TestCase):
    def write_config(self, receivers):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = os.path.join(tmp.name, "receivers.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"receivers": receivers}, handle)
        return path

    def board_entry(self, **overrides):
        base = {
            "wake_secret": "board-secret",
            "digest_self": "coder",
            "harness": "opencode",
        }
        base.update(overrides)
        return base

    def confucius_entry(self, **overrides):
        base = {
            "app": "confucius",
            "wake_secret": "confucius-secret",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "tok",
            "harness": "opencode",
        }
        base.update(overrides)
        return base

    def test_harness_entry_loads_without_delivery_cmd_for_both_apps(self):
        entries = receiver.load_config(self.write_config({
            "coder": self.board_entry(harness_model="openai/gpt-5", harness_cwd="/tmp"),
            "confucius": self.confucius_entry(),
        }))
        self.assertEqual("opencode", entries["coder"]["harness"])
        self.assertNotIn("delivery_cmd", entries["coder"])
        self.assertEqual("opencode", entries["confucius"]["harness"])
        self.assertNotIn("delivery_cmd", entries["confucius"])

    def test_unknown_harness_rejected_by_load_config(self):
        with self.assertRaises(SystemExit) as raised:
            receiver.load_config(self.write_config({
                "coder": self.board_entry(harness="unknown-cli"),
            }))
        self.assertIn("unknown harness", str(raised.exception))

    def test_no_harness_still_requires_delivery_cmd(self):
        no_carrier = {"wake_secret": "s1", "digest_self": "coder"}
        confucius = {
            "app": "confucius",
            "wake_secret": "s2",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "tok",
        }
        for label, entry in (("no-carrier", no_carrier), ("confucius", confucius)):
            with self.subTest(app=label), self.assertRaises(SystemExit):
                receiver.load_config(self.write_config({"e": entry}))

    def test_harness_fields_must_be_strings(self):
        for field, bad in (
            ("harness", 123),
            ("harness", ["opencode"]),
            ("harness_model", 42),
            ("harness_model", ["m"]),
            ("harness_cwd", {"path": "/tmp"}),
        ):
            with self.subTest(field=field, bad=bad):
                entry = self.board_entry(**{field: bad})
                with self.assertRaises(SystemExit):
                    receiver.load_config(self.write_config({"coder": entry}))


class OpenCodeSendNudgeTests(unittest.TestCase):
    def test_send_nudge_uses_preset_argv_and_cwd(self):
        entry = {
            "harness": "opencode",
            "harness_model": "anthropic/claude-sonnet-4-5",
            "session_id": "ses_42",
            "harness_cwd": "/tmp/project",
        }
        with mock.patch.object(receiver.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0, stdout="ok", stderr="")
            receiver.send_nudge(entry, "wake prompt")
        run.assert_called_once()
        self.assertEqual(
            [
                "opencode",
                "run",
                "--model",
                "anthropic/claude-sonnet-4-5",
                "--session",
                "ses_42",
                "wake prompt",
            ],
            run.call_args.args[0],
        )
        self.assertEqual("wake prompt", run.call_args.kwargs["input"])
        self.assertEqual("/tmp/project", run.call_args.kwargs["cwd"])

    def test_send_nudge_without_harness_cwd_passes_none(self):
        entry = {"harness": "opencode"}
        with mock.patch.object(receiver.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0, stdout="", stderr="")
            receiver.send_nudge(entry, "wake prompt")
        self.assertIsNone(run.call_args.kwargs["cwd"])

    def test_send_nudge_with_no_delivery_or_harness_skips_subprocess(self):
        with mock.patch.object(receiver.subprocess, "run") as run:
            receiver.send_nudge({}, "wake prompt")
        run.assert_not_called()


class OpenCodeInstallerTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.config_path = os.path.join(self._tmp.name, "receivers.json")
        self.dest_dir = os.path.join(self._tmp.name, "bin")
        os.makedirs(self.dest_dir)
        self.source_path = os.path.join(self._tmp.name, "receiver-src.py")
        Path(self.source_path).write_text("#!/usr/bin/env python3\n", encoding="utf-8")
        self.ns = _load_installer_embedded(self.config_path, self.dest_dir)
        self.ns["PATH"] = self.config_path
        self.ns["BIN_PATH"] = os.path.join(self.dest_dir, "no-carrier-receiver.py")
        self.ns["GUIDED"] = False
        self.ns["server_running"] = lambda: False
        self.started = []
        self.ns["do_start_receiver"] = lambda: self.started.append(True)
        patcher = mock.patch.dict(os.environ, {"RECEIVER_SOURCE": self.source_path})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_installer_opencode_defaults_validity_and_autostart(self):
        self.assertEqual("", self.ns["default_delivery"]("opencode"))
        self.assertTrue(self.ns["_entry_valid"]({
            "kind": "opencode",
            "harness": "opencode",
            "wake_secret": "s1",
            "digest_self": "coder",
        }))
        self.assertFalse(self.ns["_entry_valid"]({
            "kind": "opencode",
            "harness": "unknown",
            "wake_secret": "s1",
            "digest_self": "coder",
        }))
        cfg = {"receivers": {}}
        result = self.ns["do_add"](cfg, "opencode", strict=False)
        self.assertEqual("added opencode receiver (opencode)", result)
        self.assertEqual("opencode", cfg["receivers"]["opencode"]["harness"])
        # Harness entries omit delivery_cmd entirely (preset supplies argv),
        # matching the claude-code harness installer behavior.
        self.assertNotIn("delivery_cmd", cfg["receivers"]["opencode"])
        self.assertEqual([True], self.started)
        option_ids = [opt[0] for opt in self.ns["available_options"](cfg)]
        self.assertIn("add-opencode", option_ids)



class OpenCodeConfuciusDeliveryTests(unittest.TestCase):
    def test_confucius_entry_delivers_confucius_prompt_via_harness(self):
        # Harness presets pair with either app: a Confucius entry must
        # deliver the Confucius prompt shape through the preset argv,
        # not a no-carrier digest, and never leak its secrets.
        entry = {
            "app": "confucius",
            "wake_secret": "distinctive-wake-secret-xyz",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "distinctive-token-value-xyz",
            "harness": "opencode",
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
        self.assertEqual(["opencode", "run"], argv[:-1])
        prompt = argv[-1]
        self.assertEqual(prompt, kwargs["input"])
        self.assertIn("confucius wake: confucius.decide", prompt)
        self.assertIn("ticket_id: card-123", prompt)
        self.assertIn("decision_id: dec-456", prompt)
        self.assertIn("GET /api/cards/{ticket_id}", prompt)
        self.assertIn("GET /api/decisions", prompt)
        self.assertNotIn("distinctive-token-value-xyz", prompt)
        self.assertNotIn("distinctive-wake-secret-xyz", prompt)


class OpenCodeCosmoNitTests(unittest.TestCase):
    def test_dash_leading_prompt_gets_separator(self):
        argv = receiver.delivery_argv({"harness": "opencode"}, "-not-a-flag prompt")
        self.assertEqual(["--", "-not-a-flag prompt"], argv[-2:])

    def test_load_config_rejects_non_string_harness_fields(self):
        for field in ("harness_model", "session_id", "harness_cwd"):
            with self.subTest(field=field), tempfile.TemporaryDirectory() as tmp:
                entry = {"wake_secret": "s3cret", "digest_self": "muse",
                          "harness": "opencode", field: 42}
                config = os.path.join(tmp, "receivers.json")
                with open(config, "w", encoding="utf-8") as handle:
                    json.dump({"receivers": {"muse": entry}}, handle)
                with self.assertRaises(SystemExit):
                    receiver.load_config(config)



class OpenCodeModelPromptTests(unittest.TestCase):
    def _installer(self, tmp):
        return _load_installer_embedded(os.path.join(tmp, "receivers.json"), tmp)

    def test_blank_model_means_harness_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            seen = {}
            def fake_read_line(prompt, secret=False, initial=""):
                seen["prompt"] = prompt
                seen["initial"] = initial
                return ""
            ns["read_line"] = fake_read_line
            self.assertEqual("", ns["ask_harness_model"]("opencode"))
            self.assertIn("blank = harness default", seen["prompt"])
            self.assertEqual("", seen["initial"])
            entry = {"harness": "opencode", "harness_model": "old-model"}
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
            self.assertEqual("saved-model", ns["ask_harness_model"]("opencode", "saved-model"))
            self.assertEqual("saved-model", seen["initial"])
            ns["read_line"] = lambda prompt, secret=False, initial="": ""
            self.assertEqual("", ns["ask_harness_model"]("opencode", "saved-model"))

    def test_non_blank_model_is_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            ns["read_line"] = lambda prompt, secret=False, initial="": "  some-model  "
            model = ns["ask_harness_model"]("opencode")
            self.assertEqual("some-model", model)
            entry = {"harness": "opencode"}
            ns["apply_harness_model"](entry, model)
            self.assertEqual("some-model", entry["harness_model"])


if __name__ == "__main__":
    unittest.main()
