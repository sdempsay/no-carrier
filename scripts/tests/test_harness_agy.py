#!/usr/bin/env python3
"""Tests for AGY (Antigravity) CLI harness delivery integration."""
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).parents[1]
INSTALLER = SCRIPTS / "install-receiver.sh"
sys.path.insert(0, str(SCRIPTS))


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


receiver = _load("receiver", "receiver.py")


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


class AgyDeliveryArgvTests(unittest.TestCase):
    def test_preset_argv_minimal(self):
        entry = {"harness": "agy"}
        self.assertEqual(
            ["agy", "--print", "wake digest: hello"],
            receiver.delivery_argv(entry, "wake digest: hello"),
        )

    def test_preset_argv_model_and_session(self):
        entry = {
            "harness": "agy",
            "harness_model": "gemini-2.5-pro",
            "session_id": "conv-1234-5678",
        }
        self.assertEqual(
            [
                "agy",
                "--print",
                "--model",
                "gemini-2.5-pro",
                "--conversation",
                "conv-1234-5678",
                "hello; $(world)",
            ],
            receiver.delivery_argv(entry, "hello; $(world)"),
        )

    def test_preset_argv_preserves_single_tokens_without_shell_splitting(self):
        entry = {
            "harness": "agy",
            "harness_model": "model with spaces; rm -rf /",
            "session_id": "sess id with 'quotes'",
        }
        argv = receiver.delivery_argv(entry, "line1\nline2 'quoted'")
        self.assertEqual(
            [
                "agy",
                "--print",
                "--model",
                "model with spaces; rm -rf /",
                "--conversation",
                "sess id with 'quotes'",
                "line1\nline2 'quoted'",
            ],
            argv,
        )

    def test_explicit_delivery_cmd_wins_over_harness(self):
        entry = {
            "harness": "agy",
            "harness_model": "gemini-2.5-pro",
            "session_id": "conv-9",
            "delivery_cmd": "/usr/local/bin/custom --sid {session_id} --msg {text}",
        }
        self.assertEqual(
            ["/usr/local/bin/custom", "--sid", "conv-9", "--msg", "ping"],
            receiver.delivery_argv(entry, "ping"),
        )

    def test_malformed_delivery_cmd_returns_none(self):
        entry = {"harness": "agy", "delivery_cmd": "echo 'unclosed"}
        self.assertIsNone(receiver.delivery_argv(entry, "ping"))

    def test_no_delivery_and_no_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({}, "ping"))
        self.assertIsNone(receiver.delivery_argv({"delivery_cmd": ""}, "ping"))

    def test_unknown_harness_returns_none(self):
        self.assertIsNone(receiver.delivery_argv({"harness": "unknown-cli"}, "ping"))
        self.assertIsNone(receiver.delivery_argv({"harness": ["agy"]}, "ping"))


class AgyLoadConfigTests(unittest.TestCase):
    def write_config(self, receivers):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = os.path.join(tmp.name, "receivers.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"receivers": receivers}, handle)
        return path

    def base_entry(self, **overrides):
        entry = {
            "wake_secret": "agy-secret",
            "digest_self": "agy-agent",
            "harness": "agy",
        }
        entry.update(overrides)
        return entry

    def test_harness_entry_loads_without_delivery_cmd(self):
        path = self.write_config({
            "agy-board": self.base_entry(harness_model="gemini-2.5-pro", harness_cwd="/tmp"),
            "agy-confucius": {
                "app": "confucius",
                "wake_secret": "conf-secret",
                "confucius_base": "https://confucius.example.com",
                "confucius_token": "tok",
                "harness": "agy",
                "session_id": "conv-1",
            },
        })
        entries = receiver.load_config(path)
        self.assertEqual("agy", entries["agy-board"]["harness"])
        self.assertNotIn("delivery_cmd", entries["agy-board"])
        self.assertEqual("agy", entries["agy-confucius"]["harness"])
        self.assertNotIn("delivery_cmd", entries["agy-confucius"])

    def test_no_harness_still_requires_delivery_cmd(self):
        for name, entry in (
            ("board", {"wake_secret": "s1", "digest_self": "muse"}),
            ("confucius", {
                "app": "confucius",
                "wake_secret": "s2",
                "confucius_base": "https://confucius.example.com",
                "confucius_token": "tok",
            }),
        ):
            with self.subTest(name=name), self.assertRaises(SystemExit):
                receiver.load_config(self.write_config({name: entry}))

    def test_load_config_rejects_unknown_harness(self):
        path = self.write_config({"bad": self.base_entry(harness="nope")})
        with self.assertRaises(SystemExit) as raised:
            receiver.load_config(path)
        self.assertIn("unknown harness", str(raised.exception))

    def test_load_config_rejects_non_string_harness_fields(self):
        for field, bad in (
            ("harness", 123),
            ("harness", ["agy"]),
            ("harness_model", 42),
            ("harness_model", ["pro"]),
            ("harness_cwd", 99),
            ("harness_cwd", {"path": "/tmp"}),
        ):
            with self.subTest(field=field, bad=bad):
                path = self.write_config({"agy": self.base_entry(**{field: bad})})
                with self.assertRaises(SystemExit):
                    receiver.load_config(path)


class AgySendNudgeTests(unittest.TestCase):
    def test_send_nudge_uses_preset_argv_and_cwd(self):
        entry = {
            "harness": "agy",
            "harness_model": "gemini-2.5-pro",
            "session_id": "conv-42",
            "harness_cwd": "/var/tmp/work",
        }
        with mock.patch.object(receiver.subprocess, "run") as run_mock:
            run_mock.return_value = mock.Mock(returncode=0, stdout="ok", stderr="")
            receiver.send_nudge(entry, "check the board")
        run_mock.assert_called_once()
        args, kwargs = run_mock.call_args
        self.assertEqual(
            ["agy", "--print", "--model", "gemini-2.5-pro", "--conversation", "conv-42", "check the board"],
            args[0],
        )
        self.assertEqual("check the board", kwargs["input"])
        self.assertEqual("/var/tmp/work", kwargs["cwd"])

    def test_send_nudge_defaults_cwd_to_none(self):
        entry = {"harness": "agy"}
        with mock.patch.object(receiver.subprocess, "run") as run_mock:
            run_mock.return_value = mock.Mock(returncode=0, stdout="", stderr="")
            receiver.send_nudge(entry, "hello")
        self.assertIsNone(run_mock.call_args.kwargs["cwd"])

    def test_send_nudge_unknown_harness_warns_and_does_not_run(self):
        with mock.patch.object(receiver.subprocess, "run") as run_mock:
            receiver.send_nudge({"harness": "bogus"}, "hello")
        run_mock.assert_not_called()


class AgyInstallerTests(unittest.TestCase):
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
        self.stopped = []
        self.ns["do_start_receiver"] = lambda: self.started.append(True)
        self.ns["stop_server"] = lambda: self.stopped.append(True)
        patcher = mock.patch.dict(os.environ, {"RECEIVER_SOURCE": self.source_path})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_harness_kinds_and_default_delivery(self):
        self.assertIn("agy", self.ns["HARNESS_KINDS"])
        self.assertEqual("", self.ns["default_delivery"]("agy"))

    def test_entry_valid_accepts_harness_without_delivery_cmd(self):
        valid = {"kind": "agy", "harness": "agy", "wake_secret": "s", "digest_self": "agent"}
        self.assertTrue(self.ns["_entry_valid"](valid))
        self.assertFalse(self.ns["_entry_valid"](dict(valid, digest_self="")))
        self.assertFalse(self.ns["_entry_valid"](dict(valid, harness="unknown")))

    def test_placeholder_and_do_add_auto_starts_server(self):
        cfg = {"receivers": {}}
        result = self.ns["do_add"](cfg, "agy", strict=False)
        self.assertEqual("added agy receiver (agy)", result)
        entry = cfg["receivers"]["agy"]
        self.assertEqual("agy", entry["kind"])
        self.assertEqual("agy", entry["harness"])
        self.assertNotIn("delivery_cmd", entry)
        self.assertEqual([True], self.started)

    def test_do_remove_keeps_server_running_while_agy_remains(self):
        cfg = {
            "receivers": {
                "muse": {"kind": "muse", "wake_secret": "s1", "digest_self": "muse", "delivery_cmd": "/bin/true {text}"},
                "agy": {"kind": "agy", "harness": "agy", "wake_secret": "s2", "digest_self": "agy"},
            }
        }
        self.ns["do_remove"](cfg, "muse", strict=False)
        self.assertEqual([], self.stopped)
        self.ns["do_remove"](cfg, "agy", strict=False)
        self.assertEqual([True], self.stopped)

    def test_installer_help_lists_agy(self):
        proc = subprocess.run(["bash", str(INSTALLER), "--help"], capture_output=True, text=True, check=True)
        self.assertIn("--agy", proc.stdout)
        self.assertIn("agy", proc.stdout)

    def test_installer_available_options_includes_add_agy(self):
        opts = [value for value, _label in self.ns["available_options"]({"receivers": {}})]
        self.assertIn("add-agy", opts)



class AgyConfuciusDeliveryTests(unittest.TestCase):
    def test_confucius_entry_delivers_confucius_prompt_via_harness(self):
        # Harness presets pair with either app: a Confucius entry must
        # deliver the Confucius prompt shape through the preset argv,
        # not a no-carrier digest, and never leak its secrets.
        entry = {
            "app": "confucius",
            "wake_secret": "distinctive-wake-secret-xyz",
            "confucius_base": "https://confucius.example.com",
            "confucius_token": "distinctive-token-value-xyz",
            "harness": "agy",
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
        self.assertEqual(["agy", "--print"], argv[:-1])
        prompt = argv[-1]
        self.assertEqual(prompt, kwargs["input"])
        self.assertIn("confucius wake: confucius.decide", prompt)
        self.assertIn("ticket_id: card-123", prompt)
        self.assertIn("decision_id: dec-456", prompt)
        self.assertIn("GET /api/cards/{ticket_id}", prompt)
        self.assertIn("GET /api/decisions", prompt)
        self.assertNotIn("distinctive-token-value-xyz", prompt)
        self.assertNotIn("distinctive-wake-secret-xyz", prompt)


class AgyCosmoNitTests(unittest.TestCase):
    def test_dash_leading_prompt_gets_separator(self):
        argv = receiver.delivery_argv({"harness": "agy"}, "-not-a-flag prompt")
        self.assertEqual(["--", "-not-a-flag prompt"], argv[-2:])

    def test_load_config_rejects_non_string_harness_fields(self):
        for field in ("harness_model", "session_id", "harness_cwd"):
            with self.subTest(field=field), tempfile.TemporaryDirectory() as tmp:
                entry = {"wake_secret": "s3cret", "digest_self": "muse",
                          "harness": "agy", field: 42}
                config = os.path.join(tmp, "receivers.json")
                with open(config, "w", encoding="utf-8") as handle:
                    json.dump({"receivers": {"muse": entry}}, handle)
                with self.assertRaises(SystemExit):
                    receiver.load_config(config)



class AgyModelPromptTests(unittest.TestCase):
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
            self.assertEqual("", ns["ask_harness_model"]("agy"))
            self.assertIn("blank = harness default", seen["prompt"])
            self.assertEqual("", seen["initial"])
            entry = {"harness": "agy", "harness_model": "old-model"}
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
            self.assertEqual("saved-model", ns["ask_harness_model"]("agy", "saved-model"))
            self.assertEqual("saved-model", seen["initial"])
            ns["read_line"] = lambda prompt, secret=False, initial="": ""
            self.assertEqual("", ns["ask_harness_model"]("agy", "saved-model"))

    def test_non_blank_model_is_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            ns = self._installer(tmp)
            ns["read_line"] = lambda prompt, secret=False, initial="": "  some-model  "
            model = ns["ask_harness_model"]("agy")
            self.assertEqual("some-model", model)
            entry = {"harness": "agy"}
            ns["apply_harness_model"](entry, model)
            self.assertEqual("some-model", entry["harness_model"])


if __name__ == "__main__":
    unittest.main()
