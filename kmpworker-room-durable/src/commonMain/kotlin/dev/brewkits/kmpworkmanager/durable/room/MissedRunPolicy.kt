package dev.brewkits.kmpworkmanager.durable.room

/**
 * What happens to the occurrences a periodic registration missed while no engine was running.
 *
 * The rules are the ones the shipped durable backend documents (see MissedRunPolicy in
 * kmpworker-jvm-durable): a retry is not a missed occurrence, an expired deadline is never
 * revived, the cadence stays a fixed delay and a work item never runs concurrently with itself.
 */
object MissedRunPolicy {

    enum class Kind { SKIP, RUN_ONCE, REPLAY_ALL }

    enum class Action { SKIP, RUN_ONCE, REPLAY }

    data class Decision(
        val action: Action,
        val missedOccurrences: Long,
        val replayCount: Int,
        val nextOccurrenceEpochMillis: Long,
        val reason: String
    )

    fun decide(
        policy: DurableMissedRunPolicy,
        dueAtEpochMillis: Long,
        nowEpochMillis: Long,
        intervalMillis: Long,
        isIdempotent: Boolean,
        deadlineEpochMillis: Long? = null
    ): Decision {
        require(intervalMillis > 0) { "The period must be positive, got $intervalMillis" }
        val nextOccurrence = nextOccurrenceAfter(dueAtEpochMillis, nowEpochMillis, intervalMillis)
        if (nowEpochMillis <= dueAtEpochMillis) {
            return Decision(Action.SKIP, 0, 0, dueAtEpochMillis, "NOT_YET_DUE")
        }
        if (deadlineEpochMillis != null && nowEpochMillis >= deadlineEpochMillis) {
            return Decision(Action.SKIP, 0, 0, nextOccurrence, "DEADLINE_EXPIRED")
        }
        val missed = (nowEpochMillis - dueAtEpochMillis) / intervalMillis
        val kind = runCatching { Kind.valueOf(policy.kind) }.getOrDefault(Kind.SKIP)
        return when (kind) {
            Kind.SKIP -> Decision(Action.SKIP, missed, 0, nextOccurrence, "SKIPPED")
            Kind.RUN_ONCE -> Decision(Action.RUN_ONCE, missed, 1, nextOccurrence, "COLLAPSED")
            Kind.REPLAY_ALL -> {
                if (!isIdempotent) {
                    Decision(Action.SKIP, missed, 0, nextOccurrence, "NOT_IDEMPOTENT")
                } else {
                    val byCount = policy.maxOccurrences.coerceAtLeast(1).toLong()
                    val byAge = policy.maxAgeMillis?.let { age ->
                        val elapsed = nowEpochMillis - dueAtEpochMillis
                        val window = age.coerceAtLeast(1)
                        val tooOld = maxOf(0, elapsed - window)
                        val outside = (tooOld + intervalMillis - 1) / intervalMillis
                        (missed - outside).coerceAtLeast(0).toLong()
                    }
                    val bound = if (byAge == null) byCount else minOf(byCount, byAge)
                    val replay = missed.coerceAtMost(bound).toInt()
                    Decision(Action.REPLAY, missed, replay, nextOccurrence, "REPLAYED")
                }
            }
        }
    }

    fun nextOccurrenceAfter(dueAtEpochMillis: Long, nowEpochMillis: Long, intervalMillis: Long): Long {
        if (nowEpochMillis < dueAtEpochMillis) return dueAtEpochMillis
        val periods = ((nowEpochMillis - dueAtEpochMillis) / intervalMillis) + 1
        return dueAtEpochMillis + periods * intervalMillis
    }
}
