#!/usr/bin/env bash
# Computes the version that a release publishes.
#
# Inputs (environment):
#   CURRENT_VERSION   - the version currently in gradle.properties (required)
#   BUMP_TYPE         - patch | minor | major (required when REQUESTED_VERSION is empty)
#   REQUESTED_VERSION - an explicit version; empty means "compute the bump"
#
# Output: the new version on stdout, and nothing else. On a policy violation: a
# diagnostic on stderr and a non-zero exit status.
#
# The rules this enforces:
#   * the format is strictly MAJOR.MINOR.PATCH - no empty component, no non-numeric
#     component, no leading zero and no trailing character;
#   * the first release after the 3.x line must be a major release (the Core split and
#     the iOS removal are breaking changes);
#   * a release must not be older than the current one - no downgrade;
#   * a version whose tag already exists must not be published again. gradle.properties
#     is prepared before a release happens, so "the current version" is allowed as an
#     explicit target (that is how 4.0.0 is cut) while a version that already carries a
#     release tag is refused.
#
# Everything is validated here, in one place, before the value reaches gradle.properties,
# the README coordinates, the changelog or the git tag. The workflow passes the inputs
# through the environment, so an unvalidated string is never spliced into shell code.
set -euo pipefail

CURRENT_VERSION="${CURRENT_VERSION:-}"
BUMP_TYPE="${BUMP_TYPE:-patch}"
REQUESTED_VERSION="${REQUESTED_VERSION:-}"

# The first release after the 3.x line has to be a major one: 4.0.0 removes the iOS
# targets and the public API surfaces that went with them.
MAJOR_RELEASE_FLOOR=4

die() {
    echo "release-version: $*" >&2
    exit 1
}

# Strictly MAJOR.MINOR.PATCH with no leading zeros.
is_strict_version() {
    [[ "$1" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
}

# Prints -1 when $1 is older than $2, 1 when it is newer and 0 when they are equal.
compare_versions() {
    local -a left right
    IFS='.' read -r -a left <<< "$1"
    IFS='.' read -r -a right <<< "$2"
    local index
    for index in 0 1 2; do
        if ((left[index] < right[index])); then
            echo -1
            return 0
        fi
        if ((left[index] > right[index])); then
            echo 1
            return 0
        fi
    done
    echo 0
}

[[ -n "$CURRENT_VERSION" ]] || die "CURRENT_VERSION is not set"
is_strict_version "$CURRENT_VERSION" || \
    die "the current version '$CURRENT_VERSION' is not a strict MAJOR.MINOR.PATCH version"

IFS='.' read -r CURRENT_MAJOR CURRENT_MINOR CURRENT_PATCH <<< "$CURRENT_VERSION"

if [[ -n "$REQUESTED_VERSION" ]]; then
    NEW="$REQUESTED_VERSION"
    is_strict_version "$NEW" || \
        die "'$NEW' is not a strict MAJOR.MINOR.PATCH version - refusing to release it"
    NEW_MAJOR="${NEW%%.*}"
    if ((CURRENT_MAJOR < MAJOR_RELEASE_FLOOR && NEW_MAJOR < MAJOR_RELEASE_FLOOR)); then
        die "the first release after the 3.x line must be a major release (>= $MAJOR_RELEASE_FLOOR.0.0), not '$NEW'"
    fi
    ORDER="$(compare_versions "$NEW" "$CURRENT_VERSION")"
    if ((ORDER < 0)); then
        die "'$NEW' is older than the current version '$CURRENT_VERSION' - a downgrade is not allowed"
    fi
else
    case "$BUMP_TYPE" in
        major) NEW="$((CURRENT_MAJOR + 1)).0.0" ;;
        minor) NEW="$CURRENT_MAJOR.$((CURRENT_MINOR + 1)).0" ;;
        patch) NEW="$CURRENT_MAJOR.$CURRENT_MINOR.$((CURRENT_PATCH + 1))" ;;
        *) die "unknown bump type '$BUMP_TYPE' - expected patch, minor or major" ;;
    esac
    if ((CURRENT_MAJOR < MAJOR_RELEASE_FLOOR)) && [[ "$BUMP_TYPE" != "major" ]]; then
        die "the first release after the 3.x line must be a major release, not a '$BUMP_TYPE' bump"
    fi
fi

is_strict_version "$NEW" || die "internal error: '$NEW' is not a strict MAJOR.MINOR.PATCH version"

# A tag that already exists means the version was published before. Publishing it again
# would overwrite a released artifact, so it is refused.
if git rev-parse --git-dir >/dev/null 2>&1; then
    if git rev-parse -q --verify "refs/tags/v$NEW" >/dev/null 2>&1; then
        die "the tag v$NEW already exists - that version was released already"
    fi
fi

echo "$NEW"
