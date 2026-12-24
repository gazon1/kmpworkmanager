#!/usr/bin/env bash
# Verifies one published JitPack version from a clean external Gradle consumer.
#
# Usage:
#   JITPACK_VERSION=v4.0.0 scripts/test-jitpack-consumer.sh
#
# The consumer project in samples/jitpack-consumer is a separate Gradle build. It resolves
# com.github.gazon1.kmpworkmanager artifacts exclusively from https://jitpack.io (see its
# settings.gradle.kts) - no local staging, Maven Local, project dependency or repository
# checkout is on its classpath - and compiles representative JVM and Android source sets.
set -euo pipefail
cd "$(dirname "$0")/.."

version="${1:-${JITPACK_VERSION:-}}"
if [ -z "$version" ]; then
    echo "usage: JITPACK_VERSION=<tag or commit> $0" >&2
    exit 1
fi

./gradlew -p samples/jitpack-consumer clean \
    :consumer-jvm:compileKotlin \
    :consumer-jvm:resolvedClasspath \
    :consumer-android:compileDebugKotlin \
    :consumer-android:resolvedClasspath \
    -PjitpackVersion="$version" \
    --refresh-dependencies --console=plain \
    -Dorg.gradle.internal.http.connectionTimeout=300000 \
    -Dorg.gradle.internal.http.socketTimeout=300000
