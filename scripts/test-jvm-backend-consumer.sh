#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION_NAME:-$(sed -n 's/^VERSION_NAME=//p' gradle.properties)}"
./gradlew :kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository \
          verifyJvmBackendPublication -PVERSION_NAME="$version"
./gradlew -p samples/jvm-backend clean test verifyPublishedJvmVariant \
          -PbackendVersion="$version" -PbackendRepository="$PWD/build/maven-central-staging"
