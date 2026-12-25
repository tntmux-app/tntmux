#!/usr/bin/env bash
# Isolated compiler + shared assertions; no Android build, emulator, JNA runtime or Docker.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# The JDK: JAVA_HOME's, or java's on PATH.
[ -z "${JAVA_HOME:-}" ] || PATH="$JAVA_HOME/bin:$PATH"
export PATH
JAVA=$(command -v java) || {
  echo "run-paste-faults.sh: needs a JDK: set JAVA_HOME, or put java on PATH" >&2
  exit 1
}
export TNTMUX_JVM_CACHE=${TNTMUX_JVM_CACHE:-$HOME/.cache/tntmux/build-v1/downloads/jvm}
"$ROOT/scripts/jvm/fetch-test-deps.sh"
# shellcheck source=scripts/jvm/pins.sh
source "$ROOT/scripts/jvm/pins.sh"
COMPILER="$TNTMUX_JVM_CACHE/$(tntmux_jvm_compiler_directory)/kotlinc"
OUT=${TNTMUX_CI_RUN_DIR:-$(mktemp -d /tmp/tntmux-paste-evidence.XXXXXX)}
python3 "$ROOT/scripts/ci/paste_faults.py" --compiler "$COMPILER/bin/kotlinc" \
  --stdlib "$COMPILER/lib/kotlin-stdlib.jar" --java "$JAVA" \
  --cache "${TNTMUX_BUILD_CACHE:-$HOME/.cache/tntmux/build-v1}/paste-faults" \
  --out "$OUT/paste-faults.json"
