package dev.brewkits.kmpworkmanager.sample

/**
 * The desktop target's platform description.
 *
 * There is no operating-system version to report on a desktop JVM - the honest answer is the
 * JVM the sample happens to run on, so a bug report says which runtime was used.
 */
class DesktopPlatform : Platform {
    override val name: String =
        "Desktop (JVM " + (System.getProperty("java.version") ?: "unknown") + ")"
}

actual fun getPlatform(): Platform = DesktopPlatform()

