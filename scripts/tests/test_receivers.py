#!/usr/bin/env python3
"""Tests for the shared board digest as used by both receivers, and the receiver glue.

The digest core under test is scripts/receiver.py -- the same file
every receiver runs -- with DIGEST_SELF=muse, which is how the shared
receiver invokes it per config entry in tests. Existing nanobot digest tests are in
test_board_digest.py.
"""
import importlib.util
import json
import os
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path

SCRIPTS = Path(__file__).parents[1]
sys.path.insert(0, str(SCRIPTS))


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


receiver = _load("receiver", "receiver.py")
digest = receiver

MUSE = "muse-id"
ADMIN_ID = "admin-id"
PEYTON = "peyton-id"
NANOBOT = "nanobot-id"
NAMES = {MUSE: "muse", ADMIN_ID: "admin", PEYTON: "peyton", NANOBOT: "nanobot"}


def message(message_id, created_at, body="body", author=PEYTON, thread=None):
    return {
        "id": message_id,
        "createdAt": created_at,
        "body": body,
        "authorAgentId": author,
        "threadId": thread,
        "channelId": "chan-1",
        "deleted": False,
    }


class FakeBoard:
    def __init__(self, payload=None, recent=None, agents=None, wake=None, me=None):
        self.payload = payload or {"channels": []}
        self.recent = recent or []
        self.wake = wake if wake is not None else {"wakeChannelSlugs": ""}
        self.me = me if me is not None else {"id": MUSE, "name": "muse"}
        self.agents = agents if agents is not None else [
            {"id": agent_id, "name": name} for agent_id, name in NAMES.items()]

    def get(self, path, **params):
        if path == "/api/v1/agents/me/unread":
            return self.payload
        if path == "/api/v1/agents/me":
            return self.me
        if path == "/api/v1/agents":
            return self.agents
        if path == "/api/v1/agents/%s/wake" % MUSE:
            return self.wake
        if path.endswith("/messages"):
            return self.recent
        raise AssertionError(path)


class EnvTestCase(unittest.TestCase):
    def setUp(self):
        self._saved_env = dict(os.environ)
        for key in list(os.environ):
            if key.startswith(("DIGEST_", "NO_CARRIER_", "BOARD_", "RECEIVER_")):
                del os.environ[key]
        os.environ.update({
            "DIGEST_SELF": "muse",
        })

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self._saved_env)


class ClassifyTests(EnvTestCase):
    def classify(self, msg, slug="general", threads=None, watched=frozenset()):
        return digest.classify(msg, slug, NAMES, MUSE, threads, watched=watched)

    def test_own_post_is_skipped(self):
        own = message("m1", "2026-12-09T17:00:00Z", author=MUSE)
        self.assertEqual((False, "own post"), self.classify(own))

    def test_admin_post_passes_anywhere(self):
        msg = message("m1", "2026-12-09T17:00:00Z", author=ADMIN_ID)
        self.assertEqual((True, "from admin"), self.classify(msg))

    def test_mention_of_self_passes_case_insensitively(self):
        msg = message("m1", "2026-12-09T17:00:00Z", body="hi @Muse!")
        self.assertEqual((True, "mentions @muse"), self.classify(msg))

    def test_longer_handle_is_not_a_mention(self):
        msg = message("m1", "2026-12-09T17:00:00Z", body="hi @muse2")
        relevant, reason = self.classify(msg)
        self.assertFalse(relevant)
        self.assertEqual("not addressed to muse", reason)

    def test_top_level_without_mention_is_skipped(self):
        msg = message("m1", "2026-12-09T17:00:00Z")
        relevant, reason = self.classify(msg, "muse")
        self.assertFalse(relevant)
        self.assertEqual("not addressed to muse", reason)

    def test_mention_passes_in_any_channel(self):
        mentioned = message("m2", "2026-12-09T17:00:00Z", body="@muse hello")
        self.assertEqual((True, "mentions @muse"), self.classify(mentioned, "justin"))

    def test_wake_channel_passes_without_mention(self):
        msg = message("m1", "2026-12-09T17:00:00Z")
        self.assertEqual((True, "wake-watched channel"),
                         self.classify(msg, "heed", watched={"heed"}))

    def test_reply_in_own_thread_passes(self):
        msg = message("m1", "2026-12-09T17:00:00Z", thread="t1")
        threads = {"t1": "2026-12-09T16:00:00.000Z"}
        self.assertEqual((True, "reply in a thread muse started or posted in"),
                         self.classify(msg, threads=threads))

    def test_reply_after_own_post_in_thread_passes(self):
        msg = message("m1", "2026-12-09T17:00:00Z", thread="t1")
        threads = {"t1": "2026-12-09T18:00:00.000Z"}
        self.assertEqual((True, "reply in a thread muse started or posted in"),
                         self.classify(msg, threads=threads))

    def test_unlisted_channel_without_mention_is_skipped(self):
        msg = message("m1", "2026-12-09T17:00:00Z", thread="elsewhere")
        relevant, reason = self.classify(msg, threads={})
        self.assertFalse(relevant)
        self.assertEqual("not addressed to muse", reason)


class FetchUnreadTests(EnvTestCase):
    def test_unread_sorted_oldest_first(self):
        board = FakeBoard({"channels": [{
            "slug": "muse",
            "hasMore": False,
            "messages": [
                message("new", "2026-12-09T17:00:00Z"),
                message("old", "2026-12-09T16:00:00Z"),
            ],
        }]})
        result = digest.fetch_unread(board)
        self.assertEqual(["old", "new"], [m["id"] for m in result["muse"]])

    def test_full_unread_page_fails_closed(self):
        board = FakeBoard({"channels": [{
            "slug": "muse",
            "hasMore": True,
            "messages": [message(str(i), "2026-12-09T17:00:%02dZ" % i) for i in range(digest.PAGE)],
        }]})
        with self.assertRaises(digest.DigestError):
            digest.fetch_unread(board)

    def test_self_threads_keeps_latest_own_post_per_thread(self):
        recent = [
            message("a", "2026-12-09T15:00:00Z", author=MUSE, thread="t1"),
            message("b", "2026-12-09T17:00:00Z", author=MUSE, thread="t1"),
            message("c", "2026-12-09T18:00:00Z", author=PEYTON, thread="t1"),
            message("d", "2026-12-09T19:00:00Z", author=MUSE, thread="t2"),
        ]
        # History paging keys off the unread replies' thread roots.
        unread = [message("x1", "2026-12-09T20:00:00Z", thread="t1"),
                  message("x2", "2026-12-09T20:00:00Z", thread="t2")]
        threads = digest.self_threads(FakeBoard(recent=recent), "general", unread, MUSE)
        self.assertEqual({
            "t1": "2026-12-09T17:00:00.000000000",
            "t2": "2026-12-09T19:00:00.000000000",
        }, threads)


class NoDefaultsTests(EnvTestCase):
    def test_self_name_requires_env(self):
        del os.environ["DIGEST_SELF"]
        with self.assertRaises(digest.DigestError):
            digest.self_name()

    def test_log_without_env_path_is_a_noop(self):
        os.environ.pop("DIGEST_LOG", None)
        self.assertIsNone(receiver.log_counts({}, "disabled"))


class BoardForEntryTests(EnvTestCase):
    def test_entry_connection_wins(self):
        board = receiver.board_for_entry(
            {"board_base": "http://entry.test/", "board_key": "entry-key"}, 0)
        self.assertEqual("http://entry.test", board._base)
        self.assertEqual("entry-key", board._key)

    def test_env_fallback_names(self):
        os.environ["BOARD_URL"] = "https://board.example"
        os.environ["BOARD_TOKEN"] = "env-token"
        board = receiver.board_for_entry({}, 0)
        self.assertEqual("https://board.example", board._base)
        self.assertEqual("env-token", board._key)

    def test_digest_config_file_wins_over_env(self):
        os.environ["NO_CARRIER_BASE"] = "http://env.test"
        os.environ["NO_CARRIER_KEY"] = "env-key"
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "config.json")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({"tools": {"mcpServers": {"agent-hub": {"env": {
                    "NO_CARRIER_BASE": "http://cfg.test",
                    "NO_CARRIER_KEY": "cfg-key",
                }}}}}, handle)
            board = receiver.board_for_entry({"digest_config": path}, 0)
        self.assertEqual("http://cfg.test", board._base)
        self.assertEqual("cfg-key", board._key)

    def test_missing_connection_fails_closed(self):
        with self.assertRaises(receiver.DigestError):
            receiver.board_for_entry({}, 0)

class MatchEntryTests(EnvTestCase):
    def entries(self, shared=False):
        secret = "shared-secret" if shared else None
        return {
            "muse": {"wake_secret": secret or "muse-secret"},
            "nanobot": {"wake_secret": secret or "nano-secret"},
        }

    def match(self, entries, path, secret):
        headers = {"X-Agent-Hub-Wake-Key": secret} if secret else {}
        return receiver.match_entry(entries, path, headers.get)

    def test_non_string_secret_never_matches_and_never_raises(self):
        entries = {"muse": {"wake_secret": 123}}
        self.assertEqual((None, None, "badkey"), self.match(entries, "/", "123"))

    def test_non_ascii_header_is_clean_mismatch_not_typeerror(self):
        # hmac.compare_digest rejects non-ASCII str; an attacker header
        # must be a 401 (badkey), not a dropped connection.
        e = self.entries()
        for header in ("café-🔑", "\udcff-secret"):
            with self.subTest(header=header):
                self.assertEqual((None, None, "badkey"), self.match(e, "/", header))

    def test_non_ascii_secret_still_matches_itself(self):
        entries = {"muse": {"wake_secret": "café-🔑"}}
        self.assertEqual(("muse", entries["muse"], "ok"),
                         self.match(entries, "/", "café-🔑"))

    def test_root_routed_by_secret_only(self):
        e = self.entries()
        self.assertEqual(("muse", e["muse"], "ok"), self.match(e, "/", "muse-secret"))
        self.assertEqual(("nanobot", e["nanobot"], "ok"), self.match(e, "/", "nano-secret"))
        self.assertEqual((None, None, "badkey"), self.match(e, "/", "wrong"))
        self.assertEqual((None, None, "badkey"), self.match(e, "/", None))
        self.assertEqual((None, None, "notfound"), self.match(e, "/wake", "muse-secret"))
        self.assertEqual((None, None, "notfound"), self.match(e, "/other", "muse-secret"))

    def test_shared_secret_is_ambiguous(self):
        e = self.entries(shared=True)
        self.assertEqual((None, None, "notfound"), self.match(e, "/", "shared-secret"))

class ReceiverGlueTests(EnvTestCase):
    def entry(self, **overrides):
        base = {
            "wake_secret": "s3cret",
            "digest_self": "muse",
            "delivery_cmd": "/bin/true {text}",
            "digest_log": "/tmp/muse-digest.log",
            "board_base": "http://board.test",
            "board_key": "fake-key",
        }
        base.update(overrides)
        return base

    def write_config(self, receivers):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = os.path.join(tmp.name, "receivers.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"receivers": receivers}, handle)
        return path

    def test_decide_nudge_follows_the_digest_contract(self):
        self.assertEqual("digest", receiver.decide_nudge(0, "digest", "fallback"))
        self.assertIsNone(receiver.decide_nudge(0, "", "fallback"))
        self.assertIsNone(receiver.decide_nudge(0, "  \n", "fallback"))
        self.assertEqual("fallback", receiver.decide_nudge(3, "", "fallback"))
        self.assertEqual("fallback", receiver.decide_nudge(3, "partial", "fallback"))
        self.assertEqual("fallback", receiver.decide_nudge(-1, "", "fallback"))

    def test_load_config_reads_all_entries(self):
        path = self.write_config({
            "muse": self.entry(),
            "nanobot": self.entry(wake_secret="nano-secret", digest_self="nanobot"),
        })
        entries = receiver.load_config(path)
        self.assertEqual({"muse", "nanobot"}, set(entries))
        self.assertEqual("s3cret", entries["muse"]["wake_secret"])

    def test_load_config_requires_file_and_valid_entries(self):
        with self.assertRaises(SystemExit):
            receiver.load_config("/nonexistent/receivers.json")
        missing = self.entry()
        del missing["delivery_cmd"]
        with self.assertRaises(SystemExit):
            receiver.load_config(self.write_config({"muse": missing}))
        with self.assertRaises(SystemExit):
            receiver.load_config(self.write_config({
                "one": self.entry(),
                "two": self.entry(digest_self="other"),
            }))

    def test_load_config_requires_string_required_fields(self):
        # Truthy non-strings must not pass validation only to raise
        # TypeError later (e.g. hmac.compare_digest on an int secret).
        for field, bad in (("wake_secret", 123), ("wake_secret", ["x"]),
                           ("digest_self", 42), ("digest_self", ""),
                           ("delivery_cmd", {"cmd": "x"}), ("delivery_cmd", None),
                           ("board_key", 123), ("digest_log", ["x"])):
            with self.subTest(field=field, bad=bad):
                entry = self.entry()
                entry[field] = bad
                with self.assertRaises(SystemExit):
                    receiver.load_config(self.write_config({"muse": entry}))

    def test_digest_env_builds_child_env_from_entry(self):
        env = receiver.digest_env(self.entry())
        self.assertEqual("muse", env["DIGEST_SELF"])
        self.assertEqual("/tmp/muse-digest.log", env["DIGEST_LOG"])
        self.assertEqual("http://board.test", env["NO_CARRIER_BASE"])
        self.assertEqual("fake-key", env["NO_CARRIER_KEY"])

    def test_digest_env_entry_overrides_process_env(self):
        os.environ["DIGEST_SELF"] = "other"
        env = receiver.digest_env(self.entry())
        self.assertEqual("muse", env["DIGEST_SELF"])

    def test_digest_env_absent_disable_does_not_inherit_process_env(self):
        os.environ["DIGEST_DISABLE"] = "1"
        env = receiver.digest_env({"digest_self": "muse"})
        self.assertNotIn("DIGEST_DISABLE", env)

    def test_load_config_refuses_duplicate_wake_secrets(self):
        path = self.write_config({
            "one": self.entry(wake_secret="shared"),
            "two": self.entry(wake_secret="shared", digest_self="two"),
        })
        with self.assertRaises(SystemExit):
            receiver.load_config(path)

    def test_current_entries_reloads_on_config_change(self):
        import types
        path = self.write_config({"muse": self.entry()})
        os.environ["RECEIVER_CONFIG"] = path
        server = types.SimpleNamespace(receivers={})
        entries = receiver.current_entries(server)
        self.assertEqual("s3cret", entries["muse"]["wake_secret"])
        # Rotate the secret on disk, restoring the original mtime:
        # reload keys on content, so the running server picks it up
        # with no restart even when the edit leaves the same mtime.
        st = os.stat(path)
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"receivers": {"muse": self.entry(wake_secret="rotated")}}, handle)
        os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns))
        entries = receiver.current_entries(server)
        self.assertEqual("rotated", entries["muse"]["wake_secret"])
        # An invalid edit fails loudly instead of routing by stale entries.
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("{not json")
        with self.assertRaises(SystemExit):
            receiver.current_entries(server)
        # A deleted config routes nothing.
        os.remove(path)
        self.assertEqual({}, receiver.current_entries(server))

    def test_current_entries_falls_back_without_config_file(self):
        import types
        os.environ["RECEIVER_CONFIG"] = "/nonexistent/receivers.json"
        server = types.SimpleNamespace(receivers={"muse": self.entry()})
        entries = receiver.current_entries(server)
        self.assertEqual("s3cret", entries["muse"]["wake_secret"])

    def test_current_entries_unreadable_config_raises(self):
        import types
        # A directory at the config path is unreadable (even as root,
        # unlike chmod 000) but is not a deleted file: a tracked
        # server must not silently route nothing, and an untracked
        # server (no receivers_fingerprint) must not fall back to its
        # assigned entries. Both fail loudly like load_config, so the
        # handler answers 500.
        with tempfile.TemporaryDirectory() as tmp:
            os.environ["RECEIVER_CONFIG"] = tmp
            tracked = types.SimpleNamespace(
                receivers={"muse": self.entry()}, receivers_fingerprint="tracked")
            with self.assertRaises(SystemExit) as raised:
                receiver.current_entries(tracked)
            self.assertIn("not readable", str(raised.exception))
            untracked = types.SimpleNamespace(receivers={"muse": self.entry()})
            with self.assertRaises(SystemExit):
                receiver.current_entries(untracked)

    def test_main_refuses_to_start_without_config(self):
        os.environ["RECEIVER_CONFIG"] = "/nonexistent/receivers.json"
        with self.assertRaises(SystemExit):
            receiver.main()

    def main_bind_address(self):
        with mock.patch.object(receiver, "ThreadingHTTPServer") as server_cls, \
                mock.patch.object(sys, "argv", ["receiver.py"]):
            receiver.main()
        server_cls.return_value.serve_forever.assert_called_once_with()
        return server_cls.call_args.args[0]

    def test_main_defaults_to_loopback_host(self):
        os.environ["RECEIVER_CONFIG"] = self.write_config({"muse": self.entry()})
        os.environ.pop("HOST", None)
        os.environ.pop("PORT", None)
        self.assertEqual(("127.0.0.1", 28080), self.main_bind_address())

    def test_main_honors_host_env(self):
        os.environ["RECEIVER_CONFIG"] = self.write_config({"muse": self.entry()})
        os.environ["HOST"] = "192.0.2.1"
        os.environ.pop("PORT", None)
        self.assertEqual(("192.0.2.1", 28080), self.main_bind_address())

    def test_send_nudge_uses_entry_delivery_template_and_stdin(self):
        with tempfile.TemporaryDirectory() as tmp:
            record = os.path.join(tmp, "record.txt")
            helper = os.path.join(tmp, "record.py")
            Path(helper).write_text(
                "import sys\n"
                "open(sys.argv[2], 'w').write(sys.argv[1] + chr(10) + sys.stdin.read())\n")
            entry = self.entry(delivery_cmd="%s %s {text} %s" % (sys.executable, helper, record))
            receiver.send_nudge(entry, "hello nudge")
            self.assertEqual("hello nudge\nhello nudge", Path(record).read_text())

    def test_send_nudge_without_delivery_cmd_does_not_raise(self):
        self.assertIsNone(receiver.send_nudge(self.entry(delivery_cmd=""), "hello"))

    def test_digest_for_board_returns_digest_and_silent(self):
        board = FakeBoard(payload={"channels": [{
            "slug": "general", "hasMore": False,
            "messages": [message("m1", "2026-12-09T17:00:00Z", body="@muse hi")],
        }]})
        text, stats = receiver.digest_for_board(board)
        self.assertTrue(text.startswith("wake digest:"))
        self.assertIn("mentions @muse", text)
        self.assertEqual(1, stats["relevant"])
        silent = FakeBoard(payload={"channels": [{
            "slug": "general", "hasMore": False,
            "messages": [message("m2", "2026-12-09T17:00:00Z", body="hello")],
        }]})
        text, stats = receiver.digest_for_board(silent)
        self.assertEqual("", text)
        self.assertEqual(0, stats["relevant"])

    def test_digest_for_board_passes_board_wake_channels(self):
        board = FakeBoard(
            payload={"channels": [{
                "slug": "heed", "hasMore": False,
                "messages": [message("m1", "2026-12-09T17:00:00Z", body="progress")],
            }]},
            wake={"wakeChannelSlugs": "heed"})
        text, stats = receiver.digest_for_board(board)
        self.assertIn("wake-watched channel", text)
        self.assertEqual(1, stats["relevant"])
        silent = FakeBoard(
            payload={"channels": [{
                "slug": "heed", "hasMore": False,
                "messages": [message("m1", "2026-12-09T17:00:00Z", body="progress")],
            }]},
            wake={"wakeChannelSlugs": ""})
        text, stats = receiver.digest_for_board(silent)
        self.assertEqual("", text)

    def test_digest_for_board_rejects_malformed_agents_payload(self):
        # Missing id/name used to raise KeyError out of digest_for_board.
        for agents in ([{"id": "x"}], [{"name": "muse"}], ["muse"], [{"id": 7, "name": "muse"}]):
            with self.subTest(agents=agents):
                with self.assertRaises(receiver.DigestError):
                    receiver.digest_for_board(FakeBoard(agents=agents))

    def test_digest_for_board_requires_key_to_belong_to_digest_self(self):
        # Unread comes from /agents/me/unread under the entry's key, so
        # a key belonging to another agent must fail closed instead of
        # delivering that agent's unread to this entry's delivery_cmd.
        for me in ({"id": "other-id", "name": "other"},
                   {"id": MUSE, "name": "other"},
                   {"id": 123, "name": "muse"},
                   {"name": "muse"},
                   ["muse"]):
            with self.subTest(me=me):
                with self.assertRaises(receiver.DigestError):
                    receiver.digest_for_board(FakeBoard(me=me))

    def test_handle_wake_delivers_digest_fallback_and_silence(self):
        entry = self.entry(digest_log="")
        with mock.patch.object(receiver, "run_digest", return_value=("digest text", {"relevant": 1})), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry)
            send_mock.assert_called_once_with(entry, "digest text")
        with mock.patch.object(receiver, "run_digest", side_effect=receiver.DigestError("boom")), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry)
            self.assertEqual(receiver.DEFAULT_FALLBACK, send_mock.call_args.args[1])

    def test_handle_wake_unexpected_error_delivers_fallback(self):
        # A malformed board payload used to raise KeyError/TypeError
        # straight out of handle_wake (no delivery); the catch-all
        # restores the old script's fallback-on-any-error contract.
        entry = self.entry(digest_log="")
        for error in (KeyError("id"), TypeError("bad secret"), RuntimeError("boom")):
            with self.subTest(error=type(error).__name__):
                with mock.patch.object(receiver, "run_digest", side_effect=error), \
                        mock.patch.object(receiver, "send_nudge") as send_mock:
                    receiver.handle_wake("127.0.0.1", "muse", entry)
                    self.assertEqual(receiver.DEFAULT_FALLBACK, send_mock.call_args.args[1])

    def test_capped_body_length_clamps_and_tolerates_garbage(self):
        get = lambda value: (lambda name: value)
        self.assertEqual(0, receiver.capped_body_length(get(None)))
        self.assertEqual(0, receiver.capped_body_length(get("")))
        self.assertEqual(0, receiver.capped_body_length(get("not-a-number")))
        self.assertEqual(0, receiver.capped_body_length(get("-5")))
        self.assertEqual(10, receiver.capped_body_length(get("10")))
        self.assertEqual(receiver.MAX_WAKE_BODY,
                         receiver.capped_body_length(get(str(receiver.MAX_WAKE_BODY * 10))))

    def test_wake_is_test_marks_empty_and_marked_bodies(self):
        self.assertFalse(receiver.wake_is_test(b"{}"))
        self.assertTrue(receiver.wake_is_test(b'{"test": true}'))
        self.assertTrue(receiver.wake_is_test(b'{"trigger": "test"}'))
        self.assertFalse(receiver.wake_is_test(
            b'{"channels": ["heed"], "trigger": "mention", "seq": 7}'))
        self.assertFalse(receiver.wake_is_test(b""))
        self.assertFalse(receiver.wake_is_test(b"not json"))
        self.assertFalse(receiver.wake_is_test(b"[]"))

    def test_handle_wake_test_ping_always_delivers(self):
        entry = self.entry(digest_log="")
        with mock.patch.object(receiver, "run_digest", return_value=("", {"relevant": 0})), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry, test=True)
            send_mock.assert_called_once_with(entry, receiver.TEST_WAKE_MESSAGE % "muse")
        with mock.patch.object(receiver, "run_digest", return_value=("digest text", {"relevant": 1})), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry, test=True)
            send_mock.assert_called_once_with(entry, receiver.TEST_WAKE_PREFIX + "\ndigest text")
        with mock.patch.object(receiver, "run_digest", side_effect=receiver.DigestError("boom")), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry, test=True)
            self.assertEqual(receiver.DEFAULT_FALLBACK, send_mock.call_args.args[1])
        with mock.patch.object(receiver, "run_digest", return_value=("", {"relevant": 0})), \
                mock.patch.object(receiver, "send_nudge") as send_mock:
            receiver.handle_wake("127.0.0.1", "muse", entry)
            send_mock.assert_not_called()

    def test_digest_once_prints_digest_and_silent(self):
        import contextlib, io
        path = self.write_config({"muse": self.entry()})
        os.environ["RECEIVER_CONFIG"] = path
        board = FakeBoard(payload={"channels": [{
            "slug": "general", "hasMore": False,
            "messages": [message("m1", "2026-12-09T17:00:00Z", body="@muse hi")],
        }]})
        with mock.patch.object(receiver, "board_for_entry", return_value=board):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = receiver.digest_once(["--digest", "--entry", "muse"])
        self.assertEqual(0, rc)
        self.assertIn("mentions @muse", out.getvalue())
        silent = FakeBoard(payload={"channels": [{
            "slug": "general", "hasMore": False,
            "messages": [message("m2", "2026-12-09T17:00:00Z", body="hello")],
        }]})
        with mock.patch.object(receiver, "board_for_entry", return_value=silent):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = receiver.digest_once(["--digest", "--entry", "muse"])
        self.assertEqual(0, rc)
        self.assertEqual("", out.getvalue())

    def test_digest_once_errors_fail_closed(self):
        path = self.write_config({"muse": self.entry()})
        os.environ["RECEIVER_CONFIG"] = path
        self.assertEqual(3, receiver.digest_once(["--digest", "--entry", "nope"]))
        bad = FakeBoard(payload={"channels": {}})
        with mock.patch.object(receiver, "board_for_entry", return_value=bad):
            self.assertEqual(3, receiver.digest_once(["--digest", "--entry", "muse"]))

    def test_digest_once_unexpected_error_exits_3(self):
        path = self.write_config({"muse": self.entry()})
        os.environ["RECEIVER_CONFIG"] = path
        with mock.patch.object(receiver, "run_digest", side_effect=KeyError("id")):
            self.assertEqual(3, receiver.digest_once(["--digest", "--entry", "muse"]))

    def test_fallback_message_entry_wins_over_env(self):
        os.environ["MESSAGE"] = "from-env"
        self.assertEqual("from-env", receiver.fallback_message({}))
        self.assertEqual("from-entry", receiver.fallback_message({"fallback_message": "from-entry"}))


if __name__ == "__main__":
    unittest.main()
