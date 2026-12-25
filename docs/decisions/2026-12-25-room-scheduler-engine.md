# ADR-005 — Room-based Scheduler Engine as the target durable backend

- Status: Accepted (target architecture). Implemented by
  [#88](https://github.com/gazon1/kmpworkmanager/issues/88) (production engine on Android and
  JVM Desktop), [#89](https://github.com/gazon1/kmpworkmanager/issues/89) (differential
  conformance), [#90](https://github.com/gazon1/kmpworkmanager/issues/90) (default switch) and
  [#91](https://github.com/gazon1/kmpworkmanager/issues/91) (db-scheduler removal). The
  decision text below records the target architecture as accepted.
- Date: 2026-12-25
- Issue: [#86](https://github.com/gazon1/kmpworkmanager/issues/86)
- Builds on: [ADR-003 — the durable JVM backend](./2026-12-24-durable-jvm-backend.md),
  [ADR-004 — the durable storage consistency model](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)
  (PR [#78](https://github.com/gazon1/kmpworkmanager/pull/78))
- Evidence: PR [#85](https://github.com/gazon1/kmpworkmanager/pull/85) — spike report
  [`docs/decisions/2026-12-25-room-scheduler-spike.md`](https://github.com/gazon1/kmpworkmanager/blob/9dd572e09ab7d1d39f38746c78f3dd2a0d639100/docs/decisions/2026-12-25-room-scheduler-spike.md),
  spike README
  [`spikes/room-scheduler-spike/README.md`](https://github.com/gazon1/kmpworkmanager/blob/9dd572e09ab7d1d39f38746c78f3dd2a0d639100/spikes/room-scheduler-spike/README.md),
  spike tests
  [`spikes/room-scheduler-spike/src/test`](https://github.com/gazon1/kmpworkmanager/tree/9dd572e09ab7d1d39f38746c78f3dd2a0d639100/spikes/room-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/room)
- Follow-up sequence: [#87](https://github.com/gazon1/kmpworkmanager/issues/87),
  [#88](https://github.com/gazon1/kmpworkmanager/issues/88),
  [#89](https://github.com/gazon1/kmpworkmanager/issues/89),
  [#90](https://github.com/gazon1/kmpworkmanager/issues/90),
  [#91](https://github.com/gazon1/kmpworkmanager/issues/91)

## Context

The shipped durable JVM backend uses db-scheduler 17.3.0 over a caller-owned JDBC `DataSource`
([ADR-003](./2026-12-24-durable-jvm-backend.md)). Its scheduler table and the library's metadata
tables are two stores on two connections: registration is a two-step write and the interval
between the two steps is repaired by startup reconciliation
([ADR-004](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)).
That backend is accepted and remains in production.

The Room prototype in PR [#85](https://github.com/gazon1/kmpworkmanager/pull/85) (issue
[#83](https://github.com/gazon1/kmpworkmanager/issues/83)) evaluated a differently shaped target:
a small Kotlin/coroutine engine over Room 3.0.3 that keeps scheduler state and KMP metadata in the
application's existing Room database and commits them in one Room transaction, with no
db-scheduler, no JDBC and no second SQLite implementation. The spike verified the mechanics on
the JVM Desktop runtime (Room 3.0.3, bundled AndroidX SQLite 2.7.1, SQLite 3.50.1, Java 17) with
37 deterministic tests, and measured the sharp edges that have to become contracts.

**PR #85 is evidence of feasibility, not production acceptance.** It is an isolated, unpublished
spike slice; it proves neither the full KMP WorkManager durable work contract nor Android Runtime
behaviour nor multi-process semantics. This ADR records the target decision and the conditions
under which a production implementation may proceed.

## Decision

**Adopt a small Kotlin/coroutine KMP Scheduler Engine backed by Room as the target durable
architecture.** Keep db-scheduler/JDBC as the current production backend until the replacement
passes the production gates and the switch is made explicitly by a separate issue ([#90](https://github.com/gazon1/kmpworkmanager/issues/90)).
Do not fork db-scheduler.

Concretely:

- **Room is persistence, not the scheduler and not the execution orchestrator.** The engine owns
  due-work decisions, polling/dispatch coordination, atomic claim, lease ownership/fencing, retry
  scheduling mechanics, startup recovery and concurrency. Room owns durable scheduler state,
  required KMP metadata, schema migrations and the transaction boundary.
- **KMP WorkManager keeps the portable work semantics.** Public API, worker registration and
  resolution, global work identity, `KEEP`/`REPLACE`/`UPDATE`, the execution lifecycle,
  constraints, chains/checkpoints, retry/backoff policy, attempt counters and observable outcomes
  remain KMP WorkManager's responsibility. The engine stores and enforces what KMP policy decides;
  it does not invent retry or execution policy.
- **The platform backend owns only platform integration.** Platform-specific wake-up, system
  scheduling and lifecycle integration trigger or restart the engine as supported; they do not own
  portable work semantics.
- **No Room connection or transaction may be held while a Worker executes.** A claim is returned
  as detached data, and worker execution happens outside the storage boundary.
- **The public API/SPI and the durable work contract stay independent of Room and db-scheduler.**
  No Room or db-scheduler type appears in a public signature or API dump. The Room engine is an
  internal implementation behind the existing durable backend boundary, not a generic public
  engine plugin SPI. Consumers require no source changes.
- **This issue ships no production implementation, no dependency change, no new module and no
  backend switch.** The opt-in/production boundary and the exact artifact layout are settled by
  the implementation issues ([#88](https://github.com/gazon1/kmpworkmanager/issues/88), [#90](https://github.com/gazon1/kmpworkmanager/issues/90)).
- **PR #85 is a spike, not production acceptance.** Its prototype module remains unpublished.

## Ownership boundaries

| Layer | Owns | Does not own |
|---|---|---|
| **KMP Scheduler Engine** (Kotlin/coroutines) | Due-work decisions, due ordering, polling/dispatch coordination, atomic claim, lease ownership and fencing (owner + version/generation), retry scheduling mechanics, startup recovery, concurrency, guarded state transitions | Worker execution and lifecycle, work identity semantics, retry/backoff policy, API outcomes, Room schema migration lifecycle |
| **Room** | Durable scheduler state, required KMP metadata, schema versioning and ordered migrations, transaction boundary and connection confinement | Deciding what to execute, worker dispatch, retry policy, portable work semantics |
| **KMP WorkManager** | Public API and SPI, worker registration/resolution, global work identity and `ExistingPolicy` semantics, execution lifecycle, constraints/deadlines/tags, chains/checkpoints, retry/backoff policy and attempt counters, observable outcomes and history | SQLite/Room storage mechanics, connection ownership |
| **Platform backend** | Platform-specific wake-up, system scheduling and lifecycle integration; triggering/restarting the engine as supported | Portable work semantics, durable scheduler state, execution policy |

The boundary is enforceable by construction: the engine receives a caller-owned database handle
and exposes detached claims, while worker execution is invoked above the engine. Room types never
cross the public boundary.

## Transaction and lifecycle rules

These rules are requirements of the target architecture and gates for the implementation issues.

### Transaction boundaries

- **Registration** (`KEEP` / `REPLACE` / `UPDATE`) writes the scheduler row and the library metadata
  in **one Room write transaction**; a receipt is returned only after the commit.
- **Atomic claim** is one guarded write (version/due/status guard) plus the metadata transition in
  the same transaction — never a `SELECT` followed by an unconditional `UPDATE`.
- **Heartbeat, completion, retry/reschedule and cancellation** are guarded by owner plus
  generation/version. A stale owner cannot heartbeat, complete, cancel or reschedule a row after
  ownership moved. Cancellation writes the durable cancellation intent before removing the pending
  row in the same transaction.
- **Retry rescheduling** persists an **absolute** next-attempt deadline; the engine enforces
  eligibility and never recomputes policy. KMP WorkManager computes backoff and the terminal
  decision.
- **Startup recovery/reconciliation** runs before normal operations are accepted, is idempotent
  and safe to interrupt and re-run. Recovery touches expired claims and pending retry deadlines;
  it never resurrects terminal work and never makes work eligible before its persisted deadline.
- **The worker boundary is a transaction boundary.** `claim` returns a detached claim; no Room
  connection or transaction is held while a Worker executes. Receipts and terminal outcomes are
  committed through a subsequent guarded transaction.
- A DAO write and scheduler SQL issued on the same Room transaction commit or roll back together;
  concurrent DAO/scheduler writes serialize under WAL, and WAL readers see only committed data.
  The owner handles SQLite `SQLITE_BUSY` (Room's default busy timeout is measured at 3000 ms); the
  engine assumes one writer owner per file.

### Database ownership, schema and migrations

- **The application owns the `RoomDatabase`**: construction, `close`, and Room-managed migrations.
  The engine must never close the caller's database. `close()` stops the engine's own resources
  and local polling, does **not** delete committed work and does **not** close the database; a new
  engine or a reopened file continues from persisted state.
- **Scheduler tables are scheduler-owned**, not consumer Room entities and not part of the
  consumer's `@Database` entity list. They are created and migrated through Room's public
  connection/transaction API after the database opens, with their own schema version table and
  ordered migrations inside a Room transaction. Room opens, validates and migrates a database
  containing extra tables it does not model; Room migrations preserve scheduler rows and indexes,
  and a failed Room migration leaves scheduler rows intact.
- **Missing or unknown scheduler schema fails closed.** The engine never treats a missing schema
  or an unknown newer version as a fresh database and never recreates over incompatible data.
- **Destructive Room migration must not drop scheduler-owned durable tables.**
  `fallbackToDestructiveMigration()` and `fallbackToDestructiveMigrationFrom(...)` default to
  `dropAllTables = true`, which drops every non-`sqlite_` table/view — including scheduler tables
  and committed work. **That default is prohibited for a shared database.** Explicit Room
  migrations are the contract; if a destructive fallback is ever allowed it must set
  `dropAllTables = false`, which drops only Room-modelled tables and preserves scheduler tables,
  indexes and rows. The engine fails closed rather than risk silent loss of durable work.
- **Migrations and database ownership are explicit integration contracts**, not hopeful defaults.
  A consumer that cannot accept them (for example, requires all-tables destructive migration)
  cannot adopt the Room engine and should keep db-scheduler/JDBC.
- `RoomDatabase.clearAllTables()` clears Room-modelled entity tables only; scheduler tables are
  preserved. This is not a substitute for the migration contract.

## Failure semantics

- **At-least-once execution is explicit. There is no exactly-once guarantee.** A crash after a
  worker's external side effect and before the commit of its outcome leaves an ambiguous state, and
  the work may run again. Idempotent workers and caller-side compensating logic remain the
  consumer's responsibility.
- **Idempotent expired claims** are replayed for at-least-once recovery with the attempt counted.
  **Non-idempotent work with an ambiguous outcome is not replayed**: it is surfaced as
  `INTERRUPTED` with a reason and stays visible as unresolved work.
- **Fencing:** owner + generation/version guards prevent a stale owner from committing completion,
  heartbeat, cancellation or reschedule. A heartbeat timeout or lease expiry is a failure-detection
  heuristic, not proof that the previous worker had no external side effect.
- **Retry state survives restart:** attempt count, last error and the absolute next-attempt
  deadline persist; recovery never bypasses the deadline.
- **No worker runs inside a Room transaction or while holding a Room connection.** This holds in
  the failure path too: a worker crash does not hold or corrupt the transaction.
- **Cancellation:** cancelling work before claim removes the pending row after writing durable
  cancellation intent; cancelling running work is rejected with
  `WORK_ITEM_CURRENTLY_EXECUTING` until cooperative cancellation exists and actually completes.
  Unknown and already-cancelled ids remain idempotent as defined by the SPI/durable contract.
- **Storage failures fail visibly.** Unknown schema, corrupt/incompatible data or an unavailable
  database fails startup/operations closed; recovery never silently discards committed work.
  Unresolved records remain available for diagnostics.
- **Single owner per database:** the first release does not coordinate two engine processes. Two
  owners on one file are not supported and must not be inferred from in-process concurrency.

## Deployment model and process boundary

**The first release is single-process / single backend owner per Room database.** This preserves
[#38](https://github.com/gazon1/kmpworkmanager/issues/38)'s single-process first-release contract.
There is no multi-process, multi-instance, cluster or multi-host guarantee, and no such capability
is advertised.

Multi-process support requires a separate product decision and proof. The production-invariant
gate ([#87](https://github.com/gazon1/kmpworkmanager/issues/87)) must characterize two engine
instances opening one database (simultaneous claim, lease expiry, cancellation, close/reopen),
determine which guarantees Room/SQLite transactions provide and which need process coordination or
locking, and ensure a second owner is clearly refused or reported rather than silently splitting
work. Concurrent coroutines inside one process are not evidence of multi-process safety.

## Rollout strategy

The db-scheduler/JDBC backend stays the **current production backend and default** until the
replacement passes every gate below and the switch is made by [#90](https://github.com/gazon1/kmpworkmanager/issues/90).
The target is built and proven alongside it; no step switches the default implicitly.

| Step | Issue | Required outcome |
|---|---|---|
| 1. Record target architecture | [#86](https://github.com/gazon1/kmpworkmanager/issues/86) | This ADR: ownership, transaction/lifecycle, failure semantics, rollout, rejected alternatives. No implementation or switch. |
| 2. Close production-invariant gaps | [#87](https://github.com/gazon1/kmpworkmanager/issues/87) | Turn the spike evidence into a production acceptance matrix: concurrency and owner/generation fencing, crash-recovery windows, schema/migration ownership and migration from the shipped db-scheduler store, KMP-owned retry/absolute deadlines, cancellation/lifecycle, multi-process boundary. Extend the existing conformance coverage in [#45](https://github.com/gazon1/kmpworkmanager/issues/45) rather than duplicating it. Explicit go/no-go. |
| 3. Implement the production Room engine | [#88](https://github.com/gazon1/kmpworkmanager/issues/88) | Room-backed KMP Scheduler Engine behind the existing internal durable backend boundary; no public API/SPI redesign; no generic engine plugin SPI; complete KMP durable contract; ordered explicit migrations from the shipped db-scheduler store; fail closed. |
| 4. Differential conformance and failure tests | [#89](https://github.com/gazon1/kmpworkmanager/issues/89) | Both durable backends run the same behavioral scenarios; migration from seeded db-scheduler databases proven; crash/failure/contention scenarios; comparison report with correctness, performance, operational trade-offs and a go/no-go recommendation. |
| 5. Switch the durable backend default | [#90](https://github.com/gazon1/kmpworkmanager/issues/90) | Explicit switch after all gates pass; existing persisted work migrated or surfaced as unresolved with diagnostics; exactly one scheduler owner per database/work identity; db-scheduler kept available for the defined rollback/observation period; rollback triggers and safe procedure documented. |
| 6. Remove db-scheduler | [#91](https://github.com/gazon1/kmpworkmanager/issues/91) | Only after the stabilization/observation window closes: remove db-scheduler and its JDBC/Xerial integration while keeping compatibility migrations for released databases and explicit Room schema ownership. |

Production gates include, but are not limited to:

- The invariant matrix of [#87](https://github.com/gazon1/kmpworkmanager/issues/87) is complete
  with a deterministic test or an explicitly documented unsupported guarantee for every invariant.
- Existing KMP WorkManager public API consumers require no source changes; the durable work
  contract (global identity, `KEEP`/`REPLACE`/`UPDATE`, `runNow` coalescing,
  `QUEUE_ONE_FOLLOW_UP`, `awaitExecution`, cancellation outcomes, chain checkpoints/outputs,
  retry policy, constraints/deadlines/tags/query/history) is preserved.
- Migration from the currently shipped db-scheduler-backed database is concrete and proven:
  pending work, retry deadlines, idempotency metadata, unresolved work and chain checkpoints are
  preserved; migration interruption/retry and unknown newer schemas are handled; no silent data
  loss and no automatic adoption/deletion of foreign db-scheduler rows.
- Caller-owned `RoomDatabase` lifecycle, close/reopen and storage-failure behavior are tested.
- The evidence is JVM Desktop first; the spike did not verify Android Room runtime. Any Android
  target or runtime claim requires its own runtime verification ([#88](https://github.com/gazon1/kmpworkmanager/issues/88)).
- db-scheduler and Room engines are never competing owners of the same logical work across the
  switch and rollback.

### PR #85 evidence and its limits

The spike proved, with 37 tests (`./gradlew :spikes:room-scheduler-spike:test`):

- One Room-managed transaction commits the scheduler row and KMP metadata together, rolls back
  both on injected failure, and lets a DAO join raw scheduler SQL.
- Concurrent version-guarded claims have exactly one winner across connections; stale
  owner/version heartbeat, completion and reschedule are rejected.
- Expired-lease startup recovery replays idempotent work, marks non-idempotent ambiguous work
  `INTERRUPTED`, preserves pending retry deadlines across restart, and leaves live/future work
  untouched.
- A committed enqueue and an in-flight claim survive a real `SIGKILL` child process; a detached
  claim holds no Room connection or transaction while the worker runs.
- Room migrations preserve scheduler rows and indexes; scheduler schema migrations are
  transactional; `clearAllTables` preserves scheduler tables; the destructive all-tables default
  wipes scheduler work and `dropAllTables = false` preserves it.
- The exact JVM Desktop stack: Room 3.0.3, bundled AndroidX SQLite 2.7.1 (SQLite 3.50.1), Java 17,
  WAL default, busy timeout 3000 ms, no JDBC/Xerial on the classpath.

It did **not** prove the full KMP contract (`runNow`, `QUEUE_ONE_FOLLOW_UP` execution,
`awaitExecution` outcomes, chains/checkpoints, history/diagnostics are outside the slice), Android
runtime behavior, multi-process safety, migration from the shipped db-scheduler store, or
production readiness. The prototype is not published and no production dependency or SPI change
accompanies it.

## Rejected alternatives

| Option | Outcome |
|---|---|
| Retain db-scheduler/JDBC as the long-term target | **Rejected as the target architecture.** It stays the current production backend until [#90](https://github.com/gazon1/kmpworkmanager/issues/90) because it is shipped and accepted, and it remains the fallback when a consumer cannot accept the Room ownership/migration contract. But it cannot share the application's Room database/transaction ([ADR-004](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)), needs a second SQLite library/file (Xerial JDBC) and emits two engines/stores with a reconciliation window for registration and transitions. |
| Fork db-scheduler for a Room storage port | **Rejected.** db-scheduler 17.3.0 exposes no public repository/`Connection`/`JdbcRunner` injection point; `SchedulerBuilder.build()` constructs two `JdbcTaskRepository` instances itself, and `TaskRepository` has 29 methods. A useful fork would rewrite the builder, the repository, JDBC customization/connection lifecycle and the synchronous-to-suspend boundary (or the scheduler loop/executor), then carry fork maintenance and re-validation across engine upgrades for little benefit over a small owned engine. |
| A hand-written SQLite queue independent of Room | **Rejected.** It would add a second SQLite stack instead of using the application's Room database, lose single-transaction coexistence with DAO/metadata and duplicate the schema/transaction/confinement mechanics the spike already measured. |
| A minimal Kotlin/coroutine engine on Room's public connection/transaction API | **Chosen (option 3 of the spike).** Proves the required mechanics on the target stack, keeps one SQLite implementation and one Room-managed database, and concentrates the project's ownership in a small engine plus explicit migration/schema contracts. |

## Consequences

**Good.**

- One SQLite implementation and one Room-managed database for the durable backend: scheduler
  state and KMP metadata can commit or roll back together, and a consumer DAO can share the
  transaction.
- The two-store crash window of ADR-004 disappears for registration and metadata transitions,
  while claim, heartbeat, completion and recovery can remain guarded SQL transactions outside
  worker execution.
- No JDBC/Xerial driver and no separate scheduler database file become required; the engine is
  small and coroutine-native, with no synchronous Java/JDBC bridge.
- Room, engine and SQL types stay internal, so the public API/SPI and durable work contract remain
  independent of the storage choice.

**Bad, and accepted on purpose.**

- The project owns the engine's guarded SQL, lease/fencing/recovery mechanics, scheduler schema
  versioning and migrations, and must maintain and re-validate them through Room/SQLite upgrades.
- The consumer must own a `RoomDatabase` and accept explicit migration and ownership contracts;
  consumers that require destructive all-tables migration stay on db-scheduler/JDBC.
- The first release is single-process only; no cluster/multi-process guarantee.
- At-least-once remains the contract; exactly-once side effects are not provided.
- The spike verified JVM Desktop only; Android Room runtime verification is still required if
  Android becomes a target.
- db-scheduler and its compatibility migrations remain during the rollout and observation period,
  so the project temporarily carries both stacks until [#91](https://github.com/gazon1/kmpworkmanager/issues/91).

## Out of scope

Production implementation, db-scheduler removal, public API/SPI changes, a Room dependency or
backend default switch in this issue, and iOS/native targets. Multi-process scheduling is not
approved here; it needs a separate decision and proof. Exactly-once execution is never claimed.

## References

- [PR #85 — Room-based durable scheduler prototype](https://github.com/gazon1/kmpworkmanager/pull/85)
- [Issue #83 — spike: prototype a Room-based durable scheduler engine](https://github.com/gazon1/kmpworkmanager/issues/83)
- [ADR-003 — the durable JVM backend](./2026-12-24-durable-jvm-backend.md)
- [ADR-004 — the durable storage consistency model](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)
- [Issue #38 — durable JVM scheduling epic](https://github.com/gazon1/kmpworkmanager/issues/38)
- [Issue #45 — process-crash, restart and storage-failure conformance](https://github.com/gazon1/kmpworkmanager/issues/45)
- [Issue #87 — production-invariant gaps before the Room backend](https://github.com/gazon1/kmpworkmanager/issues/87)
- [docs/jvm-durable-backend.md](../jvm-durable-backend.md)
