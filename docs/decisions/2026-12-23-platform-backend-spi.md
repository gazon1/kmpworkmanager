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

The accepted SPI v1 implementation lives in `:kmpworker-core` and publishes as
`dev.brewkits:kmpworkmanager-core`, with a common source set and a JVM target. Core owns portable
contracts, normalized requests, checked runtime operations and common worker execution.
A backend owns OS registration, constraints, wakeups, retries, persistence/recovery and native
callbacks. The Android-facing `:kmpworker` facade depends on Core and retains its existing
native worker bridge and artifact coordinate `dev.brewkits:kmpworkmanager`.

The [public Kotlin declarations](../../kmpworker-core/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/backend)
are the current contract location. The source-level SPI declarations are common Kotlin, but this does not by itself prove a separately published Core boundary. See the [Core/SPI audit](../audits/2026-12-23-core-spi-boundary-audit.md).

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
  trigger and constraint features according to backend capabilities. QoS and heavy-task flags remain platform execution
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
val runtime = BackendRuntime.create(
    backend = MyBackend(),
    workerFactory = MyWorkerFactory(),
)
try {
    val support = runtime.backendCapabilities.supportFor(BackendCapability.TASK_QUERY)
    val receipt = runtime.operations.enqueue(
        BackendTaskRequest("sync", TaskTrigger.OneTime(), "SyncWorker")
    )
} finally {
    runtime.close()
}
```

The Core factory accepts an explicit backend, worker factory, portable configuration,
logger and optional event store. The Android compatibility facade retains
`KmpWorkManagerRuntime.create` and `KmpWorkManager.create` with the existing
`KmpWorkManagerConfig` parameter and scheduler accessor. Each call owns a fresh backend and its own
worker registration, event streams, operations and lifecycle. No Koin or platform registry is
needed. A backend instance belongs to one runtime and must not be reused between runtimes.

### Runtime ownership and isolation

Ownership is by construction, not by convention:

- A backend instance is claimed by the runtime that starts it and released when that runtime
  closes. Claiming an instance that a live runtime already owns fails with an
  `IllegalStateException`; the failure is deterministic and happens before the backend is
  started, so an invalid reuse never produces cross-talk between two runtimes. The claim is
  compared by identity, never by `equals` or `hashCode`, so a backend that changes its hash
  code while it is registered is still released when the runtime closes.
- The runtime owns its worker factory, configuration, event streams, event store usage,
  telemetry hook, observations and coroutine scope. Configuration is immutable per runtime, so
  one runtime can never change the configuration of another one.
- Caller-owned objects stay caller-owned. A caller-supplied `CoroutineScope` is never cancelled
  by a runtime close (the runtime only cancels its own child job), and a caller-supplied
  `EventStore` is never closed by the runtime.
- Two runtimes can be used concurrently, including with identical task ids and worker keys.
  Each of them uses only its own backend, worker factory, event subscribers, history and
  configuration. Closing one runtime does not cancel, close, reconfigure or suppress the other.
- The built-in Android engine remains a per-app singleton with its duplicate-initialization
  guard. That guard is an Android registration policy, not a Core restriction: independent Core
  runtimes are not limited to one instance per process.

The full ownership table, including the legacy process-wide state of the built-in Android path
and its consumers, is documented in [runtime ownership](../runtime-ownership.md).

`start(context)` is synchronous so the host can register native callbacks during application
startup. A backend that requires asynchronous setup can start that setup in its own scope and
return `BACKEND_NOT_READY` until it completes.
The execution host is ready during start so a backend can resume durable work as it registers
callbacks. Both creation paths roll a failed start back the same way: the runtime stops
admitting operations, cancels its own job, closes the backend exactly once and releases the
ownership only when that cleanup succeeded. The startup failure stays the primary error and a
failing cleanup is attached to it as a suppressed exception. The suspending public factory
performs the rollback itself; the integration path leaves it to the caller, which closes the
runtime to await the rollback. The runtime stops
admitting operations on close, cancels and joins its in-flight operations and observations,
then calls backend close once. The close policy is at-most-once, and a failing close is reported
deterministically instead of being silently swallowed (see *Close semantics* below). A late execution callback receives a failed worker result. A backend must release its resources even after a partial start, safely ignore late callbacks,
and keep durable schedules unless explicitly cancelled. Call close from the runtime's owner,
outside an operation or worker currently executing in that runtime.

### Close semantics (issue #33)

The close policy is now explicit and tested:

- The backend close is **at-most-once**. It is not retried after a failure, because the SPI does
  not require a backend to be re-entrant. A backend must release every independently releasable
  resource even when one cleanup step fails.
- The backend close is **always attempted**, even when the cancellation or join cleanup failed.
  The join failure stays the primary cause; the backend failure is attached as a suppressed
  exception.
- A close failure is **reported deterministically**: the first failure is thrown to the caller
  and rethrown by every later close, so a failed cleanup is never reported as a successful close.
  Concurrent close callers observe the same outcome.
- A cleanup failure never masks the original startup or operation failure.
- A failed close keeps the backend instance owned, because the backend state is undefined after a
  failed cleanup.
- A failed start follows the same rules: the backend is closed at most once, a failing cleanup
  keeps the instance owned and is reported by the runtime close, and the startup failure stays
  the primary error.

### Telemetry ownership (issue #32)

Telemetry is runtime-owned, because the runtime owns worker resolution and execution:

- The runtime owns the `TelemetryHook` and reports the worker lifecycle itself: started,
  completed (success or failure), failed. The mapping is identical for every backend and is
  listed in [runtime ownership](../runtime-ownership.md#4-telemetry-ownership).
- The hook is instance-scoped. No process-wide mutable telemetry state is used by an injected
  runtime, and two runtimes never share a hook.
- The backend does not receive the hook and does not receive the legacy application
  configuration. It only receives the portable `BackendContext`.
- The reported duration is the duration of the `doWork()` call alone, measured with a
  monotonic clock: the worker creation, the start callback and the worker cleanup are not part
  of it, and a system clock change cannot distort it. The event timestamps stay wall-clock
  readings.
- A hook that throws, and a logger that throws while reporting a broken hook, never fail the
  worker the telemetry describes. Every exception of the synchronous callback is a telemetry
  error, including a `CancellationException`: a callback never cancels the worker it observes.
- Backend-specific scheduling diagnostics (durable enqueue commit, claim, lease expiry,
  reconciliation, unresolved worker or payload) stay backend events and must not be mixed into
  the runtime worker lifecycle. They must not carry raw input JSON, credentials or persisted
  payloads.
- The built-in Android engine executes its workers through WorkManager and AlarmManager, outside
  any runtime. Those OS-created workers keep reporting through the legacy process-wide bridge.
  This is a deliberate compatibility limitation of the built-in engine, not of the SPI.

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
The Android declarations are in [AndroidBackend.kt](../../kmpworker/src/androidMain/kotlin/dev/brewkits/kmpworkmanager/backend/AndroidBackend.kt). The table below summarizes the current built-in Android declarations; it is not a promise of OS execution timing.

| Capability | Android | Guarantee / qualification |
|---|---|---|
| ONE_TIME / PERIODIC | BE | WorkManager controls execution timing |
| EXACT_TIME | BE | AlarmManager permission and OS policy apply |
| WINDOWED | BE | Earliest delay plus execution-time deadline |
| CONTENT_URI | BE | WorkManager content URI trigger |
| PERIODIC_FLEX | BE | WorkManager clamps to OS limits |
| ALLOW_WHILE_IDLE | BE | Exact alarms only |
| BATTERY_CONSTRAINTS / STORAGE_CONSTRAINTS | G | WorkManager request constraints |
| NETWORK_CONSTRAINTS / UNMETERED_NETWORK_CONSTRAINT / CHARGING_CONSTRAINT | G | WorkManager request constraints |
| TASK_TAGS | G | WorkManager tags |
| TASK_DEADLINE | BE | One-time tasks and chain steps only |
| TASK_CANCELLATION | BE | WorkManager and pending exact alarms |
| TAG_CANCELLATION / WORKER_TYPE_CANCELLATION | BE | WorkManager tasks only |
| TASK_STATE_OBSERVATION / TASK_QUERY | G | WorkManager records within retention; exact alarms excluded |
| EXECUTION_HISTORY | BE | Library-maintained local history and retention |
| TASK_CHAINS | BE | WorkManager continuations |
| PERSISTENT_SCHEDULE / PROCESS_DEATH_RECOVERY | BE | WorkManager database and AlarmStore under OS policy |
| BOOT_RECOVERY | BE | WorkManager and AlarmBootReceiver with manifest/permission requirements |---|

Exact alarms bypass WorkManager tags, deadlines and constraints. Strict scheduling rejects such combinations. Periodic deadlines are unsupported. Android `allowWhileIdle` is meaningful only for exact alarms. WorkManager rejects the existing scheduler’s idle-plus-backoff combination, so `DEVICE_IDLE` is unsupported even on Android in SPI v1. A future backend must declare and test its own capability set; the former iOS mapping is historical only.

Every capability of the public model is classified as request-gated, operation-gated or a
backend behaviour claim, and the classification is pinned by a test. A request-gated capability
is produced by the request validation, so a request that uses tags, constraints, a deadline or a
specific trigger is rejected before the backend is called when the capability is missing.
Two combinations are rejected by the runtime itself, because they are self-contradictory and no
backend can honour them: a deadline on periodic work, and a deadline that already passed.
Backend-specific combination limits stay with the backend, which returns
`BackendResult.Unsupported` and whose result the runtime preserves. A declared capability is a
contract claim, not a proof: a backend that advertises a capability but cannot serve a request
returns an explicit result and is never silently downgraded. The complete legacy mapping is in
[legacy facade to backend SPI behaviour mapping](../legacy-spi-behavior-mapping.md).

## Current code mapping

| Class or file | SPI responsibility |
|---|---|
| `BackgroundTaskScheduler`, `TaskChain` | Application facade and chain builder, retained for compatibility |
| `BackendRuntime` and `RuntimeImpl` in Core; `KmpWorkManagerRuntime` and `BackendSchedulerFacade` in the facade | Runtime injection, lifecycle, checked operations and result mapping |
| `KmpWorkManager.android.kt`, `AndroidBackend.kt`, `NativeSchedulerBackend` | Android adapter construction, capabilities and delegation |
| Android `NativeTaskScheduler`, `AlarmStore`, `AlarmReceiver`, `AlarmBootReceiver` | WorkManager and exact alarm registration, cancellation, native recovery |
| `KmpWorker`, `KmpHeavyWorker`, `BaseKmpWorker`, `AndroidWorkerFactory` | Existing AndroidX execution bridge and worker resolution |
| Former iOS scheduler/queue/storage/worker classes | Historical implementation only; not shipped or maintained in the supported target matrix. A future iOS backend must implement and validate its own adapter. |
| `TaskEventManager`, `EventSyncManager`, `RuntimeEventContext` | Scoped event emission and replay, legacy compatibility helpers |
| `BuiltinWorkerRegistry`, `WorkerFactory`, `BackendExecutionHost` | Runtime registration and worker execution, independent of backend capability |

## Verification

- `BackendRuntimeTest` covers version and capability mismatch, failures, unsupported operations,
  result mapping, worker cleanup, cancellation, observation lifecycle, close idempotency and
  independent event streams, persistence and replay.
- `RuntimeIsolationTest` covers the instance ownership boundary of issue #6: two runtimes with
  overlapping ids, per-runtime configuration and history, closing one runtime while the other
  stays operational, the rejection of a reused backend instance, and the fact that a
  caller-owned scope and a caller-owned event store are never cancelled or closed. It also
  covers a backend with a mutable hash code, the rejection of a concurrent claim of the same
  backend, the ownership that a failed close keeps, and a caller scope that was cancelled
  before the runtime was closed.
- `UnsupportedSemanticsTest` covers issue #7: an unsupported query is not an empty success, an
  empty successful query is not unsupported, an unsupported observation is not an unknown state,
  unsupported cancellations are not successful no-ops, unsupported triggers, constraints and
  combinations are rejected before dispatch, and every capability is classified.
- `TelemetryOwnershipTest` covers issue #32: the worker lifecycle events for success, terminal
  failure, retry, factory failure and cancellation, the instance scoping of the hook, the event
  ordering and the absence of process-wide event state. It also covers the measured duration:
  the start callback and the worker cleanup are not part of it, a wall-clock change does not
  distort it, and a broken hook or a broken logger never fails the worker, not even when the
  callback throws a `CancellationException`.
- `CloseSemanticsTest` covers issue #33: a failing backend close is reported and rethrown by
  later closes, concurrent close callers observe the same outcome, an in-flight operation is
  cancelled when close starts, no operation is admitted after close, a late callback does not
  run a worker, and a partial startup failure keeps the startup failure with the close failure
  attached as a suppressed exception. It also covers the integration path: a failed start is
  rolled back, the backend is closed at most once, a failing cleanup keeps the startup failure
  primary and the ownership intact, and the failed runtime admits no further work.
- `InjectedRuntimeOwnershipTest` covers the facade level of issues #6 and #32: an injected
  runtime reports to its own telemetry hook, does not install or read the process-wide
  compatibility state, keeps two runtimes isolated and rejects an already owned backend.
- `AndroidBackendConformanceTest` exercises the SPI using WorkManager/AlarmManager, including
  constraints, tags, query, state, cancellation, chain registration, history and persisted
  registration/boot restore. `V340DeadlineAndInputMergerTest`, `V340ObserveTaskStateAndroidTest`,
  `V340QueryTasksAndroidTest`, `ContentUriStressTest`, `AndroidExactAlarmTest` and
  `QA_AlarmBootRestoreTest` cover engine-specific behavior and OS integration.
- Historical iOS conformance tests are not part of the current supported target matrix or CI.
- [Core](../../kmpworker-core/README.md) publishes the JVM SPI as
  `dev.brewkits:kmpworkmanager-core`. The standalone
  [JVM sample](../../samples/external-backend/README.md) runs against the staged
  Maven publication through `scripts/test-core-consumer.sh`.

## Versioning and consequences

The Core extraction removes `Constraints.exactAlarmIOSBehavior` and
`BackendConfiguration.minFreeDiskSpaceBytes` from the portable contracts.
Removing these settings changes the public constructor and property signatures
and therefore breaks source and binary compatibility with the previous artifact.
This facade migration requires a major release through the existing
[release workflow](../../.github/workflows/release.yml) with `bump_type=major`.
The repository version remains unchanged until the release workflow bumps it.
The backend SPI major stays at 1 and its operation and lifecycle semantics are
preserved. See the [migration notes](../../README.md#migration-from-350-to-the-core-split).

Future incompatible changes to the SPI contract require a new SPI major. Additive capabilities
and backward-compatible optional operations may be introduced without changing the major.
Required operations have no no-op defaults. The existing engines remain behind adapters, and
native constraints, exact alarms and recovery stay independently described. A production JVM
backend, new target support, calendar recurrence, and KSP discovery for external backends are
separate work.
