#!/usr/bin/env bash
# coverage-map.sh — which host tests cover app code no other test covers, against their time.
#
#   scripts/dev/coverage-map.sh [--top N] [Class|Class.method*]...
#
# Runs the host tests (all of them by default) one module at a time under the coverage variant,
# saving JaCoCo's counts after each test (scripts/dev/coverage-map.init.gradle), then lists the
# N slowest tests and test classes (default 25) with the lines and branches only they cover.
# A slow test that covers nothing alone, and asserts nothing cheaper tests don't, is a
# candidate to retire; CI's coverage gate still decides. A filtered run compares only the
# tests it ran, so it overstates what each covers alone. A dump can arrive after the next
# test began, so per-test figures are
# indicative and per-class ones can shift at class boundaries; code that runs once per JVM counts
# for whichever test ran it first. Every row is in android/app/build/coverage-map/map.tsv.
set -euo pipefail
for arg in ${@+"$@"}; do
  case "$arg" in
    -h | --help)
      sed -n '2,14p' "$0"
      exit 0
      ;;
  esac
done
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
top=25
if [ "${1:-}" = --top ]; then
  top=$2
  shift 2
fi
# The JDK Gradle runs on: JAVA_HOME's, or java's on PATH.
[ -z "${JAVA_HOME:-}" ] || PATH="$JAVA_HOME/bin:$PATH"
gradle="$ROOT/android/gradlew"
out=android/app/build/coverage-map
rm -rf "$out"
mkdir -p "$out"
jars=$(cd scripts/dev && python3 -c 'import jacoco_jars; print(jacoco_jars.classpath())')
port=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
filters=()
# ${@+"$@"}: macOS's bash 3.2 calls an empty "$@" unbound under set -u.
for test in ${@+"$@"}; do filters+=("*$test"); done
selection=$(python3 scripts/ci/host_test_tasks.py --test-options --fresh -- ${filters[@]+"${filters[@]}"})
gradle_tests=()
while IFS= read -r argument; do
  gradle_tests+=("$argument")
done <<<"$selection"
status=0
# shellcheck source=scripts/dev/limit.sh
source "$ROOT/scripts/dev/limit.sh"
run_limited "${TNTMUX_TEST_TIMEOUT:-1800}" "$gradle" -p android -q --console=plain \
  --init-script "$ROOT/scripts/dev/coverage-map.init.gradle" --no-configuration-cache --no-parallel --max-workers=1 \
  -PtntmuxCoverage=true "-PtntmuxCoverageMapOut=$ROOT/$out/probes" \
  "-PtntmuxCoverageMapPort=$port" "-PtntmuxCoverageMapJacoco=${jars%%:*}" \
  "${gradle_tests[@]}" || status=$?
find "$out" -name index.tsv -size +0c | grep . >/dev/null || {
  echo "coverage-map.sh: no test finished (Gradle exited $status)" >&2
  exit 1
}
[ "$status" -eq 0 ] || echo "coverage-map.sh: Gradle exited $status; mapping the tests that finished" >&2
# Flatten the bytecode from each measured module for CoverageMap's class lookup.
mkdir -p "$out/classes" "$out/test-classes"
PYTHONPATH=scripts/ci python3 - "$out" <<'PYCODE'
from pathlib import Path
import shutil
import sys
from android_sources import source_roots

out = Path(sys.argv[1])
for source in source_roots(Path.cwd()):
    build = Path(source.removesuffix("/src/main/kotlin")) / "build"
    for destination, paths in {
        "classes": ("intermediates/built_in_kotlinc/coverage/compileCoverageKotlin/classes", "classes/kotlin/main"),
        "test-classes": ("intermediates/built_in_kotlinc/coverageUnitTest/compileCoverageUnitTestKotlin/classes",
                         "classes/kotlin/test"),
    }.items():
        for path in paths:
            directory = build / path
            if directory.is_dir():
                shutil.copytree(directory, out / destination, dirs_exist_ok=True,
                                ignore=shutil.ignore_patterns("META-INF"))
PYCODE
java -cp "$jars" scripts/dev/CoverageMap.java "$out" "$out/classes" "$out/test-classes"
python3 - "$out/map.tsv" "$top" <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]), delimiter="\t"))
top = int(sys.argv[2])
for kind in ("class", "test"):
    chosen = sorted((r for r in rows if r["kind"] == kind), key=lambda r: -float(r["seconds"]))[:top]
    print(f"\nslowest {kind}es" if kind == "class" else "\nslowest tests")
    print(f"{'seconds':>8} {'tests':>5} {'lines':>5} {'branches':>8}  name (result) first lines only it covers")
    for r in chosen:
        result = f" ({r['result']})" if r["result"] not in ("", "SUCCESS") else ""
        print(f"{float(r['seconds']):8.1f} {r['tests']:>5} {r['unique_lines']:>5} {r['unique_branches']:>8}  "
              f"{r['name'].rsplit('.', 1)[-1]}{result} {r['examples']}")
PY
