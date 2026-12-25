#!/usr/bin/env bash
# loads.sh: (re)creates the tmux session "perf" with one window per scripted
# foreground load (docs/benchmarking.md, "Scripted loads"). Copy
# this directory to the test host and run it there. The clock window prints
# only while clock.on exists here: `touch clock.on` turns L1 into L2.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tmux kill-session -t =perf 2>/dev/null || true
rm -f "$here/clock.on"
tmux new-session -d -s perf -n spinner -x 80 -y 24 "bash '$here/spinner.sh'"
tmux new-window -t =perf: -n top "top -d 1"
tmux new-window -t =perf: -n log "bash '$here/log.sh'"
tmux new-window -t =perf: -n idle
tmux new-window -t =perf: -n clock "bash '$here/clock.sh'"
tmux list-windows -t =perf -F "#{window_index} #{window_name}"
