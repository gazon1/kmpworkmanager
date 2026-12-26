# Room Scheduler Engine — production invariant matrix (issue #87)

- Status: **Complete — go/no-go: GO for the production implementation (#88).**
- Date: 2026-12-25
- Issue: [#87](https://github.com/gazon1/kmpworkmanager/issues/87)
- Depends on: [ADR-005 — Room-based Scheduler Engine as the target durable backend](./2026-12-25-room-scheduler-engine.md), PR [#85](https://github.com/gazon1/kmpworkmanager/pull/85) spike evidence
- Implementation: [#88](https://github.com/gazon1/kmpworkmanager/issues/88) (`kmpworker-room-durable`, `kmpworker-room-durable-testing`), [#89](https://github.com/gazon1/kmpworkmanager/issues/89), [#90](https://github.com/gazon1/kmpworkmanager/issues/90), [#91](https://github.com/gazon1/kmpworkmanager/issues/91)

This document turns the 37-test spike evidence into the production acceptance matrix for the
Room Scheduler Engine. Every invariant is owned by one layer, has a deterministic proof or an
explicitly documented unsupported guarantee, and names the exact test that proves it. No
arbitrary sleep is used for a correctness assertion: clocks are injected (`DurableClock` /
`MutableClock`), synchronization is explicit (`EngineHooks`, `SchemaHooks`, `CompletableDeferred`,
child-process markers), and process death is a real `SIGKILL` of a child JVM.

## 1. Ownership layers

| Layer | Owns | Does not own |
|---|---|---|
| **Room Scheduler Engine** (`kmpworker-room-durable`) | Due ordering, atomic claim, owner+version fencing, claim leases/heartbeat, absolute retry deadlines, startup recovery, single-owner lease, guarded transitions, execution ledger records | Worker execution, work identity semantics, retry/backoff policy, API outcomes, Room schema lifecycle of the application |
| **Room** (`androidx.room3` 3.0.3) | Scheduler-owned tables, transaction boundary, connection confinement, explicit migrations of the consumer database | Deciding what to execute, worker dispatch, retry policy |
| **KMP WorkManager / durable JVM backend** | Public API/SPI, global work identity, `KEEP`/`REPLACE`/`UPDATE`/`QUEUE_ONE_FOLLOW_UP`, `runNow` coalescing, `awaitExecution`, retry/backoff/max-attempt policy, chain orchestration/checkpoints, tags/deadlines/query/history | SQLite/Room storage mechanics, connection ownership |
| **Platform integration** | The caller-owned `RoomDatabase` construction, driver choice, close lifecycle | Scheduler state, work policy |

## 2. Concurrency and ownership fencing

| # | Invariant | Owning layer | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 2.1 | Only one claim of a due work identity can win | Engine | `RoomSchedulerEngineTest > concurrent claims of one due row have exactly one winner` | Pass | — |
| 2.2 | Claim is one guarded write (`status='PENDING' AND version=? AND due_at<=?`) plus metadata transition in the same transaction | Engine | `RoomSchedulerEngineTest > concurrent claims…`, `a claim honors the metadata gate`, `RoomDurableConformanceSuiteTest` | Pass | — |
| 2.3 | Claim, heartbeat, completion, reschedule, cancellation are guarded by owner + version | Engine | `RoomSchedulerEngineTest > a stale claim cannot heartbeat or mutate a recovered row`; `RoomDurableBackendTest > cancel…`, `retry…` | Pass | — |
| 2.4 | A stale owner cannot mutate a row after a new owner takes over | Engine | `RoomSchedulerEngineTest > a stale claim…`, `a second owner is refused until the owner lease expires`; `RoomDurableBackendTest > an expired owner lease allows takeover and fences the stale engine` | Pass | — |
| 2.5 | Concurrent enqueue / KEEP / REPLACE / UPDATE / cancel / registration-vs-execution serialize consistently | Engine + Room | `RoomSchedulerEngineTest > a cancel and a claim of the same pending row serialize to one explicit outcome`; `RoomDurableBackendTest > QUEUE_ONE_FOLLOW_UP…`; `RoomSchemaMigrationTest` transaction tests; differential `concurrent duplicate registrations` | Pass | — |
| 2.6 | No Room connection or transaction is held while a Worker runs | Engine + Room | `RoomSchedulerEngineTest > a claim holds no Room connection or transaction while the worker runs`; `AndroidRoomDurableIntegrationTest > a worker runs outside any Room transaction on Android`; `RoomCrashTest` (child blocks with no connection) | Pass | — |
| 2.7 | The single-owner lease refuses a second live engine; an expired lease permits takeover | Engine | `RoomSchedulerEngineTest > a second owner is refused until the owner lease expires`; `RoomDurableBackendTest > a second live owner is refused and does not split work`, `an expired owner lease…`; `AndroidRoomDurableIntegrationTest > the Android backend refuses a second live owner…` | Pass | — |

## 3. Crash recovery and durability

Durable commit points: every transition is one Room IMMEDIATE transaction. The engine never
writes a state in two transactions except the intentional follow-up/chain progress updates,
which are themselves each single transactions.

| # | Crash window / invariant | Owning layer | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 3.1 | Enqueue commit -> receipt; crash after commit leaves pending work | Engine | `RoomCrashTest > a committed enqueue survives SIGKILL and runs after restart`; `RoomDurableBackendTest > an enqueue is committed before the receipt…` | Pass | — |
| 3.2 | Crash between scheduler row and metadata is impossible for registration | Engine | `RoomSchedulerEngineTest > a registration is one transaction and a failure before metadata leaves nothing` | Pass | — |
| 3.3 | Claim -> worker start -> worker finish -> outcome commit windows | Engine + backend | `RoomCrashTest > an in-flight idempotent claim is replayed after SIGKILL`, `an in-flight non-idempotent claim is not replayed after SIGKILL` | Pass | — |
| 3.4 | Expired idempotent work follows at-least-once replay; attempt counted | Backend + Engine | `RoomCrashTest > idempotent claim…`, `an ambiguous side effect… counted as one attempt`; `RoomSchedulerEngineTest` lease tests | Pass | — |
| 3.5 | Ambiguous non-idempotent work is not blindly replayed (`INTERRUPTED`, visible) | Backend | `RoomCrashTest > non-idempotent claim is not replayed`; `RoomDurableBackendTest > unresolved work…`; Android recovery test | Pass | — |
| 3.6 | Completed work and confirmed chain checkpoints are not resurrected or rolled back | Backend + Engine | `RoomDurableBackendTest` terminal tests; `RoomCrashTest > chain resumes at its checkpoint with the confirmed output after SIGKILL`; `RoomSchemaMigrationTest` migration preserves metadata | Pass | — |
| 3.7 | Recovery is idempotent and safe to interrupt/re-run | Engine | `RoomSchedulerEngineTest` stale/recovery; `RoomSchemaMigrationTest > an interrupted migration rolls back completely and can be retried`; repeated backend restarts in `RoomDurableBackendTest` | Pass | — |
| 3.8 | Retry state (attempt, last error, absolute deadline) survives restart; recovery never bypasses the deadline | Backend + Engine | `RoomSchedulerEngineTest > an absolute retry deadline is persisted and never made eligible early`; `RoomDurableBackendTest > retry policy is KMP owned and the absolute retry deadline survives a restart` | Pass | — |
| 3.9 | Chain checkpoint + output are one atomic write; resumed stage gets the confirmed output | Backend | `RoomCrashTest > a chain resumes at its checkpoint…`; `RoomDurableBackendTest` legacy chain adoption | Pass | — |
| 3.10 | External side effects may duplicate in the at-least-once window; never exactly-once | Product contract | `RoomCrashTest > ambiguous side effect` (idempotent side effect counted twice), documented in ADR-005 and docs | Explicit guarantee | — |

## 4. Schema and migrations

| # | Invariant | Owning layer | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 4.1 | Scheduler schema is owned by the engine, versioned in `kmp_work_schema` (current version 4) | Engine | `RoomSchemaMigrationTest > a fresh database creates the complete version 4 schema` | Pass | — |
| 4.2 | Orderly additive migrations from v1/v2/v3; no row dropped | Engine | `RoomSchemaMigrationTest > a version 1 database migrates additively…`, `a corrupt legacy state value is preserved…` | Pass | — |
| 4.3 | Migration from the shipped db-scheduler store adopts `kmp-work` rows and leaves foreign rows/tables untouched | Engine | `RoomSchemaMigrationTest > a version 3 db-scheduler database adopts owned work and preserves foreign rows`; `RoomDurableBackendTest > a legacy db-scheduler database migrates and runs its persisted work`; `AndroidRoomDurableIntegrationTest > a legacy db-scheduler database migrates…`; differential live migration test | Pass | — |
| 4.4 | Interrupted migration rolls back completely; retry succeeds; no partial adoption | Engine + Room | `RoomSchemaMigrationTest > an interrupted migration rolls back completely and can be retried` | Pass | — |
| 4.5 | Unknown newer schema fails closed; missing version over existing scheduler tables fails closed; partially wiped v4 fails closed | Engine | `RoomSchemaMigrationTest > an unknown newer schema version…`, `missing scheduler schema…`, `a version 4 schema with a missing scheduler table…` | Pass | — |
| 4.6 | Room migrations preserve scheduler tables, indexes and rows; `clearAllTables` preserves them | Room + Engine | `RoomSchemaMigrationTest > a Room migration preserves scheduler tables and rows`, `Room clearAllTables…`; `AndroidRoomDurableIntegrationTest > a Room migration on Android preserves…` | Pass | — |
| 4.7 | `fallbackToDestructiveMigration(dropAllTables=true)` wipes scheduler work and is prohibited; `dropAllTables=false` preserves it | Integration contract | `RoomSchemaMigrationTest > destructive all tables migration wipes scheduler work as the ADR prohibits`, `destructive migration with dropAllTables false preserves scheduler work`; same on Android | Pass + prohibited by contract | Host must follow the explicit migration contract (documented) |
| 4.8 | Caller owns the RoomDatabase: open, migrate and close remain with the application | Integration contract | `RoomDurableBackendTest > close leaves the database open and committed work intact…`; `AndroidRoomDurableIntegrationTest > storage failure and close semantics on Android` | Pass | — |

## 5. Retry semantics

| # | Invariant | Owning layer | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 5.1 | KMP WorkManager owns retry policy, max attempts, backoff and attempt counter | Backend | `RoomDurableBackendTest > retry policy is KMP owned…`, `the retry ceiling terminates the work as failed`; differential retry scenario | Pass | — |
| 5.2 | Absolute retry deadlines persist; restart/reconciliation never makes work eligible early | Engine + backend | `RoomSchedulerEngineTest > an absolute retry deadline is persisted…`; `RoomDurableBackendTest > retry policy… survives a restart` | Pass | — |
| 5.3 | No scheduler-native retry exists to compound/bypass KMP policy | Engine | Engine has no implicit retry; only explicit `SchedulerNext.Schedule(dueAtMs)` transitions persisted by the backend (`RoomDurableBackendTest` retry tests) | Pass | — |
| 5.4 | Retry/cancel/completion races are explicit | Engine | `RoomSchedulerEngineTest > a cancel and a claim…`; `RoomDurableBackendTest > cancellation…` | Pass | — |

## 6. Cancellation and lifecycle

| # | Invariant | Owning layer | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 6.1 | Cancellation before claim writes durable `CANCELLED` intent and removes the pending row in one transaction | Engine | `RoomSchedulerEngineTest > cancellation before claim…`; `RoomDurableBackendTest > cancellation before claim wins…` | Pass | — |
| 6.2 | Cancellation after claim returns `WORK_ITEM_CURRENTLY_EXECUTING`; never reports a running item as stopped | Engine + backend | Same tests; `RoomDurableConformanceSuiteTest > a task that is cancelled while it runs…` | Pass | — |
| 6.3 | Cancellation intent durability / idempotency / close/reopen | Engine | `RoomDurableBackendTest > cancellation…`, `close leaves the database open…`; `RoomSchemaMigrationTest` cancellation migration | Pass | — |
| 6.4 | `close()` stops local resources, does not close the caller database or delete committed work | Backend | `RoomDurableBackendTest > close leaves the database open…`; Android storage/close test | Pass | — |
| 6.5 | Cancellation of bulk selectors is partial-honest and continues after a failure | Backend | `RoomDurableBackendTest > bulk cancellation selectors…` | Pass | — |

## 7. Multi-process boundary

The first release is **single-process / single scheduler-owner per Room database** (preserves
#38's first-release contract). The engine makes the boundary explicit instead of inferring
safety from in-process concurrency:

| # | Scenario | Observed/expected | Proof (test) | Result | Gap |
|---|---|---|---|---|---|
| 7.1 | Two engine instances open the same database file; second starts while first is live | Second start fails closed with `DurableOwnershipException`; the first owner keeps all claims | `RoomDurableBackendTest > a second live owner is refused…`; `RoomSchedulerEngineTest > a second owner…`; `AndroidRoomDurableIntegrationTest > the Android backend refuses a second live owner…` | Pass | — |
| 7.2 | Owner lease expires (crashed process) and a new owner starts | Takeover is allowed only after the owner lease expires; stale engine is fenced from claims and mutations (`OwnershipLostException` / `BACKEND_NOT_READY`) | `RoomDurableBackendTest > an expired owner lease allows takeover and fences the stale engine`; `RoomSchedulerEngineTest > stale claim…` | Pass | — |
| 7.3 | Two engine **OS processes** open the same database file; live second owner vs takeover after lease expiry | Second process refused with `DurableOwnershipException` while the live owner's lease is renewed; after `SIGKILL` of the owner and lease expiry, a new process acquires ownership; stale owner fenced | `RoomCrashTest > two engine processes on one database refuse the second owner and allow takeover after lease expiry`; `RoomSchedulerEngineTest` concurrent claims/fencing; `AndroidRoomDurableIntegrationTest` two instances | Pass | Multi-process write coordination is **not** supported/advertised |
| 7.4 | Multi-process scheduling | Not supported in first release; documented, advertised nowhere, second owner refused | Documented in ADR-005, docs/jvm-durable-backend.md, capabilities | Explicit unsupported guarantee | Separate product decision required |

## 8. Go / no-go recommendation

**GO.** Every production invariant in the KMP durable contract has a deterministic test or an
explicitly documented unsupported guarantee (single-process owner, at-least-once effects).
The blocking gaps found by the spike are closed by the production implementation and the test
suites above; no blocking gap remains for #88. Android runtime behaviour is verified under
Robolectric with the Android SQLite driver; a physical-device instrumentation run remains a
release verification step (see `docs/decisions/2026-12-25-room-engine-implementation.md`).

## 9. Test evidence map

| Suite | Scope |
|---|---|
| `kmpworker-room-durable/src/jvmTest/.../RoomSchedulerEngineTest.kt` | Engine transactions, fencing, claims, leases, cancellation, owner lease, retry deadlines |
| `kmpworker-room-durable/src/jvmTest/.../RoomSchemaMigrationTest.kt` | Schema v1–v4, db-scheduler adoption, interrupted migration, Room migrations, destructive policy |
| `kmpworker-room-durable/src/jvmTest/.../RoomDurableBackendTest.kt` | Full SPI behavior, follow-up/runNow/awaitExecution, retry/periodic/cancel/query, legacy migration, owner fencing, storage failure |
| `kmpworker-room-durable/src/jvmTest/.../RoomCrashTest.kt` | Real `SIGKILL` child-JVM crash boundaries (enqueue, claim, non-idempotent, chain checkpoint) |
| `kmpworker-room-durable/src/jvmTest/.../RoomDurableConformanceSuiteTest.kt` | Shared backend conformance suite on JVM Desktop (40 scenarios, 0 failures) |
| `kmpworker-room-durable/src/androidUnitTest/.../AndroidRoomDurableConformanceTest.kt` | Same shared conformance suite on Android runtime (Robolectric, AndroidSQLiteDriver; 40 scenarios, 0 failures) |
| `kmpworker-room-durable/src/androidUnitTest/.../AndroidRoomDurableIntegrationTest.kt` | Android DAO/transaction, close/reopen, recovery, ownership, migrations, legacy adoption, storage failure |
| `kmpworker-jvm-durable/src/test/.../RoomBackedJvmDurableConformanceSuiteTest.kt` | Switched JVM facade run through the shared conformance suite |
| `samples/jvm-durable-backend` + `scripts/test-jvm-durable-backend-consumer.sh` | Independent published-artifact consumer on JVM Desktop (persistence across consumer restart + published conformance suite) |
| `samples/room-durable-android` + `scripts/test-room-durable-android-consumer.sh` | Independent published-artifact Android consumer (AndroidSQLiteDriver + Robolectric: persistent work across consumer restart, capability declaration) |
