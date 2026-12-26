package dev.brewkits.kmpworkmanager.durable.room

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.durable.room.testing.TestNote
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RoomSmokeTest {
    @Test
    fun roomDatabaseOpensAndCreatesTheSchedulerSchema() = runTest {
        val db = openTestDatabase("smoke", BundledSQLiteDriver())
        try {
            db.noteDao().put(TestNote("n1", "hello"))
            assertEquals("hello", db.noteDao().find("n1")?.body)
            assertEquals(SchedulerSchema.CURRENT_VERSION, SchedulerSchema.initialize(db))
            val state = SchedulerSchema.inspect(db)
            assertEquals(SchedulerSchema.CURRENT_VERSION, state.version)
            assertEquals(SchedulerSchema.ownedTables.sorted(), state.schedulerTables)
            assertNotNull(db.noteDao().find("n1"))
        } finally {
            db.close()
        }
    }
}
