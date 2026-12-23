package dev.brewkits.kmpworkmanager.utils

internal expect object LoggerPlatform {
    fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?)
}
