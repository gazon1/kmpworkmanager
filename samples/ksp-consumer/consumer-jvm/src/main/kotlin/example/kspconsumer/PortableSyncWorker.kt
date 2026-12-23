package example.kspconsumer

import dev.brewkits.kmpworkmanager.annotations.Worker as WorkerAnnotation
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

/**
 * A portable worker: it only depends on the Core SPI, so the same class works with the
 * Android facade and with the JVM backend. KSP turns this into a factory entry in
 * `dev.brewkits.kmpworkmanager.generated.WorkerFactoryGenerated`.
 */
@WorkerAnnotation(name = "PortableSyncWorker")
class PortableSyncWorker : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success("synced: ${input ?: "<none>"}")
}
