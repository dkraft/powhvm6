#!/usr/bin/env python3
"""Offline tests for charge/discharge tally reset (no serial, no inverter)."""
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path

sys.modules.setdefault("serial", types.ModuleType("serial"))

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))


def load_script():
    import importlib.util
    path = ROOT / "hdmi-inverter.py"
    spec = importlib.util.spec_from_file_location("hdmi_inverter_tallies", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


inv = load_script()


class ActivityTallies(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "tallies.json")
        self.act = inv.Activity(path=self.path)

    def test_note_accumulates_charge_and_discharge(self):
        self.act.note(100.0, 2.0, 0.0)
        self.act.note(110.0, 0.0, 3.0)  # 10 s charging
        self.act.note(116.0, 0.0, 0.0)  # 6 s discharging
        self.assertAlmostEqual(self.act.charge_s, 10.0)
        self.assertAlmostEqual(self.act.disch_s, 6.0)

    def test_reset_zeros_counters_and_updates_since(self):
        self.act.note(100.0, 2.0, 0.0)
        self.act.note(110.0, 2.0, 0.0)
        before = self.act.since
        since = self.act.reset()
        self.assertEqual(self.act.charge_s, 0.0)
        self.assertEqual(self.act.disch_s, 0.0)
        self.assertGreaterEqual(since, before)
        self.assertEqual(self.act.since, since)
        # Last sample is kept, so the next interval still counts.
        self.act.note(115.0, 0.0, 0.0)
        self.assertAlmostEqual(self.act.charge_s, 5.0)

    def test_save_and_load_round_trip(self):
        self.act.note(100.0, 2.0, 0.0)
        self.act.note(110.0, 0.0, 1.0)  # 10 s charging
        self.act.note(122.0, 0.0, 0.0)  # 12 s discharging
        since = self.act.since
        self.act.save()
        other = inv.Activity(path=self.path)
        other.load()
        self.assertAlmostEqual(other.charge_s, 10.0)
        self.assertAlmostEqual(other.disch_s, 12.0)
        self.assertAlmostEqual(other.since, since)

    def test_load_missing_file_keeps_zeros(self):
        self.act.load()
        self.assertEqual(self.act.charge_s, 0.0)
        self.assertEqual(self.act.disch_s, 0.0)

    def test_gap_over_15s_is_not_counted(self):
        self.act.note(100.0, 2.0, 0.0)
        self.act.note(130.0, 2.0, 0.0)
        self.assertEqual(self.act.charge_s, 0.0)


class ResetTalliesApi(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "tallies.json")
        self.act = inv.Activity(path=self.path)
        self.act.note(100.0, 4.0, 0.0)
        self.act.note(112.0, 0.0, 0.0)
        inv.activity = self.act
        with inv.api_lock:
            inv.api_state["charge_s"] = self.act.charge_s
            inv.api_state["disch_s"] = self.act.disch_s
            inv.api_state["tallies_since"] = self.act.since

    def test_reset_tallies_zeros_and_persists(self):
        payload = inv.reset_tallies()
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["charge_s"], 0.0)
        self.assertEqual(payload["disch_s"], 0.0)
        self.assertIsNotNone(payload["since"])
        self.assertEqual(self.act.charge_s, 0.0)
        self.assertEqual(self.act.disch_s, 0.0)
        with inv.api_lock:
            self.assertEqual(inv.api_state["charge_s"], 0.0)
            self.assertEqual(inv.api_state["disch_s"], 0.0)
            self.assertEqual(inv.api_state["tallies_since"], payload["since_epoch"])
        self.assertTrue(os.path.isfile(self.path))
        loaded = inv.Activity(path=self.path)
        loaded.load()
        self.assertEqual(loaded.charge_s, 0.0)
        self.assertEqual(loaded.disch_s, 0.0)
        self.assertAlmostEqual(loaded.since, payload["since_epoch"])

    def test_snapshot_now_includes_tallies(self):
        snap = inv.snapshot_now()
        self.assertIn("tallies", snap)
        self.assertAlmostEqual(snap["tallies"]["charge_s"], 12.0)
        charging = next(f for f in snap["fields"] if f["label"] == "Charging")
        discharging = next(f for f in snap["fields"] if f["label"] == "Discharging")
        self.assertEqual(charging["number"], 0.2)  # 12 s = 0.2 min
        self.assertEqual(discharging["number"], 0.0)


if __name__ == "__main__":
    unittest.main()
