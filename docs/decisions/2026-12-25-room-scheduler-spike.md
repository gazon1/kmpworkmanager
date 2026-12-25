# Room-based durable scheduler engine — spike result (issue #83)

- Status: **Spike complete; recommendation proposed.** Does not change ADR-004 or the shipped
  db-scheduler backend.
- Date: 2026-12-25
- Issue: [#83](https://github.com/gazon1/kmpworkmanager/issues/83) (parent:
  [#38](https://github.com/gazon1/kmpworkmanager/issues/38))
- Related: [#39](https://github.com/gazon1/kmpworkmanager/issues/39),
  [#42](https://github.com/gazon1/kmpworkmanager/issues/42),
  [#43](https://github.com/gazon1/kmpworkmanager/issues/43),
  [#45](https://github.com/gazon1/kmpworkmanager/issues/45),
  [#73](https://github.com/gazon1/kmpworkmanager/issues/73),
  [#77](https://github.com/gazon1/kmpworkmanager/issues/77),
  [PR #78](https://github.com/gazon1/kmpworkmanager/pull/78);
  [ADR-003](./2026-12-24-durable-jvm-backend.md),
  [ADR-004 on branch 73](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)
- Prototype: [`spikes/room-scheduler-spike`](../../spikes/room-scheduler-spike/README.md) — not
  published, no production dependency, no public API or consumer change.

## Recommendation in one paragraph

**Proceed with option 3 — a deliberately small Kotlin/coroutine scheduler engine on Room's public
low-level connection/transaction API — as a separately scoped production implementation.** Do not
replace db-scheduler in this release, do not fork db-scheduler, and keep the accepted db-scheduler
direction (ADR-004) as the production direction until a follow-up ADR accepts the Room engine. The
prototype proves the mechanics the target consumer needs: one SQLite implementation, one Room
transaction for scheduler row + KMP metadata, atomic guarded claim/heartbeat/completion/retry, and
schema coexistence with Room migrations. It also proves the conditions that must be contractual:
the application owns the Room database and its close lifecycle, explicit migrations are required,
and the default all-tables destructive migration (`dropAllTables = true`) **silently deletes durable
scheduler work** and must be prohibited.

## 1. Target runtime and resolved coordinates

Recorded from the actual test runtime by `RoomLowLevelApiTest` (evidence:
`spikes/room-scheduler-spike/build/room-spike-work/runtime-evidence.txt`):

| Item | Resolved value | Evidence |
|---|---|---|
| Runtime target | JVM Desktop, Java `17.0.21.1` (`java.specification.version=17`) | runtime evidence file |
| Kotlin | 2.1.21 (project toolchain), KSP `2.1.21-2.0.1` | build configuration |
| Room | `androidx.room3:room3-runtime-jvm:3.0.3`, `androidx.room3:room3-common-jvm:3.0.3` | jar path asserted in test |
| Bundled SQLite driver | `androidx.sqlite:sqlite-bundled-jvm:2.7.1` (Room runtime also pulls `androidx.sqlite:sqlite-jvm:2.7.1`, `sqlite-async-jvm:2.7.1`) | jar path asserted in test |
| SQLite native version | **3.50.1** | `SELECT sqlite_version()` measured |
| Coroutines | `kotlinx-coroutines-core-jvm:1.9.0` | jar path asserted in test |
| JDBC / Xerial | **absent** from the spike classpath (`org/sqlite/JDBC.class` not found) | asserted in test |
| Journal mode | **WAL** (Room 3.0.3 default) | `PRAGMA journal_mode` = `wal` |
| Busy timeout | **3000 ms** (`BaseRoomConnectionManager.BUSY_TIMEOUT_MS`) | `PRAGMA busy_timeout` = 3000 |
| Connection pool | Room pool: 4 readers + 1 writer for WAL, because `BundledSQLiteDriver.hasConnectionPool()` is `false` | Room `RoomConnectionManager` source + driver bytecode |

Reproduce: `./gradlew :spikes:room-scheduler-spike:test`.

This is a **JVM Desktop** verification only. Android Room runtime behaviour was not tested and is
not claimed from these results. No reflection, Room internals, JDBC, direct native connection or
second SQLite implementation is used by the prototype; all SQL runs through Room's public
`PooledConnection` / `Transactor` APIs (`usePrepared`, `executeSQL`, `withWriteTransaction`,
`immediateTransaction`).

## 2. Room API and runtime compatibility report (measured)

| Room API / behaviour | Measured fact | Test |
|---|---|---|
| `useWriterConnection` | Acquires the Room-managed writer connection. `inTransaction()` is false on entry; a write inside `immediateTransaction` commits; the transaction ends before the callback returns. | `RoomLowLevelApiTest`, `StaleClaimTest` |
| `withWriteTransaction` | Defined by Room 3.0.3 as `useWriterConnection { it.withTransaction(IMMEDIATE) { ... } }`. Raw statements in the block commit or roll back together. | `RoomLowLevelApiTest`, `TransactionVisibilityTest` |
| `immediateTransaction` | `BEGIN IMMEDIATE TRANSACTION`; the same grouping/commit/rollback boundary as `withWriteTransaction`. Exception or coroutine cancellation rolls back. | `RoomLowLevelApiTest`, `ConfinementAndCancellationTest` |
| `usePrepared` binding | Positional `?` binding works for text, long/int, double, blob and null (`bindText`, `bindLong`, `bindDouble`, `bindBlob`, `bindNull`); raw SQL is independent of the Room DAO compiler, which rejects positional `?` in `@Query` and requires named binds (`:id`). | `RoomLowLevelApiTest` |
| Stepping and columns | `step()` returns `true` per row and `false` after the last row; for DML it returns `false`. Reads via `getText/getLong/getInt/getDouble/getBlob/isNull`, `getColumnCount`, `getColumnName`. | `RoomLowLevelApiTest` |
| Affected-row counts | `SELECT changes()` on the same connection after the guarded `UPDATE`/`DELETE` returns the exact affected row count (1 on a winning guard, 0 on a stale guard). | `RoomLowLevelApiTest`, `ConcurrentClaimTest`, `StaleClaimTest` |
| Guarded updates | A single `UPDATE ... WHERE work_id = ? AND status = ? AND version = ? AND due_at_ms <= ?` (or owner+version) is the claim/heartbeat/completion guard; no `SELECT`-then-unconditional-`UPDATE`. Concurrent claims for the same observed version have exactly one winner. | `ConcurrentClaimTest`, `StaleClaimTest` |
| Exception rollback | A thrown exception inside `withWriteTransaction` / `immediateTransaction` rolls back all statements and releases the writer connection; subsequent transactions succeed. | `RoomLowLevelApiTest`, `TransactionVisibilityTest` |
| Cancellation rollback | `CancellationException` inside a transaction triggers a `NonCancellable` rollback and recycles the connection; subsequent transactions succeed. A registration cancelled while inside its transaction returns no receipt and leaves neither row. | `ConfinementAndCancellationTest` |
| Connection confinement | After the block returns the connection is recycled (`SQLiteException: Connection is recycled`). A **different, unrelated coroutine** calling `usePrepared` on the retained connection fails with `SQLiteException: Attempted to use connection on a different coroutine`. A structured child coroutine inherits Room's `ConnectionElement` context element and can use the connection (coroutine-context confinement, not a thread restriction). | `ConfinementAndCancellationTest` |
| Statement confinement | A `SQLiteStatement` retained after `usePrepared` returns is closed; stepping or binding on it fails. | `ConfinementAndCancellationTest` |
| DAO and direct Transactor visibility | DAO writes are visible to raw SQL and vice versa after commit. A DAO call inside `withWriteTransaction` joins the ambient connection/transaction: a raw scheduler insert, a raw entity insert and a DAO insert roll back together and commit together. | `DaoAndSchedulerCoexistenceTest` |
| Concurrent DAO + scheduler writes | Across two Room database instances on one WAL file, concurrent DAO and raw scheduler writes serialize and all commit without `SQLITE_BUSY`. A second writer waits behind an open write transaction and commits after it releases; a WAL reader is not blocked and sees the committed snapshot only. | `DaoAndSchedulerCoexistenceTest` |
| WAL / busy / lock behaviour | WAL is Room's default; readers do not block on an open writer. Room sets `busy_timeout = 3000 ms` when lower, so a competing writer waits up to 3 s before SQLite reports busy (source-level behaviour; the spike's contention scenario completes well inside the timeout). Multiple writers beyond the timeout are expected to surface `SQLITE_BUSY` and must be handled by the owner; the prototype uses one writer owner per file. | `DaoAndSchedulerCoexistenceTest`, runtime evidence |
| Close / reopen | Closing the Room database and reopening the file retains committed scheduler work; the scheduler schema version is detected and not recreated. | `LifecycleTest`, `RetryDeadlineTest`, `RecoveryPolicyTest` |
| Worker/connection boundary | `claimNext` returns a detached `ClaimedWork` after its transaction ends. While the (simulated) worker holds the claim, `inTransaction()` is false on the writer connection, other raw and DAO writes succeed, and the claim can still complete. No Room connection or transaction is held during worker execution. | `LifecycleTest` |

## 3. Schema ownership and coexistence

Measured schedule/ownership contract:

- Scheduler tables are **not** Room entities and are not added to the consumer's `@Database`
  entities. Room 3.0.3 opens and validates a database containing extra tables it does not model
  (`onValidateSchema` checks only modelled entities).
- `RoomDatabase.clearAllTables()` clears only Room-modelled entity tables; scheduler tables and
  rows survive.
- **Room migrations preserve scheduler data**:
  - A Room v1 → v2 migration (`ALTER TABLE app_note ADD COLUMN priority ...`) preserved scheduler
    rows and indexes; the migrated scheduler row remained claimable.
  - A failing Room migration rolled back the Room transaction and left scheduler rows intact.
  - A Room migration failure does not corrupt scheduler-owned tables; conversely, scheduler
    schema migration runs in its own Room transaction after the database opens.
- **Scheduler schema versioning/migration** is owned in `kmp_scheduler_schema` and applied through
  Room's transaction API. Version 1 → 2 adds `last_error` / `terminal_reason`. An injected failure
  inside the v2 migration rolled back the ALTERs and the version update while the Room migration
  had already committed; a retry preserved the scheduler row and added the columns. Scheduler
  schema versioning therefore coexists with Room's `PRAGMA user_version` lifecycle.
- **Destructive migration is the sharp edge** (measured with Room 3.0.3):
  - `fallbackToDestructiveMigration()` defaults to `dropAllTables = true`. Room enumerates all
    non-`sqlite_` tables/views from `sqlite_master` and drops them, **including scheduler tables and
    durable work**. This was reproduced; the scheduler schema is gone and `row()` fails visibly with
    `SQLiteException: no such table: scheduler_task`.
  - `fallbackToDestructiveMigrationFrom(1)` (default `dropAllTables = true`) is equally unsafe.
  - `fallbackToDestructiveMigrationFrom(dropAllTables = false, 1)` (equivalently
    `fallbackToDestructiveMigration(dropAllTables = false)`) drops only Room-modelled tables and
    re-creates them; scheduler tables, indexes and rows are **preserved**. The app's entity data is
    still destroyed, as destructive migration normally means.
  - **Contract required if the Room engine is adopted:** use explicit Room migrations; if a
    destructive fallback is ever allowed it must set `dropAllTables = false`; the all-tables default
    is rejected. The scheduler fails closed when its schema is missing instead of treating the
    database as fresh.
- **Lifecycle ownership stays with the application.** Closing the scheduler engine does not close
  the caller's `RoomDatabase`; the database remains usable for DAO and scheduler operations, and a
  new engine over the same database continues. Closing the database and reopening the file retains
  pending work.

## 4. The prototype slice

The prototype uses three scheduler-owned tables (`scheduler_task`, `kmp_work_meta`,
`kmp_scheduler_schema`) and three indexes (`idx_scheduler_due`, `idx_scheduler_lease`,
`idx_work_meta_state`) — created through Room's public connection API, never as Room entities.

| Slice feature | Implementation |
|---|---|
| Stable/global identity + idempotency | `work_id` primary key in both stores; repeated `KEEP` returns a receipt without a second row; concurrent registration serializes. |
| `KEEP` / `REPLACE` / `UPDATE` | `KEEP` retains existing payload/schedule; `REPLACE` replaces payload/schedule with guarded version and resets attempt/state; `UPDATE` changes payload/worker/idempotency/max-retries while preserving the schedule; `UPDATE` on an unknown id is `Rejected(UNKNOWN_TASK)`; replacing/updating a claimed row is `Rejected(WORK_ITEM_CURRENTLY_EXECUTING)`. `QUEUE_ONE_FOLLOW_UP` returns `BackendResult.Unsupported(FOLLOW_UP_SCHEDULING)` in this slice. |
| Registration transaction + gate | Scheduler row and metadata are written in one `withWriteTransaction`; receipt is returned after commit. Claims join `kmp_work_meta` with `state = 'ENQUEUED'`; a scheduler row without metadata is never claimed (registration/execution gate). |
| Due query | `status = 'PENDING' AND due_at_ms <= now` ordered by `(due_at_ms ASC, work_id ASC)`; index `idx_scheduler_due`. |
| Exclusive claim | One atomic guarded `UPDATE scheduler_task SET status='CLAIMED', claim_owner=?, lease_expires_at_ms=?, attempt=attempt+1, version=version+1 ... WHERE work_id=? AND status='PENDING' AND version=? AND due_at_ms<=?`, then guarded metadata transition to `RUNNING` in the same transaction; affected rows from `changes()`. |
| Lease/heartbeat | `UPDATE ... WHERE work_id=? AND status='CLAIMED' AND claim_owner=? AND version=?`; stale owner or version returns 0 changes and cannot extend the lease. |
| Completion/removal | Guarded `DELETE` of the claimed row + metadata terminal state in one transaction; stale claim cannot delete or rewrite metadata. |
| Retry/reschedule | Guarded `UPDATE` back to `PENDING` with an **absolute persisted** `due_at_ms` and `kmp_work_meta.next_attempt_at_ms` in one transaction; KMP policy decides the deadline, the engine stores it. Attempt count and last error persist. |
| Startup recovery | Expired `CLAIMED` leases (`lease_expires_at_ms <= now`): idempotent work returns to `PENDING`/`ENQUEUED` for at-least-once replay; non-idempotent work has an ambiguous outcome, so its scheduler row is removed and metadata becomes `INTERRUPTED` with a reason and stays visible. Pending rows (including future retry deadlines) are never touched. |
| Cancellation | Writes the durable `CANCELLED` intent metadata before removing the pending row in one Room transaction; a claimed/running item is `Rejected(WORK_ITEM_CURRENTLY_EXECUTING)`; unknown and already-cancelled ids are idempotent `Success`. |
| Worker boundary | `claimNext` returns a detached `ClaimedWork`; no connection or transaction is held while the worker runs. |

### KMP contract mapping for this slice

| KMP contract requirement | Prototype / production note |
|---|---|
| Global work identity, idempotent registration | **Implemented** via the stable `work_id` primary key and `KEEP` semantics. |
| `KEEP` / `REPLACE` / `UPDATE` + registration/execution gate | **Implemented** storage semantics and `ENQUEUED` metadata gate; running items reject mutation. |
| `runNow()` coalescing and `QUEUE_ONE_FOLLOW_UP` | **Out of this storage/claim slice** (`Unsupported`). Production Room engine needs follow-up/generation state (e.g. a `follow_up_pending` flag or execution table) and must prove the one-follow-up coalescing contract in a separate design; it is not claimed here. |
| `awaitExecution()` outcome visibility | **Out of slice.** Terminal metadata survives on removal of the scheduler row; production needs execution identity/outcome rows (the same database/transaction path is available). |
| At-least-once, never exactly-once | **Explicit and tested** for expired claims (idempotent replay, non-idempotent `INTERRUPTED`). External side effects can still duplicate; never claimed as exactly-once. |
| KMP-owned retry/backoff/attempt | **Engine stores** attempt and the absolute deadline; the caller/KMP policy computes backoff and decides terminal failure. No retry policy moved into the engine. |
| Chain checkpoint/output durability | **Out of slice**; the same Room transaction can later write checkpoints/output with scheduler metadata, but that schema/compatibility is not designed or claimed here. |
| Cancellation and `WORK_ITEM_CURRENTLY_EXECUTING` | **Implemented** for storage; intent before removal, running rejection. |
| Startup recovery / unresolved diagnostics | **Implemented** for expired claims (including `INTERRUPTED` visibility); production adds diagnostics/query methods. A scheduler row with missing metadata is visible but not claimed by the gate. |
| One backend owner / one process | Unchanged single-owner deployment assumption; no cluster/multi-process guarantee is implied or implemented. |
| Do not move worker execution, chain orchestration, retry policy, payload or SPI into the engine | Honoured: the prototype is storage/claim only and returns detached data; execution stays in the backend above the engine. |

## 5. Transaction and crash-boundary test matrix

All scenarios use an injected `MutableClock`, explicit synchronization (`CompletableDeferred`,
child-process markers) and no arbitrary sleeps for race/crash assertions.

| # | Boundary / scenario | Expected result | Test |
|---|---|---|---|
| 1 | Registration writes scheduler row + metadata in one Room transaction | Second connection sees neither before commit, both after commit | `TransactionVisibilityTest` |
| 2 | Injected failure between scheduler row and metadata | Both roll back; connection reusable | `TransactionVisibilityTest` |
| 2b | Injected failure between scheduler removal and metadata on completion | Row removal rolls back; row remains claimed; retry completes | `TransactionVisibilityTest` |
| 2c | Injected failure between scheduler update and metadata on reschedule | Scheduler row stays claimed/original due; retry reschedules | `TransactionVisibilityTest` |
| 3 | Concurrent version-guarded claims for one due row | Exactly one winner; version incremented once; stale expected version fails | `ConcurrentClaimTest` |
| 3b | Concurrent `claimNext` across two connections / 6 tasks | Every task claimed exactly once | `ConcurrentClaimTest` |
| 4 | Stale owner/version heartbeat, complete, reschedule | All rejected (0 changes); current owner still succeeds | `StaleClaimTest` |
| 5 | Restart after expired claim (idempotent / non-idempotent) | Idempotent replayed with attempt counted; non-idempotent `INTERRUPTED`, not replayed; live/future untouched | `RecoveryPolicyTest` |
| 6 | Retry deadline across restart | Absolute deadline persists; recovery does not bypass it; claim only at/after deadline | `RetryDeadlineTest` |
| 7 | DAO + scheduler raw SQL | Mutual visibility; shared transaction commit/rollback (DAO joins); concurrent writes serialize; WAL reader unblocked | `DaoAndSchedulerCoexistenceTest` |
| 8 | Room and scheduler migrations | Room validates extra tables; Room migration preserves scheduler rows/indexes; failing Room migration preserves scheduler rows; scheduler v1→v2 migration is transactional and coexists; destructive matrix measured | `SchemaAndMigrationTest` |
| 9 | Engine close / database reopen | Caller `RoomDatabase` stays open and usable; pending work survives reopen | `LifecycleTest` |
| 9b | Claimed work handed to worker | No transaction/connection held during worker; other writes succeed | `LifecycleTest` |
| 10 | Confinement and cancellation | Retained connection/statement fails; unrelated coroutine fails; cancellation rolls back raw and registration transactions and releases connection | `ConfinementAndCancellationTest` |
| 11a | `SIGKILL` child after committed enqueue | Enqueue survives; reopened database claims it | `ProcessCrashTest` |
| 11b | `SIGKILL` child after committed claim | Reopened database sees `CLAIMED`; lease expiry replays idempotent work (attempt 2) | `ProcessCrashTest` |
| API | Runtime/API verification | Resolved coordinates, SQLite 3.50.1, WAL, busy timeout 3000, no JDBC; writer connection, transaction grouping/rollback, `usePrepared` binding/columns/affected counts/guarded updates | `RoomLowLevelApiTest` |
| Contract | Identity/policies/order/gate/cancel | `KEEP`/`REPLACE`/`UPDATE`, unsupported follow-up, due ordering, missing-metadata gate, running rejection, cancellation intent | `RegistrationSemanticsTest` |

## 6. Comparing the three options

### 6.1 db-scheduler 17.3.0 (keep / fork) — what the pinned source allows

Inspected from `db-scheduler-17.3.0-sources.jar`:

- `SchedulerBuilder.build()` constructs **two** `JdbcTaskRepository` instances directly (scheduler
  and client repository) from `DataSource`, `JdbcCustomization` (`AutodetectJdbcCustomization`
  probes the JDBC metadata when unset), `TaskResolver`, `SchedulerName`, `serializer`, priority and
  `Clock`. There is **no public hook** for a `TaskRepository`, `JdbcRunner`, `Connection` or
  connection supplier.
- `TaskRepository` is a 29-method interface (26 abstract + 3 default methods): create/replace/
  batch, due fetch, `lockAndFetchGeneric`/`lockAndGetDue`, remove/removeIfNotPicked, three
  `reschedule` overloads, pick/unpick, dead executions, heartbeat, failing-longer-than, queries,
  remove-by-task, `verifySupportsLockAndFetch`.
- `Scheduler` has a `protected` constructor accepting `TaskRepository`s, but the only supported
  construction path is `SchedulerBuilder`. Its loop uses Java executors (`ExecutorService` +
  `ScheduledExecutorService`), blocking `Waiter`s, synchronous `TaskRepository` calls, and
  `JdbcRunner`/`DataSource` connection ownership.
- A fork/adaptation would therefore require, at minimum:
  1. changing `SchedulerBuilder` to expose repository injection and skip JDBC customization /
     `DataSource` probing when a Room repository is supplied;
  2. implementing all 29 `TaskRepository` methods against Room's coroutine-confined
     `PooledConnection`/`Transactor` APIs, reproducing the engine's version/`picked`/heartbeat
     semantics with guarded SQL;
  3. bridging the synchronous Java repository callbacks and scheduler/heartbeat threads to Room's
     suspending, coroutine-confined connections (or rewriting the scheduler loop/executor);
  4. owning the Room-compatible schema/migrations and revalidating engine upgrade semantics.
  That is a fork-sized change to the builder, repository and connection/execution lifecycle, not
  just one repository abstraction. It was **not** performed.

### 6.2 Comparison table

| Concern | db-scheduler 17.3.0 (current direction) | Minimal Room engine (prototype result) |
|---|---|---|
| Polling and due ordering | Existing JDBC polling (`getDue` / fetch-and-lock strategies); SQLite needs the fetch strategy; separate engine polling threads | SQL against scheduler table ordered by `(due_at_ms, work_id)` with a due index; caller/backend polls with its own coroutine loop; no engine threads in the storage slice |
| Exclusive optimistic claim | Existing version/`picked`-guarded SQL; DB-specific lock strategies | Single version-guarded `UPDATE` (`status`, `version`, `due_at_ms`), proven with concurrent claimants across two connections |
| Heartbeat and stale lease recovery | Engine heartbeat job + dead-execution detection and retry/reschedule hooks | Lease expiry persisted on the row; heartbeat owner/version guard; startup recovery replays idempotent claims and reports non-idempotent `INTERRUPTED` |
| Retry scheduling | Engine failure handler; attempt/consecutive-failure mechanism | Caller/KMP policy supplies an absolute persisted deadline; guarded reschedule writes scheduler + metadata in one transaction; recovery cannot bypass it |
| Coroutine integration | Java/JDBC engine with synchronous handlers; needs a bridge to the suspending KMP worker contract | Native suspend/coroutine Room path; claims return detached data; no connection held while the worker runs |
| Transaction integration with Room | Not supported by the current public integration; PR #78/issue #73 measured two independent SQLite libraries and lock-protocol failure when sharing one file, so the backend needs its own file (Xerial JDBC) | One SQLite library, one Room-managed database; registration + KMP metadata + cancellation/completion/reschedule commit or roll back together; a DAO joins the same Room transaction |
| Schema / migrations | Backend-owned JDBC schema, no library DDL/migrations; consumer owns scheduler table DDL for non-SQLite dialects | Scheduler tables created via Room's public connection API and tolerated by Room; separate scheduler schema version table; transactional scheduler migrations coexisting with Room migrations; **must reject all-tables destructive migration** |
| Runtime / operational complexity | Mature engine, but adds db-scheduler + Xerial JDBC + a separate SQLite file; engine owns polling/heartbeat threads; upgrade pinning | Small owned engine slice (roughly the prototype size), no JDBC driver; but the project owns lease/recovery/migrations/guarded SQL/tests and must maintain them through Room upgrades |
| Consumer integration | Works for callers that already accept a separate JDBC database file; cannot use the application's Room database/transaction (shared-file isolation finding) | Reuses the application's existing Room database and SQLite stack; requires an application-owned RoomDatabase, explicit migration contract and single-owner deployment |

### 6.3 Option verdicts

1. **Keep db-scheduler 17.3.0 + separate Xerial/JDBC database** — **Still valid** as the production
   direction until an ADR accepts the Room engine. It is mature and already shipped in ADR-003/004,
   but it cannot share the application's Room database/transaction (PR #78) and adds a second
   SQLite library and file.
2. **Fork/adapt db-scheduler for a Room storage port** — **Rejected for this issue.** The pinned
   version has no public repository injection point; a useful fork would rewrite the builder,
   the 29-method repository, JDBC customization/connection lifecycle and synchronous-to-suspend
   boundary. That carries fork-maintenance cost with little benefit over the small owned engine.
3. **Minimal Room engine on Room's public connection/transaction API** — **Recommended as a
   separately scoped follow-up.** All required storage/claim mechanics are proven on the exact
   JVM Desktop Room 3.0.3 stack; the main cost is owning a small engine and enforcing the
   migration/ownership contract.

## 7. Recommendation and conditions

**Recommendation: proceed to a separately scoped production Room engine (option 3), without
replacing db-scheduler in the current release and without forking db-scheduler.** ADR-004 remains
the accepted production direction; this spike does not silently rewrite it. If the follow-up
production engine is approved, a new ADR should record the change (including that the Room
single-transaction registration removes the two-store window that ADR-004 handled by reconciliation,
while engine-driven claim/heartbeat/completion still run as guarded SQL outside worker execution).

Integration conditions measured/proven by this spike:

- Target is the application's **JVM Desktop Room 3.0.3 + bundled AndroidX SQLite** stack (verified
  here: SQLite 3.50.1, JVM 17). Do not claim Android runtime verification from JVM tests; an
  Android runtime test is required if Android integration is proposed.
- The **application owns** `RoomDatabase` construction, close, and Room migrations. The engine must
  never close the caller's database and must fail closed when its schema is missing or at an
  unknown version.
- **Explicit Room migrations are required.** If destructive fallback is allowed, it must use
  `dropAllTables = false`; the default `dropAllTables = true` is prohibited because it deletes
  scheduler tables and durable work. This is a documented contract, not a hopeful default.
- Scheduler tables remain scheduler-owned (not consumer Room entities); their creation and
  versioned migrations run through Room's public connection/transaction APIs, transactionally,
  after Room opens the database.
- At-least-once semantics remain explicit: idempotent expired claims are replayed; non-idempotent
  ambiguous executions become `INTERRUPTED` and are not replayed; exactly-once is never claimed.
- Single process / single backend owner per database; no cluster or multi-process claim.
- No worker executes while a Room connection or transaction is held; receipts are returned only
  after commit; no stale owner can publish completion.
- If the consumer cannot accept the migration/ownership contract (for example must use destructive
  all-tables migrations), **keep db-scheduler/JDBC**; the Room integration should be rejected
  rather than risking silent loss of durable work.

## 8. Minimal architecture and sequenced follow-up (if adopted)

### Minimal production architecture

- **Storage boundary:** an internal `RoomSchedulerStore` using only Room's public APIs
  (`withWriteTransaction` / `immediateTransaction`, `useWriterConnection`, `usePrepared`,
  `executeSQL`), holding the caller-owned `RoomDatabase` reference. No Room types leak into the
  public SPI/Core API; no db-scheduler/JDBC on the classpath.
- **Tables (scheduler-owned):** scheduler task row (identity, payload, trigger metadata, due time,
  attempt, claim owner/lease, version, last error, follow-up/generation fields as needed), KMP
  metadata (state machine, attempts, retry deadline, idempotency, checkpoints/output, cancellation
  intent, terminal reason), scheduler schema version, indexes for due query/lease/state. Tables are
  created by the library through Room's connection API, not as consumer entities.
- **Transaction boundaries:**
  - registration (`KEEP`/`REPLACE`/`UPDATE`), cancellation intent + row removal, completion/
    removal, retry reschedule and recovery transitions: **one Room write transaction** with
    version/owner guards and metadata in the same commit;
  - claim: one transaction selecting due candidates and issuing the atomic version-guarded claim
    plus metadata `RUNNING`;
  - heartbeat: one owner/version-guarded single statement;
  - worker execution: **outside** any Room connection; claim data is detached;
  - startup recovery/reconciliation: idempotent, guarded, re-applies persisted retry deadlines and
    never resurrects terminal work.
- **KMP-owned above the engine:** worker execution, chains, retry/backoff policy, payload contract,
  public SPI, run-now/follow-up policy, constraints/deadlines/tags/query/history. The engine owns
  due time, claim, lease, guarded transitions, schema/migrations and recovery mechanics.

### Sequenced follow-up issues

1. **Decision ADR + opt-in module boundary** — record the Room engine decision (or keep
   db-scheduler), define the integration contract (application-owned RoomDatabase, explicit
   migrations / `dropAllTables = false`, fail-closed schema, JVM Desktop first, single owner) and a
   new opt-in artifact; keep the existing durable db-scheduler artifact unchanged.
2. **Schema, versioning and migration coexistence** — production scheduler tables + versioned
   migrations, schema ownership checks, fail-closed behaviour, destructive-migration contract and
   migration tests ported from the spike.
3. **Registration, metadata and execution gate** — port `KEEP`/`REPLACE`/`UPDATE`,
   idempotency, cancellation intent, single-transaction registration and PR #77 cancellation/retry
   intent semantics; receipt-after-commit.
4. **Claim, lease, retry, recovery and execution bridge** — guarded claim/heartbeat/completion,
   absolute retry deadlines, attempt counters, startup recovery (idempotent replay /
   non-idempotent `INTERRUPTED`), coroutine worker execution outside connections.
5. **Full KMP contract** — `runNow` coalescing, `QUEUE_ONE_FOLLOW_UP`, `awaitExecution` outcomes,
   chains/checkpoints/output, cancellation/diagnostics, constraints/tags/query/history, and the
   capability-aware conformance suite.
6. **Crash/storage-failure suite, platform verification and docs** — SIGKILL/restart/migration/
   contention scenarios, an Android runtime test if Android is proposed, consumer sample and
   migration documentation; keep db-scheduler as fallback until the new engine meets conformance.

## 9. Explicit non-claims

- No Android Room runtime verification (JVM Desktop only).
- No production backend, public SPI, payload, chain policy or consumer migration implemented or
  changed.
- No db-scheduler fork performed.
- No multi-process/multi-host or exactly-once guarantee.
- No `runNow`/`QUEUE_ONE_FOLLOW_UP` execution, `awaitExecution`, chain checkpoint or history
  implementation in the slice; those are follow-up architecture work.
- No destructive migration safety by default: the all-tables default is measured as unsafe and
  prohibited by the proposed contract.

## References

- [Issue #83](https://github.com/gazon1/kmpworkmanager/issues/83),
  [parent #38](https://github.com/gazon1/kmpworkmanager/issues/38),
  [PR #78](https://github.com/gazon1/kmpworkmanager/pull/78), [#73](https://github.com/gazon1/kmpworkmanager/issues/73),
  [#77](https://github.com/gazon1/kmpworkmanager/issues/77)
- [ADR-003 — the durable JVM backend](./2026-12-24-durable-jvm-backend.md)
- [ADR-004 — durable storage consistency (branch 73)](https://github.com/gazon1/kmpworkmanager/blob/73/docs/decisions/2026-12-25-durable-storage-consistency.md)
- [Spike module README](../../spikes/room-scheduler-spike/README.md)
- Room 3 KMP docs: https://developer.android.com/kotlin/multiplatform/room
- Room 3.0.3 source inspection (retrieved for this spike): `RoomConnectionManager` busy timeout,
  WAL default, identity/validate/dropAllTables; `ConnectionPoolImpl` confinement; `Transactor`.
- db-scheduler 17.3.0 source inspection: `SchedulerBuilder.build()`, `TaskRepository` (29 methods),
  `Scheduler` constructor/executors, `JdbcRunner`.
