package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

@Entity(tableName = "app_note")
data class AppNote(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "body") val body: String,
)
