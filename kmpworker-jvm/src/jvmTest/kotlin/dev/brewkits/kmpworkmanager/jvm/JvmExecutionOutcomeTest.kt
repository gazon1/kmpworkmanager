package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.RunNowOutcome
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * The outcomes of the JVM backend that the shared contract suite cannot reach.
 *
 * The suite drives a worker through the public API; the deadline of a task and the limits
 * of the process are rules of the backend itself, so they are tested here.
 */
class JvmExecutionOutcomeTest {

    /**
     * A worker that fails and asks for another attempt.
     *
     * The clock of the backend moves while the attempt runs: that is what makes the deadline
     * of the task pass *between* two attempts - the moment the work is stale and must not
     * run again.
     */
    private class FailingWorker(private val clock: MutableClock) : Worker {
        override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
            clock.advance(2_000L)
            return WorkerResult.Failure("the worker failed", shouldRetry = true)
        }
    }

    /** A clock the test moves by hand: no test waits for wall-clock time to pass. */
    private class MutableClock(private var now: Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        /** Moves the clock forward. */
        fun advance(millis: Long) {
            now += millis
        }
    }

    /**
     * An execution whose deadline passes between two attempts is skipped.
     *
     * A skip is not a failure: the work was never attempted again, because it had become
     * stale. The caller has to be able to tell the two apart.
     */
    @Test
    fun `an execution whose deadline passes is skipped`() = runTest {
        // The clock starts where the real one is: the deadline of the task has to be in the
        // future for the registration to be accepted.
        val clock = MutableClock(System.currentTimeMillis())
        val worker = FailingWorker(clock)
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope, clock = clock), factoryOf(worker))
        try {
            val scheduler = JvmTaskScheduler(runtime)
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = TASK_ID,
                    trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
                    workerKey = WORKER_KEY,
                    constraints = Constraints(maxRetries = 1, backoffDelayMs = 0),
                    deadlineEpochMillis = clock.millis() + 1_000L
                )
            )

            val outcome = scheduler.runNow(TASK_ID)
            check(outcome is RunNowOutcome.Started) {
                "A run-now request against an idle task must start an execution, was $outcome"
            }
            val executionId = (outcome as RunNowOutcome.Started).executionId

            val result = scheduler.awaitExecution(executionId)
            check(result is ExecutionOutcome.Skipped) {
                "An execution whose deadline passed must be skipped, was $result"
            }
        } finally {
            runtime.close()
        }
    }

    /**
     * The outcomes of the JVM backend live in the process: they are gone when it exits.
     *
     * A caller that comes back after the process was gone gets a defined answer - the
     * execution is unknown - instead of waiting for an outcome that will never arrive. A
     * consumer that needs its outcomes to survive the process needs the durable backend.
     */
    @Test
    fun `an execution of a lost process is unknown`() = runTest {
        val worker = FailingWorker(MutableClock(System.currentTimeMillis()))
        val runtime = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        val executionId = try {
            val scheduler = JvmTaskScheduler(runtime)
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = TASK_ID,
                    trigger = TaskTrigger.OneTime(initialDelayMs = 3_600_000L),
                    workerKey = WORKER_KEY
                )
            )
            val outcome = scheduler.runNow(TASK_ID)
            check(outcome is RunNowOutcome.Started) {
                "A run-now request against an idle task must start an execution, was $outcome"
            }
            (outcome as RunNowOutcome.Started).executionId
        } finally {
            // The process is gone: everything it knew about the execution is gone with it.
            runtime.close()
        }

        // The next process knows nothing about the execution any more.
        val reborn = BackendRuntime.create(JvmBackend(scope = backgroundScope), factoryOf(worker))
        try {
            val result = JvmTaskScheduler(reborn).awaitExecution(executionId)
            check(result is ExecutionOutcome.Unknown) {
                "An execution of a lost process must be unknown, was $result"
            }
        } finally {
            reborn.close()
        }
    }

    private fun factoryOf(worker: Worker) = object : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == WORKER_KEY) worker else null
    }

    private companion object {
        const val TASK_ID = "jvm-execution-outcome"
        const val WORKER_KEY = "JvmExecutionOutcomeWorker"
    }
}
