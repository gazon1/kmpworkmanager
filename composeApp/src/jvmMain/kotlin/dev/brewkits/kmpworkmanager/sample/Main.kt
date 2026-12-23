package dev.brewkits.kmpworkmanager.sample

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import dev.brewkits.kmpworkmanager.sample.di.DesktopWorkerFactory
import dev.brewkits.kmpworkmanager.sample.di.desktopModule
import dev.brewkits.kmpworkmanager.sample.di.initKoin
import kotlinx.coroutines.runBlocking

/**
 * The desktop entry point.
 *
 * The desktop sample runs on the JVM backend (dev.brewkits:kmpworkmanager-jvm): the tasks
 * it schedules run inside this process, on the JVM's own threads. It does not claim -
 * and cannot have - the Android backend's guarantees: nothing here survives the process,
 * and no operating system wakes it to run a task later.
 */
fun main() {
    val runtime = runBlocking {
        BackendRuntime.create(
            backend = JvmBackend(),
            workerFactory = DesktopWorkerFactory()
        )
    }

    initKoin {
        modules(desktopModule(runtime))
    }

    application {
        Window(
            onCloseRequest = {
                runBlocking { runtime.close() }
                exitApplication()
            },
            title = "KMP WorkManager Sample (Desktop)",
            state = rememberWindowState()
        ) {
            App()
        }
    }
}

