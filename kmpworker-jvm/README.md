# KMP WorkManager JVM Backend

The official in-process backend for JVM Desktop applications. It implements the
published [Core SPI v1](../kmpworker-core/README.md) (`PlatformBackend`) and depends on
`dev.brewkits:kmpworkmanager-core` only - no Android facade, no native engine, no DI
framework.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm:3.5.0")
}
```

## Usage

```kotlin
val runtime = BackendRuntime.create(
    backend = JvmBackend(), // optionally: JvmBackend(clock = Clock.systemUTC(), zone = ZoneId.of("UTC"))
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

Wall-clock recurrence (the SPI trigger set has no calendar variant) is exposed next to the
SPI:

```kotlin
backend.enqueueCalendar(
    BackendTaskRequest(id = "nightly", trigger = TaskTrigger.OneTime(), workerKey = "SyncWorker"),
    JvmCalendarSchedule.Daily(atHour = 3, atMinute = 0),
)
```

`JvmBackend.runNow(taskId)` runs a registered task immediately without touching its
schedule; a recurring task can be armed *and* run right away. A run-now asked for while an
execution of that task is already in flight - the recurring loop's or an earlier run-now's -
is satisfied by that execution instead of running the worker twice at once.

## What it does and does not do

- Work runs **inside the consumer's JVM process**. A schedule armed here is armed in memory
  only: nothing is persisted, and a task whose window passed while the process was closed
  is not replayed on the next start. Re-arm on start, or use a durable backend.
- Recurring loops are coroutine-owned, keyed by task id, and there is exactly one loop per
  task identity. `KEEP` does not reset an existing schedule, a `runNow` does not disturb a
  recurring schedule, and cancellation of a running worker is cooperative.
- The next boundary is re-derived from the injected `Clock` and `ZoneId` after every run, so
  a machine that slept for a day wakes up on the next boundary instead of firing a burst of
  catch-ups.
- `close()` cancels the backend's own loops and leaves a caller-supplied scope alone.

The full capability table, including the operations this backend deliberately does not
support, is in [docs/jvm-backend.md](../docs/jvm-backend.md).

## Calendar arithmetic and issue #9

The recurrence arithmetic behind JvmCalendarSchedule is an **integration boundary with
[#9](https://github.com/gazon1/kmpworkmanager/issues/9)**, which makes Core the owner of the
shared calendar recurrence math. The helper this backend uses for it is internal, so it is
not part of the published API and cannot compete with the Core contract. When the Core
contract lands, the internal helper is deleted and the backend calls the Core helper instead.

The SPI trigger set is untouched by this: there is no TaskTrigger.Daily or
TaskTrigger.Weekly, and the SPI major version is unchanged.

## Samples and tests

The [JVM backend sample](../samples/jvm-backend) consumes the published Maven coordinates
and runs against the staged publication:

```sh
scripts/test-jvm-backend-consumer.sh
```

The ported scheduler tests live in `src/jvmTest` and use `kotlinx-coroutines-test` virtual
time (bounded `advanceTimeBy` + `runCurrent`, never `advanceUntilIdle`).
