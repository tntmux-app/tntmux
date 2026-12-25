#!/usr/bin/env bash
# Two log lines a second.
n=0
while :; do
  printf "%s INFO worker[%d] processed batch %d in %d ms\n" "$(date +%T.%3N)" $((RANDOM % 8)) "$n" $((RANDOM % 400))
  n=$((n + 1))
  sleep 0.5
done
