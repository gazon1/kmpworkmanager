package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.sqlite.SQLiteStatement

internal fun SQLiteStatement.bindAll(args: Array<out Any?>) {
    clearBindings()
    args.forEachIndexed { index, value ->
        val position = index + 1
        when (value) {
            null -> bindNull(position)
            is String -> bindText(position, value)
            is Long -> bindLong(position, value)
            is Int -> bindLong(position, value.toLong())
            is Boolean -> bindLong(position, if (value) 1L else 0L)
            is ByteArray -> bindBlob(position, value)
            is Double -> bindDouble(position, value)
            else -> error("Unsupported bind value: ${value::class}")
        }
    }
}

internal suspend fun PooledConnection.execSql(sql: String) {
    executeSQL(sql)
}

/** Runs a DML statement and returns the affected-row count via SQLite's changes(). */
internal suspend fun PooledConnection.updateCount(sql: String, vararg args: Any?): Int {
    usePrepared(sql) { statement ->
        statement.bindAll(args)
        statement.step()
    }
    return usePrepared("SELECT changes()") { statement ->
        check(statement.step()) { "SELECT changes() returned no row" }
        statement.getInt(0)
    }
}

internal suspend fun <T> PooledConnection.queryRows(
    sql: String,
    vararg args: Any?,
    map: (SQLiteStatement) -> T,
): List<T> {
    return usePrepared(sql) { statement ->
        statement.bindAll(args)
        val rows = mutableListOf<T>()
        while (statement.step()) {
            rows += map(statement)
        }
        rows
    }
}

internal suspend fun PooledConnection.scalarLong(sql: String, vararg args: Any?): Long? {
    val rows = queryRows(sql, *args) { statement -> statement.getLong(0) }
    return rows.singleOrNull()
}

internal suspend fun PooledConnection.scalarInt(sql: String, vararg args: Any?): Int? {
    val rows = queryRows(sql, *args) { statement -> statement.getInt(0) }
    return rows.singleOrNull()
}

internal suspend fun <R> RoomDatabase.roomWriteTransaction(block: suspend (PooledConnection) -> R): R {
    return withWriteTransaction { block(this) }
}

internal suspend fun <R> RoomDatabase.useWriterSql(block: suspend (PooledConnection) -> R): R {
    return useWriterConnection { transactor -> block(transactor) }
}
