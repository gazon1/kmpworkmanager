package example.jvmdurable

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

/** A worker with the shape a real one has: it checks cancellation and reports a result. */
class SyncWorker(private val onRun: (String?) -> Unit = {}) : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        if (env.isCancelled()) return WorkerResult.Failure("Cancelled before the work started")
        onRun(input)
        return WorkerResult.Success("Synced")
    }
}

/** Maps the worker keys used in the requests to the worker implementations. */
class SampleWorkerFactory(private val onRun: (String?) -> Unit = {}) : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? = when (workerClassName) {
        "SyncWorker" -> SyncWorker(onRun)
        else -> null
    }
}
