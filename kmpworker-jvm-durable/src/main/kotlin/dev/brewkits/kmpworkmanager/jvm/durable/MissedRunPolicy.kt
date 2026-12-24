package dev.brewkits.kmpworkmanager.jvm.durable

/**
 * What happens to the occurrences a periodic registration missed.
 *
 * ## The problem
 *
 * A periodic registration has an occurrence every [intervalMs]. A process that was down for an
 * hour missed a few of them. The question is what the next start does with them:
 *
 * - `SKIP` - the missed occurrences are **skipped**. The next run is the next regular occurrence.
 *   This is the default, and it is the behaviour of the in-process backend: a machine that was
 *   asleep through a boundary runs the task once at the next one, and never produces a burst of
 *   catch-up runs.
 * - `RUN_ONCE` - the missed occurrences are collapsed into **one** run that happens right away.
 *   The cadence continues from there.
 * - `REPLAY_ALL` - every missed occurrence is **replayed**, one after the other. This is an
 *   explicit opt-in, it is bounded (see [DurableMissedRunPolicy.maxOccurrences] and
 *   [DurableMissedRunPolicy.maxAgeMillis]), and it requires idempotent work: replaying work that
 *   may have side effects is how a payment is charged twice.
 *
 * ## The rules that hold for every policy
 *
 * - A **retry** is not a missed occurrence. A run that failed and is retried keeps its own
 *   attempt counter and its own backoff; it never counts as a missed occurrence and it never
 *   multiplies the number of runs.
 * - An expired **deadline** is not revived by a replay. Work that is past its deadline is stale,
 *   no matter how many occurrences were missed.
 * - The cadence stays a **fixed delay**: the next run is one interval after the *completion* of
 *   the previous one. A replay does not turn the registration into a fixed-rate schedule, and it
 *   never produces a catch-up burst that the caller did not ask for.
 * - One work item is never executed **concurrently with itself**, not even while it replays.
 */
object MissedRunPolicy {

    /** The kinds of missed-run policy. */
    enum class Kind {
        /** The missed occurrences are skipped. The default. */
        SKIP,

        /** The missed occurrences are collapsed into one run that happens right away. */
        RUN_ONCE,

        /** Every missed occurrence is replayed, within the configured bounds. */
        REPLAY_ALL
    }

    /** What the policy decided. */
    enum class Action {
        /** Nothing is replayed: the next regular occurrence is the next run. */
        SKIP,

        /** One run happens right away, and the cadence continues afterwards. */
        RUN_ONCE,

        /** [Decision.replayCount] runs happen, one after the other. */
        REPLAY
    }

    /** The decision of the policy, with the numbers behind it. */
    data class Decision(
        val action: Action,
        /** How many occurrences were missed. */
        val missedOccurrences: Long,
        /** How many runs are replayed now. Zero for everything but [Action.REPLAY]. */
        val replayCount: Int,
        /** When the next regular occurrence is due, in epoch millis. */
        val nextOccurrenceEpochMillis: Long,
        /** Why the decision was made, for a diagnostic report. */
        val reason: String
    )

    /**
     * Decides what happens to the occurrences that were missed.
     *
     * @param policy the persisted policy of the registration.
     * @param dueAtEpochMillis when the occurrence was due.
     * @param nowEpochMillis the current time.
     * @param intervalMillis the period of the registration.
     * @param isIdempotent whether the work may be repeated.
     * @param deadlineEpochMillis the deadline of the work, if it has one.
     */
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
        // A deadline that has passed makes the work stale. A replay does not revive stale work.
        if (deadlineEpochMillis != null && nowEpochMillis >= deadlineEpochMillis) {
            return Decision(Action.SKIP, 0, 0, nextOccurrence, "DEADLINE_EXPIRED")
        }
        // An occurrence that is merely late - the process was busy for a moment - was not
        // missed: it is the occurrence that is now. Only the occurrences before it were
        // missed, and their number is the number of whole intervals that elapsed.
        val missed = (nowEpochMillis - dueAtEpochMillis) / intervalMillis
        val kind = runCatching { Kind.valueOf(policy.kind) }.getOrDefault(Kind.SKIP)
        return when (kind) {
            Kind.SKIP -> Decision(Action.SKIP, missed, 0, nextOccurrence, "SKIPPED")

            Kind.RUN_ONCE -> Decision(Action.RUN_ONCE, missed, 1, nextOccurrence, "COLLAPSED")

            Kind.REPLAY_ALL -> {
                if (!isIdempotent) {
                    // Non-idempotent work is never replayed blindly. The registration was
                    // refused at enqueue time, but a payload that was written by an older
                    // release can still carry this combination.
                    Decision(Action.SKIP, missed, 0, nextOccurrence, "NOT_IDEMPOTENT")
                } else {
                    val byCount = policy.maxOccurrences.coerceAtLeast(1).toLong()
                    val byAge = policy.maxAgeMillis?.let { age ->
                        // Only the occurrences that are not older than the window may be
                        // replayed: the bound is on the age of the occurrence itself.
                        val elapsed = nowEpochMillis - dueAtEpochMillis
                        val window = age.coerceAtLeast(1)
                        val tooOld = maxOf(0, elapsed - window)
                        // The number of whole intervals that lie before the window.
                        val outside = (tooOld + intervalMillis - 1) / intervalMillis
                        (missed - outside).coerceAtLeast(0).toLong()
                    }
                    // Both bounds apply: the tighter one wins.
                    val bound = if (byAge == null) byCount else minOf(byCount, byAge)
                    val replay = missed.coerceAtMost(bound).toInt()
                    Decision(Action.REPLAY, missed, replay, nextOccurrence, "REPLAYED")
                }
            }
        }
    }

    /**
     * The first regular occurrence after [nowEpochMillis].
     *
     * The cadence is derived from the due time of the occurrence, not from the moment of the
     * recovery: a restart does not move the schedule.
     */
    fun nextOccurrenceAfter(dueAtEpochMillis: Long, nowEpochMillis: Long, intervalMillis: Long): Long {
        if (nowEpochMillis < dueAtEpochMillis) return dueAtEpochMillis
        val periods = ((nowEpochMillis - dueAtEpochMillis) / intervalMillis) + 1
        return dueAtEpochMillis + periods * intervalMillis
    }
}
