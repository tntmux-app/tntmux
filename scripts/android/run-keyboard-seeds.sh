#!/usr/bin/env bash
# The keyboard model's adversarial sequences with fresh seeds, as the nightly runs them
# (docs/keyboard.md, "Model tiers"), through run-host-test.sh's single-use Gradle. It compiles :terminal:input and
# its host tests. TNTMUX_GRADLE_PROJECT_CACHE_DIR lets later builds in the nightly reuse the compilation.
#
# A failure names its seed and a shortened sequence; TNTMUX_KEYBOARD_SEEDS=<seed>
# scripts/dev/test.py KeyboardModelTiersTest replays it.
set -euo pipefail
export TNTMUX_KEYBOARD_SEEDS=${TNTMUX_KEYBOARD_SEEDS:-fresh}
export TNTMUX_KEYBOARD_SEED_COUNT=${TNTMUX_KEYBOARD_SEED_COUNT:-20000}
exec "$(dirname "$0")/run-host-test.sh" '*KeyboardModelTiersTest.adversarialSequencesKeepTheInvariants'
