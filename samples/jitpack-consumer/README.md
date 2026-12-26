# JitPack consumer sample

A standalone Gradle build that resolves the published KMP Work Manager coordinates from
[JitPack](https://jitpack.io/) - no local staging repository, Maven Local, project dependency
or checkout of this repository. It compiles real JVM and Android main/test source sets, runs
the JVM conformance-suite probe and the Android unit-test probe, and verifies all resolved
classpaths:

| Target | Verified configurations | Expected published variants |
|---|---|---|
| JVM | `compileClasspath`, `runtimeClasspath`, `testCompileClasspath`, `testRuntimeClasspath` | `kmpworkmanager-core-jvm`, `kmpworkmanager-jvm-jvm`, `kmpworkmanager-jvm-durable`, `kmpworkmanager-room-durable-jvm`, `kmpworkmanager-http-jvm`, `kmpworker-annotations-jvm`, `kmpworkmanager-testing`, `kmpworker-testing-jvm` |
| Android | `debugCompileClasspath`, `debugRuntimeClasspath`, `debugUnitTestCompileClasspath`, `debugUnitTestRuntimeClasspath` (external artifacts via a project-component-filtered artifact view) | `kmpworkmanager-android` (AAR), `kmpworkmanager-http-android` (AAR), `kmpworkmanager-core-jvm` (jar), `kmpworker-annotations-android` (AAR), `kmpworkmanager-testing` (jar), `kmpworker-testing-android` (AAR) |

The `verifyJitpackClasspaths` tasks also assert the exact requested version on every resolved
`com.github.gazon1.kmpworkmanager` module, check transitive dependencies, and reject Android
AARs on JVM classpaths.

Run it from the repository root against an immutable tag (or a commit for pre-release checks):

```sh
JITPACK_VERSION=vX.Y.Z scripts/test-jitpack-consumer.sh
```

Replace `vX.Y.Z` with an existing immutable release tag. The canonical entry point is
`scripts/test-jitpack-consumer.sh`; it also runs the existing `samples/ksp-consumer` against
JitPack (`-PbackendGroup=com.github.gazon1.kmpworkmanager -PbackendRepository=https://jitpack.io`)
to exercise real KSP processing for `kmpworker-annotations` + `kmpworker-ksp` on both JVM and
Android, so all ten documented coordinates are verified.

The same build can be copied out of the repository into any directory; it only needs the
JitPack repository and the `jitpackVersion` Gradle property.
