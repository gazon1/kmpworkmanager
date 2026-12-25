package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.Database
import androidx.room3.RoomDatabase

@Database(
    entities = [AppNote::class],
    version = 1,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun noteDao(): AppNoteDao
}
