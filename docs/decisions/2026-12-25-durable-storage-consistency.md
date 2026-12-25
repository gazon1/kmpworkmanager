# ADR-004 — the durable storage consistency model: one decision store, one effect store, reconciled

- Status: Accepted
- Date: 2026-12-25
- Issues: [#73](https://github.com/gazon1/kmpworkmanager/issues/73), [#38](https://github.com/gazon1/kmpworkmanager/issues/38), [#42](https://github.com/gazon1/kmpworkmanager/issues/42), [#43](https://github.com/gazon1/kmpworkmanager/issues/43), [#45](https://github.com/gazon1/kmpworkmanager/issues/45), [#46](https://github.com/gazon1/kmpworkmanager/issues/46), [#69](https://github.com/gazon1/kmpworkmanager/issues/69), [#70](https://github.com/gazon1/kmpworkmanager/issues/70)
- Related: [ADR-003 — the durable JVM backend](./2026-12-24-durable-jvm-backend.md), [ADR-002 — db-scheduler as the persistent JVM scheduler substrate](./2026-12-23-db-scheduler-spike.md)
- Implementation: `kmpworker-jvm-durable`, [docs/jvm-durable-backend.md](../jvm-durable-backend.md)
- Evidence: [the transaction experiment of the spike](../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedTransactionExperimentTest.kt), [the experiment of the shared database](../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedDatabaseExperimentTest.kt), [the experiment of the Room stack](../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/RoomJdbcIsolationTest.kt)
- Research: [db-scheduler 17.3.0 — one database, one transaction, one repository](../research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md)

## Context

The durable JVM backend of [ADR-003](./2026-12-24-durable-jvm-backend.md) keeps **two** stores in
one database:

- **db-scheduler's table** (`scheduled_tasks`) owns the due time, the claim, the lease and the
  payload blob;
- **the library's tables** (`kmp_work_meta`, `kmp_work_tag`, …) own the identity, the state
  machine, the attempt counter, the retry deadline, the execution history and the chain
  checkpoints.

PR #68 committed that split and the protocol that keeps it consistent: a write is two steps, the
scheduler row first and the metadata afterwards, and a crash between the two is repaired by the
startup reconciliation. That protocol works, and this ADR does not throw it away. But it was
written as an implementation, not as a decision: **nobody had established what the pinned engine
actually allows**, and the honest answer decides how much of the protocol has to exist at all.

This ADR answers the question of issue #73 with evidence, records the ownership model and the
transaction model that follows from it, and names the two gaps in the current protocol that have
to be closed.

## The question

Can the scheduler's writes and the library's writes share **one** JDBC transaction with the
pinned db-scheduler **17.3.0** and the adapter of PR #68 - and if not, what is the smallest
consistency protocol that has explicit crash guarantees?

The question has five levels, and only the last one is the interesting one:

| Level | What it means | Holds today? |
| --- | --- | --- |
| **same database file** | both stores live in one SQLite file | **yes** - the library's tables are SQLite and the engine's table is in the same file |
| **same DataSource / pool** | both stores borrow from one pool | **yes** - the same `DataSource` is handed to the engine and to the library |
| **same JDBC connection** | both stores write through one connection | **only for the writes the library performs itself** - the engine borrows a connection per statement |
| **same transaction** | both stores commit together | **no** - the engine's client writes are their own transaction |
| **atomicity across the stores** | both writes happen or neither happens | **no** - a crash between them leaves one store ahead |

The first two rows are **not** evidence for the last one. They are facts about the file and the
pool; atomicity is a fact about a transaction.

## The evidence: what the pinned engine does with a transaction

### The API facts (db-scheduler 17.3.0)

The engine is a plain `implementation` dependency of `:kmpworker-jvm-durable` and it is pinned to
`17.3.0` (see `kmpworker-jvm-durable/build.gradle.kts`). Its behaviour was read from the sources
of that exact version (`db-scheduler-17.3.0-sources.jar`):

| Fact | Where | What it means for the backend |
| --- | --- | --- |
| The **only** injection point is the `DataSource`. | `SchedulerBuilder` takes a `DataSource` and a list of tasks; it builds the `JdbcTaskRepository` itself and offers **no** hook for a `TaskRepository`, a `JdbcRunner`, a `Connection` or a `ConnectionSupplier`. | The engine's writes cannot be asked to run on a connection the library owns. |
| The jdbc helper library has a public `ExternallyManagedConnection` - a `ConnectionSupplier` that never closes the connection and never manages a transaction - but the scheduler does **not** use it. | `SchedulerBuilder#build` constructs both repositories itself (`new JdbcTaskRepository(dataSource, ...)`), and the only `JdbcTaskRepository` constructor that takes a `JdbcRunner` is `protected`. | There is **no public API** that points the engine's writes at a connection of the caller - not a `Connection`, not a `ConnectionSupplier`, not a `JdbcRunner`, not a `TaskRepository`. |
| The client writes go through `StandardSchedulerClient` → `TaskRepository.createIfNotExists` / `rescheduleIfNotPicked` / `removeIfNotPicked`. | `SchedulerClient$StandardSchedulerClient` | The library's registration operations are ordinary repository calls - nothing more. |
| Every statement borrows **and closes** a connection. | `com.github.kagkarlsson.jdbc.JdbcRunner#withConnection`: the connection comes from the `ConnectionSupplier` for the statement and is closed in the `finally` - **unless** the supplier reports `isExternallyManagedConnection()`. The supplier of the builder is a `DataSourceConnectionSupplier`, which reports `false`. | A connection handed to the engine is gone after the first statement. The engine closes what it borrows - **after every statement**, not only at the end of an operation. |
| With `autoCommit = true` the engine does not commit: the statement is auto-committed. | `JdbcRunner#shouldManageTransaction` | This is why the backend demands an auto-commit `DataSource` ([ADR-003](./2026-12-24-durable-jvm-backend.md)). |
| With `autoCommit = false` and `commitWhenAutocommitDisabled = false` the engine **neither commits nor rolls back**. | `JdbcRunner#shouldManageTransaction`: "when auto-commit is disabled, we assume the transaction is externally managed" | This is the engine's **documented** behaviour for an externally managed transaction - and it is the only door into a shared transaction. |
| The `ThreadLocalTransactionContextProvider` is a **nested-transaction guard**, not a transaction context. | `com.github.kagkarlsson.jdbc.TransactionManager#inTransaction` throws when a transaction is already open; the repository's statements never consult the provider. | A transaction opened through the engine's own `JdbcRunner` cannot be joined by another `JdbcRunner`. |
| The engine's **own** repository always commits. | `SchedulerBuilder#build`: the scheduler's repository is built with `commitWhenAutocommitDisabled = true`, the client's with the builder's option (default `false`). | The claim, the heartbeat, the removal and the release of a dead execution are always their own committed transaction - on the engine's threads. |

### The experiment

The behaviour behind these API facts was verified by a runnable experiment in the spike module -
isolated, disposable and not published
(`spikes/db-scheduler-spike/.../SharedTransactionExperimentTest.kt`):

| Scenario | Result |
| --- | --- |
| The engine's write while the caller holds a transaction | The engine's row is **already committed** when the call returns: it is a **second commit**, not a part of the caller's transaction. |
| The same, with a transaction-aware `DataSource` (a wrapper that hands the ambient transaction of the calling thread to the engine) | The engine's write **joins** the caller's transaction: an independent connection sees neither row until the caller commits, and a rollback discards both. |
| The same, with a wrapper that does **not** neutralise `close()` | The engine's **own write fails** ("database connection closed") and the caller's transaction is destroyed: the engine closes the connection it borrows after every statement. A shared transaction therefore needs a wrapper that neutralises the `close()`. |
| A failure inside the caller's transaction after the engine's write | The transaction is still alive and still holds the engine's write: the engine **neither commits nor rolls back** - the caller alone decides. |
| The engine's **claim** of a due row while the caller holds the write lock | The claim is a **separate transaction**: an optimistic, version-guarded `UPDATE` on the engine's own auto-commit connection. While the caller holds the write lock, the claim does not commit and the work item does not run. The statement **waits** for the busy timeout of the consumer's `DataSource`: if the lock is released within the timeout, the claim succeeds; if the lock is held longer, the statement fails with `SQLITE_BUSY` and the engine retries the claim on a later poll. The work item is **delayed, not lost** - it runs as soon as the lock is released. |

The claim is a standalone `UPDATE`; the `SELECT` of the due rows runs on another connection, in
its own read transaction, and WAL does not block a reader on a writer. The `SQLITE_BUSY` of the
second case is therefore **not** the "a deferred read transaction cannot be upgraded to a write" of
[ADR-002](./2026-12-23-db-scheduler-spike.md): it is SQLite's busy handler giving up after the busy
timeout of the consumer's `DataSource` while another connection holds the write lock. Waiting for
the lock and retrying after a `SQLITE_BUSY` are two different outcomes, and the experiment measures
both.

The claim scenarios observe the moment of the attempt instead of guessing it: a `DataSource`
wrapper records the statements the engine executes, so a scenario waits for the **observed** claim
attempt rather than for a fixed interval.

### What the evidence means

1. **The engine's client API offers no way to join a caller's transaction.** The `DataSource` is
   the only injection point, and the builder constructs the repositories itself - there is no hook
   for a `Connection`, a `ConnectionSupplier`, a `JdbcRunner` or a `TaskRepository`.
2. **A shared transaction is nevertheless technically possible - through a wrapper the library
   would have to write.** The experiment shows how: the wrapper hands the ambient transaction to
   the engine **and** has to re-implement the connection ownership - it must neutralise the
   `close()` the engine performs after every statement, and it must keep the ambient connection
   bound to a single thread, because the engine's polling threads borrow their own connections.
   This is a **technical possibility, not a supported contract of the library**: it rests on two
   behaviours of the pinned version (the `close()` after every statement and the "externally
   managed transaction" reading of `autoCommit = false`), and both have to be re-verified on every
   engine upgrade.
3. **A shared transaction would cover only the calls the library makes.** The claim, the heartbeat,
   the removal on completion and the release of a dead execution happen on the engine's threads with
   the engine's own connections and its own commits. They can never join a caller's transaction -
   not with a wrapper, not with any other trick.
4. **The writes the library performs itself are already under the library's control.** The adapter
   writes the engine's table with its own SQL in three places today: the insert of a fresh
   registration, the version-guarded payload-only update, and the removal of a row in the
   compensation of a failed registration and in the quarantine path. The schema of that table
   belongs to this backend ([ADR-003](./2026-12-24-durable-jvm-backend.md)) - a consumer on another
   dialect owns the DDL, but the columns and their version semantics are the engine's contract -
   so the library may put those writes into its own transaction **without any engine API and
   without any engine internal**.

### How to reproduce the experiment

```bash
./gradlew :spikes:db-scheduler-spike:test --tests '*SharedTransactionExperimentTest*'
```

### The follow-up research

The research of issue #73 ([the research document](../research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md))
answers the three questions that this ADR only asked the first of, with the sources of the pinned
version and with runnable experiments:

| Question | The answer | The evidence |
| --- | --- | --- |
| can the library use its **own** `TaskRepository`? | **no** - the interface is public, the injection is not: `SchedulerBuilder#build()` and `SchedulerClient.Builder#build()` construct the `JdbcTaskRepository` themselves, and the client implementation is package-private | the API table of the research, read from the sources of `v17.3.0` |
| can both stores live in **one** file? | **yes** - the tables and the indexes do not collide, and it is the case today | the experiment *one file holds the scheduler's table and the library's table* |
| can both stores share **one** transaction? | **technically yes, with a wrapper of the consumer's own** - and only for the calls the library makes | the experiment of the shared database, and the call chains of the registration and of the claim |

The research **confirms** this ADR and does not overturn it: the shared transaction with the engine's
client API buys exactly what step 3 below reaches without the engine, it has no supported path, and
it does not survive the platform of the target application - there, the application's own data
lives in Room, on a native SQLite, and a Room transaction is not a JDBC transaction (see the
limitation below).

## The cross-store operations and their crash boundaries

Every operation that touches both stores, the window between its writes, and what the database
looks like after the process dies in that window. The **outcome** column is the promise: every row
has a deterministic outcome, and no row says "the work item may be lost".

| # | Operation | The writes, in order | Crash window | The state after the restart | The outcome |
| --- | --- | --- | --- | --- | --- |
| 1 | **enqueue** (a fresh registration) | 1. the scheduler row (the engine's insert, committed) - 2. the metadata (the library's transaction, committed) | between 1 and 2 | the row without metadata | the metadata is recreated from the payload of the row: the work item is not lost and not registered twice. **If the row was already claimed** by a process that died, the outcome of the worker is unknown and the item becomes `INTERRUPTED` unless every stage of the chain may be repeated. |
| 2 | **KEEP** (an existing registration is kept) | none - the registration and its payload are not touched | - | unchanged | nothing to reconcile. (A registration that a previous crash left half-written is handled by row 1.) |
| 3 | **REPLACE** | 1. the scheduler row (the engine's reschedule, committed) - 2. the metadata (the library's transaction, committed) | between 1 and 2 | the row is newer than the metadata | the metadata is refreshed from the row (identity, payload version, idempotency, tags); the state, the attempt counter and the chain checkpoint are kept. The registration is never lost and never duplicated. |
| 4 | **UPDATE** | 1. the payload of the row (the adapter's version-guarded update, committed) - 2. the metadata | between 1 and 2 | the row is newer than the metadata | as row 3. The schedule of the registration is not touched. |
| 5 | **claim / start** | 1. the engine's claim (`picked = true`, the version is bumped, the engine's transaction) - 2. the state `RUNNING` (the library's transaction, inside the execution) | between 1 and 2 | the row is picked, the metadata still says `ENQUEUED` | the engine's lease expires and the dead-execution handler decides: idempotent work is revived, non-idempotent work becomes `INTERRUPTED`. A claim is **never** a proof that the metadata was written. |
| 6 | **heartbeat** | the engine's update of `last_heartbeat` (the engine's transaction) - the library's store is not involved | - | - | not a cross-store operation. A heartbeat that fails is a failure-detection heuristic, not a proof that the worker had no side effect. (A heartbeat that loses the race against a write transaction of the library delays the lease - see the limitations.) |
| 7 | **retry / reschedule** | 1. the metadata (`ENQUEUED`, the attempt counter, `next_attempt_at`, the library's transaction) - 2. the row's new execution time (the engine's reschedule) | between 1 and 2 | the metadata says "retry at T", the row still carries the old (past) execution time | **the gap:** the row is claimed immediately, so the retry runs **earlier** than the backoff. The attempt counter and the deadline are correct, the delay is not. The recovery must re-apply the persisted deadline to the row. |
| 8 | **completion** (success) | 1. the metadata (`SUCCEEDED`, the library's transaction) - 2. the removal of the row (the engine) | between 1 and 2 | a terminal metadata and an existing row | the row is removed: a finished one-time item never runs again. |
| 9 | **failure** (terminal) | as row 8, with `FAILED` | between 1 and 2 | as row 8 | as row 8. |
| 10 | **cancellation** | 1. the removal of the row (the engine) - 2. the metadata (`CANCELLED`, the library's transaction) | between 1 and 2 | the row is gone, the metadata still says `ENQUEUED` | **the gap:** the item becomes `UNRESOLVED` ("the registration is gone, the outcome is unknown"). It never runs again and it is not lost - but the fact "the caller cancelled this" is **not durable**. The cancellation intent has to be written before the row is removed. |
| 11 | **chain-step checkpoint** | the checkpoint and the chain output (the library's transaction) - the scheduler row is not touched | inside the transaction | the last confirmed checkpoint, and the stage that was running | the chain continues at its checkpoint, or - if the stage that was interrupted may not be repeated - the chain becomes `INTERRUPTED` with its diagnostic. The checkpoint is **never** fabricated and **never** downgraded. |
| 12 | **startup reconciliation** | the missing metadata, the refreshed metadata, the removal of a finished row, the correction of a state - every step in the library's own transaction, every row deletion guarded by `picked = false` | anywhere | the next run continues from the state the previous one reached | idempotent by construction: it may be interrupted and repeated. A registration that is already consistent is not touched again. |

Two more cross-store paths exist and are already atomic:

- the **quarantine** of a registration whose payload cannot be decoded: the bytes and the reason are
  written and the row is removed **in one transaction of the library's store**;
- the **compensation** of a failed registration: the row is removed by the library itself, with
  the library's own guarded statement.

### The two gaps

Rows 7 and 10 are the two places where the current protocol is not only *imprecise* but **lossy**
with respect to a fact the library owns:

- **the cancellation intent** is not durable before the row is gone;
- **the retry deadline** is durable but is not re-applied to the row.

Both are closed by the decision below, without a new table and without a schema change.

A third fact is **overwritten**: the metadata row of a work item is replaced wholesale by a
`REPLACE` or an `UPDATE`, and the replacement carries the chain checkpoint of the **payload** -
which is the checkpoint of the *registration*, not the confirmed checkpoint of a *run*. A
confirmed chain output is therefore dropped by a `REPLACE`/`UPDATE` of a chain, and it cannot be
reconstructed afterwards: the payload of the row does not carry it. The *definition* of that is
[#70](https://github.com/gazon1/kmpworkmanager/issues/70), and this ADR does not redefine it; but
the invariant of issue #73 - "confirmed chain outputs/checkpoints are never fabricated or silently
downgraded" - makes it a **requirement on #70**, and the implementation breakdown below says so.

## The alternatives

| Design | What it buys | What it costs | Verdict |
| --- | --- | --- | --- |
| **A. Shared transaction through the engine's client API** (a transaction-aware `DataSource`) | the engine's client writes and the library's writes commit together | no public API for it: the wrapper has to re-implement the connection ownership, and it depends on the engine closing the connection it borrows (proved by the experiment) - a behaviour of the pinned version, not a contract; it covers only the calls the library makes - the claim, the heartbeat and the completion stay outside; two ways of writing the same table; and it does not exist on the platform of the target application, where the application's own data lives in Room | **rejected** (see below) |
| **A2. An own `TaskRepository`** | the library would own the engine's table completely | the interface is public, the injection is not: the builders of the pinned version construct the `JdbcTaskRepository` themselves, and the client implementation is package-private. An own implementation would have to reproduce the version semantics of the engine's table exactly - the cost of a fork, without the freedom of one | **rejected** (see [the research](../research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md)) |
| **B. Durable operation journal** (a new table with the intent and the phase of every cross-store operation) | an explicit, replayable record of every cross-store operation | the library's metadata table **already is** that journal for the engine-driven operations: its state column records the decision before the effect; a second table would duplicate the state machine, the schema version and the migration | **rejected as a separate table**; its *intent* is adopted inside the existing table (the cancellation intent) |
| **C. KMP-owned persistent source of truth** (work identity, schedule, execution state and checkpoints in one store; db-scheduler only wakes up and claims) | one store decides everything | the engine's lease and its dead-execution detection are load-bearing for the at-least-once contract; the wake-up row is a second store anyway; it is a rewrite of the backend | **rejected as a rewrite**; its *ownership* - the library decides, the engine executes - is adopted |
| **D. Reduced metadata** (drop the fields that can be reconstructed from the row or the payload) | a smaller table | the metadata is nearly all unique facts: the state, the attempt counter, the retry deadline, the replay counter, the chain checkpoint, the chain output and the timestamps exist nowhere else. Only the worker key, the payload version, the idempotency assertion, the tags and the creation time are derived - and the tag index is needed while the process runs | **rejected**; the derived columns are documented as derived instead |

## The decision

**One decision store, one effect store, reconciled.**

This ADR **decides**; it does not implement. The implementation is
[#77](https://github.com/gazon1/kmpworkmanager/issues/77), and until it ships the backend still
writes the two stores in two steps - the matrix above describes that state of the world exactly,
including the two windows it leaves open.

1. **The library's store is the source of truth for every decision the library makes**: the state
   machine, the attempt counter, the retry deadline, the replay counter, the chain checkpoint, the
   confirmed chain output and the cancellation. The decision is always written **before** the effect
   it authorises.
2. **The engine's table stays the source of truth for the due time, the claim, the lease and the
   payload blob.** The engine keeps the lease and the dead-execution detection, because the
   at-least-once contract of [ADR-003](./2026-12-24-durable-jvm-backend.md) is built on them.
3. **The writes the library performs itself become one transaction.** The adapter writes the
   scheduler row and the library's rows in **one** JDBC transaction, on **one** connection, with
   **one** commit - the scheduler row with the adapter's own version-guarded SQL, the statements
   the adapter already owns today. No engine API and no engine internal is involved. A registration
   is therefore **never half-written**: there is no window in which a row exists without its
   metadata, and the receipt is returned after that single commit.
4. **The writes the engine performs stay outside that transaction** - the claim, the heartbeat, the
   removal on completion, the release of a dead execution. They are the engine's own transactions on
   the engine's threads, and no design can put them into the caller's transaction. They are
   reconciled from the library's store, idempotently: the library's decision is durable, and the
   recovery completes or compensates the effect.
5. **The cancellation intent becomes durable before the row is removed**, and **the recovery
   re-applies the persisted retry deadline to the row** when the row is older than the deadline.
   Both close the two gaps of the matrix above, in the existing tables, without a schema change.
6. **The engine's client API is not used for the writes the library owns.** The adapter writes the
   engine's table with its own guarded statements - the same kind of statement it already writes
   for the payload-only update. The engine's version semantics (`picked = 0` and `version = ?`) are
   reproduced by those statements, and every engine upgrade has to re-validate them, next to the
   existing engine-version test.
   An own `TaskRepository` is not an alternative to this: the pinned engine has no public injection
   point for one (see [the research](../research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md)).

### Why the shared transaction with the engine's API is rejected

- It is a **technical possibility, not a supported contract**: the engine's API exposes no way to
  join a caller's transaction, and the wrapper that does it depends on the connection lifecycle of
  the pinned version.
- It requires a wrapper that is not part of any API, and the experiment shows that it has to
  neutralise the `close()` the engine performs **after every statement** - a behaviour of the pinned
  version, not a contract.
- It buys nothing for the five engine-driven operations, which are the ones that carry the
  ambiguous outcomes.
- It would leave the engine's table with two writers: the engine's client API and the adapter's
  SQL. One writer per table is easier to reason about and easier to re-validate on an upgrade.
- The alternative that reaches the same goal - one transaction for the library's writes - does not
  need the engine at all, because the library already owns that table.

### The dimensions the decision is evaluated by

| Dimension | The decision | The shared transaction with the engine's client API | The KMP-owned rewrite |
| --- | --- | --- | --- |
| **Migration compatibility** | no schema change, no data migration, no new version of the payload | the same | a new schema and a migration of every registration |
| **Recovery complexity** | the reconciliation keeps its shape and gains two steps (the cancellation intent, the retry deadline); no new state machine | the same for the engine-driven writes, but the compensation of a failed registration disappears - at the price of the wrapper | a new reconciliation for every state of the new store |
| **Operational diagnostics** | both stores stay plain SQL: a picked row with an `ENQUEUED` metadata is visible, and the unresolved and interrupted items keep their diagnostics | the same | the diagnostics have to be rebuilt around the new store |
| **Performance** | a registration becomes **one** transaction instead of two: one commit instead of two, one lock window instead of two. The engine-driven writes are unchanged | the same, plus a wrapper on every borrow | the engine's lease is replaced by a wake-up mechanism: the polling cost moves to the library |
| **Testability** | every crash boundary of the matrix is a deterministic scenario of the crash suite | the same, plus a test of the wrapper | every scenario has to be written again |
| **The driver-replacement boundary** (#38) | every statement against the engine's table stays inside `DurableSchedulerAdapter`, and no engine type appears in a public signature. The adapter owns the engine's row semantics (the version and the `picked` guard) for the registration writes - the statements it already owns today - and every engine upgrade has to re-validate them | the adapter keeps the engine's API and adds a wrapper that depends on the engine's connection lifecycle | the boundary is gone: the library owns the schedule and the claim |

### The guarantees

| Guarantee | What it means |
| --- | --- |
| **A receipt is a commit.** A successful enqueue, replace, update or cancel is returned after the transaction that wrote the registration and its metadata has committed. A storage failure is a failure, never a false success. |
| **No committed work item is lost.** Every row of the matrix has a deterministic outcome after a crash, and none of them drops a work item. |
| **The reconciliation is idempotent** and may be interrupted and repeated. |
| **A claim is not a proof.** The scheduler's claim of a row says that the engine handed the work item to an execution; it says nothing about the library's bookkeeping, and the execution waits for the registration before it runs a worker. |
| **A confirmed checkpoint is never fabricated and never silently downgraded.** A chain continues at its checkpoint; a stage whose outcome is unknown is repeated only when the caller asserted that it may be repeated, otherwise the chain becomes `INTERRUPTED` with its diagnostic. (The rule for a `REPLACE`/`UPDATE` of a chain is [#70](https://github.com/gazon1/kmpworkmanager/issues/70).) |
| **Ambiguity fails closed.** An interrupted non-idempotent execution is reported as `INTERRUPTED`, not replayed. |
| **At-least-once, never exactly-once** for external side effects. |
| **One process, one database.** No multi-process or multi-host claim is made. |
| **No engine type in the public API.** The engine's table, columns and statements stay inside `DurableSchedulerAdapter`. |
| **The registration gate of PR #68 stays.** The execution of a claimed row waits for the registration of its work id, so a worker never runs without the bookkeeping that describes it - and a registration that failed commits no worker at all. The single transaction removes the window the gate was built for, but the gate keeps its race protection. |

### The limitations

- The engine-driven writes are still separate transactions: between the library's decision and the
  engine's effect there is a window, and the reconciliation closes it. The window is **visible** in
  the database - a picked row with an `ENQUEUED` metadata - and that is the price of not pretending
  that the lease can be transactional.
- On SQLite the engine's claim and heartbeat lose the race against a write transaction of the
  library: the statement waits for the busy timeout of the consumer's `DataSource`, and it fails
  with `SQLITE_BUSY` if the lock is held longer than that. The work item is **delayed**, not lost -
  the engine retries the claim on a later poll - and a heartbeat that loses four times in a row
  ends the lease. The transactions of the library are short, but the interaction is real and is
  documented (see [docs/jvm-durable-backend.md](../jvm-durable-backend.md)).
- The at-least-once guarantee is unchanged: an external side effect may happen twice.
- The database file of the backend must be touched by **one** SQLite library. Two copies of SQLite in
  one process do not share their lock bookkeeping: the native (JNI) SQLite of Room and the JDBC
  driver of the backend would write the same file without excluding each other, and the commit of
  one side fails with a lock protocol error. The database of the backend is therefore **not** the
  database of an application's Room database - it is a file of its own. This is measured by the
  spike's experiment of the Room stack and it is documented in
  [docs/jvm-durable-backend.md](../jvm-durable-backend.md).
- A `REPLACE`/`UPDATE` of a chain overwrites the confirmed checkpoint of the previous registration
  - see [#70](https://github.com/gazon1/kmpworkmanager/issues/70).

## Migration and rollout

The decision changes **no table and no column**: the schema version stays where PR #68 put it, and
no data is rewritten. That is deliberate - a consumer that runs the durable backend today must be
able to upgrade without a migration window and without losing a registration.

| What a database of PR #68 carries | What happens to it |
| --- | --- |
| the registrations (`scheduled_tasks`) | **preserved**. The engine's table keeps its rows, its due times and its payload blobs; the adapter's guarded statements use the same columns and the same version semantics. |
| the metadata (`kmp_work_meta`) | **preserved**, including the chain checkpoints, the confirmed chain outputs, the attempt counters and the retry deadlines. The reconciliation reads them; it never rewrites a fact. |
| the tag index (`kmp_work_tag`) | **preserved**. |
| the schema version (`kmp_work_schema`) | **unchanged** - no migration is needed. |
| the quarantined work items (`kmp_work_quarantine`) | **preserved**, with their payload bytes. |
| the half-written registrations of an older version (a row without metadata) | the reconciliation keeps handling them: the metadata is recreated from the payload of the row, or the item becomes `INTERRUPTED` when the row was already claimed. This is the case of [#69](https://github.com/gazon1/kmpworkmanager/issues/69) and it stays supported **after** the change - a database that was written by PR #68 may still carry such a row. |

### The rollout

1. **Stop the old process.** The deployment model is one backend owner per database; two processes
   against one database are not a supported configuration (and not an advertised capability).
2. **Start the new process.** The startup validates the storage, migrates the schema (a no-op for
   this schema version), runs the reconciliation and only then accepts operations. A failure of the
   reconciliation is an explicit startup failure - never a silently empty backend.
3. **Let the reconciliation run.** It is idempotent: it may be interrupted and repeated, and a
   database that is already consistent is not touched.
4. **Nothing else is needed.** No consumer action, no data export, no schema change, no downtime
   beyond the restart of the process.

### What the rollout does **not** do

- It does not migrate the payload format (the payload version is unchanged).
- It does not renumber the work items, the registrations or the schema version.
- It does not touch the confirmed chain checkpoints - except where a `REPLACE`/`UPDATE` of a chain
  overwrites them, which is [#70](https://github.com/gazon1/kmpworkmanager/issues/70).
- It does not claim a multi-process deployment: the change keeps the single-owner model of
  [ADR-003](./2026-12-24-durable-jvm-backend.md).

## The implementation breakdown

The decision is implemented by a follow-up issue ([#77](https://github.com/gazon1/kmpworkmanager/issues/77)).
The steps are ordered by the risk they carry, and every step is independently shippable.

| Step | What it does | Store | Engine API | Notes |
| --- | --- | --- | --- | --- |
| **1. The cancellation intent** | the cancellation writes the decision (`CANCELLED`) **before** the row is removed; the reconciliation removes a row whose metadata says `CANCELLED` | the library's store | none | closes the gap of row 10 of the matrix. The execution path must refuse a work item whose metadata says `CANCELLED` - a claim is not a proof that the work may run. |
| **2. The retry deadline** | the reconciliation re-applies `next_attempt_at` to the row when the row's execution time is older than the deadline | the library's store | none | closes the gap of row 7 of the matrix. The write is guarded by the row's version, like every other write of the adapter. |
| **3. One transaction for the registration** | the adapter writes the scheduler row and the library's rows in one transaction: the insert of a fresh registration, the version-guarded reschedule of a replacement, the payload-only update and the removal of a cancelled row move into the library's transaction | the library's store | **none** - the adapter's own guarded statements | removes the "a row without its metadata" window for new registrations and makes the cancellation atomic. The compensation of a failed registration becomes a rollback, and the registration gate keeps its race protection (it is still needed for the claim of a row that the engine claims while the registration is being written). |
| **4. The chain rule of `REPLACE`/`UPDATE`** | the decision of [#70](https://github.com/gazon1/kmpworkmanager/issues/70) is implemented: a confirmed checkpoint is either preserved or the operation is refused explicitly | the library's store | none | **prerequisite of step 3**: a single transaction makes the overwrite of the checkpoint an atomic fact, so the rule has to exist first. |
| **5. The conformance tests** | the crash scenarios of the matrix are proven by tests: a cancellation that dies between the two writes, a retry that dies between the two writes, a registration that dies between the two writes | - | - | the scenarios belong to the suite of [#45](https://github.com/gazon1/kmpworkmanager/issues/45), extended by the follow-up issue. |

### What the existing issues need

| Issue | State | What changes |
| --- | --- | --- |
| [#43](https://github.com/gazon1/kmpworkmanager/issues/43) - startup recovery and reconciliation | closed | **stays as written.** The reconciliation of PR #68 is the base of the model. The follow-up **extends** it with the two reconciliations of the steps 1 and 2; it does not replace it. |
| [#45](https://github.com/gazon1/kmpworkmanager/issues/45) - crash, restart and storage-failure conformance tests | closed | **stays as written.** The follow-up adds the scenarios of step 5 to the same suite: the crash boundaries of the matrix above become tests. |
| [#69](https://github.com/gazon1/kmpworkmanager/issues/69) - recovery when scheduler work exists without KMP metadata | open | **stays as written, and its scope is implemented** by PR #68: the row without metadata is handled, the claimed row becomes `INTERRUPTED`, and the chain is bounded by the repeatability of its stages. The definition of #69 remains valid **after** the change, because a database of PR #68 may still carry such a row - the reconciliation must keep handling it. This ADR does not change #69; it records that #69's rule is part of the model. |
| [#70](https://github.com/gazon1/kmpworkmanager/issues/70) - UPDATE semantics | open | **needs one addition**: the invariant of issue #73 - a confirmed chain checkpoint and a confirmed chain output are never silently downgraded - becomes a requirement of #70, and #70 becomes a **prerequisite** of step 3 above. |
| [#38](https://github.com/gazon1/kmpworkmanager/issues/38) - the epic | open | unchanged. The engine-replacement boundary survives: every statement against the engine's table stays inside `DurableSchedulerAdapter`, and no engine type appears in a public signature. |

### What is explicitly **not** in the follow-up

- no shared transaction with the engine's client API (rejected above);
- no new table and no schema change;
- no change of the payload format, of the work id rules or of the capability table;
- no multi-process or multi-host support;
- no exactly-once external side effects.

## The rejected alternatives, in short

- **The shared transaction with the engine's client API.** Possible, but only through a wrapper that
  is not an API and that has to neutralise the engine's `close()`; it covers only the calls the
  library makes and buys nothing for the engine-driven writes. The goal it pursues - one commit for
  the library's own writes - is reached without the engine.
- **A separate operation journal.** The metadata table already carries the intent and the phase of
  every engine-driven operation; a second table would duplicate the state machine. The only intent
  that was missing - the cancellation - is added to the existing table.
- **The full KMP-owned source of truth.** The engine's lease and its dead-execution detection are
  load-bearing; replacing them with a wake-up mechanism would trade a proven mechanism for a new
  one. The *ownership* is adopted, the rewrite is not.
- **Reduced metadata.** The metadata is nearly all unique facts; only a handful of columns are
  derived, and they are documented as derived instead of being removed.
- **Exactly-once semantics.** Out of scope and impossible without a transaction that spans the
  external side effect.

## References

- [ADR-002 — db-scheduler as the persistent JVM scheduler substrate](./2026-12-23-db-scheduler-spike.md)
- [ADR-003 — the durable JVM backend](./2026-12-24-durable-jvm-backend.md)
- [the research of issue #73 — db-scheduler 17.3.0: one database, one transaction, one repository](../research/2026-12-25-db-scheduler-17-3-0-single-database-and-shared-transaction.md)
- [docs/jvm-durable-backend.md](../jvm-durable-backend.md) — the operational documentation
- [the transaction experiment](../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedTransactionExperimentTest.kt)
  — the runnable evidence, in the spike module
