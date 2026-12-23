#!/usr/bin/env python3
"""Tests for the installer logic embedded in install-receiver.sh.

The installer's Python program lives in a heredoc inside the shell
script; these tests extract it (without its main() trailer), exec it
into a namespace, and exercise individual functions with temp paths.
That covers the embedded edit-prefill normalization, the piped-add
placeholder refusal, and the add-path bin deferral without running
the shell sync (launchd/systemd/cron) on the test host.
"""
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).parents[1]
INSTALLER = SCRIPTS / "install-receiver.sh"


def extract_embedded():
    text = INSTALLER.read_text(encoding="utf-8")
    start = text.index("<<'PY'\n") + len("<<'PY'\n")
    end = text.index("\nPY\n", start)
    source = text[start:end]
    trailer = source.index("\ntry:\n    _rc = main()")
    return source[:trailer] + "\n"


def load_embedded(config_path, dest_dir):
    """Exec the embedded installer program into a fresh namespace."""
    namespace = {"__name__": "installer_embedded", "__file__": str(INSTALLER)}
    argv = ["install-receiver.py", config_path]
    env = {"INSTALLER_GUIDED": "0", "RECEIVER_DEST_DIR": dest_dir}
    with mock.patch.object(sys, "argv", argv), mock.patch.dict(os.environ, env):
        exec(compile(extract_embedded(), str(INSTALLER), "exec"), namespace)
    return namespace


VALID_ENTRY = {
    "kind": "muse",
    "wake_secret": "s3cret",
    "digest_self": "muse",
    "delivery_cmd": "/bin/true {text}",
}


class InstallerTestCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.config_path = os.path.join(self._tmp.name, "receivers.json")
        self.dest_dir = os.path.join(self._tmp.name, "bin")
        os.makedirs(self.dest_dir)
        self.bin_path = os.path.join(self.dest_dir, "no-carrier-receiver.py")
        self.source_path = os.path.join(self._tmp.name, "receiver-src.py")
        Path(self.source_path).write_text("#!/usr/bin/env python3\n# bin\n", encoding="utf-8")
        self.ns = load_embedded(self.config_path, self.dest_dir)
        self.ns["PATH"] = self.config_path
        self.ns["BIN_PATH"] = self.bin_path
        self.ns["GUIDED"] = False
        # Deterministic server state (no launchctl/systemctl probing).
        self.ns["server_running"] = lambda: False
        # Never spawn a real receiver (or touch the host pid/log) in tests.
        self.started = []
        self.ns["do_start_receiver"] = lambda: self.started.append(True)
        patcher = mock.patch.dict(os.environ, {"RECEIVER_SOURCE": self.source_path})
        patcher.start()
        self.addCleanup(patcher.stop)

    def write_config(self, cfg):
        Path(self.config_path).write_text(json.dumps(cfg), encoding="utf-8")


class SavedTierListsTests(InstallerTestCase):
    def saved(self, current):
        return self.ns["_saved_tier_lists"](current)

    def test_string_tiers_are_split_not_iterated_char_by_char(self):
        deferred, quiet = self.saved({
            "digest_deferred_channels": "justin, ansible-v3",
            "digest_quiet_authors": "heed:peyton, x:y",
        })
        self.assertEqual(["justin", "ansible-v3"], deferred)
        self.assertEqual(["heed:peyton", "x:y"], quiet)

    def test_list_and_dict_tiers_pass_through(self):
        deferred, quiet = self.saved({
            "digest_deferred_channels": ["justin", {"channel": "heed"}],
            "digest_quiet_authors": [{"channel": "heed", "author": "peyton"}, "x:y"],
        })
        self.assertEqual(["justin", "heed"], deferred)
        self.assertEqual(["heed:peyton", "x:y"], quiet)

    def test_non_list_non_string_tiers_are_ignored(self):
        # Hand-edited scalars (e.g. an int) must not raise TypeError
        # when iterated; they are neither list nor string, so ignore.
        for bad in (123, 4.5, True, {"channel": "heed"}):
            with self.subTest(bad=bad):
                self.assertEqual(([], []), self.saved({
                    "digest_deferred_channels": bad,
                    "digest_quiet_authors": bad,
                }))

    def test_incomplete_quiet_dicts_are_dropped(self):
        _, quiet = self.saved({
            "digest_quiet_authors": [
                {"channel": "c"},
                {"author": "a"},
                {},
                {"channel": "c", "author": ""},
                {"channel": " ", "author": "a"},
                {"channel": "c", "author": 123},
                {"channel": 123, "author": "a"},
                {"channel": " heed ", "author": " peyton "},
            ],
        })
        self.assertEqual(["heed:peyton"], quiet)

    def test_absent_and_off_tiers_are_empty(self):
        self.assertEqual(([], []), self.saved({}))
        self.assertEqual(([], []), self.saved({
            "digest_deferred_channels": "off",
            "digest_quiet_authors": "none",
        }))


class EntryValidTests(InstallerTestCase):
    def test_valid_entry(self):
        self.assertTrue(self.ns["_entry_valid"](VALID_ENTRY))

    def test_placeholder_and_malformed_entries_are_invalid(self):
        placeholder = dict(VALID_ENTRY, digest_self="")
        self.assertFalse(self.ns["_entry_valid"](placeholder))
        self.assertFalse(self.ns["_entry_valid"](dict(VALID_ENTRY, wake_secret=123)))
        self.assertFalse(self.ns["_entry_valid"]({"digest_self": "muse"}))
        self.assertFalse(self.ns["_entry_valid"]("muse"))

    def test_session_id_placeholder_requires_session_id(self):
        # Mirrors load_config's {session_id} rule for hand-edited entries:
        # a delivery_cmd using the placeholder is valid for either app only
        # with a non-empty session_id; without the placeholder none is needed.
        entries = [
            dict(VALID_ENTRY, delivery_cmd="/bin/true --session-id {session_id} {text}"),
            {"app": "confucius", "kind": "muse", "wake_secret": "s",
             "delivery_cmd": "/bin/true --session-id {session_id} {text}",
             "confucius_base": "https://confucius.example.com",
             "confucius_token": "tok"},
        ]
        for entry in entries:
            with self.subTest(app=entry.get("app", "no-carrier")):
                self.assertFalse(self.ns["_entry_valid"](entry))
                self.assertFalse(self.ns["_entry_valid"](dict(entry, session_id="")))
                self.assertFalse(self.ns["_entry_valid"](dict(entry, session_id=123)))
                self.assertTrue(self.ns["_entry_valid"](dict(entry, session_id="sess-1")))


class PipedAddTests(InstallerTestCase):
    def test_piped_add_refused_beside_valid_entry(self):
        cfg = {"receivers": {"muse": dict(VALID_ENTRY)}}
        self.write_config(cfg)
        before = Path(self.config_path).read_text(encoding="utf-8")
        result = self.ns["do_add"]({"receivers": {"muse": dict(VALID_ENTRY)}}, "nanobot", strict=False)
        self.assertIsNone(result)
        self.assertEqual(before, Path(self.config_path).read_text(encoding="utf-8"))

    def test_piped_add_strict_refusal_exits_1(self):
        self.write_config({"receivers": {"muse": dict(VALID_ENTRY)}})
        with self.assertRaises(SystemExit) as caught:
            self.ns["do_add"]({"receivers": {"muse": dict(VALID_ENTRY)}}, "nanobot", strict=True)
        self.assertEqual(1, caught.exception.code)

    def test_first_piped_add_still_scaffolds_placeholder(self):
        cfg = {"receivers": {}}
        result = self.ns["do_add"](cfg, "nanobot", strict=False)
        self.assertEqual("added nanobot receiver (nanobot)", result)
        self.assertEqual("", cfg["receivers"]["nanobot"]["digest_self"])
        saved = json.loads(Path(self.config_path).read_text(encoding="utf-8"))
        self.assertIn("nanobot", saved["receivers"])
        # No server running: the bin is installed immediately on add.
        self.assertTrue(Path(self.bin_path).exists())

    def test_confucius_entry_validity_is_app_aware(self):
        entry = {"app": "confucius", "kind": "muse", "wake_secret": "s",
                 "delivery_cmd": "/bin/true {text}",
                 "confucius_base": "https://confucius.example.com",
                 "confucius_token": "tok"}
        self.assertTrue(self.ns["_entry_valid"](entry))
        self.assertFalse(self.ns["_entry_valid"](dict(entry, confucius_token="")))
        self.assertEqual("no-carrier", self.ns["app_of"](VALID_ENTRY))
        self.assertEqual("confucius", self.ns["app_of"](entry))

    def test_piped_add_confucius_scaffolds_own_session(self):
        cfg = {"receivers": {}}
        with mock.patch.dict(os.environ, {"CONFUCIUS_WAKE_SECRET": "wake-s",
                                          "CONFUCIUS_TOKEN": "tok",
                                          "CONFUCIUS_BASE": "https://confucius.example.com"}):
            result = self.ns["do_add"](cfg, "confucius", strict=False)
        self.assertEqual("added confucius receiver (confucius)", result)
        entry = cfg["receivers"]["confucius"]
        self.assertEqual("confucius", entry["app"])
        self.assertEqual("muse", entry["kind"])
        self.assertIn("{session_id}", entry["delivery_cmd"])
        # Its own thread, not the shared board side chat.
        self.assertTrue(entry["session_id"])
        self.assertNotEqual("046bc2f9-8b21-43c2-a848-0dd26af56594", entry["session_id"])
        self.assertTrue(self.ns["_entry_valid"](entry))
        # Confucius (a muse-kind entry) auto-starts the server on add,
        # via the stub: no real process was spawned.
        self.assertEqual([True], self.started)

    def test_piped_add_confucius_accepted_beside_valid_entry_when_fully_configured(self):
        # The validity gate runs on the generated entry, so a fully
        # env-configured confucius entry is accepted beside a valid entry.
        cfg = {"receivers": {"muse": dict(VALID_ENTRY)}}
        self.write_config(cfg)
        with mock.patch.dict(os.environ, {"CONFUCIUS_WAKE_SECRET": "confucius-wake",
                                          "CONFUCIUS_TOKEN": "tok",
                                          "CONFUCIUS_BASE": "https://confucius.example.com"}):
            result = self.ns["do_add"](cfg, "confucius", strict=False)
        self.assertEqual("added confucius receiver (confucius)", result)
        self.assertEqual({"muse", "confucius"}, set(cfg["receivers"]))
        entry = cfg["receivers"]["confucius"]
        self.assertTrue(self.ns["_entry_valid"](entry))
        self.assertTrue(entry["session_id"])
        saved = json.loads(Path(self.config_path).read_text(encoding="utf-8"))
        self.assertEqual({"muse", "confucius"}, set(saved["receivers"]))
        # Auto-start goes through the stub: no real receiver was spawned.
        self.assertEqual([True], self.started)

    def test_piped_add_incomplete_confucius_refused_beside_valid_entry(self):
        # An env-incomplete confucius placeholder (no token) would invalidate
        # the whole table on reload, so it is refused beside a valid entry
        # and nothing is saved.
        cfg = {"receivers": {"muse": dict(VALID_ENTRY)}}
        self.write_config(cfg)
        before = Path(self.config_path).read_text(encoding="utf-8")
        with mock.patch.dict(os.environ, {"CONFUCIUS_WAKE_SECRET": "confucius-wake",
                                          "CONFUCIUS_TOKEN": ""}):
            result = self.ns["do_add"](cfg, "confucius", strict=False)
        self.assertIsNone(result)
        self.assertEqual({"muse"}, set(cfg["receivers"]))
        self.assertEqual(before, Path(self.config_path).read_text(encoding="utf-8"))
        self.assertEqual([], self.started)

    def test_add_defers_bin_install_while_server_running(self):
        # Replacing the bin under a running server would hide the change
        # from the exit-time sync's bin_changed restart detection.
        self.ns["server_running"] = lambda: True
        result = self.ns["do_add"]({"receivers": {}}, "nanobot", strict=False)
        self.assertEqual("added nanobot receiver (nanobot)", result)
        self.assertFalse(Path(self.bin_path).exists())


if __name__ == "__main__":
    unittest.main()
