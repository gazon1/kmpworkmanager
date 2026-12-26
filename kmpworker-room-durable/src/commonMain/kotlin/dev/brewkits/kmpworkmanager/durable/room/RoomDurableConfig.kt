package dev.brewkits.kmpworkmanager.durable.room

/**
 * The configuration of the Room-backed durable backend.
 *
 * The caller owns the RoomDatabase; the backend closes only its own resources and never closes
 * the database or deletes committed work.
 */
data class RoomDurableConfig(
    /**
     * The legacy db-scheduler table that a database upgraded from the shipped JVM backend may
     * still carry. Only rows under the `kmp-work` task name are adopted; foreign rows are left
     * untouched. The legacy table is never dropped.
     */
    val legacySchedulerTable: String = SchedulerSchema.LEGACY_SCHEDULER_TABLE,

    /** How often the engine polls for due work. */
    val pollingIntervalMs: Long = 200L,

    /** How often a running execution reports its heartbeat. */
    val heartbeatIntervalMs: Long = 1_000L,

    /**
     * How many missed heartbeats make the engine consider an execution dead. The claim lease is
     * `heartbeatIntervalMs * missedHeartbeatsLimit`.
     */
    val missedHeartbeatsLimit: Int = 4,

    /**
     * How long the single-owner lease lasts. The default is twice the claim lease: a crashed
     * owner is replaced after the lease expires, while a live second owner is refused.
     */
    val ownerLeaseDurationMs: Long? = null,

    /** How long close() waits for running workers before cancelling them. */
    val shutdownMaxWaitMs: Long = 5_000L,

    /** The retry ceiling used when a request does not carry one. */
    val defaultMaxRetries: Int = 3,

    /** The default missed-run policy of a periodic registration. */
    val defaultMissedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),

    /** The maximum number of executions that may run at the same time in one engine. */
    val maxConcurrentExecutions: Int = 1,

    /** How many finished execution records are retained for awaitExecution/history. */
    val executionRetention: Int = 500,

    /** How many due candidates one claim transaction inspects. */
    val maxExecutionsPerPoll: Int = 8,

    /** The clock the backend reads the current time from. */
    val clock: DurableClock = DurableClock { platformEpochMillis() },

    /** The platform identifier written into execution history records. */
    val platformName: String = "room-durable"
) {
    /** The claim lease duration in milliseconds. */
    val leaseDurationMs: Long
        get() = (heartbeatIntervalMs.coerceAtLeast(1L) * missedHeartbeatsLimit.coerceAtLeast(1))
            .coerceAtLeast(1L)
}
