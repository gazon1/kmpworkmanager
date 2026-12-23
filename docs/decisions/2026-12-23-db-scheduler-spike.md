# ADR-002 — db-scheduler as the persistent JVM scheduler substrate

- Status: Accepted (evaluation). Spike only — no production dependency is added by this ADR.
- Date: 2026-12-23
- Issue: [#39](https://github.com/gazon1/kmpworkmanager/issues/39)
- Spike: [`spikes/db-scheduler-spike`](../../spikes/db-scheduler-spike/README.md)

## Context

The library has a first-party Android backend and a platform-neutral SPI in
`:kmpworker-core` (see [ADR-001](./2026-12-23-platform-backend-spi.md)). There is no JVM backend,
so a JVM (desktop/server) application has no persistent scheduler: work scheduled through the SPI
is either executed in-process by the application or lost when the process dies.

Issue [#39](https://github.com/gazon1/kmpworkmanager/issues/39) asks for an evaluation of
[db-scheduler](https://github.com/kagkarlsson/db-scheduler) as the persistent JVM scheduler
substrate, with a runnable spike and reproducible tests, a Core/SPI → db-scheduler mapping, an
explicit single- vs multi-process statement, and a dependency plus schema ownership decision.

Out of scope for this issue: shipping the dependency, implementing the backend, writing a custom
SQLite queue, evaluating JobRunr or Quartz, and changing `JvmBackend`.

## Decision

**Adopt db-scheduler as the candidate substrate for a future `:kmpworker-jvm` durable backend,
and make the first release of that backend single-process only.** The decision is taken on the
evidence of the runnable spike in this repository; the spike itself is not published and does not
add db-scheduler to any published artifact.

Concretely:

- The candidate version is **db-scheduler 17.3.0** (`com.github.kagkarlsson:db-scheduler`),
  Apache-2.0. Its only compile-scope dependency is `slf4j-api:1.7.36`; Gson, Jackson and
  Micrometer are optional.
- **17.x is required, not optional.** SQLite support (`SqliteJdbcCustomization`, product-name
  autodetection, timestamps persisted in UTC) only exists in the 17.x line. 15.6.0 had no SQLite
  support in the published artifact — only a test DDL — so an older version would mean writing the
  engine's SQL dialect ourselves.
- **The spike lives in `spikes/db-scheduler-spike`** and depends on `:kmpworker-core` only to reuse
  the real SPI types (`BackendTaskRequest`, `TaskTrigger`, `ExistingPolicy`, `BackendExecutionHost`).
  No published module depends on db-scheduler, db-scheduler types never appear in a Core API
  signature, and the spike's adapter is a thin mapping, not a backend implementation.

### Dependency ownership

When the JVM backend is implemented, db-scheduler becomes an `implementation` dependency of a new
`:kmpworker-jvm` artifact — never of `:kmpworker-core`. The backend translates Core requests into
db-scheduler calls; db-scheduler types stay internal so that a future engine swap (or a second
engine, e.g. a server-side Postgres-backed variant) does not break the SPI. The spike already
follows this rule: `DurableSpikeBackend` speaks only SPI types and exposes db-scheduler concepts
only as spike-specific helpers.

### Schema ownership

**The application owns the schema.** db-scheduler ships no DDL in its artifact; it creates no
tables and no migrations. The `scheduled_tasks` table (and its indexes) is therefore owned by the
embedding application, not by the engine.

- The spike owns the DDL in `SqliteSchema` (adapted from db-scheduler's own SQLite test schema,
  Apache-2.0) and applies it idempotently at startup, always committing — even when the
  `DataSource` hands out connections with autocommit disabled.
- **One table name for the schema and for the engine.** The configured table name is used for the
  DDL, for the indexes and for the engine's own `.tableName(...)` setting; a schema created under
  one name while the engine looks under another would silently lose every registration. The name
  is validated before it is substituted into SQL (a plain SQL identifier only: letters, digits and
  underscore, not starting with a digit), so a configuration value can never inject SQL.
  `SchemaOwnershipTest` proves that a custom table name is used end to end and that an invalid
  name is rejected before any statement runs.
- Index names are derived from the table name (`<table>_execution_time_idx`,
  `<table>_last_heartbeat_idx`): SQLite index names live in the schema namespace, so a fixed name
  would collide as soon as a second scheduler table exists in the same file.
- The future JVM backend owns the same DDL plus a migration strategy: the table must be created
  if absent, and upgraded in place when the engine version changes. The backend must never
  silently drop or recreate a user's table, and the table name must stay configurable.
- Because the engine uses its own connections, the scheduler table and the library's own metadata
  (history, tags, chains, worker state) are **two separate sources of truth**. No atomic
  transaction can span both. The spike demonstrates this explicitly
  (`TransactionBoundaryTest > scheduler state and library metadata are two separate sources of truth`).

## Core/SPI → db-scheduler mapping

The mapping below is the one exercised by the spike. "Engine" means db-scheduler.

| Core / SPI concept | db-scheduler equivalent | Notes and gaps |
|---|---|---|
| `BackendTaskRequest.id` | `task_instance` (scoped by `task_name`) | Stable id, but **not** globally unique in the engine: the primary key is `(task_name, task_instance)` and the engine needs two task names (one-time vs periodic). See [Task identity across trigger kinds](#task-identity-across-trigger-kinds). |
| `BackendTaskRequest.workerKey` / `inputJson` / `attempt` | JSON payload in `task_data` | The spike persists a versioned `WorkEnvelope`; the engine has no notion of a worker key. |
| `TaskTrigger.OneTime(initialDelayMs)` | `Tasks.oneTime` + `execution_time = now + delay` | Executed once; removed on success (`OnCompleteRemove`). |
| `TaskTrigger.Exact(atEpochMillis)` | one-time task, `execution_time = epoch` | Supported directly. |
| `TaskTrigger.Windowed(earliest, latest)` | — | No window concept in the engine. Best-effort only: schedule at `earliest` and let the worker itself decide, or declare the capability unsupported. |
| `TaskTrigger.Periodic(intervalMs, initialDelayMs)` | `Tasks.recurringWithPersistentSchedule` with `FixedDelay` | Per-instance interval lives in the payload (the payload must implement `ScheduleAndData`). `FixedDelay` is relative to **completion**, which matches Core's fixed-delay semantics; `FixedRate` (relative to start) does not. |
| `TaskTrigger.ContentUri` | — | Not supported by the engine. |
| `ExistingPolicy.KEEP` | `scheduleIfNotExists` (≈ `WHEN_EXISTS_DO_NOTHING`) | Existing payload and timer are retained. |
| `ExistingPolicy.REPLACE` | `reschedule(id, newTime, newData)` (≈ `WHEN_EXISTS_RESCHEDULE`) | One atomic `UPDATE`; the timer is reset. A race with a concurrent execution is reported as `TaskInstanceCurrentlyExecutingException`. |
| `ExistingPolicy.UPDATE` | `reschedule(id, sameTime, newData)` | Payload replaced, timer preserved. |
| `BackendExecutionHost.execute` (suspending) | synchronous `execute` handler | Bridged with `runBlocking` on a cancellable `SupervisorJob`, so `close()` can cancel a running worker. Cancellation is reported as a failure, never as success. |
| `WorkerResult.Success` | handler returns normally | One-time tasks are then deleted from the table. |
| `WorkerResult.Failure` / `WorkerResult.Retry` | handler throws | The engine applies its `FailureHandler` (`OnFailureRetryLater`, 5 minutes by default). The SPI's `maxRetries`/`backoffPolicy` are **not** honoured by the engine defaults and would need a custom `FailureHandler`. |
| attempt counter | — | Not provided by the engine; the backend must keep it in the payload and increment it itself. |
| `Constraints` (network, battery, storage, idle, QoS, heavy) | — | Not supported. The engine executes when it executes. Constraint evaluation would have to be built on top (e.g. reject or defer in the handler). |
| `deadlineEpochMillis` | — | No native support; the engine has no "skip if too late" concept. |
| `tags`, tag cancellation | — | Not supported by the engine; the backend needs its own tag index for group cancellation. |
| cancel by id | `scheduler.cancel(taskInstanceId)` over **every** task name the id is mapped onto | The SPI cancels by id and carries no trigger, so the adapter has to look at both scheduler task names. Cancelling a *currently executing* item throws `TaskInstanceCurrentlyExecutingException` — the request is acknowledged but the running execution is not interrupted. |
| task query / state observation | `getScheduledExecution` (single item only) | No KMP-shaped query or state model. The backend must maintain its own metadata table and map it to `TaskState`. |
| execution history | `last_success` / `last_failure` / `consecutive_failures` columns | Engine-level counters only; the library's own history/event store remains separate. |
| chains (`BackendChainRequest`) | — | Not supported. A chain engine (or a backend-side continuation row) is required. |

## Task identity across trigger kinds

**The SPI contract is a globally unique user id; the engine's key is not.** `BackendTaskRequest.id`
is the identity of a work item, and `PlatformBackend.cancel(id)` addresses it without a trigger,
so the id must identify exactly one registration. db-scheduler, on the other hand, keys a row by
`(task_name, task_instance)`, and the spike needs two task names (`kmp-one-time` for one-time
triggers, `kmp-periodic` for periodic ones) because `Tasks.oneTime` and
`Tasks.recurringWithPersistentSchedule` are different task descriptors. The same user id can
therefore exist as two independent engine rows.

This was characterised, not assumed (`TaskIdentityTest`):

- `the engine identifies a task by task name and instance id` — the same instance id under the two
  task names produces **two** rows. The engine offers no cross-task-name identity.
- `REPLACE across trigger kinds leaves a single registration for the id`,
  `KEEP across trigger kinds keeps the existing registration`,
  `UPDATE across trigger kinds replaces the registration instead of leaving two` and
  `every enqueue of the same id leaves exactly one registration` — the spike adapter resolves the
  id to **one** registration: before registering, it looks for the id under the other task name
  and resolves the conflict (KEEP keeps the existing registration; REPLACE/UPDATE cancel the
  foreign registration and register the new one).
- The resolution is **not atomic**: removing the old row and writing the new one are two
  statements on the engine's own connections, so the old registration can still start in between.
  The spike does not claim atomicity that the engine does not provide.
- A cross-trigger UPDATE degrades to a replacement (`replaced = true`, `updated = false`): the
  trigger kind *is* the schedule, so UPDATE's "preserve the schedule" promise cannot survive a
  change of the trigger kind.

**The production adapter must resolve cross-trigger identity before a durable backend ships.**
The spike's resolution is a proof of feasibility, not a design: a production adapter needs an
explicit, atomic identity story (one scheduler task name with a trigger field in the payload, or a
backend-owned identity registry), plus a policy for the conflict window. Until that exists, the
globally-unique-id contract of the SPI is **not** proven end to end.

## Cancellation semantics

`cancel(id)` addresses a user id, so the adapter checks **both** scheduler task names and only
reports success when nothing is registered under the id any more (`CancellationTest`):

| Situation | Result |
|---|---|
| One-time registration | cancelled; no row left behind |
| Periodic registration | cancelled; no row left behind |
| Unknown id | not cancelled, `NOT_FOUND` |
| Execution currently running | not cancelled, `WORK_ITEM_CURRENTLY_EXECUTING`; the row stays visible (the engine refuses to cancel a picked row) |
| Repeated cancel | the second call reports `NOT_FOUND` |
| The same id registered under both task names | the conflict is reported explicitly (`multipleRegistrations = true`) instead of silently picking one of the rows; both rows are removed |

Unexpected engine failures are not swallowed: only `TaskInstanceNotFoundException` (removed
concurrently) and `TaskInstanceCurrentlyExecutingException` are translated into a rejection.

## Scheduling semantics, recovery and misfires

- **At-least-once.** A task is claimed by an optimistic, versioned `UPDATE`
  (`update … where version = ?`), not by `select … for update`. On SQLite the `for update`
  variant is unavailable, so the **fetch** polling strategy is mandatory
  (`pollUsingFetch`). A crash after the worker's side effect but before the completion update
  leaves the work to be executed again. Workers must therefore be idempotent, and the backend
  must use `TaskRequest.isIdempotent` to choose between reviving a dead execution
  (`ReviveDeadExecution`) and cancelling it (`CancelDeadExecution`). The spike proves the revive
  path only.
- **Dead-execution detection.** `maxAgeBeforeConsideredDead = heartbeatInterval × missedHeartbeatsLimit`
  (the limit cannot go below 4), and detection runs every `heartbeatInterval × 2`. With the
  spike's 1 s heartbeat and a limit of 4, a killed execution is detected and revived after roughly
  4–6 s — the measured value on the reference machine is **~4.5 s**. `CrashRecoveryTest` asserts
  that window (it fails if recovery takes longer than 40 s), so the recovery latency is measured
  rather than asserted in prose. The engine's own defaults (5 min heartbeat, 6 missed heartbeats)
  would give a ~30 min recovery delay, which is far too slow for a desktop process that restarts often.
- **Recovery on restart.** Work committed before a crash stays committed and is executed by the
  next process (`CrashRecoveryTest > work committed before a crash is still eligible after a restart`).
- **Misfires.** The engine has no misfire knob: a periodic item whose interval elapsed while the
  process was down is **not** replayed once per missed interval, it runs a single catch-up
  execution. The backend must not inherit that silently but declare a policy per trigger type:

  | Trigger | Item due while the process was down | Declared policy |
  |---|---|---|
  | `TaskTrigger.OneTime(initialDelayMs)` | due | Run once, late. No replay after success — the row is removed (`OnCompleteRemove`). |
  | `TaskTrigger.Exact(atEpochMillis)` | due | Run once, late. The engine has no deadline, so "skip if too late" cannot be delegated to it; a backend that wants expiry must check the envelope's deadline in the handler and skip. |
  | `TaskTrigger.Periodic(intervalMs, initialDelayMs)` | one or more intervals elapsed | **One** catch-up run, not one run per missed interval. One catch-up run only. The next run is `interval` after the *completion* of that run (`FixedDelay`), so the cadence is relative to the catch-up, not to the original due time. |
  | `TaskTrigger.Windowed(earliest, latest)` | — | Unsupported by the engine; no misfire policy is defined. |

  The periodic row is the one the spike proves: `MisfirePolicyTest` moves a persisted
  `execution_time` five intervals into the past, restarts the scheduler, and asserts exactly one
  additional execution.
- **Completion.** A completed one-time item is deleted and is never resurrected
  (`CompletionVisibilityTest`).

## Lifecycle and transaction boundaries

- The engine **never closes the `DataSource`**. It borrows a connection per operation and closes
  what it borrowed (`DataSourceOwnershipTest`). The application owns the `DataSource` and its
  pool/driver lifecycle; the backend closes the `DataSource` on `close()`, after stopping the
  scheduler.
- The engine opens **its own connection per operation** and never joins a caller transaction
  (`TransactionBoundaryTest > the engine writes on its own connection and cannot join a caller
  transaction`). An enqueue that is rolled back by the caller still leaves the scheduler row
  committed — the backend must not assume transactional coupling.
- `commitWhenAutocommitDisabled` defaults to `false`: with a `DataSource` that disables autocommit,
  the engine does not commit its own writes
  (`TransactionBoundaryTest > the engine does not commit when the DataSource has autocommit disabled`).
  The JVM backend must therefore own a `DataSource` with autocommit enabled (or explicitly commit).
- SQLite specifics: WAL journaling, a busy timeout and `synchronous=NORMAL` are the
  application's responsibility; a second writer waits for the busy timeout and then fails with
  `SQLITE_BUSY` (`SqliteBehaviourTest`). Readers are not blocked by an open write transaction.

## Single-process vs multi-process

**The first release of the JVM durable backend is single-process only: one scheduler owns the
database file.** A second process must fail fast instead of silently splitting the work.

This is a product decision, not a limitation of db-scheduler:

- The *scheduler-level* claim is safe across processes. Two engine instances against the same
  database claim every work item exactly once (`MultiInstanceTest`), because the claim is a
  versioned `UPDATE`.
- Everything *around* the claim is not coordinated across processes. Cancellation of an item that
  another process is executing raises `TaskInstanceCurrentlyExecutingException` instead of
  cancelling it; queries and task state read the engine's table without cross-process
  coordination; chains, tags and execution history live in the backend's own metadata, which has
  no cross-process protocol; and SQLite's single-writer model makes several polling processes
  contend on every poll.
- Multi-process support is therefore possible but would require a separate design (shared
  metadata with its own locking, coordinated cancellation, and probably a server-grade database
  instead of SQLite). It is explicitly **not** claimed in the first release.

## Alternatives considered

| Option | Outcome |
|---|---|
| db-scheduler 17.3.0 + SQLite | **Chosen.** Mature, Apache-2.0, one compile dependency, SQLite support in 17.x, proven claim/heartbeat/recovery semantics, configurable failure/completion/dead-execution handlers. |
| db-scheduler 15.6.0 + SQLite | Rejected: no SQLite support in the artifact — the engine's SQL dialect would have to be re-implemented. |
| Custom SQLite queue | Rejected: re-implementing claiming, heartbeats, dead detection, misfire handling and completion tracking is exactly the work db-scheduler already does, with no KMP-specific gain. |
| JobRunr | Out of scope per the issue (also a much heavier dependency with its own storage model). |
| Quartz | Out of scope per the issue. |

## Consequences

- A JVM durable backend becomes feasible without writing a scheduler. The spike de-risks the
  parts that were unknown: SQLite compatibility, transaction boundaries, recovery latency,
  policy semantics, and the Core→engine mapping gaps.
- The gaps in the mapping table are real work, not blockers: constraints, deadlines, tags,
  queries, state observation, chains and history all need a backend-side implementation, and
  retry policy needs a custom `FailureHandler` to honour the SPI's `maxRetries` and backoff.
- `isIdempotent` becomes load-bearing: the engine's default is to revive dead executions, so a
  non-idempotent task would otherwise be executed twice after a crash.
- The engine's defaults are unsuitable for a desktop process and must be overridden (heartbeat,
  missed-heartbeat limit, polling interval, failure handler).
- Nothing is published by this ADR. The next step is a separate issue for the `:kmpworker-jvm`
  artifact that turns the spike adapter into a backend implementing the SPI.
- **The globally unique id contract of the SPI is not yet proven.** The engine keys a row by
  `(task_name, task_instance)`, so a user id can exist as two independent rows. The spike adapter
  resolves this, but not atomically and only within one process. A production adapter must pick an
  explicit identity design (single task name with a trigger field in the payload, or a backend-owned
  identity registry) before the durable backend ships; the spike deliberately does not build that
  registry.
- The cross-trigger replacement is two engine statements, so a registration can still start in the
  conflict window. The production adapter has to make this window explicit (or close it).

## Verification

The spike is a normal Gradle module and its tests are reproducible with a single command:

```bash
./gradlew :spikes:db-scheduler-spike:test
```

The suite covers, per file:

- `EnvelopeSerializationTest` — the persisted payload is versioned JSON (no Java serialization);
  an unknown schema version fails visibly instead of being coerced or silently dropped.
- `SchedulingPolicyTest` — `KEEP` / `REPLACE` / `UPDATE` map to the engine's
  `scheduleIfNotExists` / `reschedule` semantics, and the stable id never produces two rows.
- `PeriodicFixedDelayTest` — the next periodic run is relative to completion, and the schedule
  survives a scheduler restart.
- `CrashRecoveryTest` — committed work survives a real `kill -9`; a handler killed mid-flight is
  detected as stale and executed again within a measured window.
- `TransactionBoundaryTest` — enqueue is durable only after commit; the engine does not commit
  with autocommit disabled; the engine cannot join a caller transaction; scheduler state and
  library metadata are separate sources of truth.
- `SqliteBehaviourTest` — WAL mode, idempotent schema init, readers not blocked by writers, the
  busy timeout, and reopening the same file after a restart.
- `MultiInstanceTest` — two instances against one database claim every item exactly once.
- `DataSourceOwnershipTest` — the engine closes borrowed connections but never the `DataSource`.
- `MisfirePolicyTest` — a periodic item that missed several runs executes once, not once per
  missed run.
- `CompletionVisibilityTest` — a completed one-time item is removed and never resurrected; an
  unknown worker key fails visibly instead of being dispatched to another worker.
- `CoroutineBridgeTest` — the suspending Core worker contract is bridged safely: no leaked
  threads, cancellation is never reported as success, `close()` returns promptly, and a blocking
  worker does not starve other items.
- `TaskIdentityTest` — the identity of a work item across trigger kinds: the engine's
  `(task_name, task_instance)` key, and the adapter's resolution of a user id to exactly one
  registration.
- `CancellationTest` — cancellation by user id for one-time and periodic registrations, an
  unknown id, a running execution, a repeated cancel, and an id registered under both task names;
  a cancel is only reported as successful when no row is left behind.
- `SchemaOwnershipTest` — the configured table name is used for the schema, the indexes and the
  engine; an invalid table name is rejected before it reaches SQL; schema initialisation stays
  idempotent and is committed even with autocommit disabled.

## Follow-ups

- A separate issue for the `:kmpworker-jvm` artifact that turns the spike adapter into a backend
  implementing the SPI (capabilities, metadata table, custom failure handler, chains).
- Decide the metadata store for the JVM backend (same SQLite file, separate tables, or a
  user-provided database) and its migration story.
- Decide whether the JVM backend ships its own SQLite driver dependency or requires the
  application to provide a `DataSource`.
- Revisit multi-process support only with a design for coordinated cancellation, shared metadata
  and a server-grade database.
- Decide the identity model of the JVM backend (one scheduler task name with the trigger in the
  payload, or a backend-owned identity registry) and make the cross-trigger replacement atomic.
- Decide how a cancel that hits a running execution is surfaced in the SPI (the engine refuses to
  remove a picked row; the request stays acknowledged but the work keeps running).

