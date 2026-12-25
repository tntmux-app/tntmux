#!/usr/bin/env bash
# Audit tracked workflows with the pinned linter.
set -euo pipefail
cd "$(dirname "$0")/../.."
environment=$(scripts/toolchain/install.py --env zizmor)
eval "$environment"
# No zizmor.yml may relax the audits: --no-config.
exec zizmor --offline --no-config --strict-collection .github/workflows
