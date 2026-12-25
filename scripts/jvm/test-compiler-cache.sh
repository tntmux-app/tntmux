#!/usr/bin/env bash
# Regression: a verified compiler pin upgrade must bypass an old extraction.
set -euo pipefail
# Fixture owns its cache even when real CI uses a persistent external cache.
unset TNTMUX_JVM_CACHE

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/scripts/jvm" "$WORK/.ci/jvm-cache" "$WORK/input/kotlinc/bin"
cp "$ROOT/scripts/jvm/fetch-test-deps.sh" "$WORK/scripts/jvm/"
export TNTMUX_JVM_CACHE_TEST_PINS="$ROOT/scripts/jvm/pins.sh"
cat >"$WORK/scripts/jvm/pins.sh" <<'EOF'
# shellcheck source=/dev/null
source "$TNTMUX_JVM_CACHE_TEST_PINS"
TNTMUX_JVM_DEPS=kotlin-compiler
tntmux_jvm_file() { printf 'compiler-%s.zip\n' "$TNTMUX_JVM_CACHE_TEST_VERSION"; }
tntmux_jvm_url() { printf 'https://invalid.example/never-download\n'; }
tntmux_jvm_sha256() { printf '%s\n' "$TNTMUX_JVM_CACHE_TEST_SHA"; }
EOF

# Model the legacy cache left by the old fetcher. Never remove or select it.
mkdir -p "$WORK/.ci/jvm-cache/kotlinc/bin"
printf '#!/bin/sh\nprintf legacy\\n\n' >"$WORK/.ci/jvm-cache/kotlinc/bin/kotlinc"
chmod +x "$WORK/.ci/jvm-cache/kotlinc/bin/kotlinc"

# shellcheck source=scripts/jvm/pins.sh
source "$ROOT/scripts/jvm/pins.sh"
first_directory=""
for version in one two; do
  printf '#!/bin/sh\nprintf "%s\\n"\n' "$version" >"$WORK/input/kotlinc/bin/kotlinc"
  archive="$WORK/.ci/jvm-cache/compiler-$version.zip"
  (cd "$WORK/input" && python3 -m zipfile -c "$archive" kotlinc)
  export TNTMUX_JVM_CACHE_TEST_VERSION=$version
  TNTMUX_JVM_CACHE_TEST_SHA=$(sha256sum "$archive" | cut -d ' ' -f 1)
  export TNTMUX_JVM_CACHE_TEST_SHA
  "$WORK/scripts/jvm/fetch-test-deps.sh" >/dev/null
  directory="compiler-$version-$TNTMUX_JVM_CACHE_TEST_SHA"
  [ "$("$WORK/.ci/jvm-cache/$directory/kotlinc/bin/kotlinc")" = "$version" ]
  if [ "$version" = one ]; then
    first_directory=$directory
  else
    [ "$directory" != "$first_directory" ]
    [ -x "$WORK/.ci/jvm-cache/$first_directory/kotlinc/bin/kotlinc" ]
  fi
  # A cache hit must still select the same verified version.
  "$WORK/scripts/jvm/fetch-test-deps.sh" >/dev/null
done
[ -x "$WORK/.ci/jvm-cache/kotlinc/bin/kotlinc" ]
echo 'test-compiler-cache.sh: PASS (pin upgrades, cache hits, legacy cache preserved)'
