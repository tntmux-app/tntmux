#!/usr/bin/env bash
# Compile the app, host tests, and device tests against this checkout's generated Kotlin bindings, and
# check binding consumers. Without --compile-only, also run Android Lint and dependency analysis. The host
# lane does the same through run-coverage.sh. Both use -PtntmuxCoverage and share build outputs.
#
#   scripts/android/run-lint.sh [--compile-only | --assemble] [--dry-run]
#
# --compile-only skips Android Lint and the dependency analysis; pull requests and pushes run both.
# --assemble also checks the debug APK for native libraries and test-only code. --dry-run prints the selected tasks.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export TNTMUX_CI_ROOT="$ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$ROOT/scripts/ci/phase.sh"
# Lint reads the device tests' sources but doesn't compile them, so they're compiled here.
tasks=(:app:compileCoverageAndroidTestKotlin :core:keyvault:compileCoverageAndroidTestKotlin :core:secrets:compileCoverageAndroidTestKotlin
  :checkAllBindingConsumers)
# Every module's host tests (host_test_tasks.py): the dependency analysis compiles them too, but only with lint.
host_tests=$(python3 "$ROOT/scripts/ci/host_test_tasks.py")
while IFS= read -r task; do
  case "$task" in
    *:testCoverageUnitTest) tasks+=("${task%:testCoverageUnitTest}:compileCoverageUnitTestKotlin") ;;
    *:test) tasks+=("${task%:test}:compileTestKotlin") ;;
    *)
      echo "run-lint.sh: unexpected host test task: $task" >&2
      exit 1
      ;;
  esac
done <<<"$host_tests"
lint=(:lintHost)
native=(-x :ffi:rustJniLibsDebug)
options=()
for argument in "$@"; do
  case "$argument" in
    --compile-only) lint=() ;;
    --assemble)
      tasks+=(:app:assembleDebug)
      native=()
      ;;
    --dry-run) options=(--dry-run) ;;
    *)
      echo 'usage: run-lint.sh [--compile-only | --assemble] [--dry-run]' >&2
      exit 2
      ;;
  esac
done
# As run-coverage.sh: beside CI's Rust checks, the bindings build in a Cargo target of their own.
[ "${GITHUB_ACTIONS:-}" != true ] || [ -z "${CARGO_TARGET_DIR:-}" ] || export CARGO_TARGET_DIR="$CARGO_TARGET_DIR-gradle"
GRADLE="$ROOT/android/gradlew"
# The host lane's task history: both builds write :ffi's and :termlib's coverage outputs, and separate
# histories would make each redo the other's work.
cache=$(python3 "$ROOT/scripts/ci/build_cache.py" --print-project-cache)
workers=()
[ -z "${TNTMUX_CI_WORKERS:-}" ] || workers=("--max-workers=$TNTMUX_CI_WORKERS")
# A single-use daemon, with Kotlin compiled in it: nothing stays behind holding memory.
# Only --assemble needs the native library; lint and --compile-only need only the bindings.
ci_phase android.lint.gradle python3 "$ROOT/scripts/ci/gradle_run.py" -- \
  "$GRADLE" -p "$ROOT/android" --console=plain --no-daemon --configuration-cache "${workers[@]}" \
  -Pkotlin.compiler.execution.strategy=in-process -PtntmuxCoverage=true "--project-cache-dir=$cache" "${options[@]}" "${tasks[@]}" \
  "${lint[@]}" ${native[@]+"${native[@]}"}
if [ ${#native[@]} -eq 0 ] && [ ${#options[@]} -eq 0 ]; then
  python3 "$ROOT/scripts/ci/policy.py" --apk "$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
fi
