#!/usr/bin/env python3
"""Offline tests for input drops detected while AC voltage remains present."""
import importlib.util
import sys
import tempfile
import types
import unittest
from pathlib import Path

sys.modules.setdefault("serial", types.ModuleType("serial"))
ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("hdmi_inverter_feed_drops", ROOT / "hdmi-inverter.py")
inv = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inv)


class FeedDrops(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "feed.json")
        self.f = inv.FeedTracker(self.path)
        self.t = 1798483400.0

    def poll(self, n=1, ac=248.0, hz=60.0, discharge=0, charge=0, load=320,
             output=0, charger=1, ac_range=1, suppress=False):
        r = [0] * 45
        r[1], r[2] = int(ac * 10), int(hz * 10)
        r[5] = 526
        r[7], r[8] = charge, discharge
        r[11] = load
        r[35], r[36], r[37] = charger, output, ac_range
        for _ in range(n):
            self.f.note(r, now=self.t, suppress_battery=suppress)
            self.t += 2

    def test_battery_transfer_with_normal_ac_voltage(self):
        for charger in (1, 2):
            self.f = inv.FeedTracker(str(Path(self.tmp.name) / ("feed%d.json" % charger)))
            self.poll(5, charge=3 if charger == 1 else 0, charger=charger)
            start = self.t
            self.poll(60, discharge=5, load=290, charger=charger)
            self.assertFalse(self.f.ok)
            self.assertEqual(self.f.start, start)
            self.assertEqual(self.f.clear_last(event_time=inv.iso_local(start))[0], 409)
            end = self.t
            self.poll(3, charger=charger)
            self.assertTrue(self.f.ok)
            self.assertEqual(self.f.end, end)
            self.assertEqual(self.f.api()["last_outage_seconds"], 120)
            self.assertEqual(self.f.blips, [])
            restored = inv.FeedTracker(self.f.path)
            self.assertEqual((restored.start, restored.end), (start, end))

    def test_overnight_standby_is_not_a_drop(self):
        self.poll(5, load=0, charger=2)
        for _ in range(3):
            self.poll(100, load=115, discharge=3, charger=2)
            self.poll(10, load=0, charger=2)
        self.assertTrue(self.f.ok)
        self.assertIsNone(self.f.start)
        self.assertIsNone(self.f.last_blip)

    def test_intentional_battery_use_and_calibration_ignored(self):
        self.poll(5, output=2)
        self.poll(10, output=2, discharge=6)
        self.poll(5, output=1)
        self.poll(10, output=1, discharge=6)
        self.poll(5)
        self.poll(10, discharge=6, suppress=True)
        self.assertTrue(self.f.ok)
        self.assertIsNone(self.f.start)
        self.assertIsNone(self.f.last_blip)

    def test_short_transfer_records_blip_duration_and_clears(self):
        self.poll(5)
        self.poll(3, ac=0, hz=0)
        self.poll(3, charge=3)
        start = self.t
        self.poll(2, discharge=4)
        self.poll(1, charge=3)
        a = self.f.api()
        self.assertEqual(self.f.last_blip, start)
        self.assertEqual(a["last_blip_seconds"], 4)
        self.assertEqual(a["last_blip_min_voltage"], 248.0)
        # Stale request for the earlier outage must not clear the newer blip.
        self.assertEqual(self.f.clear_last(event_time=a["last_outage_start"])[0], 409)
        self.assertEqual(self.f.clear_last(event_time=a["last_blip_time"])[0], 200)
        restored = inv.FeedTracker(self.path)
        self.assertTrue(restored.cleared)
        self.assertTrue(restored.blip_cleared)
        self.assertEqual(restored.last_blip_seconds, 4)
        self.f = restored
        self.poll(5)
        self.poll(1, discharge=3)
        self.poll(1)
        self.assertFalse(self.f.blip_cleared)
        self.assertEqual(self.f.last_blip_seconds, 2)

    def test_blip_only_can_be_cleared(self):
        self.poll(5)
        self.poll(1, ac=190)
        self.poll(1)
        self.assertEqual(self.f.last_blip_seconds, 2)
        self.assertEqual(self.f.clear_last(event_time=inv.iso_local(self.f.last_blip))[0], 200)
        self.assertTrue(self.f.blip_cleared)

    def test_configured_voltage_limits(self):
        for voltage, ac_range, expected in (
            (160, 1, False), (160, 0, True), (85, 0, False),
            (285, 1, False), (285, 0, False), (248, 1, True)
        ):
            with self.subTest(voltage=voltage, ac_range=ac_range):
                self.f = inv.FeedTracker(str(Path(self.tmp.name) / "none.json"))
                self.poll(3, load=0)
                self.poll(3, ac=voltage, ac_range=ac_range, load=0)
                self.assertEqual(self.f.ok, expected)

    def test_transfer_escalates_to_full_loss_as_one_event(self):
        self.poll(5)
        start = self.t
        self.poll(3, discharge=4)
        self.poll(5, ac=0, hz=0, discharge=4)
        self.assertEqual(self.f.start, start)
        self.f = inv.FeedTracker(self.path)
        self.poll(3, discharge=4)
        self.assertEqual(self.f.start, start)
        self.assertIsNone(self.f.end)
        end = self.t
        self.poll(3)
        self.assertEqual(self.f.end, end)

    def test_standby_does_not_hide_real_voltage_loss(self):
        self.poll(5, load=0, charger=2)
        start = self.t
        self.poll(3, ac=0, hz=0, load=0, charger=2)
        self.assertFalse(self.f.ok)
        self.assertEqual(self.f.start, start)


if __name__ == "__main__":
    unittest.main()
