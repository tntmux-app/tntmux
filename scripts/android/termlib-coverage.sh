#!/usr/bin/env bash
# termlib-coverage.sh — termlib's line and branch coverage from host tests.
#
# Run the host suites in their owning modules with termlib coverage probes.
# Export per-file counts for the project's and upstream's termlib sources.
# See docs/coverage.md, "termlib renderer coverage", for the analysis report.
#
# Requires: a JDK 21 (JAVA_HOME, or java on PATH) and an Android SDK. Gradle builds termlib's host library and
# :ffi's bindings.
#
# Usage: scripts/android/termlib-coverage.sh OUT.json [--tests PATTERN ...]

set -euo pipefail

PROG=${0##*/}
OUT=${1:?usage: $PROG OUT.json [--tests PATTERN ...]}
shift
SRC_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export TNTMUX_CI_ROOT="$SRC_ROOT"
filters=()
while [ "$#" -gt 0 ]; do
  if [ "$1" != --tests ] || [ "$#" -lt 2 ]; then
    echo "usage: $PROG OUT.json [--tests PATTERN ...]" >&2
    exit 2
  fi
  filters+=("$2")
  shift 2
done
selection=$(python3 "$SRC_ROOT/scripts/ci/host_test_tasks.py" -- ${filters[@]+"${filters[@]}"})
[ -n "$selection" ] || {
  echo "$PROG: no host tests selected" >&2
  exit 1
}
test_args=()
probes=()
while IFS= read -r argument; do
  test_args+=("$argument")
  if [[ "$argument" == :* ]]; then
    task=${argument##*:}
    project=${argument%:*}
    project=${project:1}
    probes+=("$SRC_ROOT/android/${project//://}/build/termlib-coverage/$task.exec")
  fi
done <<<"$selection"

jacoco_classpath() {
  (cd "$SRC_ROOT/scripts/dev" && python3 -c 'import jacoco_jars; print(jacoco_jars.classpath())')
}
tool_task=()
if ! jacoco=$(jacoco_classpath 2>/dev/null); then
  tool_task=(:app:resolveCoverageDependencies)
fi
gradle="$SRC_ROOT/android/gradlew"
# Require a probe from this run or its Gradle cache entry.
rm -f -- "${probes[@]}"
(cd "$SRC_ROOT/android" && "$gradle" --console=plain \
  --init-script "$SRC_ROOT/scripts/android/termlib-coverage.init.gradle" -PtntmuxCoverage=true \
  :termlib:compileCoverageKotlin ${tool_task[@]+"${tool_task[@]}"} "${test_args[@]}" >&2)
[ -n "$jacoco" ] || jacoco=$(jacoco_classpath)

CLASSES="$SRC_ROOT/android/termlib/build/intermediates/built_in_kotlinc/coverage/compileCoverageKotlin/classes"
[ -d "$CLASSES" ] || {
  echo "$PROG: missing $CLASSES" >&2
  exit 1
}
for probe in "${probes[@]}"; do
  [ -s "$probe" ] || {
    echo "$PROG: missing $probe" >&2
    exit 1
  }
done
RAW=$(mktemp)
trap 'rm -f "$RAW"' EXIT
[ -z "${JAVA_HOME:-}" ] || PATH="$JAVA_HOME/bin:$PATH"
java -cp "$jacoco" "$SRC_ROOT/scripts/dev/LineCoverage.java" "${probes[@]}" -- "$CLASSES" >"$RAW"
python3 - "$RAW" "$OUT" "$SRC_ROOT/android/termlib/src/main/kotlin" <<'PY'
import json, os, sys
# Our sources by package path, as JaCoCo names them: com/tntmux/terminal/..., and the two Apache-2.0 files derived
# from upstream, which keep its package (not org/slf4j's stand-in logger, which the init script doesn't record).
ours = {os.path.relpath(os.path.join(directory, name), sys.argv[3])
        for package in ("com/tntmux/terminal", "org/connectbot/terminal")
        for directory, _, names in os.walk(os.path.join(sys.argv[3], package)) for name in names if name.endswith(".kt")}
files = {}
# One row per line with code: file, line, status, missed branches, branches.
for row in open(sys.argv[1]).read().splitlines():
    path, _, status, missed, branches = row.split("\t")
    total = files.setdefault(path, {"branch": [0, 0], "line": [0, 0]})
    total["line"] = [total["line"][0] + (status != "NOT_COVERED"), total["line"][1] + 1]
    total["branch"] = [total["branch"][0] + int(branches) - int(missed), total["branch"][1] + int(branches)]
json.dump({"scope": "termlib's classes, from host tests across modules", "files": files},
          open(sys.argv[2], "w"), indent=1, sort_keys=True)
# Our own sources (android/termlib/src/main) apart from upstream termlib with our patches.
for label, wanted in (("ours", True), ("upstream", False)):
    group = [f for path, f in files.items() if (path in ours) == wanted]
    counts = {metric: [sum(f[metric][0] for f in group), sum(f[metric][1] for f in group)] for metric in ("branch", "line")}
    print(f"{label}: {len(group)} files, branch {counts['branch'][0]}/{counts['branch'][1]}, line {counts['line'][0]}/{counts['line'][1]}")
PY
