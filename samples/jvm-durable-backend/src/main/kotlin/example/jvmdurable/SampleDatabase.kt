package example.jvmdurable

import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * The consumer-owned RoomDatabase.
 *
 * The consumer builds, migrates and closes it. The durable backend uses the public Room
 * connection/transaction API to keep its scheduler-owned tables in this very database and
 * never closes it.
 */
@Entity(tableName = "sample_note")
data class SampleNote(
    @PrimaryKey val id: String,
    val body: String
)

@Database(entities = [SampleNote::class], version = 1, exportSchema = false)
abstract class SampleDatabase : RoomDatabase()

fun openSampleDatabase(path: String): SampleDatabase =
    Room.databaseBuilder<SampleDatabase>(name = path)
        .setDriver(BundledSQLiteDriver())
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .build()
