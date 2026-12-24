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

This publishes Core, the JVM backend, the durable JVM backend and the conformance suite into
`build/maven-central-staging`, validates the POM and the module metadata of the durable
artifact, then runs the sample's tests as a separate Gradle build. It needs a JDK and requires
neither an Android SDK nor Apple tooling.

The consumer owns its database: the backend never closes the `DataSource` and never changes
the configuration of the pool it is given. The database is a SQLite file, and the JDBC driver
comes from Maven Central - the backend does not bring one.

## What the sample proves

- `a pending registration survives the restart of the consumer`: the registration is committed
  to the database of the consumer before the receipt is returned, and a second backend over the
  same database runs the work that was still pending when the first one was closed.
- `the published backend declares the capabilities it implements`: the published artifact
  declares `PERSISTENT_SCHEDULE`, and the consumer can read that declaration through the SPI.
- `DurableBackendConformanceTest`: the **published** conformance suite runs against the
  **published** durable backend, in the durable profile. The suite checks every capability the
  backend declares, reports the ones it does not advertise as skipped, and reports the ones it
  cannot check yet (the process death) as advertised but not covered - never as a pass.
