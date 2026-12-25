# run-label.sh — sourced: one run's harness container label (no shebang; never executed).
#
# Every harness container is labelled tntmux-harness=<run id>, so a sweep removes one run's
# containers only (scripts/harness/sweep.sh): other runs, from another checkout or CI, may
# share this Docker daemon. The run id is $TNTMUX_HARNESS_RUN_ID
# (CI: gha-<run id>-<attempt>), else fresh per invocation; crates/tntmux-harness applies
# the same rule.
# shellcheck shell=bash

# tntmux_harness_valid_run_id <id>: true for a non-empty [A-Za-z0-9_.-]+ id.
tntmux_harness_valid_run_id() {
  case "$1" in
    "" | *[!A-Za-z0-9_.-]*) return 1 ;;
  esac
}

# tntmux_harness_run_label <prefix>: prints this run's label, tntmux-harness=<run id>; the
# fallback id is <prefix>-<pid>-<ns>. Fails on an id sweep.sh would refuse.
tntmux_harness_run_label() {
  local id=${TNTMUX_HARNESS_RUN_ID:-$1-$$-$(date +%s%N)}
  tntmux_harness_valid_run_id "$id" || {
    echo "TNTMUX_HARNESS_RUN_ID=$id must match [A-Za-z0-9_.-]+" >&2
    return 1
  }
  printf 'tntmux-harness=%s\n' "$id"
}
