# shellcheck shell=bash
# The Gradle wrapper and the launchers that check its distribution cache path.
# Sourced, not executed — no shebang on purpose.
#
# check-repo-policy.py checks the wrapper files against these checksums.
#
# Vetted at the 2026-10-10 refresh:
# - gradle 9.8.0 (bin distribution) — downloads.gradle.org, Apache-2.0,
#   built 2026-09-24 per the versions API (cooling-off satisfied).
#   SHA-256 is the official published checksum
#   (gradle-9.8.0-bin.zip.sha256). Gradle 9.8.1 was inside the
#   cooling-off window at the refresh cutoff (see the vetting record).
# - The Gradle wrapper: android/gradlew and its
#   jar, as Gradle 9.8.0's `wrapper` task writes them. The jar's SHA-256 is
#   Gradle's published checksum (gradle-9.8.0-wrapper.jar.sha256). The launchers
#   run GradleWrapper.java before the JAR reuses a distribution. Both distribution
#   cache paths include the approved archive's SHA-256.
#
# Maven/Google artifacts (AGP, Kotlin, Compose, JNA) are NOT fetched
# here: Gradle resolves them under committed dependency locking +
# verification-metadata.xml (sha256, fail closed), which is the
# ecosystem's integrity mechanism. docs/toolchain-pins.md lists their
# pins, and docs/dependency-vetting.md holds their vetting record.
#
# These vars/functions are consumed by sourcing scripts, not here:
# shellcheck disable=SC2034

tntmux_gradle_wrapper_sha256() {
  case "$1" in
    android/gradlew) echo "fac73019e7d36e0fba229c58ad66c90aabfb89bf7466b1d88d2a0fb7ec9ea67b" ;;
    android/gradlew.bat) echo "f256b375ee7d379721c4ca2e9aef4fbd1cffc3bb69e52da09f6c6255e60f7f3f" ;;
    android/gradle/wrapper/gradle-wrapper.jar) echo "238e777fcddd7e34f9708186085def2abd6e08e658505b38718d79d74c21abd5" ;;
    android/gradle/wrapper/gradle-wrapper.properties) echo "2f94cc01fde98f70255376764f89b5a0a2f8493bec7850a660e3b5441123767c" ;;
    scripts/android/GradleWrapper.java) echo "b79fd237cc86decb867ed837e7b76cb941507c5b05dd9dc395ff3966bbfcea72" ;;
  esac
}
