package dev.brewkits.kmpworkmanager.durable.room.testing

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteDriver

@Entity(tableName = "test_note")
data class TestNote(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "body") val body: String
)

@Dao
interface TestNoteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(note: TestNote)

    @Query("SELECT * FROM test_note WHERE id = :id")
    suspend fun find(id: String): TestNote?

    @Query("SELECT COUNT(*) FROM test_note")
    suspend fun count(): Int

    @Query("DELETE FROM test_note")
    suspend fun clear()
}

@Database(
    entities = [TestNote::class],
    version = 1,
    exportSchema = false
)
abstract class TestDatabase : RoomDatabase() {
    abstract fun noteDao(): TestNoteDao
}

internal expect fun testDatabasePath(name: String): String

internal expect fun deleteTestDatabase(path: String)

/** The path of a fresh database file for [name]. */
fun newTestDatabasePath(name: String): String {
    val path = testDatabasePath(name)
    deleteTestDatabase(path)
    return path
}

/** Opens a fresh file-backed Room database with an application entity and DAO. */
fun openTestDatabase(name: String, driver: SQLiteDriver): TestDatabase =
    reopenTestDatabase(newTestDatabasePath(name), driver)

/** Opens the same database path again (close/reopen and restart tests). */
fun reopenTestDatabase(path: String, driver: SQLiteDriver): TestDatabase =
    Room.databaseBuilder<TestDatabase>(name = path)
        .setDriver(driver)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .build()
