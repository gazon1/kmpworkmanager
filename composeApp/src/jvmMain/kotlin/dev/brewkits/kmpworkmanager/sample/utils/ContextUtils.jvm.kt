package dev.brewkits.kmpworkmanager.sample.utils

import androidx.compose.runtime.Composable

/**
 * The desktop "context" is the sample's working directory holder - a plain object the
 * platform-specific helpers use to resolve file paths. The Android implementation returns the
 * Android Context, which is why the shared signature is [Any].
 */
class DesktopContext(val workingDirectory: java.io.File)

@Composable
actual fun getPlatformContext(): Any = DesktopContext(desktopWorkingDirectory())

/** A per-user working directory for the sample's demo files. */
fun desktopWorkingDirectory(): java.io.File =
    java.io.File(System.getProperty("user.home"), ".kmpworkmanager-sample").apply { mkdirs() }

