#!/usr/bin/env bash
# Android verification: JUnit tests plus the API 36 Compose/AndroidX
# real-process persistence/Keystore, FFI session-list, native termlib, live
# terminal, resize/flow-control, and TOFU instrumentation proof.
#
# The emulator is never downloaded here: the exact installed API 36 Google APIs
# x86_64 system image revision 7 is required, or with TNTMUX_ANDROID_API=37 the
# API 37 one, Android 17, the first that imports Ed25519 keys into the Keystore
# (docs/toolchain-pins.md). The SSH harness image is
# built through the repository's pinned-and-hashed harness script.
#
# A real device runs the same cases instead of the emulator:
# TNTMUX_ANDROID_SERIAL names one, or else TNTMUX_ANDROID_DEFAULT_SERIAL's phone
# is used whenever it is attached; TNTMUX_ANDROID_SERIAL=emulator forces the
# emulator, as does the coverage mode. Both can come from lab.env (lab.env.example),
# which also lists the phones never to use (scripts/android/device-choice.sh). Without a device it falls back to the
# emulator, as CI does. The device reaches the harness at 127.0.0.1 through adb
# reverse, or through adb-relay.py when the reverse lands on another machine. The
# emulator runs with an adb server of its own (the shared one may be remote).

set -euo pipefail

PROG=${0##*/}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# Every TNTMUX_ANDROID_* variable that this script, the scripts it sources or runs, lab.env, and the
# workflows set or read. The script ignores any other, so a misspelled or unknown switch would run
# without the work it names and pass; the run stops instead. This runs before anything is sourced,
# so only the environment's variables are set.
KNOWN_ANDROID_VARIABLES=" TNTMUX_ANDROID_API TNTMUX_ANDROID_BACKGROUND_ONLY \
    TNTMUX_ANDROID_CLIPBOARD_ONLY TNTMUX_ANDROID_COLLECTION_ONLY TNTMUX_ANDROID_COVERAGE \
    TNTMUX_ANDROID_DEFAULT_SERIAL TNTMUX_ANDROID_DEVICE_ONLY \
    TNTMUX_ANDROID_GBOARD_LIVE TNTMUX_ANDROID_HARNESS_CASE TNTMUX_ANDROID_KEYSTORE_ONLY \
    TNTMUX_ANDROID_LIVE_HOST_ADDRESS TNTMUX_ANDROID_LIVE_HOST_CHECKLIST TNTMUX_ANDROID_LIVE_HOST_SSH_TARGET \
    TNTMUX_ANDROID_LIVE_HOST_USER TNTMUX_ANDROID_LOCAL_CASE TNTMUX_ANDROID_LOCAL_REPEAT \
    TNTMUX_ANDROID_PROTECTED_SERIALS TNTMUX_ANDROID_RECOVERY_ONLY TNTMUX_ANDROID_RESTART_ONLY \
    TNTMUX_ANDROID_SERIAL TNTMUX_ANDROID_SIZING_ONLY TNTMUX_ANDROID_TERMINAL_ONLY \
    TNTMUX_ANDROID_WORKSPACE_ONLY "
unknown_android_variables=""
for name in $(compgen -v TNTMUX_ANDROID_ || true); do
  case "$KNOWN_ANDROID_VARIABLES" in
    *" $name "*) ;;
    *) unknown_android_variables+="$name " ;;
  esac
done
if [ -n "$unknown_android_variables" ]; then
  echo "$PROG: unknown variables set: ${unknown_android_variables% } (docs/device-and-phone-tests.md lists the switches)" >&2
  exit 2
fi
unset name unknown_android_variables
export TNTMUX_CI_ROOT="$ROOT"
# shellcheck source=scripts/ci/phase.sh
source "$ROOT/scripts/ci/phase.sh"
# shellcheck source=scripts/android/device-choice.sh
source "$ROOT/scripts/android/device-choice.sh"
LAB_ENV="$ROOT/lab.env"
# In coverage mode the host tests run under JaCoCo (scripts/android/run-coverage.sh) instead of
# :testHostDebug.
COVERAGE_ENABLED=${TNTMUX_ANDROID_COVERAGE:-0}
case "$COVERAGE_ENABLED" in
  0 | 1) ;;
  *)
    echo 'TNTMUX_ANDROID_COVERAGE must be 0 or 1' >&2
    exit 1
    ;;
esac
LOCAL_CASE=${TNTMUX_ANDROID_LOCAL_CASE:-}
WORKSPACE_ONLY=${TNTMUX_ANDROID_WORKSPACE_ONLY:-0}
RECOVERY_ONLY=${TNTMUX_ANDROID_RECOVERY_ONLY:-0}
COLLECTION_ONLY=${TNTMUX_ANDROID_COLLECTION_ONLY:-0}
RESTART_ONLY=${TNTMUX_ANDROID_RESTART_ONLY:-0}
SIZING_ONLY=${TNTMUX_ANDROID_SIZING_ONLY:-0}
# One harness-backed case alone, for working on it (the other single proofs have their own
# switches): hosts, the hosts cases; session-routes, the shell steps that restore the Sessions
# route after a process death; smoke, the minified app's black-box smoke; or one of the terminal or
# clipboard cases below.
HARNESS_CASE=${TNTMUX_ANDROID_HARNESS_CASE:-}
case "$HARNESS_CASE" in
  "") ;;
  hosts | session-routes | smoke | testCursorFollowLineReturnKeepsTileAtLeftEdge | testLiveAttachInputRotationAndFlowControl | testClipboardLargePasteAndVimUseProductionCore)
    [ "$WORKSPACE_ONLY:$RECOVERY_ONLY:$COLLECTION_ONLY:$RESTART_ONLY:$SIZING_ONLY" = 0:0:0:0:0 ] || {
      echo 'choose only one workspace proof' >&2
      exit 1
    }
    WORKSPACE_ONLY=1
    ;;
  *)
    echo 'TNTMUX_ANDROID_HARNESS_CASE must name one harness-backed case' >&2
    exit 1
    ;;
esac
case "$SIZING_ONLY" in
  0) ;;
  1)
    [ "$WORKSPACE_ONLY:$RECOVERY_ONLY:$COLLECTION_ONLY:$RESTART_ONLY" = 0:0:0:0 ] || {
      echo 'choose only one workspace proof' >&2
      exit 1
    }
    WORKSPACE_ONLY=1
    ;;
  *)
    echo 'TNTMUX_ANDROID_SIZING_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
case "$RESTART_ONLY" in
  0) ;;
  1)
    [ "$WORKSPACE_ONLY:$RECOVERY_ONLY:$COLLECTION_ONLY" = 0:0:0 ] || {
      echo 'choose only one workspace proof' >&2
      exit 1
    }
    WORKSPACE_ONLY=1
    ;;
  *)
    echo 'TNTMUX_ANDROID_RESTART_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
case "$COLLECTION_ONLY" in
  0) ;;
  1)
    [ "$WORKSPACE_ONLY:$RECOVERY_ONLY" = 0:0 ] || {
      echo 'choose only one workspace proof' >&2
      exit 1
    }
    WORKSPACE_ONLY=1
    ;;
  *)
    echo 'TNTMUX_ANDROID_COLLECTION_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
case "$RECOVERY_ONLY" in
  0) ;;
  1)
    [ "$WORKSPACE_ONLY" = 0 ] || {
      echo 'choose workspace-only or recovery-only, not both' >&2
      exit 1
    }
    WORKSPACE_ONLY=1
    ;;
  *)
    echo 'TNTMUX_ANDROID_RECOVERY_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
case "$WORKSPACE_ONLY" in
  0) ;;
  1)
    [ -z "${GITHUB_ACTIONS:-}" ] && [ -z "$LOCAL_CASE" ] || {
      echo 'workspace-only proof is manual and cannot combine with local fixtures' >&2
      exit 1
    }
    [ "$COVERAGE_ENABLED:${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" = 0:0:0:0:0 ] || {
      echo 'workspace-only proof cannot combine with coverage, tier, or live-host modes' >&2
      exit 1
    }
    ;;
  *)
    echo 'TNTMUX_ANDROID_WORKSPACE_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
# The whole device tier (every case, as by default) without the host JUnit tests and lint,
# which the host lanes own: manual, and built as the workspace proofs are.
DEVICE_ONLY=${TNTMUX_ANDROID_DEVICE_ONLY:-0}
case "$DEVICE_ONLY" in
  0) ;;
  1)
    [ -z "${GITHUB_ACTIONS:-}" ] && [ -z "$LOCAL_CASE" ] && [ "$WORKSPACE_ONLY" = 0 ] \
      && [ "${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" = 0:0:0:0 ] || {
      echo 'the device-only tier is manual and runs alone' >&2
      exit 1
    }
    [ "$COVERAGE_ENABLED" = 0 ] || {
      echo 'the device-only tier cannot combine with coverage' >&2
      exit 1
    }
    ;;
  *)
    echo 'TNTMUX_ANDROID_DEVICE_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
# The live Gboard nightly (docs/keyboard.md, "Live Gboard nightly"): the trace build on the emulator, whose pinned
# Gboard is authoritative, driven by scripts/android/gboard-trace.py live. It runs alone, and never on a device.
# "voice" records the voice trace instead, on a phone with a person speaking. "programs" runs the cases that
# TNTMUX_GBOARD_CASES gives, an executable taking gboard-trace.py live's arguments, in a tile on TNTMUX_GBOARD_HOST.
# That host is a harness container already running on an internal network. It publishes no port, so the emulator
# reaches it through a relay on this machine's loopback (loopback-relay.py).
GBOARD_LIVE=${TNTMUX_ANDROID_GBOARD_LIVE:-0}
case "$GBOARD_LIVE" in
  0) ;;
  1 | voice | programs)
    [ -z "$LOCAL_CASE" ] && [ "$WORKSPACE_ONLY:$DEVICE_ONLY:$COVERAGE_ENABLED" = 0:0:0 ] \
      && [ "${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" = 0:0:0:0 ] || {
      echo 'the live Gboard nightly runs alone' >&2
      exit 1
    }
    [ "$GBOARD_LIVE" = voice ] || TNTMUX_ANDROID_SERIAL=emulator
    ;;
  *)
    echo 'TNTMUX_ANDROID_GBOARD_LIVE must be 0, 1, voice or programs' >&2
    exit 1
    ;;
esac
# The Keystore suites use their modules' test APKs and need no SSH harness.
KEYSTORE_ONLY=${TNTMUX_ANDROID_KEYSTORE_ONLY:-0}
case "$KEYSTORE_ONLY" in
  0) ;;
  1) [ -z "$LOCAL_CASE" ] && [ "$WORKSPACE_ONLY:$DEVICE_ONLY:$GBOARD_LIVE:$COVERAGE_ENABLED" = 0:0:0:0 ] \
    && [ "${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" = 0:0:0:0 ] || {
    echo 'the Keystore suites run alone' >&2
    exit 1
  } ;;
  *)
    echo 'TNTMUX_ANDROID_KEYSTORE_ONLY must be 0 or 1' >&2
    exit 1
    ;;
esac
# The emulator's API level. 37 is Android 17, on the emulator only: the live Gboard nightly's keyboard is the API 36
# image's.
API=${TNTMUX_ANDROID_API:-36}
case "$API" in
  36) IMAGE_LEVEL=android-36 ;;
  37)
    [ "$GBOARD_LIVE" = 0 ] || {
      echo 'the live Gboard nightly runs on API 36' >&2
      exit 1
    }
    IMAGE_LEVEL=android-37.0
    TNTMUX_ANDROID_SERIAL=emulator
    ;;
  *)
    echo 'TNTMUX_ANDROID_API must be 36 or 37' >&2
    exit 1
    ;;
esac
if [ "$GBOARD_LIVE" = programs ] && { [ -z "${TNTMUX_GBOARD_HOST:-}" ] || [ ! -x "${TNTMUX_GBOARD_CASES:-}" ]; }; then
  echo 'programs needs TNTMUX_GBOARD_HOST (a running harness container) and TNTMUX_GBOARD_CASES (an executable)' >&2
  exit 1
fi
LOCAL_REPEAT=${TNTMUX_ANDROID_LOCAL_REPEAT:-1}
if [ -n "$LOCAL_CASE" ]; then
  [ -z "${GITHUB_ACTIONS:-}" ] || {
    echo 'local case selection is forbidden in CI' >&2
    exit 1
  }
  case "$LOCAL_CASE" in
    testStaticFixtureParsesThroughNativeTermlib | testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws | testImeTransactionBoundPreventsJniFanoutBehindBlockedSend) ;;
    *)
      echo 'local case must be an allowlisted self-contained terminal fixture' >&2
      exit 1
      ;;
  esac
  case "$LOCAL_REPEAT" in
    1 | 2 | 3 | 4 | 5) ;;
    *)
      echo 'local repetitions must be 1 through 5' >&2
      exit 1
      ;;
  esac
  [ "$COVERAGE_ENABLED:${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" = 0:0:0:0:0 ] || {
    echo 'local case selection cannot combine with coverage, tier, or live-host modes' >&2
    exit 1
  }
elif [ "$LOCAL_REPEAT" != 1 ]; then
  echo 'local repetitions require an explicit local case' >&2
  exit 1
fi
# shellcheck source=scripts/android/emulator-lifecycle.sh
source "$ROOT/scripts/android/emulator-lifecycle.sh"
STARTUP_FIXTURE_LOCK=""
# Acceptance downloads the assembly job's APKs into an otherwise clean checkout.
# Validate the pair for this emulator before taking its lock or booting it.
APP_PKG=com.tntmux.dev
APP_PKG_RE='com\.tntmux\.dev'
TEST_PKG="${APP_PKG}.test"
ACTIVITY_COMPONENT="${APP_PKG}/com.tntmux.MainActivity"
SERVICE_COMPONENT="${APP_PKG}/com.tntmux.WorkspaceService"
PREBUILT_APKS=
APP_APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
keyvault_apk="$ROOT/android/core/keyvault/build/outputs/apk/androidTest/debug/keyvault-debug-androidTest.apk"
secrets_apk="$ROOT/android/core/secrets/build/outputs/apk/androidTest/debug/secrets-debug-androidTest.apk"
# The black-box smoke's pair: the app's minified build, and the test APK that drives it through the screen.
MINIFIED_APK="$ROOT/android/app/build/outputs/apk/minified/app-minified.apk"
SMOKE_APK="$ROOT/android/app/smoke/build/outputs/apk/minified/smoke-minified.apk"
while [ "$#" -gt 0 ]; do
  [ "$#" -ge 2 ] && [ -n "$2" ] || {
    echo "$PROG: expected an option and a path" >&2
    exit 1
  }
  case "$1" in
    --prebuilt-apks)
      [ -z "$PREBUILT_APKS" ] || {
        echo "$PROG: --prebuilt-apks specified more than once" >&2
        exit 1
      }
      PREBUILT_APKS=$2
      shift 2
      ;;
    --startup-fixture)
      [ -z "$STARTUP_FIXTURE_LOCK" ] || {
        echo "$PROG: --startup-fixture specified more than once" >&2
        exit 1
      }
      case "$2" in
        /*) STARTUP_FIXTURE_LOCK=$2 ;;
        *)
          echo "$PROG: fixture lock must be an absolute path" >&2
          exit 1
          ;;
      esac
      shift 2
      ;;
    *)
      echo "$PROG: expected --prebuilt-apks <directory> or --startup-fixture <lock>" >&2
      exit 1
      ;;
  esac
done
if [ -n "$PREBUILT_APKS" ]; then
  TNTMUX_ANDROID_SERIAL=emulator
  if [ -n "$LOCAL_CASE" ] || [ "$WORKSPACE_ONLY:$DEVICE_ONLY:$GBOARD_LIVE:$COVERAGE_ENABLED" != 0:0:0:0 ] \
    || [ "${TNTMUX_ANDROID_TERMINAL_ONLY:-0}:${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}:${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}:${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}" != 0:0:0:0 ]; then
    echo "$PROG: prebuilt APKs run the full device suite or the Keystore suites" >&2
    exit 1
  fi
  APP_APK="$PREBUILT_APKS/${APP_APK##*/}"
  TEST_APK="$PREBUILT_APKS/${TEST_APK##*/}"
  keyvault_apk="$PREBUILT_APKS/${keyvault_apk##*/}"
  secrets_apk="$PREBUILT_APKS/${secrets_apk##*/}"
  MINIFIED_APK="$PREBUILT_APKS/${MINIFIED_APK##*/}"
  SMOKE_APK="$PREBUILT_APKS/${SMOKE_APK##*/}"
  pair=("$APP_APK" "$TEST_APK" "$MINIFIED_APK" "$SMOKE_APK")
  if [ "$KEYSTORE_ONLY" = 1 ]; then pair=("$keyvault_apk" "$secrets_apk"); fi
  for apk in "${pair[@]}"; do
    [ -s "$apk" ] || {
      echo "$PROG: missing $apk. Rerun the assembly job and its dependents." >&2
      exit 1
    }
  done
  sha256sum "${pair[@]}" >&2
fi
# The Android SDK the Android Gradle plugin builds with: android/local.properties' sdk.dir, else ANDROID_HOME.
sdk_dir=$(sed -n 's/^sdk\.dir=//p' "$ROOT/android/local.properties" 2>/dev/null || true)
ANDROID_HOME=${sdk_dir:-${ANDROID_HOME:-}}
[ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME" ] || {
  echo "$PROG: no Android SDK: set sdk.dir in android/local.properties, or ANDROID_HOME" >&2
  exit 1
}
export ANDROID_HOME

IMAGE_DIR="$ANDROID_HOME/system-images/$IMAGE_LEVEL/google_apis/x86_64"
IMAGE_PACKAGE="system-images;$IMAGE_LEVEL;google_apis;x86_64"
PACKAGE_XML="$IMAGE_DIR/package.xml"
AVDMANAGER="$ANDROID_HOME/cmdline-tools/23.0/bin/avdmanager"
EMULATOR="$ANDROID_HOME/emulator/emulator"
EMULATOR_LIBS="$ANDROID_HOME/emulator/lib64/qt/lib:$ANDROID_HOME/emulator/lib64"
ADB="$ANDROID_HOME/platform-tools/adb"
SERIAL="emulator-5556"
AVD_NAME="tntmux-device-api$API-$$"
# shellcheck source=scripts/toolchain/catalog.sh
source "$ROOT/scripts/toolchain/catalog.sh"
CMAKE_VERSION=$(tntmux_catalog_version android-cmake)
NDK_VERSION=$(tntmux_catalog_version android-ndk)

# A device instead of the emulator (see the header). The fixture entry below
# never chooses one: it tests the emulator's startup and never reaches ADB.
DEVICE_SERIAL=""
if [ -z "$STARTUP_FIXTURE_LOCK" ]; then
  # The nightly's coverage mode never picks the default phone (TNTMUX_ANDROID_DEFAULT_SERIAL): it runs on the
  # emulator, as CI does.
  defaults=0
  [ "$COVERAGE_ENABLED" = 1 ] || defaults=1
  DEVICE_SERIAL=$(tntmux_android_device_choice "$LAB_ENV" "$ADB" "$defaults") || {
    echo "$PROG: no device chosen (above)" >&2
    exit 1
  }
fi
if [ -n "$DEVICE_SERIAL" ]; then
  SERIAL=$DEVICE_SERIAL
fi
[ "$GBOARD_LIVE" != voice ] || [ -n "$DEVICE_SERIAL" ] || {
  echo "$PROG: the voice trace needs a phone: the emulator's microphone can't carry speech" >&2
  exit 1
}
# The emulator reaches the host's loopback here; a device reaches it through adb reverse.
HARNESS_ADDRESS=10.0.2.2
[ -z "$DEVICE_SERIAL" ] || HARNESS_ADDRESS=127.0.0.1
DEVICE_PREPARED=0
DEVICE_SETTINGS=()
DEVICE_REVERSE=""
DEVICE_RELAY_PID=""
PRIVATE_ADB_PORT=""

# This runner owns a fixed host port and ADB serial. The lock path must not
# depend on caller-controlled TMPDIR: every invocation on the host has to
# contend on the same inode. Acquire it before creating resources or
# installing cleanup so a loser cannot address another run's emulator.
command -v flock >/dev/null 2>&1 || {
  echo "$PROG: flock is required to own the fixed Android emulator serial" >&2
  exit 1
}
EMULATOR_LOCK=$(tntmux_android_emulator_lock_path "$SERIAL" "$STARTUP_FIXTURE_LOCK")
exec 9>"$EMULATOR_LOCK"
flock -n 9 || {
  echo "$PROG: $SERIAL is owned by another Android test run; refusing to disturb it" >&2
  exit 1
}

# /tmp may be a small tmpfs; keep the disposable AVD on the
# workspace disk where the pinned image's 7+ GiB userdata file fits.
mkdir -p "$ROOT/.ci"
if [ -z "$STARTUP_FIXTURE_LOCK" ] && [ -z "$DEVICE_SERIAL" ]; then
  MIN_WORKSPACE_FREE_KIB=12582912
  WORKSPACE_FREE_KIB=$(df -Pk "$ROOT/.ci" | awk 'NR == 2 { print $4 }')
  case "$WORKSPACE_FREE_KIB" in
    "" | *[!0-9]*)
      echo "$PROG: could not determine free space for $ROOT/.ci" >&2
      exit 1
      ;;
  esac
  [ "$WORKSPACE_FREE_KIB" -ge "$MIN_WORKSPACE_FREE_KIB" ] || {
    echo "$PROG: Android emulator requires at least $MIN_WORKSPACE_FREE_KIB KiB free in $ROOT/.ci" >&2
    echo "$PROG: only $WORKSPACE_FREE_KIB KiB is available" >&2
    exit 1
  }
fi
AVD_HOME=$(mktemp -d "$ROOT/.ci/tntmux-device-avd.XXXXXX")
EMULATOR_LOG="$AVD_HOME/emulator.log"
EMULATOR_PID=""
HARNESS_WORK=$(mktemp -d "$ROOT/.ci/tntmux-device-harness.XXXXXX")
HARNESS_CID=""
# Whether this run started HARNESS_CID, and so removes it.
HARNESS_OWNED=1
HOST_RELAY_PID=""
HARNESS_RESERVER_CID=""
HARNESS_PORT=""
REFUSED_CID=""
REFUSED_PORT=""
TERMINAL_ONLY=${TNTMUX_ANDROID_TERMINAL_ONLY:-0}
# Workspace proofs skip the hosts and session-list groups, except the hosts cases or the session route steps alone.
[ "$WORKSPACE_ONLY" = 0 ] || [ "$HARNESS_CASE" = hosts ] || [ "$HARNESS_CASE" = session-routes ] || TERMINAL_ONLY=1
BACKGROUND_ONLY=${TNTMUX_ANDROID_BACKGROUND_ONLY:-0}
CLIPBOARD_ONLY=${TNTMUX_ANDROID_CLIPBOARD_ONLY:-0}
LIVE_HOST_CHECKLIST=${TNTMUX_ANDROID_LIVE_HOST_CHECKLIST:-0}
# The black-box smoke runs alone, or last wherever every default group runs (by default, device-only, and before the
# live-host checklist): installing the minified app replaces the debug build. Coverage runs leave it out, since the
# minified app carries no coverage agent.
SMOKE=0
if [ "$HARNESS_CASE" = smoke ] || { [ -z "$LOCAL_CASE" ] && [ -z "$HARNESS_CASE" ] \
  && [ "$WORKSPACE_ONLY:$GBOARD_LIVE:$KEYSTORE_ONLY:$COVERAGE_ENABLED" = 0:0:0:0 ] \
  && [ "$TERMINAL_ONLY:$BACKGROUND_ONLY:$CLIPBOARD_ONLY" = 0:0:0 ]; }; then
  SMOKE=1
fi
smoke_tasks=()
[ "$SMOKE" = 0 ] || smoke_tasks=(:app:assembleMinified :app:smoke:assembleMinified)
# The harness's password user, whom the smoke adds through the host form.
SMOKE_PASSWORD=$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')
LIVE_HOST_SSH_TARGET=$(tntmux_lab_env "$LAB_ENV" TNTMUX_ANDROID_LIVE_HOST_SSH_TARGET)
LIVE_HOST_SESSION_STARTED=0
CLEANUP_DONE=0
RECOVERY_DROP_PID=""
case "$TERMINAL_ONLY" in
  0 | 1) ;;
  *)
    echo "$PROG: TNTMUX_ANDROID_TERMINAL_ONLY must be 0 or 1" >&2
    exit 1
    ;;
esac
case "$BACKGROUND_ONLY" in
  0 | 1) ;;
  *)
    echo "$PROG: TNTMUX_ANDROID_BACKGROUND_ONLY must be 0 or 1" >&2
    exit 1
    ;;
esac
case "$CLIPBOARD_ONLY" in
  0 | 1) ;;
  *)
    echo "$PROG: TNTMUX_ANDROID_CLIPBOARD_ONLY must be 0 or 1" >&2
    exit 1
    ;;
esac
if [ $((TERMINAL_ONLY + BACKGROUND_ONLY + CLIPBOARD_ONLY)) -gt 1 ]; then
  echo "$PROG: TERMINAL_ONLY, BACKGROUND_ONLY, and CLIPBOARD_ONLY are mutually exclusive" >&2
  exit 1
fi
case "$LIVE_HOST_CHECKLIST" in
  0 | 1) ;;
  *)
    echo "$PROG: TNTMUX_ANDROID_LIVE_HOST_CHECKLIST must be 0 or 1" >&2
    exit 1
    ;;
esac

cleanup() {
  local status=$?
  local cid
  local directory
  local emulator_pid

  trap - EXIT
  trap '' INT TERM
  if [ "$CLEANUP_DONE" = 1 ]; then
    return "$status"
  fi
  CLEANUP_DONE=1
  if [ -n "$RECOVERY_DROP_PID" ]; then
    kill "$RECOVERY_DROP_PID" 2>/dev/null || true
    wait "$RECOVERY_DROP_PID" 2>/dev/null || true
    RECOVERY_DROP_PID=""
  fi
  if [ "$status" -ne 0 ] && { [ "$RECOVERY_ONLY" = 1 ] || [ "$COLLECTION_ONLY" = 1 ] || [ "$RESTART_ONLY" = 1 ]; } \
    && { [ -f "$EMULATOR_LOG" ] || [ "$DEVICE_PREPARED" = 1 ]; }; then
    local recovery_diagnostic
    if recovery_diagnostic=$(mktemp "$ROOT/.ci/android-recovery-failure.XXXXXX.log"); then
      [ ! -f "$EMULATOR_LOG" ] || cp "$EMULATOR_LOG" "$recovery_diagnostic" || true
      # Cleanup's ignored TERM is inherited: only KILL bounds adb here (it waits forever
      # on a device that never registered).
      timeout -s KILL 10 "$ADB_BINARY" -s "$SERIAL" logcat -d -t 400 >>"$recovery_diagnostic" 2>&1 9>&- || true
      echo "$PROG: retained recovery boot/platform diagnostics: $recovery_diagnostic" >&2
    fi
  fi
  if [ "$DEVICE_PREPARED" = 1 ]; then
    # The device outlives the run: no app left reconnecting to a harness that is
    # gone, no reverse port or pushed test file left behind, its settings restored.
    DEVICE_PREPARED=0
    local setting
    local scale
    # (Every timeout-bounded adb shell reads /dev/null: timeout runs it in a background process group, where
    # reading a terminal would stop both for good.)
    timeout -s KILL 10 "$ADB_BINARY" -s "$SERIAL" shell am force-stop "$APP_PKG" </dev/null >/dev/null 2>&1 9>&- || true
    if [ -n "$DEVICE_RELAY_PID" ]; then
      # The relay stops its own device listener as it ends.
      kill "$DEVICE_RELAY_PID" 2>/dev/null || true
      wait "$DEVICE_RELAY_PID" 2>/dev/null || true
      DEVICE_RELAY_PID=""
    fi
    if [ -n "$DEVICE_REVERSE" ]; then
      timeout -s KILL 10 "$ADB_BINARY" -s "$SERIAL" reverse --remove "$DEVICE_REVERSE" >/dev/null 2>&1 9>&- || true
    fi
    timeout -s KILL 10 "$ADB_BINARY" -s "$SERIAL" shell 'rm -f /data/local/tmp/tntmux-test-* /sdcard/tntmux-window.xml' </dev/null >/dev/null 2>&1 9>&- || true
    for setting in "${DEVICE_SETTINGS[@]}"; do
      scale=${setting#*=}
      # An unset scale gets its default, 1, explicitly. Deleting the setting leaves the
      # window manager on the run's 0, so animators stay off after the run (seen on a
      # Pixel 5): it reads an unset scale as "keep the current one".
      [ "$scale" != null ] || scale=1
      timeout -s KILL 10 "$ADB_BINARY" -s "$SERIAL" shell settings put global "${setting%%=*}" "$scale" </dev/null >/dev/null 2>&1 9>&- || true
    done
  fi

  if [ "$LIVE_HOST_SESSION_STARTED" = 1 ]; then
    LIVE_HOST_SESSION_STARTED=0
    ssh -o BatchMode=yes -- "$LIVE_HOST_SSH_TARGET" \
      'env -u TMUX tmux kill-session -t =tntmux-shell 2>/dev/null || true; rm -f /tmp/tntmux-checklist-vim' \
      >/dev/null 2>&1 || true
  fi
  cid=$REFUSED_CID
  REFUSED_CID=""
  if [ -n "$cid" ]; then
    docker rm -f "$cid" >/dev/null 2>&1 || true
  fi
  cid=$HARNESS_CID
  HARNESS_CID=""
  if [ -n "$cid" ] && [ "$HARNESS_OWNED" = 1 ]; then
    docker rm -f "$cid" >/dev/null 2>&1 || true
  elif [ -n "$cid" ]; then
    # Another run's container stays, with nothing of this run's left running in it.
    timeout -s KILL 15 docker exec -u tntmux "$cid" env -u TMUX tmux kill-session -t live </dev/null >/dev/null 2>&1 9>&- || true
  fi
  if [ -n "$HOST_RELAY_PID" ]; then
    kill "$HOST_RELAY_PID" 2>/dev/null || true
    wait "$HOST_RELAY_PID" 2>/dev/null || true
    HOST_RELAY_PID=""
  fi
  cid=$HARNESS_RESERVER_CID
  HARNESS_RESERVER_CID=""
  if [ -n "$cid" ]; then
    docker rm -f "$cid" >/dev/null 2>&1 || true
  fi
  emulator_pid=$EMULATOR_PID
  EMULATOR_PID=""
  if [ -n "$emulator_pid" ]; then
    kill "$emulator_pid" >/dev/null 2>&1 || true
    for _ in 1 2 3 4 5; do
      kill -0 "$emulator_pid" >/dev/null 2>&1 || break
      sleep 1
    done
    kill -KILL "$emulator_pid" >/dev/null 2>&1 || true
    wait "$emulator_pid" >/dev/null 2>&1 || true
  fi
  if [ -n "$PRIVATE_ADB_PORT" ]; then
    local port=$PRIVATE_ADB_PORT
    PRIVATE_ADB_PORT=""
    timeout -s KILL 10 "$ADB_BINARY" -P "$port" kill-server </dev/null >/dev/null 2>&1 9>&- || true
    # A server that didn't answer: its own command line names its port ([a] keeps this shell out).
    pkill -KILL -f "[a]db -L tcp:$port fork-server" >/dev/null 2>&1 || true
  fi
  directory=$AVD_HOME
  AVD_HOME=""
  if [ -n "$directory" ]; then
    rm -rf "$directory" || true
  fi
  directory=$HARNESS_WORK
  HARNESS_WORK=""
  if [ -n "$directory" ]; then
    rm -rf "$directory" || true
  fi
  return "$status"
}

exit_for_signal() {
  local status=$1

  trap '' INT TERM
  exit "$status"
}

trap cleanup EXIT
trap 'exit_for_signal 130' INT
trap 'exit_for_signal 143' TERM

[ -f "$PACKAGE_XML" ] || {
  echo "$PROG: missing exact emulator image: $IMAGE_PACKAGE revision 7" >&2
  exit 1
}
check_build_tool() {
  local name=$1 version=$2
  local metadata="$ANDROID_HOME/$name/$version/package.xml"
  if ! python3 - "$metadata" "$name;$version" "$version" <<'PY'
import sys
import xml.etree.ElementTree as ET

metadata, expected_path, expected_revision = sys.argv[1:]
try:
    package = ET.parse(metadata).getroot().find("{*}localPackage")
    version = package.find("{*}revision")
    revision = ".".join(version.findtext("{*}" + field, "").strip() for field in ("major", "minor", "micro"))
except (OSError, ET.ParseError, AttributeError):
    raise SystemExit(1)
raise SystemExit(package.get("path") != expected_path or revision != expected_revision)
PY
  then
    echo "$PROG: expected SDK metadata for $name;$version in $metadata" >&2
    exit 1
  fi
}
if [ -z "$PREBUILT_APKS" ]; then
  check_build_tool cmake "$CMAKE_VERSION"
  check_build_tool ndk "$NDK_VERSION"
fi
grep -qF "<localPackage path=\"$IMAGE_PACKAGE\"" "$PACKAGE_XML" || {
  echo "$PROG: installed image metadata does not match $IMAGE_PACKAGE" >&2
  exit 1
}
# Both images record revision 7 (Google's index lists the API 37 one as revision 8).
grep -q '<revision><major>7</major></revision>' "$PACKAGE_XML" || {
  echo "$PROG: API $API image is not pinned revision 7" >&2
  exit 1
}
# The image names the oldest emulator it runs on; the installed one must be at least that.
emulator_revision() {
  sed -n "s|.*$1<major>\([0-9]*\)</major><minor>\([0-9]*\)</minor><micro>\([0-9]*\)</micro>.*|\1.\2.\3|p" "$2"
}
image_needs=$(emulator_revision '<dependency path="emulator"><min-revision>' "$PACKAGE_XML")
emulator_is=$(emulator_revision '<localPackage path="emulator"[^>]*>.*<revision>' "$ANDROID_HOME/emulator/package.xml")
[ -n "$image_needs" ] && [ -n "$emulator_is" ] \
  && [ "$(printf '%s\n%s\n' "$image_needs" "$emulator_is" | sort -V | head -n1)" = "$image_needs" ] || {
  echo "$PROG: API $API image needs emulator ${image_needs:-?}; installed is ${emulator_is:-?}" >&2
  exit 1
}
for tool in "$AVDMANAGER" "$EMULATOR" "$ADB"; do
  [ -x "$tool" ] || {
    echo "$PROG: required Android tool is missing: $tool" >&2
    exit 1
  }
done
ADB_BINARY=$ADB
adb_without_emulator_lock() {
  tntmux_android_without_emulator_lock "$ADB_BINARY" "$@"
}
ADB=adb_without_emulator_lock
[ -f "$ANDROID_HOME/emulator/lib64/qt/lib/libX11-xcb.so.1" ] || {
  echo "$PROG: pinned emulator is missing its bundled libX11-xcb runtime" >&2
  exit 1
}

# The explicit fixture entry exercises lock/startup/signal cleanup only.
# A private lock can NEVER reach a build, ADB command or real emulator launch.
[ -z "$STARTUP_FIXTURE_LOCK" ] || exit 0

# The host lane writes its evidence to the run's directory, which the summary reads. Made here, once every
# mode is checked, so a refused run leaves none behind.
if [ "$COVERAGE_ENABLED" = 1 ] && [ -z "${TNTMUX_CI_RUN_DIR:-}" ]; then
  TNTMUX_CI_RUN_DIR=$(python3 "$ROOT/scripts/ci/measure.py" init)
  export TNTMUX_CI_RUN_DIR
fi
GRADLE="$ROOT/android/gradlew"
if [ -n "$PREBUILT_APKS" ]; then
  echo "$PROG: installing the assembly job's APKs" >&2
elif [ "$GBOARD_LIVE" != 0 ]; then
  # The trace build, which logs the keyboard's calls, and the instrumentation that seeds its tile.
  ci_phase android.gboard-build python3 "$ROOT/scripts/android/gboard-trace.py" build --with-tests 9>&-
elif [ "$KEYSTORE_ONLY" = 1 ]; then
  ci_phase android.keystore-build "$GRADLE" -p "$ROOT/android" --console=plain ${TNTMUX_GRADLE_PROJECT_CACHE_DIR:+"--project-cache-dir=$TNTMUX_GRADLE_PROJECT_CACHE_DIR"} \
    :core:keyvault:assembleDebugAndroidTest :core:secrets:assembleDebugAndroidTest 9>&-
elif [ "$WORKSPACE_ONLY" = 1 ] || [ "$DEVICE_ONLY" = 1 ]; then
  ci_phase android.workspace-build "$GRADLE" -p "$ROOT/android" --console=plain ${TNTMUX_GRADLE_PROJECT_CACHE_DIR:+"--project-cache-dir=$TNTMUX_GRADLE_PROJECT_CACHE_DIR"} \
    :app:assembleDebug :app:assembleDebugAndroidTest ${smoke_tasks[@]+"${smoke_tasks[@]}"} 9>&-
elif [ -n "$LOCAL_CASE" ]; then
  # Diagnose one self-contained device contract, not JVM/live/soak coverage.
  ci_phase android.local-build "$GRADLE" -p "$ROOT/android" --console=plain ${TNTMUX_GRADLE_PROJECT_CACHE_DIR:+"--project-cache-dir=$TNTMUX_GRADLE_PROJECT_CACHE_DIR"} \
    :app:assembleDebug :app:assembleDebugAndroidTest 9>&-
else
  unit_tasks=(:testHostDebug)
  if [ "$COVERAGE_ENABLED" = 1 ]; then
    # Run the host lane with every module's lint and dependency analysis (:lintHost).
    "$ROOT/scripts/android/run-coverage.sh" host --lint 9>&-
    unit_tasks=()
  fi
  echo "$PROG: building the app and its test APK, with lint and any host JUnit tests" >&2
  ci_phase android.gradle-build python3 "$ROOT/scripts/ci/gradle_run.py" -- \
    "$GRADLE" -p "$ROOT/android" --console=plain ${TNTMUX_GRADLE_PROJECT_CACHE_DIR:+"--project-cache-dir=$TNTMUX_GRADLE_PROJECT_CACHE_DIR"} \
    "${unit_tasks[@]}" :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest \
    ${smoke_tasks[@]+"${smoke_tasks[@]}"} 9>&-
fi
if [ -z "$PREBUILT_APKS" ]; then
  "$ROOT/scripts/android/stop-ci-gradle.sh" "before the device tier" 9>&-
fi

if [ -n "$DEVICE_SERIAL" ]; then
  [ "$("$ADB" -s "$SERIAL" get-state 2>/dev/null)" = device ] || {
    echo "$PROG: device $SERIAL is not attached and online" >&2
    exit 1
  }
  # Its own serial number too: an adb serial can be an address, not the phone's.
  protected_serials=$(tntmux_android_protected "$LAB_ENV")
  device_number=$("$ADB" -s "$SERIAL" shell getprop ro.serialno | tr -d '\r')
  if [ -z "$device_number" ] || tntmux_android_listed "$protected_serials" "$device_number"; then
    echo "$PROG: $SERIAL is protected (TNTMUX_ANDROID_PROTECTED_SERIALS), or its serial number is unknown; refusing to clear its app" >&2
    exit 1
  fi
  echo "$PROG: running on device $SERIAL instead of the emulator" >&2
  # Restored by cleanup: these are the device's own settings.
  for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
    DEVICE_SETTINGS+=("$setting=$("$ADB" -s "$SERIAL" shell settings get global "$setting" | tr -d '\r')")
  done
  DEVICE_PREPARED=1
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_WAKEUP
  "$ADB" -s "$SERIAL" shell wm dismiss-keyguard
else
  # An emulator registers with the adb server on its own machine, and the default
  # server need not be local: adb can reach a phone through a server on another
  # machine, which never sees the emulator. This path runs its own server at a free
  # local port: the emulator, every adb call and adb-relay.py follow
  # ANDROID_ADB_SERVER_PORT. Cleanup stops it; a device keeps the shared server.
  # Before the server starts: a new server attaches to every local emulator at once,
  # which would disturb one already on the fixed ports.
  for port in 5556 5557; do
    if timeout 1 bash -c "exec 3<>/dev/tcp/127.0.0.1/$port" 2>/dev/null; then
      echo "$PROG: 127.0.0.1:$port is already in use; refusing to disturb it" >&2
      exit 1
    fi
  done
  # (On a machine with phones attached, this server would claim them for the run too;
  # there, a device is normally chosen instead.)
  PRIVATE_ADB_PORT=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
  export ANDROID_ADB_SERVER_PORT=$PRIVATE_ADB_PORT
  timeout -s KILL 30 "$ADB_BINARY" start-server </dev/null >/dev/null 2>&1 9>&- || {
    echo "$PROG: could not start a private adb server at 127.0.0.1:$PRIVATE_ADB_PORT" >&2
    exit 1
  }
  echo "$PROG: the emulator uses a private adb server at 127.0.0.1:$PRIVATE_ADB_PORT" >&2
  if "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
    echo "$PROG: $SERIAL is already in use; refusing to disturb it" >&2
    exit 1
  fi
fi

if [ -z "$DEVICE_SERIAL" ]; then
  export ANDROID_AVD_HOME="$AVD_HOME"
  printf 'no\n' | "$AVDMANAGER" create avd \
    --force \
    --name "$AVD_NAME" \
    --package "$IMAGE_PACKAGE" \
    --device "pixel_6" >/dev/null

  # A headless machine may have no X11 stack. GPU-off is sufficient for
  # Compose semantics tests; explicitly disabling Vulkan prevents its headless
  # software renderer from loading X11 WSI libraries.
  tntmux_android_exec_with_kvm /dev/kvm env "LD_LIBRARY_PATH=$EMULATOR_LIBS" "ANDROID_ADB_SERVER_PORT=$PRIVATE_ADB_PORT" \
    "$EMULATOR" -avd "$AVD_NAME" -port 5556 -no-window -no-audio -no-boot-anim -no-snapshot -wipe-data -gpu off \
    -feature -Vulkan -accel on -show-kernel >"$EMULATOR_LOG" 2>&1 9>&- &
  EMULATOR_PID=$!

  echo "$PROG: waiting for exact API $API emulator" >&2
  # Up to 10 minutes (300 polls 2 s apart): under nested KVM on a busy machine, a boot can
  # take 5 to 6 minutes, and still be unpacking APEXes after 3.
  # shellcheck disable=SC2016 # Arguments are expanded by the owned child shell.
  if ! ci_phase android.emulator-boot bash -c 'source "$1"; shift; tntmux_android_wait_for_owned_emulator "$@"' bash \
    "$ROOT/scripts/android/emulator-lifecycle.sh" \
    "$ADB_BINARY" "$SERIAL" "$EMULATOR_PID" "$AVD_NAME" "$EMULATOR_LOG" 300 9>&-; then
    boot_failure_log=$(mktemp "$ROOT/.ci/android-boot-failure.XXXXXX.log")
    cp "$EMULATOR_LOG" "$boot_failure_log"
    timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -t 200 </dev/null >>"$boot_failure_log" 2>&1 9>&- || true
    echo "$PROG: retained boot diagnostics in $boot_failure_log" >&2
    exit 1
  fi
  echo "$PROG: adb -P $PRIVATE_ADB_PORT devices: $("$ADB" devices | awk -v serial="$SERIAL" '$1 == serial' | tr -s '\t' ' ')" >&2
fi

"$ADB" -s "$SERIAL" shell settings put global window_animation_scale 0
"$ADB" -s "$SERIAL" shell settings put global transition_animation_scale 0
"$ADB" -s "$SERIAL" shell settings put global animator_duration_scale 0

install_apk() {
  local package=$1 apk=$2
  "$ADB" -s "$SERIAL" install -r "$apk" >/dev/null && return
  # A device may hold another build of the app (another key, not debuggable).
  # The emulator is always fresh, and pm clear wipes this device's data anyway.
  [ -n "$DEVICE_SERIAL" ] || return 1
  echo "$PROG: replacing $package's other build on $SERIAL" >&2
  "$ADB" -s "$SERIAL" uninstall "$package" >/dev/null
  "$ADB" -s "$SERIAL" install -r "$apk" >/dev/null
}
if [ "$KEYSTORE_ONLY" = 1 ]; then
  for apk in "$keyvault_apk" "$secrets_apk"; do
    [ -f "$apk" ] || {
      echo "$PROG: missing Keystore test APK: $apk" >&2
      exit 1
    }
  done
  run_keystore_case() {
    local phase=$1 module=$2 test=$3 failure
    ci_phase "android.$phase" bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" \
      shell am instrument -w -r -e class "com.tntmux.core.$module.$test" \
      "com.tntmux.core.$module.test/androidx.test.runner.AndroidJUnitRunner" 9>&- || {
      failure=$(mktemp "$ROOT/.ci/android-keystore-failure.XXXXXX.log")
      timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -b crash -b main -t 300 </dev/null >"$failure" 2>&1 9>&- || true
      echo "$PROG: retained $test diagnostics: $failure" >&2
      exit 1
    }
  }
  install_apk com.tntmux.core.keyvault.test "$keyvault_apk"
  "$ADB" -s "$SERIAL" shell pm clear com.tntmux.core.keyvault.test >/dev/null
  run_keystore_case keystore-import keyvault \
    'KeystoreImportInstrumentationTest#anEd25519KeyImportsIntoTheKeystoreAndIsKeptThereOnlyInSecureHardware'
  run_keystore_case imported-rsa-signing keyvault \
    'KeystoreImportInstrumentationTest#rsaImportNeedsHardwareAndSignsWithBothSha2Algorithms'
  run_keystore_case imported-ecdsa-signing keyvault \
    'KeystoreImportInstrumentationTest#ecdsaImportsSignInHardwareOrUnsealTheSameKey'
  run_keystore_case device-key-signing keyvault DeviceKeySigningInstrumentationTest
  install_apk com.tntmux.core.secrets.test "$secrets_apk"
  "$ADB" -s "$SERIAL" shell pm clear com.tntmux.core.secrets.test >/dev/null
  run_keystore_case token-cipher secrets TokenCipherInstrumentationTest
  if [ -n "$DEVICE_SERIAL" ]; then
    echo "$PROG: the Keystore suites passed on phone $DEVICE_SERIAL" >&2
  else
    echo "$PROG: the Keystore suites passed on the API $API emulator" >&2
  fi
  exit 0
fi
[ -f "$APP_APK" ] && [ -f "$TEST_APK" ] || {
  echo "$PROG: expected app/test APK outputs are missing" >&2
  exit 1
}

install_apk "$APP_PKG" "$APP_APK"
install_apk "$TEST_PKG" "$TEST_APK"
"$ADB" -s "$SERIAL" shell pm clear "$APP_PKG" >/dev/null
if [ -n "$LOCAL_CASE" ]; then
  for ((local_iteration = 1; local_iteration <= LOCAL_REPEAT; local_iteration++)); do
    ci_phase "android.local.$LOCAL_CASE.$local_iteration" bash "$ROOT/scripts/android/check-one-instrumentation.sh" \
      "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      -e class "com.tntmux.TerminalInstrumentationTest#$LOCAL_CASE" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&- || {
      # A crashed process tells am instrument nothing more: its crash is in logcat.
      local_failure=$(mktemp "$ROOT/.ci/android-local-failure.XXXXXX.log")
      timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -b crash -b main -t 300 </dev/null >"$local_failure" 2>&1 9>&- || true
      echo "$PROG: retained local case diagnostics: $local_failure" >&2
      exit 1
    }
  done
  exit 0
fi
"$ADB" -s "$SERIAL" logcat -c

echo "$PROG: starting pinned SSH harness for Android HostConfig proof" >&2
# One image ID per run: CI pins TNTMUX_HARNESS_IMAGE once; otherwise resolve
# this checkout's content tag. The containers carry this run's label, so
# scripts/harness/sweep.sh reaps them after a kill without touching other runs.
if [ -n "${TNTMUX_HARNESS_IMAGE:-}" ]; then
  HARNESS_IMAGE=$TNTMUX_HARNESS_IMAGE
else
  "$ROOT/scripts/harness/build-image.sh"
  HARNESS_IMAGE=$("$ROOT/scripts/harness/build-image.sh" --print-id)
fi
# shellcheck source=scripts/harness/run-label.sh
. "$ROOT/scripts/harness/run-label.sh"
HARNESS_LABEL=$(tntmux_harness_run_label android)
ssh-keygen -q -t ed25519 -N "" -f "$HARNESS_WORK/id_ed25519"
if [ "$GBOARD_LIVE" = programs ]; then
  # Another run's container, which that run removes: this run's key added for its user, and its sshd, on its
  # internal network's address, relayed from this machine's loopback.
  HARNESS_OWNED=0
  HARNESS_CID=$TNTMUX_GBOARD_HOST
  docker exec -i "$HARNESS_CID" sh -c 'umask 077; mkdir -p /home/tntmux/.ssh &&
        cat >> /home/tntmux/.ssh/authorized_keys && chown -R tntmux:tntmux /home/tntmux/.ssh' <"$HARNESS_WORK/id_ed25519.pub"
  host_address=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' "$HARNESS_CID" | tr -d ' ')
  [[ "$host_address" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || {
    echo "$PROG: $HARNESS_CID has no single IPv4 address: '$host_address'" >&2
    exit 1
  }
  python3 "$ROOT/scripts/android/loopback-relay.py" "$host_address" 22 >"$HARNESS_WORK/relay-port" 9>&- &
  HOST_RELAY_PID=$!
  for _ in $(seq 1 50); do
    [ -s "$HARNESS_WORK/relay-port" ] && break
    sleep 0.1
  done
  HARNESS_PORT=$(<"$HARNESS_WORK/relay-port")
  [[ "$HARNESS_PORT" =~ ^[0-9]+$ ]] || {
    echo "$PROG: the relay to $host_address never listened" >&2
    exit 1
  }
else
  # Docker reassigns an ephemeral (`:0`) published port when a stopped container
  # restarts. A proof that restarts this exact container while the app retains its
  # saved endpoint needs the port kept, so reserve an ephemeral port and recreate
  # immediately with that explicit host port. Any allocation race makes the second
  # run fail closed rather than silently changing the endpoint.
  HARNESS_RESERVER_CID=$(docker run -d --label "$HARNESS_LABEL" \
    -e TMUX_VERSION=3.6 \
    -e "AUTHORIZED_KEYS=$(<"$HARNESS_WORK/id_ed25519.pub")" \
    -p 127.0.0.1:0:22 "$HARNESS_IMAGE")
  HARNESS_PORT=$(docker port "$HARNESS_RESERVER_CID" 22/tcp | head -n1 | sed 's/.*://')
  docker rm -f "$HARNESS_RESERVER_CID" >/dev/null
  HARNESS_RESERVER_CID=""
  HARNESS_CID=$(docker run -d --label "$HARNESS_LABEL" \
    -e TMUX_VERSION=3.6 \
    -e "AUTHORIZED_KEYS=$(<"$HARNESS_WORK/id_ed25519.pub")" \
    -e "PW_USER_PASSWORD=$SMOKE_PASSWORD" \
    -p "127.0.0.1:$HARNESS_PORT:22" "$HARNESS_IMAGE")
fi
ready=""
for _ in $(seq 1 120); do
  if ssh -o User=tntmux -o "Port=$HARNESS_PORT" \
    -o "IdentityFile=$HARNESS_WORK/id_ed25519" -o IdentitiesOnly=yes \
    -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
    -o BatchMode=yes -- 127.0.0.1 true 2>/dev/null; then
    ready=1
    break
  fi
  if [ "$(docker inspect -f '{{.State.Running}}' "$HARNESS_CID" 2>/dev/null)" != "true" ]; then
    echo "$PROG: Android SSH harness died during startup" >&2
    docker logs --tail 10 "$HARNESS_CID" >&2 || true
    exit 1
  fi
  sleep 0.5
done
[ -n "$ready" ] || {
  echo "$PROG: Android SSH harness was not ready within 60 seconds" >&2
  exit 1
}
# sshd speaks first: its banner, read on the device at 127.0.0.1, proves the path. (The
# held stdin keeps nc from half-closing, which adb's own streams can't carry.)
device_reaches_harness() {
  local banner
  banner=$(timeout 15 "$ADB_BINARY" -s "$SERIAL" shell \
    "sleep 2 | toybox nc -w 3 -W 1 127.0.0.1 $HARNESS_PORT | head -c 8" </dev/null 9>&- 2>/dev/null) || return 1
  [ "$banner" = SSH-2.0- ]
}
if [ -n "$DEVICE_SERIAL" ]; then
  # The device's own 127.0.0.1:port is the harness. The refused port below needs
  # no path: nothing listens on the device's loopback there either.
  DEVICE_REVERSE="tcp:$HARNESS_PORT"
  "$ADB" -s "$SERIAL" reverse "$DEVICE_REVERSE" "tcp:$HARNESS_PORT" >/dev/null
  if ! device_reaches_harness; then
    # adb reverse connects on the adb server's machine, which isn't this one when
    # the server is reached over the network: carry connections over adb's streams.
    "$ADB" -s "$SERIAL" reverse --remove "$DEVICE_REVERSE" >/dev/null
    DEVICE_REVERSE=""
    echo "$PROG: adb reverse does not reach this machine; relaying over adb streams" >&2
    python3 "$ROOT/scripts/android/adb-relay.py" "$ADB_BINARY" "$SERIAL" "$HARNESS_PORT" "$HARNESS_PORT" 9>&- &
    DEVICE_RELAY_PID=$!
    relayed=""
    for _ in $(seq 1 10); do
      device_reaches_harness && {
        relayed=1
        break
      }
      kill -0 "$DEVICE_RELAY_PID" 2>/dev/null || break
    done
    [ -n "$relayed" ] || {
      echo "$PROG: neither adb reverse nor the relay reaches the harness from $SERIAL" >&2
      exit 1
    }
  fi
fi

# Reserve a distinct ephemeral host port through Docker, then remove its
# listener so the emulator receives an immediate connection refusal. Holding
# both mappings at allocation time prevents accidental reuse of the live
# harness port.
REFUSED_CID=$(docker run -d --label "$HARNESS_LABEL" \
  -e "AUTHORIZED_KEYS=$(<"$HARNESS_WORK/id_ed25519.pub")" \
  -p 127.0.0.1:0:22 "$HARNESS_IMAGE")
REFUSED_PORT=$(docker port "$REFUSED_CID" 22/tcp | head -n1 | sed 's/.*://')
docker rm -f "$REFUSED_CID" >/dev/null
REFUSED_CID=""
if timeout 1 bash -c "exec 3<>/dev/tcp/127.0.0.1/$REFUSED_PORT" 2>/dev/null; then
  echo "$PROG: reserved refused port unexpectedly has a listener: $REFUSED_PORT" >&2
  exit 1
fi
ssh-keyscan -T 5 -p "$HARNESS_PORT" 127.0.0.1 2>/dev/null \
  | awk -v destination="[$HARNESS_ADDRESS]:$HARNESS_PORT" '{ print destination, $2, $3 }' \
    >"$HARNESS_WORK/known_hosts"
[ -s "$HARNESS_WORK/known_hosts" ] || {
  echo "$PROG: Android SSH harness produced no host keys" >&2
  exit 1
}
"$ADB" -s "$SERIAL" push "$HARNESS_WORK/id_ed25519" /data/local/tmp/tntmux-test-hosts-id >/dev/null
"$ADB" -s "$SERIAL" push "$HARNESS_WORK/known_hosts" /data/local/tmp/tntmux-test-hosts-known-hosts >/dev/null
"$ADB" -s "$SERIAL" shell run-as "$APP_PKG" mkdir -p files/hosts-harness
"$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp /data/local/tmp/tntmux-test-hosts-id files/hosts-harness/id_ed25519
"$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp /data/local/tmp/tntmux-test-hosts-known-hosts files/hosts-harness/known_hosts
"$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 files/hosts-harness/id_ed25519

if [ "$GBOARD_LIVE" != 0 ]; then
  # Gboard as the keyboard, shown beside the emulator's hardware keyboard, and no "isn't responding" dialog over it (a
  # freshly booted emulator's System UI can be slow; a phone keeps its own settings, and gboard-trace.py voice checks
  # its keyboard); the app's one tile is a plain bash's, focused, seeded by its instrumentation.
  if [ -z "$DEVICE_SERIAL" ]; then
    "$ADB" -s "$SERIAL" shell settings put global hide_error_dialogs 1
    "$ADB" -s "$SERIAL" shell ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME >/dev/null
    "$ADB" -s "$SERIAL" shell settings put secure show_ime_with_hard_keyboard 1
    # This tier's first case starts straight after boot, with no earlier tier to let the guest settle: wait for
    # its network and load.
    # shellcheck disable=SC2016 # Arguments are expanded by the owned child shell.
    ci_phase android.guest-ready bash -c 'source "$1"; shift; tntmux_android_wait_for_guest_ready "$@"' bash \
      "$ROOT/scripts/android/emulator-lifecycle.sh" "$ADB_BINARY" "$SERIAL" "$HARNESS_ADDRESS" "$HARNESS_PORT" 4 420 9>&-
  fi
  # (Another run's container may hold an earlier run's.)
  [ "$HARNESS_OWNED" = 1 ] || docker exec -u tntmux "$HARNESS_CID" env -u TMUX tmux kill-session -t live 2>/dev/null || true
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX tmux new-session -d -s live "PS1='\$ ' exec bash --norc --noprofile"
  read -r gboard_session gboard_window gboard_pane < <(docker exec -u tntmux "$HARNESS_CID" \
    tmux display -p -t live '#{session_id} #{window_id} #{pane_id}')
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp /data/local/tmp/tntmux-test-hosts-known-hosts files/host_pins
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 files/host_pins
  ci_phase android.gboard-seed bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" \
    shell am instrument -w -r -e gboardHarnessAddress "$HARNESS_ADDRESS" -e gboardHarnessPort "$HARNESS_PORT" \
    -e gboardHarnessIdentity "/data/user/0/$APP_PKG/files/hosts-harness/id_ed25519" \
    -e gboardSessionId "${gboard_session#\$}" -e gboardWindow "${gboard_window#@}" -e gboardPane "${gboard_pane#%}" \
    -e class com.tntmux.GboardLiveSetupInstrumentationTest#testSeedFocusedTileWithKeyboardSuggestions \
    "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&- || {
    # A crashed process tells am instrument nothing more: its crash is in logcat.
    seed_failure=$(mktemp "$ROOT/.ci/android-gboard-seed-failure.XXXXXX.log")
    timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -b crash -b main -b system -t 400 </dev/null >"$seed_failure" 2>&1 9>&- || true
    # The next job's checkout cleans .ci, so the job's log keeps the crash.
    echo "$PROG: the Gboard seed failed; its crash buffer follows, and more is in $seed_failure" >&2
    timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -b crash -t 200 </dev/null >&2 9>&- || true
    exit 1
  }
  # As for the collection seed: am instrument can report completion before Android kills its process, and an activity
  # launched into it is lost to the teardown.
  "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG"
  for _ in $(seq 1 50); do
    seeded_pid=$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r' || true)
    [ -z "$seeded_pid" ] && break
    sleep 0.1
  done
  [ -z "$seeded_pid" ] || {
    echo "$PROG: the Gboard seed's process did not finish its teardown" >&2
    exit 1
  }
  "$ADB" -s "$SERIAL" shell pm grant "$APP_PKG" android.permission.POST_NOTIFICATIONS
  "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY_COMPONENT" >/dev/null
  # A freshly booted emulator can take a minute to start the service.
  gboard_tiles=""
  gboard_deadline=$((SECONDS + 90))
  while [ "$SECONDS" -lt "$gboard_deadline" ]; do
    gboard_tiles=$(timeout 10 "$ADB_BINARY" -s "$SERIAL" shell dumpsys activity service \
      "$SERVICE_COMPONENT" --bench tiles </dev/null 9>&- 2>/dev/null | tr -d '\r' || true)
    printf '%s\n' "$gboard_tiles" | grep -Eq '^[[:space:]]*gboard window=[0-9]+ state=Live([[:space:]]|$)' && break
    sleep 0.25
  done
  printf '%s\n' "$gboard_tiles" | grep -Eq '^[[:space:]]*gboard window=[0-9]+ state=Live([[:space:]]|$)' || {
    echo "$PROG: the Gboard tile did not go Live; the bench reported:" >&2
    printf '%s\n' "$gboard_tiles" >&2
    exit 1
  }
  if [ "$GBOARD_LIVE" = voice ]; then
    ci_phase android.gboard-voice env ADB="$ADB_BINARY" python3 "$ROOT/scripts/android/gboard-trace.py" voice "$SERIAL" \
      --container "$HARNESS_CID" --session live 9>&-
    exit 0
  fi
  # Kept for a failure's diagnosis: each case's trace, as gboard-trace.py records them. CI keeps them outside the
  # checkout, which the next job's checkout cleans, and only the newest 14 runs'.
  gboard_trace_root=${TNTMUX_GBOARD_TRACE_ROOT:-$ROOT/.ci}
  GBOARD_TRACES="$gboard_trace_root/gboard-live-$(date -u +%Y%m%dT%H%M%SZ)"
  if [ -n "${TNTMUX_GBOARD_TRACE_ROOT:-}" ]; then
    mkdir -p "$gboard_trace_root"
    find "$gboard_trace_root" -mindepth 1 -maxdepth 1 -name 'gboard-live-*' -type d | sort -r | tail -n +14 \
      | while IFS= read -r old; do rm -rf -- "$old"; done
  fi
  gboard_cases=("$ROOT/scripts/android/gboard-trace.py" live)
  [ "$GBOARD_LIVE" != programs ] || gboard_cases=("$TNTMUX_GBOARD_CASES")
  ci_phase android.gboard-cases env ADB="$ADB_BINARY" "${gboard_cases[@]}" "$SERIAL" \
    --container "$HARNESS_CID" --session live --out "$GBOARD_TRACES" 9>&-
  echo "$PROG: the live Gboard cases passed; traces in $GBOARD_TRACES" >&2
  exit 0
fi

run_case() {
  case_name=$1
  shift
  output=$(
    ci_phase "android.hosts.$case_name" bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      "$@" \
      -e class "com.tntmux.HostsPersistenceInstrumentationTest#$case_name" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&-
  )
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -q '^OK (1 test)' || {
    echo "$PROG: instrumentation case failed: $case_name" >&2
    exit 1
  }
}

if [ "$TERMINAL_ONLY" = 0 ] && [ "$BACKGROUND_ONLY" = 0 ] && [ "$CLIPBOARD_ONLY" = 0 ] && [ "$HARNESS_CASE" != session-routes ]; then
  run_case testSavedHostMapsToCoreAndConnectsWithExplicitUser \
    -e harnessAddress "$HARNESS_ADDRESS" \
    -e harnessPort "$HARNESS_PORT" \
    -e harnessIdentity "/data/user/0/$APP_PKG/files/hosts-harness/id_ed25519" \
    -e harnessKnownHosts "/data/user/0/$APP_PKG/files/hosts-harness/known_hosts"
  run_case testDiscoveryStatesTerminateAndDuplicateKeysRender
  run_case testSuggestionPersistenceBeforeProcessDeath

  "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY_COMPONENT" >/dev/null
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
  "$ADB" -s "$SERIAL" shell am kill "$APP_PKG"
  run_case testSuggestionPersistenceAfterProcessDeath

  # Isolate the production-store process-death path from the dedicated
  # suggestion DataStore above.
  "$ADB" -s "$SERIAL" shell pm clear "$APP_PKG" >/dev/null
  run_case testAddHostRendersAndEncryptsToken

  # Put the target in the cached/background state so the requested am-kill path
  # actually kills it, then prove a new app process reloads the DataStore file.
  "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY_COMPONENT" >/dev/null
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
  "$ADB" -s "$SERIAL" shell am kill "$APP_PKG"
  run_case testRestoredHostRenders

  if "$ADB" -s "$SERIAL" logcat -d | grep -Fq 'tskey-api-instrumentation-plaintext'; then
    echo "$PROG: plaintext API token appeared in logcat" >&2
    exit 1
  fi

  if [ "$HARNESS_CASE" = hosts ]; then
    echo "$PROG: the hosts cases passed" >&2
    exit 0
  fi
  echo "$PROG: hosts group: JUnit + SSH harness + discovery + process-death + Keystore instrumentation tests passed" >&2
fi

echo "$PROG: seeding the dedicated tmux socket for the production session-list proof" >&2
TEST_SOCKET=tntmux-test
docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
  tmux -L "$TEST_SOCKET" new-session -d -s tntmux-alpha
docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
  tmux -L "$TEST_SOCKET" new-window -d -t tntmux-alpha -n second
HARNESS_UID=$(docker exec -u tntmux "$HARNESS_CID" id -u)
# Production intentionally lists the normal socket. The server itself remains
# on the dedicated test socket; this alias exists only inside the disposable
# harness container and cannot touch this machine's tmux server.
docker exec "$HARNESS_CID" ln -s "/tmp/tmux-$HARNESS_UID/$TEST_SOCKET" "/tmp/tmux-$HARNESS_UID/default"

ssh-keygen -q -t ed25519 -N "" -f "$HARNESS_WORK/wrong-ed25519"
awk -v destination="[$HARNESS_ADDRESS]:$HARNESS_PORT" \
  '{ print destination, $1, $2 }' "$HARNESS_WORK/wrong-ed25519.pub" \
  >"$HARNESS_WORK/wrong-known-hosts"

prepare_session_list_files() {
  pins=$1
  "$ADB" -s "$SERIAL" shell pm clear "$APP_PKG" >/dev/null
  "$ADB" -s "$SERIAL" push "$HARNESS_WORK/id_ed25519" /data/local/tmp/tntmux-test-sessions-id >/dev/null
  "$ADB" -s "$SERIAL" push "$pins" /data/local/tmp/tntmux-test-sessions-host-pins >/dev/null
  "$ADB" -s "$SERIAL" push "$HARNESS_WORK/known_hosts" \
    /data/local/tmp/tntmux-test-sessions-trusted-pins >/dev/null
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" mkdir -p files/sessions-harness
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    /data/local/tmp/tntmux-test-sessions-id files/sessions-harness/id_ed25519
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    /data/local/tmp/tntmux-test-sessions-host-pins files/host_pins
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    /data/local/tmp/tntmux-test-sessions-trusted-pins files/sessions-harness/trusted_host_pins
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 \
    files/sessions-harness/id_ed25519 files/sessions-harness/trusted_host_pins files/host_pins
}

run_session_list_case() {
  case_name=$1
  output=$(
    ci_phase "android.session-list.$case_name" bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      -e harnessAddress "$HARNESS_ADDRESS" \
      -e harnessPort "$HARNESS_PORT" \
      -e harnessIdentity "/data/user/0/$APP_PKG/files/sessions-harness/id_ed25519" \
      -e trustedHostPins \
      "/data/user/0/$APP_PKG/files/sessions-harness/trusted_host_pins" \
      -e refusedPort "$REFUSED_PORT" \
      -e class "com.tntmux.SessionListInstrumentationTest#$case_name" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&-
  )
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -q '^OK (1 test)' || {
    echo "$PROG: session-list instrumentation case failed: $case_name" >&2
    exit 1
  }
}

run_process_death_setup_case() {
  case_name=$1
  output=$(
    ci_phase "android.process-death.$case_name" bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      -e harnessAddress "$HARNESS_ADDRESS" \
      -e harnessPort "$HARNESS_PORT" \
      -e harnessIdentity "/data/user/0/$APP_PKG/files/sessions-harness/id_ed25519" \
      -e class \
      "com.tntmux.SessionRouteProcessDeathSetupInstrumentationTest#$case_name" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&-
  )
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -q '^OK (1 test)' || {
    echo "$PROG: process-death setup failed: $case_name" >&2
    exit 1
  }
}

kill_background_app() {
  backgrounded=""
  for _ in $(seq 1 50); do
    resumed=$(tntmux_android_resumed_activity "$ADB_BINARY" "$SERIAL")
    case "$resumed" in
      *"$APP_PKG"*) sleep 0.1 ;;
      *)
        backgrounded=1
        break
        ;;
    esac
  done
  [ -n "$backgrounded" ] || {
    echo "$PROG: the app did not leave the foreground before am kill" >&2
    exit 1
  }
  "$ADB" -s "$SERIAL" shell am kill --user 0 "$APP_PKG"
  for _ in $(seq 1 20); do
    [ -z "$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')" ] && return
    sleep 0.1
  done
  # Debuggable emulator processes can remain above ActivityManager's
  # kill-safe OOM threshold even after their task is stopped. Preserve the
  # real `am kill` attempt, then enforce process death with the app's own UID
  # so restoration never degenerates into an in-process recreation test.
  pids=$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')
  for pid in $pids; do
    "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" kill -9 "$pid" || true
  done
  for _ in $(seq 1 30); do
    [ -z "$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')" ] && return
    sleep 0.1
  done
  echo "$PROG: the app process survived am kill and same-UID SIGKILL" >&2
  exit 1
}

dump_ui() {
  tntmux_android_dump_ui "$ADB_BINARY" "$SERIAL"
}

# Why the app left the screen or ignored a key, when a wait fails: recent logcat, the app's
# exit records, and its crash, kill, death, input-dispatch, back-navigation and focus lines.
dump_app_exits() {
  "$ADB" -s "$SERIAL" logcat -d -t 80 >&2 || true
  "$ADB" -s "$SERIAL" shell dumpsys activity exit-info "$APP_PKG" >&2 || true
  "$ADB" -s "$SERIAL" logcat -d \
    | grep -E 'AndroidRuntime|FATAL EXCEPTION|Fatal signal|am_crash|am_kill|am_proc_died|com\.tntmux' \
    | tail -n 300 >&2 || true
  "$ADB" -s "$SERIAL" logcat -d \
    | grep -E 'InputDispatcher|CoreBackPreview|[Ff]ocus' \
    | tail -n 100 >&2 || true
}

# Waits until the app's activity window has input focus: on the emulator the app's cold
# start can take 6 s to its first frame and keeps settling after it, and input sent
# before the window has focus can be lost.
wait_for_app_focus() {
  for _ in $(seq 1 60); do
    "$ADB" -s "$SERIAL" shell dumpsys window \
      | grep -Eq "mCurrentFocus=Window\{[^ ]+ u0 ${APP_PKG_RE}/com\.tntmux\.MainActivity\}" && return
    sleep 0.2
  done
  echo "$PROG: the app's window never took focus" >&2
  "$ADB" -s "$SERIAL" shell dumpsys window | sed -n '/mCurrentFocus/p; /mFocusedApp/p' >&2 || true
  dump_ui >&2 || true
  dump_app_exits
  exit 1
}

wait_for_text() {
  expected=$1
  attempts=${2:-40}
  for _ in $(seq 1 "$attempts"); do
    xml=$(dump_ui || true)
    printf '%s\n' "$xml" | grep -Fq "text=\"$expected\"" && return
    sleep 0.1
  done
  echo "$PROG: UI text did not appear: $expected" >&2
  dump_ui >&2 || true
  dump_app_exits
  exit 1
}

wait_for_description() {
  expected=$1
  attempts=${2:-80}
  for _ in $(seq 1 "$attempts"); do
    xml=$(dump_ui || true)
    printf '%s\n' "$xml" | grep -Fq "content-desc=\"$expected\"" && return
    sleep 0.1
  done
  echo "$PROG: UI description did not appear: $expected" >&2
  dump_ui 1>&2 || true
  if [ -n "$HARNESS_CID" ] && [ "$(docker inspect -f '{{.State.Running}}' "$HARNESS_CID" 2>/dev/null)" = true ]; then
    docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
      tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell \
      'debug attached=#{session_attached} id=#{session_id}' >&2 || true
  fi
  dump_app_exits
  exit 1
}

assert_description_absent() {
  unexpected=$1
  xml=$(dump_ui)
  if printf '%s\n' "$xml" | grep -Fq "content-desc=\"$unexpected\""; then
    echo "$PROG: unexpected UI description appeared: $unexpected" >&2
    exit 1
  fi
}

assert_text_absent() {
  unexpected=$1
  xml=$(dump_ui)
  if printf '%s\n' "$xml" | grep -Fq "text=\"$unexpected\""; then
    echo "$PROG: unexpected UI text appeared: $unexpected" >&2
    exit 1
  fi
}

click_description() {
  description=$1
  node=""
  for _ in $(seq 1 40); do
    xml=$(dump_ui || true)
    node=$(
      printf '%s\n' "$xml" \
        | grep -o "<node [^>]*content-desc=\"$description\"[^>]*/>" \
        | head -n1 || true
    )
    [ -n "$node" ] && break
    sleep 0.1
  done
  [ -n "$node" ] || {
    echo "$PROG: clickable UI description did not appear: $description" >&2
    exit 1
  }
  bounds=$(
    printf '%s\n' "$node" \
      | sed -n \
        's/.*bounds="\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]".*/\1 \2 \3 \4/p'
  )
  [ -n "$bounds" ] || {
    echo "$PROG: UI node had no bounds: $description" >&2
    exit 1
  }
  read -r left top right bottom <<EOF
$bounds
EOF
  "$ADB" -s "$SERIAL" shell input tap \
    "$(((left + right) / 2))" "$(((top + bottom) / 2))"
}

click_text() {
  label=$1
  node=""
  for _ in $(seq 1 40); do
    xml=$(dump_ui || true)
    node=$(
      printf '%s\n' "$xml" \
        | grep -o "<node [^>]*text=\"$label\"[^>]*/>" \
        | head -n1 || true
    )
    [ -n "$node" ] && break
    sleep 0.1
  done
  [ -n "$node" ] || {
    echo "$PROG: clickable UI text did not appear: $label" >&2
    exit 1
  }
  bounds=$(
    printf '%s\n' "$node" \
      | sed -n \
        's/.*bounds="\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]".*/\1 \2 \3 \4/p'
  )
  [ -n "$bounds" ] || {
    echo "$PROG: UI text node had no bounds: $label" >&2
    exit 1
  }
  read -r left top right bottom <<EOF
$bounds
EOF
  "$ADB" -s "$SERIAL" shell input tap \
    "$(((left + right) / 2))" "$(((top + bottom) / 2))"
}

start_app() {
  "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY_COMPONENT" >/dev/null
}

# A tile's state as the app's own bench hook reports it (`--bench
# tiles`, BenchCommands.kt), rather than any label on screen.
wait_for_tile_state() {
  local tile=$1 state=$2 tiles=""
  for _ in $(seq 1 120); do
    tiles=$(timeout 10 "$ADB_BINARY" -s "$SERIAL" shell dumpsys activity service \
      "$SERVICE_COMPONENT" --bench tiles </dev/null 9>&- 2>/dev/null | tr -d '\r' || true)
    printf '%s\n' "$tiles" | grep -Eq "^[[:space:]]*$tile window=[0-9]+ state=$state([[:space:]]|\$)" && return
    sleep 0.25
  done
  echo "$PROG: tile $tile did not reach $state; the bench reported:" >&2
  printf '%s\n' "$tiles" >&2
  exit 1
}

# The UI node whose content description starts with $1, a basic regular
# expression (a Compose node or one of the desktop's), as "left top right
# bottom"; nothing until a dump shows it.
node_bounds_by_prefix() {
  local prefix=$1 xml node
  xml=$(dump_ui || true)
  node=$(printf '%s\n' "$xml" | grep -o "<node [^>]*content-desc=\"${prefix}[^\"]*\"[^>]*>" | head -n1 || true)
  printf '%s\n' "$node" | sed -n \
    's/.*bounds="\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]\[\([0-9][0-9]*\),\([0-9][0-9]*\)\]".*/\1 \2 \3 \4/p'
}

# Taps the middle of the node whose content description starts with $1 (as above).
click_description_prefix() {
  local prefix=$1 bounds=""
  for _ in $(seq 1 40); do
    bounds=$(node_bounds_by_prefix "$prefix")
    [ -n "$bounds" ] && break
    sleep 0.1
  done
  [ -n "$bounds" ] || {
    echo "$PROG: no UI node described as $prefix..." >&2
    dump_ui >&2 || true
    exit 1
  }
  read -r left top right bottom <<EOF
$bounds
EOF
  "$ADB" -s "$SERIAL" shell input tap "$(((left + right) / 2))" "$(((top + bottom) / 2))"
}

# Waits until the desktop's tile node described as $1... is the focused one.
wait_for_tile_focused() {
  local prefix=$1
  for _ in $(seq 1 60); do
    dump_ui 2>/dev/null | grep -o "<node [^>]*content-desc=\"${prefix}[^\"]*\"[^>]*>" \
      | grep -q 'selected="true"' && return
    sleep 0.1
  done
  echo "$PROG: the tile $prefix... did not take focus" >&2
  dump_ui >&2 || true
  exit 1
}

# The left edge's drawer: a press held still, then dragged right (DesktopView's
# edge touch peeks after a hold; a quick swipe never claims it). Low on the
# desktop, where the seeded tiles don't reach.
# One draganddrop, never separate `input motionevent` commands: each of those
# stamps its event's down time as its own, so with gesture navigation the system
# sees a MOVE with no hold behind it and takes the edge as Back (seen on the emulator,
# not on a Pixel 5). draganddrop holds for the long-press timeout (400 ms by default),
# past the app's peek (DRAWER_PEEK_MILLIS) and SystemUI's long-press cancel, with
# one down time. That leaves the peek 100 ms, which an app still settling after a
# cold start can miss: a drawer seen still closed (the desktop's nodes are hidden
# while it is open) is dragged again, three tries in all.
open_drawer() {
  local bounds="" xml="" attempt closed
  for _ in $(seq 1 40); do
    bounds=$(node_bounds_by_prefix 'Virtual desktop')
    [ -n "$bounds" ] && break
    sleep 0.1
  done
  [ -n "$bounds" ] || {
    echo "$PROG: the desktop is not shown" >&2
    dump_ui >&2 || true
    exit 1
  }
  read -r left top right bottom <<EOF
$bounds
EOF
  local x=$((left + 4)) y=$((top + (bottom - top) * 3 / 4)) to=$(((left + right) / 2))
  wait_for_app_focus
  for attempt in 1 2 3; do
    "$ADB" -s "$SERIAL" shell input draganddrop "$x" "$y" "$to" "$y" 1000
    closed=0
    for _ in $(seq 1 8); do
      xml=$(dump_ui || true)
      [[ $xml == *'text="Connections"'* ]] && return
      [[ $xml == *'content-desc="Virtual desktop"'* ]] && closed=1
      sleep 0.1
    done
    # Not seen closed: the drawer may still be opening, or something else is in front.
    [ "$closed" = 1 ] || {
      wait_for_text 'Connections'
      return
    }
    echo "$PROG: the drawer stayed closed (try $attempt of 3)" >&2
  done
  echo "$PROG: the drawer stayed closed after three drags" >&2
  dump_ui >&2 || true
  dump_app_exits
  exit 1
}

# Waits until session $1 has exactly one attached client.
wait_for_attached() {
  local target=$1 attached=""
  for _ in $(seq 1 100); do
    attached=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$target" '#{session_attached}')
    [ "$attached" = 1 ] && return
    sleep 0.1
  done
  echo "collection: missing or duplicate owner: $target attached=$attached" >&2
  exit 1
}

# The PID of session $1's tmux client.
tmux_client_pid() {
  docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" list-clients -F '#{session_name}|#{client_pid}' \
    | awk -F '|' -v session="$1" '$1 == session { print $2 }'
}

# Exit from the drawer, as a user ends the workspace. With several open tiles listed in the
# drawer, Exit can sit near or below the fold of its scrollable column, so scroll the drawer
# down before clicking it.
exit_workspace() {
  open_drawer
  local bounds left top right bottom x from_y to_y
  bounds=$(node_bounds_by_prefix 'Workspace menu')
  if [ -n "$bounds" ]; then
    read -r left top right bottom <<EOF
$bounds
EOF
    x=$(((left + right) / 2))
    from_y=$((top + (bottom - top) * 3 / 4))
    to_y=$((top + (bottom - top) / 4))
    "$ADB" -s "$SERIAL" shell input swipe "$x" "$from_y" "$x" "$to_y" 250
  fi
  click_text 'Exit'
}

# The Sessions route as the app reaches it now: the drawer's Connections, then the host's
# "Open sessions for".
open_sessions_route() {
  start_app
  open_drawer
  click_text 'Connections'
  click_description_prefix 'Open sessions for Sessions harness'
}

# BACK from the restored Sessions route to Connections, whose host editor stays closed: one
# that opens on the way back fails the run. The editor (its "Add host" title with Cancel)
# would come with the list's first frame, so the list counts once seen twice running without it.
# BACK waits for the restored window's focus. On the API 36 emulator the first BACK on the
# restored route is sometimes ignored, focused or not (about 3 tries in 10; never on a
# Pixel 5 running Android 14), and a second always works.
# `input keyevent` returns once the app has handled the key or the system dropped it,
# so a route still shown 6 s later ignored it: BACK goes once more, with a warning on the
# run.
back_to_host_list() {
  local listed=0 sent resent=0
  wait_for_app_focus
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_BACK
  sent=$SECONDS
  for _ in $(seq 1 40); do
    xml=$(dump_ui || true)
    if printf '%s\n' "$xml" | grep -Fq 'text="Add host"' \
      && printf '%s\n' "$xml" | grep -Fq 'text="Cancel"'; then
      echo "$PROG: the host editor opened again on the way back" >&2
      printf '%s\n' "$xml" >&2
      exit 1
    elif printf '%s\n' "$xml" | grep -Fq 'content-desc="Open sessions for' \
      && printf '%s\n' "$xml" | grep -Fq 'text="Connections"'; then
      [ "$listed" = 1 ] && return
      listed=1
    elif [ "$resent" = 0 ] && [ $((SECONDS - sent)) -ge 6 ] \
      && printf '%s\n' "$xml" | grep -Eq '(content-desc|text)="Back to hosts"'; then
      echo "$PROG: the route ignored BACK; sending it once more" >&2
      echo "::warning::session route steps: the restored route ignored the first BACK"
      "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_BACK
      resent=1
    fi
    sleep 0.1
  done
  echo "$PROG: BACK never reached the host list" >&2
  dump_ui >&2 || true
  dump_app_exits
  exit 1
}

# The Sessions route survives a real process death, and a missing host fails its route.
session_route_flows() {
  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_process_death_setup_case testSeedSelectedRouteCatalog
  open_sessions_route
  wait_for_text tntmux-alpha
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
  kill_background_app
  start_app
  wait_for_text tntmux-alpha
  back_to_host_list
  wait_for_description "Open sessions for Sessions harness"

  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_process_death_setup_case testSeedMissingRouteCatalogAndFallbackSnapshot
  open_sessions_route
  wait_for_text tntmux-alpha
  "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
  kill_background_app
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    files/fallback-hosts.json files/datastore/hosts.json
  start_app
  wait_for_text "Host unavailable"
  assert_text_absent "Fallback sentinel"
  assert_text_absent tntmux-alpha
  back_to_host_list
  wait_for_description "Open sessions for Fallback sentinel"
  assert_text_absent "Sessions harness"
}

if [ "$HARNESS_CASE" = session-routes ]; then
  session_route_flows
  echo "$PROG: Sessions route restoration after process death passed" >&2
  exit 0
fi

# The minified app, from a fresh install, driven through its screen by the smoke's own test APK.
run_smoke() {
  [ -s "$MINIFIED_APK" ] && [ -s "$SMOKE_APK" ] || {
    echo "$PROG: the smoke needs $MINIFIED_APK and $SMOKE_APK" >&2
    exit 1
  }
  "$ADB" -s "$SERIAL" uninstall "$APP_PKG" >/dev/null || true
  install_apk "$APP_PKG" "$MINIFIED_APK"
  install_apk com.tntmux.app.smoke "$SMOKE_APK"
  # The app pins the harness's ED25519 key, so the smoke checks that key's fingerprint before it pins.
  local fingerprint
  fingerprint=$(ssh-keygen -E sha256 -lf "$HARNESS_WORK/known_hosts" | awk '$NF == "(ED25519)" { print $2 }')
  [ -n "$fingerprint" ] || {
    echo "$PROG: the harness presented no ED25519 host key" >&2
    exit 1
  }
  "$ADB" -s "$SERIAL" logcat -b crash -c
  ci_phase android.smoke bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" \
    shell am instrument -w -r -e smokeAddress "$HARNESS_ADDRESS" -e smokePort "$HARNESS_PORT" \
    -e smokeUser tntmuxpw -e smokePassword "$SMOKE_PASSWORD" -e smokeFingerprint "$fingerprint" \
    com.tntmux.app.smoke/androidx.test.runner.AndroidJUnitRunner 9>&- || {
    # What R8 broke crashes the app's process, not the test's: its crash names the missing class or method.
    echo "$PROG: the minified app's crashes during the smoke:" >&2
    timeout -s KILL 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -b crash -t 200 </dev/null >&2 9>&- || true
    exit 1
  }
  echo "$PROG: the minified app's black-box smoke passed" >&2
}
if [ "$HARNESS_CASE" = smoke ]; then
  run_smoke
  exit 0
fi

if [ "$TERMINAL_ONLY" = 0 ] && [ "$BACKGROUND_ONLY" = 0 ] && [ "$CLIPBOARD_ONLY" = 0 ]; then
  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_session_list_case testProductionNavigationListsAndPullRefreshesHarness

  session_route_flows

  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_session_list_case testRefusedPortTerminatesWithoutSpinner

  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_session_list_case testPullRefreshRetainsContentAndRejectsOverlappingGesture

  prepare_session_list_files "$HARNESS_WORK/known_hosts"
  run_session_list_case testSameIdHostEditHidesRetainedContentUntilNewEndpointCompletes

  prepare_session_list_files "$HARNESS_WORK/wrong-known-hosts"
  run_session_list_case testUntrustedHarnessFailsClosedThenTrustedRetryConnects

  echo "$PROG: hosts and session-list groups: JUnit + real-emulator instrumentation tests passed" >&2
fi

echo "$PROG: seeding the live one-pane terminal on the isolated harness socket" >&2
docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
  tmux -L "$TEST_SOCKET" new-session -d -s tntmux-shell \
  "printf 'SEED-MARKER\\n'; exec sh"
SHELL_SESSION_ID=$(docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
  tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{session_id}')
[ -n "$SHELL_SESSION_ID" ] || {
  echo "$PROG: the harness shell session id is empty" >&2
  exit 1
}
# Avoid passing tmux's leading '$' through `adb shell`, whose remote shell
# would interpret values such as '$2' as positional-parameter expansions.
SHELL_SESSION_NUMBER=${SHELL_SESSION_ID#\$}
case "$SHELL_SESSION_NUMBER" in
  "" | *[!0-9]*)
    echo "$PROG: the harness returned an invalid shell session id: $SHELL_SESSION_ID" >&2
    exit 1
    ;;
esac
awk '$2 == "ssh-ed25519" { print $2, $3; exit }' "$HARNESS_WORK/known_hosts" \
  >"$HARNESS_WORK/host-ed25519.pub"
HOST_FINGERPRINT=$(ssh-keygen -E sha256 -lf "$HARNESS_WORK/host-ed25519.pub" | awk '{ print $2 }')
[ -n "$HOST_FINGERPRINT" ] || {
  echo "$PROG: the harness host fingerprint is empty" >&2
  exit 1
}
awk '$2 == "ssh-rsa"' "$HARNESS_WORK/known_hosts" >"$HARNESS_WORK/rsa-only-pins"
[ -s "$HARNESS_WORK/rsa-only-pins" ] || {
  echo "$PROG: the harness did not publish an RSA warning-context key" >&2
  exit 1
}
awk '$2 == "ssh-ed25519" { print "@revoked", $0; exit }' "$HARNESS_WORK/known_hosts" \
  >"$HARNESS_WORK/revoked-pins"
[ -s "$HARNESS_WORK/revoked-pins" ] || {
  echo "$PROG: the harness did not publish a revoked-key fixture" >&2
  exit 1
}

prepare_terminal_files() {
  pins=${1:-}
  "$ADB" -s "$SERIAL" shell pm clear "$APP_PKG" >/dev/null
  "$ADB" -s "$SERIAL" push "$HARNESS_WORK/id_ed25519" /data/local/tmp/tntmux-test-terminal-id >/dev/null
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" mkdir -p files/terminal-harness
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    /data/local/tmp/tntmux-test-terminal-id files/terminal-harness/id_ed25519
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 files/terminal-harness/id_ed25519
  if [ -n "$pins" ]; then
    "$ADB" -s "$SERIAL" push "$pins" /data/local/tmp/tntmux-test-terminal-pins >/dev/null
    "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
      /data/local/tmp/tntmux-test-terminal-pins files/host_pins
    "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 files/host_pins
  fi
}

run_terminal_case() {
  local case_name=$1
  local output result=0 diagnostic
  output=$(
    ci_phase "android.terminal.$case_name" bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      -e harnessAddress "$HARNESS_ADDRESS" \
      -e harnessPort "$HARNESS_PORT" \
      -e harnessIdentity "/data/user/0/$APP_PKG/files/terminal-harness/id_ed25519" \
      -e sessionId "$SHELL_SESSION_NUMBER" \
      -e hostFingerprint "$HOST_FINGERPRINT" \
      -e class "com.tntmux.TerminalInstrumentationTest#$case_name" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&-
  ) || result=$?
  printf '%s\n' "$output"
  if [ "$result" -ne 0 ] || ! printf '%s\n' "$output" | grep -q '^OK (1 test)'; then
    echo "$PROG: terminal instrumentation case failed: $case_name" >&2
    "$ADB" -s "$SERIAL" shell dumpsys window \
      | sed -n '/mCurrentFocus/p; /mFocusedApp/p' >&2 || true
    diagnostic=$(mktemp "$ROOT/.ci/android-terminal-failure.XXXXXX.log")
    timeout 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -s 'WorkspaceProof:V' 'RecoveryProof:V' 'SizingProof:V' 'TestRunner:I' \
      'ActivityTaskManager:I' 'ClipboardService:V' 'AndroidRuntime:E' >"$diagnostic" 2>&1 || true
    echo "$PROG: retained failure diagnostics: $diagnostic" >&2
    tail -120 "$diagnostic" >&2 || true
    exit 1
  fi
}

if [ "$WORKSPACE_ONLY" = 1 ]; then
  prepare_terminal_files "$HARNESS_WORK/known_hosts"
  if [ "$SIZING_ONLY" = 1 ]; then
    run_terminal_case testIndependentWindowSizingPreservesViewportResourcesAndSiblingLease
    echo "$PROG: targeted sizing / virtual desktop restoration / landscape IME / sibling lease / Close and Exit proof passed" >&2
  elif [ "$COLLECTION_ONLY" = 1 ] || [ "$RESTART_ONLY" = 1 ]; then
    # Setup only writes production stores. Activity launch and both actual
    # process deaths remain outside instrumentation (no in-process recreation).
    main_window=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{window_id}')
    main_pane=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{pane_id}')
    docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" new-window -d -t tntmux-shell -n collection-hidden "printf 'COLLECTION-HIDDEN\\n'; exec sh"
    tile_window=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell:collection-hidden '#{window_id}')
    tile_pane=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell:collection-hidden '#{pane_id}')
    hidden_session=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-alpha '#{session_id}')
    hidden_window=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-alpha '#{window_id}')
    hidden_pane=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-alpha '#{pane_id}')
    original_identity=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$main_window" '#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}|#{pane_id}')
    output=$(ci_phase android.collection.seed bash "$ROOT/scripts/android/check-one-instrumentation.sh" "$ADB_BINARY" -s "$SERIAL" shell am instrument -w -r \
      -e harnessAddress "$HARNESS_ADDRESS" -e harnessPort "$HARNESS_PORT" \
      -e harnessIdentity "/data/user/0/$APP_PKG/files/terminal-harness/id_ed25519" \
      -e sessionId "$SHELL_SESSION_NUMBER" -e mainWindow "${main_window#@}" -e mainPane "${main_pane#%}" \
      -e tileWindow "${tile_window#@}" -e tilePane "${tile_pane#%}" \
      -e hiddenSession "${hidden_session#\$}" -e hiddenWindow "${hidden_window#@}" -e hiddenPane "${hidden_pane#%}" \
      -e class com.tntmux.SessionRouteProcessDeathSetupInstrumentationTest#testSeedPersistentCollection \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner" 9>&-)
    printf '%s\n' "$output"
    # am instrument can report completion before Android kills its process.
    # Do not launch into that process and lose the Activity to late teardown.
    # This is setup only; the later sticky-restart observation never launches
    # or force-stops anything before Android has independently restarted it.
    "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG"
    for _ in $(seq 1 50); do
      seeded_pid=$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r' || true)
      [ -z "$seeded_pid" ] && break
      sleep 0.1
    done
    [ -z "$seeded_pid" ] || {
      echo 'collection: seed process did not finish teardown' >&2
      exit 1
    }
    "$ADB" -s "$SERIAL" shell pm grant "$APP_PKG" android.permission.POST_NOTIFICATIONS
    start_app
    wait_for_tile_state collection-main Live
    if [ "$RESTART_ONLY" = 1 ]; then
      # The open attaches only visible tiles. Locate the off-screen sibling too (from the
      # drawer's Open tiles), so each session has a pre-death client for the restart to replace,
      # then go back to collection-main, the tile the restart and the next open restore in view.
      open_drawer
      click_description_prefix 'Collection sibling'
      wait_for_tile_focused 'Collection sibling'
      wait_for_attached tntmux-alpha
      open_drawer
      click_description_prefix 'Collection main'
      wait_for_tile_focused 'Collection main'
    fi
    before_pid=$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')
    "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
    docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" new-window -t tntmux-shell -n collection-other "printf 'COLLECTION-WRONG-WINDOW\\n'; exec sh"
    if [ "$RESTART_ONLY" = 1 ]; then
      # Kill only the verified old process, never a rapidly restarted
      # replacement. No Activity/instrumentation may manufacture restart.
      case "$before_pid" in '' | *[!0-9]*)
        echo 'collection: expected one numeric app PID' >&2
        exit 1
        ;;
      esac
      for _ in $(seq 1 50); do
        resumed=$(tntmux_android_resumed_activity "$ADB_BINARY" "$SERIAL")
        case "$resumed" in *"$APP_PKG"*) sleep 0.1 ;; *) break ;; esac
      done
      case "$resumed" in *"$APP_PKG"*)
        echo 'collection: app must be backgrounded before death' >&2
        exit 1
        ;;
      esac
      [ "$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')" = "$before_pid" ] || {
        echo 'collection: process changed before controlled death' >&2
        exit 1
      }
      for _ in $(seq 1 50); do
        clients=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" list-clients -F '#{session_name}|#{client_pid}')
        old_main_client=$(printf '%s\n' "$clients" | awk -F '|' '$1 == "tntmux-shell" {print $2}')
        old_hidden_client=$(printf '%s\n' "$clients" | awk -F '|' '$1 == "tntmux-alpha" {print $2}')
        case "$old_main_client:$old_hidden_client" in *[!0-9:]* | :* | *:) sleep 0.1 ;; *) break ;; esac
      done
      case "$old_main_client:$old_hidden_client" in *[!0-9:]* | :* | *:)
        echo 'collection: expected one pre-kill client per session' >&2
        exit 1
        ;;
      esac
      restart_killed_ns=$(date +%s%N)
      "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" kill -9 "$before_pid"
      restart_deadline=$((SECONDS + 60))
      after_pid=""
      restart_seen_ns=""
      while [ "$SECONDS" -lt "$restart_deadline" ]; do
        after_pid=$(timeout 5 "$ADB_BINARY" -s "$SERIAL" shell pidof "$APP_PKG" </dev/null 9>&- | tr -d '\r' || true)
        case "$after_pid" in '' | *[!0-9]*) ;; *) [ "$after_pid" = "$before_pid" ] || {
          restart_seen_ns=$(date +%s%N)
          break
        } ;; esac
        sleep 0.25
      done
      [ -n "$restart_seen_ns" ] || {
        echo 'collection: Android did not independently restart within 60s' >&2
        exit 1
      }
      restarted_pid=$after_pid
      for _ in $(seq 1 40); do
        service_state=$("$ADB" -s "$SERIAL" shell dumpsys activity services "$APP_PKG")
        printf '%s\n' "$service_state" | grep -q 'isForeground=true' && break
        sleep 0.25
      done
      printf '%s\n' "$service_state" | grep -q 'isForeground=true' || {
        echo 'collection: restarted owner is not foreground' >&2
        exit 1
      }
      resumed=$(tntmux_android_resumed_activity "$ADB_BINARY" "$SERIAL")
      case "$resumed" in *"$APP_PKG"*)
        echo 'collection: Activity unexpectedly reopened during restart' >&2
        exit 1
        ;;
      esac
      # See docs/behavior/connection-and-service.md#process-loss.
      # A background-only restart restores ownership and intent, then reconnects when presented.
      # The dead process's connections go, and none comes while nothing shows:
      # neither a tmux client nor any sshd connection (PID 1 is the listener).
      quiet_since=""
      for _ in $(seq 1 120); do
        # shellcheck disable=SC2016 # These variables belong to the container shell.
        clients=$(timeout 5 docker exec "$HARNESS_CID" sh -c '
                    for status in /proc/[0-9]*/stat; do
                        read -r pid comm rest < "$status" || continue
                        [ "$pid" != 1 ] || continue
                        case "$comm" in "(sshd)"|"(sshd-session)") echo "sshd $pid" ;; esac
                    done' || echo unknown)
        clients=$clients$(timeout 5 docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" list-clients -F '#{session_name}' || echo unknown)
        if [ -z "$clients" ]; then
          [ -n "$quiet_since" ] || quiet_since=$SECONDS
          [ $((SECONDS - quiet_since)) -lt 5 ] || break
        else
          quiet_since=""
        fi
        sleep 0.25
      done
      [ -n "$quiet_since" ] && [ $((SECONDS - quiet_since)) -ge 5 ] || {
        echo "collection: restart opened SSH in the background: ${clients:-?}" >&2
        exit 1
      }
      [ "$(timeout 5 "$ADB_BINARY" -s "$SERIAL" shell pidof "$APP_PKG" </dev/null 9>&- | tr -d '\r')" = "$restarted_pid" ] || {
        echo 'collection: restarted process did not stay' >&2
        exit 1
      }
      awk -v killed="$restart_killed_ns" -v seen="$restart_seen_ns" \
        'BEGIN { printf "collection: observed OS restart %.3fs (polling bound); no SSH from it for 5s in the background\n", (seen-killed)/1e9 }'
    else
      # This selector continues to qualify deliberate opening separately
      # from sticky restart; force-stop must never self-resume.
      "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG"
    fi
    start_app
    wait_for_tile_state collection-main Live
    after_pid=$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')
    [ -n "$before_pid" ] && [ -n "$after_pid" ] && [ "$before_pid" != "$after_pid" ] || {
      echo 'collection: did not observe actual process replacement' >&2
      exit 1
    }
    # Tiles never attach until they're visible: the open attaches only the visible tile's
    # session, after a force-stop as after a restart, whose owners stay dormant until
    # presented; the off-screen tile's session attaches once located into view.
    wait_for_attached tntmux-shell
    for _ in $(seq 1 30); do
      [ "$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-alpha '#{session_attached}')" = 0 ] \
        || {
          echo 'collection: the open attached the off-screen tile before it showed' >&2
          exit 1
        }
      sleep 0.1
    done
    if [ "$RESTART_ONLY" = 1 ]; then
      [ "$after_pid" = "$restarted_pid" ] || {
        echo 'collection: the open replaced the restarted process' >&2
        exit 1
      }
      new_main_client=$(tmux_client_pid tntmux-shell)
      [ "$new_main_client" != "$old_main_client" ] || {
        echo 'collection: the open did not replace the main tmux client' >&2
        exit 1
      }
    fi
    # Bring the off-screen sibling into view (Open tiles in the drawer locates collection-sibling): its restored owner attaches.
    open_drawer
    click_description_prefix 'Collection sibling'
    wait_for_tile_focused 'Collection sibling'
    wait_for_attached tntmux-alpha
    if [ "$RESTART_ONLY" = 1 ]; then
      new_hidden_client=$(tmux_client_pid tntmux-alpha)
      [ "$new_hidden_client" != "$old_hidden_client" ] || {
        echo 'collection: the hidden session kept its pre-death client' >&2
        exit 1
      }
      echo "collection: verified replacement tmux clients: main $old_main_client -> $new_main_client; hidden $old_hidden_client -> $new_hidden_client"
    fi
    # Back to collection-main, the input target below.
    open_drawer
    click_description_prefix 'Collection main'
    wait_for_tile_focused 'Collection main'
    final_identity=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$main_window" '#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}|#{pane_id}')
    [ "$original_identity" = "$final_identity" ] || {
      echo 'collection: remote identity changed' >&2
      exit 1
    }
    # collection-main is the focused tile, and the focused tile takes keys: type into it.
    "$ADB" -s "$SERIAL" shell input text 'printf%scollection-%d%s123'
    "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_ENTER
    # The formatted result cannot be satisfied by the input's echo; target
    # the bound pane explicitly, while the server-active window is different.
    for _ in $(seq 1 50); do
      pane_text=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" capture-pane -p -t "$main_pane")
      printf '%s\n' "$pane_text" | grep -q '^collection-123' && break
      sleep 0.1
    done
    printf '%s\n' "$pane_text" | grep -q '^collection-123' || {
      echo 'collection: restored input reached the wrong pane' >&2
      exit 1
    }
    # A completed Exit closes the app.
    exit_workspace
    for target in tntmux-shell tntmux-alpha; do
      for _ in $(seq 1 50); do
        attached=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$target" '#{session_attached}')
        [ "$attached" = 0 ] && break
        sleep 0.1
      done
      [ "$attached" = 0 ] || {
        echo 'collection: Exit left an attached client' >&2
        exit 1
      }
    done
    for _ in $(seq 1 50); do
      resumed=$(tntmux_android_resumed_activity "$ADB_BINARY" "$SERIAL")
      case "$resumed" in *"$APP_PKG"*) sleep 0.1 ;; *) break ;; esac
    done
    case "$resumed" in *"$APP_PKG"*)
      echo 'collection: Exit did not close the app' >&2
      exit 1
      ;;
    esac
    "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
    kill_background_app
    # Exit stays durable across process death: disabled on disk and nothing reattaches
    # until a deliberate open.
    "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cat files/datastore/collection.json | grep -q '"autoResume":false' || {
      echo 'collection: Exit did not persist' >&2
      exit 1
    }
    for target in tntmux-shell tntmux-alpha; do
      [ "$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$target" '#{session_attached}')" = 0 ] || {
        echo 'collection: reattached after Exit without an app open' >&2
        exit 1
      }
    done
    start_app
    wait_for_tile_state collection-main Live
    if [ "$RESTART_ONLY" = 1 ]; then
      "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_HOME
      "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG"
      # Bounded negative observation; Android's stopped-package contract,
      # not this sample, establishes the indefinite force-stop behavior.
      for _ in $(seq 1 20); do
        [ -z "$("$ADB" -s "$SERIAL" shell pidof "$APP_PKG" | tr -d '\r')" ] || {
          echo 'collection: force-stopped package restarted itself' >&2
          exit 1
        }
        sleep 0.5
      done
      for target in tntmux-shell tntmux-alpha; do
        [ "$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$target" '#{session_attached}')" = 0 ] || {
          echo 'collection: force-stop left an attached client' >&2
          exit 1
        }
      done
      start_app
      wait_for_tile_state collection-main Live
    fi
    # Locate collection-hidden so its tile attaches (tiles attach only once shown)
    # and shares collection-main's session as collection-main closes. Its Open tiles row in the drawer focuses it there.
    open_drawer
    click_description_prefix 'Collection hidden'
    wait_for_tile_focused 'Collection hidden'
    # Locating collection-hidden shows collection-sibling's edge too (the pair cascades): the hidden session is attached.
    wait_for_attached tntmux-alpha
    wait_for_description 'Live terminal'
    # Close collection-main from the drawer's Open tiles (its tiles are labelled by the seed).
    open_drawer
    click_description_prefix 'More actions for Collection main'
    click_text 'Close tile'
    for _ in $(seq 1 50); do
      saved=$("$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cat files/datastore/collection.json)
      printf '%s\n' "$saved" | grep -q 'collection-main' || break
      sleep 0.1
    done
    ! printf '%s\n' "$saved" | grep -q 'collection-main' || {
      echo 'collection: Close did not remove the saved tile' >&2
      exit 1
    }
    [ "$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{session_attached}')" = 1 ] || {
      echo 'collection: closing a window detached its sibling' >&2
      exit 1
    }
    # Its row shows collection-hidden, live: focused, then typed into.
    click_description_prefix 'Collection hidden[^"]*: Live'
    wait_for_tile_focused 'Collection hidden'
    wait_for_description 'Live terminal'
    "$ADB" -s "$SERIAL" shell input text 'printf%ssibling-%d%s456'
    "$ADB" -s "$SERIAL" shell input keyevent KEYCODE_ENTER
    for _ in $(seq 1 50); do
      pane_text=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" capture-pane -p -t "$tile_pane")
      printf '%s\n' "$pane_text" | grep -q '^sibling-456' && break
      sleep 0.1
    done
    printf '%s\n' "$pane_text" | grep -q '^sibling-456' || {
      echo 'collection: Close left its sibling unusable' >&2
      printf '%s\n' "$pane_text" >&2
      exit 1
    }
    [ "$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{session_attached}')" = 1 ] || {
      echo 'collection: closing a window detached its sibling' >&2
      exit 1
    }
    exit_workspace
    for target in tntmux-shell tntmux-alpha; do
      for _ in $(seq 1 50); do
        attached=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" display-message -p -t "$target" '#{session_attached}')
        [ "$attached" = 0 ] && break
        sleep 0.1
      done
      [ "$attached" = 0 ] || {
        echo 'collection: final Exit left an attached client' >&2
        exit 1
      }
    done
    echo "$PROG: collection restoration after an actual process death / explicit Exit / reopen proof passed (PID $before_pid -> $after_pid, automatic restart=$RESTART_ONLY)" >&2
  elif [ -n "$HARNESS_CASE" ]; then
    run_terminal_case "$HARNESS_CASE"
    echo "$PROG: targeted $HARNESS_CASE passed" >&2
  elif [ "$RECOVERY_ONLY" = 1 ]; then
    recovery_identity=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" \
      display-message -p -t "$SHELL_SESSION_ID" '#{pid}|#{start_time}|#{session_created}|#{session_id}')
    (
      # A TERM waits for at most the bounded current command, then exits
      # before another ADB request. Cleanup joins this watcher before
      # tearing down its exclusively owned emulator/container.
      trap 'exit 143' INT TERM
      for attempt in $(seq 1 240); do
        if timeout 5 "$ADB_BINARY" -s "$SERIAL" shell run-as "$APP_PKG" test -f files/recovery-drop-ready 9>&-; then
          # This container is exclusively ours. Preserve PID1/sshd
          # and every tmux process; drop established SSH children only.
          # shellcheck disable=SC2016 # These variables belong to the container shell.
          timeout 15 docker exec "$HARNESS_CID" sh -eu -c '
                        test "$(cat /proc/1/comm)" = sshd
                        count=0
                        for status in /proc/[0-9]*/stat; do
                            read -r pid comm state parent rest < "$status" || continue
                            [ "$pid" != 1 ] || continue
                            case "$comm" in
                                "(sshd)"|"(sshd-session)")
                                    kill -KILL "$pid" 2>/dev/null || [ ! -e "/proc/$pid" ]
                                    count=$((count + 1)) ;;
                            esac
                        done
                        test "$count" -gt 0
                        kill -0 1
                    '
          timeout 5 "$ADB_BINARY" -s "$SERIAL" shell run-as "$APP_PKG" touch files/recovery-drop-complete 9>&-
          exit 0
        fi
        sleep 0.25
      done
      echo "recovery proof did not reach its SSH-drop barrier after $attempt polls" >&2
      exit 1
    ) &
    RECOVERY_DROP_PID=$!
    run_terminal_case testAutomaticRecoveryRetainsTargetInBackgroundAndExitStopsIt
    wait "$RECOVERY_DROP_PID"
    RECOVERY_DROP_PID=""
    timeout 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -s 'RecoveryProof:I' '*:S'
    final_identity=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" \
      display-message -p -t "$SHELL_SESSION_ID" '#{pid}|#{start_time}|#{session_created}|#{session_id}')
    [ "$recovery_identity" = "$final_identity" ] || {
      echo 'recovery proof replaced its tmux target' >&2
      exit 1
    }
    attached=$(docker exec -u tntmux "$HARNESS_CID" tmux -L "$TEST_SOCKET" \
      display-message -p -t "$SHELL_SESSION_ID" '#{session_attached}')
    [ "$attached" = 0 ] || {
      echo 'recovery proof left tmux attached after Exit' >&2
      exit 1
    }
    echo "$PROG: targeted automatic recovery / unchanged tmux identity / Exit proof passed" >&2
    prepare_terminal_files "$HARNESS_WORK/known_hosts"
    (
      # Reconnect churn: every SSH connection is killed as it appears for
      # 8 s, so attempts die in the handshake or the seed. Same TERM and
      # cleanup contract as the drop watcher above.
      trap 'exit 143' INT TERM
      for attempt in $(seq 1 240); do
        if timeout 5 "$ADB_BINARY" -s "$SERIAL" shell run-as "$APP_PKG" test -f files/recovery-churn-ready 9>&-; then
          # shellcheck disable=SC2016 # These variables belong to the container shell.
          timeout 20 docker exec "$HARNESS_CID" sh -eu -c '
                        test "$(cat /proc/1/comm)" = sshd
                        end=$(($(date +%s) + 8))
                        while [ "$(date +%s)" -lt "$end" ]; do
                            for status in /proc/[0-9]*/stat; do
                                read -r pid comm state parent rest < "$status" || continue
                                [ "$pid" != 1 ] || continue
                                case "$comm" in
                                    "(sshd)"|"(sshd-session)") kill -KILL "$pid" 2>/dev/null || true ;;
                                esac
                            done
                            sleep 0.2
                        done
                        kill -0 1
                    '
          timeout 5 "$ADB_BINARY" -s "$SERIAL" shell run-as "$APP_PKG" touch files/recovery-churn-complete 9>&-
          exit 0
        fi
        sleep 0.25
      done
      echo "churn proof did not reach its barrier after $attempt polls" >&2
      exit 1
    ) &
    RECOVERY_DROP_PID=$!
    run_terminal_case testChurnedConnectionsRecoverByThemselvesWithACountdown
    wait "$RECOVERY_DROP_PID"
    RECOVERY_DROP_PID=""
    timeout 15 "$ADB_BINARY" -s "$SERIAL" logcat -d -s 'RecoveryProof:I' '*:S'
    echo "$PROG: churned connections reconnect untouched, with a countdown, proof passed" >&2
  else
    run_terminal_case testBackgroundRetainsLiveFrameAndExitLeavesTmuxAlive
    echo "$PROG: targeted foreground workspace / real SSH proof passed" >&2
  fi
  exit 0
fi

if [ "$BACKGROUND_ONLY" = 0 ] && [ "$CLIPBOARD_ONLY" = 0 ]; then
  prepare_terminal_files "$HARNESS_WORK/known_hosts"
  run_terminal_case testStaticFixtureParsesThroughNativeTermlib
  run_terminal_case testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws
  run_terminal_case testImeTransactionBoundPreventsJniFanoutBehindBlockedSend

  prepare_terminal_files "$HARNESS_WORK/known_hosts"
  run_terminal_case testLiveAttachInputRotationAndFlowControl

  prepare_terminal_files
  run_terminal_case testFirstContactCancelWritesNothingThenAcceptPinsExactlyOnce
  "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG"
  run_terminal_case testTrustedPinSurvivesFreshProcessWithoutPrompt

  prepare_terminal_files "$HARNESS_WORK/rsa-only-pins"
  run_terminal_case testAlgorithmDowngradeWarningCancelPreservesOtherAlgorithmPin
  prepare_terminal_files "$HARNESS_WORK/rsa-only-pins"
  run_terminal_case testAlgorithmDowngradeAcceptAppendsWithoutReplacement

  prepare_terminal_files "$HARNESS_WORK/revoked-pins"
  run_terminal_case testRevokedKeyCannotReachTrustPromptOrConnect

  prepare_terminal_files "$HARNESS_WORK/wrong-known-hosts"
  run_terminal_case testMismatchHasNoConnectAndResetRequiresExactConfirmation

  echo "$PROG: through the terminal group: JUnit + native termlib + live terminal + TOFU emulator tests passed" >&2
fi

if [ "$TERMINAL_ONLY" = 0 ] && [ "$BACKGROUND_ONLY" = 0 ]; then
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" respawn-pane -k -t tntmux-shell \
    "printf 'SEED-MARKER\\n'; exec sh"
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" clear-history -t tntmux-shell
  prepare_terminal_files "$HARNESS_WORK/known_hosts"
  run_terminal_case testTermlibPasteModePolicyFollowsPublishedBaselineAndGeneration
  run_terminal_case testClipboardLargePasteAndVimUseProductionCore
  echo "$PROG: clipboard group: paste-mode policy + 128 KiB cat + vim clipboard tests passed" >&2
fi

if [ "$TERMINAL_ONLY" = 0 ] && [ "$CLIPBOARD_ONLY" = 0 ]; then
  # The preceding live-terminal case deliberately floods and scrolls the
  # pane, so its original seed may not be visible.
  # Reinitialize the existing pane (and therefore preserve the exact session
  # identity under test) before the background-retains-Live-frame case.
  #
  # A lingering app control client can block the pane's pty: tmux stops
  # reading a pane while any client's backlog sits over its pause limit
  # (docs/tmux-3.6-stranded-pause.md), so the reseeded marker never
  # reaches the grid and capture-pane polls time out. Stop the app and
  # wait out the detach (a killed app's sockets EOF promptly; the bound
  # still outlasts a full keepalive window) before touching the pane.
  "$ADB" -s "$SERIAL" shell am force-stop "$APP_PKG" >/dev/null
  reset_detached=""
  for _ in $(seq 1 300); do
    attached=$(docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
      tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell \
      '#{session_attached}' 2>/dev/null || true)
    if [ "$attached" = "0" ]; then
      reset_detached=1
      break
    fi
    sleep 0.2
  done
  [ -n "$reset_detached" ] || {
    echo "$PROG: background group: the pre-reset client did not detach within 60 seconds" >&2
    exit 1
  }
  # Earlier cases can leave the window at a tile's size, and a grid
  # that small scrolls the marker off before any capture can see it.
  # Force a sane size.
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" resize-window -x 80 -y 24 -t tntmux-shell
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" respawn-pane -k -t tntmux-shell \
    "printf 'SEED-MARKER\\n'; exec sh"
  docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" clear-history -t tntmux-shell
  RESET_SESSION_ID=$(docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
    tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell '#{session_id}')
  [ "$RESET_SESSION_ID" = "$SHELL_SESSION_ID" ] || {
    echo "$PROG: background group: the pane reset changed session identity: $SHELL_SESSION_ID -> $RESET_SESSION_ID" >&2
    exit 1
  }
  reset_seeded=""
  for _ in $(seq 1 300); do
    if docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
      tmux -L "$TEST_SOCKET" capture-pane -p -t tntmux-shell \
      | grep -Fq 'SEED-MARKER'; then
      reset_seeded=1
      break
    fi
    sleep 0.1
  done
  [ -n "$reset_seeded" ] || {
    echo "$PROG: background group: the pane reset did not produce its seed marker" >&2
    docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
      tmux -L "$TEST_SOCKET" display-message -p -t tntmux-shell \
      'debug: dead=#{pane_dead} alt=#{alternate_on} inmode=#{pane_in_mode} attached=#{session_attached} cmd=#{pane_current_command} pid=#{pane_pid} pane=#{pane_width}x#{pane_height} win=#{window_width}x#{window_height}' >&2 || true
    echo "$PROG: capture-pane dump follows" >&2
    docker exec -u tntmux "$HARNESS_CID" env -u TMUX \
      tmux -L "$TEST_SOCKET" capture-pane -p -t tntmux-shell >&2 || true
    exit 1
  }
  prepare_terminal_files "$HARNESS_WORK/known_hosts"
  run_terminal_case testBackgroundRetainsLiveFrameAndExitLeavesTmuxAlive
  # The background hold, airplane mode while healthy, and loss and recovery are phone proofs
  # (`bench.py proofs`; docs/device-and-phone-tests.md, "Phone proofs"), and WorkspaceRecoveryTest
  # holds a reseeded session's identity.
  echo "$PROG: background group: background-retains-Live-frame and Exit test passed" >&2
fi

if [ "$LIVE_HOST_CHECKLIST" = 1 ]; then
  LIVE_HOST_ADDRESS=$(tntmux_lab_env "$LAB_ENV" TNTMUX_ANDROID_LIVE_HOST_ADDRESS)
  LIVE_HOST_USER=$(tntmux_lab_env "$LAB_ENV" TNTMUX_ANDROID_LIVE_HOST_USER)
  [ -n "$LIVE_HOST_SSH_TARGET" ] && [ -n "$LIVE_HOST_ADDRESS" ] && [ -n "$LIVE_HOST_USER" ] || {
    echo "$PROG: the live-host checklist needs TNTMUX_ANDROID_LIVE_HOST_SSH_TARGET, _ADDRESS and _USER (lab.env.example)" >&2
    exit 1
  }
  echo "$PROG: running opt-in real-emulator vim/htop checklist against $LIVE_HOST_SSH_TARGET" >&2
  ssh -o BatchMode=yes -- "$LIVE_HOST_SSH_TARGET" \
    'env -u TMUX tmux kill-session -t =tntmux-shell 2>/dev/null || true; rm -f /tmp/tntmux-checklist-vim; env -u TMUX tmux new-session -d -s tntmux-shell "printf '\''SEED-MARKER\\n'\''; exec sh"'
  LIVE_HOST_SESSION_STARTED=1
  LIVE_HOST_SESSION_ID=$(ssh -o BatchMode=yes -- "$LIVE_HOST_SSH_TARGET" \
    "env -u TMUX tmux display-message -p -t tntmux-shell '#{session_id}'")
  LIVE_HOST_SESSION_NUMBER=${LIVE_HOST_SESSION_ID#\$}
  case "$LIVE_HOST_SESSION_NUMBER" in
    "" | *[!0-9]*)
      echo "$PROG: the live host returned an invalid session id: $LIVE_HOST_SESSION_ID" >&2
      exit 1
      ;;
  esac
  ssh-keyscan -T 5 "$LIVE_HOST_ADDRESS" 2>/dev/null \
    | awk -v destination="$LIVE_HOST_ADDRESS" '{ print destination, $2, $3 }' \
      >"$HARNESS_WORK/live-host-pins"
  [ -s "$HARNESS_WORK/live-host-pins" ] || {
    echo "$PROG: the live host produced no host keys at $LIVE_HOST_ADDRESS" >&2
    exit 1
  }
  "$ADB" -s "$SERIAL" shell pm clear "$APP_PKG" >/dev/null
  "$ADB" -s "$SERIAL" push "$HARNESS_WORK/live-host-pins" \
    /data/local/tmp/tntmux-test-live-host-pins >/dev/null
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" mkdir -p files
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" cp \
    /data/local/tmp/tntmux-test-live-host-pins files/host_pins
  "$ADB" -s "$SERIAL" shell run-as "$APP_PKG" chmod 600 files/host_pins
  output=$(
    "$ADB" -s "$SERIAL" shell am instrument -w -r \
      -e harnessName "Live host" \
      -e harnessAddress "$LIVE_HOST_ADDRESS" \
      -e harnessPort 22 \
      -e harnessUser "$LIVE_HOST_USER" \
      -e sessionId "$LIVE_HOST_SESSION_NUMBER" \
      -e class \
      "com.tntmux.TerminalInstrumentationTest#testLiveHostVimHtopAndKeyboardChecklist" \
      "$TEST_PKG/androidx.test.runner.AndroidJUnitRunner"
  )
  printf '%s\n' "$output"
  printf '%s\n' "$output" | grep -q '^OK (1 test)' || {
    echo "$PROG: live-host vim/htop checklist failed" >&2
    exit 1
  }
  echo "$PROG: real-emulator live-host vim edit/save + htop alternate-screen checklist passed" >&2
fi

[ "$SMOKE" = 0 ] || run_smoke
