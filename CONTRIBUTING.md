# Contributing to powhvm6

This guide is for anyone, human or coding agent, picking this project up cold. Read it before you change code. Read [Safety rules](#safety-rules) before anything that writes to the inverter.

## 1. What this is

There are two parts:

* **Pi script**: `hdmi-inverter.py`, a single Python 3 file that runs on a Raspberry Pi. It talks Modbus RTU over RS-232 to a **PowMr POW-HVM6.2M-48V-N** inverter on `/dev/ttyUSB0`. It draws live readings on the Pi's HDMI console and serves a small LAN JSON API on port **8088**, plus UDP discovery on port **28776**.
* **Android app**: `app/`, Kotlin + Jetpack Compose. It finds the Pi on the LAN, shows a dashboard, and can change a small set of inverter settings through the Pi's validated API.

The real system is a 48 V bank of 4× 12.8 V LiFePO4 batteries in series (16S). Settings changes affect real hardware. Treat every write as consequential.

## 2. Repo layout

| Path | What it is |
|---|---|
| `hdmi-inverter.py` | Pi script: Modbus poller, HDMI renderer, HTTP API, UDP discovery, settings registry. Deployed to `/usr/local/sbin/hdmi-inverter.py`. |
| `hdmi-htop.sh` | Starts tmux session `main` (socket `-L hdmi`) on tty1. Pane `main:0.0` runs the script and pane `main:0.1` is a shell. Installed at `/usr/local/sbin/hdmi-htop.sh`. |
| `hdmi-tmux.conf` | tmux config for that session, installed at `/etc/hdmi-tmux.conf`. |
| `hdmi-htop.service` | systemd unit that runs the session on tty1 instead of getty. The name still says "htop" for history; it runs the inverter display. |
| `SETTINGS.md` | Settings registry schema, register map, and the checklist for adding a writable setting. |
| `README.md` | User-facing overview: hardware, cable pinout, API table, app screens. |
| `app/src/main/java/com/dkraft/powhvm6/` | App sources (table below). |
| `build.gradle.kts`, `settings.gradle.kts`, `app/build.gradle.kts`, `gradle/` | Gradle build: AGP 8.5.2, Kotlin 1.9.24, Compose BOM 2024.06.00, compileSdk/targetSdk 34, minSdk 26, Java 17. |

App sources:

| File | Role |
|---|---|
| `Main.kt` | Activity and navigation: bottom tabs Live (Dashboard) / Events / Graph, plus Settings / Search. |
| `MainViewModel.kt` | Polls `/api/v1/now` every 2 s, loads the settings registry, runs the edit flow (`EditStage`: LOADING → PICK → CONFIRM → WRITING → DONE/ERROR), and fetches Pi logs. |
| `ApiModels.kt` | JSON parsing and HTTP for `/now`, `/identity`, `/settings`, `/set`, `/logs` (`org.json` + `HttpURLConnection`, no third-party network libraries). |
| `Events.kt` | Event tracker models, `EventsApi` (HTTP for `/api/v1/events*`), duration/kWh formatting. |
| `Discover.kt` | UDP broadcast discovery, then a parallel /24 scan as fallback. |
| `HostAddr.kt` | Normalizes user input to `host:port` (default port 8088). |
| `Settings.kt` | SharedPreferences: host, theme mode, temperature unit (°F default / °C; the Pi API stays °C and `Field.displayText` in `ApiModels.kt` converts), hidden fields. |
| `Theme.kt` | Material 3 theme (System/Dark/Light). |
| `ui/DashboardScreen.kt` | Grouped field cards and the shared load graph (used by the Graph tab). A tile is tappable when its field id matches an enabled registry setting's `field_id`. |
| `ui/GraphScreen.kt` | Graph tab: load-% history plus a charge / idle / discharge state track. |
| `Cycles.kt`, `ui/CycleGraphs.kt` | `/cycles/last` models and HTTP; Graph tab cards for the last calibration (graph 2) and last consumption cycle (graph 3): summary line, battery W chart and pack V chart sharing one touch cursor. |
| `Calibration.kt`, `ui/CalibrationUi.kt` | Calibration status/start/cancel HTTP and models, counted-SoC tile (Live card, next to Load power as of v1.19); Settings card with Start button, confirm dialog listing the config and every write, status and Cancel (also on Live while a run is active); v1.20: gear → calibration settings dialog, the await_confirm prompt with Continue / Rest again (red card, also on Live), top/bottom end shown. |
| `ui/ChartCursor.kt` | Reusable touch cursor for every chart: time-anchored hairline, value flag, tap/drag input. Graph 2 and 3 (v1.17) reuse it. |
| `ui/SettingsScreen.kt` | Field visibility, theme, temperature unit, host entry, the "Inverter settings" list from the registry, log access, and charge/discharge tally reset. |
| `ui/LogScreen.kt` | Read-only viewer for the Pi charge-controller and write logs. |
| `ui/SettingEditor.kt` | Edit dialog: pick from the Pi-supplied options, confirm, write, show the readback. |
| `ui/SearchScreen.kt` | LAN search results. |
| `ui/EventsScreen.kt` | Events tab: tracker cards with live timer, history list, create/edit form, long-press menu (edit, pause/resume, reset and delete with confirmation). |

## 3. Architecture and data flow

```
Inverter (slave 5) ⇄ RS-232 2400 8N1 ⇄ FTDI /dev/ttyUSB0 ⇄ hdmi-inverter.py (one process)
                                                     ├─ main loop: poll every 2 s, render HDMI, run queued writes
                                                     ├─ HTTP :8088  (ThreadingHTTPServer)
                                                     └─ UDP  :28776 discovery
Android app ── HTTP GET /api/v1/now every 2 s, /settings on demand, POST /set on confirm, /events every 3 s while the Events tab is open
```

* **One process owns the serial port.** The Pi can't share a serial line between processes, so the API, discovery and writes all live in the same script. HTTP handler threads never touch the port. A `POST /set` becomes a `WriteJob` on `write_jobs`, the handler sets `wake`, and the **main poll loop** runs the job (`process_write_jobs`) between polls. `write_lock` allows one write request at a time.
* **Polling:** each cycle reads `BLOCK1 = (4501, 45)` and then `BLOCK2 = (4546, 16)` with function 03, the same requests the official Wi-Fi dongle sends. Results land in `last_blocks[0]` / `last_blocks[1]` and are formatted into `FIELDS` (`COLUMNS` defines them). A field's id is its label lower-cased with spaces turned into `_`, e.g. "AC chg max" → `ac_chg_max`.
* **50xx probe:** `probe_settings_regs` reads 5017–5033 one register at a time and stores the result for `GET /api/v1/settings` → `diagnostics` (with `settings_probe_time`). It runs after the first good poll, then every `PROBE_INTERVAL_S` (600 s), and again right after any acknowledged write (`run_write_job` clears `probe_due`). The live values come from the 45xx mirrors (`current`, `/now`).

### API (all JSON, CORS `*` on responses)

| Endpoint | Notes |
|---|---|
| `GET /api/v1/now` | `name, model, up_since, link_ok` (last good poll within 10 s), `frames[2]` (latency/drops/error), `fields[] {id,label,group,text,number}`, `history[] {age_s,pct,state}` (360 points). Feed (v1.7+): `feed_ok` (bool, null for ~6 s after start), `last_outage_start`, `last_outage_end` (null while ongoing), `last_outage_seconds`, `last_outage_end_approx` (ISO 8601 with offset; all null if no outage seen). Blips (v1.8+): `last_blip_time` (ISO), `last_blip_min_voltage`, `blips_24h` (rolling). Pi→inverter link (v1.8+): `link_ms_last`, `link_ms_avg` (last 100 good frames), `frames_ok`, `frames_dropped` (since script start), `frames_1h`, `frames_dropped_1h`, `link_success_pct`. |
| `GET /api/v1/identity` | `{name, model, http_port}`. |
| `GET /api/v1/settings` | `{api_version, model, writes_enabled, settings[], diagnostics}`. Each setting has `key,label,description,unit,field_id,menu,type,options[{value,label}],current,enabled,note`. |
| `POST /api/v1/set` | Body `{"key": str, "value": number, "dry_run"?: bool}`, `Content-Type: application/json` required, body ≤ 1024 bytes. Status codes are listed in SETTINGS.md. |
| UDP 28776 | Send bytes starting with `powhvm6-discover`. The reply is `{name, model, http_port, api_version}`. |
| `GET /` | Endpoint list. |

**Feed tracker** (`FeedTracker`): on each good block-0 read, grid is "up" when AC input ≥ `FEED_MIN_V` (80 V) and frequency ≥ `FEED_MIN_HZ` (40 Hz). A state change needs `FEED_DEBOUNCE` (3) consecutive polls (~6 s); the outage start/end is the first poll of the new state. Failed reads never count, so an RS-232 link drop is not an outage. The last outage is persisted atomically to `~pi/powhvm6-feed.json`. After a restart during an outage, the stored start is kept; if the grid is already back when the script first sees it, the end is the first poll after restart and `last_outage_end_approx` is true. **Input rejection and battery transfers (v1.23):** the feed tracker also treats AC input outside the configured range as down: UPS (170–280 V) or Appliances (90–280 V), with the same 3-poll debounce. In Utility first, outside calibration, it records a drop when the battery discharges at least 1 A with less than 1 A charging, after at least two preceding polls where the load was at least 50 W without battery discharge. Normal standby bursts after a zero-load period are ignored; so are battery transfers in Solar first, SBU, and calibration. The other grid checks still apply in those modes. This additional detection affects only the feed tracker, not calibration or cycle detection.

**Blips:** any run of good polls below `FEED_SAG_V` (200 V, on this ~243 V feed) or below 40 Hz that ends without becoming an outage is a blip, timestamped at its first low poll, with the run's minimum voltage. A short inferred battery transfer or out-of-range input is also a blip. last_blip_seconds is the time from its first abnormal poll to the first normal poll (null for older records). The last blip and the starts of blips in the past 24 h (cap 500) are stored in the same JSON file. Polls run every `INTERVAL` (2 s) and each reading is one instant, so dips shorter than ~2 s between polls can be missed entirely.

**Link stats** (`LinkStats`): one frame = one Modbus RTU block read (two per cycle: 4501×45, 4546×16). Dropped = timeout, bad CRC, short/garbled reply, a block skipped because the port died, or a serial exception. The app adds its own App→Pi round-trip (last, average of last 30) and failed fetches, since it last (re)connected; both show in the bottom "Link" card (toggle ids `diag_app`, `diag_pi`).

The app's AC Feed tile (toggle id feed) (Status card) shows green OK, red "Down since…" while down, and red "Last out … · duration" for the most recent outage or short blip for 24 h after it ends; then green with the same "Last out…" subtext; no tile if the fields are missing (older script).

**Clearing the last outage:** a long press on the app's AC Feed tile asks for confirmation, then sends `POST /api/v1/feed/clear` with `{"event_time": "<ISO 8601 with offset>"} (the legacy last_outage_start field is also accepted)`. The Pi persists `last_outage_cleared / last_blip_cleared true` in `~/powhvm6-feed.json`; the app then hides that outage. The raw outage timestamps remain in `/api/v1/now` for other monitors. A new outage resets the flag. Clearing is refused (409) during an active outage or if the supplied start no longer matches. This never writes inverter settings.

| `GET /api/v1/events` | `{api_version, now, last_sample, keep_days, metrics[{id,label,unit}], defaults{...}, trackers[]}`. Tracker: `id,name,metric,metric_label,unit,start_op,start_value,min_s,end_op,end_value,end_hold_s,max_s,enabled,summary,count,kwh,total_s,since,since_epoch` + live `candidate,running,ending,elapsed_s,live_peak,live_kwh,live_value` + `last_event`. |
| `GET /api/v1/events/<id>` · `/history?limit=N` | One tracker; history is `{tracker,total_events,events[{id,start,end,start_epoch,end_epoch,duration_s,peak,avg,kwh,truncated}]}` (limit default 50, max 1000). |
| `GET /api/v1/energy` · `/energy/minutes?minutes=N` | `{now{batt_v,charge_a,discharge_a,batt_in_w,batt_out_w,batt_net_w,load_w,pv_w}, today/last_7d/all_time{wh_in,wh_out,wh_load,wh_pv,since}, retention_days, minutes_stored, oldest_minute, db_ok}`; minutes: up to 10080 one-minute rows `{ts,v,v_min,v_max,in_w,out_w,load_w,pv_w,load_pct,chg_a,dis_a,wh_*}` (default 180). `/now` also has `energy{batt_in_w,batt_out_w,load_w,pv_w,wh_in_today,wh_out_today,load_wh_today,pv_wh_today}`; history points gain `batt_v,load_w,pv_w`. |
| `GET /api/v1/cycles/last?type=consumption\|calibration&points=N` · `GET /api/v1/cycles?type=&limit=N` | `last`: `{ok,type,cycle,series[],series_minutes}`; `cycle` is null when none recorded (calibration also returns `phases_schema`). Cycle: `id,type,active,status,start,end,start_epoch,end_epoch,duration_s,trigger,end_reason,v_start,v_end,v_min,v_max,wh_out,wh_in,ah_out,ah_in,wh_load,wh_pv,avg_out_w,peak_out_w,peak_in_w,grid_lost` and, for calibration, `phases[{name,start,end,…}],rest_top_v,rest_bottom_v,note`. Series point: `t,v,v_min,v_max,in_w,out_w,load_w,pv_w,pct,soc,phase`. `/now` has `cycle{active,since_epoch,candidate}`. |
| `GET /api/v1/calibration/status` · `POST /api/v1/calibration/start` · `POST /api/v1/calibration/continue` · `POST /api/v1/calibration/cancel` · `GET/POST /api/v1/calibration/config` | v1.20 adds to status: `config`, `derived`, `awaiting_confirm`, `run.top/bottom{end_by,trigger,cut_v,settled_v,nudge_wh,rested_v}`, `run.reconnect{checked,steady,v_range_5min,draw_smooth,text}`, `run.nudge_wh_so_far`, and during await_confirm `continue_token` and `prompt`; plan adds `config_lines`, `write_count`, `max_writes`. continue: `{confirm, accept: "CONTINUE CALIBRATION", action: discharge\|rest_again}` → 202, 403 token, 409 not waiting. config: GET `{config,defaults,spec,derived,locked}`; POST partial keys → 200 saved, 400 invalid, 409 locked. Earlier fields: | status: `{state: idle\|running\|restoring, active, starting, message, live{v,charge_a,discharge_a,grid,output_mode}, last_run, run{phase,phase_label,elapsed_s,phase_elapsed_s,status,reason,phases[],rest_top_v,rest_bottom_v,capacity_ah,writes,recent_writes,restore_failed,snapshot}}`; when idle also `can_start, problems[], plan{phases[{phase,label,writes[{key,from,to,text}],until}],restore[],aborts[],…}, confirm_token`. start: JSON `{confirm, accept: "START CALIBRATION"}` → 202, 403 bad/expired token, 409 preconditions or already running. cancel → 202 (restoring), 409 if idle. `POST /api/v1/set` → 409 during a run. |
| `POST /api/v1/events` · `/events/<id>/update\|pause\|resume\|reset\|delete` | JSON only, body ≤ 4096 bytes. Create returns 201; 404 unknown tracker, 422 validation error. `update` merges fields; `reset` zeroes count/kWh/time and sets `since`, keeps history; `delete` also deletes its events. |

**Energy meter** (`EnergyMeter`, v1.16+): fed from the poll loop on every good block-0 read (~2 s). Read-only with respect to the inverter. Battery W in = pack V × charge A, W out = pack V × discharge A (so it is battery-side, not AC). Wh are a trapezoid integral held in RAM, gaps > 15 s are skipped. Each wall-clock minute is written once to SQLite `~pi/powhvm6-energy.db` (WAL, `synchronous=NORMAL`, about 1 small row per minute; tables `energy_minute`, `energy_totals`); a partial minute is flushed on SIGTERM/SIGHUP and merged if the script restarts within the same minute. Rows older than 90 days are pruned hourly and all-time totals are kept separately. On start the last 24 h of stored minutes seed the in-RAM Graph history (30 samples per minute) so the Graph tab survives a restart. A DB failure only disables persistence; the poll loop never stops.

**Cycle tracker** (`CycleTracker`, v1.17+): fed from the poll loop next to the energy meter, read-only with respect to the inverter. A *consumption* cycle starts when, for 30 s, the grid is down (AC in < 80 V or < 40 Hz), or discharge current is ≥ 1 A, or the output priority is SBU while the pack isn't charging. It ends when the pack has been charging, or idle on Utility first with the grid up, for 60 s; the end time is where that condition began. Cycles under 120 s are dropped, an open cycle is closed after a 120 s data gap, and one left open by a restart is closed at its last checkpoint (`end_reason=restart`). State is in SQLite `~pi/powhvm6-cycles.db` (WAL, `synchronous=NORMAL`; tables `cycle`, `cycle_minute`), one small write per minute only while a cycle runs. The newest 200 consumption and 50 calibration cycles are kept. The `calibration` type is the same table with `phases` (JSON list over `charge, rest_top, nudge_top, await_confirm, measure_top, discharge, nudge_bottom, rest_bottom, recharge` as of v1.20; the cycle summary also derives `top_end, top_trigger, top_cut_v, top_settled_v, nudge_top_wh, bottom_end, bottom_trigger, bottom_cut_v, nudge_bottom_wh`), `rest_top_v` and `rest_bottom_v`, and `cycle_minute.phase`; the calibration run (v1.18) writes it.

**Events engine** (`EventEngine`, v1.12+): fed from the poll loop on every good block-0 read (~2 s). Read-only with respect to the inverter. State is in SQLite `~pi/powhvm6-events.db` (WAL; tables `trackers`, `events`, `meta`). A tracker starts a candidate when `metric <start_op> start_value`, counts once it has lasted `min_s`, and ends when `metric <end_op> end_value` has held `end_hold_s` (end time and kWh are taken at the first ending sample, so the start/end gap gives hysteresis). Energy is a trapezoid integral of W metrics (gaps > 15 s are skipped). `max_s` closes an event as `truncated` and latches until the end condition is seen. A > 120 s data gap closes an active event at its last sample. Per-tracker totals (`count`, `kwh`, `total_s`, `since`) live in the `trackers` row, are incremented once per finished event, and change only on reset: pruning history never touches them, and they are never recomputed from `events`. `synchronous=FULL` (v1.13) so a finished event's totals survive a power cut. Since v1.13 an event in progress is checkpointed every 10 s to `meta` (`live:<id>`); after a script restart it resumes (seconds missed during the restart aren't integrated) or, if the restart took > 120 s, closes at its last checkpointed sample and still counts. History older than 90 days is pruned hourly. "Well pump" is seeded once on first start.

`API_VERSION = 3` (events added in v1.12). If you change the API shape in a breaking way, bump it and keep the app tolerant: the app uses `opt*` getters and treats a 404 on `/settings` as an old Pi script.

## 4. Modbus and register map highlights

* Slave **5**, **2400 8N1**, CRC-16/Modbus (poly 0xA001). Reads use **function 03**; writes use **function 06** (write single register). There's no multi-register write.
* **Byte order differs by range.** The 45xx status words come back **little-endian**. The 50xx settings registers are normal **big-endian**, both for reads and the value in a function 06 write. This was confirmed on this unit (5022/5024 read as BE 30/2, matching 4541/4543).
* Voltages are **×10** (54.0 V ↔ 540) and currents are ×1 A. `volts(i)` in the script divides by 10.
* 45xx setting values are **read-only mirrors**. Writes go to the 50xx register, and readback comes from the mirror.

| Register | Setting (LCD program) | Mirror (block, index) |
|---|---|---|
| 5017 | Charger source priority (16) | 4536 |
| 5018 | Output source priority (01) | 4537 |
| 5020 | Battery type (05): 2 = User-defined (required for 26/27) | – |
| 5022 | Max total charge current A (02), **editable** | 4541 (0, 40) |
| 5024 | Max utility charge current A (11), **editable** | 4543 (0, 42) |
| 5025 / 5026 | Back to utility / back to battery V×10 (12/13) | 4544 / 4545 |
| 5027 | Bulk (CV) V×10 (26), **editable** | 4546 (1, 0) |
| 5028 | Float V×10 (27), **editable** | 4547 (1, 1) |
| 5029 | Low DC cut-off V×10 (29) | 4548 |
| 5030–5033 | Equalization V/time/timeout/interval (31/33/34/35) | 4549–4552 |

The full table and its sources are in [SETTINGS.md](SETTINGS.md).

## 5. Adding an editable setting

The app has **no hard-coded settings**. It builds its editor from `GET /api/v1/settings`, and a dashboard tile becomes tappable when its field id equals a setting's `field_id`. So adding a setting is **one entry in `SETTINGS`** in `hdmi-inverter.py`, followed by a Pi deploy. No app release is needed.

Follow the checklist in [SETTINGS.md → Adding a setting](SETTINGS.md#adding-a-setting-checklist). In short:

1. Take allowed values from the manual, never guesses. `validation` is one of `{"type":"options","values":[...]}`, `{"type":"range","min","max","step"}` (expanded with integer stepping, so 0.1 V steps are exact), or `{"type":"enum","options":{raw:"label"}}`.
2. Add cross-setting limits with `"min_of"` / `"max_of"` inside `validation`: a key string, `{"key": k, "margin": m}`, or `{"read": {...}, "label", "unit", "margin"}` for a reading that isn't in the registry (see SETTINGS.md). They're checked by `check_relations()` against the latest readings, both in the HTTP handler and again in the poll thread just before writing.
3. Ship it with `"enabled": False`, deploy, and check that `current` decodes correctly. Then dry-run (`"dry_run": true`) and check `raw`.
4. Enable it and do a **same-value write** (write the current value), expecting `ack: true` and a matching `readback`. Only change it for real when the owner has confirmed.

Offline testing: the script imports `serial` at the top, so to exercise validation without hardware, put a stub `serial` module on `sys.path` and import the file with `importlib`. Then call `validate_value` / `check_relations`, filling `last_blocks` with fake register lists.

## Safety rules

These are hard rules for any change.

1. **Validated writes only.** Only keys in `SETTINGS` can be written. Every value must be in the setting's allowed list (`validate_value`). **Never add a raw register or raw command passthrough**, to the API or anywhere else.
2. **Cross-setting invariants are enforced in software:** `float ≤ bulk` (`float_charge_voltage.max_of = bulk_charge_voltage`, `bulk.min_of = float`); `To grid ≥ Low cutoff + 1 V` and `To grid ≤ To battery − 1 V`; `To battery ≥ To grid + 1 V`. Enum mode switches (output/charger priority) only offer raw values from a documented source; see SETTINGS.md for which are confirmed on this unit. Max charge should stay ≥ AC max charge (the inverter falls back to Max charge; it's in the note).
3. **Write ordering follows from the invariants.** When **lowering** both bulk and float, write **float first**, then bulk. When **raising** both, write **bulk first**, then float. The API refuses the wrong order with 422.
4. **The app confirms every write.** The editor's PICK → CONFIRM → Apply flow must stay. "Next" is disabled when the value didn't change, and the dialog can't be dismissed while WRITING. Don't add one-tap writes.
5. **Read back after every write.** `run_write_job` re-reads the mirror block and reports `ok` only if the readback matches. An inverter exception reply (0x86) is reported and **never retried**. Timed-out jobs are cancelled, never run late.
6. **Write log:** completed write requests (success or failure from the poll thread) are appended as JSON lines to `~pi/powhvm6-writes.log` (`/home/pi/powhvm6-writes.log`). Keep this.
7. **Kill switch:** `WRITES_ENABLED = False` near the top of the script disables every write. Per setting, use `"enabled": False`.
8. **No CORS preflight handler**, and POST requires `application/json`, so a browser page on the LAN can't send writes. Don't add an `OPTIONS` handler.
9. **Real settings change only with the owner's explicit confirmation.** For testing, use `dry_run` or same-value writes.
10. **Before every deploy, back up** the running script on the Pi (below). Before every real write, record the old value so you can roll it back.

**Rolling back a setting:** POST the old value to `/api/v1/set`, following the ordering rule (e.g. to go back from bulk 54.0/float 53.4 to 54.6/54.0, write bulk 54.6 first, then float 54.0). You can also set the LCD program on the inverter by hand. The write log has every old value (`old` field).

## 6. Deploying the Pi script

The Pi is reachable over SSH with key auth as host alias `pi-inverter`. Credentials aren't in this repo and must never be added. Runtime dependency: `python3-serial` (pyserial).

```sh
# 1. Back up the running copy
ssh pi-inverter 'sudo cp -p /usr/local/sbin/hdmi-inverter.py /usr/local/sbin/hdmi-inverter.py.bak-$(date +%Y%m%d-%H%M%S)'

# 2. Copy, syntax-check, install, and respawn only the display pane (the shell pane survives)
scp -q hdmi-inverter.py pi-inverter:/tmp/hdmi-inverter.py.new && ssh pi-inverter '
  python3 -m py_compile /tmp/hdmi-inverter.py.new &&
  sudo install -m 755 -o root -g root /tmp/hdmi-inverter.py.new /usr/local/sbin/hdmi-inverter.py &&
  tmux -f /etc/hdmi-tmux.conf -L hdmi respawn-pane -k -c /home/pi -t main:0.0 /usr/local/sbin/hdmi-inverter.py'

# 3. Verify (wait ~30 s for the first polls and the startup probe)
curl -s http://<pi>:8088/api/v1/now | head -c 300
curl -s http://<pi>:8088/api/v1/settings
ssh pi-inverter 'sha256sum /usr/local/sbin/hdmi-inverter.py'   # should match the committed file
```

Don't `systemctl restart hdmi-htop`: it kills the whole tmux server, including the shell pane. Respawn the pane instead.

**Rollback:** `sudo cp -p /usr/local/sbin/hdmi-inverter.py.bak-<stamp> /usr/local/sbin/hdmi-inverter.py`, then the same `respawn-pane` command. Restoring the script doesn't change any inverter setting.

Keep the deployed file identical to `main`: commit what you deploy.

## 7. Building, signing, releasing the app

Toolchain on the build box: JDK 17 at `/opt/jdk17`, Android SDK at `/opt/android-sdk` (build-tools 34.0.0). `local.properties` is git-ignored.

```sh
export JAVA_HOME=/opt/jdk17 ANDROID_HOME=/opt/android-sdk
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease   # app/build/outputs/apk/release/app-release-unsigned.apk
```

There's no `signingConfig` in Gradle, on purpose: no signing material lives in the repo. Sign the release APK outside Gradle with build-tools:

```sh
BT=/opt/android-sdk/build-tools/34.0.0; export PATH=$JAVA_HOME/bin:$PATH
$BT/zipalign -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk /tmp/aligned.apk
$BT/apksigner sign --ks <private keystore> --ks-key-alias powhvm6 --out powhvm6-<version>.apk /tmp/aligned.apk
$BT/apksigner verify --print-certs powhvm6-<version>.apk
```

* **The release keystore is kept privately, outside this repo.** Its passwords are never committed, logged, pasted into issues or PRs, or passed on a command line that gets recorded. apksigner prompts for them.
* **Use the same key forever.** Android refuses to install an update signed with a different key. The expected signer certificate is `CN=David Kraft, O=dkraft, C=US`, SHA-256 `4639c500ec3caac9f472f3f48508d8d7171c889c1aabca83cfc8d096d49b327d`. If `verify --print-certs` shows anything else, stop.
* **Before a release:** bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`. The dashboard shows `BuildConfig.VERSION_NAME`.
* **Release:** tag `vX.Y`, GitHub release on `dkraft/powhvm6` with the signed APK attached as `powhvm6-X.Y.apk`.
* A Pi-only change (e.g. a new registry setting) needs **no** app release.

## 8. Secrets and hygiene

* Never commit or print the keystore, its passwords, the Pi's password, SSH keys, tokens or any other secret. The repo contains none; keep it that way (`git grep -i pass` should stay clean).
* `build/`, `.gradle/`, `local.properties`, `__pycache__/` and IDE files are git-ignored.
* Commits are authored as `dkraft <23946+dkraft@users.noreply.github.com>`. Keep messages short and say what changed on the Pi vs. the app.

## 9. Known quirks

* A multi-register read of 5017×17 returned bad CRCs on this unit, so the probe reads 50xx one register at a time.
* `diagnostics` in `/settings` refreshes every 10 min and after writes (see §3); check `settings_probe_time`.
* Before the registry loads, `MainViewModel.editableFieldIds()` falls back to `max_charge` and `ac_chg_max`, so those tiles give an "update the Pi" message on old scripts.
* Program 13 (back to battery, 5026) isn't editable yet. In SBU mode it interacts with float: if float is below it, the pack may never rise back to it.


## Battery calibration (v1.18, sequence and config v1.20)

The only code that writes inverter settings on its own (`Calibrator` in `hdmi-inverter.py`), and only after David taps **Start calibration** in Settings and confirms the dialog that lists every write. Deploying or restarting the script never starts a run. Tests drive it against a mock inverter (`tests/test_calibration.py`); development and verification never write to the real inverter.

v1.20 follows David's order after run 1 (Dec 4–5, 2026), where one battery's BMS opened for over-voltage at about 56.8 V and the pack flapped 55–57 V with 0 A: **charge until the first BMS flaps (or the 4 A tail) → settle 60 min → draw ~50 Wh → wait for David to confirm the batteries are balanced → measure the rested top → discharge**. The string can't hold more than its first battery to cut out, so that cutoff *is* the usable top (and the floor or the first bottom BMS cutoff is the usable bottom).

* **Config** (`~pi/powhvm6-calibration-config.json`, `GET/POST /api/v1/calibration/config`, gear on the app's calibration card). Saving it is **not** an inverter write; it is validated on the Pi and locked (409) while a run is active or starting; saving invalidates the Start token so the dialog is reopened with the new plan. Keys (default, allowed): `peak_v` 57.0 (54.0–57.2; David's balance limit is 57.2), `cutoff_v` 48.0 (46.4–50.0), `flap_from_a` 3.0 (2–10), `flap_to_a` 1.0 (0.2–2, below from), `flap_swing_v` 0.8 (0.3–2.0), `flap_swing_min` 2 (1–5), `flap_min_v` 55.0 (53.0–57.0, below peak), `nudge_wh` 50 (10–200), `settle_min` 60 (30–180), `ac_charge_a` 10 (2/10/20). Derived: over-voltage abort = peak + 0.3 V (never above 57.5), low abort = cutoff − 1.0 V (never below 46.0), tail V = peak − 0.2, To grid during SBU phases = floor(cutoff) clamped to 47–51 (must stay ≥ low cutoff 46 + 1). A run copies the config at Start (`run.cfg`).
* **Start** (`POST /api/v1/calibration/start` with `{"confirm": <token from /status>, "accept": "START CALIBRATION"}`; token single use, 10 min): needs grid up, no fault, pack between cutoff + 0.5 V and min(56.0, peak − 0.5) V, output Utility first, all settings read. Snapshots output priority, charger priority, AC charge max, bulk, float and To grid to `~pi/powhvm6-calibration.json` (fsynced) *before* any change, then stops `chargectl` (`sudo systemctl stop`; the unit stays enabled, so a reboot starts it again). `POST /api/v1/set` returns 409 while a run is active. The Start dialog shows the config in use, every write per phase, the write count and the restore.
* **charge**: output Utility first, AC charge (config), bulk = float = peak, charger Solar + utility. Ends on the **first BMS flap** (`TopFlapDetector`): charge current < 1 A for 10 s having been ≥ 3 A within the 60 s before it went low (a taper takes far longer), or the pack spanning > 0.8 V in 2 min *including a fall* ≥ 0.5 V (a charging pack doesn't fall unless a BMS is clicking), either at ≥ 55.0 V; or the normal **tail** (≤ 4 A at ≥ peak − 0.2 V for 2 min). Records `end_by` (`bms_cutoff`/`tail`), `trigger` (`current_drop`/`voltage_swing`/`tail`), `cut_v`. Counted SoC is set to 100% here, at the cutoff (the nudge then counts down from it). Abort if not charging for 15 min or after 30 h.
* **rest_top** ("Settling at top"): charger Only solar *first*, then float, bulk, AC charge back to the snapshot. At least `settle_min` (60), then until the 1-minute average differs < 10 mV from 10 minutes earlier (cap 3 h, or settle + 1 h if longer). Settled V recorded (`top.settled_v`).
* **nudge_top** ("Small draw after top"): To grid lowered (48 V at the default cutoff), output SBU. Ends at `nudge_wh` (50) drawn, counted from discharge W, or 45 min; with a small load it moves on at 45 min and notes it. Also watches the draw for dropouts to ~0 A under load (a BMS still clicking).
* **await_confirm** ("Waiting for you: check battery volts"): output Utility first, To grid back (2 writes on entry), then **no writes** and no timeout except the 96 h cap. Shows the BMS reconnect check: "Pack steady, BMS reconnected" when the pack spans ≤ 0.3 V over 5 min and the draw had no dropouts, otherwise "Still unsteady … check meters". David taps **Continue** (`POST /api/v1/calibration/continue` `{"confirm": <continue_token from /status>, "accept": "CONTINUE CALIBRATION", "action": "discharge"}`; token single use, 10 min) or **Rest again** (`"action": "rest_again"`: re-runs rest_top with no writes, then back here; no second nudge) or Cancel.
* **measure_top** ("Measuring rested top"): no writes. Records `rest_top_v` = the average of the last 2 one-minute averages once the pack has held < 10 mV over 10 min (minute averages carry over from the pause, so normally 2 min); waits up to 60 min for that.
* **discharge**: To grid lowered, output SBU (2 writes). Ends at ≤ cutoff V under load for 20 s (`floor`), or a **bottom BMS cutoff** on SBU after a 60 s grace (`BottomCutoffDetector`): pack drops > 1.5 V within 10 s without a load jump, or the battery stops carrying a > 100 W load (< 0.5 A for 15 s), or the pack reads < 40 V. The inverter handing the load back near the floor (within 0.5 V) counts as `floor`. Measured capacity = Ah/Wh out minus in from the top cutoff to here (nudge, settle, pause and discharge).
* **nudge_bottom** ("Small charge after bottom"): output Utility first right away, To grid back, AC charge 2 A, charger Solar + utility. Ends at `nudge_wh` charged in or 45 min. No low-voltage aborts here (it is what reconnects a BMS that cut out).
* **rest_bottom**: charger Only solar; same settle rule; rested V recorded; measured capacity saved for the counted SoC. Aborts if the pack still reads < 40 V.
* **recharge**: as charge (flap or tail); then counted SoC 100%, restore, chargectl started.
* **Writes per run at the defaults from the normal settings**: charge 4, rest_top 4, nudge_top 2, await_confirm 2, measure 0, discharge 2, nudge_bottom 3, rest_bottom 1, recharge 4 = **22**, plus 4 restore writes (exempt). The per-run cap is **50** (was 40), enough for every write to need its one retry.
* **Aborts (any phase)**: pack ≤ low abort (47.0 V at the default cutoff) for 6 s except in nudge_bottom, pack < 40 V outside discharge/nudge_bottom, inverter fault, pack ≥ over-voltage abort (57.3 V at the default peak) for 1 min, grid lost for 10 s in any phase except discharge and nudge_top, link lost 2 min, Cancel (`POST /api/v1/calibration/cancel`), 96 h total. Abort = restore the snapshot (output first, float before bulk), restart chargectl, record the reason.
* **Writes**: only `output_source_priority`, `charger_source_priority`, `max_ac_charge_current`, `bulk_charge_voltage`, `float_charge_voltage`, `back_to_grid_voltage`; never equalize. Skipped when already at the value; ≥ 2 s apart; each checked by read-back (the same `run_write_job` as app writes), retried once, then abort. Max 50 per run (restore writes exempt). Bulk/float are ordered so float ≤ bulk at every step. Logged to `powhvm6-writes.log` with `"by": "calibration"`. Restore retries every 60 s up to 30 times; if it still can't, the run ends as `restore_failed` (shown in red in the app), chargectl is started and settings unlock.
* **Restart / crash**: a script restart that finds a run in progress restores, never resumes. `powhvm6-calguard.timer` (every 2 min, runs `/usr/local/sbin/powhvm6-calguard.sh` as pi) respawns the display pane if a run is active and `hdmi-inverter.py` isn't running.
* **Record**: the run is the `calibration` cycle (phases with start/end/V/Ah/Wh/rested V, `rest_top_v`, `rest_bottom_v`, `capacity_ah`, `capacity_wh`, minute series tagged by phase), which fills graph 2. Consumption-cycle detection is suppressed during a run.
* **Counted SoC** (`SocCounter`, `~pi/powhvm6-soc.json`, saved every 10 min): remaining Ah integrated from charge minus discharge A, resynced to 100% at operational full (≥ 53.4 V for 20 min, as chargectl; held off during a calibration run) or the calibration top cutoff. Capacity is 200 Ah nominal until a run measures it; `pct` is null until the first resync. `/now` carries `soc_counted` and `calibration`.
* **Install the guard** (once): `sudo install -m 755 powhvm6-calguard.sh /usr/local/sbin/ && sudo install -m 644 powhvm6-calguard.service powhvm6-calguard.timer /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now powhvm6-calguard.timer`.
