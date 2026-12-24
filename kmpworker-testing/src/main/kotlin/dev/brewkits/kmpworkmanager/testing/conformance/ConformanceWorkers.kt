package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation

/**
 * What the suite observed about the workers it ran.
 *
 * The probe is the deterministic channel between the suite and the workers: a test waits for
 * a signal instead of sleeping, so the outcome does not depend on how fast the machine is.
 */
@Suppress("TooManyFunctions") // The probe is the observation channel of the suite.
class ConformanceProbe {
    private val lock = Any()
    private val startedTasks = mutableListOf<String>()
    private val finishedTasks = mutableListOf<String>()
    private val cancelledTasks = mutableListOf<String>()
    private val closedTasks = mutableListOf<String>()
    private val startedSignals = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val cancelledSignals = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Records that the worker of [taskId] started. */
    fun onStarted(taskId: String) = synchronized(lock) {
        startedTasks += taskId
        startedSignals.getOrPut(taskId) { CompletableDeferred() }.complete(Unit)
    }

    /** Records that the worker of [taskId] finished. */
    fun onFinished(taskId: String) = synchronized(lock) {
        finishedTasks += taskId
    }

    /** Records that the worker of [taskId] observed a cancellation. */
    fun onCancelled(taskId: String) = synchronized(lock) {
        cancelledTasks += taskId
        cancelledSignals.getOrPut(taskId) { CompletableDeferred() }.complete(Unit)
    }

    /** Records that the worker of [taskId] was closed. */
    fun onClosed(taskId: String) = synchronized(lock) {
        closedTasks += taskId
    }

    /** How often the worker of [taskId] started. */
    fun startCount(taskId: String): Int = synchronized(lock) { startedTasks.count { it == taskId } }

    /** How often the worker of [taskId] finished. */
    fun finishCount(taskId: String): Int = synchronized(lock) { finishedTasks.count { it == taskId } }

    /** How often the worker of [taskId] observed a cancellation. */
    fun cancelCount(taskId: String): Int = synchronized(lock) { cancelledTasks.count { it == taskId } }

    /** How often the worker of [taskId] was closed. */
    fun closeCount(taskId: String): Int = synchronized(lock) { closedTasks.count { it == taskId } }

    /** The task ids in the order their workers started. */
    fun startedOrder(): List<String> = synchronized(lock) { startedTasks.toList() }

    /** Waits until the worker of [taskId] started. */
    suspend fun awaitStarted(taskId: String) {
        val signal = synchronized(lock) { startedSignals.getOrPut(taskId) { CompletableDeferred() } }
        signal.await()
    }

    /** Waits until the worker of [taskId] observed a cancellation. */
    suspend fun awaitCancelled(taskId: String) {
        val signal = synchronized(lock) { cancelledSignals.getOrPut(taskId) { CompletableDeferred() } }
        signal.await()
    }
}

/**
 * The workers the conformance suite runs.
 *
 * They are deterministic on purpose: the input of a worker is the id of the task it belongs
 * to, so a test can tell the runs of two tasks apart without a scheduler of its own.
 */
object ConformanceWorkers {
    /** A worker that succeeds and reports the id of its task. */
    const val SUCCESS: String = "conformance.success"

    /** A worker that fails terminally. */
    const val FAILURE: String = "conformance.failure"

    /** A worker that asks for a retry. */
    const val RETRY: String = "conformance.retry"

    /** A worker that runs until it is cancelled. */
    const val BLOCKING: String = "conformance.blocking"

    /** A worker that reports progress before it succeeds. */
    const val PROGRESS: String = "conformance.progress"

    /** The first step of a chain. */
    const val CHAIN_FIRST: String = "conformance.chain.first"

    /** The second step of a chain. */
    const val CHAIN_SECOND: String = "conformance.chain.second"
}

/** The worker factory the conformance suite runs the backends with. */
class ConformanceWorkerFactory(private val probe: ConformanceProbe) : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? = when (workerClassName) {
        ConformanceWorkers.SUCCESS -> TaskWorker(probe, WorkerResult.Success("done"))
        ConformanceWorkers.FAILURE -> TaskWorker(probe, WorkerResult.Failure("the conformance worker failed"))
        ConformanceWorkers.RETRY -> TaskWorker(probe, WorkerResult.Retry("the conformance worker asks for a retry"))
        ConformanceWorkers.PROGRESS -> ProgressWorker(probe)
        ConformanceWorkers.BLOCKING -> BlockingWorker(probe)
        ConformanceWorkers.CHAIN_FIRST -> TaskWorker(probe, WorkerResult.Success("first"))
        ConformanceWorkers.CHAIN_SECOND -> TaskWorker(probe, WorkerResult.Success("second"))
        else -> null
    }
}

/** A worker that returns a fixed outcome and reports the id of its task. */
private class TaskWorker(
    probe: ConformanceProbe,
    private val outcome: WorkerResult
) : ProbeWorker(probe) {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val taskId = input.orEmpty()
        remember(taskId)
        probe.onStarted(taskId)
        val result = when (outcome) {
            is WorkerResult.Success -> outcome.copy(message = "done:$taskId")
            else -> outcome
        }
        probe.onFinished(taskId)
        return result
    }

}

/** A worker that reports progress before it succeeds. */
private class ProgressWorker(probe: ConformanceProbe) : ProbeWorker(probe) {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val taskId = input.orEmpty()
        remember(taskId)
        probe.onStarted(taskId)
        env.progressListener?.onProgressUpdate(WorkerProgress(progress = 50, message = "halfway"))
        probe.onFinished(taskId)
        return WorkerResult.Success("done:$taskId")
    }
}

/** A worker that runs until it is cancelled. */
private class BlockingWorker(probe: ConformanceProbe) : ProbeWorker(probe) {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val taskId = input.orEmpty()
        remember(taskId)
        probe.onStarted(taskId)
        try {
            awaitCancellation()
        } finally {
            probe.onCancelled(taskId)
        }
    }
}

/**
 * The common part of the suite's workers: the task id of the run and the close of the worker
 * are part of the lifecycle the suite checks.
 */
private abstract class ProbeWorker(protected val probe: ConformanceProbe) : Worker {
    private var taskId: String? = null

    /** Remembers the id of the task this worker instance runs. */
    fun remember(id: String) {
        taskId = id
    }

    override fun close() {
        taskId?.let { probe.onClosed(it) }
    }
}
