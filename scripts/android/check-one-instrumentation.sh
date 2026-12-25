#!/usr/bin/env bash
# Validate the logical test inside its measured phase: adb itself can exit zero
# after reporting a failed JUnit test. Never retry or persist terminal output.
set -euo pipefail
[ "$#" -gt 0 ] || {
  echo 'instrumentation command required' >&2
  exit 125
}
status=0
output=$("$@") || status=$?
printf '%s\n' "$output"
normalized=${output//$'\r'/}
protocol=$(grep -E '^(INSTRUMENTATION_STATUS_CODE|INSTRUMENTATION_CODE|OK \()' <<<"$normalized") || protocol=''
expected=$'INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1'
if [ "$status" -ne 0 ] \
  || [ "$protocol" != "$expected" ] \
  || grep -qE '^FAILURES!!!|^INSTRUMENTATION_(FAILED|ABORTED):|^INSTRUMENTATION_STATUS_CODE: -[0-9]+' <<<"$normalized"; then
  # Callers capture stdout under set -e. Preserve failed test details in logs
  # even when command substitution aborts before their outer diagnostics.
  printf '%s\n' "$output" >&2
  echo 'instrumentation command did not pass exactly one test' >&2
  [ "$status" -ne 0 ] || status=1
  exit "$status"
fi
