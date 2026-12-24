package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Requirement 11: the engine must not own or close the consumer supplied `DataSource`. It may only
 * close the connections it borrows from it.
 */
class DataSourceOwnershipTest {

    @Test
    fun `the engine closes the connections it borrows but never the DataSource`() {
        val dir = SpikeSupport.freshDir("datasource-ownership")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "own-1",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
                    workerKey = "worker",
                )
            )
            backend.start()
            assertTrue(SpikeSupport.awaitUntil(20_000) { dataSource.closedConnections.get() > 0 })
        } finally {
            backend.close()
        }

        assertFalse(dataSource.closeRequested, "the engine must not close the DataSource")
        assertTrue(dataSource.openedConnections.get() > 0, "the engine must borrow connections")
        assertTrue(
            dataSource.closedConnections.get() > 0,
            "the engine must give the borrowed connections back",
        )

        // The DataSource is still fully usable after the engine stopped.
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from " + SqliteSchema.TABLE_NAME).use { rs ->
                    rs.next()
                    assertEquals(1, rs.getInt(1))
                }
            }
        }
    }
}
