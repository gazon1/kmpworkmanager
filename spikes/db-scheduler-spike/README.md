# db-scheduler spike

A runnable evaluation of [db-scheduler](https://github.com/kagkarlsson/db-scheduler) as the
persistent JVM scheduler substrate for a future `:kmpworker-jvm` backend.

The findings and the decision are recorded in
[ADR-002](../../docs/decisions/2026-12-23-db-scheduler-spike.md). This module exists so the ADR's
claims can be reproduced instead of taken on trust.

**This module is not published.** It has its own `group` (`dev.brewkits.spike`), is not part of
any release artifact, and no shipped module depends on it or on db-scheduler.

## What it evaluates

- Whether db-scheduler 17.x can run on **SQLite** (`fetch` polling strategy, no
  `select … for update`).
- How the shipped Core SPI maps onto the engine: `BackendTaskRequest`, `TaskTrigger`,
  `ExistingPolicy.KEEP / REPLACE / UPDATE / QUEUE_ONE_FOLLOW_UP`, and the suspending
  `BackendExecutionHost`.
- What the engine cannot express: `QUEUE_ONE_FOLLOW_UP` retains **one** additional execution
  after the running one exits, but the engine has exactly one row per id and its primary key
  forbids a second one. The spike therefore keeps the registration (the policy is KEEP at the
  registration level) and does not model the retained follow-up.
- What the engine does **not** provide: constraints, deadlines, tags, queries, task state,
  chains, history and the attempt counter.
- Durability: committed work survives a real `kill -9`, and a handler killed mid-flight is
  detected as a stale execution and executed again.
- The transaction and lifecycle boundaries: the engine owns its connections, never closes the
  `DataSource`, and never joins a caller transaction. The backend refuses a `DataSource` whose
  connections have autocommit disabled, because the engine does not commit its own writes then.
- Misfire behaviour, single- vs multi-process behaviour, and payload/schema versioning.
- The identity of a work item across trigger kinds: the engine keys a row by
  `(task_name, task_instance)`, but **one** task descriptor can serve both trigger kinds (a custom
  task with a per-instance completion handler), so one user id is one row and a replacement is a
  single `UPDATE` - with no window in which the work item is lost.
- Cancellation by user id (which carries no trigger): one-time, periodic, unknown, running,
  repeated, the case where one id is registered under two scheduler task names, the case where a
  running execution finishes while the cancel is verified — the cancel stays a rejection — and the
  case where the execution finishes *before* the engine processes the cancel request: an empty table
  is not a proof of a cancel, so the result is `NOT_FOUND` and not a successful cancel.
- Registration ownership: `kmp-work` is the only task name the adapter owns. An id that is also
  registered under a foreign task name is refused (`FOREIGN_REGISTRATION`) before anything is
  changed — the foreign row is never removed, renamed or adopted by the adapter.
- The difference between `REPLACE` and `UPDATE`: `REPLACE` creates a registration whose predecessor
  is gone, `UPDATE` only changes an existing one and reports `NOT_FOUND` for an unknown id.
- `UPDATE` of a periodic registration: the payload changes, the current schedule does not. The
  engine's public API cannot express a payload-only update, so the spike writes the payload with a
  minimal versioned, `picked = 0`-guarded conditional update and never resurrects a registration
  that has disappeared.
- Schema ownership: the configured table name is used for the DDL, the indexes and the engine,
  and an invalid name is rejected before it can reach SQL.
- The **transaction boundary of the durable storage** (the experiment of issue #73): the engine's
  write is a second commit and does not join a caller's transaction; a transaction-aware
  `DataSource` makes it join one - a technical possibility that needs a wrapper of its own, because
  it has to neutralise the `close()` the engine performs after every statement; the engine neither
  commits nor rolls back a transaction it borrowed into; and the engine-driven writes (the claim,
  the heartbeat, the removal) are separate transactions on the engine's own connections. While
  another connection holds the write lock, the claim does not commit and the work item does not
  run: the statement waits for the busy timeout of the consumer's `DataSource`, fails with
  `SQLITE_BUSY` if the lock is held longer, and the engine retries the claim on a later poll - the
  work item is delayed, not lost. The decision that follows from this evidence is in
  [ADR-004](../../docs/decisions/2026-12-25-durable-storage-consistency.md).
- The **shared database**: one file can hold the table of the engine and the tables of the library,
  and the registration of the library and the write of the engine can share one transaction - but
  only through a wrapper of the consumer's own, and only for the calls the library makes. The Room
  stack of the target application cannot join a JDBC transaction at all, and the two stacks do not
  exclude each other on one file. The research is in
  [the research document](../../docs/research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md).

## Running it

```bash
# The whole suite (about one minute; includes two real process-kill scenarios)
./gradlew :spikes:db-scheduler-spike:test

# A single scenario
./gradlew :spikes:db-scheduler-spike:test --tests '*CrashRecoveryTest*'
```

The test report lands in `spikes/db-scheduler-spike/build/reports/tests/`. The spike writes its
SQLite files under `spikes/db-scheduler-spike/build/spike-work/`; that directory is recreated for
each scenario.

The crash scenarios spawn a child JVM and kill it with `SIGKILL`. The child needs the same
runtime classpath as the test JVM, so the `test` task passes it explicitly via the
`spike.testClasspath` system property.

### Running the crash harness by hand

```bash
# Print the runtime classpath of the spike
./gradlew :spikes:db-scheduler-spike:printTestClasspath -q > /tmp/cp.txt

# Start a child that claims the work item and then hangs inside the handler
java -cp "$(cat /tmp/cp.txt)" dev.brewkits.kmpworkmanager.spike.dbscheduler.CrashHarness \
    run /tmp/spike.db crash-1 /tmp/handler-started.txt 120000

# From another shell: wait for the handler to start, then kill the process
tail -f /tmp/handler-started.txt
pkill -9 -f 'CrashHarness run /tmp/spike.db'

# Inspect the scheduler row (the schema is owned by the application, see SqliteSchema)
sqlite3 /tmp/spike.db 'select task_name, task_instance, picked, last_heartbeat, version from scheduled_tasks;'
```

## Layout

| File | Purpose |
|---|---|
| `DurableSpikeBackend.kt` | Thin adapter from the real Core SPI types onto db-scheduler. This is the mapping the ADR documents; it is not a backend implementation. Every work item is registered under the single task name `kmp-work`; the trigger kind and the repetition live in the payload and decide what the per-instance completion handler does. It refuses a `DataSource` whose connections have autocommit disabled, and an update of a periodic registration writes only the payload (a versioned, `picked = 0`-guarded conditional update), because the engine's API cannot express it. `kmp-work` is the only task name it owns: a foreign registration is never removed, and `UPDATE` never creates a registration. |
| `WorkEnvelope.kt` / `EnvelopeCodec.kt` / `EnvelopeSerializer.kt` | The versioned JSON payload contract. No Java serialization is used: the payload is plain JSON with an explicit schema version, and an unknown version fails visibly instead of being coerced. |
| `SqliteSupport.kt` | The application-owned `DataSource` and the application-owned scheduler schema (DDL adapted from db-scheduler's own SQLite test schema, Apache-2.0). The table name is configurable, validated as a plain SQL identifier, and used for the DDL, the indexes and the engine alike. |
| `CrashHarness.kt` | Child-process entry point for the crash scenarios (`enqueue`, `run` and `replace` modes). It ends with `Runtime.halt` so no clean shutdown happens. The `replace` mode dies exactly at the point where a cross-trigger replacement is about to write. |
| `src/test/…` | The scenarios listed in the ADR's verification section. |

## Test scenarios

| Test | What it proves |
|---|---|
| `EnvelopeSerializationTest` | The persisted payload is versioned JSON; an unknown schema version fails visibly and stays visible instead of being dropped. |
| `SchedulingPolicyTest` | `KEEP` / `REPLACE` / `UPDATE` map onto `scheduleIfNotExists` / `reschedule`; the stable id never produces two rows; `REPLACE` of an unknown id creates the registration. |
| `PeriodicFixedDelayTest` | The next periodic run is scheduled relative to completion, and the schedule survives a restart. |
| `CrashRecoveryTest` | Committed work survives a real process kill; a handler killed mid-flight is detected as stale and executed again, within a measured recovery window. |
| `TransactionBoundaryTest` | An enqueue is durable only after the commit; the engine does not commit when autocommit is disabled; the backend refuses such a `DataSource` up front (fail fast, no leaked connection); the engine cannot join a caller transaction; scheduler state and library metadata are separate sources of truth. |
| `SqliteBehaviourTest` | WAL mode, idempotent schema initialisation, readers are not blocked by an open write transaction, a second writer hits the busy timeout, and the file can be reopened after a restart. |
| `MultiInstanceTest` | Two engine instances against one database claim every work item exactly once. |
| `DataSourceOwnershipTest` | The engine closes the connections it borrows but never the `DataSource`. |
| `MisfirePolicyTest` | A periodic item that missed several runs executes once, not once per missed run. |
| `CompletionVisibilityTest` | A completed one-time item is removed and never resurrected; an unknown worker key fails visibly. |
| `CoroutineBridgeTest` | The suspending worker contract is bridged safely: no leaked threads, cancellation is never reported as success, `close()` returns promptly, and a blocking worker does not starve other items. |
| `TaskIdentityTest` | One task descriptor serves both trigger kinds; one user id is never represented by two registrations; a trigger change updates the row in place; parallel enqueues leave one registration; an ambiguous id is refused instead of resolved by guessing (including a refused payload read). |
| `ReplacementAtomicityTest` | A replacement has no loss window: an operation aborted before or after the write leaves the work item registered in the real SQLite table, and a child process that dies exactly at that point still leaves a confirmed work item that is executed after the restart. |
| `CancellationTest` | A cancel by user id works for one-time and periodic registrations, reports `NOT_FOUND` for an unknown id and `WORK_ITEM_CURRENTLY_EXECUTING` for a running one, is idempotent, and reports an id that is registered under both task names instead of picking one of them. A cancel that hit a running execution stays a rejection even when the execution ends before the cancel is verified, and a cancel whose target finished before the engine processed the request reports `NOT_FOUND` instead of a successful cancel. An id that is registered under a foreign task name is refused with `FOREIGN_REGISTRATION` and no row of that id is removed. |
| `PeriodicUpdateTest` | An update of a periodic registration changes the payload without touching the schedule: it does not write a stale execution time back, does not resurrect a registration that disappeared, does not overwrite a registration the scheduler is running, and preserves the trigger kind, interval and attempt. An update of an unknown id reports `NOT_FOUND` and creates nothing, for a periodic and for a one-time registration alike. |
| `SharedTransactionExperimentTest` | The transaction experiment of issue #73: the engine's write is a second commit; a transaction-aware `DataSource` makes it join the caller's transaction; the engine closes the connection it borrows after every statement, so a shared transaction needs a wrapper that neutralises the `close()`; the engine neither commits nor rolls back the transaction it borrowed into; the engine's claim is a separate transaction that waits for the write lock, and a claim that outlives the busy timeout fails with `SQLITE_BUSY` and is retried by the engine. The claim scenarios observe the attempt instead of sleeping. |
| `SharedDatabaseExperimentTest` | The experiment of the **shared database** (issue #73): one file holds the scheduler's table and the library's table, and the names in it are unique; a transaction-aware `DataSource` makes the registration of the library and the write of the engine commit together - and a rollback discards both; the engine borrows the ambient connection itself and closes only its statements; an error between the two writes rolls both of them back; two `DataSource`s on one file have a transaction each, and the write of the second one is refused with `SQLITE_BUSY` while the first one holds the write lock; the registration is idempotent; a claim and a registration compete for the write lock of the file. |
| `RoomJdbcIsolationTest` | The experiment of the **Room** side (issue #73): the Room stack of the target application (Room 3.0.3 on the native AndroidX SQLite) and the JDBC stack of the backend are two different SQLite libraries - the uncommitted write of the JDBC side is invisible to the Room side, and the two stacks do not exclude each other on one file (the Room side writes while the JDBC side holds the write lock, and the commit of the JDBC side then fails with a lock protocol error, while a second JDBC connection is refused with a busy database); the public API of Room and of the AndroidX SQLite driver offers no JDBC connection at all. |
| `SchemaOwnershipTest` | The configured table name is used for the schema, the indexes and the engine; an invalid table name is rejected before it reaches SQL; schema initialisation stays idempotent and is committed even with autocommit disabled. |

