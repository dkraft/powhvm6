#!/usr/bin/env python3
"""Offline tests for the v1.18 calibration run and counted SoC.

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
        self.assertEqual(texts["discharge"], ["To grid: 51 V -> 48 V", "Output mode: Utility first -> SBU priority"])
        self.assertEqual(texts["rest_bottom"], ["Output mode: SBU priority -> Utility first", "To grid: 48 V -> 51 V"])
        self.assertEqual(len(texts["recharge"]), 4)
        self.assertEqual([r["key"] for r in plan["restore"]],
                         ["charger_source_priority", "float_charge_voltage", "bulk_charge_voltage", "max_ac_charge_current"])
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
        self.assertEqual(self.inv.values["bulk_charge_voltage"], 53.6)
        self.assertEqual(self.inv.values["float_charge_voltage"], 53.2)
        self.assertEqual(self.inv.values["charger_source_priority"], 2)
        self.feed(20 * 60, v=53.6)
        self.assertEqual(self.phase(), "rest_top")                     # min 30 min
        self.feed(15 * 60, v=53.45)
        self.assertEqual(self.phase(), "discharge")
        self.assertAlmostEqual(self.cal.run["rest_top_v"], 53.45, places=2)
        self.assertEqual(self.soc.api()["pct"], 100.0)
        self.assertEqual(self.inv.values["output_source_priority"], 2)
        self.assertEqual(self.inv.values["back_to_grid_voltage"], 48)
        self.feed(10 * 3600, v=51.5, dis=19.0, grid=True)               # 190 Ah out
        self.assertEqual(self.phase(), "discharge")
        self.feed(30, v=47.9, dis=19.0)
        self.assertEqual(self.phase(), "rest_bottom")
        self.assertAlmostEqual(self.cal.run["capacity_ah"], 190.0, delta=1.0)
        self.assertEqual(self.inv.values["output_source_priority"], 0)
        self.assertEqual(self.inv.values["back_to_grid_voltage"], 51)
        self.feed(35 * 60, v=50.2)                                      # stable from the start: ends at 30 min
        self.assertEqual(self.phase(), "recharge")
        self.assertAlmostEqual(self.cal.run["rest_bottom_v"], 50.2, places=2)
        self.assertAlmostEqual(self.soc.api()["capacity_ah"], 190.0, delta=1.0)
        self.assertTrue(self.soc.api()["calibrated"])
        self.feed(5 * 3600, v=55.0, chg=10.0)
        self.feed(130, v=56.9, chg=2.0)
        self.assertEqual(self.phase(), "idle")
        self.assertEqual(self.inv.values, NORMAL)
        self.assertTrue(self.svc.running)
        self.assertEqual(self.svc.calls[-1], "start")
        last = self.cal.status()["last_run"]
        self.assertEqual(last["status"], "done")
        self.assertEqual(last["phases"], ["charge", "rest_top", "discharge", "rest_bottom", "recharge"])
        self.assertTrue(all(ok for _, _, ok in self.inv.writes))
        self.assertLessEqual(len(self.inv.writes), inv.CAL_MAX_WRITES)
        # graph 2 data
        r = self.cycles.last("calibration")
        cyc = r["cycle"]
        self.assertEqual(cyc["status"], "done")
        self.assertEqual([p["name"] for p in cyc["phases"]], ["charge", "rest_top", "discharge", "rest_bottom", "recharge"])
        self.assertAlmostEqual(cyc["rest_top_v"], 53.45, places=2)
        self.assertAlmostEqual(cyc["capacity_ah"], 190.0, delta=1.0)
        self.assertTrue(r["series"])
        self.assertIn("discharge", {p["phase"] for p in r["series"]})
        # the calibration discharge must not also be logged as a consumption cycle
        self.assertIsNone(self.cycles.last("consumption")["cycle"])
        self.assertFalse(self.cycles.suppress)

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
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.feed(40 * 60, v=53.45)
        self.assertEqual(self.phase(), "discharge")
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
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.feed(40 * 60, v=53.45)
        self.feed(600, v=51.0, dis=10.0, grid=False)
        self.assertEqual(self.phase(), "discharge")

    def test_low_voltage_aborts(self):
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.feed(40 * 60, v=53.45)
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
        self.start()
        self.feed(130, v=56.9, chg=3.0)
        self.feed(40 * 60, v=53.45)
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

    def test_set_refused_while_active(self):
        self.cal.run = {"phase": "charge"}
        code, p = self.req("POST", "/api/v1/set", {"key": "charger_source_priority", "value": 1})
        self.assertEqual(code, 409)
        self.assertIn("calibration", p["message"])


if __name__ == "__main__":
    unittest.main()
