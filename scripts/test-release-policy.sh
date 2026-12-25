#!/usr/bin/env bash
# Verifies the semantic-release release policy: pinned toolchain, configuration, local plugins
# and an end-to-end semantic-release run against a temporary local Git remote (no network).
set -euo pipefail
cd "$(dirname "$0")/.."

if [ ! -d node_modules/semantic-release ]; then
    echo "release tooling is not installed - run 'npm ci' first" >&2
    exit 1
fi

node scripts/tests/test-release-policy.cjs
