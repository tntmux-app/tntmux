# shellcheck shell=bash

# Optional locally; transparent stdout/stderr and no eval/argument recording.
ci_phase() {
  if [ -n "${TNTMUX_CI_RUN_DIR:-}" ]; then
    python3 "$TNTMUX_CI_ROOT/scripts/ci/measure.py" run "$1" -- "${@:2}"
  else
    "${@:2}"
  fi
}
