package dev.brewkits.kmpworkmanager.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeFalse
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class AndroidPersistenceTest {

    private lateinit var context: Context
    private lateinit var eventStore: AndroidEventStore
    private lateinit var historyStore: AndroidExecutionHistoryStore
    private lateinit var testFilesDir: File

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
        assumeFalse(
            "Root bypasses directory write-permission failure injection",
            "root" == System.getProperty("user.name")
        )

        val eventId = eventStore.saveEvent(TaskCompletionEvent("AtomicRecovery", true, "original"))
        val eventsDir = File(testFilesDir, "events")
        val eventsFile = File(eventsDir, "events.jsonl")
        val tempFile = File(eventsDir, "events.jsonl.tmp")
        val originalContent = eventsFile.readText()

        eventsDir.setWritable(false, false)
        try {
            eventStore.markEventConsumed(eventId)

            assertEquals(originalContent, eventsFile.readText())
            assertFalse(tempFile.exists())
            assertEquals(1, eventStore.getEventCount())
            assertEquals(1, eventStore.getUnconsumedEvents().size)
        } finally {
            eventsDir.setWritable(true, true)
        }

        eventStore.markEventConsumed(eventId)

        assertFalse(tempFile.exists())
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
