# Durable JVM backend (`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable`)

The **opt-in** JVM backend that persists its registrations in a database the **caller** owns.
It implements the same SPI v1 as the in-process
[JVM backend](jvm-backend.md) and reuses the same worker execution and chain orchestration.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.0.0")
    implementation("org.xerial:sqlite-jdbc:3.55.0.0") // the consumer supplies the JDBC driver
}
```

> **The in-process backend is still the default.** `kmpworker-jvm-durable` is a separate
> artifact: the in-process `JvmBackend` keeps its behaviour, its capabilities and its
> in-memory semantics. Nothing about the durable backend changes the in-process one.

## What it is

```kotlin
val dataSource = /* the consumer's JDBC DataSource */
val backend = DurableJvmBackend(
    dataSource = dataSource,
    config = DurableBackendConfig(
        threads = 4,
        pollingInterval = Duration.ofMillis(200),
        heartbeatInterval = Duration.ofSeconds(1),
        missedHeartbeatsLimit = 4
    )
)
val runtime = BackendRuntime.create(backend = backend, workerFactory = myWorkerFactory)
runtime.start()
```

The backend takes a JDBC `DataSource` and keeps nothing of its own: no file, no path, no
pool, no driver. It creates the tables it needs (see [The storage contract](#the-storage-contract)),
it migrates them, it writes the registrations into them, and it closes its scheduler - nothing
else. **The `DataSource` and its pool belong to the caller and are never closed by the backend.**

## The storage contract

| Rule | Why |
| --- | --- |
| The caller supplies and owns the `DataSource`. | The backend does not decide where the data lives. |
| The borrowed connections must have `autoCommit = true`. | The scheduler engine does not commit its own writes when autocommit is disabled, so a successful enqueue would not be durable. The backend **validates this at startup** and fails with a clear configuration error; it never toggles `autoCommit` on a caller's connection and never mutates pool-wide configuration. |
| The library's own tables use the **SQLite dialect** in this release. | SQLite is the first embedded desktop use case. A consumer on another database owns the DDL of the scheduler table itself (`DurableBackendConfig.schedulerTableDdl`) **and the indexes of that table**; the library's metadata tables are not portable yet. |
| The table name is configurable and validated. | `DurableBackendConfig.tableName` - a plain SQL identifier, letters, digits and underscore. The same name is used for the DDL, for the indexes and for the engine, so a schema and an engine that disagree cannot lose a registration silently. |
| The engine's schema is **pinned**. | db-scheduler ships no DDL and no migrations; the backend owns the schema of its engine. See [the ADR](decisions/2026-12-24-durable-jvm-backend.md). |
| The database file must be touched by **one** SQLite library. | Two copies of SQLite in one process do not share their lock bookkeeping: the native (JNI) SQLite of Room and the JDBC driver of the backend would write the same file without excluding each other, and the commit of one side fails with a lock protocol error. The database of the backend is therefore **not** the database of the application's Room database - it is a file of its own. See [the research](research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md). |

The tables the backend owns:

| Table | Content | Owner |
| --- | --- | --- |
| `scheduled_tasks` | the engine's due time, claim, lease and payload blob | created by the backend (SQLite DDL), written by the engine |
| `kmp_work_meta` | the library's metadata: state, attempt, idempotency, deadline, timestamps, chain checkpoint, unresolved reason | the library |
| `kmp_work_tag` | the tag index, so that a tag cancellation is one query | the library |
| `kmp_work_schema` | the schema version | the library |
| `kmp_work_quarantine` | the work items this build could not resolve, with their payload bytes and the reason | the library |

## The ownership and the transaction model

Two stores, one database file, and a protocol between them. This section says what each store
owns, what a transaction may span, and where the commit point of an operation is. The decision
and its evidence are in
[ADR-004](decisions/2026-12-25-durable-storage-consistency.md) - including the crash-boundary
matrix of every operation that touches both stores.

### What owns what

| Fact | Owner | Where it lives |
| --- | --- | --- |
| The due time of a registration | the engine | `scheduled_tasks.execution_time` |
| The claim and the lease of an execution | the engine | `scheduled_tasks.picked`, `last_heartbeat`, `version` |
| The payload of a registration | the engine | `scheduled_tasks.task_data` - the versioned JSON envelope |
| The identity of a work item | the library | `kmp_work_meta.work_id` |
| The state of a work item | the library | `kmp_work_meta.state` |
| The attempt counter, the retry deadline, the replay counter | the library | `kmp_work_meta.attempt`, `next_attempt_at`, `replay_remaining` |
| The chain checkpoint and the confirmed chain output | the library | `kmp_work_meta.completed_step_index`, `chain_output` |
| The cancellation of a work item | the library | `kmp_work_meta.state = CANCELLED` |
| The tags | the library | `kmp_work_tag` |

Neither store duplicates the other: the engine's table carries the **schedule** and the **claim**,
the library's table carries the **decision**. The payload of the engine's row carries the identity
of the work item, the worker key, the tags and the trigger - it is the truth about *what was
registered*, and it is what the reconciliation uses to rebuild a metadata row that a crash left
missing.

### What a transaction may span

| Level | Holds? | Why |
| --- | --- | --- |
| Same database file | **yes** | the library's tables are SQLite and live next to the engine's table |
| Same `DataSource` | **yes** | the same pool serves both stores |
| Same JDBC connection | **only for the writes the library performs itself** | the engine borrows a connection per statement - and closes it after every statement |
| Same transaction | **only for the writes the library performs itself** | the engine's client writes are their own transaction |
| Atomicity across both stores | **no**, by construction | the claim, the heartbeat and the completion are the engine's own transactions, on the engine's threads |

The levels are **not** interchangeable: *same file* and *same pool* are facts about the storage,
*atomicity* is a fact about a transaction. The first two are never evidence for the last one.

The engine's API offers no way to run its writes on a connection of the caller: the `DataSource`
is the only injection point, the engine closes every connection it borrows after every statement,
and it neither commits nor rolls back a transaction it borrowed into. A wrapper that hands the
ambient transaction to the engine therefore exists - it is proven in the spike module - but it is a
**technical workaround, not a supported contract** of the engine: it has to re-implement the
connection ownership (it neutralises the engine's `close()`) and it depends on the behaviour of the
pinned engine version instead of on an API. It is not used, because it would cover only the calls
the library makes. The evidence is in
[ADR-004](decisions/2026-12-25-durable-storage-consistency.md).

### The order of the writes and the commit point

The library always writes its **decision** before the effect it authorises, and the receipt is
returned only after the decision is committed:

| Operation | The writes, in order | The receipt is returned after |
| --- | --- | --- |
| `enqueue` (a fresh registration) | 1. the row of the scheduler - 2. the metadata | the metadata is committed |
| `REPLACE` / `UPDATE` | 1. the row of the scheduler - 2. the metadata | the metadata is committed |
| `cancel` | 1. the row of the scheduler is removed - 2. the metadata says `CANCELLED` | the state of the work item is settled |
| a run | 1. the metadata (`RUNNING`, the checkpoint, the terminal state) - 2. the engine's effect (the removal, the reschedule) | the metadata of the outcome is committed |

A crash in one of those windows is not a lost work item - the matrix of
[ADR-004](decisions/2026-12-25-durable-storage-consistency.md) names the state after the restart
and the outcome of every one of them. Two of them are gaps that
[#77](https://github.com/gazon1/kmpworkmanager/issues/77) closes:

- the **cancellation intent** is not durable before the row is removed: a crash in that window
  leaves an `ENQUEUED` metadata without a row, and the reconciliation reports the item as
  `UNRESOLVED` instead of `CANCELLED`. The work item never runs again and it is not lost - but the
  fact that the caller cancelled it is not durable;
- the **retry deadline** is durable but is not re-applied: a crash between the metadata write and
  the reschedule leaves the row with its old execution time, so the retry runs earlier than the
  documented backoff.

### The lock of the database

SQLite serialises the writers. The engine's claim and heartbeat are writes, and the library's
metadata transaction is a write: while the library writes, the engine's claim loses the race and
the work item is **delayed**, not lost - it runs as soon as the transaction is committed. The
claim waits for the busy timeout of the consumer's `DataSource` and fails with `SQLITE_BUSY` if
the lock is held longer than that; the engine retries the claim on a later poll, so the delay is
bounded by the next poll. A heartbeat that loses four times in a row ends the lease, so the window
in which the library holds the write lock is kept short on purpose. The backend is not a
concurrent multi-writer system, and it does not pretend to be one.

## Capability table

Guarantees are `BEST_EFFORT` unless noted. An absent capability is rejected with
`BackendResult.Unsupported(capability)`, never silently ignored.

### Supported

| Capability | Guarantee | Durable meaning |
| --- | --- | --- |
| `ONE_TIME` | `BEST_EFFORT` | Runs once; the registration is committed before the receipt is returned. |
| `PERIODIC` | `BEST_EFFORT` | Fixed delay, like the in-process backend: the next run is one interval after the **completion** of the previous one. |
| `EXACT_TIME` | `BEST_EFFORT` | The due time is persisted; a restart does not move it. |
| `WINDOWED` | `BEST_EFFORT` | The window start is the due time, the window end acts as the deadline. |
| `PERIODIC_FLEX` | `BEST_EFFORT` | The run is placed in the second half of the flex window of each period. |
| `PERSISTENT_SCHEDULE` | `GUARANTEED` | The registration, its payload and its next run time survive a restart of the process. |
| `PROCESS_DEATH_RECOVERY` | `BEST_EFFORT` | An interrupted registration is reconciled at startup. Idempotent work is retried; non-idempotent work is reported as interrupted instead of being replayed. |
| `TASK_TAGS` | `GUARANTEED` | The tags are indexed in the database, so a tag cancellation survives a restart. |
| `TASK_DEADLINE` | `BEST_EFFORT` | Work that is past its deadline is skipped instead of executed. |
| `TASK_CANCELLATION` | `BEST_EFFORT` | Cancels the registration. A work item that is already running is reported as *currently executing*, not as stopped. |
| `ALL_TASK_CANCELLATION` | `BEST_EFFORT` | Cancels every registration this backend owns. |
| `TAG_CANCELLATION` | `BEST_EFFORT` | Cancels the registrations carrying the tag, through the durable tag index. |
| `WORKER_TYPE_CANCELLATION` | `BEST_EFFORT` | Cancels the registrations running the worker key, through the durable metadata. |
| `TASK_STATE_OBSERVATION` | `BEST_EFFORT` | A snapshot of the persisted state. The state of a running work item is persisted by the backend, not by the engine. |
| `TASK_QUERY` | `BEST_EFFORT` | A query over the persisted metadata, not over the engine's due-time queue. |
| `EXECUTION_HISTORY` | `BEST_EFFORT` | The persisted metadata of the finished work; it is pruned by the [retention policy](#retention). |
| `TASK_CHAINS` | `BEST_EFFORT` | The steps run in order, the workers of one step run in parallel, and the checkpoint of a chain survives a restart. |

### Not supported

| Capability | Why | What a consumer gets |
| --- | --- | --- |
| `BOOT_RECOVERY` | Nothing starts a JVM after an operating system reboot. | No boot handling; the recovery happens when the **application** starts. |
| `CONTENT_URI` | A content URI trigger needs an operating system content resolver. | `BackendResult.Unsupported(CONTENT_URI)`. |
| `DEVICE_IDLE`, `ALLOW_WHILE_IDLE`, `BATTERY_CONSTRAINTS`, `STORAGE_CONSTRAINTS`, `NETWORK_CONSTRAINTS`, `UNMETERED_NETWORK_CONSTRAINT`, `CHARGING_CONSTRAINT` | No OS signal to read. | `BackendResult.Unsupported(<capability>)`. |
| `CHAIN_PROGRESS` | Chain progress flushing is an Android-engine operation. | `BackendResult.Unsupported(CHAIN_PROGRESS)`. |

Constraints are **rejected, not ignored**: a request that carries an unsupported constraint is
refused with the capability that is missing.

There is **no multi-instance capability**: the supported deployment model is one backend owner
per database (see [The deployment model](#the-deployment-model)).

## The semantics

### Enqueue

`enqueue()` returns `Success(ScheduleReceipt)` **only after the registration is committed**.
A receipt is never a promise about work that was only queued in memory. A storage failure is
reported as `BackendResult.Failure` or `BackendResult.Rejected(STORAGE_UNAVAILABLE)` - never as
a false success.

**A cancelled call is not a storage failure.** When the coroutine that called `enqueue()` is
cancelled, the call ends with a `CancellationException` - the cancellation is not swallowed and
not reported as a `BackendResult.Failure`. The database keeps the state that was really reached:
a cancellation that arrives before the first write starts no registration at all, and a
cancellation that arrives after the first write lets the critical sequence finish - the
registration is committed and compensated as the write needs it - before the cancellation is
passed on to the caller.

- A registration that was committed and whose **metadata** write failed is **compensated**: the
  row is removed again, so a failed enqueue leaves nothing behind. A row that the scheduler
  claimed in the meantime is not removed by the compensation - it belongs to the execution that
  is running, and that execution removes it when it is done. That execution runs **no** worker:
  the registration did not commit its metadata.
- A **replacement** whose metadata write failed is **compensated** too: the previous
  registration is given back - its payload **and** its next run time, because a periodic
  registration that came back with a recomputed schedule would move its cadence - and the
  caller gets a failure. The compensation is conditional: a row that another registration
  owns in the meantime is not written over, that registration survives instead.
  A replacement that the scheduler claimed in the meantime runs **no** worker either: the row
  belongs to the execution that is running, and that execution gives the previous
  registration back in its completion. The work item is reported as unresolved.

### The existing-work policies

| Policy | What it does | Difference from the in-process backend |
| --- | --- | --- |
| `KEEP` | The existing registration keeps its payload **and** its next run time. | The same. |
| `REPLACE` | The payload and the schedule are replaced. A **fresh** registration is created when the previous one is already gone - that is what a replacement means. | The same. |
| `UPDATE` | The payload is replaced, the **schedule is kept**, and the attempt counter and the chain checkpoint are **not** reset. If there is no registration, the request is **rejected** - `UPDATE` is not an enqueue. | The in-process backend ignores `UPDATE` on a one-time registration and treats it as a replacement. The durable backend applies it to every trigger kind, because the payload and the schedule live in different places and both can be updated. |

A `REPLACE` and an `UPDATE` across **trigger kinds** are refused with an explicit rejection:
the trigger of a registration cannot change under the same id, because the engine's task
identity is the work id.

**The known limitation of `UPDATE` on a chain.** An update replaces the payload of the
registration, and the payload of a chain carries its steps. The update keeps the schedule, the
attempt counter and the **checkpoint** of the chain, but it **resets the output of the last
confirmed stage** and the running marker, and it may replace the steps of the chain by a
different list. The contract of an update of a chain - whether it replaces the chain or updates
it in place, and what it does with the progress of a chain that already ran - is **not defined
yet**. Until it is, an update of a chain that already made progress is a thing the consumer
should not rely on: a checkpoint that does not match the new steps is read as damaged state and
the chain is reported as unresolved work instead of running. This limitation is tracked as a
separate task ([#70](https://github.com/gazon1/kmpworkmanager/issues/70)).

### Cancel

| Situation | What the caller gets |
| --- | --- |
| The work item is registered and idle | `Success` - the registration is removed and the metadata says `CANCELLED`. |
| The work item is **not** registered | `Success` - the caller asked for a state that already holds. |
| The work item was already cancelled | `Success` - the same reason. |
| The work item is **running right now** | `Rejected(WORK_ITEM_CURRENTLY_EXECUTING)` - the work was **not** stopped, and the backend does not claim that it was. |
| The storage fails while the cancellation is written | `Failure` - the storage error is reported to the caller instead of being thrown at it. The work item does not claim that it is queued any more. |

SPI v1 has one cancel operation and one result type, so "not found" and "cancelled" cannot be
told apart. The running case is the one that matters, and it gets its own reason
(`RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING`, added in this release) instead of a success
that did not happen.

**Cooperative cancellation** - asking a running worker to stop - is not implemented in this
release. A cancelled registration is never picked up again; a running one runs to its end.

**A cancellation is two writes, and it is settled after both of them.** The row of the
scheduler is removed first, the state of the work item in the metadata table afterwards - the
two stores can not commit at once. When the second write fails, the state of the database is
read back before anything else is written: a state that says `CANCELLED` means that the commit
happened all the same - the cancellation is complete and the error of the storage is only a
diagnostic - and a state that still says `ENQUEUED` is written again, so that the work item does
not look active, and the failure is reported to the caller. The registration of the work item is
**never** restored: a work item that was cancelled may not run again, and no worker runs for a
work item whose state is unknown.

**A cancellation of many work items is partial by nature.** The work items are cancelled one by
one - through the same path as the cancellation of a single one - and a failure of one of them
does not stop the others. The result reports what really happened: a failure of the storage is a
`Failure` with the counts of the work items that were cancelled, that were running and that were
refused, and a work item that is running is still `Rejected(WORK_ITEM_CURRENTLY_EXECUTING)`.

**A cancellation and a registration of the same work item do not interleave.** Both write the
same two things - the row of the scheduler and the metadata of the work item - and the backend
holds them together with a lock that belongs to the work item: a cancellation that ran between
the two writes of a registration would leave a registration without a row and a metadata that
claims that the work item is queued - a phantom registration that no execution will ever run.
The lock is **per work item**: a cancellation of one work item never holds the registration of
another one, and it is released before a worker runs. The order of the two operations is the
order of the lock: a cancellation that comes after a registration removes the registration it
registered, and a cancellation that comes before it is followed by a registration that behaves
as a new one according to its existing-work policy.

### Recovery

`PlatformBackend.start(context)` is synchronous, and the startup runs on the caller's thread:

1. the `DataSource` is validated (`autoCommit`);
2. the schema is migrated and validated;
3. the persisted work is reconciled (see below);
4. the worker keys are resolved against the configured execution host;
5. **only then** does the backend accept operations. Before that, every operation is refused
   with `Rejected(BACKEND_NOT_READY)`.

The reconciliation does one of three things per registration:

| State found | What the recovery does |
| --- | --- |
| A row without metadata that was **never claimed** (a crash between the two writes) | The metadata is recreated from the payload. The work item is not lost and not registered twice. |
| A row without metadata that **was claimed** (a crash between the two writes, after the engine handed the work item to a worker) | The work item may have run, and the chain checkpoint went with the lost metadata. A chain that contains a stage that may not be repeated is **not** run from its first stage again: it becomes `INTERRUPTED` with a reason and its registration is removed. A chain whose every stage may be repeated runs again from its first stage - the caller's assertion covers the repeat. |
| A row that is **newer** than its metadata (a crash between the two writes of a transition) | The metadata is refreshed from the row: the worker key, the payload version and the idempotency assertion of the registration that was really written. The state, the attempt counter and the chain checkpoint are kept - they belong to the library. |
| Metadata in a terminal state (the process died before the row was removed) | The row is removed. A finished one-time item never runs again. |
| Metadata says `RUNNING` but the row is gone | The item becomes `INTERRUPTED` with a reason. The outcome is unknown, and the item stays visible. |
| Metadata says `ENQUEUED` but the row is gone | The item becomes `UNRESOLVED` with a reason: the registration is gone - the process died between the removal of the row and the write of the terminal state - and the work item is **not** registered again, because the payload is not part of the metadata. No worker runs for it, and it does not look queued any more. |
| Metadata of a chain whose stage was running | The chain continues at its checkpoint. The interrupted stage is only repeated when every worker of it may be repeated - otherwise the chain becomes `INTERRUPTED` with a reason. |
| The persisted state of a chain that cannot be interpreted | The chain runs **no worker**: it becomes `UNRESOLVED` with a reason, its payload bytes are kept in the quarantine table, and its registration is removed. |

A registration whose payload cannot be decoded, or whose worker key the host does not support,
is **quarantined**: the payload bytes and the reason are kept, the work item is not executed,
and nothing is dropped silently. `DurableJvmBackend.unresolvedWork()` lists the quarantined
items.

#### The window between the two writes

A registration is written in **two** stores: the scheduler row first, the metadata in its own
transaction afterwards. The two cannot be written in one transaction - they live on two
connections - and the row is the queue, so it has to exist before the metadata describes it.
The window between them is real, and the consequences are bounded like this:

- The engine polls the scheduler table on its own, so it can claim the row of a registration
  whose metadata is not written yet. The execution of such a claim **waits** for the
  registration of its work id: the worker runs only after the metadata of that registration was
  committed, and a registration that failed commits no worker at all - its work item is reported
  as unresolved. The registrations of one work id are **serialized**, and the outcome of a
  registration belongs to the **payload** it wrote: a registration that failed never decides the
  fate of another registration of the same work id, and the registrations of different work ids
  never wait for each other.
- The outcome that the coordination publishes describes what an operation **did**, not what its
  call returned. An operation that changed nothing - a refused replacement of a running work
  item, an update of a registration that does not exist, a registration that kept the existing
  one - publishes **no** outcome at all: the registration that is in the database is not its
  own, and it may not overwrite the outcome of the operation that wrote it. The information about
  a registration that has to be given back therefore survives the operations that follow it,
  until the execution that owns it gave it back.
- The window that is left is the death of the process between the two writes: the
  row survives without its metadata, and the bookkeeping of a run that was never started - the
  state, the attempt counter and the chain checkpoint - is lost. The registration is not lost:
  the payload of the row is the whole truth about what was registered.
- The recovery of such a registration **distinguishes the two cases with the claim of the
  engine**: a row that was never claimed never ran, so its metadata is recreated and the work
  item runs. A row that **was** claimed was handed to a worker of a process that is gone, so
  the outcome of that worker is unknown - and the missing metadata is **not** a proof that it
  did not run.
- A chain whose metadata was lost lost its **checkpoint** with it: the chain cannot continue
  where it stopped, because the progress of a chain only exists in the metadata table. The
  chain is therefore run again from its first stage only when every one of its stages may be
  repeated. Otherwise it is reported as `INTERRUPTED`, with its diagnostic, and the consumer
  decides what to do with it.

This is the exact boundary of the limitation: the **progress** of a chain lives in the metadata
table, and the registration row does not carry it. Making the progress survive the window needs
a change of the registration protocol - it is a separate task
([#69](https://github.com/gazon1/kmpworkmanager/issues/69)), not a detail of this release.

The whole window - every cross-store operation, every crash boundary and the outcome of each one
- is written down in
[ADR-004](decisions/2026-12-25-durable-storage-consistency.md).

### The worst-case recovery delay

An interrupted work item is not recovered before the **lease** expires. The worst case is

```text
heartbeatInterval × missedHeartbeatsLimit + pollingInterval
```

which is **1 s × 4 + 0.2 s ≈ 4.2 s** with the default configuration. A heartbeat timeout is a
failure-detection heuristic, not a proof that the old worker had no external side effect.

### At-least-once, never exactly-once

A process that dies between the external side effect of a worker and the commit of its outcome
leaves an ambiguous state, and the work **may run again**.

- `isIdempotent = true` is an explicit **caller assertion**. Interrupted idempotent work is
  retried according to the policy above.
- Interrupted **non-idempotent** work with an ambiguous completion is **not** replayed. It is
  reported as `INTERRUPTED` with a reason.
- A **chain** is decided by the stage that was interrupted: the assertion of the stage decides,
  not the assertion of the whole work item - see [Chains](#chains).

The other half of the contract is what the library **cannot** do: a local database cannot make
an external side effect exactly-once. If a stage may have had its side effect and its
completion was not confirmed by a checkpoint, the stage may run again - the durable backend
cannot promise that it does not, and it does not pretend otherwise. The idempotency of the
external operation stays the responsibility of the worker implementation.

An **unknown or contradictory** state is never read as a permission to repeat: a state that
cannot be interpreted - a checkpoint outside of the chain, a running stage that contradicts the
checkpoint, an output that cannot be read - is reported as unresolved work, and the work item
runs no worker at all.

### Retry

KMP WorkManager owns `maxRetries`, the backoff policy, the attempt counter and the terminal
decision. The engine's own retry mechanism is only the mechanism that enacts that decision, so
the attempt counter is never compounded by a second retry policy. The attempt count and the
next-attempt deadline are **persisted**: a restart restores the retry state instead of
resetting it.

### Chains

The steps of a chain run in order and the workers of one step run in parallel. A chain step whose
worker asks for a retry is retried on its own.

The **checkpoint** - the number of stages of the **original** chain that completed - is persisted,
so a restart continues with the next stage instead of running the whole chain again. The index is
absolute: it counts the stages of the whole chain, not the stages of the shortened list a
recovered chain runs. A checkpoint that counted the shortened list would name an earlier stage
after the second restart, and the chain would run a stage that is already confirmed. The
checkpoint never moves backwards.

The **output of the last completed stage** is persisted with it, in the same write: a stage that
merges the output of its predecessor gets the same input after a restart that it would have
gotten without the interruption. The output is not written to the log and not part of the
metadata export - it may hold the caller's data.

The idempotency of a chain is decided **per stage**, not per work item: a chain has no flag of
its own. The stage that was running when the process died is the boundary of the unknown, and it
may only be repeated when **every** worker of that stage may be repeated - the workers of one
stage run in parallel, so one non-idempotent worker makes the outcome of the whole stage unknown.
A stage that was not running - the process died *between* two stages - has no unknown outcome, and
the chain continues at its checkpoint.

The crash window between the side effect of a stage and the commit of its checkpoint cannot be
made atomic. A chain stage that repeats there is exactly the at-least-once case above: the
caller's idempotency assertion of that stage has to cover it.

#### The order of the writes of a stage

The stage of a chain is written in this order, and every step of it is committed before the
next one starts:

```text
the running marker of the stage  ->  the worker of the stage  ->  the checkpoint of the stage
```

The **running marker** is written before the first worker of the stage starts: it is the
boundary of the execution whose outcome would be unknown if the process died inside the stage.
The **checkpoint** - the number of confirmed stages and the output of the stage - is written in
one write after the stage completed, and it clears the running marker. The four crash points
follow from that order:

| The process died | What the persisted state says | What the recovery does |
| --- | --- | --- |
| before the running marker of the next stage - that is, **between** two stages | The previous stage is confirmed, no stage is running | The chain continues at its checkpoint: the next stage runs, and the confirmed stage does not run again. |
| after the running marker, before the worker | The stage is running | The stage may only be repeated when every worker of it may be repeated. |
| after the side effect of the worker, before the checkpoint | The stage is running | The same: the outcome of the stage is unknown. |
| after the checkpoint of the last stage, before the terminal commit | Every stage is confirmed, no stage is running | The chain finishes without running a stage again. |

The first row is the state a process death **between** two stages leaves behind, and it is
covered by a crash test: a real child JVM is killed in that window, and the chain continues at
its checkpoint without running the confirmed stage again. A death **before** the running marker
of the next stage leaves the very same state behind - the persisted state cannot tell the two
apart, and it does not have to: the next stage did not start in either of them.

The state of a chain is **read, not guessed**. A checkpoint that names a stage outside of the
chain, a running stage that names no stage of the chain or contradicts its checkpoint, and an
output that cannot be read as a JSON object are damaged state: the chain runs no worker at all,
and it is reported as unresolved work with a diagnostic. A damaged checkpoint is never clamped
into the chain - clamping it would run stages that are confirmed already, or would claim a
chain that never ran. An output that cannot be read is never read as "no output": the stage that
merges it would run with another input than it would have run with. The stages that do not need
the output are not restricted by it.

## The missed-run policy

A periodic registration has an occurrence every interval. A process that was down missed some
of them, and the durable backend decides what happens to them. The default is the **conservative**
one, and the in-process cadence - a **fixed delay**, the next run one interval after the
completion of the previous one - is never changed into a fixed-rate calendar.

| Trigger | `SKIP` (default) | `RUN_ONCE` | `REPLAY_ALL` |
| --- | --- | --- | --- |
| `OneTime` | The occurrence runs once when the process starts, if it is still eligible. A one-time item has exactly one occurrence, so there is nothing to replay. | The same - one occurrence, one run. | Not applicable: a one-time item has no occurrence sequence. |
| `Exact` | The instant runs once when the process starts, if it is still eligible. There is never a duplicate event for one timestamp. | The same. | Not applicable. |
| `Windowed` | The window start is the due time; work past the window end is skipped, never executed late. | The same. | Not applicable. |
| `Periodic` | The missed occurrences are discarded; the next regular occurrence is the next run. No catch-up burst. | The missed occurrences are collapsed into one run that happens right away; the cadence continues from there. | Every missed occurrence is replayed, one after the other, within the bounds. |
| Daily / weekly recurrence | Owned by Core's `RecurrenceCalculator` (see the [calendar recurrence](jvm-backend.md#calendar-recurrence)); the durable backend applies the same policy to the occurrences it enumerates. | | |

The rules that hold for every policy and every trigger:

- A **retry is not a missed occurrence.** A run that failed keeps its own attempt counter and
  its own backoff.
- An **expired deadline is not revived** by a replay.
- The **bounds**: `REPLAY_ALL` is bounded by a maximum number of occurrences
  (`DurableMissedRunPolicy.maxOccurrences`) **and** by a maximum age
  (`DurableMissedRunPolicy.maxAgeMillis`). The tighter bound wins, and the occurrences outside
  it are skipped.
- `REPLAY_ALL` requires `isIdempotent = true`. Replaying work that may have side effects is
  how a payment is charged twice; non-idempotent work is never replayed blindly, and the
  combination is refused at enqueue time.
- One work item is never executed **concurrently with itself**, not even while it replays.
- The cadence stays a **fixed delay** after the replay: a replay is not a catch-up burst.
- A replay that a **process death** interrupts **continues** after the restart: the occurrences
  that are still owed are persisted with the metadata, so the restart resumes the replay instead
  of dropping the occurrences that were owed. The bound of the policy still holds.

The policy of a registration is the policy of the backend
(`DurableBackendConfig.missedRunPolicy`), and it is written into the payload of the
registration - so the decision of a recovery is the decision of the configuration, not a guess
of the running process.

## Data at rest

### The inventory

What the backend persists, and where:

| Value | Where | Notes |
| --- | --- | --- |
| The work id | `kmp_work_meta.work_id`, `scheduled_tasks.task_instance` | The identity of the work item. |
| The worker key | `kmp_work_meta.worker_key`, in the payload | The key of the worker to run. |
| The **input JSON** | `scheduled_tasks.task_data` (the versioned payload blob) | **The caller's data.** It may hold anything the caller put into it. |
| The trigger | in the payload | The one-time delay, the exact instant or the periodic interval. |
| The constraints and the retry policy | in the payload | The maximum retries, the backoff policy and the backoff delay. |
| The tags | `kmp_work_tag` | The tag index. |
| The deadline | in the payload and in the metadata | An absolute instant. |
| The idempotency assertion | `kmp_work_meta.is_idempotent` and in the payload | The caller's assertion, never inferred. |
| The attempt counter and the next attempt deadline | `kmp_work_meta.attempt`, `kmp_work_meta.next_attempt_at` | The retry state. |
| The state and the timestamps | `kmp_work_meta.state`, `created_at`, `updated_at`, `last_started_at`, `last_finished_at` | The library-visible state. |
| The chain checkpoint | `kmp_work_meta.completed_step_index` | The number of stages of the chain that completed. |
| The output of the last completed stage | `kmp_work_meta.chain_output` | The input of the next stage after a restart. It may hold the worker's own data. |
| The stage that was running | `kmp_work_meta.running_step_index` | The boundary of the unknown: the stage whose outcome is unknown if the process died inside it. |
| The **error message** | `kmp_work_meta.last_error` | The failure message of the last attempt - it may quote the caller's data. |
| The chain steps and their inputs | in the payload | The per-step input JSON. |
| The replay bookkeeping | `kmp_work_meta.replay_remaining`, `replay_occurrence` | The missed-run replay state. |
| The unresolved reason | `kmp_work_meta.unresolved_reason`, `kmp_work_quarantine.reason` | Why a work item could not be resolved. |
| The payload bytes of an unresolved item | `kmp_work_quarantine.payload` | The evidence, kept so the item can be repaired or exported. |

### Redaction

- The **raw input JSON is never logged**. The backend logs the work id, the worker key, the
  state and the reason - never the payload, never the input, never the payload bytes.
- The **metadata export** (`DurableJvmBackend.exportMetadata()`) contains the identity, the
  state, the attempt counter and the timestamps - **not** the input. It is a backup of the
  library's bookkeeping, not a dump of the payload.
- A payload that cannot be decoded is reported by **reason**, not by its content: the
  diagnostic says "the payload could not be read", not what was in it.
- The **error message** of a failed attempt is the worker's own message, and a worker may put
  anything into it. If the worker's message can hold secrets, the worker should not write them
  into the message - the backend stores what the worker says.

### Encryption

**Encryption at rest is the consumer's responsibility in this release.** The Xerial SQLite JDBC
driver does **not** encrypt the database file, and the library does not implement an encryption
of its own: a home-grown scheme without a key management story is worse than an honest
"not encrypted". A consumer that needs encryption at rest has to bring it - an encrypted file
system, an encrypted volume, or a database that supports it.

### File placement

The backend never creates a file, so it never picks a location. A consumer that points it at a
SQLite file has to place that file with the permissions of the application data directory:
owner-only, **not** a world-readable directory, not a shared temp directory. A database in
`/tmp` is readable by every user on the machine.

### Retention

| What | Policy |
| --- | --- |
| Completed, cancelled and terminally failed work | Pruned by `DurableJvmBackend.purgeTerminalHistory(beforeEpochMillis)`, which removes **terminal** rows older than the given instant and returns how many it removed. |
| Pending, retrying and unresolved work | **Never** pruned. A retention limit never removes work that still has to run, and never removes a quarantined item - the evidence stays. |
| The execution history | `clearExecutionHistory()` clears the history of the finished work. It is not a purge of the registrations. |
| Old schema versions | The migrations are ordered and additive; an old version is migrated in place, never dropped and recreated. |
| The replay metadata | It belongs to the registration and disappears with it. |

`close()` is **not** a purge: closing the backend stops its local polling and execution, and
leaves the committed schedules and the chain checkpoints intact.

### Backup and restore

The scheduler table and the library's metadata tables are **two separate stores**. A backup
that keeps only one of them is not a consistent backup.

For a SQLite database in WAL mode, the supported backup method is:

```sql
VACUUM INTO 'backup.db';
```

**Copying the main database file alone while the database is live is not safe** - the
committed data may still be in the WAL file. The same applies to a copy of the WAL files alone.
`VACUUM INTO` produces a consistent snapshot of the whole database.

A restore is a file copy of that snapshot: the schema, the registrations, the metadata and the
chain checkpoints come back together, because they were captured together. The test
`DurableSecurityRetentionTest` restores a backup and asserts that the schedule **and** the
chain checkpoint survived.

### Corruption

The backend **fails closed**:

- A database file that cannot be opened, a schema that cannot be migrated and a schema version
  that is **newer** than the one this build understands all fail the **startup**. The backend
  does not accept work against a partially recovered registry.
- A corrupt database is **never** silently recreated over the damaged one. There is no
  "delete the file and start fresh" path, and no `close()` that deletes anything.
- A single unreadable **payload** does not fail the startup: the work item is quarantined with
  its bytes and its reason, and the rest of the backend keeps working.

## The engine version

The scheduler engine is **pinned**: db-scheduler **17.3.0** is the version the backend is built
and proven against. The version is a single constant in the build of the module, and the
dependency and the compatibility test use it, so that an upgrade is a change of one line.

db-scheduler 17.3.0 has no public payload-only update API for a periodic registration: the
adapter writes the payload into the table of the engine and leaves the schedule alone. That
compatibility write is proven by a behavioural test - the update of a periodic registration
keeps the execution time and changes only the payload - and the test is **tied to the pinned
version**: it fails when the engine is upgraded, because the schema, the migrations, the task
identity rules and the update APIs of the new version have to be checked again.

## The deployment model

**One JVM process, one backend owner, per database.** The engine's claim protects a work item
against a second execution, and that is what the guarantee rests on. Two backend processes
against the same database are **not** a supported configuration:

- there is no multi-instance capability in the capability table;
- the tests that open a second backend on the same database are **characterisation** tests -
  they document what happens, they do not promise it;
- the recovery is written for a single owner: a second process would reconcile the rows of the
  first.

The first release does not claim **exactly-once** side effects either, and it does not claim
**OS boot recovery**: nothing here starts a JVM after a reboot.

## Diagnostics

| Call | What it gives |
| --- | --- |
| `DurableJvmBackend.unresolvedWork()` | The quarantined work items: the id, the reason and when it was quarantined. |
| `DurableJvmBackend.exportMetadata()` | The metadata of the persisted work as JSON lines - without the input. |
| `DurableJvmBackend.purgeTerminalHistory(before)` | Removes the terminal history older than the instant and returns the count. |
| `DurableJvmBackend.clearExecutionHistory()` | Clears the execution history. |

## Conformance

The durable backend is proven against the **shared** conformance suite of the backend SPI
(`com.github.gazon1.kmpworkmanager:kmpworkmanager-testing`) - the same suite the in-process backend is proven
against. It runs in the *durable profile* of that suite:

```kotlin
class DurableBackendConformanceTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = DurableJvmBackend(dataSource)

    // The durable seam: the same storage, opened twice.
    override fun durableProfile(): DurableConformanceProfile = object : DurableConformanceProfile {
        override fun open(scope: CoroutineScope): PlatformBackend = DurableJvmBackend(dataSource)
        override fun reopen(scope: CoroutineScope): PlatformBackend = DurableJvmBackend(dataSource)
    }
}
```

The profile adds the one guarantee an in-process backend cannot express: the suite closes the
backend and opens a second one against the same storage, and the pending work item runs. The
process-death guarantee stays in the crash suite of this module, where a child JVM is really
killed - the shared suite reports it as *advertised but not covered* instead of pretending
that it ran.

The report of the suite tells the four outcomes apart - **passed**, **failed**, **skipped**
(the capability is not advertised) and **advertised but not covered** - and the run fails when
the backend advertises a capability whose group was skipped, failed or never ran. A skipped
group is never counted as a pass.

The suite is run a second time from the independent consumer, against the *published*
artifacts:

```sh
scripts/test-jvm-durable-backend-consumer.sh
```

## See also

- [The ADR](decisions/2026-12-24-durable-jvm-backend.md) - why the substrate, the storage
  contract, the identity model and the failure semantics are what they are.
- [ADR-004](decisions/2026-12-25-durable-storage-consistency.md) - the ownership and the
  transaction model of the two stores, the evidence of the pinned engine and the crash-boundary
  matrix of every cross-store operation.
- [The in-process JVM backend](jvm-backend.md) - the default, and the one without a database.
- [ADR-002](decisions/2026-12-23-db-scheduler-spike.md) - the spike that chose the engine.
