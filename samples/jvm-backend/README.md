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

## The local workflow, step by step

The consumer below is an ordinary Gradle build that depends on the **published
coordinate** - never on `:kmpworker-jvm` as a project, never on an included or composite
build:

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm:4.0.0")
}
```

1. Publish the artifacts into the staging repository:

   ```sh
   ./gradlew verifyMavenStaging
   ```

   That writes `build/maven-central-staging` and fails if any expected artifact is missing.

2. Point a consumer at that repository. In this sample the repository is configured in
   `settings.gradle.kts` and can be overridden:

   ```sh
   ./gradlew -p samples/jvm-backend test \
       -PbackendVersion=4.0.0 \
       -PbackendRepository=/absolute/path/to/build/maven-central-staging
   ```

   The version is the `VERSION_NAME` of the repository; the default of the sample reads it
   from the root `gradle.properties`.

3. No signing key and no Maven Central publication are needed for this workflow: the
   staging directory is a plain local Maven repository, and the publishing tasks skip
   signing when no key is present.

The check that runs inside the consumer build (`verifyPublishedJvmVariant`) proves that
the *root* coordinate resolved to the JVM variant (`dev.brewkits:kmpworkmanager-jvm-jvm`)
through the redirect in the Gradle module metadata, that Core
(`dev.brewkits:kmpworkmanager-core-jvm`) came in transitively, and that no Android or
AndroidX artifact was pulled into a plain JVM consumer.

The same check runs from the root of the repository:

```sh
./gradlew verifyJvmBackendConsumer
```

It is part of `verifyMavenStaging`, so the full local publication verification covers the
consumer as well.

The test exercises the published backend through the public SPI: a one-time task runs in
the consumer's process, a periodic task runs immediately and keeps its schedule,
`runNow` executes a scheduled task without touching its schedule, a run-now asked for while a
recurring execution is in flight is queued behind it and produces exactly one more run
afterwards, an operating-system constraint is rejected as unsupported instead of being
ignored, and closing the backend leaves a caller-owned scope alive.

## Calendar recurrence

The backend can repeat a task at a wall-clock time. The rule, the time zone and the request
come from the published Core artifact, and the backend keeps the timer:

```kotlin
backend.enqueueRecurrence(
    BackendRecurrenceRequest(
        id = "nightly",
        rule = RecurrenceRule.Daily(3, 0),
        zone = TimeZone.of("Europe/Berlin"),
        workerKey = "SyncWorker"
    )
)
```

The consumer test `a recurring task is armed with the published recurrence contract` proves
that the contract resolves from Maven - the sample compiles against the published artifacts
only.

The consumer test `a recurring task is armed with the published recurrence contract` proves
that the contract resolves from Maven - the sample compiles against the published artifacts
only.

## Run now and execution outcomes

The published backend also exposes the portable run-now contract: a run-now starts a
registered task without touching its schedule, and the receipt names the execution that
satisfies the request.

```kotlin
val receipt = backend.runNow("sync-later")
val outcome = backend.awaitExecution(receipt.value.executionId!!)
```
