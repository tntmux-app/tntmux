#!/usr/bin/env bash
# fetch-test-deps.sh — fetch + verify the pinned JVM test toolchain.
#
# Fail-closed downloader in the
# scripts/harness/build-image.sh mold: pinned https URL AND pinned SHA-256, verified
# before use; a mismatch deletes the download and refuses. Artifacts
# cache in .ci/jvm-cache/ (verified again on every run — a corrupted
# cache re-downloads once, then fails if still wrong).
#
# Usage: scripts/jvm/fetch-test-deps.sh

set -euo pipefail

PROG=${0##*/}
SRC_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=scripts/jvm/pins.sh
. "$SRC_ROOT/scripts/jvm/pins.sh"

CACHE=${TNTMUX_JVM_CACHE:-"$SRC_ROOT/.ci/jvm-cache"}
mkdir -p "$CACHE"
exec 9>"$CACHE/.jvm.lock"
python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX)'

verify() { # verify <file> <sha256>
  echo "$2  $1" | sha256sum -c --quiet - >/dev/null 2>&1
}

for dep in $TNTMUX_JVM_DEPS; do
  file=$(tntmux_jvm_file "$dep")
  url=$(tntmux_jvm_url "$dep")
  sha=$(tntmux_jvm_sha256 "$dep")
  if [ -z "$file" ] || [ -z "$url" ] || [ -z "$sha" ]; then
    echo "$PROG: no pin recorded for '$dep' (refusing)" >&2
    exit 1
  fi
  dst="$CACHE/$file"
  if [ -f "$dst" ] && verify "$dst" "$sha"; then
    echo "$PROG: $file OK (cached)"
    continue
  fi
  rm -f "$dst"
  echo "$PROG: fetching $url"
  tmp="$dst.tmp.$$"
  curl -fsSL --proto '=https' --tlsv1.2 -o "$tmp" "$url"
  if ! verify "$tmp" "$sha"; then
    rm -f "$tmp"
    echo "$PROG: SHA-256 mismatch for $file (download removed; refusing)" >&2
    exit 1
  fi
  mv "$tmp" "$dst"
  echo "$PROG: $file OK (fetched)"
done

# Unpack into a version-and-checksum-specific directory. In particular, an
# old .ci/jvm-cache/kotlinc must not conceal a compiler pin upgrade. Keep
# older caches recoverable and publish the new extraction only when ready.
# python3's zipfile module drops exec bits, so restore them on bin/.
compiler_dir="$CACHE/$(tntmux_jvm_compiler_directory)"
if [ ! -x "$compiler_dir/kotlinc/bin/kotlinc" ]; then
  unpack_dir=$(mktemp -d "$CACHE/compiler-unpack.XXXXXX")
  trap 'rm -rf "$unpack_dir"' EXIT
  python3 -m zipfile -e "$CACHE/$(tntmux_jvm_file kotlin-compiler)" "$unpack_dir"
  chmod +x "$unpack_dir/kotlinc/bin/"*
  [ -x "$unpack_dir/kotlinc/bin/kotlinc" ] || {
    echo "$PROG: kotlinc missing after unzip" >&2
    exit 1
  }
  # A directory from an interrupted earlier extraction is not reusable.
  [ ! -e "$compiler_dir" ] || mv "$compiler_dir" "$compiler_dir.incomplete.$$"
  mv "$unpack_dir" "$compiler_dir"
  trap - EXIT
fi
echo "$PROG: toolchain ready in $CACHE"
