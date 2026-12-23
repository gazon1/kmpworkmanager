# Legacy facade to backend SPI behaviour mapping

- Date: 2026-12-23
- Issues: [#7](https://github.com/gazon1/kmpworkmanager/issues/7),
  [#6](https://github.com/gazon1/kmpworkmanager/issues/6),
  [#32](https://github.com/gazon1/kmpworkmanager/issues/32),
  [#33](https://github.com/gazon1/kmpworkmanager/issues/33)
- Scope: every default, no-op, placeholder or lossy fallback of the legacy
  `BackgroundTaskScheduler` contract and of its adapters, and the explicit SPI behaviour that
  replaces it.

The legacy contract keeps its defaults: existing third-party implementations of
`BackgroundTaskScheduler` still compile and still run. The defaults are a *migration surface*,
not the SPI behaviour. New code should use the strict SPI view
(`runtime.operations`), where every operation returns an explicit
`BackendResult.Success`, `BackendResult.Rejected`, `BackendResult.Unsupported` or
`BackendResult.Failure`.

## 1. Legacy defaults in `BackgroundTaskScheduler`

| Legacy member | Legacy behaviour | SPI behaviour | Migration |
|---|---|---|---|
| `cancelByTag(tag)` | No-op default that cancels nothing and logs one WARN per implementation class | `BackendResult.Unsupported(TAG_CANCELLATION)` when the backend does not declare the capability; `BackendResult.Success(Unit)` acknowledges the cancellation request when it does | Call `runtime.operations.cancelByTag(tag)` and handle `Unsupported` explicitly |
| `cancelByWorkerClass(workerClassName)` | No-op default that cancels nothing and logs one WARN per implementation class | `BackendResult.Unsupported(WORKER_TYPE_CANCELLATION)` or `BackendResult.Success(Unit)` | Call `runtime.operations.cancelByWorkerKey(workerClassName)` |
| `observeTaskState(id)` | Emits a single `TaskState.Unknown` and completes | `BackendResult.Unsupported(TASK_STATE_OBSERVATION)` when unsupported; a supported observation returns `BackendResult.Success(flow)`. `TaskState.Unknown` inside a supported flow means "this id is unknown to the backend", never "the operation is unsupported" | Use `runtime.operations.observeTaskState(id)` and distinguish `Unsupported` from a flow that starts with `Unknown` |
| `queryTasks(tags, workerClassNames, states)` | Returns an empty list | `BackendResult.Unsupported(TASK_QUERY)` when unsupported; a supported query with no matches returns `BackendResult.Success(emptyList())` | Use `runtime.operations.queryTasks(query)` |
| `cancel(id)`, `cancelAll()` | Abstract, no default | `BackendResult.Unsupported(TASK_CANCELLATION)` / `BackendResult.Unsupported(ALL_TASK_CANCELLATION)` when unsupported | Use `runtime.operations.cancel(...)` |
| `enqueue(...)` | Abstract, returns `ScheduleResult` | `BackendResult.Success(ScheduleReceipt)`; `Rejected(OS_POLICY, QUOTA, DEADLINE_ALREADY_PASSED, ...)`; `Unsupported(capability)`; `Failure(cause)` | Use `runtime.operations.enqueue(request)` |
| `enqueueChain(chain, id, policy)` | Abstract, returns `Unit` | `BackendResult.Success(ScheduleReceipt)`; `Rejected(INVALID_REQUEST)` for an empty chain or a blank worker key; `Unsupported(TASK_CHAINS)` | Use `runtime.operations.enqueueChain(request)` |
| `flushPendingProgress()` | Abstract, no result | `BackendResult.Unsupported(CHAIN_PROGRESS)` when unsupported | Use `runtime.operations.flushPendingProgress()` |
| `getExecutionHistory(limit)` / `clearExecutionHistory()` | Abstract, no result | `BackendResult.Unsupported(EXECUTION_HISTORY)` when unsupported; `Rejected(INVALID_REQUEST)` for a negative limit | Use `runtime.operations.getExecutionHistory(limit)` |

## 2. Adapter behaviour that used to be silent

| Adapter behaviour | Legacy path | SPI path |
|---|---|---|
| Android progress flush | `NativeTaskScheduler.flushPendingProgress()` is an empty no-op | `BackendResult.Unsupported(CHAIN_PROGRESS)`: the Android backend does not declare the capability, so the no-op is never reported as success |
| Exact alarms with WorkManager-only features | The exact alarm path silently dropped tags, deadlines and constraints | `BackendResult.Unsupported(<capability>)` with the message "Exact alarms bypass WorkManager constraints, tags and deadlines" |
| `allowWhileIdle` on a non-exact trigger | The constraint was ignored for WorkManager work | `BackendResult.Unsupported(ALLOW_WHILE_IDLE)`: "Only exact alarms support allowWhileIdle" |
| Periodic work with a deadline | The deadline was ignored | `BackendResult.Unsupported(TASK_DEADLINE)`: a periodic task repeats indefinitely, so a one-shot deadline has no meaning |
| A deadline that already passed | The task was accepted and then skipped by the platform | `BackendResult.Rejected(DEADLINE_ALREADY_PASSED)` before the backend is called |
| Observation of an exact alarm | The state was reported as unknown although the platform cannot answer it | `BackendResult.Unsupported(TASK_STATE_OBSERVATION)`: AlarmManager does not expose worker state |
| `ScheduleResult.REJECTED_OS_POLICY` | One bucket for registration and storage errors | `BackendResult.Rejected(OS_POLICY)`; a backend may return a more specific reason such as `STORAGE_UNAVAILABLE` or `QUOTA` |
| `ScheduleResult.THROTTLED` | Throttled result | `BackendResult.Rejected(QUOTA)` |
| `ScheduleResult.DEADLINE_ALREADY_PASSED` | Deadline result | `BackendResult.Rejected(DEADLINE_ALREADY_PASSED)` |

## 3. Process-wide compatibility state

The legacy facade has process-wide state that the strict SPI does not use. It exists only for the
built-in platform path, whose workers are created by the operating system outside any runtime:

| State | Consumers | Strict SPI behaviour |
|---|---|---|
| `TaskEventManager` global store | `BaseKmpWorker`, `DefaultAlarmReceiver` and the retired iOS executor emit completion events from OS-created workers, outside any runtime coroutine | The injected runtime owns its `EventStore` and publishes to its own `completionEvents` flow. It never installs or reads the global store |
| `KmpWorkManagerRuntime` telemetry hook | The same OS-created workers | The injected runtime owns its `TelemetryHook` and reports the worker lifecycle itself |
| `KmpWorkManagerRuntime` execution history store | The same OS-created workers and `NativeTaskScheduler` | Execution history is a backend operation: `runtime.operations.getExecutionHistory(limit)` reads the history of that runtime's backend only |
| `KmpWorkManagerRuntime` battery threshold | `BaseKmpWorker` battery guard | The battery threshold is part of the runtime `BackendConfiguration` handed to the backend at start |

## 4. Migration path

1. Keep using `BackgroundTaskScheduler` if you must: its defaults and results are unchanged.
2. Move to `runtime.operations` for new code. It is the strict view and never returns a silent
   no-op.
3. `BackendResult.Unsupported` is not an error in the caller: it tells the caller that this
   backend cannot do this. The facade view converts it into
   `UnsupportedBackendCapabilityException` for callers that cannot express the outcome.
4. Deprecation and removal of the legacy defaults belong to a separate compatibility or
   major-version change and are out of scope here.

