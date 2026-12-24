package sample.jitpack

import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker

// Compiles representative JVM consumer source against the published Core, the in-process
// JVM backend, the durable backend and the HTTP workers.
object JvmConsumerProbe {
    val trigger: TaskTrigger = TaskTrigger.OneTime(initialDelayMs = 0)
    val backendTypes = listOf(
        BackendRuntime::class,
        JvmBackend::class,
        DurableJvmBackend::class,
        HttpRequestWorker::class,
    )
}
