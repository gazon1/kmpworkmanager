package dev.brewkits.kmpworkmanager.sample.di

import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.sample.background.workers.CleanupDesktopWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.GenericDesktopWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.HeavyProcessingDesktopWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.SyncDesktopWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.UploadDesktopWorker
import dev.brewkits.kmpworkmanager.sample.debug.DesktopDebugSource
import dev.brewkits.kmpworkmanager.sample.debug.DebugSource
import dev.brewkits.kmpworkmanager.workers.HttpWorkerRegistry
import org.koin.dsl.module

/**
 * The desktop sample's worker factory.
 *
 * The built-in HTTP workers come first (they are published by kmpworker-http and are the
 * same workers the Android sample uses), then the sample's own desktop workers.
 */
class DesktopWorkerFactory : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? {
        HttpWorkerRegistry.createWorker(workerClassName)?.let { return it }
        return when (workerClassName.substringAfterLast('.')) {
            "SyncWorker" -> SyncDesktopWorker()
            "UploadWorker" -> UploadDesktopWorker()
            "HeavyProcessingWorker" -> HeavyProcessingDesktopWorker()
            "CleanupWorker" -> CleanupDesktopWorker()
            "DatabaseWorker",
            "NetworkRetryWorker",
            "ImageProcessingWorker",
            "LocationSyncWorker",
            "BatchUploadWorker",
            "AnalyticsWorker" -> GenericDesktopWorker(workerClassName.substringAfterLast('.'))
            else -> null
        }
    }
}

/**
 * The desktop Koin module.
 *
 * The scheduler is the JVM backend wrapped in the shared scheduler SPI, so the common UI
 * code talks to exactly the same interface it talks to on Android - only the backend differs.
 */
fun desktopModule(runtime: BackendRuntime) = module {
    single<BackgroundTaskScheduler> { dev.brewkits.kmpworkmanager.jvm.JvmTaskScheduler(runtime) }
    single<DebugSource> { DesktopDebugSource(get()) }
}

