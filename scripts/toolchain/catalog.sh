# shellcheck shell=bash

# Read one exact version from the Gradle catalog's [versions] table.
tntmux_catalog_version() {
  local version_catalog version pattern
  version_catalog="$(dirname "${BASH_SOURCE[0]}")/../../android/gradle/libs.versions.toml"
  version=$(awk -v alias="$1" '
        /^[[:space:]]*\[/ { versions = /^[[:space:]]*\[versions\][[:space:]]*(#.*)?$/ }
        versions && index($0, "=") {
            key = substr($0, 1, index($0, "=") - 1)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", key)
            if (key != alias) next
            if ($0 !~ /=[[:space:]]*"[0-9]+(\.[0-9]+)*"[[:space:]]*(#.*)?$/) exit 1
            split($0, parts, "\"")
            print parts[2]
        }
    ' "$version_catalog") || version=
  case "$1" in
    android-compile-sdk | android-compile-sdk-minor) pattern='^[0-9]+$' ;;
    *) pattern='^[0-9]+\.[0-9]+\.[0-9]+$' ;;
  esac
  if ! [[ $version =~ $pattern ]]; then
    printf '%s: [versions] must pin %s to one exact version\n' "$version_catalog" "$1" >&2
    return 1
  fi
  printf '%s\n' "$version"
}
