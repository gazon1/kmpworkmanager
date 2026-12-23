# Runtime ownership and isolation

- Date: 2026-12-23
- Issues: [#6](https://github.com/gazon1/kmpworkmanager/issues/6),
  [#32](https://github.com/gazon1/kmpworkmanager/issues/32),
  [#33](https://github.com/gazon1/kmpworkmanager/issues/33)
- Scope: what a runtime owns, what the caller owns, and how two runtimes stay isolated.

## 1. Runtime-owned objects

Everything a runtime creates or is given for its exclusive use:

| Object | Owner | Notes |
|---|---|---|
| Backend instance | The runtime | Claimed before the runtime is created, released when the runtime closes successfully. A second runtime that tries to claim a live instance is rejected with an `IllegalStateException`; a runtime that could not be created releases the claim again. The claim is compared by identity, never by `equals` or `hashCode`, so a backend with a mutable hash code is still released correctly |
| Worker factory and worker instances | The runtime | Workers are resolved per execution and closed after `doWork`, including on failure |
| `BackendConfiguration` | The runtime | Immutable; one runtime's configuration never affects another runtime |
| Completion and progress event streams | The runtime | `completionEvents` and `progressEvents` are instance-scoped flows |
| Event store used for completion events | The runtime | The store passed to `create` is *used* by the runtime, never closed by it |
| Telemetry hook | The runtime | Reports the worker lifecycle of this runtime only |
| Runtime coroutine scope | The runtime | A child job of the caller-owned scope, or of an internal scope when the caller supplies none |
| Observations | The runtime | Cancelled and joined when the runtime closes |

## 2. Caller-owned objects

The runtime never closes or cancels these:

| Object | Rule |
|---|---|
| Caller-supplied `CoroutineScope` | The runtime creates a child job inside it. Closing the runtime cancels that child job only; the caller's scope stays active. A rejected runtime creation leaves no child job behind |
| Caller-supplied `EventStore` | The runtime writes to it and never closes or clears it |
| Durable schedules | A backend close releases resources; it does not cancel or delete committed schedules. An explicit cancel operation removes them |
| The runtime itself | The caller closes it. Closing is idempotent |

## 3. Isolation rules

- Two runtimes can run at the same time, with the same task ids and the same worker keys. Each
  of them uses only its own backend, worker factory, event subscribers, history and
  configuration.
- Closing runtime A cancels and joins A's operations and observers. It does not cancel, close,
  reconfigure or suppress anything of runtime B.
- A backend instance belongs to at most one live runtime. Reuse is rejected explicitly instead
  of producing cross-talk between two runtimes.
- Once close starts, the runtime admits no new operation and no new worker callback. A late
  callback receives a failed worker result and never resolves or runs a worker.

## 4. Telemetry ownership

Telemetry is runtime-owned. The runtime resolves and executes the workers, so it is the runtime
that reports the worker lifecycle:

| Outcome | Events |
|---|---|
| Worker returned `Success` | `onTaskStarted`, then `onTaskCompleted(success = true)` |
| Worker returned a terminal `Failure` | `onTaskStarted`, then `onTaskCompleted(success = false)` and `onTaskFailed` |
| Worker asked for a retry (`Retry` or `Failure(shouldRetry = true)`) | `onTaskStarted`, then `onTaskFailed` only: the run is not terminal |
| Worker threw an ordinary exception | `onTaskStarted`, then `onTaskCompleted(success = false)` and `onTaskFailed` |
| Worker threw a fatal error (an `Error`) | No event: the error reaches the caller unchanged, it is not a worker failure |
| Worker factory failed or the worker is unknown | `onTaskFailed` only: no worker ran |
| Execution was cancelled | No event: the worker did not complete |

The events carry the backend id as `platform`, so a consumer can tell which backend produced
them. Chain events (`onChainCompleted`, `onChainFailed`, `onChainSkipped`) stay backend-specific:
only the backend that owns the chain engine knows when a chain completed or was skipped.
Scheduling events of a backend (durable enqueue commit, claim, lease expiry, reconciliation)
are backend diagnostics and must not be mixed into the runtime worker lifecycle.

A telemetry callback is synchronous and never affects the worker it observes: every exception
of the callback, including a `CancellationException`, is reported as a telemetry error and
logged, and a logger that throws while reporting it is contained as well. Only the real
cancellation of a worker or of a runtime propagates, and it produces no completion or failure
event.

The backend never receives the telemetry hook and never receives the legacy application
configuration: only the portable `BackendContext` (execution host, logger, configuration).

**Built-in Android path.** Android executes its workers through WorkManager and AlarmManager,
outside any runtime, so the OS-created workers keep reporting through the legacy
process-wide telemetry bridge. That is a deliberate compatibility limitation of the built-in
engine, documented in the platform-backend ADR. An injected backend that executes workers
through the runtime execution host gets the runtime-owned events above.

## 5. Close semantics

Close is a single, documented sequence:

1. Admission stops: no new operation, observation or worker callback is accepted.
2. The runtime-owned scope is cancelled and joined, so in-flight operations and observers end.
3. `backend.close()` is invoked, exactly once.

Rules:

- The backend close is **at-most-once**. It is not retried after a failure, because the SPI
  does not require a backend to be re-entrant. A backend must release every independently
  releasable resource even when one cleanup step fails.
- The backend close is **always attempted**, even when the cancellation or join cleanup failed.
  The join failure stays the primary cause and the backend failure is attached as a suppressed
  exception.
- A close failure is **reported deterministically**: the first failure is thrown to the caller
  and rethrown by every later close, so a failed cleanup is never reported as a successful close.
  Concurrent close callers observe the same outcome.
- A cleanup failure never masks the original startup or operation failure.
- A failed close keeps the backend instance owned: its state is undefined, so the instance must
  not be handed to another runtime.

### 5.1 Failed startup

A backend that throws in `start()` leaves a half-started runtime. Both creation paths roll
that back the same way:

1. Admission stops: the runtime accepts no further operation.
2. The runtime-owned job is cancelled.
3. The backend is closed exactly once. The close is asynchronous, because `PlatformBackend.close`
   is a suspending function and the integration `start()` is not, but it is tracked: the
   runtime close awaits the same result.
4. The ownership is released only when that cleanup succeeded; a failed cleanup keeps the
   instance owned.
5. The startup failure stays the primary error. A failing cleanup is attached to it as a
   suppressed exception.

`BackendRuntime.create(...)` performs the rollback itself. The integration path
(`BackendRuntimeIntegration.prepare(...)` followed by `start()`) leaves the rollback to the
caller: the caller closes the runtime, which awaits the rollback and reports its failure. The
built-in Android registry does exactly that and also removes the process-wide compatibility
state it installed, so a failed initialization does not leave a stale store behind.
Its rollback covers the whole eager initialization, not only the startup of the runtime:
the stores are created before it, and a failure there (the event store resolves the
application context) closes the already prepared runtime as well, so the backend of a
registry that never started is closed and its ownership is released.

The backend close is never attempted twice: a runtime that was closed after a failed start
does not close its backend again.

### 5.2 Measured durations

The duration reported to the telemetry hook is the duration of the `doWork()` call alone:

- Creating the worker and closing it are not part of the duration.
- The `onTaskStarted()` callback is not part of the duration either: the measurement starts
  immediately before `doWork()` and ends when it returns.
- The duration is measured with a monotonic clock, so a system clock change during the run does
  not distort it and the duration is never negative.
- The event timestamps stay wall-clock readings in Unix epoch milliseconds; a wall-clock
  reading and a duration are never mixed.
- A cleanup that fails after a successful `doWork()` is reported as a failed run, and it
  keeps the duration that was measured: the failure of the cleanup does not throw the
  measurement of the run away. A cancellation and a fatal error stay fatal and are not
  reported as a worker failure.

## 6. Legacy process-wide state

The built-in Android path keeps a small amount of process-wide state, because the operating
system creates its workers outside any runtime:

| State | Consumer | Why it stays |
|---|---|---|
| `TaskEventManager` event store | `BaseKmpWorker`, `DefaultAlarmReceiver` | OS-created workers have no runtime context to route an event through |
| `KmpWorkManagerRuntime` telemetry hook | The same workers | Same reason |
| `KmpWorkManagerRuntime` execution history store | The same workers, `NativeTaskScheduler` | Same reason |
| `KmpWorkManagerRuntime` battery threshold | `BaseKmpWorker` battery guard | Same reason |

None of these are read or written by an injected runtime. The strict SPI view of an injected
runtime never touches them, and the Android initialization keeps its existing behaviour: the
built-in engine is a per-app singleton with a duplicate-initialization guard, while independent
Core runtimes have no such restriction.

The state belongs to a single initialization attempt. A failed attempt releases all of it —
the telemetry hook, the battery threshold, the event store and the history store — before it
reports the startup failure, so a failing backend cleanup cannot keep the configuration of a
dead attempt alive. A shutdown releases it as well. The next initialization therefore starts
from a clean slate and never inherits the configuration of an attempt that failed or that was
shut down.

