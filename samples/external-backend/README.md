# External JVM backend sample (third-party `PlatformBackend`)

This is a **standalone Kotlin/JVM Gradle project**. It is not part of the library build:
it has its own `settings.gradle.kts`, its own `build.gradle.kts` and its own sources, and it
resolves the library only from published Maven coordinates. There is no `project(":...")`
dependency, no included build, no source directory of the library repository, no friend path and
no internal visibility - only the public API of the published artifacts.

It is the canonical example for backend authors: a minimal third-party backend, consumer-owned
behavioural tests, and the published conformance suite from issue #10.

## Prerequisites

- Linux (or macOS) and a JDK 17 toolchain. The build declares `jvmToolchain(17)` and a real
  `jvm()` target - the sample is compiled and tested, not merely declared.
- **No Android SDK, no Xcode, no Kotlin/Native, no Android or Apple Gradle plugin.**
  The consumer jobs in CI run with `ANDROID_HOME` and `ANDROID_SDK_ROOT` unset to prove it.
- Network access to Maven Central for the Kotlin/JUnit/coroutines artifacts of the sample
  itself. The `dev.brewkits` artifacts come from the local staging repository.

## Artifacts it consumes

| Coordinate | Scope | What it is |
| --- | --- | --- |
| `dev.brewkits:kmpworkmanager-core:<version>` | `implementation` | The public Core/SPI: `PlatformBackend`, `BackendOperations`, the domain models, `BackendRuntime`. |
| `dev.brewkits:kmpworkmanager-testing:<version>` | `testImplementation` | The reusable, capability-aware backend conformance suite (issue #10). |

The version is the repository's `VERSION_NAME` by default and can be overridden with
`-PcoreVersion=<version>`.

## How staging works

The sample resolves `dev.brewkits` **exclusively** from a local Maven repository - never from
Maven Central and never from a developer's `~/.m2` cache:

```kotlin
// samples/external-backend/settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = uri(providers.gradleProperty("coreRepository")
                        .getOrElse("../../build/maven-central-staging"))
                }
            }
            filter { includeGroup("dev.brewkits") }
        }
        mavenCentral()
    }
}
```

`exclusiveContent` makes the staging repository the *only* source of `dev.brewkits`, so a stale
artifact in a local cache can never satisfy the dependency.

## Commands

From the repository root, the canonical script stages the artifacts and runs the sample:

```sh
env -u ANDROID_HOME -u ANDROID_SDK_ROOT scripts/test-core-consumer.sh
```

The script publishes Core and the conformance suite into `build/maven-central-staging`,
validates the Core publication, and then runs the sample's own Gradle build:

```sh
./gradlew -p samples/external-backend clean test \
    -PcoreVersion="$version" \
    -PcoreRepository="$PWD/build/maven-central-staging"
```

After staging, the consumer is independently executable - this is the same command without the
staging step:

```sh
./gradlew -p samples/external-backend clean test \
    -PcoreVersion="$(sed -n 's/^VERSION_NAME=//p' gradle.properties)" \
    -PcoreRepository="$PWD/build/maven-central-staging"
```

## What the sample backend does

[InlineBackend](src/main/kotlin/example/backend/InlineBackend.kt) implements the public
`PlatformBackend` contract and nothing else:

- **Declared capabilities:** `ONE_TIME` (guaranteed), `IMMEDIATE_EXECUTION` and
  `TASK_CANCELLATION` (best effort). The declaration is truthful - the conformance suite proves it.
- **Supported operations:** `enqueue` (one-time trigger, with or without an initial delay),
  `runNow(id)` for a task that was already registered and `cancel(id)` for a task that has not run
  yet.
- **The run-now contract:** the sample keeps the whole contract of `BackendOperations.runNow`, not a
  weaker half of it. An unknown task is refused with `Rejected(UNKNOWN_TASK)`; a task whose scheduled run
  is still waiting for its trigger drops that run and starts the work at once (`STARTED`); a request
  that arrives while an **immediate** execution is running is coalesced into that execution
  (`COALESCED`, with the identity of the running execution); a request that arrives while a **scheduled**
  execution is running reserves the one pending follow-up of the task (`QUEUED`), and every further
  request joins that follow-up and gets the same identity. The follow-up starts only after the worker of the
  running execution has physically exited, so two executions of one task never run at the same time.
- **Intentionally unsupported:** every other trigger (periodic, exact, windowed, content URI),
  chains, tags, deadlines, query, state observation, execution history, cancellation by tag or by
  worker key. Each of them returns an explicit `BackendResult.Unsupported` naming the missing
  capability - never a silent success.
- **Ownership:** the backend owns a `SupervisorJob` that is a child of the caller's scope when one
  is handed in. Closing the backend cancels only its own job; a caller-owned scope stays alive.
- **Lifecycle and scheduling:** the readiness check of an operation and the acceptance of that
  operation are one atomic step, so a close either refuses the operation
  (`Rejected(BACKEND_NOT_READY)`) or the operation is really accepted - a `STARTED` receipt always
  names an execution the backend accepted. A backend whose caller scope was cancelled is not
  ready any more: it refuses new work instead of handing out receipts for work that will never
  run. Every registration carries a generation: a scheduled run of a replaced registration finds
  the newer registration and returns without running anything, and the completion of an older
  execution never touches the state of a newer one. An execution belongs to the generation it
  was started for, so a `runNow` of the current registration is never coalesced into or queued
  behind the execution of an older one - it is refused with `Rejected(INVALID_REQUEST)` and it
  reserves no follow-up. A cancellation request is not the proof that the worker exited: it
  invalidates the registration (a later `runNow` of that task does not know it any more), but the
  slot of the task stays busy until the worker has physically exited, so two executions of one
  task never run at the same time and a follow-up starts only after the previous worker exited.
- **Durability:** none. The sample is in-process only: a task does not survive the process. The
  durable JVM profile does not exist yet and is deliberately not simulated here.

## Tests in this project

| File | Owner | What it covers |
| --- | --- | --- |
| [InlineBackendTest.kt](src/test/kotlin/example/backend/InlineBackendTest.kt) | the consumer | Enqueue and worker execution, result visibility, cancellation before and while running, explicit unsupported results, startup failure, close idempotency and caller-scope ownership, worker progress. |
| [InlineBackendConformanceTest.kt](src/test/kotlin/example/backend/InlineBackendConformanceTest.kt) | the consumer | Runs the **published** conformance suite against `InlineBackend`. The consumer writes a subclass and nothing else; the test classes come from `dev.brewkits:kmpworkmanager-testing`. |
| [InlineBackendRunNowTest.kt](src/test/kotlin/example/backend/InlineBackendRunNowTest.kt) | the consumer | The run-now contract of the SPI, driven through the public operations of the runtime: an unknown task, a pending schedule that is replaced by an immediate start, the coalescing into a running immediate execution, the one reserved follow-up of a running scheduled execution, the follow-up that starts only after the running worker exited, the follow-up of a cancelled task, and the concurrent run-nows that share one execution. Every wait is a signal of the worker, never a delay. |
| [InlineBackendLifecycleTest.kt](src/test/kotlin/example/backend/InlineBackendLifecycleTest.kt) | the consumer | The lifecycle and the scheduling races of the backend: the operations that arrive after a close and the operations that race it, the consistency of a backend whose close won the race, a replaced registration that must never run its request, a registration that replaces a running task whose worker ignores the cancellation, a cancelled task that keeps its slot until its worker exited, a `runNow` that must not join the execution of an older registration, a backend whose caller scope was cancelled and an execution that is cancelled before it starts. Every wait is a signal of the worker or of the run itself - the virtual time of the test scheduler, never a delay. |

The conformance report prints the backend identity, the declared capability set and one line per
test group: passed, failed, skipped (with the capability that is missing) or not covered. A
group that needs a capability the backend does not advertise is *skipped with a reason*, never
counted as a pass.

## Which APIs are public extension points

- `dev.brewkits.kmpworkmanager.backend.PlatformBackend` - the backend contract to implement.
- `dev.brewkits.kmpworkmanager.backend.BackendOperations` - the operations a backend may support.
- `dev.brewkits.kmpworkmanager.backend.BackendContext` / `BackendExecutionHost` - how the runtime
  hands the backend the way to execute a registered worker.
- `dev.brewkits.kmpworkmanager.backend.BackendDescriptor` / `BackendCapabilities` /
  `CapabilitySupport` - the identity and the capability declaration.
- `dev.brewkits.kmpworkmanager.backend.BackendRuntime` - the runtime that owns a backend instance,
  starts it, routes operations to it and closes it.
- `dev.brewkits.kmpworkmanager.background.domain.WorkerFactory` / `Worker` / `WorkerResult` - how
  a backend dispatches work.

Everything else in the repository (`kmpworker`, the Android backend, the internals of Core) is
**not** an extension point and is not reachable from this project.

## Durable profile

There is no durable profile yet. The opt-in durable JVM backend (a persistent, restartable
scheduler with its own conformance contract) is not released, and this sample deliberately does
not emulate it - a database, a child process or a fake "crash" would not prove anything. When the
durable backend ships, it gets a separate opt-in profile that resolves only
`kmpworkmanager-core`, `kmpworkmanager-jvm` and the documented JDBC driver, owns its SQLite file,
and kills a child JVM at controlled crash points.
