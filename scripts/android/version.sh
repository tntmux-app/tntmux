# shellcheck shell=bash
# version.sh — a distribution build's version (docs/releasing.md). Sourced, not executed: no shebang
# on purpose. build-apk.py and draft-release.py both read it, so the APK and its release agree.
#
# tntmux_version_name <root>: version.properties' versionName, which must be X.Y.Z.
# tntmux_version_code <root>: the commit count at HEAD plus 1000. Main's first-parent history only
#   grows, so each release's code is above the last; the 1000 keeps a fresh repository's codes above
#   builds made before this repository's history began.

tntmux_version_name() {
  local name
  name=$(sed -n 's/^versionName=//p' "$1/version.properties")
  [[ $name =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || {
    echo "version.sh: $1/version.properties needs one versionName=X.Y.Z line, not '$name'" >&2
    return 1
  }
  printf '%s\n' "$name"
}

tntmux_version_code() {
  local count
  count=$(git -C "$1" rev-list --count HEAD) || return 1
  echo $((count + 1000))
}
