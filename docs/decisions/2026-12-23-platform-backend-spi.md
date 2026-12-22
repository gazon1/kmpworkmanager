# ADR-001 — Stable Platform Backend SPI and capability contract

- Status: Accepted, SPI major 1
- Date: 2026-12-23
- Issue: [#4](https://github.com/gazon1/kmpworkmanager/issues/4)

## Context

`BackgroundTaskScheduler` is the application facade. Its compatibility defaults for group
cancellation, state observation and queries can make an unsupported operation look like a
successful cancellation or a missing record. An independent backend needs a portable contract
with explicit outcomes.

Android uses WorkManager and AlarmManager. The first-party supported platform policy is now Android + JVM Desktop; the former iOS implementation is being retired because it cannot be reliably validated in the project's development/CI environment. The SPI remains platform-neutral so a future separately maintained iOS backend can implement it without adding Apple dependencies or iOS targets to Core. This ADR defines the extension contract, not a commitment to ship an iOS backend.

## Decision

Core (`dev.brewkits:kmpworkmanager`) owns the public SPI in
`dev.brewkits.kmpworkmanager.backend`, capabilities, normalized requests, the guarded runtime
operations and the application facade. A backend owns OS registration, constraints, wakeups,
retries, persistence/recovery and native callbacks. The existing platform-native worker bridges
remain in the built-in adapters for the first increment.

The [public Kotlin declarations](../../kmpworker/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/backend)
are the contract. The following decisions settle the details of the original proposal.

- One interface, `PlatformBackend`, extends `BackendOperations`. The runtime exposes the latter
  as a checked operation view, without handing out lifecycle control of the backend itself.
- `BackendDescriptor` carries an independent backend id, explicit `spiMajor`, display name and
  optional diagnostic implementation version. `BACKEND_SPI_MAJOR` is 1. An incompatible major
  is rejected before `start`. Capability declarations are fixed per runtime and duplicate
  declarations for the same capability are invalid.
- `BackendCapabilities` declares `CapabilitySupport` with `BEST_EFFORT` or `GUARANTEED` and an
  optional contract note. An absent capability is unsupported. Guarantee applies to the
  documented action and preconditions. For example, passing a network constraint to WorkManager
  can be guaranteed even though the OS chooses when work runs. No backend can guarantee that the operating system will wake the process at a requested time.
- `BackendResult<T>` has `Success`, `Rejected`, `Unsupported` and `Failure`. An accepted
  `ScheduleReceipt(taskId)` acknowledges registration/submission, including an existing task
  retained by `KEEP`. OS policy, quota, invalid requests, unavailable storage, expired deadlines
  and readiness have rejection reasons. A backend can return a retryable failure. Existing native
  `ScheduleResult.REJECTED_OS_POLICY` includes some registration/storage errors, so its adapter
  maps that legacy result to `OS_POLICY`. A backend can provide more specific reasons.
- A backend must return `Unsupported(capability)` for an absent operation or an unsupported
  combination of request features. Optional operations have explicit Unsupported defaults. The
  runtime checks required capabilities before dispatch. A backend's explicit result is preserved
  even if it advertised that capability (e.g. support for WorkManager state but no exact-alarm
  state). Exceptions from an operation become Failure, and coroutine cancellation propagates.
- `BackendTaskRequest` reuses `TaskTrigger`, `Constraints`, `ExistingPolicy` and string worker
  keys. Tags and deadline are independent of cancellation/query support. The strict API gates
  Android-only trigger/constraint features. QoS and heavy-task flags remain platform execution
  hints, and retry policy is owned by the backend. `BackendTaskQuery` filters are AND across axes
  and OR within each axis. `TaskState.Unknown` means an id is absent from supported tracking or
  aged out of retention, never an unsupported operation.
- Chains belong in v1. `BackendChainRequest` has an id, ordered non-empty steps (parallel workers
  within each step) using the existing `TaskRequest`, and policy. This avoids any need for an
  external backend to access the internal `TaskChain` builder. The Android adapter uses its existing chain engine; any external backend supplies its own implementation. Chain progress flushing is a separate capability. The former iOS executor had additional crash/idempotency semantics specific to its queue; these are not part of Core's guarantee and would need independent implementation/validation by a future backend.
- Cancellation and progress flush are synchronous functions returning a result, matching the
  non-suspending application facade and the existing native APIs. Cancellation acknowledges the
  request, without claiming an exact affected-task count or waiting for active workers to stop.
  Native group cancellation can be asynchronous. Enqueue, query, history and close suspend.
- `BackendExecutionHost.execute` resolves a common `Worker` via the runtime's `WorkerFactory`,
  supplies `WorkerEnvironment` with a progress listener and cancellation check, calls `doWork`,
  and closes the worker. Attempt numbers are zero-based. The backend owns retry interpretation
  and scheduling. `BackendContext` contains the execution bridge, a library-owned logger and
  configuration values. No AndroidX, BGTaskScheduler, or DI framework types are in the SPI.

## Runtime and facade

```kotlin
val runtime = KmpWorkManagerRuntime.create(
    backend = MyBackend(),
    workerFactory = MyWorkerFactory(),
    config = KmpWorkManagerConfig(),
)
try {
    val support = runtime.backendCapabilities.supportFor(BackendCapability.TASK_QUERY)
    val receipt = runtime.operations.enqueue(
        BackendTaskRequest("sync", TaskTrigger.OneTime(), "SyncWorker")
    )
    // Or use runtime.scheduler, the application facade.
} finally {
    runtime.close()
}
```

The common factory takes an explicit backend and worker factory as separate parameters to preserve
`KmpWorkManagerConfig`'s existing constructor and binary surface. The Android compatibility entry point exposes `KmpWorkManager.create` with the same parameters. A future platform-specific artifact may expose an equivalent convenience factory. Each call owns a fresh backend and its own
worker registration, event streams, operations and lifecycle. No Koin or platform registry is
needed. A backend instance belongs to one runtime and must not be reused between runtimes.

`start(context)` is synchronous so the host can register native callbacks during application
startup. A backend that requires asynchronous setup can start that setup in its own scope and
return `BACKEND_NOT_READY` until it completes.
The execution host is ready during start so a backend can resume durable work as it registers
callbacks. The suspending public factory closes partial resources if start throws. The runtime stops
admitting operations on close, cancels and joins its in-flight operations and observations,
then calls backend close once. A late execution callback receives a failed worker result.
A backend must release its resources even after a partial start, safely ignore late callbacks,
and keep durable schedules unless explicitly cancelled. Call close from the runtime's owner,
outside an operation or worker currently executing in that runtime.

`completionEvents` and `progressEvents` are instance-scoped flows. An optional `EventStore` in
`create` persists completion events emitted by the execution host and runtime-scoped
`TaskEventManager.emit`. `runtime.syncEvents(store)` replays unconsumed events into that runtime's
stream. The suspending legacy event helpers route to the current worker runtime. The non-suspending
legacy `TaskEventBus.emit` remains the global compatibility bus. Built-in platform engines continue
to use their process-wide compatibility hooks, and their one active registry forwards them into
its runtime streams for that registry's lifetime. Custom backends do not register or clear those
hooks. Android's OS-owned WorkManager is a singleton per app;
platform initialization does not create multiple independent instances of the same native engine.

### Compatibility

Existing `KmpWorkManager.initialize(...)`, `getInstance().backgroundTaskScheduler` and `shutdown()`
remain available. The Android initializer creates the platform adapter and runtime in its service registry. Future platform adapters must be supplied by a separate backend artifact. The existing scheduler accessor retains the Android compatibility mapping, including Android's no-op progress flush and platform-specific `cancelAll` and state behavior. The former iOS initialization, callback and shutdown behavior is historical only and is not shipped or maintained in the Android/JVM target matrix. Use the suspending `getInstance().runtime.close()` when full cleanup must finish before a fresh initialization.

`getInstance().runtime.operations` is the strict SPI view and `getInstance().runtime.scheduler`
is the strict facade. New callers can distinguish absence, rejection, failure and a real empty
query. For the strict facade, Unsupported throws `UnsupportedBackendCapabilityException`, other
non-representable rejection reasons throw `BackendRejectedException`, and failures throw their
cause. Enqueue maps OS policy/quota/expired deadline to the existing `ScheduleResult` values.
The legacy defaults in `BackgroundTaskScheduler` remain for existing third-party implementations.

## Capability mapping

**BE** = best effort, **G** = guaranteed under the stated preconditions, **—** = unsupported.
The Android declarations are in [AndroidBackend.kt](../../kmpworker/src/androidMain/kotlin/dev/brewkits/kmpworkmanager/backend/AndroidBackend.kt). The former iOS column below is historical context only and is not part of the supported target matrix.

| Capability | Android |
|---|---|---|

Exact alarms bypass WorkManager tags, deadlines and constraints. Strict scheduling rejects such
combinations. Both engines ignore periodic deadlines, so strict requests return Unsupported for
that combination. Android `allowWhileIdle` is meaningful only for exact alarms. WorkManager rejects the existing
scheduler’s idle-plus-backoff combination, so DEVICE_IDLE is unsupported even on Android in SPI v1. The former iOS adapter had additional best-effort constraint limitations; those are not part of the supported platform contract and any future implementation must declare and test its own capabilities. These restrictions do not change the legacy Android scheduling path.

## Current code mapping

| Class or file | SPI responsibility |
|---|---|
| `BackgroundTaskScheduler`, `TaskChain` | Application facade and chain builder, retained for compatibility |
| `KmpWorkManagerConfig`, `backend.KmpWorkManagerRuntime`, `RuntimeImpl`, `BackendSchedulerFacade` | Runtime injection, lifecycle, checked operations and result mapping |
| `KmpWorkManager.android.kt`, `AndroidBackend.kt`, `NativeSchedulerBackend` | Android adapter construction, capabilities and delegation |
| Android `NativeTaskScheduler`, `AlarmStore`, `AlarmReceiver`, `AlarmBootReceiver` | WorkManager and exact alarm registration, cancellation, native recovery |
| `KmpWorker`, `KmpHeavyWorker`, `BaseKmpWorker`, `AndroidWorkerFactory` | Existing AndroidX execution bridge and worker resolution |
| `KmpWorkManager.ios.kt`, (retired iOS adapter; historical mapping only), `NativeSchedulerBackend` | iOS adapter construction, capabilities and delegation |
| Former iOS `NativeTaskScheduler`, `IosBackgroundTaskHandler` | Historical BGTask registration/queue callback bridge; future backend must reimplement and validate independently |
| `DynamicTaskDispatcher`, `SingleTaskExecutor`, `ChainExecutor`, `IosWorkerFactory` | Existing iOS worker/chain engine |
| `IosFileStorage`, `IosFileCoordinator`, `QueueIndex`, `QueueRecordCodec`, `StorageMigration` | Persisted queue, integrity and recovery |
| `IosNetworkStateProvider`, `StandaloneConstraintGuard` | iOS dispatch-time constraint evaluation |
| `TaskEventManager`, `EventSyncManager`, `RuntimeEventContext` | Scoped event emission and replay, legacy compatibility helpers |
| `BuiltinWorkerRegistry`, `WorkerFactory`, `BackendExecutionHost` | Runtime registration and worker execution, independent of backend capability |

## Verification

- `BackendRuntimeTest` covers version and capability mismatch, failures, unsupported operations,
  result mapping, worker cleanup, cancellation, observation lifecycle, close idempotency and
  independent event streams, persistence and replay.
- `AndroidBackendConformanceTest` exercises the SPI using WorkManager/AlarmManager, including
  constraints, tags, query, state, cancellation, chain registration, history and persisted
  registration/boot restore. `V340DeadlineAndInputMergerTest`, `V340ObserveTaskStateAndroidTest`,
  `V340QueryTasksAndroidTest`, `ContentUriStressTest`, `AndroidExactAlarmTest` and
  `QA_AlarmBootRestoreTest` cover engine-specific behavior and OS integration.
- The historical `IosBackendConformanceTest` exercised the SPI using native storage, queue and handler wiring,
  including persisted scheduling, constraints, cancellation, observation, query, chains, progress
  and history. `V340StandaloneConstraintGuardTest`, `V340ConstraintDeferralNoAttemptBurnTest`,
  `V340ComputeIosTaskStateTest`, `V340QueryIosTasksTest`, `IosScheduleToExecutionRoundTripTest`,
  `QA_PersistenceResilienceTest` and `ChainExecutorTest` cover execution and recovery behavior.
  These historical tests verified library-owned behavior, not an OS guarantee of a wakeup after termination; they are not part of current CI.
- `samples/external-backend` is a separate Gradle build that compiles common code exclusively
  against the locally published `dev.brewkits:kmpworkmanager` artifact, configured in CI.

## Versioning and consequences

Incompatible source, binary or semantic changes require a new SPI major. Additive capabilities
and backward-compatible optional operations may be introduced without changing the major.
Required operations have no no-op defaults. The existing engines remain behind adapters, and
native constraints, exact alarms and recovery stay independently described. A production JVM
backend, new target support, calendar recurrence, and KSP discovery for external backends are
separate work.
