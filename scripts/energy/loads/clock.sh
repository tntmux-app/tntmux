#!/usr/bin/env bash
# `date` ten times a second while clock.on exists next to this script (L2), quiet otherwise (L1).
here=$(cd "$(dirname "$0")" && pwd)
while :; do
  if [ -e "$here/clock.on" ]; then
    date
    sleep 0.1
  else sleep 0.5; fi
done
