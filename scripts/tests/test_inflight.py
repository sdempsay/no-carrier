#!/usr/bin/env python3
"""In-flight TTL suppression: a second digest before mark_read must not
re-present the same message ids; expiry or leaving the unread set
re-presents (fail-closed)."""
import importlib.util
import os
import sys
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).parents[1]
sys.path.insert(0, str(SCRIPTS))
os.environ.setdefault("DIGEST_SELF", "muse")


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


receiver = _load("receiver_inflight", "receiver.py")
NAMES = {"muse-id": "muse", "admin-id": "admin"}


def msg(mid):
    return {"id": mid, "createdAt": "2026-12-22T15:00:00Z",
            "body": "hello @muse", "authorAgentId": "admin-id",
            "threadId": None}


def build(inflight, now, messages, self_id="muse-id", record=True):
    text, stats = receiver.build({"cosmo": messages}, NAMES, self_id, {},
                                 watched=frozenset({"cosmo"}),
                                 inflight=inflight, now=now)
    if record and text:
        receiver.record_inflight(stats, inflight=inflight, now=now)
    return text, stats


class InflightTests(unittest.TestCase):
    def test_second_digest_suppresses_presented(self):
        inflight = {}
        text, stats = build(inflight, 1000.0, [msg("m1")])
        self.assertIn("m1", text)
        text, stats = build(inflight, 1010.0, [msg("m1")])
        self.assertEqual(text, "")
        self.assertEqual(stats["suppressed"], 1)

    def test_new_message_still_shown(self):
        inflight = {}
        build(inflight, 1000.0, [msg("m1")])
        text, stats = build(inflight, 1010.0, [msg("m1"), msg("m2")])
        self.assertIn("m2", text)
        self.assertNotIn("msg m1", text)

    def test_expiry_represents(self):
        inflight = {}
        build(inflight, 1000.0, [msg("m1")])
        later = 1000.0 + receiver.INFLIGHT_TTL_SECONDS + 1
        text, _ = build(inflight, later, [msg("m1")])
        self.assertIn("m1", text)

    def test_leaving_unread_clears(self):
        inflight = {}
        build(inflight, 1000.0, [msg("m1")])
        build(inflight, 1010.0, [])  # marked read: gone from unread
        self.assertEqual(inflight, {})

    def test_other_agent_digest_does_not_evict(self):
        inflight = {}
        build(inflight, 1000.0, [msg("m1")], self_id="muse-id")
        # Agent B digest with a disjoint unread set must not evict A.
        build(inflight, 1010.0, [msg("m2")], self_id="other-id")
        text, stats = build(inflight, 1020.0, [msg("m1")], self_id="muse-id")
        self.assertEqual(text, "")
        self.assertEqual(stats["suppressed"], 1)

    def test_failed_delivery_not_recorded(self):
        inflight = {}
        text, _ = build(inflight, 1000.0, [msg("m1")], record=False)
        self.assertIn("m1", text)
        text, _ = build(inflight, 1010.0, [msg("m1")], record=False)
        self.assertIn("m1", text)

    def test_no_inflight_no_suppression(self):
        text, _ = receiver.build({"cosmo": [msg("m1")]}, NAMES, "muse-id",
                                 {}, watched=frozenset({"cosmo"}))
        self.assertIn("m1", text)
        text, _ = receiver.build({"cosmo": [msg("m1")]}, NAMES, "muse-id",
                                 {}, watched=frozenset({"cosmo"}))
        self.assertIn("m1", text)


if __name__ == "__main__":
    unittest.main()
