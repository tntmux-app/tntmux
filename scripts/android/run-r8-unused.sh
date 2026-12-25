#!/usr/bin/env bash
# Runs R8 over the app's release build with its optimizer off, and checks the code it removes, which nothing in the
# app uses, against android/app/r8-unused-baseline.txt (scripts/ci/r8_unused.py). It also compiles the black-box
# smoke (:app:smoke), which only the nightly runs.
#
#   scripts/android/run-r8-unused.sh [--write]
#
# --write rewrites the baseline to R8's list instead, and keeps the reasons of the lines that stay. The check reads the
# sources with the pinned ast-grep, or off Linux x86-64, with the one on PATH.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export TNTMUX_CI_ROOT="$ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$ROOT/scripts/ci/phase.sh"
mode="check"
case "${1:-}" in
  "") ;;
  --write) mode="write" ;;
  *)
    echo 'usage: run-r8-unused.sh [--write]' >&2
    exit 2
    ;;
esac
# As run-lint.sh: beside CI's Rust checks, the bindings build in a Cargo target of their own.
[ "${GITHUB_ACTIONS:-}" != true ] || [ -z "${CARGO_TARGET_DIR:-}" ] || export CARGO_TARGET_DIR="$CARGO_TARGET_DIR-gradle"
cache=$(python3 "$ROOT/scripts/ci/build_cache.py" --print-project-cache)
workers=()
[ -z "${TNTMUX_CI_WORKERS:-}" ] || workers=("--max-workers=$TNTMUX_CI_WORKERS")
# A single-use daemon, as run-lint.sh's. R8 needs the bindings, not the native library.
ci_phase android.r8-unused.gradle python3 "$ROOT/scripts/ci/gradle_run.py" -- \
  "$ROOT/android/gradlew" -p "$ROOT/android" --console=plain --no-daemon --configuration-cache "${workers[@]}" \
  -Pkotlin.compiler.execution.strategy=in-process -PtntmuxR8Unused=true "--project-cache-dir=$cache" \
  :app:minifyReleaseWithR8 :app:smoke:compileMinifiedKotlin -x :ffi:rustJniLibsRelease
if [ "$(uname -s)-$(uname -m)" = Linux-x86_64 ]; then
  env=$("$ROOT/scripts/toolchain/install.py" --env ast-grep) && eval "$env"
fi
ci_phase android.r8-unused.check python3 "$ROOT/scripts/ci/r8_unused.py" "$mode" \
  "$ROOT/android/app/build/outputs/mapping/release/usage.txt"
