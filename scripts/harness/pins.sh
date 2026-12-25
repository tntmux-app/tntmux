# pins.sh — supply-chain pins for the sshd-in-Docker test harness.
#
# Dependencies (docs/practices/dependencies.md): everything the harness downloads is pinned by exact
# URL + SHA-256 and verified before use; the base image is pinned by
# digest. check-repo-policy.py validates the structure of this file, and
# build-image.sh asserts the Dockerfile FROM line matches BASE_IMAGE.
#
# Historical hashes checked 2026-07-18 against canonical GitHub release
# tarballs; tmux 3.8 added 2026-10-10 with the official release asset
# SHA-256 (published 2026-09-09, cooling-off satisfied).
# shellcheck shell=sh
#
# This file is only ever sourced (build-image.sh, check-repo-policy.py),
# so the variables are "unused" from shellcheck's point of view.
# shellcheck disable=SC2034

# debian:bookworm-slim, official registry digest refreshed 2026-10-10;
# published 2026-10-06. Retain bookworm for the historical tmux fixtures.
TNTMUX_HARNESS_BASE_IMAGE="debian:bookworm-slim@sha256:7c7b2c966bc9ee8cedfeef67e0e279108992c77681fa595db4a9d65c06ccc587"

# The matrix starts at 3.2, the oldest tmux TNTmux supports (ARCHITECTURE.md,
# "Remote commands").
TNTMUX_HARNESS_TMUX_VERSIONS="3.2a 3.3a 3.4 3.5a 3.6 3.8"

tntmux_harness_tmux_url() {
  printf 'https://github.com/tmux/tmux/releases/download/%s/tmux-%s.tar.gz' "$1" "$1"
}

tntmux_harness_tmux_sha256() {
  case "$1" in
    3.2a) printf '551553a4f82beaa8dadc9256800bcc284d7c000081e47aa6ecbb6ff36eacd05f' ;;
    3.3a) printf 'e4fd347843bd0772c4f48d6dde625b0b109b7a380ff15db21e97c11a4dcdf93f' ;;
    3.4) printf '551ab8dea0bf505c0ad6b7bb35ef567cdde0ccb84357df142c254f35a23e19aa' ;;
    3.5a) printf '16216bd0877170dfcc64157085ba9013610b12b082548c7c9542cc0103198951' ;;
    3.6) printf '136db80cfbfba617a103401f52874e7c64927986b65b1b700350b6058ad69607' ;;
    3.8) printf 'e79c699c7e949dccd0a4a125e17b8d1261e311b16979dbc8eb34542f3966d82e' ;;
    *) return 1 ;;
  esac
}
