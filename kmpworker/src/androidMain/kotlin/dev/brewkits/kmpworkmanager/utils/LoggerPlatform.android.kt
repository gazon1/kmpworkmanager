package dev.brewkits.kmpworkmanager.utils

import android.util.Log

/**
 * Android implementation of Logger using Android's Log system
 *
 * The caller's tag is used as the Logcat tag, so records can be filtered the same way the
 * library's own [dev.brewkits.kmpworkmanager.utils.LogTags] suggest. The original throwable is
 * handed to Logcat as a throwable, not as pre-rendered text: Logcat then renders the stack trace
 * itself and keeps the record attached to the failing call.
 */
internal actual object LoggerPlatform {
    actual fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
        when (level) {
            Logger.Level.VERBOSE -> Log.v(tag, message, throwable)
            Logger.Level.DEBUG_LEVEL -> Log.d(tag, message, throwable)
            Logger.Level.INFO -> Log.i(tag, message, throwable)
            Logger.Level.WARN -> Log.w(tag, message, throwable)
            Logger.Level.ERROR -> Log.e(tag, message, throwable)
        }
    }
}


/** A JVM service provider so legacy logging works even before facade initialization. */
internal class AndroidLogSink : PlatformLogSink {
    override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) =
        LoggerPlatform.log(level, tag, message, throwable)
}
