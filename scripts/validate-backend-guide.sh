#!/usr/bin/env bash
#
# Validates docs/backend-developer-guide.md and docs/future-backends/ios-backend-guide.md:
#
#   1. the nine required sections are present, in the required order;
#   2. every Kotlin code block is either an excerpt of a file in this repository (the lines
#      must really exist there) or is explicitly marked as a Gradle snippet / pseudocode;
#   3. every artifact coordinate the guide mentions is a coordinate this repository publishes;
#   4. every relative link of the guide resolves;
#   5. the claims the guide must not overstate are either absent or explicitly qualified.
#
# And docs/future-backends/ios-backend-guide.md:
#
#   6. every Kotlin block is either an excerpt of a file in this repository or explicitly
#      marked as pseudocode - the iOS backend does not exist yet, so a sketch must say so;
#   7. the capability mapping table covers exactly the capabilities the Core declares;
#   8. every file the guide points at exists, and the guide never claims iOS support.
#
# The guides are documentation of shipped behaviour; this script is what keeps them from drifting
# away from the code they describe.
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

# ── the future iOS backend guide ─────────────────────────────────────────────
# The iOS guide describes a backend that does not exist yet, so its Kotlin blocks are
# sketches: they must either be marked as pseudocode or be excerpts of a real file. Its
# capability table has to cover exactly the capabilities the Core declares, and every file
# it points at has to exist - otherwise the guide drifts away from the SPI it documents.
ios_guide="docs/future-backends/ios-backend-guide.md"
core_models="kmpworker-core/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/backend/BackendModels.kt"

if [ ! -f "$ios_guide" ]; then
    echo "Missing $ios_guide" >&2
    exit 1
fi

python3 - "$ios_guide" "$core_models" <<'PY'
import os
import re
import sys

guide, core_models = sys.argv[1], sys.argv[2]
text = open(guide, encoding="utf-8").read()
errors = []

# ── 1. the Kotlin blocks ──────────────────────────────────────────────────────
for match in re.finditer(r"```kotlin\n(.*?)```", text, re.S):
    block = match.group(1)
    before = text[:match.start()].rstrip("\n")
    caption = before.split("\n")[-1].strip()
    if "Gradle snippet" in caption or "Pseudocode" in caption or "pseudocode" in caption:
        continue
    source = None
    for path in re.findall(r"`([^`]+)`", caption):
        if os.path.isfile(path):
            source = path
            break
    if source is None:
        errors.append(
            "a Kotlin block is neither marked as pseudocode nor linked to a source file: "
            + caption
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
        errors.append("the excerpt in the guide drifted from " + source + ": " + missing[0])

# ── 2. the capability table covers exactly the capabilities of the Core ───────
core = open(core_models, encoding="utf-8").read()
enum = re.search(r"enum class BackendCapability \{(.*?)\n\}", core, re.S)
section = re.search(r"^## 5\. .*?(?=^## )", text, re.S | re.M)
if enum is None:
    errors.append("the Core does not declare BackendCapability")
elif section is None:
    errors.append("the guide has no capability mapping section")
else:
    body = re.sub(r"/\*.*?\*/", "", enum.group(1), flags=re.S)
    body = re.sub(r"//.*", "", body)
    declared = set(re.findall(r"\b([A-Z][A-Z0-9_]*)\b", body))
    mapped = set(re.findall(r"^\| `([A-Z][A-Z0-9_]*)` \|", section.group(0), re.M))
    for capability in sorted(declared - mapped):
        errors.append("the capability table does not cover " + capability)
    for capability in sorted(mapped - declared):
        errors.append("the capability table names the unknown capability " + capability)

# ── 3. the referenced files exist ─────────────────────────────────────────────
for token in re.findall(r"`([^`\n]+)`", text):
    if "/" not in token or token.startswith(("http", "mailto:", "./")):
        continue
    if not token.startswith(("docs/", "scripts/", "samples/", "gradle/", ".github/", "kmpworker")):
        continue
    if not os.path.exists(token):
        errors.append("the guide references a missing file: " + token)

# ── 4. the guide must not claim iOS support ───────────────────────────────────
for pattern, message in [
    (r"(?i)iOS is supported", "the guide must not claim iOS support"),
    (r"(?i)iOS is a supported platform", "the guide must not claim iOS support"),
]:
    for match in re.finditer(pattern, text):
        line = text[text.rfind("\n", 0, match.start()) + 1: text.find("\n", match.end())]
        if not re.search(r"(?i)\b(not|no|never|cannot|only|planned|not yet|without)\b", line):
            errors.append(message + ": " + line.strip())

if errors:
    print("The future iOS backend guide is out of date:")
    for error in errors:
        print(" - " + error)
    sys.exit(1)

print("The future iOS backend guide is consistent with the repository.")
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
