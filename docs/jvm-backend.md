# JVM backend (`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm`)

The in-process backend for JVM Desktop applications. It implements the published Core SPI v1
(`PlatformBackend`) and depends on `com.github.gazon1.kmpworkmanager:kmpworkmanager-core` only.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.1.0")
}
```

> **A durable variant exists.** `kmpworker-jvm-durable` is a **separate, opt-in** artifact that
> persists its registrations in a database the caller owns and reconciles them when the
> application starts again. It implements the same SPI, it does not change this backend, and
> its guarantees are its own - see [the durable JVM backend](jvm-durable-backend.md) and
> [ADR-003](decisions/2026-12-24-durable-jvm-backend.md).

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
| `KEEP` keeps the schedule | `ExistingPolicy.KEEP` on an *active* task id does not reset its schedule. A task that succeeded, failed or was cancelled is not an active schedule any more - `KEEP` arms it again. |
| `UPDATE` changes the payload | `ExistingPolicy.UPDATE` on an active task id changes the payload without resetting its timer. It applies to the runs that come next - never to the execution that is already running, and never to its retries. |
| Immediate runs are independent | `JvmBackend.runNow(id)` runs a registered task without touching its recurring schedule. A request during a running *immediate* execution is coalesced into it; a request during a running *scheduled* execution shares its one follow-up. |
| One execution per task | A task id is never executed twice at the same time - not by two run-nows, not by a run-now next to the recurring loop, and not across a replacement. |
| Cooperative cancellation | Cancelling a task cancels its loop and asks the running worker to stop; the worker decides how fast it stops. |
| Exception isolation | A failing worker is recorded as a failure and retried according to the retry policy; it never takes the backend's scope down. |
| No catch-up burst | The next run is measured from the end of the previous one, so a machine that slept for a day does not fire a burst of catch-up runs. |
| Honest flex window | A periodic task with a flex window runs in the second half of that window of every period. |
| Honest chain retry | A chain worker that asks for a retry is retried on its own; the workers that already succeeded are not run again. |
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
| `IMMEDIATE_EXECUTION` | `BEST_EFFORT` | `runNow()` can start a registered standalone task. |
| `EXECUTION_OUTCOME_OBSERVATION` | `BEST_EFFORT` | The outcome of one execution can be awaited while the process lives; the outcomes are gone when it exits. |
| `FOLLOW_UP_SCHEDULING` | `GUARANTEED` | Exactly one follow-up execution per task identity, started only after the running execution has physically exited. |
| `TASK_TAGS` | `GUARANTEED` | Tags are held in memory for the lifetime of the process. |
| `TASK_DEADLINE` | `BEST_EFFORT` | A task whose deadline passed is skipped instead of executed - a run-now does not start it either. |
| `TASK_CANCELLATION` | `BEST_EFFORT` | Cancels the loop and requests cooperative cancellation of a running worker. |
| `ALL_TASK_CANCELLATION` | `BEST_EFFORT` | Cancels every task this backend registered. |
| `TAG_CANCELLATION` | `BEST_EFFORT` | Cancels the tasks carrying the tag, in memory. |
| `WORKER_TYPE_CANCELLATION` | `BEST_EFFORT` | Cancels the tasks running the worker key, in memory. |
| `TASK_STATE_OBSERVATION` | `GUARANTEED` | In-memory state, valid for the lifetime of the process. |
| `TASK_QUERY` | `GUARANTEED` | In-memory registry, valid for the lifetime of the process. |
| `EXECUTION_HISTORY` | `BEST_EFFORT` | In-memory history; it is gone when the process exits. |
| `TASK_CHAINS` | `BEST_EFFORT` | Steps run in order, the workers of one step run in parallel; a worker that asks for a retry is retried on its own, the chain is not run again. |
| `CALENDAR_RECURRENCE` | `BEST_EFFORT` | Runs at a wall-clock boundary, in-process: the boundary comes from Core's `RecurrenceCalculator`, the wait is a coroutine timer. No exact wall-clock guarantee while the process sleeps or the system clock is changed - missed boundaries are not replayed and a timer that was already pending may fire late. See [Calendar recurrence](#calendar-recurrence). |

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

`TaskTrigger.Periodic(intervalMs)` is a **fixed interval**. It fires every `intervalMs`,
measured from the end of the previous run, so a long run shifts the next one instead of
piling catch-ups on it. With `runImmediately = false` the first run waits for the first
period, as the SPI defines it.

### The flex window

`TaskTrigger.Periodic(flexMs = ...)` narrows the moment of the run inside each period, and
this backend honours it - it declares `PERIODIC_FLEX`, so the promise has to be real:

- The flex window is the last `flexMs` of the period. The run is placed in the **second half**
  of that window, so the wait between two runs is `intervalMs - flexMs / 2`.
- The wait is measured from the **end of the previous run**, so a long run shifts the cadence
  instead of producing a burst of catch-up runs.
- A task with `runImmediately = false` waits for the flex window of its first period too - the
  first run lands in the same place in the period as every later one.
- A `flexMs` that is not between 1 ms and the interval is **rejected** with
  `BackendResult.Rejected(INVALID_REQUEST)`. It is not clamped: a clamped window is a window
  the caller did not ask for.

A flex window is a window of *this* period. It is not a wall-clock recurrence:
`Periodic(24h)` is not "daily at 03:00".

### Calendar recurrence

The backend can repeat a task at a wall-clock time - "every day at 03:00", "every Monday at
09:00". The calendar arithmetic is **Core's**: `RecurrenceRule` names the rule and
`RecurrenceCalculator` calculates the next boundary. This backend keeps the timer lifecycle
and asks Core when the next boundary is - there is no second copy of the arithmetic here.

The SPI trigger set is unchanged: there is no `TaskTrigger.Daily` and no `TaskTrigger.Weekly`,
and the SPI major version is still 1. A recurring task is requested with the backend-specific
request:

```kotlin
backend.enqueueRecurrence(
    BackendRecurrenceRequest(
        id = "nightly",
        rule = RecurrenceRule.Daily(3, 0),
        zone = TimeZone.of("Europe/Berlin"),
        workerKey = "SyncWorker"
    )
)
```

The decision - and why the trigger contract stays as it is - is recorded in
[ADR-002](decisions/2026-12-23-core-calendar-recurrence.md).

The rules a caller can rely on:

- **Strictly after.** The next boundary is always after now, never equal to it.
- **Wall clock, not elapsed time.** A day that is 23 or 25 hours long still has exactly one
  03:00. `Periodic(24h)` is not "daily at 03:00".
- **The zone is explicit.** The zone travels with the request; the machine's default zone is
  never used behind the caller's back. Re-arming a task with another zone moves its boundary.
- **A skipped local time runs late, not never.** In a zone that jumps from 02:00 to 03:00, a
  daily 02:30 task runs at 03:30 local that day - the wall-clock time is shifted forward by the
  length of the gap.
- **A repeated local time runs at the first pass.** In a zone that repeats 02:00 to 03:00, a
  daily 02:30 task runs at the first 02:30, not at the second one an hour later.
- **Missed boundaries are not replayed, but a pending timer may fire late.** The scheduler
  never builds a backlog: a wall clock that jumps forward while the timer is still waiting does
  not replay the boundaries it passed. The timer that was already pending fires once -
  possibly after the wall-clock boundary it was armed for - and the boundary after that run is
  derived from the clock of that moment. A JVM or an operating system that suspends the process
  for hours therefore produces one late run, not a burst and not a lost day.
- **The successor is derived after the run.** A run that takes longer than the period does not
  move the next boundary: the boundary stays on the wall clock.
- **`KEEP` keeps the boundary.** Re-arming the same id under `KEEP` keeps the existing loop
  and its timer; the boundary does not move to the rule that was asked for.

## Run now

`JvmBackend.runNow(id)` is the counterpart of a recurring schedule: "something changed
locally, deliver it now". It runs a registered task without touching its schedule.

The rule that makes it safe is **one execution per task**: a task id is never executed twice at
the same time. That covers the recurring loop, the run-nows and a replacement - a worker of a
replaced generation that is still winding down keeps the next execution waiting.

What a caller sees:

| Situation | What happens |
| --- | --- |
| The task is waiting for its next period | The worker runs at once. The recurring schedule is not touched. |
| An immediate run is waiting to start | The request is **coalesced** into the same execution ID. |
| An immediate run is running | The request is **coalesced** into that execution ID: the running execution satisfies it and no second execution starts. |
| A scheduled (recurring) execution is running | The request is **queued**. Run-now requests during that execution share the ID of its one successor. |
| The task was cancelled | The call is refused: a cancelled task stays cancelled. |
| The deadline of the task has passed | The call is refused with `BackendResult.Rejected(DEADLINE_ALREADY_PASSED)`. |
| The backend is closed | The call is refused with `BackendResult.Rejected(BACKEND_NOT_READY)`. |

The follow-up starts after the running worker exits. Once it starts, it can have one
successor of its own. Cancellation, replacement and backend close discard a pending
follow-up. The original interval and calendar boundary still apply.

The deadline of the task applies to a run-now as well: a task whose deadline has passed is stale
work, and a run-now does not start it. The deadline is checked again right before the worker
starts, because the time can pass between the call and the start; a task that got stale in
between is skipped and shows up in the history as a skip.

The other side of the rule is a recurring execution that wakes up while a run-now is in
flight: it waits for that run instead of running the worker a second time at the same moment.
The wait shifts the cadence of that one execution - the next period is measured from its end
- and it never produces a catch-up burst.

## Execution identities

Every execution the backend runs has a stable identity. The receipt of a run-now names it,
and `awaitExecution(executionId)` waits for the terminal outcome of exactly that run:

```kotlin
val receipt = backend.runNow("sync")   // BackendResult.Success(RunNowReceipt)
val executionId = receipt.value.executionId
val outcome = backend.awaitExecution(executionId)   // BackendResult.Success(ExecutionOutcome)
```

The rules:

- **The identity belongs to the run, not to the task.** One task runs many times; only the
  execution identity says which run a waiter is waiting for.
- **Several waiters share one answer.** Cancelling one waiter cancels that waiter only.
- **An unknown identity answers with `ExecutionOutcome.Unknown`** instead of waiting
  forever - never issued, or already pruned from the retention window.
- **The outcomes live in the process.** They are gone when the JVM exits; a caller that
  needs the outcome to survive a restart has to persist it itself. (On Android the
  identity is the id of the WorkManager request, so a caller can reattach to an execution
  after the process was recreated.)

## Time

The backend takes an injectable `java.time.Clock`:

```kotlin
JvmBackend(clock = Clock.fixed(instant, ZoneOffset.UTC))
```

The clock is used for the exact and windowed triggers, for the deadlines and for the execution
history. It is injectable so the timing can be tested without sleeping. The default is
`Clock.systemUTC()`.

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

The caller's scope is also the lifetime of the backend's work: cancelling it cancels the
backend's loops with it. The backend then refuses new work with
`BackendResult.Rejected(BACKEND_NOT_READY)` instead of handing out a receipt for a task that
can never run. The backend never cancels the caller's scope itself.

## Consuming it locally

The artifact is published as `dev.brewkits:kmpworkmanager-jvm`, and the JVM-specific variant
as `dev.brewkits:kmpworkmanager-jvm-jvm`. Gradle selects the variant through the module
metadata, so a consumer declares the *root* coordinate and Core comes in transitively:

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm:4.0.0")
}
```

The local workflow needs no signing key and no Maven Central publication:

```sh
./gradlew verifyMavenStaging      # publishes into build/maven-central-staging
```

`build/maven-central-staging` is then a plain local Maven repository - point a consumer at it
and use the version from `VERSION_NAME` in `gradle.properties`. The repository contains an
isolated consumer that does exactly this, and the check it runs proves that the JVM variant
was selected and that Core was resolved transitively. It needs a JDK only: no Android SDK and
no Apple tooling. See [the sample](../samples/jvm-backend/README.md) for the step-by-step
workflow.

## See also

- [The durable JVM backend](jvm-durable-backend.md) - the opt-in backend that persists its
  registrations in a caller-owned database.
- [Module README](../kmpworker-jvm/README.md) - coordinates, usage, samples.
- [Core SPI and runtime](../kmpworker-core/README.md) - the contract this backend implements.
- [SPI ADR](decisions/2026-12-23-platform-backend-spi.md) - why the capability contract exists.
- [JVM backend sample](../samples/jvm-backend/README.md) - the local Maven consumer workflow.
