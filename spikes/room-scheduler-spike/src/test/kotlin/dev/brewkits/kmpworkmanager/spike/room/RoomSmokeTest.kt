package dev.brewkits.kmpworkmanager.spike.room

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class RoomSmokeTest {
    @Test
    fun `Room 3 opens on the bundled driver and runs a DAO against the application table`(): Unit = runBlocking {
        val file = RoomTestSupport.dbFile("room-smoke")
        val db = RoomTestSupport.builder(file).build()
        try {
            db.noteDao().insert(AppNote("n1", "hello"))
            assertEquals("hello", db.noteDao().find("n1")?.body)
        } finally {
            db.close()
        }
    }
}
