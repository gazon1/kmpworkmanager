# Migration guide: 3.5.0 -> 4.0.0

**4.0.0 is a breaking release.** It contains two independent breaking changes:

1. **The Core split** - the platform-neutral SPI and runtime moved into their own
   artifact, `kmpworker-core`.
2. **iOS support removal** - the published artifacts now target **Android and JVM
   (Desktop)** only.

---

## 1. The last iOS-compatible version

**3.5.0 is the last release that supports iOS.** If you ship an iOS app, stay on 3.5.0
until an independent iOS backend exists - see
[`future-backends/ios-backend-guide.md`](future-backends/ios-backend-guide.md)
for what such a backend would have to implement.

There is no in-place upgrade path for an iOS app: 4.0.0 does not publish Apple targets,
Apple frameworks or an iOS framework binary, and the iOS-specific API
(`IosWorker`, `IosWorkerFactory`, `IosBackgroundTaskHandler`, the BGTaskScheduler
registration helpers, the Darwin HTTP engine, the iOS background URLSession workers and
the iOS-only configuration surfaces) is gone.

### What was removed

| Removed | Replacement |
| --- | --- |
| `kmpworker` iOS targets (`iosX64`, `iosArm64`, `iosSimulatorArm64`) and the framework export | Nothing - iOS is no longer a supported platform |
| `IosWorker`, `IosWorkerFactory`, `IosWorkerFactoryGenerated` | The portable `Worker` / `WorkerFactory` SPI in `kmpworker-core` |
| `IosBackgroundTaskHandler`, the BGTaskScheduler registration helpers | A future backend would own this - see the future-backend guide |
| `IosBackgroundDownloadWorker`, `IosBackgroundUploadWorker` (Darwin background `URLSession`) | The portable `HttpDownloadWorker` / `ParallelHttpUploadWorker` in `kmpworker-http` |
| The Darwin Ktor engine and the iOS TLS-pinning implementation | The JVM engine in `kmpworker-http` (OkHttp) |
| `Constraints.exactAlarmIOSBehavior` | Nothing - exact-time behaviour follows the backend's capabilities |
| `FileCompressionConfig.allowIosUncompressedFallback` | Nothing - the flag only ever affected the removed iOS compression implementation and was already ignored everywhere else |
| `KmpWorkManager.initialize(appGroupIdentifier = ...)` | Nothing - App Group storage was iOS-only |
| `IosLiveActivityBridge` | Nothing - Live Activities were iOS-only |
| `iosMain` / `iosTest` source sets, the `iosApp/` Xcode project, `scripts/build-xcframework.sh` | The Compose Desktop sample (`composeApp`, `jvm()` target) |

### How to keep an iOS app

There are three realistic paths:

1. **Stay on 3.5.0** for the iOS target and migrate Android/JVM separately to 4.x.
   The artifacts are versioned together, so an app that has both an Android and an iOS
   target keeps the iOS part on 3.5.0 until an iOS backend exists.
2. **Write an independent iOS backend** against the published Core SPI, as a separate
   artifact. The guide in [`future-backends/ios-backend-guide.md`](future-backends/ios-backend-guide.md)
   describes the contract, the capability-mapping template and the production-readiness
   gate. The Core SPI is designed for exactly this.
3. **Move the work to a server side** (or to the Android target) if the task does not
   need to run on-device.

---

## 2. The Core split

`kmpworker-core` (`dev.brewkits:kmpworkmanager-core`) now carries the platform-neutral
SPI, the shared domain model and the runtime. The platform artifacts depend on it.

### Dependency changes

```kotlin
dependencies {
    // Android facade (includes Core transitively)
    implementation("dev.brewkits:kmpworkmanager:4.0.0")

    // Core SPI only - for a custom backend
    implementation("dev.brewkits:kmpworkmanager-core:4.0.0")

    // The in-process JVM Desktop backend
    implementation("dev.brewkits:kmpworkmanager-jvm:4.0.0")
}
```

### Removed API

* `Constraints.exactAlarmIOSBehavior` - remove the argument when creating or copying
  constraints. Exact-time scheduling is governed by the backend's capabilities.
* `BackendConfiguration.minFreeDiskSpaceBytes` - remove the argument when creating or
  copying the backend configuration. Storage policy belongs to the backend.
* `FileCompressionConfig.allowIosUncompressedFallback` - remove the argument when creating
  or copying a compression config. The flag only ever affected the removed iOS
  implementation and was ignored everywhere else.

Both settings were excluded from the portable Core API. The Android facade keeps its
existing initialization and scheduler APIs.

---

## 3. The JVM backend

`kmpworker-jvm` is a new, first-party backend that runs on a plain JVM (JDK 17+) with no
Android SDK and no Apple tooling.

**Its guarantees are in-process only.** It does not survive process death, it does not
use an OS scheduler, and it does not provide OS-managed background transfer. A JVM
application that needs durable scheduling must use the Android backend or its own
backend implementation.

```kotlin
val runtime = BackendRuntime.create(JvmBackend(), MyWorkerFactory())
val scheduler = runtime.scheduler
```

See [`jvm-backend.md`](jvm-backend.md) for the capability table and
[`samples/jvm-backend`](../samples/jvm-backend/README.md) for a runnable consumer.

---

## 4. The HTTP module on the JVM

`kmpworker-http` publishes a JVM variant with a supported Ktor engine. The common worker
semantics - streaming, checksum policies, cancellation, partial-file handling, error
mapping - are unchanged. The JVM engine does not claim OS-managed background transfer or
process-death survival.

---

## 4b. Run-now requests and execution observation

Two new operations on the platform-neutral SPI, with the same contract on Android and on
the JVM backend:

```kotlin
val outcome = scheduler.runNow("data-sync")
val executionId = (outcome as? RunNowOutcome.Started)?.executionId
val result = executionId?.let { scheduler.awaitExecution(it) }
```

* `runNow(id)` starts a registered task right now, without touching its schedule. A
  repeated request is coalesced into an immediate execution of the task - one that waits to
  start as well as one that already runs. A request during a running *scheduled* execution
  returns **Queued** with the ID of its one pending follow-up.
* `awaitExecution(executionId)` waits for the terminal outcome of one particular run.
  Several waiters share one answer, and an identity that was never issued answers with
  `ExecutionOutcome.Unknown` instead of waiting forever.

Nothing breaks for an existing application: both operations are new members with a
default that throws `UnsupportedBackendCapabilityException` on a backend that does not
implement them.

The new `ExistingPolicy.QUEUE_ONE_FOLLOW_UP` works the same way on both backends: an
enqueue request that collides with running work retains exactly one successor for it,
which starts only after the running execution has physically exited. A request that arrives
while that successor is pending is coalesced into it, and the payload of the request that
reserved it wins: a later request never merges its payload into the retained follow-up, and
the running execution's own input is never replaced. A request against a task that is armed
but not started is coalesced into the pending execution instead, and there the payload of the
first registration wins.

---

## 4c. The optional Koin integration

Koin is now supported - in its own artifact, so that no application without a DI
container acquires one:

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-koin:4.0.0")
}
```

```kotlin
val runtime = BackendRuntime.create(
    backend = backend,
    workerFactory = koinWorkerFactory(koin),
)
```

See [`koin-integration.md`](koin-integration.md).

---

## 5. The sample app

The Compose sample now has two targets:

* `androidApp` - the Android app, on the Android backend;
* `desktopApp` - the Compose Desktop app, on the JVM backend.

The Xcode project (`iosApp/`) and the framework build script were removed.

---

## 6. The version decision

**Why 4.0.0 and not 3.6.0?**

Removing a published platform target and a set of public API surfaces is a breaking
change for every consumer, and the target metadata of the published artifacts changes
too. Under semantic versioning, that is a major release. The release workflow enforces
this: the first release after the 3.x line must be created with `bump_type=major`.

The Core split itself is also breaking (two public API surfaces removed, artifacts
restructured), so the two changes ship together in the same major version.

---

## 7. Verification

The supported matrix is verified on Linux:

```sh
./gradlew :kmpworker-core:check :kmpworker:check :kmpworker-http:check \
          :kmpworker-testing:check :kmpworker-jvm:check \
          :kmpworker-annotations:check :kmpworker-ksp:test \
          :composeApp:compileKotlinJvm :composeApp:compileDebugKotlinAndroid \
          verifySupportedPlatforms apiCheck
```

`verifySupportedPlatforms` runs the platform boundary guard: it fails the build when an
Apple or Kotlin/Native dependency leaks into the supported artifacts, when a JVM classpath
resolves an Android artifact or the Android facade, or when the desktop sample resolves the
Android engine. Every published artifact of the matrix - Core, the Android facade, the JVM
backend, the HTTP workers, the annotations, the KSP processor, the test doubles and the
desktop sample - has its resolved runtime classpath checked. The guard carries its own
negative and positive regression fixtures.

---

## 8. Where to go next

* [`future-backends/ios-backend-guide.md`](future-backends/ios-backend-guide.md) -
  how an iOS backend would integrate with the Core SPI.
* [`ARCHITECTURE.md`](ARCHITECTURE.md) - the module layout after the split.
* [`jvm-backend.md`](jvm-backend.md) - the JVM backend and its capabilities.
* [`koin-integration.md`](koin-integration.md) - the optional Koin adapter.
* [`../CHANGELOG.md`](../CHANGELOG.md) - the full release history.
