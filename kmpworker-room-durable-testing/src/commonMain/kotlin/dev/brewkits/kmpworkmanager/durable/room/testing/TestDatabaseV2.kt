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
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL

/** The version 2 shape of the application entity: version 2 adds the priority column. */
@Entity(tableName = "test_note")
data class TestNoteV2(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "body") val body: String,
    @ColumnInfo(name = "priority") val priority: Int = 0
)

@Dao
interface TestNoteDaoV2 {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(note: TestNoteV2)

    @Query("SELECT * FROM test_note WHERE id = :id")
    suspend fun find(id: String): TestNoteV2?
}

@Database(
    entities = [TestNoteV2::class],
    version = 2,
    exportSchema = false
)
abstract class TestDatabaseV2 : RoomDatabase() {
    abstract fun noteDao(): TestNoteDaoV2
}

/** The explicit v1 -> v2 Room migration used by the Room migration tests. */
val TEST_MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE test_note ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
    }
}

/** Opens the v2 database over [path] with an explicit migration (or a destructive fallback). */
fun openTestDatabaseV2(
    path: String,
    driver: SQLiteDriver,
    migrate: Boolean = true
): TestDatabaseV2 {
    val builder = Room.databaseBuilder<TestDatabaseV2>(name = path)
        .setDriver(driver)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
    if (migrate) {
        return builder.addMigrations(TEST_MIGRATION_1_2).build()
    }
    return builder.fallbackToDestructiveMigration(dropAllTables = false).build()
}

/** Opens the v2 database with the prohibited all-tables destructive fallback. */
fun openTestDatabaseV2DestructiveAllTables(path: String, driver: SQLiteDriver): TestDatabaseV2 =
    Room.databaseBuilder<TestDatabaseV2>(name = path)
        .setDriver(driver)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()
