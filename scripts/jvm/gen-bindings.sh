#!/usr/bin/env bash
# gen-bindings.sh — the Kotlin bindings for tntmux-ffi that the JVM proof (scripts/jvm/run-jvm-test.py) compiles,
# with the host library it loads. The app's build makes its own (android/build-logic).
#
# Library mode: uniffi reads the metadata baked into the built cdylib,
# so the bindings can never drift from the compiled scaffolding. The
# bindgen binary is built from the SAME locked uniffi version via the
# workspace's `uniffi-bindgen` bin (uniffi requires this match).
#
# Output goes under target/ — generated bindings are build products and
# are never committed (ARCHITECTURE.md, "FFI contract"). .tntmux-library.json beside
# them names the library they were generated from.
#
# Usage: scripts/jvm/gen-bindings.sh   (writes target/uniffi-kotlin)

set -euo pipefail

SRC_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export TNTMUX_CI_ROOT="$SRC_ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$SRC_ROOT/scripts/ci/phase.sh"
OUT_DIR="$SRC_ROOT/target/uniffi-kotlin"

cd "$SRC_ROOT"
if [ -n "${TNTMUX_FFI_LIBRARY:-}" ] || [ -n "${TNTMUX_UNIFFI_BINDGEN:-}" ]; then
  if [ ! -f "${TNTMUX_FFI_LIBRARY:-}" ] || [ ! -x "${TNTMUX_UNIFFI_BINDGEN:-}" ]; then
    echo "gen-bindings.sh: set both TNTMUX_FFI_LIBRARY (file) and TNTMUX_UNIFFI_BINDGEN (executable)" >&2
    exit 1
  fi
  LIB=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$TNTMUX_FFI_LIBRARY")
  BINDGEN=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$TNTMUX_UNIFFI_BINDGEN")
else
  ARTIFACTS=$(ci_phase ffi.host-build python3 scripts/ci/cargo_artifact.py tntmux-ffi tntmux_ffi bindings)
  LIB=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["library"])' "$ARTIFACTS")
  BINDGEN=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["binary"])' "$ARTIFACTS")
fi
ci_phase ffi.binding-generation "$BINDGEN" generate --library "$LIB" --language kotlin --no-format \
  --out-dir "$OUT_DIR"
python3 -c 'import json,sys; json.dump({"library": sys.argv[2]}, open(sys.argv[1], "w"))' \
  "$OUT_DIR/.tntmux-library.json" "$LIB"

echo "gen-bindings.sh: Kotlin bindings in $OUT_DIR"
find "$OUT_DIR" -name '*.kt' | sed 's/^/  /'
