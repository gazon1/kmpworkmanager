#!/usr/bin/env bash
# Regression tests for the release version calculation (scripts/release-version.sh).
#
# The release workflow turns this script's output into the version that lands in
# gradle.properties, the README coordinates, the changelog and the git tag, so every
# rule the script claims to enforce is asserted here.
set -euo pipefail
cd "$(dirname "$0")/.."

PASSED=0
FAILED=0

fail() {
    echo "FAIL - $*" >&2
    FAILED=$((FAILED + 1))
}

pass() {
    echo "ok   - $*"
    PASSED=$((PASSED + 1))
}

# The tests run outside of this repository on purpose: the script refuses a version whose
# tag already exists, and this repository's own tags would make the result depend on how
# the clone was fetched. The tag rule has its own test with a throw-away repository below.
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
RELEASE_VERSION_SCRIPT="$PWD/scripts/release-version.sh"

run_version() {
    local current="$1" bump="$2" requested="$3"
    ( cd "$WORK_DIR" && \
      CURRENT_VERSION="$current" BUMP_TYPE="$bump" REQUESTED_VERSION="$requested" \
      "$RELEASE_VERSION_SCRIPT" 2>&1 )
}

expect_version() {
    local name="$1" current="$2" bump="$3" requested="$4" expected="$5"
    local output status
    output="$(run_version "$current" "$bump" "$requested")" && status=0 || status=$?
    if ((status != 0)); then
        fail "$name - expected '$expected' but the script failed: $output"
        return
    fi
    if [[ "$output" != "$expected" ]]; then
        fail "$name - expected '$expected' but got '$output'"
        return
    fi
    pass "$name"
}

expect_rejected() {
    local name="$1" current="$2" bump="$3" requested="$4"
    local output status
    output="$(run_version "$current" "$bump" "$requested")" && status=0 || status=$?
    if ((status == 0)); then
        fail "$name - expected a rejection but the script accepted '$output'"
        return
    fi
    if [[ -z "$output" ]]; then
        fail "$name - the rejection has to explain itself on stderr"
        return
    fi
    pass "$name"
}

# ── The 3.x -> 4.x transition ────────────────────────────────────────────────────────────
expect_version "3.5.0 + explicit 4.0.0 releases 4.0.0" "3.5.0" "patch" "4.0.0" "4.0.0"
expect_rejected "3.5.0 + minor bump is refused (major release required)" "3.5.0" "minor" ""
expect_rejected "3.5.0 + patch bump is refused (major release required)" "3.5.0" "patch" ""
expect_version "3.5.0 + major bump releases 4.0.0" "3.5.0" "major" "" "4.0.0"
expect_rejected "3.5.0 + explicit 3.6.0 is refused" "3.5.0" "patch" "3.6.0"
expect_rejected "3.5.0 + explicit 3.5.1 is refused" "3.5.0" "patch" "3.5.1"

# ── Ordinary bumps on the 4.x line ───────────────────────────────────────────────────────
expect_version "4.0.0 + patch bump releases 4.0.1" "4.0.0" "patch" "" "4.0.1"
expect_version "4.0.0 + minor bump releases 4.1.0" "4.0.0" "minor" "" "4.1.0"
expect_version "4.0.0 + major bump releases 5.0.0" "4.0.0" "major" "" "5.0.0"
expect_version "4.1.2 + patch bump releases 4.1.3" "4.1.2" "patch" "" "4.1.3"
expect_version "4.1.2 + explicit 4.2.0 is accepted" "4.1.2" "patch" "4.2.0" "4.2.0"
expect_version "4.1.2 + explicit 5.0.0 is accepted" "4.1.2" "patch" "5.0.0" "5.0.0"

# ── Malformed versions ─────────────────────────────────────────────────────────────────
expect_rejected "a non-numeric version is refused" "4.0.0" "patch" "four.zero.zero"
expect_rejected "a two-component version is refused" "4.0.0" "patch" "4.0"
expect_rejected "a four-component version is refused" "4.0.0" "patch" "4.0.0.1"
expect_rejected "an empty component is refused" "4.0.0" "patch" "4..0"
expect_rejected "a trailing character is refused" "4.0.0" "patch" "4.0.0-SNAPSHOT"
expect_rejected "a leading zero is refused" "4.0.0" "patch" "04.0.0"
expect_rejected "a shell injection attempt is refused" "4.0.0" "patch" '4.0.0; rm -rf /'
expect_rejected "a command substitution attempt is refused" "4.0.0" "patch" '$(id).0.0'
expect_rejected "an unknown bump type is refused" "4.0.0" "sideways" ""
expect_rejected "a malformed current version is refused" "four.zero.zero" "patch" ""

# ── Downgrades and re-publishes ─────────────────────────────────────────────────────────
expect_rejected "a downgrade is refused" "4.1.0" "patch" "4.0.9"
expect_rejected "downgrading across the major line is refused" "4.0.0" "patch" "3.9.9"

# gradle.properties is prepared before the release happens, so the version it already
# carries may be released explicitly - that is how 4.0.0 is cut from a branch that
# already says VERSION_NAME=4.0.0.
expect_version "the prepared version may be released explicitly" "4.0.0" "patch" "4.0.0" "4.0.0"

# ── The already-released case (a real git tag) ──────────────────────────────────────────
TAG_REPO="$WORK_DIR/tag-repo"
mkdir -p "$TAG_REPO"
(
    cd "$TAG_REPO"
    git init -q .
    git config user.email "release@example.invalid"
    git config user.name "release test"
    git commit -q --allow-empty -m "empty"
    git tag v9.9.9
)
TAG_OUTPUT="$(cd "$TAG_REPO" && CURRENT_VERSION="4.0.0" BUMP_TYPE="patch" REQUESTED_VERSION="9.9.9" \
    "$RELEASE_VERSION_SCRIPT" 2>&1)" && TAG_STATUS=0 || TAG_STATUS=$?
if ((TAG_STATUS == 0)); then
    fail "a version whose tag already exists must be refused - got '$TAG_OUTPUT'"
else
    pass "a version whose tag already exists is refused"
fi

# The same rule for the version gradle.properties already carries: once the tag exists,
# that version was published and must not be published again.
REPO_OUTPUT="$(cd "$TAG_REPO" && CURRENT_VERSION="9.9.9" BUMP_TYPE="patch" REQUESTED_VERSION="9.9.9" \
    "$RELEASE_VERSION_SCRIPT" 2>&1)" && REPO_STATUS=0 || REPO_STATUS=$?
if ((REPO_STATUS == 0)); then
    fail "re-publishing the current version must be refused once its tag exists - got '$REPO_OUTPUT'"
else
    pass "re-publishing the current version is refused once its tag exists"
fi

echo ""
echo "passed: $PASSED, failed: $FAILED"
if ((FAILED > 0)); then
    exit 1
fi
