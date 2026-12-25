# KMP WorkManager backend conformance suite

The reusable, capability-aware conformance suite of the public Core/SPI contract. It is
published as `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing` and depends on
`com.github.gazon1.kmpworkmanager:kmpworkmanager-core` only - no Android facade, no internal Core declaration, no
friend path and no repository source path.

```kotlin
dependencies {
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:v4.1.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
```

```kotlin
class MyBackendConformanceTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = MyBackend(scope)
}
```

The test classes live in the published artifact, so the ordinary Gradle `test` task of a
consumer discovers them - no custom runner, no reflection, no test service.

## What it checks

- startup, startup failure and the cleanup of a partial start;
- the immutable capability declaration and the explicit `Unsupported` result;
- enqueue, duplicate enqueue, worker success, failure, retry and progress;
- cancellation before and while a worker runs;
- close, idempotent close, close racing with an operation, and the ownership of the caller scope;
- late callbacks after the close and the isolation of two independent runtimes;
- state observation, query, execution history and chains - each one gated by the capability
  it needs.

The suite is deterministic: it drives the backends with the virtual time of
`kotlinx-coroutines-test` and waits for explicit signals instead of sleeping.

## The durable profile

A backend whose registrations outlive the process cannot be checked by the in-process groups
alone: the guarantee "the work survives the restart" needs a second backend over the same
storage. Such a backend implements the durable seam of the suite:

```kotlin
class MyDurableConformanceTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = MyBackend(dataSource)

    override fun durableProfile(): DurableConformanceProfile = object : DurableConformanceProfile {
        override fun open(scope: CoroutineScope): PlatformBackend = MyBackend(dataSource)
        override fun reopen(scope: CoroutineScope): PlatformBackend = MyBackend(dataSource)
    }
}
```

The suite then closes the backend, opens a second one against the same storage and checks that
the pending work item runs. The run is reported in the **durable profile**: the coverage of a
group depends on it, so the guarantee an in-process backend cannot express is checked instead
of reported as *not covered*.

## The report

The suite prints a report and writes it into the JUnit XML:

```
KMP WorkManager backend conformance report
  backend: example.inline (Inline sample), implementation version: unknown
  declared capabilities (3): [IMMEDIATE_EXECUTION, ONE_TIME, TASK_CANCELLATION]
  groups: 16 passed, 0 failed, 22 skipped, 0 advertised but not covered
  PASSED one-time
  SKIPPED query - capability TASK_QUERY is not advertised by backend 'example.inline'
```

- **passed** - the group ran and the guarantee holds.
- **failed** - the group ran and the guarantee does not hold.
- **skipped** - the backend does not advertise the capability the group needs. The reason names
  the capability. A skip is never counted as a pass.
- **not covered** - the backend advertises a capability whose guarantee the suite cannot check
  yet (the durable capabilities). The report lists them, so an advertised-but-unchecked
  capability is visible instead of silently green.

The run **fails** when the backend advertises a capability whose group was skipped, failed or
never ran. That is what turns a missing implementation into a failure instead of a skip.

## The modules of this repository

| Module | Published artifact | What it is |
|---|---|---|
| `kmpworker-testing` | `kmpworkmanager-testing` | This suite. |
| `kmpworker-testing-android` | `kmpworker-testing`, `kmpworker-testing-android` | The legacy test double `FakeBackgroundTaskScheduler` of the old Android facade API. It is unrelated to this suite. |

The verification commands of the suite are:

```sh
./gradlew :kmpworker-testing:check
./gradlew :kmpworker-testing:apiCheck
```

The legacy test-double artifact is checked with `:kmpworker-testing-android:check` and
`:kmpworker-testing-android:apiCheck`.

The [backend developer guide](../docs/backend-developer-guide.md) describes the whole contract,
and [`samples/external-backend`](../samples/external-backend) is a standalone project that runs
this suite against its own backend.
