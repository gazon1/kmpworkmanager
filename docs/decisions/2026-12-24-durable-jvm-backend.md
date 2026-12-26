# ADR-003 — the durable JVM backend: db-scheduler substrate, one owner per database, at-least-once

- Status: Accepted; the db-scheduler substrate was superseded by the Room Scheduler Engine
  ([ADR-005](./2026-12-25-room-scheduler-engine.md)) when the durable backend default switched
  (#90) and db-scheduler was removed (#91). The durable work contract recorded here remains.
- Date: 2026-12-24
- Issues: [#40](https://github.com/gazon1/kmpworkmanager/issues/40), [#41](https://github.com/gazon1/kmpworkmanager/issues/41), [#42](https://github.com/gazon1/kmpworkmanager/issues/42), [#43](https://github.com/gazon1/kmpworkmanager/issues/43), [#44](https://github.com/gazon1/kmpworkmanager/issues/44), [#45](https://github.com/gazon1/kmpworkmanager/issues/45), [#46](https://github.com/gazon1/kmpworkmanager/issues/46)
- Related: [ADR-002 — db-scheduler as the persistent JVM scheduler substrate](./2026-12-23-db-scheduler-spike.md), [ADR-001 — the platform backend SPI](./2026-12-23-platform-backend-spi.md)
- Implementation: `kmpworker-jvm-durable`, [docs/jvm-durable-backend.md](../jvm-durable-backend.md)

## Context

The JVM backend that shipped with 4.0.0 is in-process: everything it schedules dies with the
process. A desktop application that wants a report to be produced "at 07:00 tomorrow", even if
the application was closed overnight, has no way to express that with the in-process backend.

Issue [#38](https://github.com/gazon1/kmpworkmanager/issues/38) asks for durable JVM scheduling.
The spike of [ADR-002](./2026-12-23-db-scheduler-spike.md) evaluated db-scheduler as the
substrate and deliberately stopped short of an implementation. Issues #40 to #46 ask for that
implementation, for its recovery, replay, conformance and data-lifecycle semantics.

The hard part is not the scheduler. It is the **honesty** of the guarantees: a persistent
backend that claims more than it can prove is worse than no persistent backend, because the
consumer will not write the compensating logic that a missing guarantee needs.

## Decision

**Ship a separate, opt-in `:kmpworker-jvm-durable` module.** The in-process `JvmBackend` stays
exactly as it is; the durable backend is a second implementation of the same SPI v1, with its
own artifact, its own capability table and its own guarantees.

### The engine

db-scheduler **17.3.0** is the substrate, as the spike found it. It is an `implementation`
dependency of `:kmpworker-jvm-durable` only: no db-scheduler type appears in a public
signature, in the Core API dump, or in the API dump of the durable module itself. The engine
owns the due time, the claim and the lease; the library owns the identity, the payload
contract, the retry and idempotency policy, the chain checkpoints and the library-visible
state and history.

The version is **pinned**. db-scheduler ships no DDL and no migrations, so the engine's schema
is owned by this backend; on every version change the schema, the migrations, the task identity
rules, the transaction behaviour and the public update APIs have to be re-inspected and the
regression tests re-run. The direct payload update that the periodic `UPDATE` needs (`db-scheduler
17.3.0 has no payload-only API`) is isolated in the adapter's persistence layer and never leaks
into the shared execution policy or into the durable envelope.

### The storage

The **caller owns the storage**. The backend takes a JDBC `DataSource` and never closes it,
its pool or a connection it did not borrow. It does not create a database file, does not pick
a path and does not own the data.

Two hard requirements follow from the engine:

- The borrowed connections must have `autoCommit = true`. The engine does not commit its own
  writes when autocommit is disabled, so a successful enqueue would not be durable. The
  backend **validates this before it accepts work** and fails the startup with a clear
  configuration error; it never toggles `autoCommit` on a caller-owned connection and never
  mutates pool-wide configuration.
- The library's own tables use the **SQLite dialect** in this release. A consumer on another
  database owns the DDL of the scheduler table itself
  (`DurableBackendConfig.schedulerTableDdl`) and the indexes of that table; the library's own
  metadata tables are SQLite and are created by the library, so the first release is a SQLite
  one.

### Identity

**One scheduler task name for every trigger kind.** The engine keys a row by
`(task_name, task_instance)`, and the adapter uses a single task name, so the engine's primary
key *is* the SPI's globally unique work id. A work id therefore cannot have a simultaneous
one-time and a periodic registration.

Rows under a task name the adapter does not own are **foreign**: they are detected, logged and
left untouched. They are never executed, adopted, renamed or deleted as adapter-owned work.

### Two stores, one protocol

The engine's table and the library's metadata table are **two separate stores on two separate
connections**; no transaction can span both. The protocol that keeps them consistent is:

- The **scheduler row is the authority for the due time and the claim**; the metadata is the
  authority for the identity, the payload contract, the state, the retry counter and the chain
  checkpoints. Neither duplicates the other.
- A **write is a two-step operation** — scheduler row, then metadata — and a **crash between
  the two is repaired at startup**, not by a transaction:
  - a row without metadata is *re-created* from the payload (the work item is not lost and not
    registered twice);
  - metadata in a terminal state whose row still exists is *cleaned up*, so a finished
    one-time item never runs again after a restart;
  - metadata in the `RUNNING` state whose row is gone becomes `INTERRUPTED` - the outcome is
    unknown, and the item stays visible instead of being dropped.
- The **commit that makes an enqueue successful is the commit of the registration itself**; the
  receipt is returned only after it. A metadata write that fails after a *fresh* registration
  was committed is **compensated**: the row is removed again, so a failed enqueue leaves
  nothing behind. A metadata write that fails after a *replacement* is **not** compensated
  by removing the row: that would lose the work item that was already committed. The
  replacement instead **gives the previous registration back** - its payload and its next run
  time are written into the row again, and the metadata of the work item still describes it,
  because the failed write was rolled back. A row that the engine claimed in the meantime
  belongs to the execution that is running: that execution gives the previous registration
  back in its completion, and it runs no worker.
- A **failed `REPLACE` keeps the previous registration**: the payload and the schedule of the
  old registration survive a failed replacement, and the caller gets a failure, not a receipt.

### Execution semantics

**At-least-once. Never exactly-once.** A process that dies between the external side effect of
a worker and the commit of its outcome leaves an ambiguous state, and the work may run again.
The library does not pretend otherwise:

- `isIdempotent = true` is an explicit **caller assertion**. Interrupted idempotent work is
  retried according to the documented policy.
- Interrupted **non-idempotent** work with an ambiguous completion is **not** replayed. It is
  reported as `INTERRUPTED` with a reason, and it stays visible as unresolved work.
- A **heartbeat timeout is a failure-detection heuristic, not a proof** that the old worker had
  no external side effect.

### Retry ownership

KMP WorkManager owns `maxRetries`, the backoff policy, the attempt counter and the terminal
decision. The engine's failure handler is only the mechanism that enacts that decision; the
engine's own retry policy is neutralised, so the attempt counter is never compounded. The
attempt count and the next-attempt deadline are persisted, so a restart **restores** the retry
state instead of resetting it.

### Cancellation

SPI v1 has one cancel operation and one result type, so the durable backend cannot express
every distinction its implementation knows:

- Cancelling a work item that is **not registered** and cancelling one that **was cancelled**
  both return `Success`: the caller asked for a state that now holds.
- Cancelling a work item that is **running right now** returns
  `Rejected(WORK_ITEM_CURRENTLY_EXECUTING)`: the work was *not* stopped, and the backend does
  not claim that it was. The additive rejection reason is the SPI v1 compatible way to say
  "not cancelled" - the alternative would have been to report a success that did not happen.
- Cooperative cancellation of a running worker is **not** implemented in this release.

### The missed-run policy

The in-process `Periodic` contract is a **fixed delay**: the next run is one interval after the
completion of the previous one. The durable backend keeps that cadence and never invents a
backlog of interval ticks. What it adds is a decision about the occurrences a downtime missed:

| Policy | What happens to the missed occurrences | Notes |
| --- | --- | --- |
| `SKIP` | They are discarded; the next regular occurrence is the next run. | The default, and the behaviour of the in-process backend. |
| `RUN_ONCE` | They are collapsed into one run that happens right away. | The cadence continues from there. |
| `REPLAY_ALL` | Every missed occurrence is replayed, one after the other. | Explicit opt-in, bounded by a maximum count **and** a maximum age, and only for idempotent work. |

The rules that hold for every policy: a retry is not a missed occurrence, an expired deadline
is not revived by a replay, one work item never runs concurrently with itself, and the cadence
stays a fixed delay - a replay is not a catch-up burst the caller did not ask for.

### Deployment model

**One JVM process, one backend owner, per database.** The engine's claim protects a work item
against a second execution, but two backend processes against the same database are **not** a
supported configuration and are not advertised as one. The capability table therefore contains
no multi-instance guarantee.

### The data lifecycle

The backend persists work registrations, and a registration may hold the caller's input. The
policy is therefore part of the decision, not an afterthought - it is documented in
[docs/jvm-durable-backend.md](../jvm-durable-backend.md):

- **Inventory**: what is persisted, and where.
- **Redaction**: the raw input, the payload bytes and the secrets in them are never written to
  a log or to the metadata export.
- **Encryption at rest is the consumer's responsibility.** Xerial's SQLite JDBC driver does not
  encrypt the database file, and the library does not invent an encryption of its own.
- **Retention** removes terminal history only. Pending, retrying and unresolved work is never
  pruned to satisfy a generic limit.
- **Backup** for a SQLite database in WAL mode is `VACUUM INTO`; copying the main file alone
  while it is live is not safe.
- **Corruption fails closed.** A corrupt database or an unknown schema version fails the
  startup; it is never silently recreated over the damaged file.

### What is advertised

The capability table of the durable backend lists `PERSISTENT_SCHEDULE` as `GUARANTEED` and
`PROCESS_DEATH_RECOVERY` as `BEST_EFFORT`. It does **not** list `BOOT_RECOVERY`: nothing in
this release starts a JVM after an operating system reboot, and the durable backend does not
pretend that a desktop JVM has such a hook.

Every advertised capability has a behavioural test behind it, in the durable module's own test
suite **and** in the shared capability-aware conformance suite (issue #10): the durable backend
runs the published suite, in the *durable profile* of that suite. The profile adds the one
guarantee an in-process backend cannot express - a registration that survives the close of the
backend - and it keeps the process-death guarantee in the crash suite, where a child JVM is
really killed. The report of the shared suite tells the four outcomes apart: passed, failed,
skipped (the capability is not advertised) and advertised but not covered (the process death,
which this suite does not check). A skipped group is never counted as a pass.

The suite is run a second time from the independent consumer (issue #11): the published
artifact `dev.brewkits:kmpworkmanager-jvm-durable` is proven against the published artifact
`dev.brewkits:kmpworkmanager-testing`, from a standalone Gradle build that resolves both from
Maven - see `samples/jvm-durable-backend` and `scripts/test-jvm-durable-backend-consumer.sh`.

## Consequences

**Good.**

- A desktop application can promise "this happens tomorrow morning" and mean it.
- The durable backend reuses the worker execution and the chain orchestration of the in-process
  backend: the same `JvmWorkExecutor` runs a worker, so the two backends behave the same way
  in the part that matters to the worker.
- The engine, the payload codec and the schema are internal, so a future engine swap or a
  server-side variant does not break the SPI.
- The failure semantics are honest and documented, so the consumer can write the compensating
  logic that a missing guarantee needs.

**Bad, and accepted on purpose.**

- The backend is **not** exactly-once. A consumer with a non-idempotent side effect has to
  make the side effect idempotent itself, or accept a duplicate.
- The **worst-case recovery delay** is the lease: `heartbeatInterval × missedHeartbeatsLimit +
  pollingInterval`, which is 1 s × 4 + 0.2 s ≈ **4.2 s** with the defaults. A work item whose
  process died is not recovered before that.
- **Multi-process is out of scope.** Two backends on one database is an unsupported
  configuration, and the tests that touch it are characterisation tests, not a guarantee.
- The library's own tables are **SQLite only** in this release. A consumer on another database
  has to own the DDL of the scheduler table, and the library's metadata tables are not
  portable yet.
- The durable backend is **opt-in**: the in-process backend stays the default, and the
  consumer pays for a JDBC dependency and a database file.

## Rejected alternatives

- **Replace the in-process `JvmBackend` with the durable one.** Rejected: the in-process
  backend has no database dependency, no JDBC driver and no file on disk, and that is a
  feature for a library that a consumer may use in a test. The durable backend is a second
  artifact the consumer opts into.
- **Use a plain custom SQLite queue instead of db-scheduler.** Rejected: the claim, the lease
  and the dead-execution detection are the hard parts of a persistent scheduler, and they are
  exactly the parts a hand-written queue gets wrong under concurrency. The spike exists because
  this decision needed evidence.
- **A home-grown encryption of the database file.** Rejected: key management is the consumer's
  problem, and an invented scheme is worse than an honest "not encrypted".
- **Exactly-once side effects.** Rejected: it cannot be delivered without a transaction that
  spans the side effect, and the side effect is outside the database.

## References

- [ADR-002 — db-scheduler as the persistent JVM scheduler substrate](./2026-12-23-db-scheduler-spike.md)
- [ADR-001 — the platform backend SPI](./2026-12-23-platform-backend-spi.md)
- [docs/jvm-durable-backend.md](../jvm-durable-backend.md) — the operational documentation
- [docs/jvm-backend.md](../jvm-backend.md) — the in-process backend
