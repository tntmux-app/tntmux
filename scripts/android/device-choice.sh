#!/usr/bin/env bash
# Which phone the device tests use, from a machine's own settings (lab.env.example).

# shellcheck shell=bash

# The names lab.env may set (lab.env.example documents each). Any other stops the run, so a
# misspelt one can't quietly drop a protected phone.
TNTMUX_LAB_NAMES=(TNTMUX_ANDROID_DEFAULT_SERIAL TNTMUX_ANDROID_PROTECTED_SERIALS
  TNTMUX_ANDROID_LIVE_HOST_SSH_TARGET TNTMUX_ANDROID_LIVE_HOST_ADDRESS TNTMUX_ANDROID_LIVE_HOST_USER TNTMUX_TEST_HOST)

# NAME's value in FILE, or nothing; an absent file sets nothing. The whole file is checked each
# time: NAME=value lines with the names above, and # comments. Anything else stops the run.
tntmux_lab_file() {
  local file=$1 name=$2 line key value="" pattern='^TNTMUX_[A-Z0-9_]+=[A-Za-z0-9._:@,-]*$'
  [ -f "$file" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
      '' | '#'*) continue ;;
    esac
    [[ $line =~ $pattern ]] || {
      echo "${file##*/}: not a NAME=value line: $line" >&2
      return 1
    }
    key=${line%%=*}
    [[ " ${TNTMUX_LAB_NAMES[*]} " == *" $key "* ]] || {
      echo "${file##*/}: not a name it may set (lab.env.example): $key" >&2
      return 1
    }
    [ "$key" != "$name" ] || value=${line#*=}
  done <"$file"
  printf '%s' "$value"
}

# NAME from the environment when it is set there, even empty, or else from FILE.
tntmux_lab_env() {
  local file=$1 name=$2 value
  value=$(tntmux_lab_file "$file" "$name") || return 1
  if [ -n "${!name+set}" ]; then value=${!name}; fi
  printf '%s' "$value"
}

# The protected phones, commas between them: FILE's and the environment's together, so neither
# can drop the other's.
tntmux_android_protected() {
  local file=$1 listed added=${TNTMUX_ANDROID_PROTECTED_SERIALS-}
  listed=$(tntmux_lab_file "$file" TNTMUX_ANDROID_PROTECTED_SERIALS) || return 1
  [[ $added =~ ^[A-Za-z0-9._:,-]*$ ]] || {
    echo "TNTMUX_ANDROID_PROTECTED_SERIALS is not serials with commas between them" >&2
    return 1
  }
  printf '%s,%s' "$listed" "$added"
}

# Whether SERIAL is in LIST, with commas between them.
tntmux_android_listed() {
  case ",$1," in
    *",$2,"*) return 0 ;;
  esac
  return 1
}

# The device serial a run uses, or nothing for the emulator. TNTMUX_ANDROID_SERIAL names one,
# or "emulator"; otherwise TNTMUX_ANDROID_DEFAULT_SERIAL's phone when ADB lists it, unless
# DEFAULTS is not 1 (the coverage modes run only on their emulator). A protected serial
# (tntmux_android_protected) is refused before anything reaches it: the runs `pm clear` the app,
# and such a phone holds one that must be kept.
tntmux_android_device_choice() {
  local file=$1 adb=$2 defaults=$3 serial default protected
  default=$(tntmux_lab_env "$file" TNTMUX_ANDROID_DEFAULT_SERIAL) || return 1
  protected=$(tntmux_android_protected "$file") || return 1
  serial=${TNTMUX_ANDROID_SERIAL:-}
  case "$serial" in
    emulator) return 0 ;;
    "")
      case "$default" in
        "") return 0 ;;
        *[!A-Za-z0-9._:-]*)
          echo "TNTMUX_ANDROID_DEFAULT_SERIAL is not an adb serial" >&2
          return 1
          ;;
      esac
      [ "$defaults" = 1 ] && [ -x "$adb" ] || return 0
      timeout -s KILL 15 "$adb" devices 2>/dev/null | awk -v serial="$default" '
                $1 == serial && $2 == "device" { found = 1 } END { exit !found }' || return 0
      serial=$default
      ;;
    *[!A-Za-z0-9._:-]*)
      echo "TNTMUX_ANDROID_SERIAL is not an adb serial" >&2
      return 1
      ;;
  esac
  if tntmux_android_listed "$protected" "$serial"; then
    echo "$serial is protected (TNTMUX_ANDROID_PROTECTED_SERIALS): its app must never be cleared" >&2
    return 1
  fi
  printf '%s\n' "$serial"
}
