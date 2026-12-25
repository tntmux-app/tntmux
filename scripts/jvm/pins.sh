# shellcheck shell=bash
# pins.sh — pinned JVM test toolchain for the FFI proof (docs/practices/dependencies.md).
# Sourced, not executed — no shebang on purpose.
#
# Sourced by fetch-test-deps.sh and validated by check-repo-policy.py.
# Every artifact: exact version, https URL, SHA-256 verified before use.
#
# Vetting (refresh, 2026-10-10; full record: docs/toolchain-pins.md):
# - kotlin-compiler 2.4.20 — JetBrains GitHub release, Apache-2.0,
#   published 2026-09-07 (3-day cooling-off satisfied).
#   Used to COMPILE the JVM test only; nothing ships from it.
# - jna 5.19.1 — Maven Central, published 2026-06-12 (cooling-off long
#   satisfied). Dual LGPL-2.1/Apache-2.0; used under Apache-2.0 (the
#   uniffi Kotlin bindings' FFI runtime). SHA-256 cross-checked against
#   Maven Central's published .sha1 (ca303052cd617c1af2e2c8d344c98a706fb63143).
#
# These vars/functions are consumed by sourcing scripts, not here:
# shellcheck disable=SC2034

# shellcheck source=scripts/toolchain/catalog.sh
. "$(dirname "${BASH_SOURCE[0]}")/../toolchain/catalog.sh"
TNTMUX_JVM_KOTLIN_VERSION=$(tntmux_catalog_version kotlin) || return 1
TNTMUX_JVM_JNA_VERSION=$(tntmux_catalog_version jna) || return 1

TNTMUX_JVM_DEPS="kotlin-compiler jna"

tntmux_jvm_file() {
  case "$1" in
    kotlin-compiler) echo "kotlin-compiler-$TNTMUX_JVM_KOTLIN_VERSION.zip" ;;
    jna) echo "jna-$TNTMUX_JVM_JNA_VERSION.jar" ;;
  esac
}

tntmux_jvm_url() {
  case "$1" in
    kotlin-compiler) echo "https://github.com/JetBrains/kotlin/releases/download/v$TNTMUX_JVM_KOTLIN_VERSION/$(tntmux_jvm_file "$1")" ;;
    jna) echo "https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/$TNTMUX_JVM_JNA_VERSION/$(tntmux_jvm_file "$1")" ;;
  esac
}

tntmux_jvm_sha256() {
  case "$1" in
    kotlin-compiler) echo "59e9ca74c7904ef2c122b12114937673ccce68de820a663f0ed66ccf8799e0b7" ;;
    jna) echo "4fb141dd8ef6b0585ffceea4bc49602fbc6312fa977e2c488794ea3e6aafecae" ;;
  esac
}

# Bind the extracted compiler cache to both its version and verified archive.
# A pin update must never reuse a compiler unpacked from an older archive.
tntmux_jvm_compiler_directory() {
  local archive
  archive=$(tntmux_jvm_file kotlin-compiler)
  printf '%s-%s\n' "${archive%.zip}" "$(tntmux_jvm_sha256 kotlin-compiler)"
}
