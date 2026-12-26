package example.roomdurable

import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import androidx.room3.RoomDatabase

/** The consumer's own Room entity and database: the scheduler shares this database. */
@Entity(tableName = "consumer_note")
data class ConsumerNote(
    @PrimaryKey val id: String,
    val body: String
)

@Database(entities = [ConsumerNote::class], version = 1, exportSchema = false)
abstract class ConsumerDatabase : RoomDatabase()
