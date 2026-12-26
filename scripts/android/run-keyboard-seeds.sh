#!/usr/bin/env bash
# The keyboard model's adversarial sequences with fresh seeds, as the nightly runs them
# (docs/keyboard.md, "Model tiers"), through run-host-test.sh's single-use Gradle. Runs on the
# uninstrumented debug variant (--debug) because this phase collects no coverage and JaCoCo probe
# arrays prevent in-JVM parallel scaling across worker threads.
#
# A failure names its seed and a shortened sequence; TNTMUX_KEYBOARD_SEEDS=<seed>
# scripts/dev/test.py KeyboardModelTiersTest replays it.
set -euo pipefail
export TNTMUX_KEYBOARD_SEEDS=${TNTMUX_KEYBOARD_SEEDS:-fresh}
export TNTMUX_KEYBOARD_SEED_COUNT=${TNTMUX_KEYBOARD_SEED_COUNT:-20000}
exec "$(dirname "$0")/run-host-test.sh" --debug '*KeyboardModelTiersTest.adversarialSequencesKeepTheInvariants'
