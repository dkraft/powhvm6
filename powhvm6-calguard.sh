#!/bin/sh
# Calibration guard (v1.18). Runs every 2 minutes from powhvm6-calguard.timer.
# Only acts while a calibration run is recorded as active in ~/powhvm6-calibration.json:
# if hdmi-inverter.py isn't running, it respawns the display pane. The restarted script
# finds the run, restores every inverter setting and restarts chargectl.
# Never writes to the inverter itself.
STATE=/home/pi/powhvm6-calibration.json
LOG=/home/pi/powhvm6-calguard.log
[ -f "$STATE" ] || exit 0
python3 -c 'import json,sys; sys.exit(0 if (json.load(open(sys.argv[1])).get("run")) else 1)' "$STATE" 2>/dev/null || exit 0
pgrep -f '^(/usr/bin/)?python3 /usr/local/sbin/hdmi-inverter\.py' >/dev/null 2>&1 && exit 0   # not the tmux server, whose command line also names the script
if tmux -f /etc/hdmi-tmux.conf -L hdmi has-session -t main 2>/dev/null; then
  tmux -f /etc/hdmi-tmux.conf -L hdmi respawn-pane -k -c /home/pi -t main:0.0 /usr/local/sbin/hdmi-inverter.py
  echo "$(date '+%F %T') calibration active and hdmi-inverter.py not running: respawned the display pane" >> "$LOG"
else
  echo "$(date '+%F %T') calibration active, hdmi-inverter.py not running and no tmux session (hdmi-htop restarts it)" >> "$LOG"
fi
