package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.PooledConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.durable.room.testing.TestNote
import dev.brewkits.kmpworkmanager.durable.room.testing.newTestDatabasePath
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabaseV2
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabaseV2DestructiveAllTables
import dev.brewkits.kmpworkmanager.durable.room.testing.reopenTestDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Schema ownership and migration invariants (issues #87 and #88).
 *
 * The scheduler tables are scheduler-owned; the schema is versioned in `kmp_work_schema`, the
 * migrations are ordered and additive, an interrupted migration rolls back, and the shipped
 * db-scheduler store is adopted without losing durable work or touching foreign rows.
 */
class RoomSchemaMigrationTest {

    private val now = 1_000_000L

    private fun legacySchedulerDdl(table: String = SchedulerSchema.LEGACY_SCHEDULER_TABLE): String = """
        create table if not exists $table (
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

    private suspend fun PooledConnection.createSchema(version: Int) {
        execSql(legacySchedulerDdl())
        execSql(SchedulerSchema.metaDdlV1())
        if (version >= 2) {
            execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN next_attempt_at integer")
            execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_remaining integer not null default 0")
            execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN replay_occurrence integer not null default 0")
        }
        if (version >= 3) {
            execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN chain_output text")
            execSql("ALTER TABLE ${SchedulerSchema.META_TABLE} ADD COLUMN running_step_index integer")
        }
        execSql(SchedulerSchema.tagDdl())
        execSql(SchedulerSchema.quarantineDdl())
        execSql(SchedulerSchema.schemaDdl())
        execSql("INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, $version)")
        SchedulerSchema.indexes().take(3).forEach { execSql(it) }
    }

    private suspend fun PooledConnection.insertLegacyTask(
        workId: String,
        payload: DurableWorkPayload,
        executionTime: Long,
        picked: Boolean,
        version: Long,
        taskName: String = SchedulerSchema.LEGACY_WORK_TASK
    ) {
        updateCount(
            """
            INSERT INTO ${SchedulerSchema.LEGACY_SCHEDULER_TABLE}
                (task_name, task_instance, task_data, execution_time, picked, version)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            taskName, workId, DurablePayloadCodec.encode(payload).encodeToByteArray(),
            executionTime, if (picked) 1 else 0, version
        )
    }

    private suspend fun PooledConnection.insertLegacyMeta(
        workId: String,
        workerKey: String,
        state: String,
        attempt: Int,
        lastError: String? = null,
        completedStepIndex: Int = 0,
        chainOutput: String? = null,
        runningStepIndex: Int? = null
    ) {
        updateCount(
            """
            INSERT INTO ${SchedulerSchema.META_TABLE}
                (work_id, worker_key, payload_version, state, attempt, is_idempotent,
                 created_at, updated_at, completed_step_index, terminal, last_error,
                 chain_output, running_step_index)
            VALUES (?, ?, 1, ?, ?, 1, ?, ?, ?, 0, ?, ?, ?)
            """.trimIndent(),
            workId, workerKey, state, attempt, now, now, completedStepIndex,
            lastError, chainOutput, runningStepIndex
        )
    }

    private fun payload(id: String, workerKey: String = "worker", input: String? = null, isIdempotent: Boolean = true) =
        DurableWorkPayload(
            workId = id,
            workerKey = workerKey,
            inputJson = input,
            isIdempotent = isIdempotent,
            trigger = DurableTrigger.OneTime(0),
            tags = listOf("tag-$id"),
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now
        )

    @Test
    fun `a fresh database creates the complete version 4 schema`() {
        val db = openTestDatabase("fresh", BundledSQLiteDriver())
        try {
            val version = runBlockingCompat { SchedulerSchema.initialize(db, nowMillis = now) }
            assertEquals(SchedulerSchema.CURRENT_VERSION, version)
            val state = runBlockingCompat { SchedulerSchema.inspect(db) }
            assertEquals(SchedulerSchema.CURRENT_VERSION, state.version)
            assertEquals(SchedulerSchema.ownedTables.sorted(), state.schedulerTables)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a version 1 database migrates additively and keeps its rows`() {
        val db = openTestDatabase("v1", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.createSchema(version = 1)
                    connection.updateCount(
                        """
                        INSERT INTO ${SchedulerSchema.META_TABLE}
                            (work_id, worker_key, payload_version, state, attempt, is_idempotent,
                             created_at, updated_at, completed_step_index, terminal)
                        VALUES ('old-1', 'worker', 1, 'ENQUEUED', 2, 1, ?, ?, 0, 0)
                        """.trimIndent(),
                        now, now
                    )
                }
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))
                val row = assertNotNull(db.schedulerWrite { SchedulerStore.metaRow(it, "old-1") })
                assertEquals(2, row.attempt)
                assertEquals(DurableWorkState.ENQUEUED, row.state)
                val columns = db.schedulerWrite { connection ->
                    connection.queryRows("PRAGMA table_info(${SchedulerSchema.META_TABLE})") { it.getText(1) }
                }
                assertTrue(columns.containsAll(listOf("next_attempt_at", "chain_output", "running_step_index")))
                assertTrue(columns.contains("follow_up_pending"))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `a version 3 db-scheduler database adopts owned work and preserves foreign rows`() {
        val db = openTestDatabase("v3", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.createSchema(version = 3)
                    connection.insertLegacyTask(
                        "legacy-pending", payload("legacy-pending"), now + 5_000, picked = false, version = 3
                    )
                    connection.insertLegacyMeta(
                        "legacy-pending", "worker", "ENQUEUED", attempt = 2,
                        lastError = "last error", completedStepIndex = 1,
                        chainOutput = """{"x":1}"""
                    )
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.TAG_TABLE} (work_id, tag) VALUES (?, ?)",
                        "legacy-pending", "keep-me"
                    )
                    connection.insertLegacyTask(
                        "legacy-picked", payload("legacy-picked"), now - 1_000, picked = true, version = 7
                    )
                    connection.insertLegacyMeta("legacy-picked", "worker", "RUNNING", attempt = 1)
                    connection.insertLegacyTask(
                        "foreign-work", payload("foreign-work"), now, picked = false, version = 1,
                        taskName = "foreign-task"
                    )
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.QUARANTINE_TABLE} (work_id, reason, payload, quarantined_at) " +
                            "VALUES (?, ?, ?, ?)",
                        "old-corrupt", "corrupt", byteArrayOf(1, 2, 3), now
                    )
                }

                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))

                val tasks = db.schedulerWrite { SchedulerStore.allTasks(it) }.associateBy { it.workId }
                assertEquals(setOf("legacy-pending", "legacy-picked"), tasks.keys)
                assertEquals(SchedulerTaskStatus.PENDING, tasks["legacy-pending"]!!.status)
                assertEquals(now + 5_000, tasks["legacy-pending"]!!.dueAtMs)
                assertEquals(SchedulerTaskStatus.CLAIMED, tasks["legacy-picked"]!!.status)
                assertEquals("legacy-process", tasks["legacy-picked"]!!.claimOwner)
                assertEquals(0L, tasks["legacy-picked"]!!.leaseExpiresAtMs)

                val meta = assertNotNull(db.schedulerWrite { SchedulerStore.metaRow(it, "legacy-pending") })
                assertEquals(2, meta.attempt)
                assertEquals("last error", meta.lastError)
                assertEquals(1, meta.completedStepIndex)
                assertEquals("""{"x":1}""", meta.chainOutput)
                assertEquals(
                    setOf("keep-me"),
                    db.schedulerWrite { SchedulerStore.tagsOf(it, "legacy-pending") }
                )
                assertEquals(1, db.schedulerWrite { SchedulerStore.quarantined(it) }.size)

                // The foreign row is neither adopted nor deleted.
                val foreign = db.schedulerWrite { connection ->
                    connection.scalarLong(
                        "SELECT count(*) FROM ${SchedulerSchema.LEGACY_SCHEDULER_TABLE} WHERE task_name = ?",
                        "foreign-task"
                    )
                }
                assertEquals(1L, foreign)
                val legacyRows = db.schedulerWrite { connection ->
                    connection.scalarLong("SELECT count(*) FROM ${SchedulerSchema.LEGACY_SCHEDULER_TABLE}")
                }
                assertEquals(3L, legacyRows)

                // Re-running the initialization is idempotent and does not duplicate rows.
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))
                assertEquals(2, db.schedulerWrite { SchedulerStore.allTasks(it) }.size)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `an interrupted migration rolls back completely and can be retried`() {
        val db = openTestDatabase("interrupted", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.createSchema(version = 3)
                    connection.insertLegacyTask("keep", payload("keep"), now + 1_000, picked = false, version = 1)
                    connection.insertLegacyMeta("keep", "worker", "ENQUEUED", attempt = 1)
                }

                val failing = SchedulerSchema.SchemaHooks()
                failing.afterTablesCreated = { throw IllegalStateException("injected interruption") }
                assertFailsWith<IllegalStateException> {
                    SchedulerSchema.initialize(db, nowMillis = now, hooks = failing)
                }

                val state = SchedulerSchema.inspect(db)
                assertEquals(3, state.version)
                assertFalse(SchedulerSchema.TASK_TABLE in state.schedulerTables, "the new tables must roll back")
                val attempt = db.schedulerWrite { connection ->
                    connection.scalarInt(
                        "SELECT attempt FROM ${SchedulerSchema.META_TABLE} WHERE work_id = ?", "keep"
                    )
                }
                assertEquals(1, attempt)

                val failingAfterAdoption = SchedulerSchema.SchemaHooks()
                failingAfterAdoption.afterLegacyRowsMigrated = { throw IllegalStateException("injected interruption") }
                assertFailsWith<IllegalStateException> {
                    SchedulerSchema.initialize(db, nowMillis = now, hooks = failingAfterAdoption)
                }
                assertEquals(3, SchedulerSchema.inspect(db).version)

                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))
                val tasks = db.schedulerWrite { SchedulerStore.allTasks(it) }
                assertEquals(listOf("keep"), tasks.map { it.workId })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `an unknown newer schema version is refused and data is left intact`() {
        val db = openTestDatabase("newer", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.execSql(SchedulerSchema.schemaDdl())
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 99)"
                    )
                }
                val failure = assertFailsWith<UnsupportedSchemaVersionException> {
                    SchedulerSchema.initialize(db, nowMillis = now)
                }
                assertEquals(99, failure.foundVersion)
                assertEquals(99, SchedulerSchema.inspect(db).version)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `missing scheduler schema over existing scheduler tables fails closed`() {
        val db = openTestDatabase("missing-version", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.execSql(SchedulerSchema.metaDdlV1())
                    connection.execSql(SchedulerSchema.tagDdl())
                }
                assertFailsWith<StorageUnavailableException> {
                    SchedulerSchema.initialize(db, nowMillis = now)
                }
                assertEquals(0, SchedulerSchema.inspect(db).version)
                assertTrue(SchedulerSchema.META_TABLE in SchedulerSchema.inspect(db).schedulerTables)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `a version 4 schema with a missing scheduler table fails closed`() {
        val db = openTestDatabase("partial-v4", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.execSql(SchedulerSchema.metaDdlV1())
                    connection.execSql(SchedulerSchema.schemaDdl())
                    connection.updateCount(
                        "INSERT INTO ${SchedulerSchema.SCHEMA_TABLE} (id, version) VALUES (1, 4)"
                    )
                }
                assertFailsWith<StorageUnavailableException> {
                    SchedulerSchema.initialize(db, nowMillis = now)
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `a corrupt legacy state value is preserved as unresolved and the row survives`() {
        val db = openTestDatabase("corrupt-state", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.schedulerWrite { connection ->
                    connection.createSchema(version = 3)
                    connection.insertLegacyTask("bad", payload("bad"), now + 1_000, picked = false, version = 1)
                    connection.updateCount(
                        """
                        INSERT INTO ${SchedulerSchema.META_TABLE}
                            (work_id, worker_key, payload_version, state, attempt, is_idempotent,
                             created_at, updated_at, completed_step_index, terminal)
                        VALUES (?, 'worker', 1, 'NOT_A_STATE', 4, 1, ?, ?, 0, 0)
                        """.trimIndent(),
                        "bad", now, now
                    )
                }
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db, nowMillis = now))
                val meta = assertNotNull(db.schedulerWrite { SchedulerStore.metaRow(it, "bad") })
                assertEquals(DurableWorkState.UNRESOLVED, meta.state)
                assertEquals(4, meta.attempt)
                assertEquals(1, db.schedulerWrite { SchedulerStore.allTasks(it) }.size)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `legacy ISO timestamps parse as UTC millis`() {
        assertEquals(1_735_689_600_000L, SchedulerSchema.parseIsoUtcMillis("2025-01-01 00:00:00"))
        assertEquals(1_735_689_600_123L, SchedulerSchema.parseIsoUtcMillis("2025-01-01T00:00:00.123"))
        assertEquals(-1L, SchedulerSchema.parseLegacyTime("-1"))
        assertEquals(0L, SchedulerSchema.parseLegacyTime("not-a-time"))
    }

    @Test
    fun `a Room migration preserves scheduler tables and rows`() {
        val path = newTestDatabasePath("room-migration")
        val v1 = reopenTestDatabase(path, BundledSQLiteDriver())
        runBlockingCompat {
            v1.noteDao().put(TestNote("n1", "before"))
            SchedulerSchema.initialize(v1, nowMillis = now)
            val engine = RoomSchedulerEngine(v1, MutableClock(now), ownerId = "owner")
            engine.acquireOwner(now)
            val payload = payload("migrated", input = """{"v":1}""")
            engine.register(
                payload, DurablePayloadCodec.encode(payload), now + 10_000, ExistingPolicy.REPLACE, now
            )
        }
        v1.close()

        val v2 = openTestDatabaseV2(path, BundledSQLiteDriver())
        try {
            runBlockingCompat {
                assertEquals("before", v2.noteDao().find("n1")?.body)
                assertEquals(0, v2.noteDao().find("n1")?.priority)
                val state = SchedulerSchema.inspect(v2)
                assertEquals(SchedulerSchema.CURRENT_VERSION, state.version)
                val engine = RoomSchedulerEngine(v2, MutableClock(now + 10_000), ownerId = "owner-2")
                engine.initializeSchema(SchedulerSchema.LEGACY_SCHEDULER_TABLE, now + 10_000)
                engine.acquireOwner(now + 10_000)
                val claim = assertNotNull(engine.claimNext(now + 10_000, 1_000L).claim)
                assertEquals("migrated", claim.workId)
            }
        } finally {
            v2.close()
        }
    }

    @Test
    fun `destructive migration with dropAllTables false preserves scheduler work`() {
        val path = newTestDatabasePath("room-destructive-safe")
        val v1 = reopenTestDatabase(path, BundledSQLiteDriver())
        runBlockingCompat {
            v1.noteDao().put(TestNote("n1", "before"))
            SchedulerSchema.initialize(v1, nowMillis = now)
            val engine = RoomSchedulerEngine(v1, MutableClock(now), ownerId = "owner")
            engine.acquireOwner(now)
            val payload = payload("kept")
            engine.register(
                payload, DurablePayloadCodec.encode(payload), now + 10_000, ExistingPolicy.REPLACE, now
            )
        }
        v1.close()

        val v2 = openTestDatabaseV2(path, BundledSQLiteDriver(), migrate = false)
        try {
            runBlockingCompat {
                assertNull(v2.noteDao().find("n1"), "the Room-modelled application row is destroyed")
                val state = SchedulerSchema.inspect(v2)
                assertEquals(SchedulerSchema.CURRENT_VERSION, state.version)
                val task = assertNotNull(v2.schedulerWrite { SchedulerStore.taskRow(it, "kept") })
                assertEquals(SchedulerTaskStatus.PENDING, task.status)
            }
        } finally {
            v2.close()
        }
    }

    @Test
    fun `Room clearAllTables clears application entities but preserves scheduler tables`() {
        val db = openTestDatabase("clear-all", BundledSQLiteDriver())
        try {
            runBlockingCompat {
                db.noteDao().put(TestNote("n1", "before"))
                SchedulerSchema.initialize(db, nowMillis = now)
                val engine = RoomSchedulerEngine(db, MutableClock(now), ownerId = "owner")
                engine.acquireOwner(now)
                val payload = payload("survivor")
                engine.register(
                    payload, DurablePayloadCodec.encode(payload), now + 10_000, ExistingPolicy.REPLACE, now
                )
                db.clearAllTables()
                assertNull(db.noteDao().find("n1"))
                assertNotNull(db.schedulerWrite { SchedulerStore.taskRow(it, "survivor") })
                assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.inspect(db).version)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `destructive all tables migration wipes scheduler work as the ADR prohibits`() {
        val path = newTestDatabasePath("room-destructive-all")
        val v1 = reopenTestDatabase(path, BundledSQLiteDriver())
        runBlockingCompat {
            v1.noteDao().put(TestNote("n1", "before"))
            SchedulerSchema.initialize(v1, nowMillis = now)
            val engine = RoomSchedulerEngine(v1, MutableClock(now), ownerId = "owner")
            engine.acquireOwner(now)
            val payload = payload("wiped")
            engine.register(
                payload, DurablePayloadCodec.encode(payload), now + 10_000, ExistingPolicy.REPLACE, now
            )
        }
        v1.close()

        val v2 = openTestDatabaseV2DestructiveAllTables(path, BundledSQLiteDriver())
        try {
            runBlockingCompat {
                assertEquals(0, SchedulerSchema.inspect(v2).version)
                assertTrue(SchedulerSchema.inspect(v2).schedulerTables.isEmpty())
                val taskTable = v2.schedulerWrite { connection ->
                    connection.tableExists(SchedulerSchema.TASK_TABLE)
                }
                assertFalse(taskTable, "the all-tables destructive migration wipes scheduler work")
                assertNull(v2.noteDao().find("n1"))
            }
        } finally {
            v2.close()
        }
    }
}
