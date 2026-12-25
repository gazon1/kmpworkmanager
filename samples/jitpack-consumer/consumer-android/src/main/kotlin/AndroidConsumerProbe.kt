package sample.jitpack.android

import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker

// Compiles representative Android consumer source against the published Android facade,
// annotations and HTTP workers. Gradle Module Metadata must select the Android AAR variants
// plus the JVM Core variant transitively.
class AndroidConsumerWorker : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success("ok")
}

object AndroidConsumerProbe {
    val facade = KmpWorkManager::class
    val httpWorker = HttpRequestWorker::class
    val workerAnnotation = Worker::class
}
