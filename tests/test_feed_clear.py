#!/usr/bin/env python3
"""Offline tests for dismissing the displayed last grid outage."""
import io
import json
import sys
import tempfile
import types
import unittest
import importlib.util
from pathlib import Path
from unittest import mock

sys.modules.setdefault("serial", types.ModuleType("serial"))
ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("hdmi_inverter_feed", ROOT / "hdmi-inverter.py")
inv = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inv)


class FeedClear(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "feed.json")
        self.f = inv.FeedTracker(self.path)
        self.t = 1798460000.0

    def polls(self, up, n=3):
        for _ in range(n):
            self.f.note([0, 2430 if up else 0, 6000 if up else 0], now=self.t)
            self.t += 2

    def complete(self):
        self.polls(True)
        self.polls(False)
        self.polls(True)

    def request(self, body, ctype="application/json"):
        h = object.__new__(inv.ApiHandler)
        raw = json.dumps(body).encode()
        h.path = "/api/v1/feed/clear"
        h.headers = {"Content-Type": ctype, "Content-Length": str(len(raw))}
        h.rfile = io.BytesIO(raw)
        out = []
        h._json = lambda code, payload: out.append((code, payload))
        with mock.patch.object(inv, "feed", self.f):
            h.do_POST()
        return out[0]

    def test_clear_persists_and_new_outage_reappears(self):
        self.complete()
        before = self.f.api()
        dt = inv.datetime.datetime.fromisoformat(before["last_outage_start"])
        utc = dt.astimezone(inv.datetime.timezone.utc).isoformat().replace("+00:00", "Z")
        self.assertEqual(self.request({"last_outage_start": utc})[0], 200)
        self.assertTrue(self.f.api()["last_outage_cleared"])
        self.assertEqual(self.f.api()["last_outage_start"], before["last_outage_start"])
        self.f = inv.FeedTracker(self.path)
        self.assertTrue(self.f.api()["last_outage_cleared"])
        self.polls(True)
        self.assertTrue(self.f.api()["last_outage_cleared"])
        self.polls(False)
        self.assertFalse(self.f.api()["last_outage_cleared"])
        self.assertFalse(inv.FeedTracker(self.path).cleared)

    def test_separate_outages_record_their_own_duration(self):
        self.complete()
        self.assertEqual(self.f.api()["last_outage_seconds"], 6)
        start = self.t
        self.polls(False, 5)
        self.polls(True)
        self.assertEqual(self.f.start, start)
        self.assertEqual(self.f.api()["last_outage_seconds"], 10)

    def test_rejects_active_stale_and_invalid_requests(self):
        self.complete()
        old = self.f.api()["last_outage_start"]
        self.assertEqual(self.request({}, "text/plain")[0], 415)
        self.assertEqual(self.request([])[0], 400)
        self.assertEqual(self.request({"last_outage_start": "bad"})[0], 400)
        self.polls(False)
        self.assertEqual(self.request({})[0], 409)
        self.polls(True)
        self.assertEqual(self.request({"last_outage_start": old})[0], 409)
        self.assertFalse(self.f.cleared)

    def test_failed_save_keeps_previous_state(self):
        self.complete()
        with mock.patch.object(inv.os, "replace", side_effect=OSError("disk full")):
            self.assertEqual(self.request({})[0], 500)
        self.assertFalse(self.f.cleared)
        self.assertFalse(inv.FeedTracker(self.path).cleared)


if __name__ == "__main__":
    unittest.main()
