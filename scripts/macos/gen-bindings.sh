#!/usr/bin/env bash
# gen-bindings.sh — builds desktop libtntmux_ffi.a and generates Swift UniFFI bindings under
# target/uniffi-swift/ (untracked build products, never committed).
#
# Usage: scripts/macos/gen-bindings.sh [--release] [--target <triple>]

set -euo pipefail
shopt -s nullglob

SRC_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
PROFILE="dev"
TARGET="${CARGO_BUILD_TARGET:-}"

while [ $# -gt 0 ]; do
  case "$1" in
    --release)
      PROFILE="release"
      shift
      ;;
    --target)
      if [ $# -lt 2 ]; then
        echo "gen-bindings.sh: --target requires a Rust target triple" >&2
        exit 2
      fi
      TARGET="$2"
      shift 2
      ;;
    -h | --help)
      sed -n '2,6p' "$0"
      exit 0
      ;;
    *)
      echo "gen-bindings.sh: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

TARGET_DIR="${CARGO_TARGET_DIR:-$SRC_ROOT/target}"
OUT_DIR="$SRC_ROOT/target/uniffi-swift"
PROFILE_DIR="debug"
if [ "$PROFILE" = "release" ]; then
  PROFILE_DIR="release"
fi

cd "$SRC_ROOT"

LIB_ARGS=(cargo build --locked -p tntmux-ffi --lib --features desktop --profile "$PROFILE")
if [ -n "$TARGET" ]; then
  LIB_ARGS+=(--target "$TARGET")
  ARTIFACT_DIR="$TARGET_DIR/$TARGET/$PROFILE_DIR"
else
  ARTIFACT_DIR="$TARGET_DIR/$PROFILE_DIR"
fi

"${LIB_ARGS[@]}"

# Always build uniffi-bindgen for the host so it runs even when cross-compiling libtntmux_ffi.a.
env -u CARGO_BUILD_TARGET cargo build --locked -p tntmux-ffi --bin uniffi-bindgen \
  --features desktop,bindgen --profile dev
BINDGEN="$TARGET_DIR/debug/uniffi-bindgen"
STATIC_LIB="$ARTIFACT_DIR/libtntmux_ffi.a"

if [ ! -f "$STATIC_LIB" ]; then
  echo "gen-bindings.sh: missing static library $STATIC_LIB" >&2
  exit 1
fi

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/include"

"$BINDGEN" generate --library "$STATIC_LIB" --language swift --no-format --out-dir "$OUT_DIR"

# Stage the C header and standard module.modulemap name for SwiftPM C-target consumption.
HEADERS=("$OUT_DIR"/*FFI.h)
MODULEMAPS=("$OUT_DIR"/*FFI.modulemap)
if [ "${#HEADERS[@]}" -eq 0 ] || [ "${#MODULEMAPS[@]}" -ne 1 ]; then
  echo "gen-bindings.sh: expected FFI header(s) and 1 modulemap in $OUT_DIR" >&2
  exit 1
fi
cp "${HEADERS[@]}" "$OUT_DIR/include/"
cp "${MODULEMAPS[0]}" "$OUT_DIR/include/module.modulemap"

python3 -c 'import json, pathlib, sys
with open(sys.argv[1], "w", encoding="utf-8") as f:
    json.dump({"static_library": str(pathlib.Path(sys.argv[2]).resolve()), "profile": sys.argv[3], "target": sys.argv[4]}, f, indent=2)
    f.write("\n")' \
  "$OUT_DIR/.tntmux-library.json" "$STATIC_LIB" "$PROFILE" "$TARGET"

echo "gen-bindings.sh: Swift bindings in $OUT_DIR"
find "$OUT_DIR" -maxdepth 2 -type f | sort | sed 's/^/  /'
