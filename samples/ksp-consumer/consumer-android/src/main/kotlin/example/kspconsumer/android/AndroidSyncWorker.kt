package example.kspconsumer.android

import dev.brewkits.kmpworkmanager.annotations.Worker as WorkerAnnotation
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

/**
 * An Android-only worker. KSP turns this into a factory entry in
 * `dev.brewkits.kmpworkmanager.generated.AndroidWorkerFactoryGenerated`.
 */
@WorkerAnnotation(name = "AndroidSyncWorker")
class AndroidSyncWorker : AndroidWorker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success("synced: ${input ?: "<none>"}")
}
