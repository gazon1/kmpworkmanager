package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

@Dao
interface AppNoteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(note: AppNote)

    @Query("SELECT * FROM app_note WHERE id = :id")
    suspend fun find(id: String): AppNote?

    @Query("SELECT COUNT(*) FROM app_note")
    suspend fun count(): Int
}
