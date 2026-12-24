package dev.brewkits.kmpworkmanager.jvm.durable

import java.time.Clock
import java.time.Duration

/**
 * The configuration of the durable JVM backend.
 *
 * The backend owns **no** storage location: the caller supplies a JDBC `DataSource` and stays
 * its owner. The configuration therefore only describes *how* the backend talks to the storage
 * it was given.
 */
data class DurableBackendConfig(
    /**
     * The name of the scheduler table.
     *
     * The table is created by the backend if it does not exist, because the scheduler engine
     * ships no DDL of its own. The name has to be a plain SQL identifier.
     */
    val tableName: String = DurableSchema.DEFAULT_SCHEDULER_TABLE,

    /**
     * The DDL of the scheduler table, when the consumer uses a database whose flavour is not the
     * SQLite one. `null` means "use the built-in SQLite DDL".
     *
     * A supplied DDL is executed as it is: one statement, and the table it creates has to be the
     * table the scheduler engine expects - the engine names the columns, the backend does not.
     * The consumer owns the **indexes** of the table in that case as well, because the built-in
     * ones are written for SQLite.
     */
    val schedulerTableDdl: String? = null,

    /** How many threads the scheduler engine may use to run work. */
    val threads: Int = 4,

    /** How often the scheduler engine polls for due work. */
    val pollingInterval: Duration = Duration.ofMillis(200),

    /** How often a running task reports its heartbeat. */
    val heartbeatInterval: Duration = Duration.ofSeconds(1),

    /**
     * How many missed heartbeats make the engine consider a task dead.
     *
     * This is the worst case of the recovery delay: a task whose process died stays claimed
     * until the engine noticed [missedHeartbeatsLimit] missed heartbeats. With the defaults that
     * is four seconds plus one polling interval.
     */
    val missedHeartbeatsLimit: Int = 4,

    /** How long the engine may wait for its threads when the backend closes. */
    val shutdownMaxWait: Duration = Duration.ofSeconds(10),

    /** The retry ceiling used when a request does not carry one. */
    val defaultMaxRetries: Int = 3,

    /** The clock the backend reads the current time from. */
    val clock: Clock = Clock.systemUTC(),

    /** The default missed-run policy of a periodic registration. */
    val missedRunPolicy: DurableMissedRunPolicy = DurableMissedRunPolicy(),

    /**
     * The maximum number of engine threads that may claim work at the same time in one process.
     *
     * The supported deployment model is **one backend owner per database**: the engine's claim
     * protects a work item against a second execution, but two backend processes against the same
     * database are not a supported configuration.
     */
    val maxConcurrentExecutions: Int = 1
)
