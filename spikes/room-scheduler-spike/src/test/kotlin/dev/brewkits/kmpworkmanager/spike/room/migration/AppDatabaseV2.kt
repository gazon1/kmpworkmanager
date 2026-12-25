package dev.brewkits.kmpworkmanager.spike.room.migration

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

@Entity(tableName = "app_note")
data class AppNoteV2(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "body") val body: String,
    @ColumnInfo(name = "priority", defaultValue = "0") val priority: Int,
)

@Dao
interface AppNoteV2Dao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(note: AppNoteV2)

    @Query("SELECT * FROM app_note WHERE id = :id")
    suspend fun find(id: String): AppNoteV2?

    @Query("SELECT COUNT(*) FROM app_note")
    suspend fun count(): Int
}

@Database(
    entities = [AppNoteV2::class],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabaseV2 : RoomDatabase() {
    abstract fun noteDao(): AppNoteV2Dao
}

val ROOM_MIGRATION_1_2: Migration = Migration(1, 2) { connection: SQLiteConnection ->
    connection.execSQL("ALTER TABLE app_note ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
}

val ROOM_FAILING_MIGRATION_1_2: Migration = Migration(1, 2) { connection: SQLiteConnection ->
    connection.execSQL("ALTER TABLE app_note ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
    throw IllegalStateException("injected Room migration failure")
}
