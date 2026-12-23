package dev.brewkits.kmpworkmanager.sample.background.workers

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.sample.utils.LogTags
import dev.brewkits.kmpworkmanager.sample.utils.Logger
import kotlinx.coroutines.delay
import kotlin.math.sqrt

/**
 * The desktop sample's workers.
 *
 * They implement the portable Core SPI ([Worker]) rather than the Android-only
 * [dev.brewkits.kmpworkmanager.background.domain.AndroidWorker], because the desktop target
 * runs on the JVM backend, which knows nothing about Android.
 */
class SyncDesktopWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val steps = listOf("Fetching data", "Processing", "Saving")
        for ((index, step) in steps.withIndex()) {
            Logger.d(LogTags.WORKER, "Desktop: [" + step + "] " + (index + 1) + "/" + steps.size)
            delay(400)
        }
        TaskEventBus.emit(
            TaskCompletionEvent(taskName = "Sync", success = true, message = "Data synced successfully")
        )
        return WorkerResult.Success(message = "Data synced successfully")
    }
}

class UploadDesktopWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val totalSize = 100
        var uploaded = 0
        while (uploaded < totalSize) {
            delay(300)
            uploaded += 10
            Logger.d(LogTags.WORKER, "Desktop: Upload progress: " + uploaded + "/" + totalSize + " MB")
            env.progressListener?.onProgressUpdate(
                WorkerProgress(progress = (uploaded * 100) / totalSize, message = "$uploaded/$totalSize MB")
            )
        }
        val message = "Uploaded " + totalSize + "MB successfully"
        TaskEventBus.emit(TaskCompletionEvent(taskName = "Upload", success = true, message = message))
        return WorkerResult.Success(message = message)
    }
}

class HeavyProcessingDesktopWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val primes: List<Int> = (2..10000).filter { candidate ->
            candidate >= 2 && (2..sqrt(candidate.toDouble()).toInt()).none { candidate % it == 0 }
        }
        delay(500)
        val message = "Calculated " + primes.size + " primes"
        TaskEventBus.emit(
            TaskCompletionEvent(taskName = "Heavy Processing", success = true, message = message)
        )
        return WorkerResult.Success(message = message)
    }
}

class CleanupDesktopWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        delay(200)
        val message = "Cleaned up temporary files"
        TaskEventBus.emit(TaskCompletionEvent(taskName = "Cleanup", success = true, message = message))
        return WorkerResult.Success(message = message)
    }
}

/**
 * The remaining sample workers share one implementation: on the desktop target they all
 * demonstrate the same thing - a scheduled task running on the JVM backend - so the sample
 * stays readable instead of growing ten near-identical classes.
 */
class GenericDesktopWorker(private val label: String) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        delay(250)
        val message = label + " finished on the desktop JVM backend"
        TaskEventBus.emit(TaskCompletionEvent(taskName = label, success = true, message = message))
        return WorkerResult.Success(message = message)
    }
}

