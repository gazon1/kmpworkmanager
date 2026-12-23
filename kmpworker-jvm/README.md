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
schedule; a recurring task can be armed *and* run right away. A run-now asked for while an
execution of that task is already in flight - the recurring loop's or an earlier run-now's -
is **coalesced** into that execution instead of running the worker twice at once. Several
run-nows during one execution are all coalesced into that single execution. A recurring
execution that wakes up while a run-now is in flight waits for it: a task id is never
executed twice at the same time.

## What it does and does not do

- Work runs **inside the consumer's JVM process**. A schedule armed here is armed in memory
  only: nothing is persisted, and a task whose window passed while the process was closed
  is not replayed on the next start. Re-arm on start, or use a durable backend.
- Recurring loops are coroutine-owned, keyed by task id, and there is exactly one loop per
  task identity. `KEEP` does not reset an existing schedule, a `runNow` does not disturb a
  recurring schedule, and cancellation of a running worker is cooperative.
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
- `close()` cancels the backend's own loops and leaves a caller-supplied scope alone.

The full capability table, including the operations this backend deliberately does not
support, is in [docs/jvm-backend.md](../docs/jvm-backend.md).

## Calendar recurrence and issue #9

This backend has **no calendar recurrence**. [Issue
[#9](https://github.com/gazon1/kmpworkmanager/issues/9) makes Core the owner of the shared
calendar recurrence arithmetic, and a backend that keeps its own copy would be a second,
competing implementation of the same contract. Until Core publishes that contract there is
nothing to implement here.

The SPI trigger set is untouched by this: there is no `TaskTrigger.Daily` or
`TaskTrigger.Weekly`, and the SPI major version is unchanged. When the Core contract lands,
the backend consumes the Core helper and keeps owning the timer lifecycle.

This is a **follow-up tracked in [#9](https://github.com/gazon1/kmpworkmanager/issues/9)**: the
calendar recurrence of this backend waits for the Core contract, and the remaining work is a
single integration step - consume the Core helper in the engine and map it onto the loop.
Until then the backend publishes no calendar API at all.

## Samples and tests

The [JVM backend sample](../samples/jvm-backend) consumes the published Maven coordinates
and runs against the staged publication:

```sh
scripts/test-jvm-backend-consumer.sh
```

The ported scheduler tests live in `src/jvmTest` and use `kotlinx-coroutines-test` virtual
time (bounded `advanceTimeBy` + `runCurrent`, never `advanceUntilIdle`).
