#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION_NAME:-$(sed -n 's/^VERSION_NAME=//p' gradle.properties)}"
./gradlew :kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository \
    :kmpworker-testing:publishAllPublicationsToMavenCentralLocalRepository \
    verifyCorePublication -PVERSION_NAME="$version"
./gradlew -p samples/external-backend clean test -PcoreVersion="$version" -PcoreRepository="$PWD/build/maven-central-staging"
