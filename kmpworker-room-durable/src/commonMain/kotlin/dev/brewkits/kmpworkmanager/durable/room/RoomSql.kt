package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.PooledConnection
import androidx.room3.RoomDatabase
import androidx.room3.executeSQL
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

/**
 * Runs a DML statement and returns the exact affected-row count through SQLite's `changes()`.
 *
 * The count is what makes a guarded update a fence: a stale owner matches zero rows and
 * therefore mutates nothing.
 */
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
    map: (SQLiteStatement) -> T
): List<T> = usePrepared(sql) { statement ->
    statement.bindAll(args)
    val rows = mutableListOf<T>()
    while (statement.step()) {
        rows += map(statement)
    }
    rows
}

internal suspend fun PooledConnection.scalarLong(sql: String, vararg args: Any?): Long? =
    queryRows(sql, *args) { it.getLong(0) }.firstOrNull()

internal suspend fun PooledConnection.scalarInt(sql: String, vararg args: Any?): Int? =
    queryRows(sql, *args) { it.getInt(0) }.firstOrNull()

internal suspend fun PooledConnection.tableExists(name: String): Boolean {
    val count = scalarInt(
        "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
        name
    ) ?: 0
    return count == 1
}

internal suspend fun PooledConnection.columnExists(table: String, column: String): Boolean =
    queryRows("PRAGMA table_info($table)") { it.getText(1) }.any { it == column }

internal suspend fun PooledConnection.addColumnIfMissing(table: String, column: String, definition: String) {
    if (columnExists(table, column)) return
    execSql("ALTER TABLE $table ADD COLUMN $column $definition")
}

/**
 * Runs [block] in one Room IMMEDIATE write transaction on the caller-owned database.
 *
 * Every scheduler transition goes through this helper. Room owns the transaction and the
 * connection; the connection is released before the callback returns, so no worker ever runs
 * while a Room connection or transaction is held.
 */
internal suspend fun <R> RoomDatabase.schedulerWrite(block: suspend (PooledConnection) -> R): R =
    withWriteTransaction { block(this) }
