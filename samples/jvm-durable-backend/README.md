# Durable JVM backend sample

This standalone Kotlin/JVM project consumes the published
`dev.brewkits:kmpworkmanager-jvm-durable` coordinate and the published conformance suite
`dev.brewkits:kmpworkmanager-testing`. Its only library repository for `dev.brewkits` is the
Maven staging directory (override using `-PbackendRepository`). The version defaults to the
repository's `VERSION_NAME` (override using `-PbackendVersion`).

Run the following command from the repository root.

```sh
scripts/test-jvm-durable-backend-consumer.sh
```

This publishes Core, the JVM backend, the Room scheduler engine, the durable JVM backend and
the conformance suite into `build/maven-central-staging`, validates the POM and module metadata
of the durable artifact, then runs the sample's tests as a separate Gradle build. It needs a
JDK and requires neither an Android SDK nor Apple tooling.

The consumer owns its `RoomDatabase`: it declares the database with an application entity,
supplies the Room driver (`androidx.sqlite:sqlite-bundled`) and closes the database. The
backend never closes the database or deletes committed work. No JDBC/Xerial driver is needed.

## What the sample proves

- `a pending registration survives the restart of the consumer`: the registration is committed
  to the consumer's Room database before the receipt is returned; the consumer closes the
  backend and the database, reopens the database file and a second backend runs the pending
  work.
- `the published backend declares the capabilities it implements`: the published artifact
  declares `PERSISTENT_SCHEDULE` and `FOLLOW_UP_SCHEDULING` through the SPI.
- `DurableBackendConformanceTest`: the **published** conformance suite runs against the
  **published** durable backend, in the durable profile. The suite checks every capability the
  backend declares and reports the ones it does not advertise as skipped - never as a pass.
