package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

object RoomDatabaseFactory {
    fun builder(file: File): RoomDatabase.Builder<AppDatabase> =
        Room.databaseBuilder<AppDatabase>(name = file.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)

    fun open(file: File): AppDatabase = builder(file).build()
}
