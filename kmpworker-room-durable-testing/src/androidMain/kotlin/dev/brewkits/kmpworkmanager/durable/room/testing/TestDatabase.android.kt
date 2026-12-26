package dev.brewkits.kmpworkmanager.durable.room.testing

import java.io.File

internal actual fun testDatabasePath(name: String): String {
    val dir = File(System.getProperty("java.io.tmpdir"), "kmpworker-room-durable-android-tests")
    dir.mkdirs()
    return File(dir, "$name-${System.nanoTime()}.db").absolutePath
}

internal actual fun deleteTestDatabase(path: String) {
    runCatching { File(path).delete() }
}
