# JVM backend sample

This standalone Kotlin/JVM project consumes the published
`dev.brewkits:kmpworkmanager-jvm` coordinate. Its only library repository for
`dev.brewkits` is the Maven staging directory (override using `-PbackendRepository`).
The version defaults to the repository's `VERSION_NAME` (override using
`-PbackendVersion`).

Run the following command from the repository root.

```sh
scripts/test-jvm-backend-consumer.sh
```

This publishes Core and the JVM backend into `build/maven-central-staging`, validates the
POM and module metadata, then runs the sample's JVM test as a separate Gradle build.
It needs a JDK and requires neither Android SDK nor Apple tooling.

The test exercises the published backend through the public SPI: a one-time task runs in
the consumer's process, a periodic task runs immediately and keeps its schedule,
`runNow` executes a scheduled task without touching its schedule, an operating-system
constraint is rejected as unsupported instead of being ignored, and closing the backend
leaves a caller-owned scope alive.
