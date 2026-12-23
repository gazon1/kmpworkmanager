package dev.brewkits.kmpworkmanager.spike.dbscheduler

import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Requirement 7: versioned JSON payloads, no Java/Kotlin object-graph or lambda serialization.
 */
class EnvelopeSerializationTest {

    @Test
    fun `persisted payload is versioned json and not java serialization`() {
        val dir = SpikeSupport.freshDir("envelope-json")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            backend.enqueue(
                BackendTaskRequest(
                    id = "work-1",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 60_000),
                    workerKey = "worker",
                    inputJson = "{\"a\":1}",
                )
            )

            val row = backend.rawRows().single()
            val text = String(row.taskData, Charsets.UTF_8)

            assertTrue(text.startsWith("{"), "payload must be JSON, was: $text")
            assertFalse(
                row.taskData.size > 1 && row.taskData[0] == 0xAC.toByte() && row.taskData[1] == 0xED.toByte(),
                "payload must not use Java object serialization",
            )
            assertFalse(text.contains("kotlin"), "payload must not contain a Kotlin object graph")

            val decoded = EnvelopeCodec.decode(text)
            assertEquals(WorkEnvelope.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
            assertEquals("work-1", decoded.workId)
            assertEquals("worker", decoded.workerKey)
            assertEquals("{\"a\":1}", decoded.inputJson)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `unknown schema version fails visibly instead of being coerced`() {
        val encoded = EnvelopeCodec.encode(
            WorkEnvelope(workId = "w", workerKey = "k", triggerKind = WorkEnvelope.TRIGGER_ONE_TIME)
        )
        val tampered = encoded.replace("\"schemaVersion\":1", "\"schemaVersion\":99")
        assertTrue(tampered.contains("schemaVersion\":99"))

        val failure = assertFailsWith<UnsupportedSchemaVersionException> { EnvelopeCodec.decode(tampered) }
        assertEquals(99, failure.foundVersion)
        assertTrue(failure.message!!.contains("NOT dispatched"))
    }

    @Test
    fun `payload with an unknown schema version stays visible instead of being dropped`() {
        val dir = SpikeSupport.freshDir("envelope-unknown-version")
        val dataSource = SqliteDataSource(SpikeSupport.dbFile(dir))
        val backend = DurableSpikeBackend(dataSource, RecordingWorker())
        try {
            val broken = EnvelopeCodec.encode(
                WorkEnvelope(workId = "broken", workerKey = "worker", triggerKind = WorkEnvelope.TRIGGER_ONE_TIME)
            ).replace("\"schemaVersion\":1", "\"schemaVersion\":7")

            insertRawRow(dataSource, "broken", broken)

            backend.start()
            assertTrue(
                SpikeSupport.awaitUntil(10_000) {
                    backend.rawRows().any { it.taskInstance == "broken" && it.lastFailureMillis != null }
                },
                "the incompatible payload must fail visibly and stay in the table",
            )

            val row = backend.rawRows().single { it.taskInstance == "broken" }
            assertNotNull(row.lastFailureMillis, "failure must be recorded, not silently dropped")
            assertNull(row.lastSuccessMillis)
            assertTrue(backend.outcomes.none { it.workId == "broken" && it.kind == ExecutionOutcome.Kind.SUCCESS })
        } finally {
            backend.close()
        }
    }

    private fun insertRawRow(dataSource: SqliteDataSource, instanceId: String, payload: String) {
        dataSource.connection.use { connection: Connection ->
            connection.prepareStatement(
                "insert into ${SqliteSchema.TABLE_NAME} " +
                    "(task_name, task_instance, task_data, execution_time, picked, version) " +
                    "values (?, ?, ?, ?, 0, 1)"
            ).use { statement ->
                statement.setString(1, DurableSpikeBackend.ONE_TIME_TASK)
                statement.setString(2, instanceId)
                statement.setBytes(3, payload.toByteArray(Charsets.UTF_8))
                statement.setTimestamp(4, java.sql.Timestamp.from(java.time.Instant.now()))
                statement.executeUpdate()
            }
        }
    }
}
