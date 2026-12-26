# Room Scheduler Engine — production implementation (issue #88)

- Status: **Implemented** on **Android and JVM Desktop**; db-scheduler remains only through the
  switch/removal issues (#90/#91).
- Date: 2026-12-25
- Issue: [#88](https://github.com/gazon1/kmpworkmanager/issues/88)
- Architecture: [ADR-005](./2026-12-25-room-scheduler-engine.md)
- Production-invariant gate: [room production invariant matrix](./2026-12-25-room-production-invariant-matrix.md)
- Differential report: [room differential conformance](./2026-12-25-room-differential-conformance.md)

## 1. Module and artifact layout

| Module / artifact | Purpose | Targets |
|---|---|---|
| `kmpworker-room-durable` → `dev.brewkits:kmpworkmanager-room-durable` (`-jvm`, `-android`) | Shared production Room Scheduler Engine and cross-platform durable backend | **Android** (`androidTarget`) and **JVM Desktop** (`jvm`) |
| `kmpworker-jvm-durable` → `dev.brewkits:kmpworkmanager-jvm-durable` | JVM-friendly facade (`DurableJvmBackend`, JVM `Duration`/`Clock` config, source-compatible type aliases) over the Room engine | JVM Desktop (plain JVM artifact; no Android SDK needed) |
| `kmpworker-room-durable-testing` (unpublished) | Shared Room test fixture (`TestDatabase` with application entity/DAO, v2 migration fixture); used by the JVM and Android test suites | Android + JVM |

One shared implementation and one schema/migration definition are used by both supported
targets. The only target-specific pieces are:
- the Room driver supplied by the caller / test fixture (`BundledSQLiteDriver` on JVM Desktop;
  `AndroidSQLiteDriver` — the supported Android Room SQLite driver — under Robolectric, and
  `BundledSQLiteDriver` also builds for Android);
- the `runBlocking` actual for synchronous SPI callbacks (`start`, `cancel`, queries) — the
  shared engine and backend themselves are platform-neutral Kotlin/coroutines.

No JDBC/Xerial code, reflection, Room internals or second SQLite implementation exists in the
Room backend. All SQL runs through Room 3.0.3's public `useWriterConnection` /
`withWriteTransaction` / `useReaderConnection` / `usePrepared` APIs.

## 2. Engine design

### 2.1 Schema (version 4, `kmp_work_schema`)

Scheduler-owned tables (not consumer Room entities, not in the consumer `@Database` entity
list):

- `kmp_scheduler_task` — one row per registered work id: payload JSON, `due_at_ms`,
  `status` (`PENDING`/`CLAIMED`), `claim_owner`, `lease_expires_at_ms`, fencing `version`,
  timestamps, `last_error`.
- `kmp_work_meta` — KMP metadata (state, attempt, idempotency, retry deadline, replay
  bookkeeping, chain checkpoint/output, follow-up/deferred execution columns); extended
  additively from the shipped v3 shape.
- `kmp_work_tag`, `kmp_work_quarantine`, `kmp_work_schema` — shipped metadata tables preserved.
- `kmp_work_execution` — execution ledger (`execution_id`, work id, worker key, attempt,
  status `RUNNING`/`SUCCEEDED`/`FAILED`/`CANCELLED`/`SKIPPED`/`ABANDONED`, timestamps,
  message, output JSON) backing `awaitExecution`, history and diagnostics.
- `kmp_scheduler_owner` — single-row owner lease (`owner_id`, `lease_expires_at_ms`).

Ordered additive migrations: v1 → v2 (retry/replay columns) → v3 (chain recovery columns) →
v4 (Room scheduler table, execution ledger, owner lease, follow-up/deferred columns, adoption
of legacy `scheduled_tasks` rows under task name `kmp-work`). Foreign legacy rows and the
legacy table itself are preserved. Missing/unknown newer schema and missing schema over
existing scheduler tables fail closed.

### 2.2 Transactions, fencing and claims

- Registration (`KEEP`/`REPLACE`/`UPDATE`/`QUEUE_ONE_FOLLOW_UP`) writes scheduler row and
  metadata in **one Room IMMEDIATE write transaction**; receipts are returned after commit.
- Claim is one guarded UPDATE on `(status='PENDING', version, due_at_ms<=now)` plus the
  `ENQUEUED -> RUNNING` metadata transition and execution record insertion in the same
  transaction. A row without `ENQUEUED` metadata is never claimed (registration/execution
  gate).
- Claims are returned detached (`ClaimedWork`); no Room connection/transaction is held while a
  worker runs.
- Heartbeat, completion, reschedule and cancellation are fenced by `owner` + `version`.
  `version` changes on claim/state transition/recovery takeover; a stale owner matches zero
  rows and mutates nothing. Chain progress writes are additionally guarded by the current
  execution id.
- A single-owner lease row refuses a second live engine (`DurableOwnershipException`) and is
  released on clean `close()`. After the owner lease expires (crashed process), a new owner
  takes over and renews its lease; the stale engine fails closed (`OwnershipLostException` /
  `BACKEND_NOT_READY`).

### 2.3 Execution policy (KMP-owned)

The shared `DurableWorkExecutor` ports the existing JVM/db-scheduler execution semantics:
retry decision, exponential/linear backoff, parallel workers within one chain stage,
sequential stages, deadline skipping, output merging. The backend owns:
- KMP retry/backoff/max-attempts and absolute `nextAttemptAt` deadlines (persisted and never
  bypassed by restart/reconciliation);
- periodic fixed-delay cadence, missed-run policy (`SKIP`/`RUN_ONCE`/`REPLAY_ALL`) and replay
  bookkeeping;
- chains: durable checkpoint + checkpoint output written before/after each stage; recovery
  resumes at the checkpoint with the confirmed output; non-idempotent interrupted stage is not
  replayed;
- `runNow` (`STARTED`, `COALESCED`, `QUEUED`) and `QUEUE_ONE_FOLLOW_UP` (one follow-up,
  coalescing, never concurrent with the running execution), with original schedule
  preservation (deferred due) and persisted execution ids for `awaitExecution`;
- cancellation before claim (`CANCELLED` intent before row removal in one transaction) and
  after claim (`WORK_ITEM_CURRENTLY_EXECUTING`);
- per-task `Result.attempt`/`lastError`/tags/query/history/unresolved diagnostics and
  retention (`purgeTerminalHistory`, `clearExecutionHistory`).

### 2.4 Capabilities

`roomDurableBackendCapabilities` declares `ONE_TIME`, `PERIODIC`, `EXACT_TIME`, `WINDOWED`,
`PERIODIC_FLEX`, `PERSISTENT_SCHEDULE`, `PROCESS_DEATH_RECOVERY`, `TASK_TAGS`,
`TASK_DEADLINE`, `TASK_CANCELLATION`, `ALL_TASK_CANCELLATION`, `TAG_CANCELLATION`,
`WORKER_TYPE_CANCELLATION`, `TASK_STATE_OBSERVATION`, `TASK_QUERY`, `EXECUTION_HISTORY`,
`TASK_CHAINS`, `IMMEDIATE_EXECUTION`, `EXECUTION_OUTCOME_OBSERVATION`, and
`FOLLOW_UP_SCHEDULING` — only the guarantees proven by the conformance/integration suites.
`CONTENT_URI`, OS constraints, `CALENDAR_RECURRENCE` and `BOOT_RECOVERY` are not advertised
and are rejected explicitly. Unsupported constraints return `BackendResult.Unsupported`.

## 3. Public API and compatibility

- The public SPI/Core API is unchanged and the Core/SPI API dumps contain no Room or
  scheduler-engine types; the durable work model types stay Room-free. `DurableJvmBackend`
  keeps its name, descriptor id `jvm-durable`, platform id and diagnostic operations
  (`unresolvedWork`, `purgeTerminalHistory`, `exportMetadata`). The opt-in Room artifact's
  constructor takes the caller-owned `RoomDatabase` — the explicit integration point required
  by ADR-005's database-ownership contract.
- The database injection point changes from JDBC `DataSource` to the caller-owned
  `RoomDatabase` (`DurableJvmBackend(database, config)`; `RoomDurableBackend(database,
  config)` on Android/JVM). This is the documented Room ownership contract of ADR-005:
  consumers adopting the Room backend own the `RoomDatabase`, its migrations and its close.
- Payload/policy/state model types are re-exported in the JVM artifact as type aliases to the
  shared Room module types (source-compatible Kotlin names). Obsolete db-scheduler/JDBC
  implementation types (`DurableStore`, `DurableSchema`, scheduler row wrappers) were removed
  in #91.
- `RoomDurableConfig` replaces JVM `Duration`/`Clock` with millisecond longs and a
  `DurableClock`; the JVM facade maps `DurableBackendConfig` onto it.

## 4. Tests and evidence

Run locally:

```bash
./gradlew :kmpworker-room-durable:check        # JVM + Android unit tests, lint, detekt, apiCheck
./gradlew :kmpworker-jvm-durable:check         # JVM facade + shared conformance
./gradlew verifyDurableBackendPublication      # POM/module metadata + no db-scheduler classes
./gradlew verifySupportedPlatforms             # dependency boundary guard
./scripts/test-jvm-durable-backend-consumer.sh # published-artifact consumer on both the default and conformance suites
```

Suites:
- Shared conformance suite (40 scenarios): **JVM Desktop 40 tests / 0 failures / 9 skipped**
  (`RoomDurableConformanceSuiteTest`), **Android runtime 40 / 0 / 9**
  (`AndroidRoomDurableConformanceTest`, Robolectric + AndroidSQLiteDriver), and the switched
  JVM facade `RoomBackedJvmDurableConformanceSuiteTest`.
- Engine invariants: 15 tests (`RoomSchedulerEngineTest`).
- Schema/migrations: 13 tests (`RoomSchemaMigrationTest`), including Room v1→v2 migration,
  `clearAllTables`, safe/unsafe destructive fallback and legacy db-scheduler adoption.
- Backend behavior: 21 tests (`RoomDurableBackendTest`), including runNow/follow-up/retry
  restart/periodic replay/ownership/legacy migration.
- Process crash and multi-process ownership: 6 real child-JVM scenarios (`RoomCrashTest`), including two OS processes contending for one database.
- Android runtime integration: 11 tests (`AndroidRoomDurableIntegrationTest`) covering DAO +
  scheduler transaction rollback, close/reopen, recovery, second-owner refusal, migrations,
  legacy adoption, storage failure and detached claim.
- Published consumer samples built against the staged artifacts:
  `samples/jvm-durable-backend` (JVM Desktop, `kmpworkmanager-jvm-durable` + published
  conformance suite) and `samples/room-durable-android` (Android,
  `kmpworkmanager-room-durable-android`, `AndroidSQLiteDriver` + Robolectric).

## 5. Known limitations / follow-ups

- **Single-process first release:** two live engine owners on one database are refused; no
  multi-process/cluster guarantee is advertised.
- **At-least-once:** exactly-once side effects are never claimed; idempotent workers or
  compensating logic stay the consumer's responsibility.
- **Android runtime evidence** is Robolectric with the Android SQLite driver (Room Android
  classes + Android framework SQLite). Physical-device instrumentation was not executed in this
  environment; the Android artifact builds, publishes and its unit/integration suites pass.
- **Consumer migration contract:** a consumer database with scheduler work must use explicit
  Room migrations (or `fallbackToDestructiveMigration(dropAllTables = false)`); the
  all-tables destructive default is prohibited and wipes scheduler work (tested).
- **Rollback in the observation window:** the legacy `DataSource` constructor was kept through
  #90 for rollback and removed in #91 with the db-scheduler/JDBC dependencies.
