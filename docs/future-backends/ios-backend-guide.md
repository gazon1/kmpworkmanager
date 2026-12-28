# Future iOS Backend Integration Guide

> **Status: design guide - iOS is NOT a supported platform of KMPWorkManager 4.x.**
>
> As of 4.0.0 the published artifacts support **Android and JVM (Desktop)** only. This document
> describes how an *independent* iOS backend could be added later, **without** restoring
> Apple-specific code or dependencies to `kmpworker-core`.
>
> The boundary guard in `gradle/verify-platform-boundary.gradle.kts` enforces that Core stays
> platform-neutral. It runs in the normal CI workflow (`./gradlew verifySupportedPlatforms`).

---

## 1. Scope and principles

An iOS integration is a **new backend implementation**, not a Core restoration:

* `kmpworker-core` (`com.github.gazon1.kmpworkmanager:kmpworkmanager-core`) stays platform-neutral:
  no `platform.*`, `kotlin.native.*`, `kotlinx.cinterop.*`, Foundation, UIKit, Darwin or
  BGTaskScheduler types, and no Kotlin/Native-only dependencies.
* All Apple-specific code lives in a **separate artifact**, e.g. `kmpworker-ios`
  (`com.github.gazon1.kmpworkmanager:kmpworkmanager-ios`), which depends on the **published**
  Core/SPI artifact and on Apple frameworks - never the other way around.
* The iOS artifact implements the **existing public SPI** (`PlatformBackend`,
  `BackendOperations`, `BackendCapabilities`). If a genuinely new requirement cannot be
  expressed through the current SPI, propose a **versioned additive** SPI change in a separate
  change request - **never** add iOS-only types to Core.
* A backend advertises **only** capabilities it can actually satisfy *and* verify.
  Unsupported operations must return explicit `BackendResult.Unsupported(capability)` - never a
  silent no-op that looks like success.

### 1.1 What Core does and does not promise

Core provides the SPI, the shared domain model, the capability vocabulary and the
compatibility facade. Core **does not** automatically guarantee:

* process-death recovery or durable queue persistence;
* exact execution timing;
* file coordination across processes;
* BGTask expiration handling;
* parity of native constraint semantics with Android;
* reliable inference of `Running` state;
* chain recovery / atomicity.

A backend must implement and verify each of these itself before claiming them.

---

## 2. Module layout

```text
settings.gradle.kts
  include(":kmpworker-core")   // published, platform-neutral SPI + domain
  include(":kmpworker")        // published, Android facade (WorkManager/AlarmManager)
  include(":kmpworker-jvm")    // published, in-process JVM backend
  include(":kmpworker-ios")    // NEW, future - Apple backend, lives outside Core
```

The iOS module:

* depends on `api(project(":kmpworker-core"))` (or the published
  `com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v<version>` coordinate);
* **must not** depend on `kmpworker` (the Android facade) - AndroidX does not exist on iOS;
* owns its own `iosX64` / `iosArm64` / `iosSimulatorArm64` targets, its own
  `iosMain` / `iosTest` source sets and its own framework linking;
* is versioned and released **independently** of Core whenever possible, so a Core release
  does not force an Apple toolchain on consumers.

### 2.1 Host application integration

The host app owns the Apple-side wiring, because only the app can register
`BGTaskScheduler` identifiers and handle `UIApplicationDelegate` callbacks:

| Integration point | Owner | Notes |
| --- | --- | --- |
| `BGTaskScheduler.register(forTaskWithIdentifier:using:launchHandler:)` | host app (`AppDelegate`) | Must run before `didFinishLaunching` returns. |
| `BGTaskScheduler.submit(_:request:)` | iOS backend | Backend-owned, invoked from Core API calls. |
| `UIApplicationDelegate.application(_:handleEventsForBackgroundURLSession:completionHandler:)` | host app | Only if a background `URLSession` transfer is implemented. |
| `application(_:didFinishLaunchingWithOptions:)` re-registration | host app | Required: registrations do not survive process death. |
| Worker registry / bridge | iOS backend | Maps Core worker keys to native `BGTask` identifiers. |

The backend must expose an **explicit, documented registration entry point** that the app calls
from `AppDelegate`, e.g. `IosBackendRegistrar.register(applicationDelegate)`. The backend never
reaches into the app itself, and the app never pokes at backend internals.

---

## 3. Implementing the backend

### 3.1 `PlatformBackend`

The shape a future iOS backend would have against the **published** SPI. The iOS artifact does
not exist yet; every type and signature below is taken from the published Core
(`kmpworker-core/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/backend/PlatformBackend.kt`
and `BackendModels.kt`), so the block compiles against the SPI as it is shipped today.

Pseudocode:

```kotlin
class IosBackend : PlatformBackend {

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("kmpworker-ios"),
        displayName = "iOS backend",
        spiMajor = BACKEND_SPI_MAJOR,
        implementationVersion = "1.0.0"
    )

    override val capabilities: BackendCapabilities = BackendCapabilities(
        setOf(
            CapabilitySupport(BackendCapability.ONE_TIME, Guarantee.BEST_EFFORT),
            CapabilitySupport(BackendCapability.NETWORK_CONSTRAINTS, Guarantee.BEST_EFFORT),
            // ... only what is actually implemented and tested
        )
    )

    override fun start(context: BackendContext) { /* register handlers, open stores */ }
    override suspend fun close() { /* release resources, do NOT cancel durable schedules */ }
}
```

The descriptor is the SPI v1 shape: an opaque `BackendId`, a human-readable `displayName` and the
`spiMajor` of the contract the backend implements (`BACKEND_SPI_MAJOR` of the Core release it
is compiled against). A backend that reports a different `spiMajor` is refused by Core at
startup, so the constant is the only correct value - a hard-coded number would drift as soon
as the SPI grows.

Contract points that must hold (see `PlatformBackend` KDoc):

* capabilities are **constant** for the lifetime of the runtime;
* `start` is **synchronous** so the host app can finish registering callbacks before it
  returns; asynchronous setup runs in backend-owned scopes;
* `close` releases resources **without** cancelling durable schedules;
* concurrent operation calls are supported;
* resources are released even after a partial start;
* backend callbacks use the injected `BackendExecutionHost` and must tolerate a closed runtime.

### 3.2 `BackendOperations`

Implement the operations that iOS can genuinely satisfy, and leave the rest at the default
explicit `Unsupported` behaviour:

| Operation | iOS mechanism | Notes |
| --- | --- | --- |
| `enqueue` | `BGTaskScheduler.submit` / `BGProcessingTask` / `BGAppRefreshTask` | Rejected submissions must map to `BackendResult.Rejected`, not success. |
| `enqueueChain` | backend-owned chain state | Chain recovery/atomicity is **not** automatic - implement and test it. |
| `cancel` / `cancelAll` / `cancelByTag` / `cancelByWorkerKey` | `BGTaskScheduler.cancel` + backend-owned index | `BGTaskScheduler.cancel` only cancels *pending* submissions; a running task must be stopped by the backend. |
| `observeTaskState` | backend-owned state store + `Flow` | `Running` inference is unreliable - see limitations. |
| `queryTasks` / `getExecutionHistory` / `clearExecutionHistory` | backend-owned persistence | Decide the retention policy explicitly. |
| `flushPendingProgress` | backend-owned progress buffer | Only meaningful if the backend buffers chain progress. |
| `runNow` | in-process start of an already registered task | The SPI contract is binding: a request that arrives while an **immediate** execution runs is coalesced into it, a request that arrives while a **scheduled** execution runs reserves the one pending follow-up, and that follow-up starts only after the running worker has physically exited. |
| `awaitExecution` | backend-owned execution identity + outcome store | The outcome belongs to the execution it names and has to outlive it; an unknown identity answers with `ExecutionOutcome.Unknown` instead of waiting forever. |

### 3.3 Native worker bridge

The backend needs a bridge between Core worker keys and native `BGTask` identifiers:

* a deterministic mapping (for example `dev.brewkits.kmpworkmanager.sync` ->
  `com.example.app.refresh.sync`) - the same mapping must be used by the registrar and by
  the scheduler, and it must be stable across app versions;
* the host app supplies the worker implementation (via the Core `WorkerFactory` SPI);
* the `BGTask` handler must check `BGTask.expirationHandler`, call
  `setTaskCompleted(success:)`, and stop work when the expiration handler fires;
* repeated callbacks for the same identifier must be handled idempotently - iOS may invoke
  the launch handler more than once for the same identifier across launches;
* resource ownership must be explicit: whoever opens a file/socket/store closes it, including
  on the expiration path.

---

## 4. Backend-owned persistence, relaunch and reconciliation

BGTaskScheduler gives **no** durable queue: pending requests live only in the OS scheduler and
are lost if the app is uninstalled, and are not enumerable. A credible backend therefore owns
its own state:

* **Persistence** - write the intended schedule (identifier, earliest-begin-date, constraints,
  attempt counter, chain position) to a backend-owned store (e.g. an app-group container or a
  SQLite file) *before* submitting to `BGTaskScheduler`.
* **Relaunch** - on `didFinishLaunchingWithOptions`, re-read the store and reconcile:
  re-submit identifiers that are still pending but missing from the OS scheduler, drop entries
  whose deadline has passed.
* **Reconciliation** - reconcile the persisted intent against reality (task completed, app
  group wiped, system settings changed) and surface the difference through `queryTasks` /
  `observeTaskState` instead of silently dropping work.
* **Recovery** - on launch, detect tasks that were interrupted mid-flight and decide explicitly
  whether to retry, requeue or fail them. The decision must be documented and tested.

If the backend does **not** implement persistence, it must not advertise
`BackendCapability.PERSISTENT_SCHEDULE` or `PROCESS_DEATH_RECOVERY`.

---

## 5. Capability mapping template

Every iOS backend **must** ship a completed copy of this table. A capability is only claimed
when all five columns are filled in and the required conformance tests exist and pass.

| Core capability | Native mechanism | Guarantee | Limitations | Behaviour when unavailable | Conformance tests required |
| --- | --- | --- | --- | --- | --- |
| `ONE_TIME` | `BGTaskScheduler.submit(BGProcessingTaskRequest)` | `BEST_EFFORT` / `GUARANTEED` | OS decides the actual start time | `Unsupported(ONE_TIME)` - never a silent no-op | enqueue -> observe state -> history |
| `PERIODIC` | `BGAppRefreshTaskRequest` | | | | |
| `EXACT_TIME` | | | iOS provides no exact-execution guarantee | | |
| `WINDOWED` | `earliestBeginDate` window | | | | |
| `CONTENT_URI` | | | No direct equivalent | | |
| `PERIODIC_FLEX` | | | | | |
| `DEVICE_IDLE` | | | | | |
| `ALLOW_WHILE_IDLE` | | | | | |
| `BATTERY_CONSTRAINTS` | `requiresExternalPower` | | No battery-level constraint exists | | |
| `STORAGE_CONSTRAINTS` | | | | | |
| `NETWORK_CONSTRAINTS` | `requiresNetworkConnectivity` | | Connectivity is not the same as Android's validated-network constraint | | |
| `UNMETERED_NETWORK_CONSTRAINT` | | | No unmetered equivalent | | |
| `CHARGING_CONSTRAINT` | `requiresExternalPower` | | | | |
| `TASK_TAGS` | backend-owned index | | | | |
| `TASK_DEADLINE` | backend-owned deadline | | OS may not honour it | | |
| `TASK_CANCELLATION` | `BGTaskScheduler.cancel` + backend stop | | Cancels pending submissions only | | |
| `ALL_TASK_CANCELLATION` | | | | | |
| `TAG_CANCELLATION` | | | | | |
| `WORKER_TYPE_CANCELLATION` | | | | | |
| `TASK_STATE_OBSERVATION` | backend-owned state store | | `Running` is inferred, not authoritative | | |
| `TASK_QUERY` | backend-owned store | | | | |
| `EXECUTION_HISTORY` | backend-owned store | | Retention is backend-defined | | |
| `TASK_CHAINS` | backend-owned chain state | | No atomicity / crash recovery by default | | |
| `CHAIN_PROGRESS` | backend-owned progress buffer | | | | |
| `CALENDAR_RECURRENCE` | `BGAppRefreshTaskRequest` + backend calendar | | OS scheduling is not exact | | |
| `PERSISTENT_SCHEDULE` | backend-owned persistence | | Only if the backend implements it | | |
| `PROCESS_DEATH_RECOVERY` | reconciliation on launch | | Only if the backend implements it | | |
| `BOOT_RECOVERY` | n/a (iOS has no boot event) | | No equivalent | `Unsupported(BOOT_RECOVERY)` | |
| `IMMEDIATE_EXECUTION` | in-process execution | | Not durable across process death; a run-now that arrives while an immediate execution runs is coalesced into it and starts no second execution | | |
| `EXECUTION_OUTCOME_OBSERVATION` | backend-owned execution identity + outcome store | | The outcome belongs to the execution it was started for and has to outlive it | | |
| `FOLLOW_UP_SCHEDULING` | backend-owned one-follow-up bound (`ExistingPolicy.QUEUE_ONE_FOLLOW_UP`) | | At most one **pending** follow-up per task identity - a further request is coalesced into the reserved one (it gets the same execution identity), it never creates a second follow-up and it never replaces the reserved payload | | |

Rules for filling the table:

* **Native mechanism** - the concrete API used (or `n/a`).
* **Guarantee** - `BEST_EFFORT` or `GUARANTEED`, matching `Guarantee` in Core.
* **Limitations** - what the OS can still break (timing, expiration, reordering, drops).
* **Behaviour when unavailable** - either the explicit `Unsupported` outcome or the degraded
  behaviour that is actually implemented. Never "pretend success".
* **Conformance tests required** - the tests from the shared suite (see section 7) that must
  pass before the capability is advertised.

---

## 6. Cancellation, expiration, repeated callbacks, shutdown, resources

* **Cancellation** - `cancel(id)` must return `BackendResult.Success` only once the request has
  been accepted. For a *running* `BGTask`, the backend must stop the work cooperatively and
  call `setTaskCompleted(success: false)`. Cancellation of an already finished task is a
  no-op **acknowledgement**, not an error.
* **Expiration** - every `BGTask` must install an `expirationHandler` that signals the worker
  to stop and completes the task. Expired work must be reported as failed/cancelled, not as
  success.
* **Repeated callbacks** - the same identifier may be delivered more than once across app
  launches. The handler must be idempotent: recognise an already-completed task and complete
  it immediately instead of running the work twice.
* **Shutdown** - `close()` must release resources without cancelling durable schedules and must
  be safe to call while a task is in flight (the task then fails rather than hanging).
* **Resource ownership** - every file handle, database connection, `URLSession` and observer
  registered by the backend is closed by the backend, on every exit path including expiration,
  cancellation and process relaunch.

---

## 7. Verification

### 7.1 Prerequisites owned by other issues

This guide **does not** introduce a new conformance suite or a new external consumer fixture.
Those are owned by:

* **#10** - the reusable, capability-aware backend conformance suite (lifecycle, unsupported
  operations, cancellation, concurrency, late callbacks, two-runtime event isolation);
* **#11** - the standalone external consumer that uses only the published Core/SPI artifact and
  executes that conformance suite.

Both are implemented, so the references below are the **actual** artifacts and commands - a
future iOS backend uses them, it does not recreate them:

| What | Where | How it is run |
|---|---|---|
| The suite itself | module `kmpworker-testing`, published as `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing` | `./gradlew :kmpworker-testing:check` |
| What a backend runs | `dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest` - a subclass that only says *which* backend to check | `./gradlew :kmpworker-testing:check` |
| The suite report | printed by the run and written into the JUnit XML of the consumer build | - |
| The external consumer | `samples/external-backend` - a standalone Gradle build that resolves the **staged** Core and testing artifacts and never a `project(...)` dependency | `scripts/test-core-consumer.sh` |
| The consumer's negative fixture | `samples/external-backend/src/test/kotlin/example/backend/ConformanceNegativeTest.kt` - a backend that advertises a capability it does not implement has to **fail** the suite | `scripts/test-core-consumer.sh` |
| The CI job that runs both | `Published Core backend sample and conformance suite` in `.github/workflows/build.yml` | - |
| How to implement a backend against the SPI | `docs/backend-developer-guide.md` | - |

A future iOS backend **must** run the #10 suite and must be exercised by the #11 consumer
pattern. Both are prerequisites for closing an iOS backend integration - do not duplicate
their fixtures here.

### 7.2 macOS CI

* All Apple-target compilation and simulator runs require **macOS** runners with Xcode
  (an `macos-14`/`macos-15` image), because the Kotlin/Native toolchain and the iOS SDK are
  only available there.
* The Linux CI remains the authoritative environment for Core, JVM, Android, HTTP, KSP,
  Compose Desktop and the boundary guard - an iOS backend must **not** move those jobs to macOS.
* The macOS job must be additive: `:kmpworker-ios:build` /
  `:kmpworker-ios:iosSimulatorArm64Test`.

### 7.3 Simulator validation

Simulator runs must cover at least:

* scheduling (task submitted, observed, completed);
* cancellation of a pending and of a running task;
* expiration handling (expire a task while it is blocked and assert the failure path);
* relaunch/recovery (kill the app between submit and execution and assert reconciliation);
* repeated callbacks for the same identifier (idempotence).

### 7.4 Real supported-device validation

Simulator cannot validate OS scheduling policy. On a **real supported device** the following
must be measured and recorded:

* actual start latency after `submit` (best case and p95);
* behaviour when the device is in Low Power Mode, backgrounded, or under memory pressure;
* `BGTaskScheduler` rejection/error codes;
* expiration behaviour in the field;
* behaviour across an app update and across a device reboot (no boot event exists - the app
  re-registers on launch).

These measurements feed the **Guarantee** column of the capability table above.

---

## 8. Production-readiness gate

Before any future iOS backend may be described as *production-ready*, all of the following
must exist as evidence (not as intentions):

1. **macOS CI** - green Apple-target compilation on every change.
2. **Simulator tests** - scheduling, cancellation, expiration, relaunch/recovery and repeated
   callbacks, all green.
3. **Real supported-device testing** - for the OS scheduling behaviour that cannot be validated
   in the simulator (section 7.4).
4. **Shared conformance suite (#10)** executed against the backend, with the capability table
   completed and matching the advertised `BackendCapabilities`.
5. **Independent-consumer integration** using the pattern established in #11: an external
   project resolving only the published Core/SPI artifact and running the conformance suite.
6. **A completed capability-mapping table** (section 5) reviewed and shipped with the backend.
7. **Documented non-guarantees** - the section 1.1 list, with the deviations for this backend
   stated explicitly.

Until every item above is satisfied, the backend must be described as *experimental* and must
not be advertised as a supported platform.

---

## 9. Related documents

* `docs/ARCHITECTURE.md` - module layout and the Core/Android/JVM split.
* `docs/backend-developer-guide.md` - how to implement, test and publish a backend against the SPI.
* `docs/jvm-backend.md` - the reference implementation of a non-Android backend.
* `docs/api-reference.md` - public API and SPI surface.
* `docs/MIGRATION_V4.0.0.md` - the 4.0.0 platform-support change (iOS removal).
* `gradle/verify-platform-boundary.gradle.kts` - the automated boundary guard.
* `kmpworker-testing/` - the shared backend conformance suite (issue **#10**).
* `samples/external-backend/` - the standalone external consumer (issue **#11**).
* `scripts/test-core-consumer.sh` - publishes Core and the suite and runs the consumer against them.
* `scripts/validate-backend-guide.sh` - keeps this guide - and the developer guide - in sync with
  the SPI and with the artifacts they reference.
