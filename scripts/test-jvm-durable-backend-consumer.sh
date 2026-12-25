#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION_NAME:-$(sed -n 's/^VERSION_NAME=//p' gradle.properties)}"
./gradlew :kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-room-durable:publishJvmPublicationToMavenCentralLocalRepository \
          :kmpworker-room-durable:publishKotlinMultiplatformPublicationToMavenCentralLocalRepository \
          :kmpworker-jvm-durable:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-testing:publishAllPublicationsToMavenCentralLocalRepository \
          verifyDurableBackendPublication -PVERSION_NAME="$version"
./gradlew -p samples/jvm-durable-backend clean test \
          -PbackendVersion="$version" -PbackendRepository="$PWD/build/maven-central-staging"
