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
- **One scheduler task name for every trigger kind.** A custom task with a per-instance completion
  handler serves both one-time and periodic work, so the engine's primary key `(task_name,
  task_instance)` enforces the SPI's globally unique id, and replacing a registration is a single
  `UPDATE` instead of a delete followed by an insert. See
  [Task identity across trigger kinds](#task-identity-across-trigger-kinds).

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
| `BackendTaskRequest.id` | `task_instance` under **one** task name (`kmp-work`) | The engine's primary key is `(task_name, task_instance)`; because the adapter uses a single task name, that primary key *is* the SPI's globally unique id. See [Task identity across trigger kinds](#task-identity-across-trigger-kinds). |
| `BackendTaskRequest.workerKey` / `inputJson` / `attempt` | JSON payload in `task_data` | The spike persists a versioned `WorkEnvelope`; the engine has no notion of a worker key. |
| `TaskTrigger.OneTime(initialDelayMs)` | the custom task `kmp-work` + `execution_time = now + delay` | Executed once; the per-instance completion handler removes the row on success (`OnCompleteRemove`). |
| `TaskTrigger.Exact(atEpochMillis)` | the same task, `execution_time = epoch` | Supported directly. |
| `TaskTrigger.Windowed(earliest, latest)` | — | No window concept in the engine. Best-effort only: schedule at `earliest` and let the worker itself decide, or declare the capability unsupported. |
| `TaskTrigger.Periodic(intervalMs, initialDelayMs)` | the same task; the per-instance completion handler reschedules at `timeDone + interval` | The per-instance interval lives in the versioned JSON payload, so the schedule survives a restart. The delay is relative to **completion**, which matches Core's fixed-delay semantics; a delay relative to the start (`FixedRate`) does not. |
| `TaskTrigger.ContentUri` | — | Not supported by the engine. |
| `ExistingPolicy.KEEP` | `scheduleIfNotExists` (≈ `WHEN_EXISTS_DO_NOTHING`) | Existing payload and timer are retained; the row is not touched at all. |
| `ExistingPolicy.REPLACE` | `reschedule(id, newTime, newData)` (≈ `WHEN_EXISTS_RESCHEDULE`), `scheduleIfNotExists` when the id is not registered | One atomic `UPDATE`; the timer is reset (for a periodic item the next run is `now + initialDelay`, as the SPI requires). The row is never deleted and re-created. A race with a running execution is reported as `TaskInstanceCurrentlyExecutingException`. |
| `ExistingPolicy.UPDATE` | a minimal conditional update (`update … set task_data = ?, version = version + 1 where … and picked = 0 and version = ?`) for a periodic registration; `reschedule(id, newTime, newData)` for a one-time registration | Payload replaced, timer preserved. Applied to a **one-time** registration the SPI ignores UPDATE and treats it as a replacement, and the spike does the same. For a **periodic** registration the engine's public API cannot express a payload-only update (see [Updating a periodic registration](#updating-a-periodic-registration)), so the adapter writes the payload itself and never touches the execution time. `UPDATE` changes an **existing** registration only: if the id is not registered, the request is refused with `NOT_FOUND` and nothing is created - `REPLACE` is the operation that creates a missing registration. |
| `BackendExecutionHost.execute` (suspending) | synchronous `execute` handler | Bridged with `runBlocking` on a cancellable `SupervisorJob`, so `close()` can cancel a running worker. Cancellation is reported as a failure, never as success. |
| `WorkerResult.Success` | handler returns normally | One-time tasks are then deleted from the table. |
| `WorkerResult.Failure` / `WorkerResult.Retry` | handler throws | The task's failure handler is chosen per instance: a periodic item keeps its cadence, a one-time item is retried after 5 minutes (db-scheduler's default retry interval). The SPI's `maxRetries`/`backoffPolicy` are **not** honoured and would need a custom `FailureHandler`. |
| attempt counter | — | Not provided by the engine; the backend must keep it in the payload and increment it itself. |
| `Constraints` (network, battery, storage, idle, QoS, heavy) | — | Not supported. The engine executes when it executes. Constraint evaluation would have to be built on top (e.g. reject or defer in the handler). |
| `deadlineEpochMillis` | — | No native support; the engine has no "skip if too late" concept. |
| `tags`, tag cancellation | — | Not supported by the engine; the backend needs its own tag index for group cancellation. |
| cancel by id | `scheduler.cancel(taskInstanceId)` for the rows of the id that belong to the adapter | The SPI cancels by id and carries no trigger; the adapter looks the id up in the table (any task name) and cancels its own rows. A row under a task name the adapter does not own is never removed: the request is refused with `FOREIGN_REGISTRATION` before anything is changed. Cancelling a *currently executing* item throws `TaskInstanceCurrentlyExecutingException` — the request is acknowledged but the running execution is not interrupted. A row that is already gone throws `TaskInstanceNotFoundException`, which is **not** a successful cancel: the work item may have been executed instead (see [Cancellation semantics](#cancellation-semantics)). |
| task query / state observation | `getScheduledExecution` (single item only) | No KMP-shaped query or state model. The backend must maintain its own metadata table and map it to `TaskState`. |
| execution history | `last_success` / `last_failure` / `consecutive_failures` columns | Engine-level counters only; the library's own history/event store remains separate. |
| chains (`BackendChainRequest`) | — | Not supported. A chain engine (or a backend-side continuation row) is required. |

## Task identity across trigger kinds

**The SPI contract is a globally unique user id, and the spike proves it against the engine.**
`BackendTaskRequest.id` is the identity of a work item, and `PlatformBackend.cancel(id)` addresses
it without a trigger, so the id must identify exactly one registration.

db-scheduler keys a row by `(task_name, task_instance)`. The first revision of the spike used two
task names (`kmp-one-time`, `kmp-periodic`), because `Tasks.oneTime` and
`Tasks.recurringWithPersistentSchedule` are different task descriptors — and the same user id could
then exist as two independent rows. Replacing a registration across trigger kinds was "cancel the
old row, then create the new one": two statements with a window in between in which the work item
did not exist.

**One task descriptor can serve both trigger kinds.** The difference between db-scheduler's one-time
and recurring task classes is exactly one thing: the `CompletionHandler` that the execution handler
returns. `Tasks.custom(name, dataClass).execute { instance, context -> ... }` is public API in
17.3.0 and may return a **per-instance** handler, so the persisted payload decides what happens
after a run:

- a one-time item returns `CompletionHandler.OnCompleteRemove` — the row is deleted after a
  successful run;
- a periodic item returns a handler that calls `operations.reschedule(complete, timeDone + interval)`
  — a fixed delay relative to the completion, exactly like `FixedDelay`;
- the failure handler is chosen the same way: a periodic item keeps its cadence, a one-time item is
  retried after db-scheduler's default five minutes.

The spike therefore registers **one** task (`kmp-work`), and the repetition lives in the versioned
JSON payload (`intervalMillis`) instead of an engine-specific `ScheduleAndData` interface. What is
proved, and by which test:

| Claim | Test |
|---|---|
| One task name serves both trigger kinds | `TaskIdentityTest > one task descriptor serves both trigger kinds` |
| The engine still keys a row by `(task_name, task_instance)` (characterisation of the engine) | `TaskIdentityTest > the engine keys a row by task name and instance id` |
| One user id is never represented by two registrations | `TaskIdentityTest > one user id is never represented by two registrations` |
| A trigger change updates the row in place | `TaskIdentityTest > changing the trigger kind updates the row in place` |
| The registration is never removed during a trigger change | `TaskIdentityTest > the registration is never removed while the trigger kind changes` |
| KEEP across trigger kinds keeps the existing registration | `TaskIdentityTest > KEEP across trigger kinds keeps the existing registration` |
| UPDATE across trigger kinds preserves the schedule | `TaskIdentityTest > UPDATE across trigger kinds preserves the schedule` |
| Parallel enqueues of one id leave one registration | `TaskIdentityTest > parallel enqueues of one id with different triggers leave one registration` |
| An ambiguous id is refused, not silently resolved | `TaskIdentityTest > KEEP refuses an id that is registered under two task names` |
| The payload of an ambiguous id cannot be read | `TaskIdentityTest > payloadOf refuses an id that is registered under two task names` |

**The replacement is a single statement.** With one task name the primary key `(task_name,
task_instance)` *is* the SPI contract, and db-scheduler implements a replacement as
`update … set task_data = ?, execution_time = ?, version = version + 1 where task_name = ? and
task_instance = ? and picked = 0` — one row, never deleted and re-created. Consequences:

- **No loss window.** A crash leaves either the old registration or the new one, never nothing.
  `ReplacementAtomicityTest` aborts the operation deterministically before and after the write and
  inspects the real SQLite table, and a child process is killed at exactly that point to show that a
  confirmed work item survives the death and is still executed after the restart.
- **No duplicate registration.** The insert is a `createIfNotExists` that swallows the primary key
  violation and the replacement is an idempotent `UPDATE`, so parallel enqueues of one id cannot
  create two rows.

**What is still not claimed.** The adapter can *find* an ambiguous id, it cannot prevent a foreign
writer from creating one: a row under a second task name with the same instance id remains possible
(the engine offers no cross-task-name identity). Such a state is refused explicitly
(`AMBIGUOUS_IDENTITY`) or reported (`FOREIGN_REGISTRATION`) and never resolved by guessing, and the
payload of an ambiguous id cannot be read at all (`AmbiguousRegistrationException`). Rows written by
earlier revisions of this spike carry the two old task names, so a production backend needs a
migration story for them; the spike deliberately does not build one.

## Updating a periodic registration

**The engine's public API cannot express a payload-only update, so the spike performs a minimal
conditional update itself.** This is a limitation of db-scheduler 17.3.0, not a choice:

- `SchedulerClient.reschedule(id, executionTime, newData)` needs the *new* execution time and its
  `where` clause carries no version precondition (`update … where task_name = ? and task_instance = ?
  and picked = 0`). It cannot write a payload without also writing a time, and it cannot detect that
  the row changed in the meantime.
- The engine's own claim (`pick`) and completion (`remove`) are versioned updates, so the row's
  `version` is the only reliable precondition the spike can use.

The next execution time of a periodic registration belongs to the scheduler: it moves forward every
time the task runs. Writing a value that was read earlier would move the next run into the past and
fire the task immediately — or resurrect a registration the scheduler has already completed and
removed. The spike therefore updates the payload only:

```sql
update <configured_table>
set task_data = ?, version = version + 1
where task_name = ? and task_instance = ? and picked = 0 and version = ?
```

The bytes are produced by the serializer the engine itself uses (`EnvelopeSerializer`), so the stored
format does not change. The properties this gives, and the tests that prove them:

| Property | Test |
|---|---|
| The update never writes a stale execution time back | `PeriodicUpdateTest > an update keeps the execution time the scheduler moved forward` |
| A registration that disappeared during the update is not resurrected | `PeriodicUpdateTest > an update does not resurrect a registration that disappeared` |
| A registration the scheduler is running is not overwritten | `PeriodicUpdateTest > an update does not touch a registration the scheduler is running` |
| The payload changes while the trigger kind, interval, attempt and execution time are preserved | `PeriodicUpdateTest > an update changes the payload and preserves the schedule, the interval and the attempt` |

If the row changed between the read and the write, the adapter reads the actual state again and
retries (at most three attempts); it never retries with a stale time and never falls back to
`scheduleIfNotExists`. If the state cannot be written safely, the request is refused with an
explicit reason instead of being reported as a success: `NOT_FOUND` (the registration is gone),
`WORK_ITEM_CURRENTLY_EXECUTING` (the scheduler is running it) or `CONCURRENT_MODIFICATION` (the row
kept changing).

**`UPDATE` never creates a registration.** If the id is not registered, there is no schedule to
preserve and no payload to update: the request is refused with `NOT_FOUND` and the table stays
empty (`PeriodicUpdateTest > an update of an unknown one-time id reports NOT_FOUND and creates
nothing`, `PeriodicUpdateTest > an update of an unknown id reports NOT_FOUND and creates
nothing`). `REPLACE` is the operation that creates a registration whose predecessor is gone
(`SchedulingPolicyTest > REPLACE on a missing registration creates it`).

**What is still not claimed.** This is a conditional write on the engine's own table, so it depends
on the engine's schema and versioning rules and must be re-checked when the engine version changes.
`REPLACE` deliberately re-creates a registration that has disappeared in the meantime (a replacement
is a new registration by definition), while `UPDATE` never does.

## Cancellation semantics

`cancel(id)` addresses a user id, so the adapter looks the id up in the table (under any task
name) and reports success only when the engine really removed a registration during this call
(`CancellationTest`):

| Situation | Result |
|---|---|
| One-time registration | cancelled; no row left behind |
| Periodic registration | cancelled; no row left behind |
| Unknown id | not cancelled, `NOT_FOUND` |
| Execution currently running | not cancelled, `WORK_ITEM_CURRENTLY_EXECUTING`; the row stays visible (the engine refuses to cancel a picked row) |
| Execution currently running and finishing before the cancel is verified | not cancelled, `WORK_ITEM_CURRENTLY_EXECUTING` — the row disappears because the run finished, not because the work item was cancelled |
| The one-time execution finishes before the engine processes the cancel request | not cancelled, `NOT_FOUND` — the work item ran, the engine found nothing left to cancel |
| The row is still registered after the cancel | not cancelled, `STILL_REGISTERED` |
| Repeated cancel | the second call reports `NOT_FOUND` |
| The same id registered under both task names | the conflict is reported explicitly (`multipleRegistrations = true`) instead of silently picking one of the rows; the request is refused with `FOREIGN_REGISTRATION` and **no** row of that id is removed |
| An id registered under a task name the adapter does not own | not cancelled, `FOREIGN_REGISTRATION`; the foreign row is left untouched |

Unexpected engine failures are not swallowed: only `TaskInstanceNotFoundException` (the
registration was already gone) and `TaskInstanceCurrentlyExecutingException` are translated into a
rejection.

**Foreign registrations are not the adapter's to remove.** `DurableSpikeBackend.WORK_TASK` is the
only task name this adapter owns; every other name is a foreign (or legacy) registration that the
adapter cannot adopt, rename, execute or delete. If the id is registered under such a name, the
cancel request is refused with `FOREIGN_REGISTRATION` **before** any `scheduler.cancel` call, so the
operation cannot remove the adapter's own row and leave the id in an ambiguous state. The foreign
rows stay in the table and stay diagnosable; a migration for them is a separate task of the
production backend.

**A refusal is never turned into a success by a later observation.** The engine refuses to cancel a
picked row, so the cancel request did not succeed — even if the running execution finishes a moment
later and the row is gone by the time the adapter verifies the registration. The adapter therefore
keeps the `WORK_ITEM_CURRENTLY_EXECUTING` rejection for the whole operation and reports a successful
cancel only when the adapter itself removed the registration and no attempt was refused
(`CancellationTest > a cancel that hits a running execution is not a success even when the execution
ends`).

**An empty table is not a proof of a cancel either.** The same holds in the other direction: the
worker may finish before the engine even processes the cancel request, and db-scheduler then removes
the completed one-time row itself. `scheduler.cancel` answers `TaskInstanceNotFoundException`, the
table is empty — and nothing was cancelled, the work item *executed*. The adapter therefore keeps
the three outcomes of a cancel attempt apart (`REMOVED`, `ALREADY_GONE`,
`CURRENTLY_EXECUTING`) and reports a successful cancel only when the engine removed a registration
(`CancellationTest > a cancel does not report success when the one-time execution finishes before
the scheduler cancel call`). A repeated cancel of an already cancelled id still reports
`NOT_FOUND`.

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

- **The application owns the `DataSource`**, its connection pool and the whole JDBC lifecycle. The
  engine borrows a connection per operation and closes what it borrowed; it never closes the
  `DataSource` itself (`DataSourceOwnershipTest`).
- **The backend closes only what it owns.** `DurableSpikeBackend.close()` stops the scheduler and
  cancels the coroutine bridge; it does **not** close the `DataSource` it was given, because the
  application owns it and may keep using it (the connection pool may still be shared with the rest
  of the application, and a closed pool would break the owner's own work). Closing the `DataSource`
  is the application's decision, not the backend's.
- `close()` **does not delete or cancel** the stored registrations: they stay in the scheduler table
  and are picked up again by the next process (`CrashRecoveryTest`, `PeriodicFixedDelayTest`).
- The engine opens **its own connection per operation** and never joins a caller transaction
  (`TransactionBoundaryTest > the engine writes on its own connection and cannot join a caller
  transaction`). An enqueue that is rolled back by the caller still leaves the scheduler row
  committed — the backend must not assume transactional coupling.
- **The `DataSource` must hand out connections with autocommit enabled.** `commitWhenAutocommitDisabled`
  defaults to `false` in 17.3.0, so with autocommit disabled the engine does not commit its own
  writes: the engine still reports a successful enqueue, but the row is gone when the connection is
  returned (`TransactionBoundaryTest > the engine does not commit when the DataSource has autocommit
  disabled` — a characterization of the engine itself). A successful enqueue must mean a durable
  registration, so the **backend refuses such a `DataSource` up front**: it fails fast with a
  configuration error before the schema is created and before the scheduler is started, and it does
  not commit on the caller's behalf (`TransactionBoundaryTest > the backend refuses a DataSource
  whose connections have autocommit disabled`). The fix belongs to the application's pool
  configuration, so the spike does not enable `commitWhenAutocommitDisabled` either: that would make
  the engine commit transactions it does not own.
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
- **The globally unique id contract of the SPI is now proven at the spike level.** One scheduler task
  name plus a per-instance completion handler gives one id exactly one row, and the replacement is a
  single `UPDATE`, so there is no window in which a confirmed work item is lost. The identity design
  of the production backend is therefore settled: one task name, the trigger in the payload — not a
  backend-owned identity registry, which could not have been atomic with the scheduler's own writes.
- **What the spike still does not cover:** a foreign writer can still create a second row under a
  different task name (the adapter refuses such an id instead of guessing), rows written by earlier
  revisions of the spike used the two old task names and need a migration story in a production
  backend, and the identity guarantee is proven for one process only — a second process writing the
  same file is out of scope for the first release.
- **The backend requires an autocommit-enabled `DataSource`.** The application owns the pool, so
  this is a configuration contract, not something the backend can fix: the engine's writes are not
  committed when autocommit is disabled, and a successful enqueue has to mean a durable
  registration.
- **A periodic `UPDATE` writes the engine's table directly.** db-scheduler 17.3.0 has no payload-only
  update, so the spike uses a versioned, `picked = 0`-guarded conditional update. It is the minimal
  expression of the required atomicity, but it is coupled to the engine's schema and versioning
  rules and has to be re-validated when the engine version changes.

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
  with autocommit disabled; the backend refuses a `DataSource` with autocommit disabled (fail fast,
  without leaking a connection); the engine cannot join a caller transaction; scheduler state and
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
- `TaskIdentityTest` — the identity of a work item: one task descriptor serves both trigger kinds,
  one user id is never represented by two registrations, a trigger change updates the row in place,
  parallel enqueues leave one registration, and an ambiguous id is refused instead of resolved by
  guessing (including a refused `payloadOf`).
- `ReplacementAtomicityTest` — the replacement has no loss window: an operation aborted before the
  write and an operation aborted after the write both leave the work item registered in the real
  SQLite table, and a child process that dies exactly at that point still leaves a confirmed work
  item that is executed after the restart.
- `CancellationTest` — cancellation by user id for one-time and periodic registrations, an
  unknown id, a running execution, a repeated cancel, and an id registered under two task names;
  a cancel is only reported as successful when the engine removed the registration — a cancel that
  hit a running execution stays a rejection even when the execution ends before the verification,
  and a cancel whose target finished before the engine processed the request reports `NOT_FOUND`.
- `PeriodicUpdateTest` — an update of a periodic registration changes the payload without touching
  the current schedule: it does not write a stale execution time back, does not resurrect a
  registration that disappeared and does not overwrite a registration the scheduler is running.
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
- Decide the migration story for rows that were written under a different scheduler task name
  (earlier spike revisions, or a different producer), and the policy for an id that a foreign writer
  registered under a second task name (the spike refuses it: `AMBIGUOUS_IDENTITY` /
  `FOREIGN_REGISTRATION`).
- Decide how a cancel that hits a running execution is surfaced in the SPI (the engine refuses to
  remove a picked row; the request stays acknowledged but the work keeps running).

