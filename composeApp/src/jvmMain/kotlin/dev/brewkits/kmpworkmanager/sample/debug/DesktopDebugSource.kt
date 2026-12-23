package dev.brewkits.kmpworkmanager.sample.debug

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.kind

/**
 * Reads the desktop sample's task list from the JVM backend through the scheduler SPI.
 *
 * The JVM backend keeps its task table in the consumer's own process, so this list is exactly
 * as durable as the process - it disappears when the sample exits, and the sample says so
 * rather than implying a durable queue.
 */
class DesktopDebugSource(
    private val scheduler: BackgroundTaskScheduler
) : DebugSource {

    override suspend fun getTasks(): List<DebugTaskInfo> {
        val queried = scheduler.queryTasks()
        return queried.map { task ->
            DebugTaskInfo(
                id = task.id,
                type = "JVM",
                status = task.state.kind.name,
                workerClassName = task.id,
                isPeriodic = false,
                isChain = false
            )
        }
    }
}

