# Durable JVM backend (`dev.brewkits:kmpworkmanager-jvm-durable`)

The **opt-in** durable backend for JVM Desktop, now backed by the cross-platform **Room
Scheduler Engine** (`kmpworkmanager-room-durable`). It implements the same SPI v1 as the
in-process [JVM backend](jvm-backend.md) and reuses the same worker execution and chain
orchestration policy.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-jvm-durable:<version>")
    // The caller owns the RoomDatabase and supplies the Room driver:
    implementation("androidx.room3:room3-runtime:3.0.3")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
}
```

> The in-process `JvmBackend` is unchanged and remains the default for a plain JVM process.
> The durable backend is a separate artifact for applications that need a schedule to survive
> the process. It no longer depends on db-scheduler, JDBC or Xerial.

## What it is

```kotlin
val database = /* the consumer's RoomDatabase (see below) */
val backend = DurableJvmBackend(
    database = database,
    config = DurableBackendConfig(
        pollingInterval = Duration.ofMillis(200),
        heartbeatInterval = Duration.ofSeconds(1),
        missedHeartbeatsLimit = 4
    )
)
val runtime = BackendRuntime.create(backend = backend, workerFactory = myWorkerFactory)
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

The Room Scheduler Engine keeps scheduler state (`kmp_scheduler_task`), KMP metadata
(`kmp_work_meta`, tags, quarantine), the execution ledger (`kmp_work_execution`) and the
single-owner lease (`kmp_scheduler_owner`) in the caller's Room database. Scheduler tables
are created and migrated through Room's public connection/transaction API and are **not**
consumer Room entities.

## Database ownership and migration contract

**The application owns the RoomDatabase.** It builds it, supplies the driver, configures Room
migrations, and closes it.

1. **Explicit Room migrations are required.** Scheduler tables are created and migrated by the
   engine in its own transaction after the database opens. A Room migration preserves them.
2. **The all-tables destructive fallback is prohibited.** `fallbackToDestructiveMigration()`
   and `fallbackToDestructiveMigrationFrom(...)` default to `dropAllTables = true`, which
   drops every non-`sqlite_` table — including scheduler tables and committed work. If a
   destructive fallback is ever allowed it must set `dropAllTables = false`, which preserves
   scheduler tables/rows. The engine fails closed on a missing/unknown scheduler schema rather
   than recreating over durable work.
3. `RoomDatabase.clearAllTables()` clears Room-modelled entity tables only; scheduler tables
   survive.
4. `close()` on the backend stops local polling/execution, releases the owner lease and never
   closes the database or deletes committed work.
5. A scheduler schema version newer than the build understands fails closed with
   `UnsupportedSchemaVersionException`; nothing is migrated, recreated or emptied.
6. **Stop the backend before closing the database.** The engine issues statements from its
   polling and heartbeat coroutines; closing the caller-owned `RoomDatabase` while the backend
   is still running is a host lifetime violation. `runtime.close()` (or `backend.close()`)
   stops the engine; the database can be closed afterwards.

### Upgrading from the shipped db-scheduler 4.x store

The scheduled work of 4.x lived in `scheduled_tasks` (plus `kmp_work_meta`, `kmp_work_tag`,
`kmp_work_quarantine`, `kmp_work_schema` v3). A Room backend opened over that same SQLite file
recognises schema version 3 and migrates it in one Room transaction:

- scheduler rows under task name `kmp-work` are adopted into `kmp_scheduler_task` preserving
  payload bytes, due time, picked/claimed status and version;
- metadata, tags, quarantine, retry deadlines, replay bookkeeping and chain
  checkpoints/outputs are preserved;
- foreign rows (another task name) and the `scheduled_tasks` table itself are **left
  untouched**, never adopted or dropped;
- an interrupted migration rolls back completely and is retried on the next start.

Point the consumer's RoomDatabase at the existing file (no export/import is required). If
the consumer has a fresh Room database, the engine initialises schema version 4 directly.

### Rollback / forward-recovery procedure (observation window)

The switch to Room is controlled (issue #90). During the observation window a consumer can
roll back to the db-scheduler backend, but **two engines must never be owners of the same
database/work at the same time**:

1. Stop the application / close every Room backend instance and confirm
   `kmp_scheduler_owner` is empty.
2. Keep `kmp_scheduler_task`, `kmp_work_execution`, `kmp_scheduler_owner` and the legacy
   `scheduled_tasks` table intact — the Room tables are ignored by the old backend.
3. Work that existed before the switch is still present in `scheduled_tasks`, so the 4.x
   backend can resume it after lowering `kmp_work_schema.version` from `4` back to `3`
   (the additive v4 metadata columns are ignored by 4.x). Work registered after the switch
   exists only in `kmp_scheduler_task`: export/preserve it and re-register it after returning
   to the Room backend; do not expect 4.x to execute it.
4. Never start the 4.x and 5.x backends concurrently on the same file. After the removal of
   db-scheduler (issue #91), rollback to a pre-5.x release uses the same procedure; there is
   no db-scheduler dependency in 5.x.

Rollback triggers include: a migration failure or unresolved-work spike on startup, data-loss
or duplicate-execution reports, or a startup failure tied to the Room engine. The durable
contract (global identity, `KEEP`/`REPLACE`/`UPDATE`, `runNow`, `QUEUE_ONE_FOLLOW_UP`,
`awaitExecution`, retry policy, chains, history) is identical across both engines.

## Guarantees — and what is not guaranteed

- **Registration is one Room transaction** (scheduler row + metadata). A receipt is returned
  only after commit.
- **Persistent schedule**: registrations, payloads, retry deadlines, chain checkpoint/output
  and unresolved records survive process restart.
- **At-least-once, never exactly-once**: a worker interrupted after its external side effect
  may run again. Idempotent work is replayed with the attempt counted; non-idempotent
  ambiguous work is marked `INTERRUPTED` and stays visible rather than replayed.
- **Single-process first release**: one engine owner per Room database. A second live owner is
  refused with `DurableOwnershipException`; a crashed owner is replaced only after its owner
  lease expires, and the stale owner is fenced. Concurrent coroutines in one process are not
  evidence of multi-process safety; multi-process scheduling is not advertised.
- **KMP owns retry policy**: the engine persists absolute retry deadlines and never computes
  policy or retries on its own. Restart/reconciliation never makes work eligible before its
  deadline.
- **Cancellation**: before claim -> durable `CANCELLED` intent + pending row removal in one
  transaction; while a worker is running -> `WORK_ITEM_CURRENTLY_EXECUTING` (never reports a
  running item as stopped). Unknown/already-cancelled ids are idempotent.
- **No worker runs inside a Room connection or transaction**: claims are detached; chain
  progress and terminal transitions are separate guarded transactions.
- **Run-now and follow-ups**: `runNow` returns `STARTED`/`COALESCED`/`QUEUED` with an execution
  id; `QUEUE_ONE_FOLLOW_UP` retains exactly one follow-up started only after the running
  execution exits; `awaitExecution` resolves from the persisted execution ledger.
- **Capabilities** are only what is implemented and proven: `ONE_TIME`, `PERIODIC`,
  `EXACT_TIME`, `WINDOWED`, `PERIODIC_FLEX`, `PERSISTENT_SCHEDULE`,
  `PROCESS_DEATH_RECOVERY`, `TASK_TAGS`, `TASK_DEADLINE`, `TASK_CANCELLATION`,
  `ALL_TASK_CANCELLATION`, `TAG_CANCELLATION`, `WORKER_TYPE_CANCELLATION`,
  `TASK_STATE_OBSERVATION`, `TASK_QUERY`, `EXECUTION_HISTORY`, `TASK_CHAINS`,
  `IMMEDIATE_EXECUTION`, `EXECUTION_OUTCOME_OBSERVATION`, `FOLLOW_UP_SCHEDULING`.
  `CONTENT_URI`, OS constraints, `CALENDAR_RECURRENCE` and `BOOT_RECOVERY` are not
  advertised; requests carrying them are rejected explicitly.
- **Worst-case recovery delay** is the claim lease
  `heartbeatInterval × missedHeartbeatsLimit + pollingInterval` (~4.2 s with defaults).
  Owner takeover after a crashed process follows the owner lease (twice the claim lease).
- **No OS boot recovery** on JVM Desktop: the consumer starts the backend.

## Data at rest and lifecycle

The backend persists the work id, worker key, input JSON, trigger, constraints, tags,
deadline, idempotency assertion, retry state, state, chain checkpoint/output and last error.

- Raw worker input is never logged; `exportMetadata()` never contains it.
- Encryption at rest is the consumer's responsibility.
- Retention only removes terminal history (`purgeTerminalHistory`, `clearExecutionHistory`);
  pending, retrying, unresolved and interrupted work is never pruned.
- For a consistent SQLite backup use `VACUUM INTO`; copying the main WAL file while live is
  not safe.
- A corrupt/unavailable database fails startup loudly (`StorageUnavailableException` or the
  storage exception), never silently recreated.

## Differences from 4.x

- `DurableJvmBackend` now takes a caller-owned `RoomDatabase` instead of a JDBC `DataSource`;
  `DurableBackendConfig` no longer has db-scheduler-specific `threads`/`schedulerTableDdl`
  fields.
- The db-scheduler dependency and `DurableStore`/`DurableSchema`/scheduler-row wrappers were
  removed (issue #91). Payload/policy/state model names remain available as type aliases in
  `dev.brewkits.kmpworkmanager.jvm.durable` pointing at the shared Room implementation.
- New public capabilities: `IMMEDIATE_EXECUTION`, `EXECUTION_OUTCOME_OBSERVATION`,
  `FOLLOW_UP_SCHEDULING` (all proven by conformance/integration suites).

## Samples and tests

```bash
./gradlew :kmpworker-jvm-durable:test          # facade + shared conformance (Room route)
./gradlew :kmpworker-room-durable:check        # engine, schema, backend, crash, Android tests
./scripts/test-jvm-durable-backend-consumer.sh # published-artifact consumer
```

See:
- [Room production invariant matrix](./decisions/2026-12-25-room-production-invariant-matrix.md)
- [Room engine implementation report](./decisions/2026-12-25-room-engine-implementation.md)
- [Differential conformance report](./decisions/2026-12-25-room-differential-conformance.md)
- [ADR-005 — Room Scheduler Engine](./decisions/2026-12-25-room-scheduler-engine.md)
- [Sample consumer](../samples/jvm-durable-backend/README.md)
