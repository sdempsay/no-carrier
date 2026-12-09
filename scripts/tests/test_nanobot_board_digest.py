#!/usr/bin/env python3
"""Focused tests for the model-free Agent Hub wake digest."""
import importlib.util
import unittest
from pathlib import Path


SCRIPT = Path(__file__).parents[1] / "nanobot-board-digest.py"
spec = importlib.util.spec_from_file_location("board_digest", SCRIPT)
digest = importlib.util.module_from_spec(spec)
spec.loader.exec_module(digest)


class FakeBoard:
    def __init__(self, payload):
        self.payload = payload
        self.calls = []

    def get(self, path, **params):
        self.calls.append((path, params))
        if path == "/api/v1/agents/me/unread":
            return self.payload
        raise AssertionError(path)


def message(message_id, created_at, body="body", author="agent"):
    return {
        "id": message_id,
        "createdAt": created_at,
        "body": body,
        "authorAgentId": author,
        "deleted": False,
    }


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


if __name__ == "__main__":
    unittest.main()
