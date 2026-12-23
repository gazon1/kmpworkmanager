# External JVM backend sample

This standalone Kotlin/JVM project uses the published
`dev.brewkits:kmpworkmanager-core` coordinate. Its only library repository for
`dev.brewkits` is the Maven staging directory (override using `-PcoreRepository`).
The version defaults to the repository's `VERSION_NAME` (override using
`-PcoreVersion`).

Run the following command from the repository root.

```sh
scripts/test-core-consumer.sh
```

This publishes Core into `build/maven-central-staging`, validates the POM and
module metadata, then runs the sample's JVM test as a separate Gradle build.
It needs a JDK and requires neither Android SDK nor Apple tooling.

[InlineBackend](src/main/kotlin/example/backend/InlineBackend.kt) implements
`PlatformBackend` using public SPI v1 contracts with zero-delay one-time execution
and cancellation. The test verifies worker execution, progress, completion,
unsupported operations, cancellation and runtime close. This example backend
offers in-process execution.
