#!/usr/bin/env bash
# Release CI's idle Gradle and Kotlin daemons before the emulator needs their memory.
set -euo pipefail
[ "${GITHUB_ACTIONS:-}" = true ] && [ -n "${GRADLE_USER_HOME:-}" ] || exit 0
root=$(cd "$(dirname "$0")/../.." && pwd)
ci_home=$(python3 -I -c 'import sys; sys.path.insert(0, sys.argv[1]); import build_cache; print(build_cache.ci_gradle_user_home())' "$root/scripts/ci") || ci_home=
if [ -z "$ci_home" ] || [ "$GRADLE_USER_HOME" != "$ci_home" ]; then
  echo "CI's idle Gradle daemons, $1: not stopped, since GRADLE_USER_HOME is not CI's own (or CI's could not be found)" >&2
  exit 0
fi
result=$(timeout -k 5 60 "$root/android/gradlew" --stop </dev/null 2>&1 | tail -n 1) || true
echo "this job's idle Gradle daemons, $1, with $(awk '/^MemAvailable:/ { print int($2 / 1024) }' /proc/meminfo) MB available: ${result:-no answer from gradle --stop}" >&2
