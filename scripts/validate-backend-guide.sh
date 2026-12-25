#!/usr/bin/env bash
#
# Validates docs/backend-developer-guide.md:
#
#   1. the nine required sections are present, in the required order;
#   2. every Kotlin code block is either an excerpt of a file in this repository (the lines
#      must really exist there) or is explicitly marked as a Gradle snippet / pseudocode;
#   3. every artifact coordinate the guide mentions is a coordinate this repository publishes;
#   4. every relative link of the guide resolves;
#   5. the claims the guide must not overstate are either absent or explicitly qualified.
#
# The guide is documentation of shipped behaviour; this script is what keeps it from drifting
# away from the code it describes.
set -euo pipefail
cd "$(dirname "$0")/.."

guide="docs/backend-developer-guide.md"

if [ ! -f "$guide" ]; then
    echo "Missing $guide" >&2
    exit 1
fi

python3 - "$guide" <<'PY'
import os
import re
import sys

guide = sys.argv[1]
text = open(guide, encoding="utf-8").read()
errors = []

# ── 1. the required sections, in the required order ────────────────────────────
required = [
    "Choose the artifact",
    "Understand the architecture",
    "Implement the smallest backend",
    "Understand result and capability semantics",
    "Lifecycle, concurrency and cancellation",
    "Persistence and recovery guarantees",
    "Recurrence and platform adapter boundaries",
    "Conformance and compatibility",
    "Troubleshooting",
]
positions = []
for title in required:
    match = re.search(r"^## \d+\. " + re.escape(title) + r"\s*$", text, re.M)
    if not match:
        errors.append("the guide has no section '" + title + "'")
        positions.append(-1)
    else:
        positions.append(match.start())
if all(p >= 0 for p in positions) and positions != sorted(positions):
    errors.append("the required sections are not in the required order")

# ── 2. the Kotlin code blocks ──────────────────────────────────────────────────
blocks = list(re.finditer(r"```kotlin\n(.*?)```", text, re.S))
if not blocks:
    errors.append("the guide has no Kotlin code block at all")

for match in blocks:
    block = match.group(1)
    # The caption is the last non-empty line before the block.
    before = text[:match.start()].rstrip("\n")
    caption = before.split("\n")[-1].strip()
    if "Gradle snippet" in caption or "Pseudocode" in caption or "pseudocode" in caption:
        continue
    paths = re.findall(r"`([^`]+)`", caption)
    source = None
    for path in paths:
        if os.path.isfile(path):
            source = path
            break
    if source is None:
        errors.append(
            "a Kotlin block is neither marked as a Gradle snippet/pseudocode nor linked to a "
            "source file: " + caption
        )
        continue
    original = open(source, encoding="utf-8").read()
    missing = []
    for line in block.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("//"):
            continue
        if stripped not in original:
            missing.append(stripped)
    if missing:
        errors.append(
            "the excerpt in the guide drifted from " + source + ": " + missing[0]
        )

# ── 3. the artifact coordinates ───────────────────────────────────────────────
published = {
    "kmpworkmanager-core",
    "kmpworkmanager-core-jvm",
    "kmpworkmanager",
    "kmpworkmanager-android",
    "kmpworkmanager-jvm",
    "kmpworkmanager-jvm-jvm",
    "kmpworkmanager-testing",
    "kmpworkmanager-http",
    "kmpworkmanager-http-android",
    "kmpworker-annotations",
    "kmpworker-ksp",
    "kmpworker-testing",
    "kmpworker-testing-android",
}
for coordinate in set(re.findall(r"(?:dev\.brewkits|com\.github\.gazon1\.kmpworkmanager):(kmpworkmanager[-\w]*|kmpworker[-\w]*)", text)):
    if coordinate not in published:
        errors.append("the guide mentions the unpublished coordinate " + coordinate)

# ── 4. the links ──────────────────────────────────────────────────────────────
base = os.path.dirname(guide)
for link in re.findall(r"\]\(([^)#]+)(?:#[^)]*)?\)", text):
    if link.startswith("http") or link.startswith("mailto:"):
        continue
    path = os.path.normpath(os.path.join(base, link))
    if not os.path.exists(path):
        errors.append("the guide links a missing file: " + link)

# ── 5. the claims that must not be overstated ─────────────────────────────────
forbidden = [
    (r"(?i)iOS is supported", "the guide must not claim iOS support"),
    (r"(?i)exactly[- ]once execution", "the guide must not promise exactly-once execution"),
    (r"(?i)survives? (?:a )?(?:process|reboot|crash)", "the guide must not promise process survival of an in-process backend"),
    (r"(?i)multi-process (?:is )?supported", "the guide must not claim multi-process support"),
]
for pattern, message in forbidden:
    for match in re.finditer(pattern, text):
        line = text[text.rfind("\n", 0, match.start()) + 1: text.find("\n", match.end())]
        if not re.search(r"(?i)\b(not|no|never|cannot|only|planned|not yet|without)\b", line):
            errors.append(message + ": " + line.strip())

if errors:
    print("The backend developer guide is out of date:")
    for error in errors:
        print(" - " + error)
    sys.exit(1)

print("The backend developer guide is consistent with the repository.")
PY

if [ "${1:-}" = "--check-only" ]; then
    echo "Skipping the executable example of the guide (--check-only)."
    exit 0
fi

echo "Validating the executable example of the guide..."

# The guide points at the standalone consumer as its executable example. The consumer runs
# the published conformance suite, so the guide cannot drift away from a working backend.
env -u ANDROID_HOME -u ANDROID_SDK_ROOT scripts/test-core-consumer.sh > /dev/null

echo "The backend developer guide and its executable example are in sync."
