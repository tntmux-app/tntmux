#!/usr/bin/env bash
# The app's host tests under JaCoCo: scripts/android/run-coverage.sh [host] [--device-tests | --lint]
#
# Runs every host test (:coverageHost), which Gradle builds termlib's host library and :ffi's Kotlin bindings
# for (android/build-logic), and leaves the merged JaCoCo XML report in
# $TNTMUX_CI_RUN_DIR/coverage/kotlin.xml with its summary beside it (scripts/ci/coverage_gate.py report).
# PR CI's coverage phase gates that report. No Docker or live-host tests.
# --device-tests also checks binding consumers and compiles the device tests on the coverage build type.
# --lint also runs Android Lint and dependency analysis on it; pull requests, pushes, and the nightly use
# --lint. The device tests select this build type under -PtntmuxCoverage and share its compile. --continue
# lets independent tasks finish after a failure.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export TNTMUX_CI_ROOT="$ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$ROOT/scripts/ci/phase.sh"
lint=()
for argument in "$@"; do
  case "$argument" in
    host) ;;
    --device-tests) lint=(--continue :app:compileCoverageAndroidTestKotlin :core:keyvault:compileCoverageAndroidTestKotlin :core:secrets:compileCoverageAndroidTestKotlin
      :checkAllBindingConsumers) ;;
    --lint) lint=(--continue :app:compileCoverageAndroidTestKotlin :core:keyvault:compileCoverageAndroidTestKotlin :core:secrets:compileCoverageAndroidTestKotlin
      :lintHost :checkAllBindingConsumers) ;;
    *)
      echo 'usage: run-coverage.sh [host] [--device-tests | --lint]' >&2
      exit 2
      ;;
  esac
done
if [ -z "${TNTMUX_CI_WORKERS:-}" ]; then
  exec python3 "$ROOT/scripts/ci/host_run.py" -- bash "$0" "$@"
fi
if [ -z "${TNTMUX_CI_RUN_DIR:-}" ]; then
  TNTMUX_CI_RUN_DIR=$(python3 "$ROOT/scripts/ci/measure.py" init)
  export TNTMUX_CI_RUN_DIR
fi
COV_OUT="$TNTMUX_CI_RUN_DIR/coverage"
mkdir -p "$COV_OUT"
echo "coverage: evidence in $COV_OUT" >&2
GRADLE="$ROOT/android/gradlew"
# In CI, the Rust checks beside this run hold its Cargo target's lock while they build: the bindings build in a
# target of their own instead of waiting (and so aren't cached: android/build-logic's RustBindings).
[ "${GITHUB_ACTIONS:-}" != true ] || [ -z "${CARGO_TARGET_DIR:-}" ] || export CARGO_TARGET_DIR="$CARGO_TARGET_DIR-gradle"
report="$ROOT/android/build/reports/coverage/host.xml"
rm -f "$report"
# The regular Gradle build cache owns task reuse. The receipt records task
# outcomes, including the checks that ran from cache.
cache=${TNTMUX_GRADLE_PROJECT_CACHE_DIR:-$(python3 "$ROOT/scripts/ci/build_cache.py" --print-project-cache)}
host_options=()
if [ "${TNTMUX_FRESH_HOST_TESTS:-}" = 1 ] \
  || [ -n "${TNTMUX_KEYBOARD_SEEDS:-}${TNTMUX_KEYBOARD_SEED_COUNT:-}${TNTMUX_PROGRAM_RECORDINGS:-}" ]; then
  selection=$(python3 "$ROOT/scripts/ci/host_test_tasks.py" --coverage-options)
  while IFS= read -r argument; do
    [ -z "$argument" ] || host_options+=("$argument")
  done <<<"$selection"
fi
ci_phase android.coverage.jvm-tests python3 "$ROOT/scripts/ci/gradle_run.py" -- \
  "$GRADLE" -p "$ROOT/android" -PtntmuxCoverage=true --console=plain --no-daemon --configuration-cache \
  "--max-workers=$TNTMUX_CI_WORKERS" "--project-cache-dir=$cache" \
  -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.daemon.useFallbackStrategy=false \
  :coverageHost ${lint[@]+"${lint[@]}"} ${host_options[@]+"${host_options[@]}"}
cp "$report" "$COV_OUT/kotlin.xml"
python3 "$ROOT/scripts/ci/coverage_gate.py" report --kotlin "$COV_OUT/kotlin.xml" --out "$COV_OUT"
