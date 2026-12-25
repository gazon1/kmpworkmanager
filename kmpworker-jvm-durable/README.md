# KMP WorkManager Durable JVM Backend

The **opt-in** durable backend for JVM Desktop applications. It implements the published
[Core SPI v1](../kmpworker-core/README.md) (`PlatformBackend`) and depends on
`com.github.gazon1.kmpworkmanager:kmpworkmanager-core` and `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm` only - no Android
facade, no native engine, no DI framework.

The [in-process JVM backend](../kmpworker-jvm/README.md) is still the default and is not
changed by this module. This one exists for the application that needs a schedule to
**survive the process**.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.0.0")
    implementation("org.xerial:sqlite-jdbc:3.55.0.0") // the consumer supplies the JDBC driver
}
```

## Usage

```kotlin
val dataSource = /* the consumer's JDBC DataSource */
val backend = DurableJvmBackend(
    dataSource = dataSource,
    config = DurableBackendConfig(
        threads = 4,
        pollingInterval = Duration.ofMillis(200),
        heartbeatInterval = Duration.ofSeconds(1),
        missedHeartbeatsLimit = 4,
    ),
)
val runtime = BackendRuntime.create(backend = backend, workerFactory = MyWorkerFactory())
try {
    runtime.operations.enqueue(
        BackendTaskRequest(
            id = "daily-sync",
            trigger = TaskTrigger.OneTime(initialDelayMs = 0),
            workerKey = "SyncWorker",
            isIdempotent = true,
        )
    )
} finally {
    runtime.close()
}
```

The `DataSource` belongs to the caller: the backend closes its scheduler and nothing else.
The borrowed connections must have `autoCommit = true` - the backend validates this at
startup and refuses to start otherwise.

## What it does and does not do

- A registration is **committed before the receipt is returned**. A receipt is never a
  promise about work that was only queued in memory.
- A registration **survives the process**. A new backend against the same database finds the
  due registrations and reconciles the interrupted ones.
- The execution is **at-least-once, never exactly-once**. `isIdempotent = true` is the
  caller's assertion that the work may be repeated; interrupted non-idempotent work is
  reported as interrupted instead of being replayed.
- A **chain** keeps its checkpoint across process deaths: the checkpoint counts the stages of
  the original chain, the output of the last completed stage is restored with it, and the
  idempotency of the **stage** that was interrupted decides whether the chain is replayed.
- The supported deployment model is **one backend owner per database**. There is no
  multi-instance capability.
- The **worst-case recovery delay** is the lease:
  `heartbeatInterval × missedHeartbeatsLimit + pollingInterval` - 1 s × 4 + 0.2 s ≈ 4.2 s
  with the defaults.
- `close()` stops the local polling and execution. It is **not** a purge: the committed
  schedules and the chain checkpoints stay.
- `BOOT_RECOVERY` is **not** advertised: nothing starts a JVM after an operating system
  reboot.
- The scheduler engine is **pinned** to db-scheduler 17.3.0. The compatibility of that exact
  version - the payload-only update of a periodic registration - is proven by a behavioural
  test that is tied to the pinned version.

## The data at rest

The backend persists the work id, the worker key, the **input JSON**, the trigger, the
constraints, the tags, the deadline, the idempotency assertion, the retry state, the state,
the chain checkpoint, the output of the last completed stage of a chain and the error message
of the last attempt. The input is the caller's data and may hold anything.

- The raw input is **never logged**, and the metadata export does not contain it.
- **Encryption at rest is the consumer's responsibility** - the SQLite JDBC driver does not
  encrypt the file.
- The **retention** removes terminal history only; pending, retrying and unresolved work is
  never pruned.
- The **backup** of a SQLite database in WAL mode is `VACUUM INTO`; copying the main file
  alone while it is live is not safe.
- A **corrupt** database fails the startup; it is never silently recreated.

## Samples and tests

The module's own test suite runs against a real SQLite **file** and spawns a real child JVM
for the process-crash cases. Run it with:

```bash
./gradlew :kmpworker-jvm-durable:test
```

The full documentation is [docs/jvm-durable-backend.md](../docs/jvm-durable-backend.md), and
the decisions are recorded in
[ADR-003](../docs/decisions/2026-12-24-durable-jvm-backend.md); the consistency model of the
two stores is [ADR-004](../docs/decisions/2026-12-25-durable-storage-consistency.md).
