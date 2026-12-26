package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.useReaderConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.durable.room.testing.TestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.TestNote
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabaseV2
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabaseV2DestructiveAllTables
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import kotlinx.coroutines.CompletableDeferred
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Target-specific Android runtime tests (issue #88): Room database creation, DAO/transaction
 * execution, schema migration, close/reopen, durable recovery and lifecycle on the Android
 * runtime (Robolectric + AndroidSQLiteDriver).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidRoomDurableIntegrationTest {

    private fun open(name: String): TestDatabase =
        reopenTestDatabase(newTestDatabasePath(name), AndroidSQLiteDriver())

    private suspend fun metaState(db: TestDatabase, id: String): DurableWorkState? =
        db.useReaderConnection { SchedulerStore.metaRow(it, id)?.state }

    @Test
    fun `DAO and scheduler tables share one Room transaction and survive close and reopen`() =
        runBlockingCompat {
            val path = newTestDatabasePath("android-dao")
            val db = reopenTestDatabase(path, AndroidSQLiteDriver())
            try {
                db.noteDao().put(TestNote("n1", "hello"))
                assertEquals("hello", db.noteDao().find("n1")?.body)
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db))

                // A scheduler write and a DAO write roll back together in one Room transaction.
                val failed = runCatching {
                    db.schedulerWrite { connection ->
                        SchedulerStore.upsertMetadata(
                            connection,
                            DurableWorkPayload(
                                workId = "tx",
                                workerKey = "worker",
                                trigger = DurableTrigger.OneTime(0),
                                createdAtEpochMillis = 1L,
                                updatedAtEpochMillis = 1L
                            ),
                            DurableWorkState.ENQUEUED
                        )
                        db.noteDao().put(TestNote("n2", "rolled-back"))
                        error("injected failure")
                    }
                }
                assertTrue(failed.isFailure)
                assertNull(db.schedulerWrite { SchedulerStore.metaRow(it, "tx") })
                assertNull(db.noteDao().find("n2"), "the DAO write rolled back with the scheduler write")

                db.noteDao().put(TestNote("n3", "committed"))
                assertEquals("committed", db.noteDao().find("n3")?.body)
            } finally {
                db.close()
            }

            val reopened = reopenTestDatabase(path, AndroidSQLiteDriver())
            try {
                assertEquals("hello", reopened.noteDao().find("n1")?.body)
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.inspect(reopened).version)
            } finally {
                reopened.close()
            }
        }

    @Test
    fun `work survives a backend restart and a RoomDatabase close and reopen on Android`() =
        runBlockingCompat {
            val path = newTestDatabasePath("android-restart")
            val clock = MutableClock(1_000_000L)
            val firstDb = reopenTestDatabase(path, AndroidSQLiteDriver())
            val firstHost = RecordingHost()
            val firstBackend = RoomDurableBackend(firstDb, fastConfig(clock, pollingIntervalMs = 60_000L))
            firstBackend.start(backendContext(firstHost))
            firstBackend.enqueue(oneTime("android-persist", delayMillis = 30_000)).receipt()
            firstBackend.close()
            firstDb.noteDao().put(TestNote("alive", "yes"))
            assertEquals("yes", firstDb.noteDao().find("alive")?.body)
            firstDb.close()

            clock.advance(30_000L)
            val reopened = reopenTestDatabase(path, AndroidSQLiteDriver())
            val secondHost = RecordingHost()
            val secondBackend = RoomDurableBackend(reopened, fastConfig(clock))
            secondBackend.start(backendContext(secondHost))
            try {
                awaitCondition(description = "the persisted work to run on Android after reopen") {
                    secondHost.countOf("android-persist") == 1
                }
                awaitCondition(description = "the work to succeed") {
                    metaState(reopened, "android-persist") == DurableWorkState.SUCCEEDED
                }
            } finally {
                secondBackend.close()
                reopened.close()
            }
        }

    @Test
    fun `an expired claim is recovered on Android and a live second owner is refused`() =
        runBlockingCompat {
            val path = newTestDatabasePath("android-recovery")
            val clock = MutableClock(1_000_000L)
            val db = reopenTestDatabase(path, AndroidSQLiteDriver())
            val engine1 = RoomSchedulerEngine(
                db, clock, ownerId = "owner-1", leaseDurationMs = 1_000L, ownerLeaseDurationMs = 2_000L
            )
            engine1.initializeSchema(SchedulerSchema.LEGACY_SCHEDULER_TABLE, clock.now)
            engine1.acquireOwner(clock.now)
            val idem = DurableWorkPayload(
                workId = "idem", workerKey = "worker", isIdempotent = true,
                trigger = DurableTrigger.OneTime(0), createdAtEpochMillis = clock.now, updatedAtEpochMillis = clock.now
            )
            val nonIdem = idem.copy(workId = "non-idem", isIdempotent = false)
            engine1.register(idem, DurablePayloadCodec.encode(idem), clock.now, ExistingPolicy.REPLACE, clock.now)
            engine1.register(nonIdem, DurablePayloadCodec.encode(nonIdem), clock.now, ExistingPolicy.REPLACE, clock.now)
            val claim1 = assertNotNull(engine1.claimNext(clock.now, 1_000L).claim)
            val claim2 = assertNotNull(engine1.claimNext(clock.now, 1_000L).claim)
            assertEquals(setOf("idem", "non-idem"), setOf(claim1.workId, claim2.workId))

            // A second live owner over a second RoomDatabase instance on the same file is refused.
            val db2 = reopenTestDatabase(path, AndroidSQLiteDriver())
            try {
                val engine2 = RoomSchedulerEngine(db2, clock, ownerId = "owner-2")
                assertFailsWith<DurableOwnershipException> { engine2.acquireOwner(clock.now) }

                clock.advance(2_500L)
                engine2.acquireOwner(clock.now)
                val expired = engine2.expiredClaims(clock.now)
                assertEquals(2, expired.size)
                for (item in expired) {
                    val decoded = item as ExpiredClaim.Decoded
                    val replayable = decoded.claim.payload.isIdempotent
                    engine2.withClaim(decoded.claim, clock.now) {
                        if (replayable) {
                            updateMeta(
                                state = DurableWorkState.ENQUEUED,
                                attempt = 1,
                                finishedAt = clock.now,
                                currentExecutionId = null,
                                setCurrentExecutionId = true,
                                currentIsFollowUp = false,
                                setRunningStepIndex = true,
                                runningStepIndex = null
                            )
                            rescheduleTask(SchedulerNext.Schedule(clock.now))
                        } else {
                            updateMeta(
                                state = DurableWorkState.INTERRUPTED,
                                unresolvedReason = "interrupted on android",
                                finishedAt = clock.now,
                                currentExecutionId = null,
                                setCurrentExecutionId = true,
                                currentIsFollowUp = false,
                                setRunningStepIndex = true,
                                runningStepIndex = null
                            )
                            deleteTask()
                        }
                        finishExecution(ExecutionDbStatus.FAILED, "interrupted", null, clock.now)
                    }
                }
                assertEquals(DurableWorkState.ENQUEUED, metaState(db2, "idem"))
                assertEquals(DurableWorkState.INTERRUPTED, metaState(db2, "non-idem"))
                // The stale owner is fenced.
                assertTrue(!engine1.heartbeat(claim1, clock.now, 1_000L))
            } finally {
                db2.close()
            }
            engine1.close()
            db.close()
        }

    @Test
    fun `the Android backend refuses a second live owner and fences the stale engine`() =
        runBlockingCompat {
            val path = newTestDatabasePath("android-owner")
            val clock = MutableClock(1_000_000L)
            val db1 = reopenTestDatabase(path, AndroidSQLiteDriver())
            val host1 = RecordingHost()
            val quiet = fastConfig(clock, pollingIntervalMs = 60_000L, ownerLeaseDurationMs = 2_000L)
            val backend1 = RoomDurableBackend(db1, quiet)
            backend1.start(backendContext(host1))
            val db2 = reopenTestDatabase(path, AndroidSQLiteDriver())
            try {
                backend1.enqueue(oneTime("owned", delayMillis = 40_000)).receipt()
                val refused = RoomDurableBackend(db2, fastConfig(clock, ownerLeaseDurationMs = 2_000L))
                assertFailsWith<DurableOwnershipException> { refused.start(backendContext(RecordingHost())) }

                clock.advance(2_001L)
                val host2 = RecordingHost()
                val backend2 = RoomDurableBackend(db2, fastConfig(clock, ownerLeaseDurationMs = 2_000L))
                backend2.start(backendContext(host2))
                val stale = backend1.enqueue(oneTime("stale-op"))
                assertIs<BackendResult.Rejected>(stale)
                assertEquals(RejectionReason.BACKEND_NOT_READY, stale.reason)

                clock.advance(40_000L)
                awaitCondition(description = "the new owner to run the work on Android") {
                    host2.countOf("owned") == 1
                }
                backend2.close()
            } finally {
                backend1.close()
                db2.close()
                db1.close()
            }
        }

    @Test
    fun `a Room migration on Android preserves scheduler tables and rows`(): Unit = runBlockingCompat {
        val path = newTestDatabasePath("android-room-migration")
        val v1 = reopenTestDatabase(path, AndroidSQLiteDriver())
        v1.noteDao().put(TestNote("n1", "before"))
        SchedulerSchema.initialize(v1, nowMillis = 1_000L)
        val engine = RoomSchedulerEngine(v1, MutableClock(1_000L), ownerId = "owner")
        engine.acquireOwner(1_000L)
        val payload = DurableWorkPayload(
            workId = "migrated", workerKey = "worker", trigger = DurableTrigger.OneTime(0),
            createdAtEpochMillis = 1_000L, updatedAtEpochMillis = 1_000L
        )
        engine.register(payload, DurablePayloadCodec.encode(payload), 5_000L, ExistingPolicy.REPLACE, 1_000L)
        v1.close()

        val v2 = openTestDatabaseV2(path, AndroidSQLiteDriver())
        try {
            assertEquals("before", v2.noteDao().find("n1")?.body)
            assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.inspect(v2).version)
            assertNotNull(v2.schedulerWrite { SchedulerStore.taskRow(it, "migrated") })
            val expected = assertNotNull(v2.schedulerWrite { SchedulerStore.metaRow(it, "migrated") })
            assertEquals(DurableWorkState.ENQUEUED, expected.state)
        } finally {
            v2.close()
        }
    }

    @Test
    fun `destructive migration policies behave the same on Android`(): Unit = runBlockingCompat {
        val safePath = newTestDatabasePath("android-destructive-safe")
        val v1 = reopenTestDatabase(safePath, AndroidSQLiteDriver())
        SchedulerSchema.initialize(v1, nowMillis = 1_000L)
        val engine = RoomSchedulerEngine(v1, MutableClock(1_000L), ownerId = "owner")
        engine.acquireOwner(1_000L)
        val payload = DurableWorkPayload(
            workId = "kept", workerKey = "worker", trigger = DurableTrigger.OneTime(0),
            createdAtEpochMillis = 1_000L, updatedAtEpochMillis = 1_000L
        )
        engine.register(payload, DurablePayloadCodec.encode(payload), 5_000L, ExistingPolicy.REPLACE, 1_000L)
        v1.close()

        val safe = openTestDatabaseV2(safePath, AndroidSQLiteDriver(), migrate = false)
        try {
            assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.inspect(safe).version)
            assertNotNull(safe.schedulerWrite { SchedulerStore.taskRow(it, "kept") })
        } finally {
            safe.close()
        }

        val unsafePath = newTestDatabasePath("android-destructive-unsafe")
        val unsafeV1 = reopenTestDatabase(unsafePath, AndroidSQLiteDriver())
        SchedulerSchema.initialize(unsafeV1, nowMillis = 1_000L)
        val unsafeEngine = RoomSchedulerEngine(unsafeV1, MutableClock(1_000L), ownerId = "owner")
        unsafeEngine.acquireOwner(1_000L)
        unsafeEngine.register(payload, DurablePayloadCodec.encode(payload), 5_000L, ExistingPolicy.REPLACE, 1_000L)
        unsafeV1.close()

        val unsafe = openTestDatabaseV2DestructiveAllTables(unsafePath, AndroidSQLiteDriver())
        try {
            assertEquals(0, SchedulerSchema.inspect(unsafe).version)
            assertTrue(SchedulerSchema.inspect(unsafe).schedulerTables.isEmpty())
        } finally {
            unsafe.close()
        }
    }

    @Test
    fun `a legacy db-scheduler database migrates and runs its work on Android`(): Unit = runBlockingCompat {
        val path = newTestDatabasePath("android-legacy")
        val now = 1_000_000L
        val clock = MutableClock(now)
        val db = reopenTestDatabase(path, AndroidSQLiteDriver())
        db.schedulerWrite { connection ->
            connection.execSql(LEGACY_DDL)
            connection.execSql(SchedulerSchema.metaDdlV1())
            connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN next_attempt_at integer")
            connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_remaining integer not null default 0")
            connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_occurrence integer not null default 0")
            connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN chain_output text")
            connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN running_step_index integer")
            connection.execSql(SchedulerSchema.tagDdl())
            connection.execSql(SchedulerSchema.quarantineDdl())
            connection.execSql(SchedulerSchema.schemaDdl())
            connection.execSql("INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 3)")
            val payload = DurableWorkPayload(
                workId = "legacy-android", workerKey = "worker", inputJson = "from-legacy",
                trigger = DurableTrigger.OneTime(0), createdAtEpochMillis = now, updatedAtEpochMillis = now
            )
            connection.updateCount(
                "INSERT INTO ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} " +
                    "(task_name, task_instance, task_data, execution_time, picked, version) VALUES (?, ?, ?, ?, ?, ?)",
                SchedulerSchema.LEGACY_WORK_TASK, "legacy-android",
                DurablePayloadCodec.encode(payload).encodeToByteArray(), now - 1_000, 0, 1
            )
            connection.updateCount(
                "INSERT INTO ${SchedulerSchema.META_TABLE} " +
                    "(work_id, worker_key, payload_version, state, attempt, is_idempotent, created_at, updated_at) " +
                    "VALUES ('legacy-android', 'worker', 1, 'ENQUEUED', 0, 1, ?, ?)",
                now, now
            )
        }
        val host = RecordingHost()
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            awaitCondition(description = "the migrated legacy work to run on Android") {
                host.countOf("legacy-android") == 1
            }
            assertEquals("from-legacy", host.requests.single().inputJson)
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `storage failure and close semantics on Android`(): Unit = runBlockingCompat {
        val dbf = open("android-storage-failure")
        val backend = RoomDurableBackend(dbf, fastConfig(MutableClock(1_000_000L)))
        backend.start(backendContext(RecordingHost()))
        try {
            dbf.noteDao().put(TestNote("n", "ok"))
            assertEquals("ok", dbf.noteDao().find("n")?.body)
            backend.close()
            // close() leaves the caller-owned database open and usable
            dbf.noteDao().put(TestNote("n2", "still-open"))
            assertEquals("still-open", dbf.noteDao().find("n2")?.body)
        } catch (failure: Throwable) {
            backend.close()
            throw failure
        }

        val dbf2 = open("android-storage-failure-2")
        val backend2 = RoomDurableBackend(dbf2, fastConfig(MutableClock(1_000_000L)))
        backend2.start(backendContext(RecordingHost()))
        try {
            dbf2.close()
            assertIs<BackendResult.Failure>(backend2.enqueue(oneTime("after-close")))
            val closeFailure = assertFailsWith<IllegalStateException> { backend2.close() }
            assertTrue(
                closeFailure.message.orEmpty().contains("closed", ignoreCase = true),
                "close must report the owner release failure: ${closeFailure.message}"
            )
            // The failed close is still at-most-once; a repeated close is a no-op.
            backend2.close()
        } finally {
            runCatching { backend2.close() }
        }
    }

    @Test
    fun `a worker runs outside any Room transaction on Android`(): Unit = runBlockingCompat {
        val db = open("android-detached")
        val inWorkerTransaction = CompletableDeferred<Boolean>()
        val started = CompletableDeferred<Unit>()
        val host = RecordingHost {
            started.complete(Unit)
            val inTx = db.useReaderConnection { connection ->
                // A separate read connection can read while the worker runs; the claim is detached.
                SchedulerStore.taskRow(connection, "detached") != null
            }
            inWorkerTransaction.complete(inTx)
            WorkerResult.Success("done")
        }
        val clock = MutableClock(1_000_000L)
        val backend = RoomDurableBackend(db, fastConfig(clock))
        backend.start(backendContext(host))
        try {
            backend.enqueue(oneTime("detached")).receipt()
            started.await()
            assertTrue(inWorkerTransaction.await(), "the claim row is visible to a separate reader")
            awaitCondition(description = "the work to succeed") {
                metaState(db, "detached") == DurableWorkState.SUCCEEDED
            }
        } finally {
            backend.close()
            db.close()
        }
    }

    @Test
    fun `interrupted and unknown migrations on Android fail closed and retry`(): Unit = runBlockingCompat {
        val now = 1_000_000L
        val db = open("android-interrupted-migration")
        try {
            db.schedulerWrite { connection ->
                connection.execSql(LEGACY_DDL)
                connection.execSql(SchedulerSchema.metaDdlV1())
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN next_attempt_at integer")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_remaining integer not null default 0")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_occurrence integer not null default 0")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN chain_output text")
                connection.execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN running_step_index integer")
                connection.execSql(SchedulerSchema.tagDdl())
                connection.execSql(SchedulerSchema.quarantineDdl())
                connection.execSql(SchedulerSchema.schemaDdl())
                connection.execSql("INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 3)")
                val payload = DurableWorkPayload(
                    workId = "keep-on-android", workerKey = "worker", trigger = DurableTrigger.OneTime(0),
                    createdAtEpochMillis = now, updatedAtEpochMillis = now
                )
                connection.updateCount(
                    "INSERT INTO ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} " +
                        "(task_name, task_instance, task_data, execution_time, picked, version) VALUES (?, ?, ?, ?, 0, 1)",
                    SchedulerSchema.LEGACY_WORK_TASK, "keep-on-android",
                    DurablePayloadCodec.encode(payload).encodeToByteArray(), now + 1_000
                )
                connection.updateCount(
                    "INSERT INTO ${SchedulerSchema.META_TABLE} " +
                        "(work_id, worker_key, payload_version, state, attempt, is_idempotent, created_at, updated_at) " +
                        "VALUES ('keep-on-android', 'worker', 1, 'ENQUEUED', 1, 1, ?, ?)",
                    now, now
                )
            }

            val hooks = SchedulerSchema.SchemaHooks()
            hooks.afterLegacyRowsMigrated = { throw IllegalStateException("injected interruption") }
            assertFailsWith<IllegalStateException> {
                SchedulerSchema.initialize(db, nowMillis = now, hooks = hooks)
            }
            assertEquals(3, SchedulerSchema.inspect(db).version)
            assertTrue(SchedulerSchema.TASK_TABLE !in SchedulerSchema.inspect(db).schedulerTables)

            assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))
            val task = assertNotNull(db.schedulerWrite { SchedulerStore.taskRow(it, "keep-on-android") })
            assertEquals(SchedulerTaskStatus.PENDING, task.status)
        } finally {
            db.close()
        }

        val newer = open("android-unknown-schema")
        try {
            newer.schedulerWrite { connection ->
                connection.execSql(SchedulerSchema.schemaDdl())
                connection.execSql("INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 99)")
            }
            val failure = assertFailsWith<UnsupportedSchemaVersionException> {
                SchedulerSchema.initialize(newer, nowMillis = now)
            }
            assertEquals(99, failure.foundVersion)
        } finally {
            newer.close()
        }
    }

    @Test
    fun `the absolute retry deadline survives a restart on Android`(): Unit = runBlockingCompat {
        val path = newTestDatabasePath("android-retry")
        val clock = MutableClock(1_000_000L)
        val firstDb = reopenTestDatabase(path, AndroidSQLiteDriver())
        val firstHost = RecordingHost { WorkerResult.Failure("boom") }
        val backend1 = RoomDurableBackend(firstDb, fastConfig(clock))
        backend1.start(backendContext(firstHost))
        var retryDue = 0L
        try {
            backend1.enqueue(
                oneTime(
                    "retry",
                    constraints = Constraints(
                        maxRetries = 1,
                        backoffPolicy = BackoffPolicy.EXPONENTIAL,
                        backoffDelayMs = 60_000L
                    )
                )
            ).receipt()
            awaitCondition(description = "the first failing attempt on Android") { firstHost.countOf("retry") == 1 }
            val paused = assertNotNull(firstDb.useReaderConnection { SchedulerStore.metaRow(it, "retry") })
            assertEquals(DurableWorkState.ENQUEUED, paused.state)
            assertEquals(1, paused.attempt)
            retryDue = assertNotNull(paused.nextAttemptAt)
        } finally {
            backend1.close()
            firstDb.close()
        }

        val secondDb = reopenTestDatabase(path, AndroidSQLiteDriver())
        val secondHost = RecordingHost { WorkerResult.Success("recovered") }
        val backend2 = RoomDurableBackend(secondDb, fastConfig(clock))
        backend2.start(backendContext(secondHost))
        try {
            assertTrue(
                !awaitConditionOrFalse(300L) { secondHost.countOf("retry") > 0 },
                "the retry must not run before its persisted deadline"
            )
            clock.now = retryDue
            awaitCondition(description = "the retry to run at its deadline on Android") {
                secondHost.countOf("retry") == 1
            }
            awaitCondition(description = "the retry to succeed") {
                metaState(secondDb, "retry") == DurableWorkState.SUCCEEDED
            }
        } finally {
            backend2.close()
            secondDb.close()
        }
    }

    companion object {
        private val LEGACY_DDL = """
            create table if not exists ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} (
                task_name varchar(100) not null,
                task_instance varchar(100) not null,
                task_data blob,
                execution_time timestamp not null,
                picked boolean not null,
                picked_by varchar(50),
                last_success timestamp,
                last_failure timestamp,
                consecutive_failures int,
                last_heartbeat timestamp,
                version bigint not null,
                priority smallint,
                primary key (task_name, task_instance)
            )
        """.trimIndent()
    }
}
