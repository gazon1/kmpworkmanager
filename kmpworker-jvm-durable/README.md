# KMP WorkManager Durable JVM Backend

The **opt-in** durable backend for JVM Desktop applications. It implements the published
[Core SPI v1](../kmpworker-core/README.md) (`PlatformBackend`) as a JVM-friendly facade over
the cross-platform **Room Scheduler Engine** (`kmpworker-room-durable`).

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm-durable:<version>")
    // The caller owns the RoomDatabase and supplies the driver:
    implementation("androidx.room3:room3-runtime:3.0.3")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
}
```

## Usage

```kotlin
val database = /* the consumer's RoomDatabase; the consumer owns, migrates and closes it */
val backend = DurableJvmBackend(
    database = database,
    config = DurableBackendConfig(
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

The Room database belongs to the caller: the backend closes only its own scheduler resources,
never the database, and never deletes committed work. The scheduler tables are scheduler-owned
and migrated through Room's public connection/transaction API.

## What it does and does not do

- A registration is **committed in one Room transaction before the receipt is returned**.
- A registration **survives the process**; a new backend over the same database recovers due,
  interrupted and retrying work. The db-scheduler `scheduled_tasks` table of a 4.x database is
  adopted (`kmp-work` rows only; foreign rows preserved) without losing work.
- The execution is **at-least-once, never exactly-once**. Interrupted idempotent work is
  replayed with the attempt counted; interrupted non-idempotent work is reported as
  `INTERRUPTED` and not replayed.
- A **chain** keeps its checkpoint and last confirmed output across process deaths; an
  interrupted non-idempotent stage is not replayed.
- **Run-now** (`STARTED`/`COALESCED`/`QUEUED`), one **follow-up** per identity and
  **`awaitExecution`** outcomes are supported and persisted.
- The supported deployment model is **one engine owner per database**. A second live owner is
  refused with `DurableOwnershipException`; a crashed owner is replaced after its owner lease
  expires. Multi-process/cluster scheduling is not advertised.
- **No db-scheduler, JDBC or Xerial dependency** remains. The engine runs on Room 3 with the
  caller's Room driver.
- `close()` stops local polling/execution and releases the owner lease; it is **not** a purge.
- `BOOT_RECOVERY` is **not** advertised: nothing starts a JVM after an OS reboot.
- Raw worker input is never logged or included in `exportMetadata()`. Retention prunes
  terminal history only.

The capability table lives in `durableJvmBackendCapabilities` (shared with the Room backend).

## Samples and tests

```bash
./gradlew :kmpworker-jvm-durable:test
./scripts/test-jvm-durable-backend-consumer.sh
```

The full documentation is [docs/jvm-durable-backend.md](../docs/jvm-durable-backend.md). The
decisions and reports are:
[ADR-005](../docs/decisions/2026-12-25-room-scheduler-engine.md),
[production invariant matrix](../docs/decisions/2026-12-25-room-production-invariant-matrix.md),
[implementation report](../docs/decisions/2026-12-25-room-engine-implementation.md) and
[differential conformance report](../docs/decisions/2026-12-25-room-differential-conformance.md).
