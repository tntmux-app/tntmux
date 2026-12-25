#!/usr/bin/env bash
# sweep.sh — remove ONE run's harness containers, and its networks: those labelled
# tntmux-harness=<run id> (crates/tntmux-harness, scripts/jvm/run-jvm-test.py,
# scripts/android/run-device-tests.sh). For leftovers of a cancelled or killed run.
#
# Never every harness container: other runs, from another checkout or CI, may
# share this Docker daemon. A run's id is $TNTMUX_HARNESS_RUN_ID
# (CI: gha-<run id>-<attempt>), else fresh per process. To list the runs that
# have containers:
#   docker ps -a --filter label=tntmux-harness --format '{{.Label "tntmux-harness"}} {{.ID}} {{.RunningFor}}'
#
# Usage: scripts/harness/sweep.sh <run-id>
set -euo pipefail

PROG=${0##*/}
# shellcheck source=scripts/harness/run-label.sh
. "$(dirname "$0")/run-label.sh"
RUN_ID=${1:-}
tntmux_harness_valid_run_id "$RUN_ID" || {
  echo "$PROG: usage: $PROG <run-id>  (one run's id, [A-Za-z0-9_.-]+)" >&2
  exit 2
}

ids=$(docker ps -aq --filter "label=tntmux-harness=$RUN_ID")
removed=0
status=0
for id in $ids; do
  # One failure (say, a cleanup trap removing the same container) must
  # not leave the rest behind.
  if docker rm -f "$id" >/dev/null; then
    removed=$((removed + 1))
  else
    status=1
  fi
done
# Then the networks with the run's label, now that nothing is attached to them.
networks=$(docker network ls -q --filter "label=tntmux-harness=$RUN_ID")
removed_networks=0
for id in $networks; do
  if docker network rm "$id" >/dev/null; then
    removed_networks=$((removed_networks + 1))
  else
    status=1
  fi
done
echo "$PROG: removed $removed container(s) and $removed_networks network(s) labelled tntmux-harness=$RUN_ID"
exit "$status"
