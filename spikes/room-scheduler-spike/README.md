# Room scheduler spike

A runnable prototype of a **small, disposable Room 3.0.3 scheduler engine** for the durable JVM
backend evaluation (issue [#83](https://github.com/gazon1/kmpworkmanager/issues/83)).

The question: can the durable JVM backend keep scheduler state and KMP-owned metadata in the
application's existing Room database and update them through one Room-managed transaction, without
db-scheduler or Xerial JDBC?

The findings, compatibility report, option comparison and recommendation are in
[the spike report](../../docs/decisions/2026-12-25-room-scheduler-spike.md).

**This module is not published.** It has its own `group` (`dev.brewkits.spike`), is not part of any
release artifact, and no shipped module depends on it. No production SPI, backend or consumer was
changed.

## What it evaluates

- The exact Room 3.0.3 / JVM Desktop runtime and the resolved bundled AndroidX SQLite driver
  (`androidx.room3:room3-runtime-jvm:3.0.3`, `androidx.sqlite:sqlite-bundled-jvm:2.7.1`,
  SQLite 3.50.1 on JVM 17).
- Room's public low-level connection and transaction API: `useWriterConnection`,
  `withWriteTransaction` / `immediateTransaction`, `usePrepared`, `executeSQL`, affected-row counts
  and guarded updates, coroutine confinement, cancellation/exception rollback, WAL and lock
  serialization.
- Schema ownership and coexistence: scheduler-owned tables created through Room's connection API
  alongside a Room-managed application entity; Room open/validate, migrations, `clearAllTables`,
  scheduler schema versioning and destructive migration behaviour.
- The minimum scheduler slice: idempotent stable identity, `KEEP`/`REPLACE`/`UPDATE`, due ordering,
  exclusive version-guarded claim, lease/heartbeat, completion/removal, retry with an absolute
  persisted deadline, startup recovery, cancellation, atomic registration of scheduler row +
  metadata in one Room transaction, and rollback when a write fails at any boundary.
- Process-level crash behaviour: a committed enqueue and an in-flight claim killed by `SIGKILL`.

## Running it

```bash
# Whole suite (deterministic tests + two SIGKILL child-process scenarios)
./gradlew :spikes:room-scheduler-spike:test

# Single scenario
./gradlew :spikes:room-scheduler-spike:test --tests '*SchemaAndMigrationTest*'
```

The test report lands in `spikes/room-scheduler-spike/build/reports/tests/`. The spike writes its
SQLite files under `spikes/room-scheduler-spike/build/room-spike-work/` (each scenario recreates its
own directory) and writes the resolved runtime evidence to
`build/room-spike-work/runtime-evidence.txt`.

The crash scenarios spawn a child JVM (`CrashHarness`) and kill it with `SIGKILL` after the child
prints its committed marker. The child receives the test runtime classpath through the
`room.testClasspath` system property.

## Layout

| File | Purpose |
|---|---|
| `AppNote.kt` / `AppNoteDao.kt` / `AppDatabase.kt` | The consumer's Room-managed application entity, DAO and database (version 1, WAL). Used to prove coexistence with scheduler-owned tables. |
| `RoomDatabaseFactory.kt` | Builds the Room database on `BundledSQLiteDriver` with WAL. |
| `SchedulerSchema.kt` | Scheduler-owned DDL and versioned migrations (`scheduler_task`, `kmp_work_meta`, `kmp_scheduler_schema`, indexes), created and migrated through Room's public transaction API. Version 2 adds `last_error` / `terminal_reason` to exercise a transactional scheduler migration. |
| `RoomSchedulerEngine.kt` | The minimal engine slice: registration policies, due query, guarded claim, heartbeat, completion, reschedule with absolute deadline, cancellation, expired-lease recovery, detached claims. Never closes the caller's `RoomDatabase`. |
| `SchedulerModels.kt`, `Clock.kt`, `SqlSupport.kt` | Models, injected clock, `usePrepared`/`changes()` helpers. |
| `CrashHarness.kt` | Child-process entry point for the `SIGKILL` scenarios (`enqueue`, `claim`). Blocks after the committed marker without holding a Room connection. |
| `src/test/…` | The deterministic scenarios listed below plus `migration/AppDatabaseV2.kt` for Room v1 → v2 migration tests. |

## Test scenarios

The numbered scenarios map onto the required tests of issue #83.

| Test | Required test | What it proves |
|---|---|---|
| `RoomLowLevelApiTest` | API/runtime + test 7 groundwork | Records resolved coordinates and SQLite version; `useWriterConnection`; `withWriteTransaction` and `immediateTransaction` grouping/commit/rollback; `usePrepared` binding, stepping, column reads, affected counts and guarded updates; exception rollback and connection release. |
| `TransactionVisibilityTest` | 1, 2 + rollback boundaries | Scheduler row and metadata are invisible to a second connection until commit; injected failure between scheduler row and metadata rolls both back; failure between removal/update and metadata rolls completion/reschedule back. |
| `ConcurrentClaimTest` | 3 | Concurrent version-guarded claims for one due row yield exactly one winner; concurrent `claimNext` calls across two connections never claim a row twice. |
| `StaleClaimTest` | 4 | A stale owner/version cannot heartbeat, complete or reschedule a reclaimed row; the current owner can. |
| `RecoveryPolicyTest` | 5 | A restart replays an expired idempotent claim at least once; a non-idempotent claim becomes `INTERRUPTED` and is not replayed; live leases and future pending work are untouched. |
| `RetryDeadlineTest` | 6 | An absolute retry deadline survives a database close/reopen and reconciliation does not bypass it. |
| `DaoAndSchedulerCoexistenceTest` | 7 | DAO and scheduler raw SQL see each other's committed data; a DAO write and scheduler raw SQL commit/roll back in one Room transaction; concurrent DAO/scheduler writes serialize under WAL and readers are not blocked. |
| `SchemaAndMigrationTest` | 8 | Room validates extra scheduler tables; a Room v1 → v2 migration preserves scheduler rows and indexes; a failing Room migration rolls back and leaves scheduler rows; scheduler schema migration is transactional and coexists with Room migration; `clearAllTables` preserves scheduler tables; destructive migration matrix (`dropAllTables = true` wipes scheduler work, `dropAllTables = false` preserves it). |
| `LifecycleTest` | 9 + connection-hand-off invariant | Closing the scheduler does not close the caller's RoomDatabase; reopening retains pending work; `claimNext` returns detached work with no transaction or writer connection held while the worker runs. |
| `ConfinementAndCancellationTest` | 10 | A connection/statement cannot be retained after its block; an unrelated coroutine cannot use a confined connection; coroutine cancellation inside raw and registration transactions rolls back and releases the connection. |
| `ProcessCrashTest` | 11 | A committed enqueue survives `SIGKILL`; an in-flight claim killed by `SIGKILL` is recovered from its expired lease and replayed (at-least-once). |
| `RegistrationSemanticsTest` | Contract/slice | Stable identity idempotency; `KEEP`/`REPLACE`/`UPDATE`; unsupported `QUEUE_ONE_FOLLOW_UP`; due ordering/tie break; execution gate (no metadata → no claim); running replace/update/cancel rejection `WORK_ITEM_CURRENTLY_EXECUTING`; cancellation intent + idempotency. |
| `RoomSmokeTest` | Scaffold | Room 3 opens on the bundled driver and a DAO operates on the application entity. |

## What is deliberately not in this module

No production backend, no public SPI or consumer change, no db-scheduler fork, no Android runtime
verification (the prototype is JVM Desktop only), no worker execution, chain orchestration, run-now
coalescing, `QUEUE_ONE_FOLLOW_UP` execution, `awaitExecution` outcome observation, multi-process
scheduling or exactly-once claim.
