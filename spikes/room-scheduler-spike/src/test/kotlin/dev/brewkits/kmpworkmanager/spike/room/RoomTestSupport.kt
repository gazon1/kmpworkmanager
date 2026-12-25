package dev.brewkits.kmpworkmanager.spike.room

import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import java.io.File

data class OpenedRoom(
    val db: AppDatabase,
    val engine: RoomSchedulerEngine,
)

object RoomTestSupport {
    fun workDir(name: String): File {
        val root = File(System.getProperty("room.workDir") ?: "build/room-spike-work")
        val dir = File(root, name)
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    fun dbFile(name: String): File = File(workDir(name), "consumer.db")

    fun builder(file: File): RoomDatabase.Builder<AppDatabase> = RoomDatabaseFactory.builder(file)

    fun builder(file: File, journalMode: RoomDatabase.JournalMode): RoomDatabase.Builder<AppDatabase> =
        RoomDatabaseFactory.builder(file).setJournalMode(journalMode)

    fun open(file: File): AppDatabase = builder(file).build()

    suspend fun openInitialized(
        file: File,
        clock: SpikeClock,
        hooks: EngineHooks = EngineHooks(),
        leaseMs: Long = RoomSchedulerEngine.DEFAULT_LEASE_MS,
    ): OpenedRoom {
        val db = open(file)
        SchedulerSchema.ensureSchema(db)
        return OpenedRoom(db, RoomSchedulerEngine(db, clock, leaseMs, hooks))
    }
}

suspend fun RoomSchedulerEngine.registerOk(request: WorkRegistration): RegistrationReceipt {
    return when (val result = register(request)) {
        is BackendResult.Success -> result.value
        else -> error("registration failed for ${request.id}: $result")
    }
}

suspend fun RoomSchedulerEngine.registerNew(
    id: String,
    dueAtMs: Long,
    policy: ExistingPolicy = ExistingPolicy.KEEP,
    workerKey: String = "Worker",
    payloadJson: String = """{"id":"$id"}""",
    isIdempotent: Boolean = true,
    maxRetries: Int = 0,
): RegistrationReceipt = registerOk(
    WorkRegistration(
        id = id,
        workerKey = workerKey,
        payloadJson = payloadJson,
        initialDueAtMs = dueAtMs,
        isIdempotent = isIdempotent,
        maxRetries = maxRetries,
        policy = policy,
    ),
)

suspend fun rawInt(db: RoomDatabase, sql: String, vararg args: Any?): Int? {
    return db.useReaderConnection { connection -> connection.scalarInt(sql, *args) }
}

suspend fun rawLong(db: RoomDatabase, sql: String, vararg args: Any?): Long? {
    return db.useReaderConnection { connection -> connection.scalarLong(sql, *args) }
}

suspend fun rawRows(db: RoomDatabase, sql: String, vararg args: Any?): List<String> {
    return db.useReaderConnection { connection ->
        connection.queryRows(sql, *args) { statement -> statement.getText(0) }
    }
}
