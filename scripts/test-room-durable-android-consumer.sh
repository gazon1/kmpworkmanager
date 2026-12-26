#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION_NAME:-$(sed -n 's/^VERSION_NAME=//p' gradle.properties)}"
./gradlew :kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-room-durable:publishAllPublicationsToMavenCentralLocalRepository \
          -PVERSION_NAME="$version"
./gradlew -p samples/room-durable-android clean testDebugUnitTest \
          -PbackendVersion="$version" -PbackendRepository="$PWD/build/maven-central-staging"
