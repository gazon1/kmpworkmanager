# KMP WorkManager Room Durable Backend

A cross-platform **Room-backed durable scheduler engine and backend** for the KMP WorkManager
backend SPI, supporting **Android and JVM Desktop** from one shared Kotlin/coroutines
implementation and one schema/migration definition.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-room-durable:<version>")
    // The caller supplies the RoomDatabase driver of the target:
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
}
```

## Usage

```kotlin
val database = /* caller-owned RoomDatabase; caller closes and migrates it */
val backend = RoomDurableBackend(database, RoomDurableConfig())
val runtime = BackendRuntime.create(backend = backend, workerFactory = myWorkerFactory)
```

The JVM artifact `kmpworkmanager-jvm-durable` exposes the same engine through
`DurableJvmBackend(database, config)`.

## Design

- **Room is persistence, not the scheduler.** The engine owns due ordering, atomic claim,
  owner+version fencing, lease/heartbeat, absolute retry deadlines, startup recovery, the
  single-owner lease and guarded transitions. Room owns durable state, transactions, schema
  versioning and migrations.
- **KMP owns portable work semantics**: identity, `KEEP`/`REPLACE`/`UPDATE`, `runNow`,
  `QUEUE_ONE_FOLLOW_UP`, retry/backoff policy, chains/checkpoints, tags/deadlines, query and
  history.
- **One transaction per transition.** Registration commits the scheduler row and metadata
  together; claim is one guarded write plus the metadata transition and execution record;
  heartbeat/completion/reschedule/cancel are fenced by owner + version.
- **Detached claims.** No Room connection or transaction is held while a worker runs.
- **Single owner per database.** A second live engine is refused; a crashed owner is replaced
  after the owner lease expires. First release is single-process; no multi-process guarantee.
- **At-least-once, never exactly-once.** Idempotent interrupted work is replayed; non-idempotent
  ambiguous work becomes `INTERRUPTED` and stays visible.
- **Schema version 4** (`kmp_work_schema`) with ordered additive migrations v1→v4, including
  adoption of the shipped db-scheduler `scheduled_tasks` (`kmp-work` rows only; foreign rows
  and the legacy table untouched). Missing/unknown schema fails closed. The engine adds the
  columns of the current metadata shape on every start, so a database of an earlier build
  gains them without losing a row.
- **One run-now contract.** A request during a running *immediate* execution - the one a run-now
  request started - is coalesced into that execution; a request during a running *scheduled*
  execution reserves the one follow-up of the task. The metadata records which kind of
  execution is current, so the decision survives a restart.
- **Destructive Room migration contract**: `fallbackToDestructiveMigration()` with the default
  `dropAllTables = true` wipes scheduler work and is prohibited; `dropAllTables = false`
  preserves scheduler tables.

## Tests

```bash
./gradlew :kmpworker-room-durable:check
```

The module runs the shared backend conformance suite on both JVM Desktop and Android
(Robolectric + `AndroidSQLiteDriver`), engine fencing/concurrency tests, schema/migration and
interrupted-migration tests, real `SIGKILL` child-JVM crash tests, and Android runtime
integration tests. See `src/jvmTest` and `src/androidUnitTest` and the reports under
`docs/decisions/2026-12-25-room-*.md`.
