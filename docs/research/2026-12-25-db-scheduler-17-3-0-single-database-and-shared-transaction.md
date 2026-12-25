# Research: db-scheduler 17.3.0 — one database, one transaction, one repository

- Status: Research (not a decision)
- Date: 2026-12-25
- Issue: [#73](https://github.com/gazon1/kmpworkmanager/issues/73)
- Related: [ADR-004 — the durable storage consistency model](../decisions/2026-12-25-durable-storage-consistency.md), [ADR-002 — db-scheduler as the persistent JVM scheduler substrate](../decisions/2026-12-23-db-scheduler-spike.md), [ADR-003 — the durable JVM backend](../decisions/2026-12-24-durable-jvm-backend.md)
- Evidence: [the experiment of the shared database](../../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedDatabaseExperimentTest.kt), [the experiment of the Room stack](../../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/RoomJdbcIsolationTest.kt), [the experiment of the transaction](../../spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedTransactionExperimentTest.kt)

## The question

ADR-004 keeps two stores in one database: the scheduler's table and the library's own tables. Three
questions decide whether that is the right shape:

1. can the library use its **own** `TaskRepository` with the pinned engine?
2. can both stores live in **one** SQLite file?
3. can both stores share **one** SQLite transaction?

The research does not assume the answer of ADR-004 and does not assume that a shared transaction is
the better goal. It measures, and it names the uncertainty where the measurement is not conclusive.

## 0. The pinned versions and the sources

Everything below was read from the sources of the **exact** version that the project pins, and every
behaviour was measured with the exact drivers of the target platform.

| What | Coordinate / version | Where it comes from |
| --- | --- | --- |
| the engine | `com.github.kagkarlsson:db-scheduler:17.3.0` | `kmpworker-jvm-durable/build.gradle.kts` (`dbSchedulerVersion = 17.3.0`) and the spike's `build.gradle.kts` |
| the engine's sources | tag `v17.3.0` = commit `f0fea75130189c4bf192e291a5783a29fee3f521` (2026-11-29) | `git clone --branch v17.3.0 https://github.com/kagkarlsson/db-scheduler` |
| the JDBC driver | `org.xerial:sqlite-jdbc:3.55.0.0` | the spike's `build.gradle.kts`; the consumer supplies the driver of the production backend |
| the SQLite of the JDBC driver | **3.55.0** (measured: `select sqlite_version()`) | the spike's runtime |
| the Room stack of the target application | `androidx.room3:room3-runtime-jvm:3.0.3` + `androidx.sqlite:sqlite-bundled-jvm:2.7.0` (resolved to 2.7.1) | `gazon1/sing`: `core-database/build.gradle.kts` |
| the SQLite of the Room stack | **3.50.1** (measured) | `androidx.sqlite.driver.bundled.BundledSQLiteDriver` — the native (JNI) SQLite, not the JDBC driver |

The line numbers in this document refer to the sources of that commit. Two of the SQLite libraries
are in play, and they are **not** the same library — this matters for section 4.

### How to reproduce

```bash
./gradlew :spikes:db-scheduler-spike:test --tests '*SharedDatabaseExperimentTest*'
./gradlew :spikes:db-scheduler-spike:test --tests '*RoomJdbcIsolationTest*'
./gradlew :spikes:db-scheduler-spike:test --tests '*SharedTransactionExperimentTest*'
```

## 1. Research 1 — the library's own `TaskRepository`

### 1.1 The public API of the pinned version

| API | Visibility | In the published artifact? | A production extension point? | Injection of a custom repository |
| --- | --- | --- | --- | --- |
| `TaskRepository` (`scheduler/TaskRepository.java:28-126`) | `public interface`, 29 methods (3 of them `default`) | yes | the **abstraction** of the persistence — but nothing constructs one for a caller | **no** |
| `JdbcTaskRepository` (`jdbc/JdbcTaskRepository.java:63`) | `public class` | yes | the JDBC implementation of the interface | **no** |
| `JdbcTaskRepository(DataSource, …)` (`:78`, `:98`, `:119`) | `public` constructors | yes | - | they build the engine's repository, not a caller's |
| `JdbcTaskRepository(JdbcRunner, …)` (`:140`) | **`protected`** constructor | yes | - | usable only by a subclass — and `JdbcTaskRepositoryContext` is package-private (`:31`), so even that path is closed |
| `SchedulerBuilder` (`scheduler/SchedulerBuilder.java:43`) | `public class` | yes | the builder of the engine | **no** — `build()` constructs `new JdbcTaskRepository(…)` itself (`:285-295` and `:296-306`) |
| `SchedulerBuilder#buildWaiter()` (`:387`) | `protected` | yes | the only protected hook of the builder | irrelevant to the repository |
| `SchedulerBuilder#commitWhenAutocommitDisabled(boolean)` (`:205`) | `public` | yes | the transaction behaviour of the **client** repository (default `false`, `:77`) | no |
| `Scheduler` (`scheduler/Scheduler.java:47`) | `public class`, constructor **`protected`** (`:77-99`, it takes both repositories) | yes | a subclass could hand over its own repositories | technically yes, by re-implementing the whole builder wiring — an unsupported deep-internal path |
| `SchedulerClient` (`scheduler/SchedulerClient.java`) | `public interface` | yes | the client's API | no |
| `SchedulerClient.Builder#build()` (`:424-444`) | `public` | yes | - | **no** — it constructs `new JdbcTaskRepository(…)` itself (`:431-441`) |
| `SchedulerClient.StandardSchedulerClient` (`:447`) | **package-private** class, package-private constructors (`:454`, `:459`) | yes (as bytecode) | - | **no** — it cannot be constructed from outside the package |
| `JdbcRunner` (`jdbc/JdbcRunner.java`) | `public class`, `public` constructors (`:29`, `:33`, `:39`, `:48`) | yes | the statement executor | a custom `ConnectionSupplier` is possible — but `JdbcTaskRepository` cannot consume it publicly |
| `ConnectionSupplier` (`jdbc/ConnectionSupplier.java:19-25`) | `public interface` | yes | the seam of the connection | only through the **protected** repository constructor |
| `TransactionContextProvider` (`jdbc/TransactionContextProvider.java:17-21`) | `public interface` | yes | a **nested-transaction guard**, not a transaction context | the repository's statements never consult it |
| `ExternallyManagedConnection` / `TransactionManager` (`jdbc/`) | `public` | yes | a connection the engine does not close and does not commit | reachable only through `JdbcRunner`'s constructor — not through the builder |
| `JdbcCustomization` (`jdbc/JdbcCustomization.java`) | `public interface` | yes | the **dialect and the SQL** of the repository | **not** a repository: it changes the statements of `JdbcTaskRepository`, it does not replace it |
| `SqliteJdbcCustomization` (`jdbc/SqliteJdbcCustomization.java:18-33`) | `public class` | yes | the SQLite dialect | as above |
| `testhelper.TestHelper.ManualSchedulerBuilder` (`testhelper/TestHelper.java:103-131`) | `public` | yes — the package ships in the jar | **test only** | it builds `JdbcTaskRepository` itself; `ManualScheduler`'s constructor is package-private |

**Verdict: `PUBLIC_INTERFACE_BUT_NO_SUPPORTED_INJECTION`.**

`TaskRepository` is a public interface with a stable shape, and the engine's own repository is
public — but no public builder, factory or setter accepts one. `SchedulerBuilder#build()` and
`SchedulerClient.Builder#build()` construct `JdbcTaskRepository` themselves, the client
implementation is package-private, and the only constructor that takes a `JdbcRunner` is
`protected`. A custom repository would therefore require either subclassing `Scheduler` (a public
class with a `protected` constructor — possible without reflection, but an unsupported path that
re-implements the whole builder wiring) or a fork.

### 1.2 The cost of a complete implementation

If the injection were possible, this is what the 29 methods of the interface would demand. The
column **needed for production** says whether the durable backend of ADR-004 needs the operation at
all — the answer decides whether a partial implementation is conceivable.

| Operation | Needed for production? | Complexity of an own implementation | The guarantee that has to be kept |
| --- | --- | --- | --- |
| `createIfNotExists` (registration) | yes | low — one `INSERT … ON CONFLICT DO NOTHING` | idempotency: the same id never produces two rows |
| `createBatch` | yes (batching) | low | the same idempotency, in one transaction |
| `getDue` (the candidates) | yes | medium | the ordering by the execution time, the limit, the `picked = false` filter |
| `pick` (the claim) | yes | **high** | the **optimistic, version-guarded** update of the pinned version (`picked = ?, picked_by = ?, last_heartbeat = ?, version = version + 1 where picked = ? and task_name = ? and task_instance = ? and version = ?`, `JdbcTaskRepository.java:614-631`) — a wrong version guard lets two schedulers claim the same row |
| `unpickPickedBatch` | yes (the compensation of a failed batch) | medium | the rows are released together, and never lost |
| `replace`, `reschedule` (3 overloads), `rescheduleIfNotPicked` | yes | medium | the atomicity of the reschedule: a row that is picked must not be rescheduled underneath the runner |
| `remove`, `removeIfNotPicked` | yes | low — the version/picked guard | a picked row is never removed underneath its runner |
| `updateHeartbeat`, `updateHeartbeatWithRetry` | yes | medium | the lease is extended only for a row the caller still owns (`version`/`picked`) |
| `getDeadExecutions` | yes | medium | the dead-execution detection must use the **same** threshold and the **same** `last_heartbeat` semantics as the pinned version |
| `getScheduledExecutions`, the summary, `getExecution`, `getExecutionsFailingLongerThan` | partly (the diagnostics) | medium | the summary is read by the operator; the semantics must match the engine's |
| `removeExecutions` | yes (the cleanup) | low | the removal is atomic and repeatable |
| `lockAndFetchGeneric`, `lockAndGetDue` | no on SQLite | - | `supportsSingleStatementLockAndFetch()` is `false` for the default dialect (`DefaultJdbcCustomization.java:93`), so the fetch strategy never uses them |
| `verifySupportsLockAndFetch` | no | - | the guard of the unsupported path |

The cost is not the number of methods — it is that the **semantics of the engine's own table**
(`version`, `picked`, `picked_by`, `last_heartbeat`, the payload blob, the due-time ordering) would
have to be re-implemented exactly, and re-validated on every engine upgrade. That is the cost of a
fork, without the freedom of a fork.

### 1.3 A hybrid — own store for some operations, the engine's repository for the rest

A hybrid would put two sources of truth on one table: the library's store would decide the state
of a work item, and `JdbcTaskRepository` would decide the state of its row — with the same table
carrying two versions of the truth. The reconciliation of ADR-004 would then have to reconcile
**three** stores instead of two, and every guarantee of ADR-004 that is anchored on *the library's
store is the source of truth for every decision* would have to be re-derived. A hybrid is not a
cheaper version of a full implementation; it is a third variant of the consistency model, and the
research finds no reason to introduce it.

## 2. Research 2 — one physical SQLite database

### 2.1 The schemas do not collide

The engine ships **no DDL** in its artifact: the embedding application owns the schema. The SQLite
DDL of the pinned version is in the engine's own test resources
(`db-scheduler/src/test/resources/sqlite_tables.sql`):

```sql
create table scheduled_tasks (
    task_name varchar(100), task_instance varchar(100), task_data blob,
    execution_time TIMESTAMP, picked BIT, picked_by varchar(50),
    last_success TIMESTAMP, last_failure TIMESTAMP, consecutive_failures INT,
    last_heartbeat TIMESTAMP, version BIGINT, priority SMALLINT,
    PRIMARY KEY (task_name, task_instance)
);
CREATE INDEX execution_time_idx ON scheduled_tasks (execution_time);
CREATE INDEX last_heartbeat_idx ON scheduled_tasks (last_heartbeat);
CREATE INDEX priority_execution_time_idx on scheduled_tasks (priority desc, execution_time asc);
```

The library's tables (`kmp_work_meta`, `kmp_work_tag`, …) use their own names and their own
indexes. Tables and indexes live in **one** namespace per file, so the only requirement is that the
names differ — and the index names have to be derived from the table name, because a second
scheduler table in the same file would collide with the fixed names above. The spike already does
that (`SqliteSchema.indexesFor`). The measured result: one file holds both tables, and the names in
it are unique (`SharedDatabaseExperimentTest`, *one file holds the scheduler's table and the
library's table*).

The connection settings that matter on SQLite: `journal_mode=WAL` (a reader is not blocked by a
writer), a **busy timeout** (the consumer's own setting — the engine never sets one), and an
auto-commit `DataSource` (the engine's own writes are committed by the auto-commit, see section 3).

### 2.2 One file, two `DataSource`s — what that is and what it is not

```kotlin
val appDataSource = createSqliteDataSource(databaseFile)
val schedulerDataSource = createSqliteDataSource(databaseFile)
```

| Question | Answer (measured) |
| --- | --- |
| one connection pool? | **no** — two `DataSource`s are two pools; every `getConnection()` opens its own connection to the file |
| can they return the same JDBC `Connection`? | **no** — a connection belongs to one `DataSource` |
| do they share a transaction context? | **no** — a transaction is a property of a connection |
| can a transaction of one `DataSource` include SQL of the other? | **no** — the second connection is a second transaction of the same file |
| what happens on `BEGIN` / `COMMIT` / `ROLLBACK`? | they affect the connection they were issued on, and nothing else |
| which locks appear? | the file's write lock (one writer at a time); the readers are not blocked in WAL mode |
| `SQLITE_BUSY` / `SQLITE_LOCKED`? | `SQLITE_BUSY` for a **second writer** while the first one holds the write lock; the answer arrives after the busy timeout of the consumer's `DataSource` |

The measured proof is the scenario *two `DataSource`s on one file have a transaction each*: the
engine's write through the second `DataSource` is committed by its own connection while the first
`DataSource` holds an open transaction, and the rollback of the first one discards only its own
write. The same file, two transactions.

**One file is admissible. One transaction across two `DataSource`s is not.** The three things that
are easy to confuse — one physical file, one `DataSource`, one JDBC connection — are three
different things, and only the third one can carry a transaction.

## 3. Research 3 — a real shared SQLite transaction

### 3.1 The path of a transaction through the engine

```
SchedulerClient.schedule(TaskInstance, Instant)                    SchedulerClient.java:466
  └─ scheduleIfNotExists(...)                                      SchedulerClient.java:473
       └─ TaskRepository.createIfNotExists(ScheduledTaskInstance)    SchedulerClient.java:474
            └─ JdbcTaskRepository.createIfNotExists(...)            jdbc/JdbcTaskRepository.java
                 └─ JdbcRunner.execute(...)                        jdbc/JdbcRunner.java
                      ├─ connectionSupplier.getConnection()         JdbcRunner.java:229-231
                      ├─ the statement                             JdbcRunner.java:141-164
                      ├─ commitIfNecessary(connection)             JdbcRunner.java:167-175
                      ├─ rollbackIfNecessary(connection, e)        JdbcRunner.java:177-188 (only on a RuntimeException)
                      └─ nonThrowingClose(connection)              JdbcRunner.java:243-245 (unless the supplier says: externally managed)

SchedulerClient.cancel(TaskInstanceId)                            SchedulerClient.java:625
  └─ TaskRepository.removeIfNotPicked(...)                         → the row is removed with the picked-guard
SchedulerClient.reschedule(TaskInstanceId, Instant)               SchedulerClient.java:614
  └─ TaskRepository.rescheduleIfNotPicked(...)                    → the row is moved with the picked-guard
```

The claim of the `fetch` polling strategy:

```
FetchCandidates.getDue(...)                                      FetchCandidates.java:87
  └─ TaskRepository.getDue(now, limit)                           → a plain SELECT on the engine's own connection
FetchCandidates.pick(candidate, now)                              FetchCandidates.java:155
  └─ TaskRepository.pick(execution, timePicked)                  jdbc/JdbcTaskRepository.java:614-652
       └─ the optimistic, version-guarded UPDATE:
            update scheduled_tasks set picked = ?, picked_by = ?, last_heartbeat = ?,
                   version = version + 1
             where picked = ? and task_name = ? and task_instance = ? and version = ?
ExecutePicked → ExecutionOperations                               → the heartbeat, the completion, the retry
```

The four rules of the transaction handling of the pinned version (`jdbc/JdbcRunner.java`):

| Rule | Where | What it means |
| --- | --- | --- |
| every statement borrows **and closes** a connection | `:226-247` | the connection is closed in the `finally`, unless the supplier reports `isExternallyManagedConnection()` |
| the supplier of the builder is **not** externally managed | `jdbc/DataSourceConnectionSupplier.java:39-42` returns `false` | the engine always closes what it borrows |
| with `autoCommit = true` the engine commits nothing | `:190-216` (`shouldManageTransaction`) | the statement is auto-committed by the driver |
| with `autoCommit = false` and `commitWhenAutocommitDisabled = false` the engine **neither commits nor rolls back** | `:190-216` | *when auto-commit is disabled, we assume the transaction is externally managed* — the door into a shared transaction |

The engine's **own** repository is built with `commitWhenAutocommitDisabled = true`
(`SchedulerBuilder.java:285-295`), the **client's** repository with the builder's option (default
`false`, `:77`, `:296-306`). So the claim, the heartbeat, the completion and the release of a dead
execution are always their own committed transaction, on the engine's threads — whatever the caller
does.

The documentation of the pinned version states the same thing (`README.md:598`): *The methods on
`SchedulerClient` (`schedule`, `cancel`, `reschedule`) will run using a new `Connection` from the
`DataSource` provided. To have the action be a part of a transaction, it must be taken care of by
the `DataSource` provided, for example using something like Spring's
`TransactionAwareDataSourceProxy`.* Spring's proxy is **not** part of db-scheduler; it is an example
of an external mechanism that re-uses the transaction-bound connection.

### 3.2 The experiments

All the scenarios are in `SharedDatabaseExperimentTest` and `SharedTransactionExperimentTest`, and
they assert on the **real rows** of the database, read through an independent connection — never on
a mock of `commit()` or `rollback()`. None of them sleeps to order its events: the moments that
have to be observed are observed through latches.

#### A. One connection, two writes, one commit

The caller's transaction writes the metadata and the engine's write goes to the **same** connection —
which is only possible through a transaction-aware `DataSource` (a wrapper that hands the ambient
transaction of the calling thread to the engine and neutralises the `close()` the engine performs
after every statement).

```kotlin
connection.autoCommit = false
insertMetadata(connection, w-1)          // the library's own write
engine.scheduleIfNotExists(instance, due) // the engine's write, on the ambient connection
connection.commit()
```

**Measured:** before the commit an independent connection sees **neither** row; after the commit it
sees **both**. The rollback variant discards **both**. The engine neither commits nor rolls back
the borrowed transaction, and the ambient connection is **not** closed by the engine.

#### B. Two `DataSource`s, one file

**Measured:** the engine's write through the second `DataSource` is committed by its own connection
while the first `DataSource` holds an open transaction; the rollback of the first one discards only
its own write. And while the first `DataSource` holds the **write** lock of the file, the engine's
write fails with `SQLITE_BUSY` — it does not join the caller's transaction, it waits for the busy
timeout and then fails. The file is shared; the transaction is not.

#### C. The transaction-aware `DataSource`

| Property | Measured |
| --- | --- |
| the same connection object is handed to the engine | **yes** — the wrapper records the identity of the borrowed connections, and every borrow is the ambient connection |
| a premature commit | **no** — an independent connection sees neither row before the caller's commit |
| an internal rollback | **no** — the caller's transaction is still alive after the engine's write |
| the external connection is closed | **no** — the wrapper neutralises the `close()`; without the neutralisation the engine's own write fails with *database connection closed* and the caller's transaction dies with it |
| the lifecycle of the prepared statements | **intact** — every statement the engine prepared was closed again |
| the visibility inside and outside the transaction | inside: both rows; outside: none, until the caller commits |
| after the external commit / rollback | both rows / no row |

#### D. An error between the two writes

**Measured:** the metadata is written, the engine's registration succeeds, the library's own work
fails, the caller rolls back — and **both** tables are empty afterwards, read through an independent
connection. The error is not the interesting part; the rollback of **both** writes is.

### 3.3 The matrix of the experiments

| # | Scenario | Expected | Measured | Where |
| --- | --- | --- | --- | --- |
| 1 | one connection, two writes, **commit** | both rows are present | **both rows are present** | `SharedDatabaseExperimentTest` |
| 2 | one connection, two writes, **rollback** | both rows are absent | **both rows are absent** | `SharedDatabaseExperimentTest` |
| 3 | two `DataSource`s, one file, independent connections | no common transaction without a proof | **no common transaction**: the engine's write is committed on its own | `SharedDatabaseExperimentTest` |
| 4 | transaction-aware `DataSource`, one transaction-bound connection | the real atomicity | **the real atomicity**: neither row before the commit, both after it | `SharedDatabaseExperimentTest`, `SharedTransactionExperimentTest` |
| 5 | the engine closes the borrowed connection | the external transaction stays usable | **it does not** — without a wrapper that neutralises the `close()`, the engine's write fails and the transaction dies | `SharedTransactionExperimentTest` |
| 6 | an error after the registration | both writes are rolled back | **both writes are rolled back** | `SharedDatabaseExperimentTest` |
| 7 | the repeated registration | the idempotency is kept | **one row** after two registrations of the same instance | `SharedDatabaseExperimentTest` |
| 8 | a claim and a registration in parallel | the locks and the retries are recorded | **the claim waits for the write lock** and fails with `SQLITE_BUSY` when the timeout expires; the registration fails the same way and succeeds after the lock is released | `SharedDatabaseExperimentTest`, `SharedTransactionExperimentTest` |
| 9 | the busy timeout | the real behaviour under the contention | **the timeout of the consumer's `DataSource` decides**; the engine retries on a later poll — the work item is delayed, never lost | `SharedTransactionExperimentTest` |
| 10 | a Room transaction + a JDBC scheduler | the compatibility on the target platform | **not compatible** — see section 4 | `RoomJdbcIsolationTest` |

No scenario of the matrix depends on a fixed `sleep`, on a random timeout, on the order of the
tests, on a leaked connection or on a leftover SQLite file: every scenario owns a fresh directory
(`SpikeSupport.freshDir`) and observes the event it waits for.

### 3.4 The side operations of the engine

| Operation | The connection it uses | Can it join an external transaction? | Why |
| --- | --- | --- | --- |
| registration (`schedule`, `scheduleIfNotExists`, `scheduleBatch`) | a connection of the `DataSource`, per statement | **yes, but only through a wrapper of the consumer's own** | `JdbcRunner#withConnection` closes the connection and the transaction handling follows `shouldManageTransaction`; the client's repository is built with `commitWhenAutocommitDisabled = false` |
| cancellation (`cancel`) | the same | the same | `removeIfNotPicked` is an ordinary repository call |
| reschedule (`reschedule`) | the same | the same | `rescheduleIfNotPicked` is an ordinary repository call |
| **claim** (`pick`) | **the engine's own connection, on the engine's thread** | **no** | the scheduler's repository is built with `commitWhenAutocommitDisabled = true` (`SchedulerBuilder.java:285-295`) — it always commits its own transaction |
| **heartbeat** | the engine's own connection | **no** | the same repository, the same rule |
| **completion** (the removal of the row) | the engine's own connection | **no** | the same repository, the same rule |
| **retry** (the reschedule of a failed execution) | the engine's own connection | **no** | the same repository, the same rule |
| **the release of a dead execution** | the engine's own connection | **no** | the same repository, the same rule |

So even a **perfect** shared transaction would cover the registration and nothing else. The five
engine-driven operations — the ones that carry the ambiguous outcomes — would stay outside it. No
design can put them into a caller's transaction, and the experiment of section 3.2 proves it for
the registration.

## 4. Room and JDBC — a separate conclusion

The durable backend of this library is **pure JDBC**: the consumer supplies the `DataSource` and the
JDBC driver (`kmpworker-jvm-durable/build.gradle.kts` — the SQLite driver is a *test* convenience
there). The **target application** (`gazon1/sing`) stores its own data with **Room 3.0.3** on top of
the AndroidX SQLite driver — the native (JNI) SQLite, on Android and on the JVM alike. The question
is therefore not *JDBC against JDBC* but *the application's Room database against the durable
backend's tables*.

The measured facts (`RoomJdbcIsolationTest`):

| Question | Answer |
| --- | --- |
| can one get the same underlying SQLite connection from Room and from db-scheduler? | **no** — Room's connection pool hands out `androidx.sqlite.SQLiteConnection`, the engine a `java.sql.Connection`; they are different objects of different libraries |
| is there a public, supported API for it? | **no** — the scan of the public methods of `androidx.sqlite` and `androidx.room3` finds **no** method that returns a `java.sql.Connection` (the assertion of the experiment) |
| can the SQL of db-scheduler run inside a Room transaction? | **no** — not without an internal API, a reflection or a fork |
| what are the differences between Android and the JVM? | none that matter here: the target application uses the **bundled native** driver on both platforms, not `org.xerial:sqlite-jdbc`; the durable backend needs a JDBC driver, which the JVM offers and Android does not ship |
| what happens when both stacks write the **same file**? | the file is genuinely shared (the rows of one side are visible to the other after the commit) — but the transactions are not, and the two stacks do not even exclude each other: while the JDBC side holds the write lock of the file, the **Room side succeeds** in writing, while a **second JDBC connection** is refused with a busy database; afterwards the commit of the JDBC side fails with `[SQLITE_PROTOCOL] NOT USED. Database lock protocol error (locking protocol)` |

The last row is the important one: the two stacks are two copies of SQLite (3.55.0 of the JDBC
driver against 3.50.1 of the native library) in **one process**, and they do not share their lock
bookkeeping. Sharing one file between the application's Room database and the durable backend is
therefore not a convenience — it is a hazard, and it is measured as one.

**Conclusion.** The result of the JDBC + JDBC experiment does **not** generalise to the Android /
Room integration. The JDBC + JDBC result is valid for the durable backend itself (the library's own
tables and the engine's table are both written over JDBC, in one process, with one SQLite library) —
and there it is a **technical possibility**, not a supported contract of the engine.
and there it is a **technical possibility**, not a supported contract of the engine.

## 5. The comparison of the variants

| Dimension | **A. One database, one shared transaction** | **B. One database, independent transactions, reconciliation** | **C. Two physical databases, reconciliation** |
| --- | --- | --- | --- |
| correctness | the registration would be atomic — but only through a wrapper the library has to write and maintain; the engine-driven operations stay outside | the registration of the library is atomic **without the engine** (the adapter writes the row with its own guarded SQL, ADR-004 step 3); the engine-driven writes are reconciled | as B, with an extra failure domain: a crash between two files leaves **two** gaps instead of one |
| complexity of the implementation | the wrapper (the ambient connection, the neutralised `close()`, the thread binding) plus the reconciliation that still covers the engine-driven writes | the reconciliation only | the reconciliation plus two files to provision, two schema versions to keep, two backups to restore |
| the publicness of the used API | none — the wrapper is not an API of the engine and depends on the connection lifecycle of the pinned version | **full** — the adapter writes the engine's table with its own SQL; no engine type in a public signature | full |
| the cost of the maintenance | every engine upgrade has to re-validate the wrapper (the `close()` after every statement, the *externally managed* reading) | every engine upgrade has to re-validate the guarded statements (the `version` and the `picked` guard) | as B, plus the coordination of two files |
| Android / JVM portability | **poor** — the Room stack cannot join a JDBC transaction at all, and the two stacks on one file interfere (section 4) | good for the backend (pure JDBC); the application's Room database stays a **separate** file | good, but for no gain |
| the behaviour on a crash | as good as B for the engine-driven operations, and one window less for the registration — which ADR-004 already closes without the engine | every window has a deterministic outcome (the matrix of ADR-004) | as B, with two gaps to reconcile |
| the dependency on the internal APIs of the engine | **high** — the wrapper lives on the connection lifecycle of the pinned version | low — only the column semantics of the engine's table | low |
| the risk of the SQLite locks | the same in A and B: one writer at a time, the busy timeout of the consumer decides, the work item is delayed and never lost | as A | as A, plus a second file that has to be locked independently |

## 6. The recommendation

**Variant B — one physical database, independent transactions, reconciliation — and the decision of
ADR-004 stands.**

The reasons, in the order of their weight:

1. **The goal of variant A is already reached without the engine.** The registration of the library
   is one transaction and one commit when the adapter writes the scheduler's row with its **own**
   version-guarded SQL (ADR-004, step 3). The shared transaction with the engine's client API
   would buy exactly that — and it would buy it through a wrapper that is not an API.
2. **Variant A has no supported path.** The `DataSource` is the only injection point of the pinned
   engine; the wrapper has to neutralise the `close()` the engine performs after every statement,
   which is a behaviour of the pinned version and not a contract of the library (sections 1 and 3).
3. **Variant A covers only the registration.** The claim, the heartbeat, the completion, the retry
   and the release of a dead execution stay in their own committed transactions — the operations
   that carry the ambiguous outcomes (section 3.4).
4. **Variant A does not survive the platform change.** On the target platform the application's own
   data lives in Room, on a native SQLite: a Room transaction and a JDBC transaction are two
   transactions, and the two stacks on one file do not exclude each other (section 4). A model whose
   atomicity depends on a shared transaction cannot be carried to a platform where the shared
   transaction does not exist.
5. **Variant C buys nothing.** One file is admissible (section 2.1) and it is the case today: the
   tables of the library and the table of the engine live in the same file. A second file would add
   a second failure domain and a second schema version without removing a single window.

What the research **adds** to ADR-004 (it does not overturn it):

- the durable backend must keep its tables in a file that **only one SQLite library** touches. The
  application's Room database must stay a **separate** file — sharing one file with the native
  SQLite of Room is measured to be unsafe (section 4);
- the engine's client API must not be used for the writes the library owns — ADR-004 already
  decides this, and this research confirms the decision with the sources of the pinned version;
- a **custom `TaskRepository` is not an option** in the pinned version: the interface is public, the
  injection is not (section 1). The engine's table is owned by the adapter's own SQL, and the
  adapter has to re-validate that SQL on every engine upgrade — which is a cost ADR-004 already
  names.

## 7. What has to change in ADR-004 and in issue #77

The result does **not** overturn the architecture, so the decision, the matrix of the cross-store
operations, the guarantees and the implementation breakdown stay as they are. The following
additions are the ones the research justifies:

| Where | What | Why |
| --- | --- | --- |
| ADR-004, *The limitations* | a limitation: **one SQLite library per file** — the file of the durable backend must not be shared with a Room database of the application | measured: two copies of SQLite in one process do not share their lock bookkeeping (section 4) |
| ADR-004, *The evidence* | the link to this research and to the two new experiments | the evidence of the ADR has to be reproducible, and the new scenarios are part of it |
| ADR-004, *The alternatives*, row A | the verdict of the research: **rejected**, with the additional reason that the shared transaction does not exist on the target platform | the reason of the rejection was *no public API*; now it is also *not portable to Room* |
| ADR-004, *The decision*, point 6 | the confirmation that the engine's client API is not used for the writes the library owns — with the reason that a custom `TaskRepository` is not injectable either | the decision was already there; the research proves that the alternative (an own repository) is not available |
| issue [#77](https://github.com/gazon1/kmpworkmanager/issues/77) | a task: **the file of the durable backend is documented as exclusive** — the consumer is told that the application's Room database must not be pointed at the same file | the hazard is only avoidable if it is documented |
| issue [#77](https://github.com/gazon1/kmpworkmanager/issues/77) | a task: the conformance suite gets the two new scenarios — the registration in one transaction of the adapter's own SQL, and the *one SQLite library per file* rule | the guarantees of ADR-004 have to be proven, not asserted |

Nothing else changes: no table, no column, no payload version, no public API, no dependency of the
published artifacts. The new dependencies (`androidx.room3:room3-runtime-jvm` and
`androidx.sqlite:sqlite-bundled-jvm`) are **test-only dependencies of the spike module**, which is
not published.

## 8. The references

All the sources are the ones of the pinned version, tag `v17.3.0` =
`f0fea75130189c4bf192e291a5783a29fee3f521`.

| What | Where |
| --- | --- |
| the interface of the persistence | `db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/TaskRepository.java:28-126` |
| the builder of the engine | `db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/SchedulerBuilder.java:274-385` (the repositories at `:285-295` and `:296-306`) |
| the client | `db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/SchedulerClient.java:424-444` (the repository at `:431-441`), `:447` (the package-private implementation), `:466-486`, `:614`, `:625` |
| the transaction handling | `db-scheduler/src/main/java/com/github/kagkarlsson/jdbc/JdbcRunner.java:167-216`, `:226-247` |
| the connection supplier | `db-scheduler/src/main/java/com/github/kagkarlsson/jdbc/DataSourceConnectionSupplier.java:24-42`, `ConnectionSupplier.java:19-25` |
| the claim | `db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/JdbcTaskRepository.java:614-652` |
| the dialect of SQLite | `db-scheduler/src/main/java/com/github/kagkarlsson/scheduler/jdbc/SqliteJdbcCustomization.java:18-33`, `DefaultJdbcCustomization.java:93` |
| the schema of SQLite | `db-scheduler/src/test/resources/sqlite_tables.sql` |
| the documentation of the transactions | `README.md:598` (the `SchedulerClient` methods use a new connection; the `DataSource` has to take care of the transaction), `README.md:237` (the visibility gotcha) |
| the experiments | `spikes/db-scheduler-spike/src/test/kotlin/dev/brewkits/kmpworkmanager/spike/dbscheduler/SharedTransactionExperimentTest.kt`, `SharedDatabaseExperimentTest.kt`, `RoomJdbcIsolationTest.kt`, `TransactionSupport.kt` |

## 9. The uncertainty that is left

- The measurement of the two SQLite stacks (section 4) was made with the versions of the target
  platform on one Linux machine. The **mechanism** — two copies of SQLite in one process that do
  not share their lock bookkeeping — is a well-known property of SQLite, but the measurement itself
  is the evidence, and it is the evidence that is bound by a version.
- The wrapper of section 3.2 was written against the pinned version. It is a **technical
  possibility**, not a supported contract of the engine — and the recommendation does not depend on
  it.
- The completeness of the API table of section 1.1 is the completeness of the **public** surface of
  the pinned version. An internal API that is not public was not counted as an extension point — by
  definition.
