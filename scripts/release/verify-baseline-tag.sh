#!/usr/bin/env bash
# Verify that the migration baseline tag resolves to the exact pre-semantic-release 4.0.0 commit.
# Usage: scripts/release/verify-baseline-tag.sh <expected-commit-sha>
set -euo pipefail

expected_sha="${1:-}"
if [[ ! "$expected_sha" =~ ^[0-9a-fA-F]{40}$ ]]; then
    echo "::error::expected baseline commit must be a full 40-character SHA" >&2
    exit 2
fi

actual_sha=$(git rev-parse --verify "refs/tags/v4.0.0^{commit}" 2>/dev/null) || {
    echo "::error::the migration baseline tag v4.0.0 is missing; create it at $expected_sha as documented in docs/releasing.md" >&2
    exit 1
}

if [[ "$actual_sha" != "$expected_sha" ]]; then
    echo "::error::v4.0.0 resolves to $actual_sha, expected the migration baseline $expected_sha" >&2
    exit 1
fi

echo "Verified v4.0.0 baseline: $actual_sha"
