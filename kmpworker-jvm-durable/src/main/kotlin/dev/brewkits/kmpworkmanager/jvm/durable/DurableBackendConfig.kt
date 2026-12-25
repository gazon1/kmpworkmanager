package dev.brewkits.kmpworkmanager.jvm.durable

import java.time.Clock
import java.time.Duration

/**
 * The configuration of the durable JVM backend.
 *
 * The backend owns **no** storage location: the caller supplies a caller-owned RoomDatabase
 * and stays its owner. The configuration therefore only describes *how* the backend talks to
 * the database it was given.
 */
data class DurableBackendConfig(
    /**
     * The legacy db-scheduler table that a database upgraded from a pre-Room release may still
     * carry. Only rows under the `kmp-work` task name are adopted; foreign rows are left
     * untouched and the legacy table is never dropped.
     */
    val tableName: String = "scheduled_tasks",

    /** How often the engine polls for due work. */
    val pollingInterval: Duration = Duration.ofMillis(200),

    /** How often a running task reports its heartbeat. */
    val heartbeatInterval: Duration = Duration.ofSeconds(1),

    /**
     * How many missed heartbeats make the engine consider a task dead.
     *
     * A claim lease is `heartbeatInterval * missedHeartbeatsLimit`; a crashed process is
     * recovered after the lease expires.
     */
    val missedHeartbeatsLimit: Int = 4,

    /** How long the engine may wait for its workers when the backend closes. */
    val shutdownMaxWait: Duration = Duration.ofSeconds(10),

    /** The retry ceiling used when a request does not carry one. */
    val defaultMaxRetries: Int = 3,

    /** The clock the backend reads the current time from. */
    val clock: Clock = Clock.systemUTC(),

    /** The default missed-run policy of a periodic registration. */
    val missedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),

    /**
     * The maximum number of executions that may run at the same time in one process.
     *
     * The supported deployment model is **one backend owner per database**: the first release
     * does not coordinate two engine processes. A second live owner is refused explicitly; a
     * crashed owner is replaced after its owner lease expires.
     */
    val maxConcurrentExecutions: Int = 1
)
