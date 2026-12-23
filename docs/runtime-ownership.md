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
| Backend instance | The runtime | Claimed when the runtime starts, released when the runtime closes. A second runtime that tries to claim a live instance is rejected with an `IllegalStateException` |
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
| Caller-supplied `CoroutineScope` | The runtime creates a child job inside it. Closing the runtime cancels that child job only; the caller's scope stays active |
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
| Worker threw | `onTaskStarted`, then `onTaskCompleted(success = false)` and `onTaskFailed` |
| Worker factory failed or the worker is unknown | `onTaskFailed` only: no worker ran |
| Execution was cancelled | No event: the worker did not complete |

The events carry the backend id as `platform`, so a consumer can tell which backend produced
them. Chain events (`onChainCompleted`, `onChainFailed`, `onChainSkipped`) stay backend-specific:
only the backend that owns the chain engine knows when a chain completed or was skipped.
Scheduling events of a backend (durable enqueue commit, claim, lease expiry, reconciliation)
are backend diagnostics and must not be mixed into the runtime worker lifecycle.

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

