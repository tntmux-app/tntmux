#!/usr/bin/env bash
# run-rust-coverage.sh — the crates' coverage (scripts/ci/rust_coverage.py): PR CI's rust-coverage phase, and with
# --harness its rust-harness phase (scripts/ci/feedback.py). scripts/ci/coverage_gate.py reads the reports.
#
#   scripts/ci/run-rust-coverage.sh [--harness] [DIR]     (default: $TNTMUX_CI_RUN_DIR/coverage)
#
# DIR/rust-plain.json: the plain tests, the workspace's and the local tmux's, which need no Docker.
# --harness: also the Docker harness's tests and the JVM FFI proof, in the same instrumented build, with every test's
# report in DIR/rust.json. The harness containers carry this run's label (scripts/harness/run-label.sh) and only
# they are swept at the end, however it ends: other runs, from another checkout or CI, may share the Docker daemon.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
harness=
if [ "${1:-}" = --harness ]; then
  harness=1
  shift
fi
[ $# -le 1 ] || {
  echo 'usage: run-rust-coverage.sh [--harness] [DIR]' >&2
  exit 2
}
out=${1:-${TNTMUX_CI_RUN_DIR:?set TNTMUX_CI_RUN_DIR or name a directory}/coverage}
export TNTMUX_CI_ROOT="$ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$ROOT/scripts/ci/phase.sh"
mkdir -p "$out"
if [ -z "$harness" ]; then
  ci_phase rust-coverage.measure python3 "$ROOT/scripts/ci/rust_coverage.py" measure --plain "$out/rust-plain.json"
  exit 0
fi

# shellcheck source=scripts/harness/run-label.sh
source "$ROOT/scripts/harness/run-label.sh"
export TNTMUX_HARNESS_RUN_ID=${TNTMUX_HARNESS_RUN_ID:-rust-harness-${GITHUB_RUN_ID:-local}-${GITHUB_RUN_ATTEMPT:-0}-$$}
tntmux_harness_run_label rust-harness >/dev/null
# A cancel sends SIGINT to the process group, then SIGTERM. The sweep runs in a session of its own, so neither reaches
# it or the docker commands it runs (which catch both rather than inherit an ignore).
trap 'trap "" INT TERM HUP; python3 -c "import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])" \
    "$ROOT/scripts/harness/sweep.sh" "$TNTMUX_HARNESS_RUN_ID"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

ci_phase rust-harness.harness-image "$ROOT/scripts/harness/build-image.sh"
# One image for the whole run, so a build in another checkout can't switch it under the tests.
TNTMUX_HARNESS_IMAGE=$("$ROOT/scripts/harness/build-image.sh" --print-id)
export TNTMUX_HARNESS_IMAGE
ci_phase rust-harness.measure python3 "$ROOT/scripts/ci/rust_coverage.py" measure --plain "$out/rust-plain.json" \
  --harness "$out/rust.json" --jvm
