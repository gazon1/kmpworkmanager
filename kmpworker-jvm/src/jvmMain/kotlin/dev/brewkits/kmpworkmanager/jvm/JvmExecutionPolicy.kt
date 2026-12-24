package dev.brewkits.kmpworkmanager.jvm

import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import java.time.Clock

/**
 * The rules that decide whether work may still run: the deadline, the retry ceiling and the
 * backoff between two attempts.
 *
 * They are the same for a single task and for the steps of a chain, so both use them.
 */
internal class JvmExecutionPolicy(
    private val clock: Clock,
    private val defaultMaxRetries: Int
) {
    /**
     * Whether the deadline has passed.
     *
     * A deadline is a Unix epoch millisecond: a worker that has not started by then must not
     * start at all. now == deadline is already too late - the work would be stale.
     */
    fun isExpired(deadlineEpochMillis: Long?): Boolean =
        deadlineEpochMillis != null && clock.millis() >= deadlineEpochMillis

    /** Whether another attempt is allowed, honouring the result cap and the request ceiling. */
    fun canRetry(constraints: Constraints, attempt: Int, attemptCap: Int?): Boolean {
        val maxAttempts = attemptCap ?: if (constraints.maxRetries >= 0) {
            constraints.maxRetries + 1
        } else {
            defaultMaxRetries + 1
        }
        return attempt + 1 < maxAttempts
    }

    /** The retry delay for [attempt], following the request's backoff policy. */
    fun backoffDelay(constraints: Constraints, attempt: Int): Long {
        val base = constraints.backoffDelayMs.coerceAtLeast(0)
        val delay = when (constraints.backoffPolicy) {
            BackoffPolicy.LINEAR -> saturatingMultiply(base, attempt + 1L)
            BackoffPolicy.EXPONENTIAL ->
                saturatingMultiply(base, 1L shl attempt.coerceAtMost(JvmTaskEngine.MAX_BACKOFF_SHIFT))
        }
        return delay.coerceAtMost(JvmTaskEngine.MAX_BACKOFF_DELAY_MS)
    }

    /**
     * A multiplication that saturates instead of overflowing.
     *
     * base * (attempt + 1) with a large base overflows into a negative number, and a
     * negative delay is not a delay at all: the retry would run immediately, again and again,
     * and the task would burn a core instead of backing off.
     */
    private fun saturatingMultiply(a: Long, b: Long): Long = when {
        a <= 0L || b <= 0L -> 0L
        a > Long.MAX_VALUE / b -> Long.MAX_VALUE
        else -> a * b
    }
}
