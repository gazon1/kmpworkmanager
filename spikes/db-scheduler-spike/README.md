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
  `ExistingPolicy.KEEP / REPLACE / UPDATE`, and the suspending `BackendExecutionHost`.
- What the engine does **not** provide: constraints, deadlines, tags, queries, task state,
  chains, history and the attempt counter.
- Durability: committed work survives a real `kill -9`, and a handler killed mid-flight is
  detected as a stale execution and executed again.
- The transaction and lifecycle boundaries: the engine owns its connections, never closes the
  `DataSource`, and never joins a caller transaction.
- Misfire behaviour, single- vs multi-process behaviour, and payload/schema versioning.
- The identity of a work item across trigger kinds: the engine keys a row by
  `(task_name, task_instance)`, so one user id can exist as two independent rows. The spike
  characterises this and resolves it to a single registration - without claiming atomicity.
- Cancellation by user id (which carries no trigger): one-time, periodic, unknown, running,
  repeated, and the case where one id is registered under both scheduler task names.
- Schema ownership: the configured table name is used for the DDL, the indexes and the engine,
  and an invalid name is rejected before it can reach SQL.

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
| `DurableSpikeBackend.kt` | Thin adapter from the real Core SPI types onto db-scheduler. This is the mapping the ADR documents; it is not a backend implementation. |
| `WorkEnvelope.kt` / `EnvelopeCodec.kt` / `EnvelopeSerializer.kt` | The versioned JSON payload contract. No Java serialization is used: the payload is plain JSON with an explicit schema version, and an unknown version fails visibly instead of being coerced. |
| `SqliteSupport.kt` | The application-owned `DataSource` and the application-owned scheduler schema (DDL adapted from db-scheduler's own SQLite test schema, Apache-2.0). The table name is configurable, validated as a plain SQL identifier, and used for the DDL, the indexes and the engine alike. |
| `CrashHarness.kt` | Child-process entry point for the crash scenarios (`enqueue` and `run` modes). It ends with `Runtime.halt` so no clean shutdown happens. |
| `src/test/…` | The scenarios listed in the ADR's verification section. |

## Test scenarios

| Test | What it proves |
|---|---|
| `EnvelopeSerializationTest` | The persisted payload is versioned JSON; an unknown schema version fails visibly and stays visible instead of being dropped. |
| `SchedulingPolicyTest` | `KEEP` / `REPLACE` / `UPDATE` map onto `scheduleIfNotExists` / `reschedule`; the stable id never produces two rows. |
| `PeriodicFixedDelayTest` | The next periodic run is scheduled relative to completion, and the schedule survives a restart. |
| `CrashRecoveryTest` | Committed work survives a real process kill; a handler killed mid-flight is detected as stale and executed again, within a measured recovery window. |
| `TransactionBoundaryTest` | An enqueue is durable only after the commit; the engine does not commit when autocommit is disabled; the engine cannot join a caller transaction; scheduler state and library metadata are separate sources of truth. |
| `SqliteBehaviourTest` | WAL mode, idempotent schema initialisation, readers are not blocked by an open write transaction, a second writer hits the busy timeout, and the file can be reopened after a restart. |
| `MultiInstanceTest` | Two engine instances against one database claim every work item exactly once. |
| `DataSourceOwnershipTest` | The engine closes the connections it borrows but never the `DataSource`. |
| `MisfirePolicyTest` | A periodic item that missed several runs executes once, not once per missed run. |
| `CompletionVisibilityTest` | A completed one-time item is removed and never resurrected; an unknown worker key fails visibly. |
| `CoroutineBridgeTest` | The suspending worker contract is bridged safely: no leaked threads, cancellation is never reported as success, `close()` returns promptly, and a blocking worker does not starve other items. |
| `TaskIdentityTest` | The engine's `(task_name, task_instance)` key is characterised, and the adapter resolves one user id to exactly one registration across trigger kinds (KEEP keeps, REPLACE/UPDATE replace). |
| `CancellationTest` | A cancel by user id works for one-time and periodic registrations, reports `NOT_FOUND` for an unknown id and `WORK_ITEM_CURRENTLY_EXECUTING` for a running one, is idempotent, and reports an id that is registered under both task names instead of picking one of them. |
| `SchemaOwnershipTest` | The configured table name is used for the schema, the indexes and the engine; an invalid table name is rejected before it reaches SQL; schema initialisation stays idempotent and is committed even with autocommit disabled. |

