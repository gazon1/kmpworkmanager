package sample.jitpack

import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker

// Compiles representative JVM consumer source against the published Core, annotations,
// in-process JVM backend, durable backend and HTTP workers.
object JvmConsumerProbe {
    val trigger: TaskTrigger = TaskTrigger.OneTime(initialDelayMs = 0)
    val publishedTypes = listOf(
        BackendRuntime::class,
        JvmBackend::class,
        DurableJvmBackend::class,
        HttpRequestWorker::class,
        Worker::class,
    )
}
