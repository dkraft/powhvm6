#!/usr/bin/env python3
"""Offline tests for energy metering (no serial, no inverter)."""
import sys
import tempfile
import time
import types
import unittest
from collections import deque
from pathlib import Path

sys.modules.setdefault("serial", types.ModuleType("serial"))

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))


def load_script():
    import importlib.util
    path = ROOT / "hdmi-inverter.py"
    spec = importlib.util.spec_from_file_location("hdmi_inverter_energy", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


inv = load_script()
T0 = 1_800_000_000.0  # fixed wall clock, minute aligned (divisible by 60)


class EnergyMeterTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "energy.db")
        self.m = inv.EnergyMeter(self.path)
        self.addCleanup(lambda: self.m.db and self.m.db.close())

    def feed(self, m, start, seconds, volts=52.0, chg=0.0, dis=0.0, load=200.0, pv=0.0, step=2.0):
        t = 0.0
        while t <= seconds:
            m.note(1000.0 + start + t, T0 + start + t, volts, chg, dis, load, pv, 5.0)
            t += step

    def test_wh_integration_and_power(self):
        # 10 A charge at 50 V for 58 s = 500 W -> 8.06 Wh
        self.feed(self.m, 0, 58, volts=50.0, chg=10.0, load=100.0, pv=30.0)
        b = self.m.cur
        self.assertAlmostEqual(b["wh_in"], 500.0 * 58 / 3600, places=2)
        self.assertAlmostEqual(b["wh_load"], 100.0 * 58 / 3600, places=2)
        self.assertAlmostEqual(b["wh_pv"], 30.0 * 58 / 3600, places=2)
        self.assertEqual(b["wh_out"], 0.0)
        s = self.m.summary(wall=T0 + 61)
        self.assertEqual(s["batt_in_w"], 500.0)
        self.assertEqual(s["batt_out_w"], 0.0)

    def test_gap_over_limit_is_not_integrated(self):
        self.m.note(1000.0, T0, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.note(1010.0, T0 + 10, 50.0, 10.0, 0.0, 0.0, 0.0)   # 10 s, counted
        self.m.note(1100.0, T0 + 100, 50.0, 10.0, 0.0, 0.0, 0.0)  # 90 s gap, skipped
        self.assertAlmostEqual(self.m.all_time()["wh_in"], 500.0 * 10 / 3600, places=3)

    def test_flush_on_new_minute_and_totals(self):
        self.feed(self.m, 0, 58, volts=50.0, dis=4.0)       # first minute, 200 W out
        self.m.note(1000.0 + 61, T0 + 61, 50.0, 0.0, 4.0, 0.0, 0.0)  # next minute
        rows = self.m.db.execute("SELECT * FROM energy_minute").fetchall()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["ts"], int(T0))
        self.assertAlmostEqual(rows[0]["wh_out"], 200.0 * 58 / 3600, places=2)
        self.assertAlmostEqual(self.m.tot["wh_out"], 200.0 * 58 / 3600, places=2)  # flushed minute only

    def test_tick_flushes_stale_minute_without_samples(self):
        self.feed(self.m, 0, 20, volts=50.0, chg=2.0)
        self.m.tick(T0 + 30)
        self.assertIsNotNone(self.m.cur)
        self.m.tick(T0 + 75)
        self.assertIsNone(self.m.cur)
        self.assertEqual(self.m.db.execute("SELECT COUNT(*) FROM energy_minute").fetchone()[0], 1)

    def test_restart_keeps_totals_and_merges_same_minute(self):
        self.feed(self.m, 0, 20, volts=50.0, chg=2.0)
        self.m.flush_partial()
        first = self.m.all_time()["wh_in"]
        m2 = inv.EnergyMeter(self.path)
        self.assertAlmostEqual(m2.all_time()["wh_in"], first, places=4)
        # same minute again after the "restart": the row is merged, not duplicated
        m2.note(2000.0, T0 + 30, 50.0, 2.0, 0.0, 0.0, 0.0)
        m2.note(2010.0, T0 + 40, 50.0, 2.0, 0.0, 0.0, 0.0)
        m2.flush_partial()
        rows = m2.db.execute("SELECT * FROM energy_minute").fetchall()
        self.assertEqual(len(rows), 1)
        self.assertAlmostEqual(rows[0]["wh_in"], first + 100.0 * 10 / 3600, places=3)
        self.assertEqual(rows[0]["n"], 11 + 2)

    def test_today_7d_all_time(self):
        day = inv.local_midnight(T0)
        # a minute yesterday and a minute today
        self.m.note(1.0, day - 3600, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.note(11.0, day - 3600 + 10, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.flush_partial()
        self.m.note(100.0, day + 3600, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.note(110.0, day + 3600 + 10, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.flush_partial()
        one = 500.0 * 10 / 3600
        api = self.m.api(wall=day + 7200)
        self.assertAlmostEqual(api["today"]["wh_in"], one, places=2)
        self.assertAlmostEqual(api["last_7d"]["wh_in"], 2 * one, places=2)
        self.assertAlmostEqual(api["all_time"]["wh_in"], 2 * one, places=2)
        self.assertEqual(api["minutes_stored"], 2)
        self.assertTrue(api["db_ok"])

    def test_prune_keeps_all_time_total(self):
        old = T0 - 100 * 86400
        self.m.note(1.0, old, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.note(11.0, old + 10, 50.0, 10.0, 0.0, 0.0, 0.0)
        self.m.flush_partial()
        total = self.m.all_time()["wh_in"]
        self.m.prune(T0)
        self.assertEqual(self.m.db.execute("SELECT COUNT(*) FROM energy_minute").fetchone()[0], 0)
        self.assertAlmostEqual(self.m.all_time()["wh_in"], total, places=4)

    def test_minutes_endpoint_rows(self):
        self.feed(self.m, 0, 58, volts=50.0, chg=2.0, load=150.0)
        self.m.flush_partial()
        out = self.m.minutes(10, wall=T0 + 90)
        self.assertEqual(len(out["rows"]), 1)
        r = out["rows"][0]
        self.assertEqual(r["ts"], int(T0))
        self.assertAlmostEqual(r["in_w"], 100.0, places=1)
        self.assertAlmostEqual(r["load_w"], 150.0, places=1)
        self.assertAlmostEqual(r["v"], 50.0, places=1)

    def test_seed_history_after_restart(self):
        self.feed(self.m, 0, 58, volts=50.0, chg=3.0, load=120.0)
        self.m.flush_partial()
        m2 = inv.EnergyMeter(self.path)
        hist, ext = deque(), deque()
        now_wall, now_mono = T0 + 600, 5000.0
        added = m2.seed_history(hist, ext, now_wall, now_mono)
        self.assertEqual(added, inv.ENERGY_SEED_PER_MINUTE)
        self.assertEqual(len(hist), len(ext))
        stamps = [h[0] for h in hist]
        self.assertEqual(stamps, sorted(stamps))
        self.assertLess(stamps[-1], now_mono)
        self.assertAlmostEqual(hist[0][2], 3.0, places=2)      # charge A
        self.assertAlmostEqual(ext[0][2], 120.0, places=1)     # load W
        # never overwrites live data
        self.assertEqual(m2.seed_history(hist, ext, now_wall, now_mono), 0)

    def test_db_failure_keeps_ram_metering(self):
        m = inv.EnergyMeter(str(Path(self.tmp.name) / "no" / "such" / "dir" / "e.db"))
        self.assertIsNone(m.db)
        self.feed(m, 0, 20, volts=50.0, chg=2.0)
        m.tick(T0 + 120)
        self.assertGreater(m.all_time()["wh_in"], 0)
        self.assertFalse(m.api(wall=T0 + 130)["db_ok"])


class HistoryExtTests(unittest.TestCase):
    def test_remember_appends_ext_and_downsample_adds_fields(self):
        act = inv.Activity(path=str(Path(tempfile.mkdtemp()) / "t.json"))
        hist, ext = deque(), deque()
        regs = [0] * 45
        regs[5], regs[7], regs[8], regs[11], regs[4], regs[13] = 523, 2, 0, 200, 30, 4
        for _ in range(10):
            inv.remember(hist, regs, act, ext)
        self.assertEqual(len(hist), len(ext))
        inv.history.clear(); inv.history_ext.clear()
        inv.history.extend(hist); inv.history_ext.extend(ext)
        out = inv.downsample_history(points=5)
        self.assertEqual(len(out), 5)
        self.assertEqual(out[0]["batt_v"], 52.3)
        self.assertEqual(out[0]["load_w"], 200)
        self.assertEqual(out[0]["pv_w"], 30)
        self.assertEqual(out[0]["state"], "charging")
        inv.history.clear(); inv.history_ext.clear()

    def test_downsample_without_ext_still_works(self):
        inv.history.clear(); inv.history_ext.clear()
        now = time.monotonic()
        for i in range(6):
            inv.history.append((now - 12 + 2 * i, 4, 0, 0))
        out = inv.downsample_history(points=3)
        self.assertEqual(len(out), 3)
        self.assertNotIn("batt_v", out[0])
        inv.history.clear()

    def test_energy_request_routing(self):
        inv.energy = None
        code, _ = inv.handle_energy_request("/api/v1/energy", "")
        self.assertEqual(code, 503)
        tmp = tempfile.mkdtemp()
        inv.energy = inv.EnergyMeter(str(Path(tmp) / "e.db"))
        try:
            self.assertEqual(inv.handle_energy_request("/api/v1/energy", "")[0], 200)
            self.assertEqual(inv.handle_energy_request("/api/v1/energy/minutes", "minutes=5")[0], 200)
            self.assertEqual(inv.handle_energy_request("/api/v1/energy/minutes", "minutes=x")[0], 400)
        finally:
            inv.energy = None


if __name__ == "__main__":
    unittest.main()
