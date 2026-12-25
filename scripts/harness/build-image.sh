#!/usr/bin/env bash
# build-image.sh — build the sshd+tmux-matrix harness image.
#
# Fail-closed (docs/practices/dependencies.md): every tarball is verified against the
# SHA-256 in pins.sh BEFORE it enters the build context; a mismatch
# deletes the download and aborts. Idempotent: the image tag is a
# content hash of the harness sources, so an unchanged harness is a
# no-op and any pin change produces a new tag. There is deliberately no
# shared alias tag: other checkouts may share this Docker daemon, so
# consumers use this checkout's content tag resolved to an image ID
# (--print-id), once per run (TNTMUX_HARNESS_IMAGE).
#
# Usage:
#   scripts/harness/build-image.sh              build if missing
#   scripts/harness/build-image.sh --print-tag  print content tag, no build
#   scripts/harness/build-image.sh --print-id   print the built tag's image ID, no build
#   scripts/harness/build-image.sh --rebuild    force rebuild
set -euo pipefail

PROG=${0##*/}
HARNESS_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$HARNESS_DIR/../.." && pwd)
CACHE_DIR="$REPO_ROOT/.ci/harness-cache"

# shellcheck source=scripts/harness/pins.sh
. "$HARNESS_DIR/pins.sh"

die() {
  echo "$PROG: $*" >&2
  exit 1
}

# Content tag over everything that determines the image.
content_hash=$(cat "$HARNESS_DIR/Dockerfile" "$HARNESS_DIR/entrypoint.sh" \
  "$HARNESS_DIR/sshd_config" "$HARNESS_DIR/pins.sh" | sha256sum | cut -c1-12)
TAG="tntmux-harness:$content_hash"

if [ "${1:-}" = "--print-tag" ]; then
  printf '%s\n' "$TAG"
  exit 0
fi

if [ "${1:-}" = "--print-id" ]; then
  docker image inspect --format '{{.Id}}' "$TAG" 2>/dev/null \
    || die "$TAG is not built — run $PROG"
  exit 0
fi

if [ "${1:-}" != "--rebuild" ] && docker image inspect "$TAG" >/dev/null 2>&1; then
  echo "$PROG: $TAG already built"
  exit 0
fi

# Single source of truth: the Dockerfile FROM must match pins.sh.
grep -Fq "FROM $TNTMUX_HARNESS_BASE_IMAGE" "$HARNESS_DIR/Dockerfile" \
  || die "Dockerfile FROM does not match TNTMUX_HARNESS_BASE_IMAGE in pins.sh"

mkdir -p "$CACHE_DIR"

# Download (https only, no redirect surprises off-protocol) + verify.
for v in $TNTMUX_HARNESS_TMUX_VERSIONS; do
  f="$CACHE_DIR/tmux-$v.tar.gz"
  if [ ! -f "$f" ]; then
    url=$(tntmux_harness_tmux_url "$v")
    echo "$PROG: fetching $url"
    curl -fsSL --proto '=https' --tlsv1.2 -o "$f.tmp" "$url"
    mv "$f.tmp" "$f"
  fi
  want=$(tntmux_harness_tmux_sha256 "$v") || die "no pinned hash for tmux $v"
  if ! printf '%s  %s\n' "$want" "$f" | sha256sum -c - >/dev/null 2>&1; then
    rm -f "$f"
    die "SHA-256 mismatch for tmux-$v.tar.gz (download removed; refusing to build)"
  fi
done

# Assemble a clean build context.
CTX=$(mktemp -d)
trap 'rm -rf "$CTX"' EXIT
cp "$HARNESS_DIR/Dockerfile" "$HARNESS_DIR/entrypoint.sh" "$HARNESS_DIR/sshd_config" "$CTX/"
chmod +x "$CTX/entrypoint.sh"
mkdir -p "$CTX/tarballs"
: >"$CTX/checksums.sha256"
for v in $TNTMUX_HARNESS_TMUX_VERSIONS; do
  cp "$CACHE_DIR/tmux-$v.tar.gz" "$CTX/tarballs/"
  printf '%s  tmux-%s.tar.gz\n' "$(tntmux_harness_tmux_sha256 "$v")" "$v" \
    >>"$CTX/checksums.sha256"
done

docker build -t "$TAG" "$CTX"
echo "$PROG: built $TAG"
