package dev.brewkits.kmpworkmanager.sample

import dev.brewkits.kmpworkmanager.sample.utils.LogTags
import dev.brewkits.kmpworkmanager.sample.utils.Logger

/**
 * Desktop has no system notification centre the sample can post to. The message goes to the
 * log instead, which is the only user-visible surface a plain JVM window has - it is not
 * silently swallowed.
 */
actual fun showNotification(title: String, body: String) {
    Logger.i(LogTags.UI, "[notification] " + title + " - " + body)
}

