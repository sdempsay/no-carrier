#!/usr/bin/env python3
"""Focused tests for the model-free Agent Hub wake digest."""
import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).parents[1] / "receiver.py"
spec = importlib.util.spec_from_file_location("board_digest", SCRIPT)
digest = importlib.util.module_from_spec(spec)
spec.loader.exec_module(digest)


class FakeBoard:
    def __init__(self, payload, history=None, agents=None, me=None):
        self.payload = payload
        self.history = history or {}
        self.agents = agents or []
        self.me = me
        self.calls = []

    def get(self, path, **params):
        self.calls.append((path, params))
        if path == "/api/v1/agents/me/unread":
            return self.payload
        if path == "/api/v1/agents/me":
            if self.me is not None:
                return self.me
            for agent in self.agents:
                if isinstance(agent, dict) and agent.get("name") == os.environ.get("DIGEST_SELF"):
                    return agent
            raise AssertionError(path)
        if path == "/api/v1/agents":
            return self.agents
        if path.endswith("/wake"):
            return {}
        if path.startswith("/api/v1/channels/") and path.endswith("/messages"):
            history = self.history.get(path.split("/")[4], [])  # newest first
            before = params.get("before")
            if before:
                index = next(i for i, m in enumerate(history) if m.get("cursor") == before)
                history = history[index + 1:]
            return history[: params.get("limit", len(history))]
        raise AssertionError(path)


def message(message_id, created_at, body="body", author="agent", thread=None, parent=None):
    return {
        "id": message_id,
        "createdAt": created_at,
        "body": body,
        "authorAgentId": author,
        "threadId": thread,
        "parentMessageId": parent,
        "deleted": False,
    }


AGENTS = [{"id": "nb", "name": "nanobot"}, {"id": "py", "name": "peyton"}]


class DigestTests(unittest.TestCase):
    def test_unread_response_is_not_filtered_by_local_cursor(self):
        newer = message("new", "2026-12-09T17:00:00Z")
        cursor_message = message("cursor", "2026-12-09T16:00:00Z")
        older = message("old", "2026-12-09T15:00:00Z")
        board = FakeBoard({"channels": [{
            "slug": "engineering",
            "hasMore": False,
            "messages": [newer, cursor_message, older],
        }]})

        result = digest.fetch_unread(board)

        self.assertEqual(["old", "cursor", "new"], [item["id"] for item in result["engineering"]])
        self.assertEqual("/api/v1/agents/me/unread", board.calls[0][0])

    def test_unread_response_is_sorted_oldest_first_for_digest(self):
        board = FakeBoard({"channels": [{
            "slug": "heed",
            "hasMore": False,
            "messages": [
                message("new", "2026-12-09T17:00:00Z"),
                message("old", "2026-12-09T16:00:00Z"),
            ],
        }]})

        result = digest.fetch_unread(board)

        self.assertEqual(["old", "new"], [item["id"] for item in result["heed"]])

    def test_malformed_unread_response_fails_closed(self):
        with self.assertRaises(digest.DigestError):
            digest.fetch_unread(FakeBoard({"channels": {}}))

    def test_full_unread_page_fails_closed_instead_of_dropping_messages(self):
        board = FakeBoard({"channels": [{
            "slug": "engineering",
            "hasMore": True,
            "messages": [message(str(i), "2026-12-09T17:00:%02dZ" % i) for i in range(digest.PAGE)],
        }]})

        with self.assertRaises(digest.DigestError):
            digest.fetch_unread(board)


def paged(messages_newest_first):
    for index, m in enumerate(messages_newest_first):
        m["cursor"] = "c%d" % index
    return messages_newest_first


class ThreadParticipationTests(unittest.TestCase):
    """Replies in threads self started or joined surface, like the board's wake rule.

    Ported from upstream #50's nanobot-digest tests. Deferred-channel and
    already-answered cases are intentionally not carried over: this digest
    has no local deferral tiers (watched channels come from the board's wake
    settings) and thread replies always pass once self is in the thread.
    """

    def setUp(self):
        self._prev = os.environ.get("DIGEST_SELF")
        os.environ["DIGEST_SELF"] = "nanobot"

    def tearDown(self):
        if self._prev is None:
            os.environ.pop("DIGEST_SELF", None)
        else:
            os.environ["DIGEST_SELF"] = self._prev

    def run_digest(self, slug, history, unread):
        board = FakeBoard({"channels": [{"slug": slug, "hasMore": False, "messages": unread}]},
                          history={slug: history}, agents=AGENTS)
        return digest.digest_for_board(board), board

    def filler(self, count, start_minute=0):
        return [message("f%d" % i, "2026-12-09T%02d:%02d:00Z" % (12 - (start_minute + i) // 60, (start_minute + i) % 60),
                        author="agent") for i in range(count)]

    def test_reply_in_thread_self_started_is_relevant(self):
        root = message("root1", "2026-12-10T18:00:00Z", author="nb")  # roots carry no threadId
        reply = message("r1", "2026-12-10T18:10:00Z", author="py", thread="root1", parent="root1")
        (text, stats), _board = self.run_digest("peyton", [reply, root], [reply])

        self.assertEqual(1, stats["relevant"])
        self.assertIn("reply in a thread nanobot started or posted in", text)
        self.assertIn("msg r1", text)

    def test_reply_in_thread_self_joined_is_relevant(self):
        root = message("root2", "2026-12-10T18:00:00Z", author="py")
        joined = message("nb1", "2026-12-10T18:05:00Z", author="nb", thread="root2", parent="root2")
        reply = message("r2", "2026-12-10T18:10:00Z", author="py", thread="root2", parent="nb1")
        (text, stats), _board = self.run_digest("no-carrier", [reply, joined, root], [reply])

        self.assertEqual(1, stats["relevant"])
        self.assertIn("thread root2", text)

    def test_reply_in_unrelated_thread_stays_silent(self):
        root = message("root3", "2026-12-10T18:00:00Z", author="py")
        reply = message("r3", "2026-12-10T18:10:00Z", author="py", thread="root3", parent="root3")
        (text, stats), _board = self.run_digest("no-carrier", [reply, root], [reply])

        self.assertEqual("", text)
        self.assertEqual(0, stats["relevant"])

    def test_root_older_than_first_page_is_found(self):
        root = message("oldroot", "2026-12-01T10:00:00Z", author="nb")
        reply = message("nr", "2026-12-10T18:10:00Z", author="agent", thread="oldroot", parent="oldroot")
        history = paged([reply] + self.filler(digest.PAGE + 20) + [root])
        (_text, stats), board = self.run_digest("peyton", history, [reply])

        self.assertEqual(1, stats["relevant"])
        history_calls = [c for c in board.calls if c[0] == "/api/v1/channels/peyton/messages"]
        self.assertEqual(2, len(history_calls))

    def test_stops_once_unread_thread_roots_are_seen(self):
        root = message("nearroot", "2026-12-10T17:00:00Z", author="nb")
        reply = message("nr2", "2026-12-10T18:10:00Z", author="agent", thread="nearroot", parent="nearroot")
        history = paged([reply, root] + self.filler(3 * digest.PAGE))
        _result, board = self.run_digest("peyton", history, [reply])

        history_calls = [c for c in board.calls if c[0] == "/api/v1/channels/peyton/messages"]
        self.assertEqual(1, len(history_calls))

    def test_paging_is_bounded_by_max_pages(self):
        reply = message("nr3", "2026-12-10T18:10:00Z", author="agent", thread="missingroot", parent="missingroot")
        history = paged([reply] + self.filler((digest.MAX_PAGES + 3) * digest.PAGE))
        (_text, stats), board = self.run_digest("peyton", history, [reply])

        history_calls = [c for c in board.calls if c[0] == "/api/v1/channels/peyton/messages"]
        self.assertEqual(digest.MAX_PAGES, len(history_calls))
        self.assertEqual(0, stats["relevant"])

    def test_history_cache_is_reused_within_a_run(self):
        root = message("croot", "2026-12-10T17:00:00Z", author="nb")
        reply = message("cr", "2026-12-10T18:10:00Z", author="agent", thread="croot", parent="croot")
        history = paged([reply, root])
        board = FakeBoard({"channels": []}, history={"peyton": history}, agents=AGENTS)
        cache = {}

        first = digest.self_threads(board, "peyton", [reply], "nb", cache)
        second = digest.self_threads(board, "peyton", [reply], "nb", cache)

        self.assertEqual(first, second)
        self.assertIn("croot", first)
        history_calls = [c for c in board.calls if c[0] == "/api/v1/channels/peyton/messages"]
        self.assertEqual(1, len(history_calls))


class RelevanceTierTests(unittest.TestCase):
    """Optional per-entry deferred/quiet tiers (config-driven, absent = off).

    Watched channels are not tested here: they come from the board's wake
    settings (`/agents/{id}/wake`), covered by the receiver tests.
    """

    def setUp(self):
        self._prev = {k: os.environ.get(k) for k in ("DIGEST_SELF", "DIGEST_DEFERRED", "DIGEST_QUIET_AUTHORS")}
        os.environ["DIGEST_SELF"] = "nanobot"
        os.environ.pop("DIGEST_DEFERRED", None)
        os.environ.pop("DIGEST_QUIET_AUTHORS", None)
        self.names = {a["id"]: a["name"] for a in AGENTS}

    def tearDown(self):
        for key, value in self._prev.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value

    def test_deferred_top_level_is_held_for_sweep(self):
        msg = message("m1", "2026-12-10T18:00:00Z", author="py")
        self.assertEqual((False, "deferred to 3-hour sweep"),
                         digest.classify(msg, "justin", self.names, "nb", None, deferred={"justin"}))

    def test_deferred_mention_passes_immediately(self):
        msg = message("m1", "2026-12-10T18:00:00Z", body="@nanobot hi", author="py")
        relevant, reason = digest.classify(msg, "justin", self.names, "nb", None, deferred={"justin"})
        self.assertTrue(relevant)
        self.assertEqual("mentions @nanobot", reason)

    def test_deferred_participant_reply_passes_immediately(self):
        msg = message("m1", "2026-12-10T18:00:00Z", author="py", thread="root1", parent="root1")
        relevant, reason = digest.classify(msg, "justin", self.names, "nb",
                                           {"root1": "2026-12-10T17:00:00.000000000"}, deferred={"justin"})
        self.assertTrue(relevant)
        self.assertEqual("reply in a thread nanobot started or posted in", reason)

    def test_deferred_unrelated_thread_reply_is_held(self):
        msg = message("m1", "2026-12-10T18:00:00Z", author="py", thread="other", parent="other")
        self.assertEqual((False, "deferred to 3-hour sweep"),
                         digest.classify(msg, "justin", self.names, "nb", {}, deferred={"justin"}))

    def test_quiet_author_suppressed_even_when_watched(self):
        msg = message("m1", "2026-12-10T18:00:00Z", author="py")
        self.assertEqual((False, "peyton progress post, no @nanobot"),
                         digest.classify(msg, "heed", self.names, "nb", None,
                                         watched={"heed"}, quiet={("heed", "peyton")}))

    def test_quiet_author_mention_passes(self):
        msg = message("m1", "2026-12-10T18:00:00Z", body="@nanobot hi", author="py")
        relevant, _reason = digest.classify(msg, "heed", self.names, "nb", None,
                                            watched={"heed"}, quiet={("heed", "peyton")})
        self.assertTrue(relevant)

    def test_digest_env_maps_tier_lists_and_objects(self):
        env = digest.digest_env({
            "digest_self": "nanobot",
            "digest_deferred_channels": ["justin", "ansible-v3"],
            "digest_quiet_authors": [{"channel": "heed", "author": "peyton"}, "x:y"],
        })
        self.assertEqual("justin,ansible-v3", env["DIGEST_DEFERRED"])
        self.assertEqual("heed:peyton,x:y", env["DIGEST_QUIET_AUTHORS"])

    def test_digest_env_absent_tier_pops_host_env(self):
        os.environ["DIGEST_DEFERRED"] = "justin"
        os.environ["DIGEST_QUIET_AUTHORS"] = "heed:peyton"
        env = digest.digest_env({"digest_self": "nanobot"})
        self.assertNotIn("DIGEST_DEFERRED", env)
        self.assertNotIn("DIGEST_QUIET_AUTHORS", env)
        # Both keys must be in the save/restore set so entries cannot leak
        # tier policy into each other in server mode.
        self.assertIn("DIGEST_DEFERRED", digest._ENV_KEYS)
        self.assertIn("DIGEST_QUIET_AUTHORS", digest._ENV_KEYS)

    def test_digest_env_invalid_tier_item_fails_closed(self):
        with self.assertRaises(digest.DigestError):
            digest.digest_env({"digest_self": "nanobot",
                               "digest_quiet_authors": [{"channel": "heed"}]})

    def test_load_config_rejects_invalid_tier_field(self):
        entry = {"wake_secret": "s", "digest_self": "nanobot", "delivery_cmd": "/bin/true {text}",
                 "digest_deferred_channels": {"justin": True}}
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "receivers.json")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({"receivers": {"nanobot": entry}}, handle)
            with self.assertRaises(SystemExit):
                digest.load_config(path)

    def test_deferred_tier_applies_through_digest_for_board(self):
        os.environ["DIGEST_DEFERRED"] = "justin"
        top = message("dt", "2026-12-10T18:00:00Z", author="py")
        board = FakeBoard({"channels": [{"slug": "justin", "hasMore": False, "messages": [top]}]},
                          history={"justin": [top]}, agents=AGENTS)
        text, stats = digest.digest_for_board(board)
        self.assertEqual("", text)
        self.assertEqual(0, stats["relevant"])

        root = message("droot", "2026-12-10T17:00:00Z", author="nb")
        reply = message("dr", "2026-12-10T18:10:00Z", author="py", thread="droot", parent="droot")
        board = FakeBoard({"channels": [{"slug": "justin", "hasMore": False, "messages": [reply]}]},
                          history={"justin": [reply, root]}, agents=AGENTS)
        text, stats = digest.digest_for_board(board)
        self.assertEqual(1, stats["relevant"])
        self.assertIn("msg dr", text)


if __name__ == "__main__":
    unittest.main()
