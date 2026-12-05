#!/usr/bin/env python3
"""Offline tests for battery cycle detection (no serial, no inverter)."""
import json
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
    spec = importlib.util.spec_from_file_location("hdmi_inverter_cycles", ROOT / "hdmi-inverter.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


inv = load_script()
T0 = 1_800_000_000.0


class CycleTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "cycles.db")
        self.c = inv.CycleTracker(self.path)
        self.addCleanup(lambda: self.c.db and self.c.db.close())
        self.t = 0.0
        inv.cycles = self.c
        self.addCleanup(lambda: setattr(inv, "cycles", None))

    def run_for(self, seconds, volts=51.0, chg=0.0, dis=0.0, load=300.0, pv=0.0, grid=True, mode=0):
        end = self.t + seconds
        while self.t < end:
            self.c.note(5000.0 + self.t, T0 + self.t, volts, chg, dis, load, pv, 10.0, 60.0, grid, mode)
            self.c.tick(5000.0 + self.t, T0 + self.t)
            self.t += 2.0

    def last(self, typ="consumption", **kw):
        return self.c.last(typ, **kw)

    def test_idle_makes_no_cycle(self):
        self.run_for(600)
        self.assertIsNone(self.last()["cycle"])
        self.assertFalse(self.c.brief()["active"])

    def test_discharge_cycle_summary(self):
        self.run_for(120)                                   # idle on grid
        self.run_for(600, volts=50.0, dis=6.0)              # 6 A out at 50 V = 300 W for 10 min
        self.assertTrue(self.c.brief()["active"])
        self.run_for(30, volts=52.0)                        # not yet 60 s of idle
        self.assertTrue(self.c.brief()["active"])
        self.run_for(60, volts=52.0)
        self.assertFalse(self.c.brief()["active"])
        r = self.last()
        cyc = r["cycle"]
        self.assertEqual(cyc["trigger"], "discharge")
        self.assertEqual(cyc["end_reason"], "idle")
        self.assertFalse(cyc["active"])
        self.assertAlmostEqual(cyc["start_epoch"], T0 + 120, delta=1)
        self.assertAlmostEqual(cyc["duration_s"], 600, delta=6)  # ends where the idle began
        self.assertAlmostEqual(cyc["wh_out"], 300.0 * 600 / 3600, delta=1.5)
        self.assertAlmostEqual(cyc["ah_out"], 6.0 * 600 / 3600, delta=0.05)
        self.assertEqual(cyc["v_start"], 50.0)
        self.assertEqual(cyc["v_min"], 50.0)
        self.assertGreaterEqual(cyc["v_max"], 50.0)
        self.assertGreaterEqual(r["series_minutes"], 10)
        self.assertTrue(all(p["out_w"] is not None for p in r["series"]))
        self.assertGreater(max(p["out_w"] for p in r["series"]), 250)

    def test_grid_loss_starts_without_discharge(self):
        self.run_for(300, grid=False, mode=0)
        self.assertTrue(self.c.brief()["active"])
        self.run_for(70, grid=True)
        cyc = self.last()["cycle"]
        self.assertEqual(cyc["trigger"], "grid_loss")
        self.assertTrue(cyc["grid_lost"])
        self.assertEqual(cyc["wh_out"], 0.0)

    def test_sbu_starts_and_charging_ends(self):
        self.run_for(300, mode=2)
        self.assertTrue(self.c.brief()["active"])
        self.assertEqual(self.c.brief()["since_epoch"], T0)
        self.run_for(70, chg=5.0, mode=2)
        self.assertFalse(self.c.brief()["active"])
        self.assertEqual(self.last()["cycle"]["trigger"], "sbu")
        self.assertEqual(self.last()["cycle"]["end_reason"], "charging")
        # SBU while the pack is charging must not immediately restart a cycle
        self.run_for(200, chg=5.0, mode=2)
        self.assertFalse(self.c.brief()["active"])

    def test_blip_under_start_hold_is_ignored(self):
        self.run_for(20, dis=8.0)
        self.run_for(300)
        self.assertIsNone(self.last()["cycle"])

    def test_too_short_cycle_is_dropped(self):
        self.run_for(40, dis=8.0)          # confirmed at 30 s...
        self.run_for(200)                  # ...ends ~60 s later, total well under CYCLE_MIN_S? (~40 s)
        self.assertIsNone(self.last()["cycle"])

    def test_data_gap_closes_cycle(self):
        self.run_for(300, dis=5.0)
        self.assertTrue(self.c.brief()["active"])
        self.c.tick(5000.0 + self.t + 200, T0 + self.t + 200)
        self.assertFalse(self.c.brief()["active"])
        self.assertEqual(self.last()["cycle"]["end_reason"], "data_gap")

    def test_restart_closes_open_cycle_at_checkpoint(self):
        self.run_for(400, dis=5.0)
        self.c.flush_partial()
        self.c.db.close()
        c2 = inv.CycleTracker(self.path)
        self.addCleanup(lambda: c2.db and c2.db.close())
        inv.cycles = c2
        cyc = c2.last("consumption")["cycle"]
        self.assertEqual(cyc["end_reason"], "restart")
        self.assertFalse(cyc["active"])
        self.assertGreater(cyc["duration_s"], 300)
        self.assertFalse(c2.brief()["active"])

    def test_active_cycle_reported_live(self):
        self.run_for(300, volts=50.0, dis=4.0)
        r = self.last()
        self.assertTrue(r["cycle"]["active"])
        self.assertIsNone(r["cycle"]["end"])
        self.assertGreater(r["cycle"]["wh_out"], 10)
        self.assertGreaterEqual(r["series_minutes"], 4)

    def test_calibration_empty_then_readable(self):
        r = self.last("calibration")
        self.assertTrue(r["ok"])
        self.assertIsNone(r["cycle"])
        self.assertEqual(r["series"], [])
        self.assertEqual(r["phases_schema"], ["charge", "rest_top", "nudge_top", "await_confirm", "measure_top",
                                             "discharge", "nudge_bottom", "rest_bottom", "recharge"])
        phases = [{"name": "charge", "start": T0, "end": T0 + 3600, "wh_in": 900.0},
                  {"name": "rest_top", "start": T0 + 3600, "end": T0 + 5400, "rested_v": 53.4}]
        self.c.db.execute(
            "INSERT INTO cycle (id,type,start_ts,end_ts,last_ts,status,v_start,v_end,v_min,v_max,wh_out,ah_out,phases,rest_top_v,rest_bottom_v)"
            " VALUES (100,'calibration',?,?,?,'done',48.0,53.4,48.0,57.0,9800,190,?,53.4,50.1)",
            (T0, T0 + 7200, T0 + 7200, json.dumps(phases)))
        self.c.db.execute(
            "INSERT INTO cycle_minute (cycle_id,ts,phase,n,v,v_min,v_max,in_w,out_w,load_w,pv_w,pct,soc,wh_in,wh_out,ah_in,ah_out)"
            " VALUES (100,?, 'charge',30,55.0,54.9,55.1,500,0,100,0,5,70,8,0,0.2,0)", (int(T0),))
        r = self.last("calibration")
        cyc = r["cycle"]
        self.assertEqual(cyc["type"], "calibration")
        self.assertEqual([p["name"] for p in cyc["phases"]], ["charge", "rest_top"])
        self.assertEqual(cyc["rest_top_v"], 53.4)
        self.assertEqual(cyc["rest_bottom_v"], 50.1)
        self.assertEqual(r["series"][0]["phase"], "charge")
        # consumption is unaffected
        self.assertIsNone(self.last("consumption")["cycle"])

    def test_series_downsample_limits_points(self):
        self.run_for(3 * 3600, dis=3.0)
        r = self.c.last("consumption", points=50)
        self.assertLessEqual(len(r["series"]), 50)
        self.assertGreater(len(r["series"]), 40)
        ts = [p["t"] for p in r["series"]]
        self.assertEqual(ts, sorted(ts))

    def test_prune_keeps_newest(self):
        for i in range(3):
            self.run_for(300, dis=5.0)
            self.run_for(100)
        self.assertEqual(len(self.c.list("consumption")["cycles"]), 3)
        old_keep = inv.CYCLE_KEEP_CONSUMPTION
        inv.CYCLE_KEEP_CONSUMPTION = 2
        try:
            self.c.prune()
        finally:
            inv.CYCLE_KEEP_CONSUMPTION = old_keep
        rows = self.c.list("consumption")["cycles"]
        self.assertEqual(len(rows), 2)
        n = self.c.db.execute("SELECT COUNT(DISTINCT cycle_id) FROM cycle_minute").fetchone()[0]
        self.assertEqual(n, 2)

    def test_endpoint_routing(self):
        h = inv.handle_cycles_request
        code, p = h("/api/v1/cycles/last", "type=consumption")
        self.assertEqual(code, 200)
        self.assertIsNone(p["cycle"])
        self.assertEqual(h("/api/v1/cycles/last", "type=nope")[0], 400)
        self.assertEqual(h("/api/v1/cycles/last", "points=x")[0], 400)
        self.assertEqual(h("/api/v1/cycles", "")[0], 200)
        self.assertEqual(h("/api/v1/cycles/last", "type=calibration")[1]["type"], "calibration")
        inv.cycles = None
        self.assertEqual(h("/api/v1/cycles/last", "")[0], 503)

    def test_db_failure_disables_quietly(self):
        c = inv.CycleTracker("/nonexistent-dir/x/cycles.db")
        self.assertIsNone(c.db)
        c.note(1.0, T0, 50.0, 0.0, 5.0, 0.0, 0.0, 0.0, 0.0, True, 0)   # must not raise
        c.tick(2.0, T0)
        self.assertFalse(c.last("consumption")["ok"])


if __name__ == "__main__":
    unittest.main()
