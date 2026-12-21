#!/usr/bin/env python3
"""Offline tests for tracker overrun alerts (no serial, no inverter)."""
import sqlite3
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
    spec = importlib.util.spec_from_file_location("hdmi_inverter_alerts", ROOT / "hdmi-inverter.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


inv = load_script()
T0 = 1_800_000_000.0

PUMP = {"name": "Well pump", "metric": "load_power", "start_op": ">", "start_value": 800.0,
        "min_s": 30.0, "end_op": "<", "end_value": 600.0, "end_hold_s": 10.0, "max_s": None,
        "enabled": True}

OLD_SCHEMA = """
CREATE TABLE trackers (
    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, metric TEXT NOT NULL,
    start_op TEXT NOT NULL, start_value REAL NOT NULL, min_s REAL NOT NULL,
    end_op TEXT NOT NULL, end_value REAL NOT NULL, end_hold_s REAL NOT NULL,
    max_s REAL, enabled INTEGER NOT NULL DEFAULT 1, created REAL NOT NULL,
    count INTEGER NOT NULL DEFAULT 0, kwh REAL NOT NULL DEFAULT 0,
    total_s REAL NOT NULL DEFAULT 0, since REAL NOT NULL);
CREATE TABLE events (
    id INTEGER PRIMARY KEY AUTOINCREMENT, tracker_id INTEGER NOT NULL,
    start REAL NOT NULL, end REAL NOT NULL, duration_s REAL NOT NULL,
    peak REAL, avg REAL, kwh REAL, truncated INTEGER NOT NULL DEFAULT 0);
CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT);
INSERT INTO meta VALUES ('seeded', '1');
INSERT INTO trackers (name, metric, start_op, start_value, min_s, end_op, end_value, end_hold_s,
    max_s, enabled, created, count, since)
    VALUES ('Well pump','load_power','>',800,30,'<',600,10,3600,1,1,5,1);
INSERT INTO events (tracker_id, start, end, duration_s, peak, avg, kwh, truncated)
    VALUES (1, 100, 250, 150, 1400, 1350, 0.05, 0);
"""


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = str(Path(self.tmp.name) / "events.db")
        self.engines = []

    def engine(self, path=None):
        e = inv.EventEngine(path or self.path)
        self.engines.append(e)
        return e

    def tearDown(self):
        for e in self.engines:
            try:
                e.db.close()
            except Exception:
                pass
        inv.events_engine = None

    def pump(self, e, **kw):
        body = dict(PUMP, **kw)
        for old in list(e.trackers):  # drop the seeded Well pump so only this one records
            e.delete(old)
        return e.create(body)["id"]

    def run_load(self, e, t_from, t_to, watts, step=2.0):
        t = t_from
        while t <= t_to + 1e-9:
            e.feed(t, {"load_power": watts})
            t += step
        return t_to

    def alerts(self, e):
        return [dict(r) for r in e.db.execute("SELECT * FROM alerts ORDER BY id")]

    def events(self, e):
        return [dict(r) for r in e.db.execute("SELECT * FROM events ORDER BY id")]


class MigrationTests(Base):
    def test_migrates_old_db_and_keeps_data(self):
        db = sqlite3.connect(self.path)
        db.executescript(OLD_SCHEMA)
        db.close()
        e = self.engine()
        tcols = {r[1] for r in e.db.execute("PRAGMA table_info(trackers)")}
        ecols = {r[1] for r in e.db.execute("PRAGMA table_info(events)")}
        self.assertTrue({"alert_s", "alert_repeat_s"} <= tcols)
        self.assertTrue({"overrun", "overrun_at"} <= ecols)
        self.assertIsNotNone(e.db.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='alerts'").fetchone())
        t = e.list_api()["trackers"][0]
        self.assertEqual(t["name"], "Well pump")
        self.assertEqual(t["max_s"], 3600)
        self.assertIsNone(t["alert_s"])
        self.assertEqual(t["count"], 5)
        ev = e.history_api(1)["events"][0]
        self.assertFalse(ev["overrun"])
        self.assertEqual(ev["duration_s"], 150)
        # idempotent
        e.db.close()
        e2 = self.engine()
        self.assertEqual(len(e2.list_api()["trackers"]), 1)

    def test_validation(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300, alert_repeat_s=600)
        t = e.get_api(tid)
        self.assertEqual((t["alert_s"], t["alert_repeat_s"]), (300, 600))
        self.assertIn("alert after 5 min", t["summary"])
        self.assertEqual(e.update(tid, {"alert_s": None})["alert_s"], None)
        self.assertIsNone(e.update(tid, {"alert_repeat_s": 0})["alert_repeat_s"])
        with self.assertRaises(ValueError):
            e.update(tid, {"alert_s": -5})
        with self.assertRaises(ValueError):
            e.update(tid, {"alert_s": "5"})


class OverrunTests(Base):
    def test_five_minute_overrun_full_run_recorded(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0 - 60, T0 - 2, 100)
        self.run_load(e, T0, T0 + 298, 1100)
        self.assertEqual(self.alerts(e), [])
        self.run_load(e, T0 + 300, T0 + 300, 1100)
        a = self.alerts(e)
        self.assertEqual(len(a), 1)
        self.assertEqual(a[0]["kind"], "overrun")
        self.assertEqual(a[0]["event_start"], T0)
        self.assertAlmostEqual(a[0]["raised_at"], T0 + 300)
        self.assertIsNone(a[0]["cleared_at"])
        live = e.get_api(tid)
        self.assertTrue(live["running"])
        self.assertTrue(live["overrun"])
        self.assertEqual(live["alert_id"], a[0]["id"])
        # keeps running ~3 h 25 min like Dec 20, no truncation
        self.run_load(e, T0 + 302, T0 + 3 * 3600 + 25 * 60, 1100, step=2.0)
        self.assertEqual(len(self.alerts(e)), 1)
        self.assertEqual(self.events(e), [])
        self.run_load(e, T0 + 12302, T0 + 12320, 100)
        evs = self.events(e)
        self.assertEqual(len(evs), 1)
        self.assertEqual(evs[0]["truncated"], 0)
        self.assertEqual(evs[0]["overrun"], 1)
        self.assertAlmostEqual(evs[0]["overrun_at"], T0 + 300)
        self.assertGreater(evs[0]["duration_s"], 3 * 3600)
        a = self.alerts(e)[0]
        self.assertIsNotNone(a["cleared_at"])
        self.assertFalse(e.get_api(tid)["overrun"])
        api_ev = e.history_api(tid)["events"][0]
        self.assertTrue(api_ev["overrun"])

    def test_normal_run_no_alert(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0, T0 + 150, 1400)
        self.run_load(e, T0 + 152, T0 + 170, 100)
        self.assertEqual(self.alerts(e), [])
        evs = self.events(e)
        self.assertEqual(len(evs), 1)
        self.assertEqual(evs[0]["overrun"], 0)

    def test_totals_increment_after_event(self):
        e = self.engine()
        tid = self.pump(e, alert_s=60)
        before = e.get_api(tid)
        self.run_load(e, T0, T0 + 150, 1400)
        self.run_load(e, T0 + 152, T0 + 170, 100)
        self.assertEqual(len(self.events(e)), 1)
        after = e.get_api(tid)
        self.assertEqual(after["count"], before["count"] + 1)
        self.assertGreater(after["kwh"], before["kwh"])
        self.assertGreater(after["total_s"], before["total_s"])
        self.assertAlmostEqual(after["total_s"] - before["total_s"], self.events(e)[0]["duration_s"], places=3)
        row = dict(e.db.execute("SELECT count, kwh, total_s FROM trackers WHERE id=?", (tid,)).fetchone())
        self.assertEqual(row["count"], after["count"])

    def test_alert_off_by_default(self):
        e = self.engine()
        self.pump(e)
        self.run_load(e, T0, T0 + 1200, 1100)
        self.assertEqual(self.alerts(e), [])

    def test_repeat_and_ack(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300, alert_repeat_s=120)
        self.run_load(e, T0, T0 + 300, 1100)
        a = self.alerts(e)[0]
        first = a["last_notified_at"]
        self.run_load(e, T0 + 302, T0 + 418, 1100)
        self.assertEqual(self.alerts(e)[0]["last_notified_at"], first)
        self.run_load(e, T0 + 420, T0 + 420, 1100)
        second = self.alerts(e)[0]["last_notified_at"]
        self.assertAlmostEqual(second, T0 + 420)
        inv.events_engine = e
        code, res = inv.handle_alerts_request("POST", f"/api/v1/alerts/{a['id']}/ack", "", None)
        self.assertEqual(code, 200)
        self.assertTrue(res["alert"]["acked"])
        self.run_load(e, T0 + 422, T0 + 900, 1100)
        self.assertEqual(self.alerts(e)[0]["last_notified_at"], second)
        self.assertEqual(len(self.alerts(e)), 1)
        code, _ = inv.handle_alerts_request("POST", "/api/v1/alerts/999/ack", "", None)
        self.assertEqual(code, 404)

    def test_restart_does_not_duplicate(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0, T0 + 400, 1100)
        aid = self.alerts(e)[0]["id"]
        e.db.close()
        e2 = self.engine()  # restart
        lv = e2.live[tid]
        self.assertTrue(lv.active)
        self.assertTrue(lv.overrun)
        self.assertEqual(lv.alert_id, aid)
        self.run_load(e2, T0 + 402, T0 + 600, 1100)
        self.assertEqual(len(self.alerts(e2)), 1)
        self.assertTrue(e2.get_api(tid)["overrun"])
        self.run_load(e2, T0 + 602, T0 + 620, 100)
        evs = self.events(e2)
        self.assertEqual(len(evs), 1)
        self.assertEqual(evs[0]["overrun"], 1)
        self.assertEqual(evs[0]["start"], T0)
        self.assertIsNotNone(self.alerts(e2)[0]["cleared_at"])

    def test_restart_before_threshold_then_alerts_once(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0, T0 + 100, 1100)
        e.db.close()
        e2 = self.engine()
        self.run_load(e2, T0 + 102, T0 + 300, 1100)
        self.assertEqual(len(self.alerts(e2)), 1)

    def test_latched_after_max_s_still_alerts_and_clears(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300, max_s=600)
        self.run_load(e, T0, T0 + 700, 1100)
        evs = self.events(e)
        self.assertEqual(len(evs), 1)
        self.assertEqual(evs[0]["truncated"], 1)
        self.assertEqual(evs[0]["overrun"], 1)
        self.assertTrue(e.get_api(tid)["latched"])
        self.assertTrue(e.get_api(tid)["overrun"])
        self.assertIsNone(self.alerts(e)[0]["cleared_at"])
        self.run_load(e, T0 + 702, T0 + 720, 100)
        self.assertFalse(e.get_api(tid)["latched"])
        self.assertIsNotNone(self.alerts(e)[0]["cleared_at"])
        self.assertEqual(len(self.events(e)), 1)

    def test_latched_restart_then_end(self):
        e = self.engine()
        tid = self.pump(e, alert_s=900, max_s=600)
        self.run_load(e, T0, T0 + 700, 1100)
        self.assertEqual(self.alerts(e), [])  # alert_s after max_s: fires while latched
        e.db.close()
        e2 = self.engine()
        self.run_load(e2, T0 + 702, T0 + 900, 1100)
        a = self.alerts(e2)
        self.assertEqual(len(a), 1)
        self.assertEqual(a[0]["event_start"], T0)
        self.assertEqual(self.events(e2)[0]["overrun"], 1)
        self.run_load(e2, T0 + 902, T0 + 920, 100)
        self.assertIsNotNone(self.alerts(e2)[0]["cleared_at"])

    def test_setting_alert_does_not_close_running_event(self):
        e = self.engine()
        tid = self.pump(e)
        self.run_load(e, T0, T0 + 100, 1100)
        e.update(tid, {"alert_s": 300})
        self.assertTrue(e.get_api(tid)["running"] or e.get_api(tid)["candidate"])
        self.run_load(e, T0 + 102, T0 + 300, 1100)
        self.assertEqual(len(self.alerts(e)), 1)
        e.update(tid, {"alert_s": None})
        self.assertIsNotNone(self.alerts(e)[0]["cleared_at"])

    def test_alerts_api_filters(self):
        e = self.engine()
        inv.events_engine = e
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0, T0 + 300, 1100)
        code, res = inv.handle_alerts_request("GET", "/api/v1/alerts", "active=1", None)
        self.assertEqual(code, 200)
        self.assertEqual(res["active_count"], 1)
        self.assertEqual(len(res["alerts"]), 1)
        self.assertTrue(res["alerts"][0]["active"])
        self.assertIn("now", res)
        aid = res["alerts"][0]["id"]
        _, res = inv.handle_alerts_request("GET", "/api/v1/alerts", f"since={aid}", None)
        self.assertEqual(res["alerts"], [])
        self.run_load(e, T0 + 302, T0 + 320, 100)
        _, res = inv.handle_alerts_request("GET", "/api/v1/alerts", "active=1", None)
        self.assertEqual(res["active_count"], 0)
        self.assertEqual(res["alerts"], [])
        _, res = inv.handle_alerts_request("GET", "/api/v1/alerts", "", None)
        self.assertEqual(len(res["alerts"]), 1)
        self.assertFalse(res["alerts"][0]["active"])
        code, _ = inv.handle_alerts_request("GET", "/api/v1/alerts", "since=abc", None)
        self.assertEqual(code, 422)

    def test_pause_clears_alert(self):
        e = self.engine()
        tid = self.pump(e, alert_s=300)
        self.run_load(e, T0, T0 + 320, 1100)
        self.assertIsNone(self.alerts(e)[0]["cleared_at"])
        e.set_enabled(tid, False)
        self.run_load(e, T0 + 322, T0 + 324, 1100)
        self.assertIsNotNone(self.alerts(e)[0]["cleared_at"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
