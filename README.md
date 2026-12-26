<div align="center">

<img src="assets/logo.svg" height="160" alt="KMP WorkManager" />

# KMP WorkManager

[![JitPack](https://jitpack.io/v/gazon1/kmpworkmanager.svg)](https://jitpack.io/#gazon1/kmpworkmanager)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1.21-7C3AED?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![CI](https://github.com/gazon1/kmpworkmanager/actions/workflows/build.yml/badge.svg)](https://github.com/gazon1/kmpworkmanager/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue)](LICENSE)

**Background task scheduling for Android and JVM Desktop.**

</div>

---

## Installation

KMP WorkManager is published through [JitPack](https://jitpack.io/) from its immutable
`vX.Y.Z` Git tags. Add the JitPack repository and use the coordinates below
(the module list and the current release tag are also documented in
[docs/releasing.md](docs/releasing.md)).

```kotlin
// settings.gradle.kts
repositories {
    mavenCentral()
    google()
    maven { url = uri("https://jitpack.io") }
}
```

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.1.0") // JVM Desktop backend (includes Core)
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v4.1.0") // Core only, for a custom backend
}
```

Android and JVM Desktop are the supported first-party platforms. The Android artifact
includes the existing WorkManager/AlarmManager implementation. JVM Desktop uses the new
[Core SPI and runtime](kmpworker-core/README.md) together with the official
[JVM backend](kmpworker-jvm/README.md); independent backends can implement the same SPI
themselves.

> **iOS support was removed in 4.0.0.** The last iOS-compatible release is **3.5.0**. See the
> [4.0.0 migration guide](docs/MIGRATION_V4.0.0.md) for what was removed and how to migrate.

The **durable** JVM backend is a separate, opt-in artifact: it persists its registrations in a
database the caller owns and reconciles them when the application starts again.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v5.0.0") // Durable JVM backend (Room)
    // The consumer owns the RoomDatabase and supplies the Room driver:
    implementation("androidx.room3:room3-runtime:3.0.3")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
}
```

> **Optional: Koin.** Koin is *not* a dependency of this library. It lives in its own
> artifact, which is only pulled in when an application asks for it:
>
> ```kotlin
> dependencies {
>     implementation("dev.brewkits:kmpworkmanager-koin:4.0.0") // Optional Koin integration
> }
> ```
>
> See [the Koin integration guide](docs/koin-integration.md).

```kotlin
// build.gradle.kts
androidMain.dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.1.0")          // Android engine (includes Core)
    // Optional — only if you use the built-in HTTP workers (Http*/ParallelHttp*).
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:v4.1.0")     // Ktor 3 HTTP workers
}
```

> **Ktor 3 required only for `kmpworkmanager-http` (since v3.0.0).** The core artifact no
> longer depends on Ktor at all. The HTTP workers live in `kmpworkmanager-http`, which needs
> **Ktor 3.1.x**. Because Ktor 2 and Ktor 3 share the same Maven coordinates and are
> binary-incompatible, an app still on Ktor 2 cannot mix them — if your project is not yet on
> Ktor 3, pin the last Ktor 2-compatible release (`2.5.1`) until you migrate. See
> [`docs/MIGRATION_V3.0.0.md`](docs/MIGRATION_V3.0.0.md).

<details>
<summary><b>Android setup</b></summary>

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(
            context = this,
            workerFactory = AppWorkerFactory() // Must implement AndroidWorkerFactory
        )
    }
}
```

</details>

<details>
<summary><b>JVM Desktop setup</b></summary>

```kotlin
// The JVM backend is in-process: it schedules work on the JVM's own executor.
// It does NOT survive process death - use the Android backend when you need
// OS-managed, durable scheduling.
val runtime = BackendRuntime.create(JvmBackend(), MyWorkerFactory())
val scheduler = runtime.scheduler
```

Full setup: [docs/jvm-backend.md](docs/jvm-backend.md)

</details>

---

## Migration to 4.0.0 (Core split + iOS removal)

The extraction of Core includes a **breaking source and binary API change** for the
following public constructor parameters and properties.

- `Constraints.exactAlarmIOSBehavior` — remove this argument when creating or copying
  constraints. Exact-time scheduling is governed by the backend's capabilities.
- `BackendConfiguration.minFreeDiskSpaceBytes` — remove this argument when creating
  or copying the backend configuration. Storage policy belongs to the backend.

Both settings are excluded from the portable Core API. The Android facade retains
its existing initialization and scheduler APIs. Recompile consumers against the
new artifacts and update any calls to the affected constructors and properties.

**iOS support was removed in the same release.** The published artifacts now target
**Android and JVM (Desktop)** only. The last iOS-compatible release is **3.5.0**.

This migration requires a **major release** (target removal and public API removal are
breaking changes). The repository's current `VERSION_NAME=4.0.0` is that major version.

Full details, including the replacement path for iOS users, are in the
[4.0.0 migration guide](docs/MIGRATION_V4.0.0.md).

## Quick start

### Schedule a task

```kotlin
// One-time — runs as soon as constraints are met
scheduler.enqueue(
    id              = "nightly-sync",
    trigger         = TaskTrigger.OneTime(initialDelayMs = 0),
    workerClassName = "SyncWorker",
    constraints     = Constraints(requiresNetwork = true)
)

// Periodic — every 15 minutes
scheduler.enqueue(
    id              = "heartbeat",
    trigger         = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
    workerClassName = "SyncWorker"
)
```

### Define a worker

You can implement background logic in your `commonMain` code, but KMP WorkManager expects platform-specific factory registration. We recommend using `kmpworker-ksp` to auto-generate this boilerplate.

```kotlin
// commonMain — shared logic
class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val items = api.fetchPendingItems()
        database.upsert(items)
        return WorkerResult.Success("Synced ${items.size} items")
    }
}
```

```kotlin
// androidMain
import dev.brewkits.kmpworkmanager.annotations.Worker

@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}

// jvmMain / commonMain - a portable worker, usable by the JVM backend too
import dev.brewkits.kmpworkmanager.annotations.Worker

@Worker(name = "SyncWorker")
class SyncWorkerPortable : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}
```

The `name` argument **must match** the `workerClassName` you pass to `scheduler.enqueue(...)` (`"SyncWorker"` above). Set it explicitly so ProGuard/R8 rename of the wrapper class doesn't break factory lookup.

*Note: With KSP, use `AndroidWorkerFactoryGenerated()` (Android facade) and/or
`WorkerFactoryGenerated()` (portable Core factory, used by the JVM backend) in your
DI/initialization. Otherwise, implement `AndroidWorkerFactory` / `WorkerFactory` yourself.*

### Chain tasks

```kotlin
// Multi-step workflows that survive process death on Android.
// If step 47 of 100 was running when the process was killed,
// the next run resumes at step 47, not step 0.
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("ValidateWorker"))
    .then(TaskRequest("TranscodeWorker"))
    .then(TaskRequest("UploadWorker", inputJson = """{"bucket":"processed"}"""))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()
```

### Pass data between chain steps

Set `mergeOutputFromPreviousStep = true` and a step receives the previous step's
`WorkerResult.Success.data` merged into its own `inputJson` — no external store needed.
On a key collision the previous step's value wins, matching WorkManager's default
`OverwritingInputMerger`. Both platforms behave identically.

```kotlin
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    // DownloadWorker returns Success(data = {"filePath": "/tmp/x.zip"})
    .then(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true))  // sees filePath
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))    // sees filePath
    .enqueue()
```

### Cancel a group of tasks

Tags are business-context labels, independent of worker class — one call cancels a mixed
set of workers. Works for standalone tasks and chain steps alike.

```kotlin
scheduler.enqueue(
    id = "sync-profile",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "SyncWorker",
    tags = setOf("user-123"),
)
scheduler.beginWith(TaskRequest("UploadWorker", tags = setOf("user-123"))).enqueue()

// Cancels both, whatever worker they use:
scheduler.cancelByTag("user-123")

// Or cancel every task of one worker type:
scheduler.cancelByWorkerClass("SyncWorker")
```

> `cancelByTag` does not cover `TaskTrigger.Exact` on Android — exact alarms run through
> `AlarmManager`, which is not tag-indexed. Cancel those by id.

### Skip work that has gone stale

`deadlineMs` marks the point after which running the task is worse than not running it.
A task that has not started by then is skipped (recorded as `ExecutionStatus.SKIPPED`)
and never retried — retrying cannot un-miss a deadline. A skipped step does not abort the
rest of its chain.

```kotlin
scheduler.enqueue(
    id = "pre-flight-sync",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "SyncWorker",
    deadlineMs = departureTimeMs,  // pointless to sync after the flight leaves
)
```

`TaskTrigger.Windowed(earliest, latest)` is honoured as a deadline at execution time:
a step that starts after `latest` is skipped instead of running late.

---

## Why KMP WorkManager?

The Android facade provides WorkManager and AlarmManager integration with the
shared worker contracts, chains, cancellation, execution history and progress flows.
Core exposes the capability-checked SPI to independent JVM backends.

### Android vs JVM backend

The two supported backends have very different guarantees, and the difference is
deliberate rather than accidental.

| | Android | JVM (Desktop) |
|---|---------|---------------|
| Scheduling | OS-managed via WorkManager / AlarmManager | In-process, on the JVM's own executor |
| Survives process death | Yes | **No** |
| Survives device reboot | Yes (boot restore) | Not applicable |
| Exact timing | Yes (AlarmManager, subject to OS policy) | Best effort - a busy JVM delays the task |
| Chains | WorkContinuation, step-level persistence | In-process chain, no crash recovery |
| Constraints | WorkManager constraints, enforced by the OS | Only the capabilities the backend advertises |

The JVM backend is a **desktop** backend: it is the right choice for a JVM application
that wants background work while the process is alive (a sync, a report, a poll), and the
wrong choice for anything that must survive a restart.

---

## Triggers

Core validates feature support using each backend's capabilities and returns
explicit unsupported results. The built-in Android backend offers WorkManager and
AlarmManager triggers, subject to their respective constraints and OS policies.

| Trigger | Required SPI capability |
|---------|-------------------------|
| `OneTime(delayMs)` | `ONE_TIME` |
| `Periodic(intervalMs)` | `PERIODIC` |
| `Exact(epochMs)` | `EXACT_TIME` |
| `Windowed(earliest, latest)` | `WINDOWED` |
| `ContentUri(uri)` | `CONTENT_URI` |

### Trigger mapping per backend

| Trigger | Android | JVM (Desktop) |
|---------|---------|---------------|
| `OneTime(delayMs)` | WorkManager | In-process delay |
| `Periodic(intervalMs)` | WorkManager | In-process periodic timer |
| `Exact(epochMs)` | AlarmManager (exact-alarm policy applies) | Best effort |
| `Windowed(earliest, latest)` | WorkManager with delay | In-process window |
| `ContentUri(uri)` | WorkManager ContentUriTrigger | Unsupported |

```text
A trigger the active backend does not advertise is rejected with an explicit
"unsupported" result - never with a silent success.
```



## What's new in 4.0.0

**The Core split.** The platform-neutral SPI and runtime moved into their own artifact,
`kmpworker-core`, and the platform implementations depend on it instead of the other way
round. Independent backends implement the same SPI - see
[the SPI decision record](docs/decisions/2026-12-23-platform-backend-spi.md).

**iOS support removed.** The published artifacts target **Android and JVM (Desktop)** only.
The last iOS-compatible release is **3.5.0**; the removal is a breaking, major-version
change and is documented in the [4.0.0 migration guide](docs/MIGRATION_V4.0.0.md). A future
iOS integration would be an independent backend built on the published Core SPI - see
[the future iOS backend guide](docs/future-backends/ios-backend-guide.md).

**A first-party JVM backend.** `kmpworker-jvm` ships an in-process JVM backend that runs
without an Android SDK and without Apple tooling. It is documented as
[in-process only](docs/jvm-backend.md) - it does not claim OS-managed background transfer
or process-death survival.

**A durable JVM backend.** `kmpworker-jvm-durable` is the opt-in counterpart: it keeps
registrations in a caller-owned **RoomDatabase** through the cross-platform Room Scheduler
Engine (`kmpworker-room-durable`, Android + JVM Desktop), so a schedule survives the process.
It is **at-least-once, never exactly-once**, supports **one engine owner per database**, and
does not claim OS boot recovery. Existing 4.x db-scheduler databases are migrated through the
compatibility migration. See [the durable JVM backend](docs/jvm-durable-backend.md),
[ADR-005](docs/decisions/2026-12-25-room-scheduler-engine.md) and the
[room engine implementation report](docs/decisions/2026-12-25-room-engine-implementation.md).

**Compose Desktop sample.** The sample app now has a `jvm()` target that runs against the
JVM backend, next to the existing Android app target.

**HTTP workers on the JVM.** `kmpworker-http` publishes a JVM variant with a supported
Ktor engine; the common worker semantics (streaming, checksums, cancellation, partial-file
policy) are unchanged.

**Run-now requests and execution observation.** `runNow()` starts a registered task
right now - without touching its schedule - and `awaitExecution()` waits for the outcome of
one particular run of it. The contract is the same on Android and on the JVM backend: a
request during any running execution shares the one pending follow-up of the task.
The follow-up starts after the running execution exits. See the
[API reference](docs/api-reference.md#run-now-requests-and-execution-observation-v400).

**An optional Koin integration.** `kmpworkmanager-koin` resolves workers from a Koin
instance you pass in - no global container, no DI framework in Core. See the
[Koin integration guide](docs/koin-integration.md).

**A platform boundary guard.** `./gradlew verifySupportedPlatforms` fails the build when an
Apple or Kotlin/Native dependency leaks into the supported artifacts. It inspects the
resolved runtime classpath of every published artifact of the matrix - Core, the Android
facade, the JVM backend, the HTTP workers, the annotations, the KSP processor, the test
doubles and the desktop sample - so a JVM classpath that pulls in AndroidX or the Android
facade fails the build too. The guard carries its own negative and positive regression
fixtures.

## Previous releases

See the [changelog](CHANGELOG.md) for the full history, and the per-version upgrade guides:
[v3.5.0](docs/MIGRATION_V3.5.0.md) · [v3.3.0](docs/MIGRATION_V3.3.0.md) · [v3.2.0](docs/MIGRATION_V3.2.0.md) · [v3.1.0](docs/MIGRATION_V3.1.0.md) · [v3.0.0](docs/MIGRATION_V3.0.0.md) · [v2.5.0](docs/MIGRATION_V2.5.0.md) · [v2.4.0](docs/MIGRATION_V2.4.0.md).

---

## Built-in workers

| Worker | Status | Notes |
|--------|--------|-------|
| `HttpRequestWorker` | Stable | One-shot HTTP with configurable method, headers, body. SSRF-validated. Optional `HmacSigningConfig` (HMAC-SHA256 request signing, GitHub-webhook-style prefix support) and `TokenRefreshConfig` (auto-refresh + one-shot retry on `401`, dot-notation token extraction from the refresh response). |
| `HttpDownloadWorker` | Stable (v2.5+) | Resumable download via HTTP `Range`. `<savePath>.partial` survives process kill; a process kill resumes from last byte. Supports SHA-256/SHA-1/SHA-512/MD5 checksum verification and `DuplicatePolicy` (overwrite / skip / rename). |
| `ParallelHttpDownloadWorker` | Stable | Splits a single file into N (1..16, default 4) HTTP `Range` chunks downloaded concurrently with per-chunk `.partN` resume. Automatic sequential fallback when the server does not advertise `Accept-Ranges: bytes`. Same checksum verification surface as `HttpDownloadWorker`. |
| `HttpUploadWorker` | ⚠️ Experimental | Streaming multipart upload. No resumable / chunked upload yet (see `ParallelHttpUploadWorker` for multi-file uploads). |
| `ParallelHttpUploadWorker` | Stable | One POST per file with per-host `maxConcurrent` limit (1..16, default 3) and per-file retry on 5xx / network errors (`maxRetries` 0..5). Per-file outcomes exposed via `WorkerResult.Success.data.fileResults`. |
| `HttpSyncWorker` | Stable | Fetch-and-persist data sync. |
| `FileCompressionWorker` | Stable (Android facade) | Produces a real PKZIP archive (DEFLATE) using `java.util.zip`. Supports low/medium/high compression levels, exclude patterns, and optional delete-original. It lives in the Android facade, so it is not available to the JVM backend. |

> **Camera / media-app advisory.** For burst upload (50 photos at once), use
> `ParallelHttpUploadWorker` instead of one chain step per file. `HttpUploadWorker` is the
> only stable worker without resumable/chunked semantics - pin those uploads to Wi-Fi
> (`Constraints(requiresUnmeteredNetwork = true)`).

---

## Security

**SSRF protection** — all built-in worker HTTP calls are validated before dispatch. Blocked:

```
169.254.169.254   AWS/GCP/Azure IMDS
fd00:ec2::254     AWS EC2 (IPv6)
100.100.100.200   Alibaba Cloud metadata
localhost, 0.0.0.0/8, [::1], 10.x, 172.16–31.x, 192.168.x
100.64.0.0/10     CGNAT (Tailscale, carrier-grade NAT)
fc00::/7, fe80::/10
```

RFC 3986 UserInfo bypass and multi-`@` authority attacks are both handled. DNS rebinding is a known limitation — use certificate pinning or an egress proxy for high-trust environments.

**Input size validation** — inputs exceeding WorkManager's 10 KB `Data` limit throw `IllegalArgumentException` at enqueue time.

---

## Testing

Current Linux verification covers Core JVM tests, the standalone published
consumer and Android unit/instrumented tests. Use the following commands to run
the JVM consumer and Android unit tests.

```sh
./gradlew :kmpworker-core:build :kmpworker:testDebugUnitTest
scripts/test-core-consumer.sh
scripts/test-jvm-backend-consumer.sh
scripts/test-ksp-consumer.sh
JITPACK_VERSION=<tag> scripts/test-jitpack-consumer.sh
```

The JitPack consumer verification resolves all nine published coordinates, main/test classpaths
and KMP variants, plus real KSP processing on JVM and Android. `scripts/test-release-policy.sh`
also covers commitlint behavior; CI enforces PR commit messages and PR titles through the
existing `@commitlint/cli`/`@commitlint/config-conventional` configuration from `package.json`.

The test inventory below describes the current 4.0.0 layout. Every source set listed
runs on Linux CI - there is no simulator-only or Apple-only test set any more.

| Source set | Runs on |
|---|---|
| `kmpworker-core` commonTest / jvmTest | JVM |
| `kmpworker` commonTest | JVM |
| `kmpworker` androidUnitTest | JVM (Robolectric) |
| `kmpworker` androidInstrumentedTest | device / emulator |
| `kmpworker-http` commonTest / jvmTest | JVM |
| `kmpworker-jvm` jvmTest | JVM |
| `kmpworker-jvm-durable` test | JVM (Room-backed facade + shared conformance) |
| `kmpworker-room-durable` jvmTest | JVM (Room bundled SQLite, child processes) |
| `kmpworker-room-durable` androidUnitTest | JVM (Robolectric + Android SQLite driver) |
| `kmpworker-ksp` test | JVM |
| `kmpworker-testing-android` commonTest | JVM |
| `kmpworker-testing` test (conformance suite) | JVM |

> **Nine of the instrumented tests are diagnostics, not verification.**
> `ChineseROMCompatibilityTest` inspects the device it runs on - manufacturer,
> battery-optimisation state, whether an OEM settings Intent resolves - and prints what it
> finds. It contains no assertions and cannot fail. Run it to learn about a device before
> shipping to that market; do not read it as coverage. The class KDoc says the same.

> **On coverage numbers:** `koverVerify` gates the JVM/Android side. The whole supported
> matrix is JVM- or Android-based, so Kover measures every published source set. See
> [`docs/COVERAGE.md`](docs/COVERAGE.md) for what is and is not measured.

- `QA_PersistenceResilienceTest` - 100-step chain killed at step 50, resumes at exactly step 50
- `SecurityValidatorTest` - SSRF, IPv6 compressed loopback, multi-`@` UserInfo bypass

### Testing your own code

Unit-test code that calls `BackgroundTaskScheduler` without touching real WorkManager by
depending on `kmpworker-testing` and using `FakeBackgroundTaskScheduler`:

> **Ships starting with 3.5.0.** `kmpworker-testing` is new since the 3.4.1 release — it
> is not published under 3.4.1 or any earlier version.

```kotlin
commonTest.dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworker-testing:v4.1.0")
}
```

```kotlin
val fakeScheduler = FakeBackgroundTaskScheduler()

myViewModel.scheduleSync(fakeScheduler)

assertEquals(1, fakeScheduler.enqueuedTasks.size)
assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
assertTrue(fakeScheduler.cancelledIds.isEmpty())
```

---

## Documentation

| | |
|---|---|
| [Quick Start](docs/quickstart.md) | Running in 5 minutes |
| [Platform Setup](docs/platform-setup.md) | Android & JVM Desktop configuration |
| [Platform Backend SPI](docs/decisions/2026-12-23-platform-backend-spi.md) | Capability contract and [external backend sample](samples/external-backend/README.md) |
| [JVM Backend](docs/jvm-backend.md) | In-process JVM Desktop backend: [capability table](docs/jvm-backend.md) and [sample](samples/jvm-backend/README.md) |
| [Koin Integration](docs/koin-integration.md) | Optional Koin adapter - Koin stays out of every other artifact |
| [Durable JVM Backend](docs/jvm-durable-backend.md) | Opt-in durable JVM backend on the Room Scheduler Engine: [capability table](docs/jvm-durable-backend.md), [JVM sample](samples/jvm-durable-backend/README.md) and [Android sample](samples/room-durable-android/README.md) |
| [Backend Developer Guide](docs/backend-developer-guide.md) | How to implement, test and publish your own backend: artifacts, SPI, capability semantics, conformance suite, troubleshooting |
| [CI](docs/ci.md) | The CI matrix, the required status checks and their local equivalents |
| [Releasing](docs/releasing.md) | JitPack distribution, semantic-release, Conventional Commits, JitPack build logs and recovery |
| [KSP Consumer Sample](samples/ksp-consumer/README.md) | Published KSP processor against a standalone consumer (JVM + Android) |
| [Future iOS Backend Guide](docs/future-backends/ios-backend-guide.md) | How an independent iOS backend would integrate with the Core SPI (not a supported platform) |
| [API Reference](docs/api-reference.md) | Full public API |
| [Task Chains](docs/task-chains.md) | Chain API and recovery semantics |
| [Built-in Workers](docs/BUILTIN_WORKERS_GUIDE.md) | Worker reference and input schema |
| [Constraints & Triggers](docs/constraints-triggers.md) | All scheduling options |
| [Android FGS Type Guide](docs/ANDROID_FGS_GUIDE.md) | `mediaProcessing` / `camera` / `dataSync` setup |
| [Troubleshooting](docs/TROUBLESHOOTING.md) | Common issues |
| [CHANGELOG](CHANGELOG.md) | Release history |

**Migration:** [v3.5.0 → v4.0.0](docs/MIGRATION_V4.0.0.md) · [v3.4.x → v3.5.0](docs/MIGRATION_V3.5.0.md) · [v3.2.x → v3.3.0](docs/MIGRATION_V3.3.0.md) · [v3.1.x → v3.2.0](docs/MIGRATION_V3.2.0.md) · [v2.5.x → v3.0.0](docs/MIGRATION_V3.0.0.md)

---

## Requirements

| | |
|---|---|
| Kotlin | 2.1.0+ |
| Android | 8.0+ (API 26) |
| JVM Desktop (Core SPI) | JDK 17+ |
| Gradle | 8.0+ |

---

## Contributing

```bash
./gradlew :kmpworker-core:build :kmpworker:allTests
scripts/test-core-consumer.sh
```

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/); releases,
tags and `CHANGELOG.md` are produced by semantic-release. See [docs/releasing.md](docs/releasing.md).

---

## License

Apache 2.0. See [LICENSE](LICENSE).

---

<div align="center">

[GitHub](https://github.com/gazon1/kmpworkmanager) · [JitPack](https://jitpack.io/#gazon1/kmpworkmanager) · [Issues](https://github.com/gazon1/kmpworkmanager/issues)

</div>
