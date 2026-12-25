package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.spike.room.migration.AppDatabaseV2
import dev.brewkits.kmpworkmanager.spike.room.migration.ROOM_FAILING_MIGRATION_1_2
import dev.brewkits.kmpworkmanager.spike.room.migration.ROOM_MIGRATION_1_2
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Required test 8: Room schema ownership, migrations, coexistence and destructive behavior. */
class SchemaAndMigrationTest {

    private fun v2Builder(file: File): RoomDatabase.Builder<AppDatabaseV2> =
        Room.databaseBuilder<AppDatabaseV2>(name = file.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)

    private suspend fun seedV1File(file: File, taskId: String = "migrated-1"): RoomDatabase {
        val clock = MutableClock(50_000L)
        val db = RoomTestSupport.open(file)
        SchedulerSchema.ensureSchema(db)
        val engine = RoomSchedulerEngine(db, clock)
        db.noteDao().insert(AppNote("n1", "before-migration"))
        engine.registerNew(taskId, dueAtMs = 50_000L)
        return db
    }

    @Test
    fun `Room can validate extra scheduler tables and a Room migration preserves scheduler rows and indexes`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("room-migration-preserve")
        seedV1File(file).close()

        val v2 = v2Builder(file).addMigrations(ROOM_MIGRATION_1_2).build()
        try {
            val note = v2.noteDao().find("n1")
            assertEquals("before-migration", note?.body)
            assertEquals(0, note?.priority)

            val state = SchedulerSchema.inspect(v2)
            assertEquals(2, state.version)
            assertEquals(SchedulerSchema.schedulerTables.toSet(), state.schedulerTables.toSet())
            assertEquals(SchedulerSchema.schedulerIndexes.toSet(), state.schedulerIndexes.toSet())
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "migrated-1"),
            )
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM kmp_work_meta WHERE work_id = ?", "migrated-1"),
            )

            // The migrated scheduler row remains claimable through the same Room database.
            val engine = RoomSchedulerEngine(v2, MutableClock(50_000L))
            val claim = assertNotNull(engine.claimNext(owner = "after-migration", nowMs = 50_000L))
            assertEquals("migrated-1", claim.workId)
        } finally {
            v2.close()
        }
    }

    @Test
    fun `Room clearAllTables clears only modelled entity tables and preserves scheduler tables`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("room-clear-all")
        val clock = MutableClock(51_000L)
        val opened = RoomTestSupport.openInitialized(file, clock)
        try {
            opened.db.noteDao().insert(AppNote("n1", "clear-me"))
            opened.engine.registerNew("keep-me", dueAtMs = 51_000L)
            opened.db.clearAllTables()
            assertEquals(0, opened.db.noteDao().count())
            assertEquals(1, rawInt(opened.db, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "keep-me"))
            assertEquals(SchedulerSchema.schedulerTables.toSet(), SchedulerSchema.inspect(opened.db).schedulerTables.toSet())
        } finally {
            opened.db.close()
        }
    }

    @Test
    fun `the scheduler schema migration is transactional and coexists with the Room migration`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("room-and-scheduler-migration-coexist")
        val clock = MutableClock(60_000L)
        val v1 = RoomTestSupport.open(file)
        try {
            SchedulerSchema.installVersion1(v1)
            v1.roomWriteTransaction { scope ->
                scope.updateCount(
                    """
                    INSERT INTO scheduler_task (
                        work_id, worker_key, payload_json, payload_version, trigger_kind, trigger_ms,
                        is_idempotent, max_retries, attempt, due_at_ms, status, claim_owner,
                        lease_expires_at_ms, version, created_at_ms, updated_at_ms
                    ) VALUES ('v1-row', 'Worker', '{"v":1}', 1, 'ONE_TIME', 0, 1, 0, 0, 60000,
                              'PENDING', NULL, NULL, 0, 60000, 60000)
                    """.trimIndent(),
                )
                scope.updateCount(
                    """
                    INSERT INTO kmp_work_meta (
                        work_id, worker_key, state, attempt, max_retries, next_attempt_at_ms,
                        is_idempotent, payload_version, updated_at_ms
                    ) VALUES ('v1-row', 'Worker', 'ENQUEUED', 0, 0, NULL, 1, 1, 60000)
                    """.trimIndent(),
                )
            }
            v1.noteDao().insert(AppNote("n1", "v1-note"))
        } finally {
            v1.close()
        }

        // Room's migration (v1 -> v2) runs on open. The scheduler migration is then attempted and
        // fails; its transaction rolls back while the Room migration remains committed.
        val v2 = v2Builder(file).addMigrations(ROOM_MIGRATION_1_2).build()
        try {
            assertEquals(1, v2.noteDao().count())
            assertEquals(1, SchedulerSchema.currentVersion(v2))

            val failingHooks = SchedulerSchema.SchemaHooks().apply {
                afterV2Alter = { error("injected scheduler schema migration failure") }
            }
            val failure = runCatching { SchedulerSchema.ensureSchema(v2, failingHooks) }
            assertTrue(failure.isFailure)
            assertEquals(1, SchedulerSchema.currentVersion(v2))
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "v1-row"),
            )
            // The v2 columns are not partially present after the rollback.
            val columnFailure = runCatching {
                rawInt(v2, "SELECT COUNT(*) FROM scheduler_task WHERE last_error IS NULL")
            }
            assertTrue(columnFailure.isFailure, "last_error must not exist after rolled-back migration")

            SchedulerSchema.ensureSchema(v2)
            assertEquals(2, SchedulerSchema.currentVersion(v2))
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "v1-row"),
            )
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM scheduler_task WHERE last_error IS NULL"),
            )
            assertEquals(
                1,
                rawInt(v2, "SELECT COUNT(*) FROM kmp_work_meta WHERE terminal_reason IS NULL"),
            )
            val note = v2.noteDao().find("n1")
            assertEquals("v1-note", note?.body)
            assertEquals(0, note?.priority)
            assertEquals(SchedulerSchema.schedulerIndexes.toSet(), SchedulerSchema.inspect(v2).schedulerIndexes.toSet())
        } finally {
            v2.close()
        }
    }

    @Test
    fun `a failing Room migration rolls back and leaves scheduler rows intact`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("room-migration-failure")
        seedV1File(file, taskId = "kept-after-room-failure").close()

        val failingV2 = v2Builder(file).addMigrations(ROOM_FAILING_MIGRATION_1_2).build()
        val failure = runCatching { failingV2.noteDao().count() }
        assertTrue(failure.isFailure, "the injected Room migration failure must fail opening")
        failingV2.close()

        val v1Again = RoomTestSupport.open(file)
        try {
            assertEquals(1, v1Again.noteDao().count())
            assertEquals(2, SchedulerSchema.currentVersion(v1Again))
            assertEquals(
                1,
                rawInt(v1Again, "SELECT COUNT(*) FROM scheduler_task WHERE work_id = ?", "kept-after-room-failure"),
            )
        } finally {
            v1Again.close()
        }
    }

    @Test
    fun `destructive Room migration with all tables drops scheduler work while dropAllTables false preserves it`(): Unit = runBlocking {
        // Unsafe default: fallbackToDestructiveMigration() drops every table, including scheduler.
        val allTablesFile = RoomTestSupport.dbFile("room-destructive-all")
        seedV1File(allTablesFile, taskId = "destroyed").close()
        val allTablesV2 = v2Builder(allTablesFile).fallbackToDestructiveMigration().build()
        try {
            assertEquals(0, allTablesV2.noteDao().count())
            val state = SchedulerSchema.inspect(allTablesV2)
            assertEquals(emptySet(), state.schedulerTables.toSet())
            assertEquals(0, rawInt(allTablesV2, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'scheduler_task'"))
        } finally {
            allTablesV2.close()
        }

        // Safe variant: drop only Room-managed tables (requires an explicit dropAllTables = false).
        val roomOnlyFile = RoomTestSupport.dbFile("room-destructive-room-only")
        seedV1File(roomOnlyFile, taskId = "preserved").close()
        val roomOnlyV2 = v2Builder(roomOnlyFile)
            .fallbackToDestructiveMigrationFrom(dropAllTables = false, startVersions = intArrayOf(1))
            .build()
        try {
            assertEquals(0, roomOnlyV2.noteDao().count(), "the Room entity table is recreated empty")
            val state = SchedulerSchema.inspect(roomOnlyV2)
            assertEquals(2, state.version)
            assertEquals(SchedulerSchema.schedulerTables.toSet(), state.schedulerTables.toSet())
            assertEquals(SchedulerSchema.schedulerIndexes.toSet(), state.schedulerIndexes.toSet())
            val engine = RoomSchedulerEngine(roomOnlyV2, MutableClock(50_000L))
            val row = assertNotNull(engine.row("preserved"))
            assertEquals(TaskStatus.PENDING, row.status)
            assertNotNull(engine.claimNext(owner = "after-destructive", nowMs = 50_000L))
        } finally {
            roomOnlyV2.close()
        }

        // The version-scoped variant still defaults to dropAllTables = true and is unsafe.
        val scopedDefaultFile = RoomTestSupport.dbFile("room-destructive-scoped-default")
        seedV1File(scopedDefaultFile, taskId = "destroyed-by-default").close()
        val scopedDefaultV2 = v2Builder(scopedDefaultFile)
            .fallbackToDestructiveMigrationFrom(dropAllTables = true, startVersions = intArrayOf(1))
            .build()
        try {
            assertEquals(0, scopedDefaultV2.noteDao().count())
            assertEquals(0, rawInt(scopedDefaultV2, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'scheduler_task'"))
            val afterWipe = runCatching {
                RoomSchedulerEngine(scopedDefaultV2, MutableClock(50_000L)).row("destroyed-by-default")
            }
            assertTrue(afterWipe.isFailure, "a wiped scheduler schema must fail visibly, not return null")
        } finally {
            scopedDefaultV2.close()
        }
    }
}
