
package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendResult
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The identity of a work item (issue #42).
 *
 * A work id is **globally unique**: it cannot have a one-time and a periodic registration at the
 * same time, and two registrations that race each other may never leave two rows behind. The
 * tests here prove that invariant, that the claim of a work item is exclusive, and that the
 * scheduler engine is the version this backend is pinned to.
 */
class DurableIdentityTest {

    private val database = newDatabaseFile("identity")
    private val dataSource = TestSqliteDataSource(database)
    private val store = DurableStore(dataSource)

    private val backends = mutableListOf<DurableJvmBackend>()

    @AfterTest
    fun tearDown() {
        runBlocking { backends.forEach { it.close() } }
    }

    private fun backend(): DurableJvmBackend =
        DurableJvmBackend(dataSource, testConfig()).also { backends += it }

    @Test
    fun `one work id is one registration even when the trigger kinds race`() = runBlocking {
        val backend = backend()
        backend.start(RecordingHost())

        // The same work id, registered at the same time as a one-time and as a periodic work.
        val results = coroutineScope {
            awaitAll(
                async(Dispatchers.IO) {
                    backend.enqueue(oneTime("shared", workerKey = "one-time-worker", delayMillis = 60_000))
                },
                async(Dispatchers.IO) {
                    backend.enqueue(periodic("shared", workerKey = "periodic-worker", initialDelayMillis = 60_000))
                }
            )
        }

        // There is never more than one durable registration of the work id, and never more than
        // one metadata row that describes it.
        assertEquals(
            1,
            store.schedulerRows().count { it.taskInstance == "shared" },
            "the work id was registered more than once"
        )
        assertEquals(
            1,
            store.allMeta().count { it.workId == "shared" },
            "the work id was described more than once"
        )
        // The registrations are not silently dropped: at least one of them was accepted.
        assertTrue(
            results.any { it is BackendResult.Success },
            "neither of the two registrations was accepted: $results"
        )
    }

    @Test
    fun `the metadata describes the registration that was really written`() = runBlocking {
        val backend = backend()
        backend.start(RecordingHost())

        backend.enqueue(oneTime("same", workerKey = "worker-a", delayMillis = 60_000)).receipt()
        backend.enqueue(periodic("same", workerKey = "worker-b", initialDelayMillis = 60_000)).receipt()

        val row = store.schedulerRows().first { it.taskInstance == "same" }
        val payload = DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8))
        assertEquals("worker-b", payload.workerKey, "the replacement was not written")
        assertEquals(
            "worker-b",
            store.metaOf("same")?.workerKey,
            "the metadata describes a registration that is not the one that was written"
        )
    }

    @Test
    fun `a work item is never executed twice at the same time`() = runBlocking {
        val running = AtomicInteger()
        val overlapping = AtomicInteger()
        val host = RecordingHost { _ ->
            if (running.incrementAndGet() > 1) overlapping.incrementAndGet()
            // The worker is slow on purpose: a second claim would overlap with this one.
            delay(500)
            running.decrementAndGet()
            dev.brewkits.kmpworkmanager.background.domain.WorkerResult.Success("done")
        }
        val backend = backend()
        backend.start(host)

        backend.enqueue(oneTime("claimed", delayMillis = 0)).receipt()

        awaitCondition(description = "the work item to run") { host.countOf("claimed") == 1 }
        assertEquals(0, overlapping.get(), "the work item was executed twice at the same time")
    }

    @Test
    fun `the scheduler engine is the version this backend is pinned to`() {
        // The pinned version is the one the build script uses for the dependency. A change of
        // the engine has to be re-evaluated: the schema, the migrations, the task identity
        // rules and the update APIs of the new version have to be checked again - and the
        // compatibility tests of this backend have to be adapted with them.
        val pinned = System.getProperty("durable.pinnedEngineVersion")
        assertEquals("17.3.0", pinned, "the pinned version of the scheduler engine changed")
        assertEquals(
            pinned,
            engineVersionOnClasspath(),
            "the scheduler engine on the classpath is not the pinned version"
        )
    }

    /** The version of the scheduler engine that is on the classpath of the test. */
    private fun engineVersionOnClasspath(): String? {
        val stream = javaClass.classLoader.getResourceAsStream(
            "META-INF/maven/com.github.kagkarlsson/db-scheduler/pom.properties"
        ) ?: return null
        return stream.use { text ->
            text.bufferedReader().readLines().firstOrNull { it.startsWith("version=") }
                ?.removePrefix("version=")
                ?.trim()
        }
    }

    @Test
    fun `the metadata of a registration that is newer than the metadata is refreshed`() = runBlocking {
        val backend = backend()
        backend.start(RecordingHost())

        // The registration of the work item is written, and its metadata describes it.
        backend.enqueue(oneTime("refreshed", workerKey = "worker-a", delayMillis = 60_000)).receipt()
        assertEquals("worker-a", store.metaOf("refreshed")?.workerKey)

        // The process dies between the write of the scheduler row and the write of the
        // metadata: the row is newer than the metadata.
        val row = store.schedulerRows().first { it.taskInstance == "refreshed" }
        val newer = DurablePayloadCodec.decode(String(row.taskData, Charsets.UTF_8)).copy(
            workerKey = "worker-b",
            updatedAtEpochMillis = System.currentTimeMillis() + 1_000
        )
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "update scheduled_tasks set task_data = ? where task_instance = ?"
            ).use { statement ->
                statement.setBytes(1, DurablePayloadCodec.encode(newer).toByteArray(Charsets.UTF_8))
                statement.setString(2, "refreshed")
                statement.executeUpdate()
            }
        }

        // The recovery reconciles the two: the metadata describes the registration that was
        // really written, and the state of the work item is kept.
        val restarted = backend()
        restarted.start(RecordingHost())

        assertEquals(
            "worker-b",
            store.metaOf("refreshed")?.workerKey,
            "the metadata was not refreshed from the registration"
        )
        assertEquals(
            DurableWorkState.ENQUEUED,
            store.metaOf("refreshed")?.state,
            "the state of the work item was lost by the reconciliation"
        )
        assertTrue(
            store.schedulerRows().any { it.taskInstance == "refreshed" },
            "the registration of the work item was lost"
        )
    }
}
