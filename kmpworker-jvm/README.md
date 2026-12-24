# KMP WorkManager JVM Backend

The official in-process backend for JVM Desktop applications. It implements the
published [Core SPI v1](../kmpworker-core/README.md) (`PlatformBackend`) and depends on
`com.github.gazon1.kmpworkmanager:kmpworkmanager-core` only - no Android facade, no native engine, no DI
framework.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.0.0")
}
```

## Usage

```kotlin
val runtime = BackendRuntime.create(
    backend = JvmBackend(), // optionally: JvmBackend(clock = Clock.systemUTC())
    workerFactory = MyWorkerFactory(),
)
try {
    runtime.operations.enqueue(
        BackendTaskRequest(
            id = "daily-sync",
            trigger = TaskTrigger.OneTime(initialDelayMs = 0),
            workerKey = "SyncWorker",
        )
    )
} finally {
    runtime.close()
}
```

`JvmBackend.runNow(taskId)` runs a registered task immediately without touching its
schedule; a recurring task can be armed *and* run right away. A task id is never executed
twice at the same time, and a request is never lost:

- A run-now asked for while a **recurring** execution of that task is in flight is **queued**
  behind it: the recurring worker may already have read its data, so it cannot satisfy the
  request. The queued run starts as soon as the recurring execution is over, and several
  run-nows during one recurring execution are coalesced into that single run.
- A run-now asked for while another **run-now** of that task is in flight is **coalesced**
  into it.
- A recurring execution that wakes up while a run-now is in flight waits for it.

A cancelled task stays cancelled, and a task whose deadline has passed is not started by a
run-now either.

## What it does and does not do

- Work runs **inside the consumer's JVM process**. A schedule armed here is armed in memory
  only: nothing is persisted, and a task whose window passed while the process was closed
  is not replayed on the next start. Re-arm on start, or use a durable backend.
- Recurring loops are coroutine-owned, keyed by task id, and there is exactly one loop per
  task identity. `KEEP` does not reset an existing schedule, a `runNow` does not disturb a
  recurring schedule, and cancellation of a running worker is cooperative.
- `KEEP` and `UPDATE` only keep an *active* registration: a task that succeeded, failed or was
  cancelled is not a schedule any more, so both arm it again. `UPDATE` changes the payload of
  the runs that come next - the execution that is already running keeps the plan it started
  with, retries included.
- The next run is measured from the end of the previous one, so a machine that slept for a
  day wakes up on the next period instead of firing a burst of catch-ups.
- A periodic task with a flex window runs in the second half of that window of every period;
  a `flexMs` outside `1..intervalMs` is rejected instead of clamped.
- A chain worker that asks for a retry is retried on its own, with its own retry policy; the
  workers that already succeeded are not run again. A worker whose deadline passed is
  skipped, and the stages that depend on it do not run.
- A request that carries a system constraint the backend cannot observe (network, charging,
  battery, storage, device-idle, allow-while-idle) is rejected with `BackendResult.Unsupported`
  instead of being accepted without the constraint.
- `close()` cancels the backend's own loops and leaves a caller-supplied scope alone. The
  other way round it is strict: cancelling the caller's scope cancels the backend's work with
  it, and the backend then refuses new tasks with `BackendResult.Rejected(BACKEND_NOT_READY)`
  instead of handing out a receipt for work that can never run.

The full capability table, including the operations this backend deliberately does not
support, is in [docs/jvm-backend.md](../docs/jvm-backend.md).

## Calendar recurrence

The backend can repeat a task at a wall-clock time - "every day at 03:00", "every Monday at
09:00". The calendar arithmetic is **Core's**: `RecurrenceRule` names the rule and
`RecurrenceCalculator` calculates the next boundary, with the current time and the time zone as
explicit inputs. This backend keeps the timer lifecycle and asks Core when the next boundary is,
so there is no second copy of the arithmetic here. The rules - strict future, the explicit
zone, the daylight-saving behaviour, and the fact that missed boundaries are not replayed - are
in [docs/jvm-backend.md](../docs/jvm-backend.md) and in
[ADR-002](../docs/decisions/2026-12-23-core-calendar-recurrence.md).

The SPI trigger set is untouched by this: there is no `TaskTrigger.Daily` or
`TaskTrigger.Weekly`, and the SPI major version is unchanged. A recurring task is requested
with the backend-specific `BackendRecurrenceRequest`:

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

## Samples and tests

The [JVM backend sample](../samples/jvm-backend) consumes the published Maven coordinates
and runs against the staged publication:

```sh
scripts/test-jvm-backend-consumer.sh
```

The ported scheduler tests live in `src/jvmTest` and use `kotlinx-coroutines-test` virtual
time (bounded `advanceTimeBy` + `runCurrent`, never `advanceUntilIdle`).
