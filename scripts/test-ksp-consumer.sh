#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION_NAME:-$(sed -n 's/^VERSION_NAME=//p' gradle.properties)}"

# Publish everything the KSP consumer needs into the local staging repository:
# the Core SPI, the annotations, the KSP processor and the Android facade.
./gradlew :kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-annotations:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker-ksp:publishAllPublicationsToMavenCentralLocalRepository \
          :kmpworker:publishAllPublicationsToMavenCentralLocalRepository \
          -PVERSION_NAME="$version"

# The sample is a separate Gradle build: it resolves `dev.brewkits` exclusively from the
# staged repository, exactly like a real external consumer would.
./gradlew -p samples/ksp-consumer clean \
          :consumer-jvm:test :consumer-android:testDebugUnitTest \
          -PbackendVersion="$version" -PbackendRepository="$PWD/build/maven-central-staging"
