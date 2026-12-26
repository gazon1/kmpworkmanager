#!/usr/bin/env bash
# Verifies one published JitPack version from clean external Gradle consumers.
#
# Usage:
#   JITPACK_VERSION=v4.0.0 scripts/test-jitpack-consumer.sh
#
# Two standalone Gradle builds are used:
#   1. samples/jitpack-consumer resolves the documented com.github.gazon1.kmpworkmanager
#      coordinates exclusively from https://jitpack.io, compiles real JVM/Android main and
#      test sources, runs their tests, and verifies all resolved main/test classpaths,
#      variants (AAR/JVM jars), transitive dependencies and the single requested version.
#   2. samples/ksp-consumer (the existing KSP consumer) runs real KSP processing for the
#      published kmpworker-annotations and kmpworker-ksp artifacts on JVM and Android.
set -euo pipefail
cd "$(dirname "$0")/.."

version="${1:-${JITPACK_VERSION:-}}"
if [ -z "$version" ]; then
    echo "usage: JITPACK_VERSION=<tag or commit> $0" >&2
    exit 1
fi

gradle_timeout_args=(
    -Dorg.gradle.internal.http.connectionTimeout=300000
    -Dorg.gradle.internal.http.socketTimeout=300000
)

echo "JitPack consumer: verifying version $version"

./gradlew -p samples/jitpack-consumer clean \
    :consumer-jvm:compileKotlin \
    :consumer-jvm:compileTestKotlin \
    :consumer-jvm:test \
    :consumer-jvm:verifyJitpackClasspaths \
    :consumer-android:compileDebugKotlin \
    :consumer-android:compileDebugUnitTestKotlin \
    :consumer-android:testDebugUnitTest \
    :consumer-android:verifyJitpackClasspaths \
    -PjitpackVersion="$version" \
    --refresh-dependencies --console=plain "${gradle_timeout_args[@]}"

./gradlew -p samples/ksp-consumer clean \
    :consumer-jvm:test \
    :consumer-android:testDebugUnitTest \
    -PbackendVersion="$version" \
    -PbackendGroup=com.github.gazon1.kmpworkmanager \
    -PbackendRepository=https://jitpack.io \
    --refresh-dependencies --console=plain "${gradle_timeout_args[@]}"

echo "Verified all ten documented JitPack coordinates for $version: kmpworkmanager-core, kmpworkmanager, kmpworkmanager-jvm, kmpworkmanager-jvm-durable, kmpworkmanager-room-durable, kmpworkmanager-http, kmpworker-annotations, kmpworker-ksp, kmpworkmanager-testing, kmpworker-testing"
