# Room Scheduler Engine — differential conformance report (issue #89)

- Status: **Complete — go/no-go for the switch (#90): GO.**
- Date: 2026-12-25
- Issue: [#89](https://github.com/gazon1/kmpworkmanager/issues/89)
- Backends compared: shipped db-scheduler 17.3.0 / JDBC / Xerial vs production Room Scheduler
  Engine (`kmpworker-room-durable`, Room 3.0.3, bundled SQLite 2.7.1)
- Run point: **before** the db-scheduler removal (#91), on the same branch; the Room-only
  coverage remains in the tree and the db-scheduler dependency is removed by #91 with the
  compatibility migration kept.
- Linked from switch issue: [#90](https://github.com/gazon1/kmpworkmanager/issues/90)
- Environment: Linux, Java 17.0.21.1 (Gradle toolchain 17), SQLite: Xerial JDBC 3.55.0.0
  (legacy route) vs AndroidX bundled SQLite 3.50.1 (Room route). Same KMP WorkManager Core
  artifact and SPI on both routes.

## 1. How the comparison ran

The same scenario definitions and assertions were run against both implementations through
the public `PlatformBackend` SPI:

- `DurableDifferentialTest` (JVM; removed together with db-scheduler in #91; its scenarios
  remain covered by the shared conformance suite and the Room engine/backend suites): each
  scenario opened a fresh legacy backend
  (`DurableJvmBackend(TestSqliteDataSource, config)`) and a fresh Room backend
  (`RoomDurableBackend(RoomDatabase over the same file, config)`), executed the same
  operations and asserted the same observable outcomes.
- `DurableBackendConformanceSuiteTest` (legacy backend) and
  `RoomDurableConformanceSuiteTest` (Room backend) run the **same shared conformance suite**
  (`dev.brewkits:kmpworkmanager-testing`) in the durable profile: legacy 40/0/9 skipped,
  Room 40/0/9 skipped (skips are the capabilities neither backend advertises: OS constraints,
  content URI, chain progress flush, etc.).
- Each implementation's own process-death suites exercise the crash windows:
  `DurableCrashTest` (legacy, child JVM `SIGKILL`) and `RoomCrashTest` (Room, child JVM
  `SIGKILL`).
- Migration: a real SQLite database written by the shipped db-scheduler backend was reopened
  by the Room backend on the same file (no rewrite, no external dump).

## 2. Functional scenarios

| Scenario | db-scheduler/JDBC | Room Scheduler Engine | Notes |
|---|---|---|---|
| Enqueue + one-time execution | PASS | PASS | receipt after commit; worker ran once |
| Duplicate identity + KEEP / REPLACE / UPDATE | PASS | PASS | schedule/payload semantics match |
| `runNow` | UNSUPPORTED (not advertised) | PASS (`STARTED`/`COALESCED`/`QUEUED`) | Room adds `IMMEDIATE_EXECUTION`; covered by `RoomDurableBackendTest` + conformance |
| `QUEUE_ONE_FOLLOW_UP` | UNSUPPORTED (not advertised) | PASS | one follow-up, coalescing, non-concurrent, payload of creating request |
| `awaitExecution` outcomes | UNSUPPORTED (not advertised) | PASS | persisted execution ledger; `Unknown` for unknown/pruned ids |
| Due ordering + fixed-delay periodic | PASS | PASS | no concurrent self-execution; `SKIP`/`REPLAY_ALL` verified |
| Cancellation before claim | PASS | PASS | `CANCELLED` intent durable; row removed |
| Cancellation after claim | PASS (refused/cooperative boundary) | PASS (`WORK_ITEM_CURRENTLY_EXECUTING`/explicit) | conformance accepts either explicit outcome for durable profile |
| Retry/backoff, max attempts, absolute deadlines | PASS | PASS | KMP policy owns both; Room persists `next_attempt_at` |
| Constraints/deadlines/tags, query/state visibility | PASS | PASS | deadline skip, query filters, tag/worker-bulk cancellation |
| Chain progression + output merge | PASS | PASS | same order/merge behavior |
| Close / reopen persistence | PASS | PASS | same durable-profile group in conformance |
| Unresolved worker / corrupt payload diagnostics | PASS | PASS | legacy `unresolvedWork()` vs Room quarantine + `INTERRUPTED`/`UNRESOLVED` |
| Request validation / unsupported capability reporting | PASS | PASS | `DeadlineAlreadyPassed`, `UnknownTask`, `Unsupported(...)` |

Room-specific capabilities absent from the old durable backend (`IMMEDIATE_EXECUTION`,
`EXECUTION_OUTCOME_OBSERVATION`, `FOLLOW_UP_SCHEDULING`) were verified against Room by the
shared conformance suite and `RoomDurableBackendTest`; the legacy backend's honest absence of
those capabilities is preserved in its own conformance run.

## 3. Concurrency and failure scenarios

| Scenario | db-scheduler/JDBC | Room | Evidence |
|---|---|---|---|
| Concurrent duplicate registrations (8 racing same id) | PASS | PASS | differential concurrency scenario; exactly one consistent registration |
| Simultaneous claims of one due row | (engine claim guard) | PASS — exactly one winner | `RoomSchedulerEngineTest`; Room writes serialize under WAL + IMMEDIATE |
| Stale owner/lease fencing | db-scheduler heartbeat/heartbeat expiry | PASS — owner+version guard rejects heartbeat/reschedule/complete | `RoomSchedulerEngineTest`, `RoomDurableBackendTest` |
| Cancellation vs completion / retry vs cancellation | PASS | PASS | serialize to explicit outcomes |
| Running-item cancellation | PASS | PASS | explicit `WORK_ITEM_CURRENTLY_EXECUTING` |
| Database busy/locked, closed/corrupt storage, write failure | injected DataSource failures | PASS — closed/corrupt DB fails visibly; Room transaction rollback; hooks prove rollback of registration/progress | `RoomDurableBackendTest` storage-failure, `RoomSchemaMigrationTest` interrupted migration |
| Process `SIGKILL` after enqueue commit | PASS | PASS | dedicated child-JVM suites on both |
| Process `SIGKILL` during worker execution | PASS (idempotent replay / non-idempotent interrupted) | PASS (same at-least-once boundary; attempt counted) | `RoomCrashTest`; legacy `DurableCrashTest` |
| Process `SIGKILL` after worker return before terminal commit | PASS | PASS (ambiguous window; idempotent side effect may duplicate, non-idempotent not replayed) | `RoomCrashTest` |
| Migration interruption and retry | db-scheduler schema init | PASS — v4 migration rolls back completely and retries | `RoomSchemaMigrationTest` |
| Two live owners on one database | not supported | refused with `DurableOwnershipException`; lease takeover after expiry; stale owner fenced | `RoomSchedulerEngineTest`, `RoomDurableBackendTest`, Android integration |

## 4. Migration from the shipped db-scheduler store

- **Scenario:** a real database created by the shipped `DurableJvmBackend(DataSource)` was
  populated with a pending one-time registration, a future periodic registration with tags
  and a cancelled registration; the legacy backend was closed and the **same SQLite file**
  was opened by `RoomDurableBackend` (`RoomDatabase` over that file).
- **Result: PASS.** The pending registration ran with its original payload and due time, the
  periodic registration remained `ENQUEUED` with its tags intact, the cancelled registration
  stayed `CANCELLED`, the scheduler schema migrated to version 4, and the legacy
  `scheduled_tasks` table remained in place (never dropped, foreign rows untouched).
- **Fixture coverage:** `RoomSchemaMigrationTest > a version 3 db-scheduler database adopts
  owned work and preserves foreign rows` also seeds pending, picked, foreign, chain
  checkpoint/output and quarantine rows; `RoomDurableBackendTest > a legacy db-scheduler
  database migrates and runs its persisted work` exercises replay of an expired idempotent
  picked row, interruption of a non-idempotent picked row, chain resume at checkpoint and
  foreign row preservation. Android runtime equivalent: `AndroidRoomDurableIntegrationTest`.

## 5. Measurements (representative workload)

Single run, same machine, 100 future one-time registrations (`enqueue`), 100 cancellations,
one query over the persisted metadata and final DB file size:

| Route | enqueue ×100 | cancel ×100 | query ×100 | DB size |
|---|---|---|---|---|
| db-scheduler / JDBC (Xerial) | 1885 ms | 1094 ms | 2 ms | 122 KiB |
| Room Scheduler Engine (bundled SQLite) | 68 ms | 61 ms | <1 ms | 156 KiB |

Startup/recovery and dispatch latency:
- db-scheduler: 200 ms poll interval, worker-thread pool, two-store registration with startup
  reconciliation;
- Room: one IMMEDIATE transaction for registration (scheduler row + metadata commit
  together), 30–200 ms poll interval, detached claims executed in the backend coroutine scope,
  owner lease renewal on the poll loop.

These numbers are indicative, not a microbenchmark: the Xerial path pays JDBC connection /
statement overhead per operation, while Room's bundled driver stays in process. Correctness
is asserted independently by the scenario outcomes and conformance suites; performance never
replaces a correctness assertion.

## 6. Operational trade-offs

| Dimension | db-scheduler/JDBC | Room Scheduler Engine |
|---|---|---|
| SQLite stacks | Xerial JDBC + consumer DataSource | One Room-managed database, bundled SQLite |
| Registration atomicity | Scheduler row then metadata (two stores) + startup reconciliation | One Room transaction; no registration gate/reconciliation window |
| Schema ownership | Application supplies db-scheduler DDL; library tables separate | Scheduler-owned tables + ordered migrations; consumer must accept explicit Room migration contract |
| Consumer integration | `DataSource` | Caller-owned `RoomDatabase` (already present in many Android/JVM apps) |
| Multi-process | single owner | single owner; second live owner refused explicitly |
| Dependencies | db-scheduler + JDBC driver | Room 3 runtime + bundled SQLite (AndroidX JVM artifacts; no JDBC) |
| Diagnostics | unresolved/quarantine tables, metadata export | same diagnostics + persisted execution ledger (awaitExecution/history), quarantine preserved |
| Maintenance | pinned db-scheduler version, no fork | small owned engine, schema/migrations, re-validated through Room/SQLite upgrades |

## 7. Go / no-go

**GO for the default switch (#90).** Both backends pass the same applicable behavioral
scenarios; the Room backend adds run-now coalescing, one-follow-up scheduling and execution
outcome observation, preserves at-least-once and single-process boundaries explicitly, and the
live migration from the shipped db-scheduler store is proven with representative fixtures. No
unexplained data loss, duplicate concurrent execution or retry-deadline regression was found.

Conditions carried into #90:
- rollback route (`DurableJvmBackend(DataSource)` / db-scheduler) stays available for the
  observation window and is never run concurrently with the Room engine for the same logical
  work;
- migration completes before normal operations are accepted, and existing persisted work is
  migrated or surfaced as unresolved with diagnostics;
- the exact published-artifact consumer and shared conformance suite pass against the
  switched default;
- removal of db-scheduler follows the separate #91 cleanup.
