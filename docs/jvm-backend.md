# JVM backend (`dev.brewkits:kmpworkmanager-jvm`)

The in-process backend for JVM Desktop applications. It implements the published Core SPI v1
(`PlatformBackend`) and depends on `dev.brewkits:kmpworkmanager-core` only.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm:3.5.0")
}
```

## In-process semantics

**Everything this backend schedules dies with the JVM process.** There is no schedule file, no
database, no recovery pass, no boot handling. A task armed while the process was alive is
armed in memory only; a task whose window passed while the process was closed is not replayed
on the next start. A consumer that needs durability re-arms on start, or uses a backend that
persists.

What the backend does guarantee, for as long as the process lives:

| Guarantee | Meaning |
| --- | --- |
| One loop per task identity | Recurring loops are keyed by task id; registering the same id again replaces the loop instead of adding a second one. |
| `KEEP` keeps the schedule | `ExistingPolicy.KEEP` on an existing task id does not reset its schedule. |
| Immediate runs are independent | `JvmBackend.runNow(id)` runs a registered task without touching its recurring schedule. A second call while a run is in flight is satisfied by that run. |
| Cooperative cancellation | Cancelling a task cancels its loop and asks the running worker to stop; the worker decides how fast it stops. |
| Exception isolation | A failing worker is recorded as a failure and retried according to the retry policy; it never takes the backend's scope down. |
| No catch-up burst | The next boundary is re-derived from the clock after every run, so a machine that slept for a day wakes up on the next boundary. |
| Deterministic close | `close()` cancels the backend-owned scope and waits for the loops to finish. It never cancels a scope the caller supplied. |

## Capability table

Guarantees are `BEST_EFFORT` unless noted. The absent capabilities are the honest part of the
table: an absent capability means the operation is rejected with
`BackendResult.Unsupported(capability)` instead of being silently ignored.

### Supported

| Capability | Guarantee | In-process meaning |
| --- | --- | --- |
| `ONE_TIME` | `BEST_EFFORT` | Runs once while the process lives; a task armed after the process ends never runs. |
| `PERIODIC` | `BEST_EFFORT` | Fixed interval between runs, measured from the end of the previous run. |
| `EXACT_TIME` | `BEST_EFFORT` | Runs at the requested instant while the process lives; no operating system wakes it. |
| `WINDOWED` | `BEST_EFFORT` | Runs at the start of the window; the window end acts as the deadline. |
| `PERIODIC_FLEX` | `BEST_EFFORT` | The run is placed in the second half of the flex window of each period. |
| `IMMEDIATE_EXECUTION` | `BEST_EFFORT` | One-time tasks start without waiting for a scheduler tick. |
| `TASK_TAGS` | `GUARANTEED` | Tags are held in memory for the lifetime of the process. |
| `TASK_DEADLINE` | `BEST_EFFORT` | A task whose deadline passed is skipped instead of executed. |
| `TASK_CANCELLATION` | `BEST_EFFORT` | Cancels the loop and requests cooperative cancellation of a running worker. |
| `ALL_TASK_CANCELLATION` | `BEST_EFFORT` | Cancels every task this backend registered. |
| `TAG_CANCELLATION` | `BEST_EFFORT` | Cancels the tasks carrying the tag, in memory. |
| `WORKER_TYPE_CANCELLATION` | `BEST_EFFORT` | Cancels the tasks running the worker key, in memory. |
| `TASK_STATE_OBSERVATION` | `GUARANTEED` | In-memory state, valid for the lifetime of the process. |
| `TASK_QUERY` | `GUARANTEED` | In-memory registry, valid for the lifetime of the process. |
| `EXECUTION_HISTORY` | `BEST_EFFORT` | In-memory history; it is gone when the process exits. |
| `TASK_CHAINS` | `BEST_EFFORT` | Steps run in order, the workers of one step run in parallel; no chain-level retry. |

### Not supported

| Capability | Why | What a consumer gets |
| --- | --- | --- |
| `PERSISTENT_SCHEDULE` | Nothing is written to disk. | The task is armed in memory only. Re-arm on start. |
| `PROCESS_DEATH_RECOVERY` | There is no process to recover into. | A task missed while the process was down is not replayed. |
| `BOOT_RECOVERY` | There is no boot event in a desktop JVM. | Nothing re-arms on start. |
| `CONTENT_URI` | A content URI trigger needs an operating system content resolver. | `BackendResult.Unsupported(CONTENT_URI)`. |
| `DEVICE_IDLE` | There is no OS idle state to observe. | `BackendResult.Unsupported(DEVICE_IDLE)`. |
| `ALLOW_WHILE_IDLE` | The OS flag has no meaning without an OS scheduler. | `BackendResult.Unsupported(ALLOW_WHILE_IDLE)`. |
| `BATTERY_CONSTRAINTS` | No battery state to read. | `BackendResult.Unsupported(BATTERY_CONSTRAINTS)`. |
| `STORAGE_CONSTRAINTS` | No storage-pressure signal. | `BackendResult.Unsupported(STORAGE_CONSTRAINTS)`. |
| `NETWORK_CONSTRAINTS` | Connectivity is not observable without an OS service; use a worker that checks it. | `BackendResult.Unsupported(NETWORK_CONSTRAINTS)`. |
| `UNMETERED_NETWORK_CONSTRAINT` | Same as above. | `BackendResult.Unsupported(UNMETERED_NETWORK_CONSTRAINT)`. |
| `CHARGING_CONSTRAINT` | No charging state to read. | `BackendResult.Unsupported(CHARGING_CONSTRAINT)`. |
| `CHAIN_PROGRESS` | Chain progress flushing is an Android-engine operation. | `BackendResult.Unsupported(CHAIN_PROGRESS)`. |

Constraints are rejected, not ignored: a request that carries a network, unmetered-network,
charging, battery, storage, device-idle or allow-while-idle constraint is refused with the
capability that is missing, so a caller can tell the difference between "not scheduled" and
"scheduled without the constraint I asked for".

## Schedules

Two different promises, kept apart on purpose:

- `TaskTrigger.Periodic(intervalMs)` is a **fixed interval**. It fires every `intervalMs`,
  measured from the end of the previous run, so a long run shifts the next one instead of
  piling catch-ups on it. With `runImmediately = false` the first run is deferred by one
  interval, as the SPI defines it.
- `JvmCalendarSchedule` is a **wall-clock recurrence**. `Daily(atHour, atMinute)` and
  `Weekly(dayOfWeek, atHour, atMinute)` are evaluated in the backend's `ZoneId`, and the next
  boundary is recomputed after every run. A daily task that fired at 03:00 gets tomorrow's
  03:00, never the one it just used. The comparison is on local wall-clock fields, so a DST
  switch does not move the hour of day: a local time that does not exist on the spring-forward
  day is resolved to the far side of the gap, and an ambiguous time on the fall-back day
  resolves to the earlier of the two offsets.

The SPI trigger set has no calendar variant, so the recurrence is exposed next to the SPI on
the backend itself:

```kotlin
backend.enqueueCalendar(
    BackendTaskRequest(id = "nightly", trigger = TaskTrigger.OneTime(), workerKey = "SyncWorker"),
    JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0),
)
```

## Where the calendar arithmetic lives

The recurrence arithmetic is an **integration boundary with
[#9](https://github.com/gazon1/kmpworkmanager/issues/9)**, which moves the shared calendar
recurrence math into Core. Until that contract exists, the JVM backend keeps its own copy of
the arithmetic - and that copy is **internal**:

- The internal helper is not part of the published API, so it cannot become a second public
  calendar contract competing with the one Core will own.
- The published surface of this backend is the *input* type JvmCalendarSchedule and the
  operation enqueueCalendar. The arithmetic behind them is an implementation detail.
- When the Core contract lands, the internal helper is deleted and the backend calls the Core
  helper instead. Nothing else in the backend depends on the arithmetic directly: the backend
  owns the timer lifecycle, Core will own the arithmetic.

No TaskTrigger.Daily or TaskTrigger.Weekly was added to the SPI, and the SPI major version
is unchanged.

## Time and time zone

The backend takes a `java.time.Clock` and a `java.time.ZoneId`:

```kotlin
JvmBackend(clock = Clock.fixed(instant, ZoneOffset.UTC), zone = ZoneId.of("Europe/Berlin"))
```

Both are injectable so the recurrence arithmetic is testable without sleeping, and so a
consumer can pin the zone instead of following the machine's. The defaults are
`Clock.systemUTC()` and `ZoneId.systemDefault()`.

## Lifecycle

```kotlin
val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
val backend = JvmBackend(scope = scope)
// ...
backend.close()   // cancels the backend's own loops; `scope` stays active
```

The backend owns a `SupervisorJob` that is a child of the caller's job when one is supplied,
and it reuses the caller's dispatcher. Cancelling a child job never cancels the parent, so
`close()` cannot take the caller's scope down with it. A failing worker is contained by the
supervisor: it is recorded and retried, and the other loops keep running.

## See also

- [Module README](../kmpworker-jvm/README.md) - coordinates, usage, samples.
- [Core SPI and runtime](../kmpworker-core/README.md) - the contract this backend implements.
- [SPI ADR](decisions/2026-12-23-platform-backend-spi.md) - why the capability contract exists.
