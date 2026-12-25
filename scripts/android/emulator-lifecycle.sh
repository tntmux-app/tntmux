#!/usr/bin/env bash
# Shared bash shims for the fixed-port Android emulator runner.
# Complex checks live in scripts/android/emulator_lifecycle.py.
# shellcheck shell=bash

TNTMUX_EMULATOR_LIFECYCLE_PY="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/emulator_lifecycle.py"

tntmux_android_emulator_lock_path() {
  if [ -n "${2:-}" ]; then
    printf '%s\n' "$2"
  else
    printf '/tmp/tntmux-android-%s.lock\n' "$1"
  fi
}

tntmux_android_without_emulator_lock() {
  "$@" 9>&-
}

tntmux_android_exec_with_kvm() {
  local device=$1 command
  shift
  if [ -r "$device" ] && [ -w "$device" ]; then
    exec "$@"
  fi
  printf -v command '%q ' "$@"
  exec sg kvm -c "exec $command"
}

tntmux_android_assert_fixture_parent() {
  python3 "$TNTMUX_EMULATOR_LIFECYCLE_PY" assert-fixture-parent "$@" 9>&-
}

tntmux_android_dump_ui() {
  python3 "$TNTMUX_EMULATOR_LIFECYCLE_PY" dump-ui "$@" 9>&-
}

tntmux_android_resumed_activity() {
  python3 "$TNTMUX_EMULATOR_LIFECYCLE_PY" resumed-activity "$@" 9>&-
}

tntmux_android_wait_for_owned_emulator() {
  python3 "$TNTMUX_EMULATOR_LIFECYCLE_PY" wait-for-owned-emulator "$@" 9>&-
}

tntmux_android_wait_for_guest_ready() {
  python3 "$TNTMUX_EMULATOR_LIFECYCLE_PY" wait-for-guest-ready "$@" 9>&-
}
