package example.jvmbackend

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRecurrenceRequest
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RunNowDisposition
import dev.brewkits.kmpworkmanager.backend.RunNowReceipt
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Consumes the published `dev.brewkits:kmpworkmanager-jvm` artifact.
 *
 * The point of this sample is the boundary: a plain JVM project, no Android SDK, no Apple
 * tooling, and the backend comes from Maven with the Core SPI transitively.
 */
class JvmBackendConsumerTest {

    @Test
    fun `a one-time task runs in the consumer process`() = runBlocking {
        val ran = CompletableDeferred<String?>()
        val runtime = BackendRuntime.create(
            backend = JvmBackend(),
            workerFactory = SampleWorkerFactory { ran.complete(it) },
        )
        try {
            val receipt = runtime.operations.enqueue(
                BackendTaskRequest(
                    id = "sync-once",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 0),
                    workerKey = "SyncWorker",
                    inputJson = "{\"page\":1}",
                )
            )
            assertIs<BackendResult.Success<*>>(receipt)
            val input = withTimeout(10_000) { ran.await() }
            assertEquals("{\"page\":1}", input)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a periodic task runs immediately and keeps its schedule`() = runBlocking {
        val runs = mutableListOf<String?>()
        val first = CompletableDeferred<Unit>()
        val runtime = BackendRuntime.create(
            backend = JvmBackend(),
            workerFactory = SampleWorkerFactory { input ->
                synchronized(runs) { runs.add(input) }
                first.complete(Unit)
            },
        )
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest(
                    id = "sync-periodic",
                    trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, runImmediately = true),
                    workerKey = "SyncWorker",
                )
            )
            assertIs<BackendResult.Success<*>>(result)
            withTimeout(10_000) { first.await() }
            assertEquals(1, synchronized(runs) { runs.size })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `runNow executes a scheduled task without touching its schedule`() = runBlocking {
        val ran = CompletableDeferred<Unit>()
        val backend = JvmBackend()
        val runtime = BackendRuntime.create(
            backend = backend,
            workerFactory = SampleWorkerFactory { ran.complete(Unit) },
        )
        try {
            // Armed far in the future, so only the immediate run can produce the execution.
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = "sync-later",
                    trigger = TaskTrigger.OneTime(initialDelayMs = 60 * 60 * 1000L),
                    workerKey = "SyncWorker",
                )
            )
            val now = backend.runNow("sync-later")
            val receipt = assertIs<BackendResult.Success<RunNowReceipt>>(now)
            assertEquals(RunNowDisposition.STARTED, receipt.value.disposition)
            withTimeout(10_000) { ran.await() }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `an operating-system constraint is rejected instead of ignored`() = runBlocking {
        val runtime = BackendRuntime.create(
            backend = JvmBackend(),
            workerFactory = SampleWorkerFactory(),
        )
        try {
            val result = runtime.operations.enqueue(
                BackendTaskRequest(
                    id = "sync-online",
                    trigger = TaskTrigger.OneTime(),
                    workerKey = "SyncWorker",
                    constraints = Constraints(requiresNetwork = true),
                )
            )
            val unsupported = assertIs<BackendResult.Unsupported>(result)
            assertEquals(BackendCapability.NETWORK_CONSTRAINTS, unsupported.capability)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a run-now during a recurring execution is queued behind it`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val runs = AtomicInteger(0)
        val backend = JvmBackend()
        val runtime = BackendRuntime.create(
            backend = backend,
            workerFactory = SampleWorkerFactory {
                val count = runs.incrementAndGet()
                started.complete(Unit)
                if (count > 1) second.complete(Unit)
                // The worker stays inside the backend until the test lets it go, so the
                // run-nows below arrive while an execution is really in flight.
                release.await()
            },
        )
        try {
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = "sync-periodic",
                    trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L, runImmediately = true),
                    workerKey = "SyncWorker",
                )
            )
            withTimeout(10_000) { started.await() }

            // The recurring execution is in flight: the run-nows are queued behind it - no
            // second execution starts next to the running one.
            val firstReceipt = assertIs<BackendResult.Success<RunNowReceipt>>(backend.runNow("sync-periodic"))
            val secondReceipt = assertIs<BackendResult.Success<RunNowReceipt>>(backend.runNow("sync-periodic"))
            assertEquals(RunNowDisposition.QUEUED, firstReceipt.value.disposition)
            // The second request is coalesced into the follow-up the first one reserved.
            assertEquals(firstReceipt.value.executionId, secondReceipt.value.executionId)
            assertEquals(1, runs.get(), "a run-now executed the worker twice at once")

            // Once the recurring execution is over, the two run-nows produce exactly one
            // more run.
            release.countDown()
            withTimeout(10_000) { second.await() }
            assertEquals(2, runs.get(), "the queued run-nows did not coalesce into one run")
        } finally {
            release.countDown()
            runtime.close()
        }
    }

    @Test
    fun `closing the backend leaves the caller's scope alive`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val backend = JvmBackend(scope = scope)
            val runtime = BackendRuntime.create(backend = backend, workerFactory = SampleWorkerFactory())
            runtime.close()
            assertTrue(scope.isActive, "closing the backend cancelled the caller-owned scope")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a recurring task is armed with the published recurrence contract`() = runBlocking {
        val backend = JvmBackend()
        val runtime = BackendRuntime.create(
            backend = backend,
            workerFactory = SampleWorkerFactory(),
        )
        try {
            // The calendar contract comes from the published Core artifact: the rule, the zone
            // and the request are all Core's, and the backend only keeps the timer.
            val receipt = backend.enqueueRecurrence(
                BackendRecurrenceRequest(
                    id = "nightly",
                    rule = RecurrenceRule.Daily(3, 0),
                    zone = TimeZone.of("Europe/Berlin"),
                    workerKey = "SyncWorker",
                )
            )
            assertIs<BackendResult.Success<*>>(receipt)
            assertTrue(
                runtime.backendCapabilities.supports(BackendCapability.CALENDAR_RECURRENCE),
                "the published backend does not declare the recurrence it implements"
            )
        } finally {
            runtime.close()
        }
    }
}
