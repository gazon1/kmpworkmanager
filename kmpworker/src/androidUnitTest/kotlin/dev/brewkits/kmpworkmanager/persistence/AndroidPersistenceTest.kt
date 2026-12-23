package dev.brewkits.kmpworkmanager.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class AndroidPersistenceTest {

    private lateinit var context: Context
    private lateinit var eventStore: AndroidEventStore
    private lateinit var historyStore: AndroidExecutionHistoryStore
    private lateinit var testFilesDir: File

    private val json = KmpWorkManagerRuntime.json

    @BeforeTest
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        testFilesDir = File(context.filesDir, "dev.brewkits.kmpworkmanager")
        if (testFilesDir.exists()) {
            testFilesDir.deleteRecursively()
        }
        eventStore = AndroidEventStore(context)
        historyStore = AndroidExecutionHistoryStore(context)
    }

    @AfterTest
    fun tearDown() {
        if (testFilesDir.exists()) {
            testFilesDir.deleteRecursively()
        }
    }

    @Test
    fun testSaveAndGetUnconsumedEvents() = runTest {
        val event1 = TaskCompletionEvent("Task1", true, "Success 1")
        val event2 = TaskCompletionEvent("Task2", false, "Failure 2")

        eventStore.saveEvent(event1)
        eventStore.saveEvent(event2)

        val unconsumed = eventStore.getUnconsumedEvents()
        assertEquals(2, unconsumed.size)
        assertEquals("Task1", unconsumed[0].event.taskName)
        assertEquals("Task2", unconsumed[1].event.taskName)
    }

    @Test
    fun testMarkEventConsumed() = runTest {
        val event = TaskCompletionEvent("Task1", true, "Success")
        val id = eventStore.saveEvent(event)

        assertEquals(1, eventStore.getUnconsumedEvents().size)
        
        eventStore.markEventConsumed(id)
        
        assertEquals(0, eventStore.getUnconsumedEvents().size)
        assertEquals(1, eventStore.getEventCount())
    }

    @Test
    fun testClearOldEvents() = runTest {
        val event = TaskCompletionEvent("Task1", true, "Success")
        eventStore.saveEvent(event)
        
        val deleted = eventStore.clearOldEvents(86400000L) // 24 hours
        assertEquals(0, deleted)
        assertEquals(1, eventStore.getEventCount())
    }

    @Test
    fun testClearAllEvents() = runTest {
        eventStore.saveEvent(TaskCompletionEvent("T1", true, ""))
        eventStore.saveEvent(TaskCompletionEvent("T2", true, ""))
        assertEquals(2, eventStore.getEventCount())
        
        eventStore.clearAll()
        assertEquals(0, eventStore.getEventCount())
    }

    @Test
    fun concurrentSaves_areAllPersisted() = runTest {
        val jobs = (1..20).map { index ->
            launch {
                eventStore.saveEvent(TaskCompletionEvent("Concurrent$index", true, "msg"))
            }
        }
        jobs.joinAll()

        assertEquals(20, eventStore.getEventCount())
        assertEquals(20, eventStore.getUnconsumedEvents().size)
    }

    @Test
    fun concurrentSaves_fromTwoInstances_areAllPersisted() = runTest {
        val storeA = AndroidEventStore(context)
        val storeB = AndroidEventStore(context)
        val total = 12
        val barrier = Barrier(total)

        val jobs = (1..total).map { index ->
            launch {
                barrier.await()
                val store = if (index % 2 == 0) storeA else storeB
                store.saveEvent(TaskCompletionEvent("Concurrent$index", true, "msg"))
            }
        }
        jobs.joinAll()

        assertEquals(total, storeA.getEventCount())
        assertEquals(total, storeB.getEventCount())
        assertEquals(total, storeA.getUnconsumedEvents().size)
        assertEquals(total, storeB.getUnconsumedEvents().size)
    }

    @Test
    fun concurrentSavesDuringRewrite_acrossInstances_keepAppendedEvents() = runTest {
        val storeA = AndroidEventStore(context)
        val storeB = AndroidEventStore(context)
        val seedId = storeA.saveEvent(TaskCompletionEvent("Seed", true, ""))
        val appended = 40
        val barrier = Barrier(2)

        val saver = launch {
            barrier.await()
            repeat(appended) { index ->
                storeB.saveEvent(TaskCompletionEvent("Appended$index", true, ""))
            }
        }
        val rewriter = launch {
            barrier.await()
            // Rewrites the whole file from a snapshot - the operation that used to drop
            // events appended by the other instance while the rewrite was in flight.
            storeA.markEventConsumed(seedId)
        }
        saver.join()
        rewriter.join()

        assertEquals(appended + 1, storeA.getEventCount())
        assertEquals(appended, storeA.getUnconsumedEvents().size)
        assertEquals(appended + 1, storeB.getEventCount())
    }

    @Test
    fun concurrentMarkConsumed_acrossInstances_doesNotLoseUpdates() = runTest {
        val storeA = AndroidEventStore(context)
        val storeB = AndroidEventStore(context)
        val seeded = 40
        val ids = (1..seeded).map { storeA.saveEvent(TaskCompletionEvent("Seeded$it", true, "")) }
        val barrier = Barrier(seeded)

        val jobs = ids.mapIndexed { index, id ->
            launch {
                barrier.await()
                val store = if (index % 2 == 0) storeA else storeB
                store.markEventConsumed(id)
            }
        }
        jobs.joinAll()

        assertEquals(seeded, storeA.getEventCount())
        assertEquals(0, storeA.getUnconsumedEvents().size)
        assertEquals(0, storeB.getUnconsumedEvents().size)
    }

    @Test
    fun concurrentSavesAndMarks_acrossInstances_leaveNoTempFileAndValidContent() = runTest {
        val storeA = AndroidEventStore(context)
        val storeB = AndroidEventStore(context)
        val perStore = 5
        val barrier = Barrier(2)

        val jobA = launch {
            barrier.await()
            val ids = (1..perStore).map { storeA.saveEvent(TaskCompletionEvent("A$it", true, "")) }
            ids.forEach { storeA.markEventConsumed(it) }
        }
        val jobB = launch {
            barrier.await()
            val ids = (1..perStore).map { storeB.saveEvent(TaskCompletionEvent("B$it", true, "")) }
            ids.forEach { storeB.markEventConsumed(it) }
        }
        jobA.join()
        jobB.join()

        val eventsDir = File(testFilesDir, "events")
        assertFalse(File(eventsDir, "events.jsonl.tmp").exists())

        val lines = File(eventsDir, "events.jsonl").readLines().filter { it.isNotBlank() }
        assertEquals(2 * perStore, lines.size)
        lines.forEach { line ->
            assertTrue(json.decodeFromString<StoredEvent>(line).consumed)
        }

        assertEquals(2 * perStore, storeA.getEventCount())
        assertEquals(0, storeA.getUnconsumedEvents().size)
    }

    @Test
    fun markConsumed_atomicRewriteLeavesNoTempFile() = runTest {
        val firstId = eventStore.saveEvent(TaskCompletionEvent("First", true, ""))
        eventStore.saveEvent(TaskCompletionEvent("Second", true, ""))

        eventStore.markEventConsumed(firstId)

        val eventsDir = File(testFilesDir, "events")
        assertFalse(File(eventsDir, "events.jsonl.tmp").exists())
        assertTrue(File(eventsDir, "events.jsonl").exists())
        assertEquals(2, eventStore.getEventCount())
        assertEquals(1, eventStore.getUnconsumedEvents().size)
    }

    @Test
    fun staleTempFile_isOverwrittenAndRemovedDuringAtomicRewrite() = runTest {
        val eventId = eventStore.saveEvent(TaskCompletionEvent("Recovery", true, "original"))
        val eventsDir = File(testFilesDir, "events")
        val tempFile = File(eventsDir, "events.jsonl.tmp")
        tempFile.parentFile?.mkdirs()
        tempFile.writeText("interrupted-write")

        eventStore.markEventConsumed(eventId)

        assertFalse(tempFile.exists())
        val eventsFile = File(eventsDir, "events.jsonl")
        val content = eventsFile.readText()
        assertTrue(content.contains("Recovery"))
        assertFalse(content.contains("interrupted-write"))
        assertEquals(1, eventStore.getEventCount())
        assertEquals(0, eventStore.getUnconsumedEvents().size)
    }

    @Test
    fun failedAtomicRewriteLeavesOriginalFileAndRetryRecovers() = runTest {
        val eventId = eventStore.saveEvent(TaskCompletionEvent("AtomicRecovery", true, "original"))
        val eventsDir = File(testFilesDir, "events")
        val eventsFile = File(eventsDir, "events.jsonl")
        val tempPath = File(eventsDir, "events.jsonl.tmp")
        val originalContent = eventsFile.readText()

        // Deterministic failure injection: the temporary path of the atomic rewrite is
        // occupied by a directory, so opening it as a file fails for every user - root
        // included - without relying on file permissions.
        assertTrue(tempPath.mkdirs())
        File(tempPath, "blocker").writeText("blocks the atomic rewrite")

        // The rewrite reports the error instead of silently corrupting the store.
        val fileAccess = AndroidEventStoreFileAccess(context)
        assertFailsWith<IOException> {
            fileAccess.replaceAtomically(listOf("replacement"))
        }
        assertEquals(originalContent, eventsFile.readText())

        // The store contains the failure: the event stays unconsumed, the file is intact
        // and no partial event data leaked into the temporary artifact.
        eventStore.markEventConsumed(eventId)

        assertEquals(originalContent, eventsFile.readText())
        assertEquals(1, eventStore.getEventCount())
        assertEquals(1, eventStore.getUnconsumedEvents().size)
        val tempArtifacts = tempPath.walkTopDown()
            .filter { it.isFile }
            .joinToString("\n") { it.readText() }
        assertFalse(tempArtifacts.contains("AtomicRecovery"))

        // Remove the obstacle and retry - the rewrite now succeeds.
        tempPath.deleteRecursively()
        eventStore.markEventConsumed(eventId)

        assertFalse(tempPath.exists())
        assertTrue(eventsFile.readText().contains("AtomicRecovery"))
        assertEquals(1, eventStore.getEventCount())
        assertEquals(0, eventStore.getUnconsumedEvents().size)
    }

    @Test
    fun testExecutionHistorySaveAndGet() = runTest {
        val record = ExecutionRecord(
            id = "rec-1",
            chainId = "chain-1",
            status = ExecutionStatus.SUCCESS,
            startedAtMs = 1000L,
            endedAtMs = 2000L,
            durationMs = 1000L,
            totalSteps = 1,
            completedSteps = 1,
            failedStep = null,
            errorMessage = null,
            retryCount = 0,
            platform = "android",
            workerClassNames = listOf("Worker1")
        )

        historyStore.save(record)
        
        val records = historyStore.getRecords(10)
        assertEquals(1, records.size)
        assertEquals("rec-1", records[0].id)
    }

    @Test
    fun testExecutionHistoryClear() = runTest {
        historyStore.save(ExecutionRecord(
            id = "rec-1", chainId = "c1", status = ExecutionStatus.SUCCESS, 
            startedAtMs = 1L, endedAtMs = 2L, durationMs = 1L, totalSteps = 1, 
            completedSteps = 1, failedStep = null, errorMessage = null, retryCount = 0, 
            platform = "android", workerClassNames = listOf("W1")
        ))
        
        assertEquals(1, historyStore.getRecords(10).size)
        historyStore.clear()
        assertEquals(0, historyStore.getRecords(10).size)
    }
}

/**
 * Rendezvous barrier: every party parks until the last one has arrived, so the
 * operations under test start at the same moment instead of running one after
 * another. It synchronizes the start only - it does not fix where inside the
 * critical section a coroutine ends up.
 * No timers, no polling - just a counter and a one-shot gate.
 */
private class Barrier(private val parties: Int) {

    private val arrived = AtomicInteger(0)
    private val gate = CompletableDeferred<Unit>()

    suspend fun await() {
        if (arrived.incrementAndGet() >= parties) {
            gate.complete(Unit)
        }
        gate.await()
    }
}
