#!/usr/bin/env python3
"""Offline tests for the calibration run (v1.18, v1.20 sequence and config) and counted SoC.

Everything runs against a mock inverter (dict of settings) and a mock chargectl service.
No serial port, no Modbus, no real inverter writes."""
import http.client
import json
import sys
import tempfile
import threading
import types
import unittest
from pathlib import Path

sys.modules.setdefault("serial", types.ModuleType("serial"))
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))


def load_script():
    import importlib.util
    spec = importlib.util.spec_from_file_location("hdmi_inverter_cal", ROOT / "hdmi-inverter.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


inv = load_script()
T0 = 1_800_000_000.0
NORMAL = {"output_source_priority": 0, "charger_source_priority": 2, "max_ac_charge_current": 2,
          "bulk_charge_voltage": 53.6, "float_charge_voltage": 53.2, "back_to_grid_voltage": 51}


class MockInverter:
    def __init__(self):
        self.values = dict(NORMAL)
        self.writes = []            # (key, value, ok)
        self.fail = {}              # key -> number of upcoming writes that don't read back

    def read(self, key):
        return self.values.get(key)

    def write(self, key, value):
        assert key in inv.CAL_SNAPSHOT_KEYS, f"unexpected write to {key}"
        if self.fail.get(key, 0) > 0:
            self.fail[key] -= 1
            self.writes.append((key, value, False))
            return {"ok": False, "message": "reads back old value"}
        # the real relation checks
        if key == "bulk_charge_voltage" and value < self.values["float_charge_voltage"] - 1e-6:
            self.writes.append((key, value, False))
            return {"ok": False, "message": "bulk below float"}
        if key == "float_charge_voltage" and value > self.values["bulk_charge_voltage"] + 1e-6:
            self.writes.append((key, value, False))
            return {"ok": False, "message": "float above bulk"}
        self.values[key] = value
        self.writes.append((key, value, True))
        return {"ok": True, "readback": value}


class MockService:
    def __init__(self, active=True):
        self.running = active
        self.calls = []

    def __call__(self, action):
        self.calls.append(action)
        if action == "is-active":
            return self.running
        if action == "stop":
            self.running = False
        if action == "start":
            self.running = True
        return True


class CalTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        d = Path(self.tmp.name)
        self.state = str(d / "cal.json")
        self.cycles = inv.CycleTracker(str(d / "cycles.db"))
        self.addCleanup(lambda: self.cycles.db and self.cycles.db.close())
        self.soc = inv.SocCounter(str(d / "soc.json"))
        self.inv = MockInverter()
        self.svc = MockService()
        self.t = 0.0
        self.cal = self.make()

    def make(self):
        return inv.Calibrator(state_path=self.state, read_setting=self.inv.read, service=self.svc,
                              cycles_store=self.cycles, soc=self.soc, clock=lambda: T0 + self.t,
                              sleep=lambda s: None, monotonic=lambda: 1000.0 + self.t)

    def sample(self, v=52.3, chg=0.0, dis=0.0, grid=True, fault=0, load=300.0):
        return {"mono": 1000.0 + self.t, "wall": T0 + self.t, "v": v, "chg": chg, "dis": dis, "load_w": load,
                "pv_w": 0.0, "pct": 5.0, "soc": 60.0, "grid": grid, "fault": fault,
                "out_mode": self.inv.values["output_source_priority"],
                "chg_mode": self.inv.values["charger_source_priority"]}

    def feed(self, seconds, step=2.0, cal=None, **kw):
        cal = cal or self.cal
        end = self.t + seconds
        while self.t < end:
            s = self.sample(**kw)
            cal.step(s, self.inv.write)
            self.cycles.note(s["mono"], s["wall"], s["v"], s["chg"], s["dis"], s["load_w"], 0.0, 5.0, 60.0,
                             s["grid"], s["out_mode"])
            self.soc.note(s["mono"], s["wall"], s["v"], s["chg"], s["dis"])
            self.t += step

    def start(self):
        self.feed(4)                                   # give it a reading
        tok = self.cal.status()["confirm_token"]
        code, _ = self.cal.request_start(tok)
        self.assertEqual(code, 202)
        self.feed(2)
        self.assertTrue(self.cal.active)

    def phase(self):
        return self.cal.run["phase"] if self.cal.run else "idle"

    # ---------------------------------------------------------------
    def test_idle_never_writes(self):
        self.feed(3600)
        self.assertEqual(self.inv.writes, [])
        self.assertEqual(self.svc.calls, [])
        st = self.cal.status()
        self.assertEqual(st["state"], "idle")
        self.assertTrue(st["can_start"])
        self.assertTrue(st["confirm_token"])

    def test_plan_lists_every_write(self):
        self.feed(4)
        plan = self.cal.status()["plan"]
        texts = {p["phase"]: [w["text"] for w in p["writes"]] for p in plan["phases"]}
        self.assertEqual(texts["charge"], ["AC chg max: 2 A -> 10 A", "Bulk (CV): 53.6 V -> 57 V",
                                           "Float: 53.2 V -> 57 V", "Charge mode: Only solar -> Solar + utility"])
        self.assertEqual(texts["rest_top"], ["Charge mode: Solar + utility -> Only solar", "Float: 57 V -> 53.2 V",
                                             "Bulk (CV): 57 V -> 53.6 V", "AC chg max: 10 A -> 2 A"])
        self.assertEqual(texts["nudge_top"], ["To grid: 51 V -> 48 V", "Output mode: Utility first -> SBU priority"])
        self.assertEqual(texts["await_confirm"], ["Output mode: SBU priority -> Utility first", "To grid: 48 V -> 51 V"])
        self.assertEqual(texts["measure_top"], [])
        self.assertEqual(texts["discharge"], ["To grid: 51 V -> 48 V", "Output mode: Utility first -> SBU priority"])
        self.assertEqual(texts["nudge_bottom"], ["Output mode: SBU priority -> Utility first", "To grid: 48 V -> 51 V",
                                                 "Charge mode: Only solar -> Solar + utility"])
        self.assertEqual(texts["rest_bottom"], ["Charge mode: Solar + utility -> Only solar"])
        self.assertEqual(len(texts["recharge"]), 4)
        self.assertEqual(plan["write_count"], 22)
        self.assertLessEqual(2 * plan["write_count"], inv.CAL_MAX_WRITES + 22)   # retries fit with room
        self.assertEqual([r["key"] for r in plan["restore"]],
                         ["charger_source_priority", "float_charge_voltage", "bulk_charge_voltage", "max_ac_charge_current"])
        self.assertTrue(any("Peak charge voltage: 57 V" in c for c in plan["config_lines"]))
        self.assertEqual(plan["derived"], {"over_v": 57.3, "abort_v": 47.0, "tail_v": 56.8, "to_grid_v": 48})
        self.assertEqual(self.inv.writes, [])

    def test_start_needs_fresh_token_and_preconditions(self):
        self.assertEqual(self.cal.request_start("nope")[0], 403)      # no token minted yet
        tok = self.cal.token()
        self.assertEqual(self.cal.request_start("wrong")[0], 403)
        self.assertEqual(self.cal.request_start(tok)[0], 409)          # no reading yet
        self.feed(4, grid=False)
        tok = self.cal.token()
        code, p = self.cal.request_start(tok)
        self.assertEqual(code, 409)
        self.assertIn("grid is down", p["problems"])
        self.feed(4)
        tok = self.cal.token()
        self.assertEqual(self.cal.request_start(tok)[0], 202)
        self.assertEqual(self.cal.request_start(tok)[0], 403)          # token is single use
        self.assertEqual(self.inv.writes, [])                         # nothing until the poll thread runs

    # helpers for the v1.20 sequence
    def to_await(self, tail=True):
        self.start()
        if tail:
            self.feed(130, v=56.9, chg=3.0)                            # normal 4 A tail
        self.assertEqual(self.phase(), "rest_top")
        self.feed_until_change(61 * 60, v=53.45)
        self.assertEqual(self.phase(), "nudge_top")
        self.feed(8 * 60, v=53.3, dis=10.0)                             # ~530 W -> 50 Wh in ~6 min
        self.assertEqual(self.phase(), "await_confirm")

    def feed_until_change(self, seconds, **kw):
        ph, end = self.phase(), self.t + seconds
        while self.t < end and self.phase() == ph:
            self.feed(2, **kw)

    def to_discharge(self):
        self.to_await()
        self.feed(6 * 60, v=53.4)
        tok = self.cal.status()["continue_token"]
        self.assertEqual(self.cal.request_continue(tok)[0], 202)
        self.feed(2, v=53.4)
        self.feed_until_change(6 * 60, v=53.4)
        self.assertEqual(self.phase(), "discharge")

    def test_full_run(self):
        self.start()
        self.assertEqual(self.svc.calls[:2], ["is-active", "stop"])
        self.assertFalse(self.svc.running)
        self.assertEqual(self.phase(), "charge")
        self.assertEqual(self.inv.values["bulk_charge_voltage"], 57.0)
        self.assertEqual(self.inv.values["float_charge_voltage"], 57.0)
        self.assertEqual(self.inv.values["max_ac_charge_current"], 10)
        self.assertEqual(self.inv.values["charger_source_priority"], 1)
        self.feed(3 * 3600, v=55.0, chg=10.0)
        self.assertEqual(self.phase(), "charge")
        self.feed(60, v=56.9, chg=4.0)
        self.assertEqual(self.phase(), "charge")                       # tail must hold 2 min
        self.feed(130, v=56.9, chg=3.0)
        self.assertEqual(self.phase(), "rest_top")
        self.assertEqual(self.cal.run["top"]["end_by"], "tail")
        self.assertEqual(self.soc.api()["pct"], 100.0)                 # 100% counted at the top end
        self.assertEqual(self.inv.values["bulk_charge_voltage"], 53.6)
        self.assertEqual(self.inv.values["charger_source_priority"], 2)
        self.feed(50 * 60, v=53.6)
        self.assertEqual(self.phase(), "rest_top")                     # min 60 min
        self.feed_until_change(15 * 60, v=53.45)
        self.assertEqual(self.phase(), "nudge_top")
        self.assertEqual(self.inv.values["output_source_priority"], 2)
        self.assertEqual(self.inv.values["back_to_grid_voltage"], 48)
        self.feed(8 * 60, v=53.3, dis=10.0)
        self.assertEqual(self.phase(), "await_confirm")
        self.assertEqual(self.inv.values["output_source_priority"], 0)
        self.assertEqual(self.inv.values["back_to_grid_voltage"], 51)
        self.assertAlmostEqual(self.cal.run["top"]["nudge_wh"], 50.0, delta=3.0)
        self.assertLess(self.soc.api()["pct"], 100.0)                  # nudge counted off the top
        n = len(self.inv.writes)
        self.feed(6 * 3600, v=53.4)                                     # waits as long as it takes
        self.assertEqual(self.phase(), "await_confirm")
        self.assertEqual(len(self.inv.writes), n)                       # no writes while waiting
        st = self.cal.status()
        self.assertTrue(st["awaiting_confirm"])
        self.assertEqual(st["run"]["reconnect"]["text"], "Pack steady, BMS reconnected")
        self.assertEqual(self.cal.request_continue(st["continue_token"])[0], 202)
        self.feed(2, v=53.4)
        self.assertEqual(self.phase(), "measure_top")
        self.feed_until_change(4 * 60, v=53.4)
        self.assertEqual(self.phase(), "discharge")                    # already stable: 2 min sample
        mt = self.cal.run["phases"][-2]
        self.assertLessEqual(mt["end"] - mt["start"], 130)
        self.assertAlmostEqual(self.cal.run["rest_top_v"], 53.4, places=2)
        self.feed(10 * 3600, v=51.5, dis=19.0, grid=True)               # 190 Ah out
        self.assertEqual(self.phase(), "discharge")
        v = 51.5
        while v > 48.0:                                                 # the knee: falls ~0.1 V per 10 s
            self.feed(10, v=v, dis=19.0)
            v -= 0.1
        self.assertEqual(self.phase(), "discharge")
        self.feed(30, v=47.9, dis=19.0)
        self.assertEqual(self.phase(), "nudge_bottom")
        self.assertEqual(self.cal.run["bottom"]["end_by"], "floor")
        self.assertAlmostEqual(self.cal.run["capacity_ah"], 193.0, delta=1.0)   # + top nudge + knee ramp
        self.assertEqual(self.inv.values["output_source_priority"], 0)
        self.assertEqual(self.inv.values["back_to_grid_voltage"], 51)
        self.assertEqual(self.inv.values["charger_source_priority"], 1)
        self.assertEqual(self.inv.values["max_ac_charge_current"], 2)
        self.feed(40 * 60, v=50.0, chg=2.0)                             # 100 W -> 50 Wh in 30 min
        self.assertEqual(self.phase(), "rest_bottom")
        self.assertEqual(self.inv.values["charger_source_priority"], 2)
        self.feed(65 * 60, v=50.2)
        self.assertEqual(self.phase(), "recharge")
        self.assertAlmostEqual(self.cal.run["rest_bottom_v"], 50.2, places=2)
        self.assertAlmostEqual(self.soc.api()["capacity_ah"], 193.0, delta=1.0)
        self.assertTrue(self.soc.api()["calibrated"])
        self.feed(5 * 3600, v=55.0, chg=10.0)
        self.feed(130, v=56.9, chg=2.0)
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.inv.values, NORMAL)
        self.assertTrue(self.svc.running)
        self.assertEqual(self.svc.calls[-1], "start")
        last = self.cal.status()["last_run"]
        self.assertEqual(last["status"], "done")
        phases = ["charge", "rest_top", "nudge_top", "await_confirm", "measure_top", "discharge",
                  "nudge_bottom", "rest_bottom", "recharge"]
        self.assertEqual(last["phases"], phases)
        self.assertEqual(last["writes"], 22)
        self.assertTrue(all(ok for _, _, ok in self.inv.writes))
        self.assertEqual(len(self.inv.writes), 22 + 4)                  # + 4 restore writes
        r = self.cycles.last("calibration")
        cyc = r["cycle"]
        self.assertEqual(cyc["status"], "done")
        self.assertEqual([p["name"] for p in cyc["phases"]], phases)
        self.assertEqual(cyc["top_end"], "tail")
        self.assertEqual(cyc["bottom_end"], "floor")
        self.assertAlmostEqual(cyc["rest_top_v"], 53.4, places=2)
        self.assertAlmostEqual(cyc["top_settled_v"], 53.45, places=2)
        self.assertTrue(r["series"])
        self.assertIsNone(self.cycles.last("consumption")["cycle"])
        self.assertFalse(self.cycles.suppress)

    def test_top_flap_current_drop_ends_charge(self):
        self.start()
        self.feed(600, v=55.6, chg=9.0)
        self.assertEqual(self.phase(), "charge")
        n = len(self.inv.writes)
        for i in range(10):                                            # BMS opens: 0 A, pack bounces
            self.feed(2, v=57.4 if i % 2 else 55.3, chg=0.0)
        self.assertEqual(self.phase(), "rest_top")
        top = self.cal.run["top"]
        self.assertEqual(top["end_by"], "bms_cutoff")
        self.assertGreaterEqual(top["cut_v"], 57.0)
        self.assertEqual(self.inv.writes[n][:2], ("charger_source_priority", 2))   # Only solar first
        self.assertEqual(self.soc.api()["pct"], 100.0)

    def test_top_flap_voltage_swing(self):
        self.start()
        self.feed(600, v=56.0, chg=6.0)
        self.feed(20, v=56.9, chg=5.0)
        self.feed(6, v=55.9, chg=5.0)                                  # falls 1.0 V while "charging"
        self.assertEqual(self.phase(), "rest_top")
        self.assertEqual(self.cal.run["top"]["trigger"], "voltage_swing")

    def test_gradual_taper_is_not_a_flap(self):
        self.start()
        a, v = 9.0, 55.5
        while a > 0.6:                                                  # 9 A -> 0.6 A over ~40 min, climbing
            self.feed(60, v=v, chg=a)
            a -= 0.2
            v = min(56.7, v + 0.03)
        self.assertEqual(self.phase(), "charge")
        self.feed(130, v=56.9, chg=0.5)
        self.assertEqual(self.phase(), "rest_top")
        self.assertEqual(self.cal.run["top"]["end_by"], "tail")

    def test_await_continue_rules_and_rest_again(self):
        self.to_await()
        st = self.cal.status()
        tok = st["continue_token"]
        self.assertEqual(self.cal.request_continue("wrong")[0], 403)
        self.assertEqual(self.cal.request_continue(tok, "bogus")[0], 400)
        self.assertEqual(self.cal.request_continue(tok, "rest_again")[0], 202)
        self.assertEqual(self.cal.request_continue(tok)[0], 403)        # single use
        n = len(self.inv.writes)
        self.feed(4)
        self.assertEqual(self.phase(), "rest_top")
        self.feed(61 * 60, v=53.4)
        self.assertEqual(self.phase(), "await_confirm")                # no second nudge
        self.assertEqual(len(self.inv.writes), n)                       # rest again writes nothing
        self.assertEqual(self.cal.request_continue(tok)[0], 403)        # token was single use
        self.cal.request_cancel()
        self.feed(2)
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.inv.values, NORMAL)

    def test_continue_refused_when_not_waiting(self):
        self.start()
        self.assertEqual(self.cal.request_continue("x")[0], 409)

    def test_unsteady_pack_after_nudge_is_reported(self):
        self.to_await()
        for i in range(160):
            self.feed(2, v=53.3 if i % 2 else 53.8)
        rc = self.cal.status()["run"]["reconnect"]
        self.assertFalse(rc["steady"])
        self.assertIn("Still unsteady", rc["text"])

    def test_small_load_nudge_moves_on_at_cap(self):
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.feed(61 * 60, v=53.45)
        self.feed(46 * 60, v=53.3, dis=0.5, load=30.0)                  # ~27 W: under 50 Wh in 45 min
        self.assertEqual(self.phase(), "await_confirm")
        self.assertIn("load too small", self.cal.run["top"]["nudge_note"])

    def test_measure_waits_for_stability(self):
        self.to_await()
        tok = self.cal.status()["continue_token"]
        self.cal.request_continue(tok)
        v = 53.6
        for _ in range(20):
            self.feed(60, v=v)
            v -= 0.01                                                   # still drifting 10 mV/min
        self.assertEqual(self.phase(), "measure_top")
        self.assertIsNone(self.cal.run["rest_top_v"])
        for _ in range(14 * 30):
            self.feed(2, v=53.4)
            if self.phase() != "measure_top":
                break
        self.assertEqual(self.phase(), "discharge")
        self.assertAlmostEqual(self.cal.run["rest_top_v"], 53.4, places=2)

    def test_bottom_bms_cutoff_voltage_drop(self):
        self.to_discharge()
        self.feed(600, v=51.5, dis=19.0)
        self.feed(2, v=49.6, dis=19.0)
        self.assertEqual(self.phase(), "nudge_bottom")
        self.assertEqual(self.cal.run["bottom"]["end_by"], "bms_cutoff")
        self.assertEqual(self.inv.values["output_source_priority"], 0)

    def test_bottom_battery_left_output(self):
        self.to_discharge()
        self.feed(600, v=51.5, dis=19.0)
        self.feed(20, v=51.3, dis=0.0, load=400.0)
        self.assertEqual(self.phase(), "nudge_bottom")
        self.assertEqual(self.cal.run["bottom"]["trigger"], "battery_left_output")

    def test_bottom_pack_disconnect_goes_to_nudge_not_abort(self):
        self.to_discharge()
        self.feed(600, v=51.5, dis=19.0)
        self.feed(2, v=0.0, dis=0.0)
        self.assertEqual(self.phase(), "nudge_bottom")
        self.feed(60, v=49.0, chg=2.0)
        self.assertEqual(self.phase(), "nudge_bottom")

    def test_config_validation_lock_and_use(self):
        code, p = self.cal.config_request("GET", None)
        self.assertEqual(code, 200)
        self.assertEqual(p["config"]["peak_v"], 57.0)
        self.assertEqual(self.cal.config_request("POST", {"peak_v": 57.3})[0], 400)     # above 57.2
        self.assertEqual(self.cal.config_request("POST", {"cutoff_v": 46.0})[0], 400)   # below 46.4
        self.assertEqual(self.cal.config_request("POST", {"ac_charge_a": 15})[0], 400)
        self.assertEqual(self.cal.config_request("POST", {"nudge_wh": 5})[0], 400)
        self.assertEqual(self.cal.config_request("POST", {"flap_to_a": 2.0, "flap_from_a": 2.0})[0], 400)
        self.assertEqual(self.cal.config_request("POST", {"bogus": 1})[0], 400)
        code, p = self.cal.config_request("POST", {"peak_v": 56.5, "cutoff_v": 46.4, "ac_charge_a": 20, "nudge_wh": 80})
        self.assertEqual(code, 200, p)
        self.assertEqual(p["derived"], {"over_v": 56.8, "abort_v": 46.0, "tail_v": 56.3, "to_grid_v": 47})
        self.assertEqual(inv.CalConfig(self.cal.config.path).get()["peak_v"], 56.5)      # saved
        self.feed(4)
        plan = self.cal.status()["plan"]
        texts = {p["phase"]: [w["text"] for w in p["writes"]] for p in plan["phases"]}
        self.assertIn("Bulk (CV): 53.6 V -> 56.5 V", texts["charge"])
        self.assertIn("AC chg max: 2 A -> 20 A", texts["charge"])
        self.assertIn("To grid: 51 V -> 47 V", texts["discharge"])
        self.start()
        self.assertEqual(self.inv.values["bulk_charge_voltage"], 56.5)
        self.assertEqual(self.cal.config_request("POST", {"peak_v": 57.0})[0], 409)      # locked
        self.assertEqual(self.inv.writes.count(("back_to_grid_voltage", 47, True)), 0)
        self.assertEqual(self.cal.config_request("GET", None)[1]["locked"], True)
        self.cal.request_cancel()
        self.feed(2)
        self.assertEqual(self.inv.values, NORMAL)
        defaults = inv.cal_config_defaults()
        self.assertEqual(self.cal.config_request("POST", defaults)[0], 200)

    def test_overvoltage_follows_peak(self):
        self.cal.config_request("POST", {"peak_v": 55.0, "flap_min_v": 54.0})
        self.start()
        self.feed(70, v=55.35, chg=3.0)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("55.4", self.cal.last_run["reason"])

    def test_cancel_restores_everything(self):
        self.start()
        self.feed(600, v=55.0, chg=10.0)
        self.assertEqual(self.cal.request_cancel()[0], 202)
        self.feed(4)
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.inv.values, NORMAL)
        self.assertTrue(self.svc.running)
        last = self.cal.status()["last_run"]
        self.assertEqual(last["status"], "aborted")
        self.assertIn("cancelled", last["reason"])
        # restore order: float lowered before bulk
        keys = [k for k, _, _ in self.inv.writes]
        restore = keys[keys.index("charger_source_priority", 4):]
        self.assertLess(restore.index("float_charge_voltage"), restore.index("bulk_charge_voltage"))

    def test_cancel_in_discharge_restores_output_first(self):
        self.to_discharge()
        n = len(self.inv.writes)
        self.cal.request_cancel()
        self.feed(2)
        self.assertEqual(self.inv.writes[n][0], "output_source_priority")
        self.assertEqual(self.inv.values, NORMAL)

    def test_grid_loss_in_rest_aborts(self):
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.assertEqual(self.phase(), "rest_top")
        self.feed(8, v=53.5, grid=False)
        self.assertEqual(self.phase(), "rest_top")                     # 10 s grace
        self.feed(6, v=53.5, grid=False)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("grid lost", self.cal.last_run["reason"])
        self.assertEqual(self.inv.values, NORMAL)

    def test_grid_loss_in_discharge_is_allowed(self):
        self.to_discharge()
        self.feed(600, v=51.0, dis=10.0, grid=False)
        self.assertEqual(self.phase(), "discharge")

    def test_low_voltage_aborts(self):
        self.to_discharge()
        self.feed(10, v=46.9, dis=30.0)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("46.9", self.cal.last_run["reason"])
        self.assertEqual(self.inv.values, NORMAL)

    def test_bms_trip_and_fault_abort(self):
        self.start()
        self.feed(2, v=0.0)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("BMS", self.cal.last_run["reason"])
        self.start()
        self.feed(2, v=55.0, chg=10.0, fault=7)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("fault", self.cal.last_run["reason"])

    def test_overvoltage_aborts(self):
        self.start()
        self.feed(70, v=57.4, chg=3.0)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("57.4", self.cal.last_run["reason"])

    def test_failed_readback_retries_once_then_aborts(self):
        self.inv.fail["bulk_charge_voltage"] = 1
        self.start()
        self.assertEqual(self.phase(), "charge")                       # one failure, retry worked
        self.cal.request_cancel()
        self.feed(2)
        self.inv.fail["bulk_charge_voltage"] = 2
        self.assertEqual(self.cal.request_start(self.cal.token())[0], 202)
        self.feed(2)
        self.assertEqual(self.phase(), "idle")                         # failed twice -> aborted
        self.assertIn("didn't take", self.cal.last_run["reason"])
        self.assertEqual(self.inv.values, NORMAL)
        self.assertTrue(self.svc.running)

    def test_restore_retries_then_gives_up_loudly(self):
        self.start()
        self.inv.fail["float_charge_voltage"] = 10 ** 6
        self.cal.request_cancel()
        self.feed(2)
        self.assertEqual(self.phase(), "restoring")
        self.assertFalse(self.svc.running)
        self.feed(inv.CAL_RESTORE_RETRY_S * (inv.CAL_RESTORE_MAX_TRIES + 2))
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.cal.last_run["status"], "restore_failed")
        self.assertTrue(self.svc.running)

    def test_restart_mid_run_restores_not_resumes(self):
        self.start()
        self.feed(600, v=55.0, chg=10.0)
        self.assertEqual(self.inv.values["bulk_charge_voltage"], 57.0)
        cal2 = self.make()                                              # script restarted
        self.assertTrue(cal2.active)
        self.assertEqual(cal2.status()["state"], "restoring")
        self.feed(4, cal=cal2)
        self.assertFalse(cal2.active)
        self.assertEqual(self.inv.values, NORMAL)
        self.assertTrue(self.svc.running)
        self.assertIn("restarted", cal2.last_run["reason"])

    def test_link_loss_aborts_and_restores_when_back(self):
        self.start()
        self.feed(60, v=55.0, chg=10.0)
        for _ in range(70):                                              # 140 s without a good read
            self.cal.step(None, None)
            self.t += 2
        self.assertEqual(self.phase(), "restoring")
        self.feed(2)
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.inv.values, NORMAL)

    def test_96h_cap(self):
        self.to_await()
        self.feed(96 * 3600, step=60, v=51.5, dis=1.0)
        self.assertEqual(self.phase(), "idle")
        self.assertIn("96 h", self.cal.last_run["reason"])

    def test_chargectl_not_started_if_it_was_off(self):
        self.svc.running = False
        self.start()
        self.cal.request_cancel()
        self.feed(2)
        self.assertNotIn("start", self.svc.calls)
        self.assertNotIn("stop", self.svc.calls)


class SocTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "soc.json")

    def test_unsynced_then_operational_full(self):
        s = inv.SocCounter(self.path)
        self.assertIsNone(s.api()["pct"])
        self.assertFalse(s.api()["calibrated"])
        t = 0.0
        while t < 21 * 60:
            s.note(t, T0 + t, 53.5, 1.0, 0.0)
            t += 2
        self.assertEqual(s.api()["pct"], 100.0)
        while t < 21 * 60 + 3600:
            s.note(t, T0 + t, 52.0, 0.0, 20.0)                         # 20 Ah out of 200
            t += 2
        self.assertAlmostEqual(s.api()["pct"], 90.0, delta=0.2)
        s2 = inv.SocCounter(self.path)                                  # persisted
        self.assertIsNotNone(s2.api()["remaining_ah"])

    def test_capacity_and_clamp(self):
        s = inv.SocCounter(self.path)
        s.sync_full(T0, "test")
        s.set_capacity(180.0, 9200.0, T0)
        self.assertTrue(s.api()["calibrated"])
        self.assertEqual(s.api()["capacity_ah"], 180.0)
        self.assertEqual(s.api()["pct"], 100.0)
        t = 0.0
        while t < 3600:
            s.note(t, T0 + t, 54.0, 30.0, 0.0)
            t += 2
        self.assertEqual(s.api()["pct"], 100.0)


class HttpTests(unittest.TestCase):
    """The API refuses /set during a run and needs the token + accept phrase to start."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.inv = MockInverter()
        self.svc = MockService()
        self.cal = inv.Calibrator(state_path=str(Path(self.tmp.name) / "c.json"), read_setting=self.inv.read,
                                  service=self.svc, sleep=lambda s: None)
        inv.calibrator = self.cal
        self.addCleanup(lambda: setattr(inv, "calibrator", None))
        self.srv = inv.ThreadingHTTPServer(("127.0.0.1", 0), inv.ApiHandler)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.shutdown)
        self.port = self.srv.server_address[1]

    def req(self, method, path, body=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        data = None if body is None else json.dumps(body)
        c.request(method, path, body=data, headers={"Content-Type": "application/json"} if body is not None else {})
        r = c.getresponse()
        return r.status, json.loads(r.read() or b"{}")

    def test_status_and_start_rules(self):
        code, st = self.req("GET", "/api/v1/calibration/status")
        self.assertEqual(code, 200)
        self.assertEqual(st["state"], "idle")
        tok = st["confirm_token"]
        self.assertEqual(self.req("POST", "/api/v1/calibration/start", {"confirm": tok})[0], 400)
        self.assertEqual(self.req("POST", "/api/v1/calibration/start",
                                  {"confirm": "x", "accept": "START CALIBRATION"})[0], 403)
        # no reading -> preconditions fail, still nothing written
        self.assertEqual(self.req("POST", "/api/v1/calibration/start",
                                  {"confirm": tok, "accept": "START CALIBRATION"})[0], 409)
        self.assertEqual(self.req("POST", "/api/v1/calibration/cancel", {})[0], 409)
        self.assertEqual(self.inv.writes, [])

    def test_config_and_continue_endpoints(self):
        code, p = self.req("GET", "/api/v1/calibration/config")
        self.assertEqual(code, 200)
        self.assertEqual(p["config"]["cutoff_v"], 48.0)
        code, p = self.req("POST", "/api/v1/calibration/config", {"peak_v": 58.0})
        self.assertEqual(code, 400)
        code, p = self.req("POST", "/api/v1/calibration/config", {"settle_min": 90})
        self.assertEqual(code, 200)
        self.assertEqual(p["config"]["settle_min"], 90)
        self.assertEqual(self.req("POST", "/api/v1/calibration/continue", {"confirm": "x"})[0], 400)
        self.assertEqual(self.req("POST", "/api/v1/calibration/continue",
                                  {"confirm": "x", "accept": "CONTINUE CALIBRATION"})[0], 409)
        self.assertEqual(self.inv.writes, [])

    def test_set_refused_while_active(self):
        self.cal.run = {"phase": "charge"}
        code, p = self.req("POST", "/api/v1/set", {"key": "charger_source_priority", "value": 1})
        self.assertEqual(code, 409)
        self.assertIn("calibration", p["message"])


if __name__ == "__main__":
    unittest.main()
