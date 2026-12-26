#!/usr/bin/env bash
# One host test, as the nightlies run it, outside the PR tier:
#
#   scripts/android/run-host-test.sh [--debug] FILTER
#
# FILTER is a Gradle --tests pattern, such as '*KeyboardModelTiersTest.adversarialSequencesKeepTheInvariants'. It runs
# on a single-use Gradle, with its Kotlin compiler in process, so nothing it starts outlives it or meets a developer's
# daemon, on at most four workers, under the coverage variant by default (Gradle builds termlib's host library), or
# under the uninstrumented debug variant with --debug (avoiding JaCoCo probe overhead when no coverage report is
# collected). With TNTMUX_GRADLE_PROJECT_CACHE_DIR (the nightly sets it for all its builds), its build's history
# is the one every later Gradle build of the run reads, so they find its compiles up to date. Gradle names only a
# failing test, so each failure's message is printed after it. Each selected module keeps results in
# build/test-results/<task> for callers to read.
set -euo pipefail
debug=0
if [ "${1:-}" = "--debug" ]; then
  debug=1
  shift
fi
[ $# -eq 1 ] || {
  echo "usage: run-host-test.sh [--debug] FILTER" >&2
  exit 2
}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
workers=$(python3 -c 'import os; print(min(4, len(os.sched_getaffinity(0))))')
gradle="$ROOT/android/gradlew"
task_opts=(--test-options)
gradle_opts=()
if [ "$debug" -eq 1 ]; then
  task_opts+=(--debug)
else
  gradle_opts+=(-PtntmuxCoverage=true)
fi
selection=$(python3 scripts/ci/host_test_tasks.py "${task_opts[@]}" -- "$1")
gradle_tests=()
results=()
while IFS= read -r argument; do
  gradle_tests+=("$argument")
  case "$argument" in
    :*)
      task=${argument##*:}
      project=${argument%:*}
      project=${project:1}
      results+=("android/${project//://}/build/test-results/$task")
      ;;
  esac
done <<<"$selection"
marker=$(mktemp)
trap 'rm -f "$marker"' EXIT
status=0
"$gradle" -p android --console=plain --no-daemon "--max-workers=$workers" ${TNTMUX_GRADLE_PROJECT_CACHE_DIR:+"--project-cache-dir=$TNTMUX_GRADLE_PROJECT_CACHE_DIR"} \
  -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.daemon.useFallbackStrategy=false \
  ${gradle_opts[@]+"${gradle_opts[@]}"} \
  "${gradle_tests[@]}" || status=$?
python3 - "$marker" "${results[@]}" <<'PY'
import os, sys, xml.etree.ElementTree as ET
from pathlib import Path
since = os.stat(sys.argv[1]).st_mtime
for path in sorted(file for directory in sys.argv[2:] for file in Path(directory).glob("TEST-*.xml")):
    if path.stat().st_mtime < since:
        continue
    for case in ET.parse(path).getroot().iter("testcase"):
        for problem in [*case.findall("failure"), *case.findall("error")]:
            print(f"FAILED {case.get('name')}: {(problem.get('message') or '')[:8000]}", file=sys.stderr)
PY
exit "$status"
