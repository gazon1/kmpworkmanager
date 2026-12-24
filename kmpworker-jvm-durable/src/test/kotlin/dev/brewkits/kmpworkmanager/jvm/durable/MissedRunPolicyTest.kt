
package dev.brewkits.kmpworkmanager.jvm.durable

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The missed-run policy (issue #44).
 *
 * The policy decides what happens to the occurrences a periodic registration missed while the
 * process was down. The default is conservative: a missed occurrence is skipped, never replayed
 * in a burst.
 */
class MissedRunPolicyTest {

    private val interval = 1_000L

    private fun policy(
        kind: MissedRunPolicy.Kind,
        maxOccurrences: Int = 1,
        maxAgeMillis: Long? = null
    ) = DurableMissedRunPolicy(
        kind = kind.name,
        maxOccurrences = maxOccurrences,
        maxAgeMillis = maxAgeMillis
    )

    @Test
    fun `the default policy skips the missed occurrences`() {
        val decision = MissedRunPolicy.decide(
            policy = DurableMissedRunPolicy(),
            dueAtEpochMillis = 0,
            nowEpochMillis = 5_500,
            intervalMillis = interval,
            isIdempotent = true
        )
        assertEquals(MissedRunPolicy.Action.SKIP, decision.action)
        assertEquals(5, decision.missedOccurrences)
        assertEquals(6_000, decision.nextOccurrenceEpochMillis)
        assertEquals(0, decision.replayCount)
    }

    @Test
    fun `an occurrence that is only late was not missed`() {
        // The engine polls every now and then: an occurrence that is a little late is the
        // occurrence that runs now, not a missed one.
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.SKIP),
            dueAtEpochMillis = 0,
            nowEpochMillis = 900,
            intervalMillis = interval,
            isIdempotent = true
        )
        assertEquals(0, decision.missedOccurrences)
    }

    @Test
    fun `run once collapses the missed occurrences into one run`() {
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.RUN_ONCE),
            dueAtEpochMillis = 0,
            nowEpochMillis = 5_500,
            intervalMillis = interval,
            isIdempotent = true
        )
        assertEquals(MissedRunPolicy.Action.RUN_ONCE, decision.action)
        assertEquals(1, decision.replayCount)
        assertEquals(5, decision.missedOccurrences)
    }

    @Test
    fun `replay all is bounded by the count`() {
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.REPLAY_ALL, maxOccurrences = 2),
            dueAtEpochMillis = 0,
            nowEpochMillis = 9_500,
            intervalMillis = interval,
            isIdempotent = true
        )
        assertEquals(MissedRunPolicy.Action.REPLAY, decision.action)
        assertEquals(2, decision.replayCount)
        assertEquals(9, decision.missedOccurrences)
    }

    @Test
    fun `replay all is bounded by the age`() {
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.REPLAY_ALL, maxOccurrences = 100, maxAgeMillis = 2_500),
            dueAtEpochMillis = 0,
            nowEpochMillis = 9_500,
            intervalMillis = interval,
            isIdempotent = true
        )
        assertEquals(MissedRunPolicy.Action.REPLAY, decision.action)
        // The age bound allows the occurrences of the last 2.5 seconds: two of them.
        assertEquals(2, decision.replayCount)
    }

    @Test
    fun `non idempotent work is never replayed`() {
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.REPLAY_ALL, maxOccurrences = 10),
            dueAtEpochMillis = 0,
            nowEpochMillis = 9_500,
            intervalMillis = interval,
            isIdempotent = false
        )
        assertEquals(MissedRunPolicy.Action.SKIP, decision.action)
        assertEquals(0, decision.replayCount)
        assertEquals("NOT_IDEMPOTENT", decision.reason)
    }

    @Test
    fun `an expired deadline is not revived by a replay`() {
        val decision = MissedRunPolicy.decide(
            policy = policy(MissedRunPolicy.Kind.REPLAY_ALL, maxOccurrences = 10),
            dueAtEpochMillis = 0,
            nowEpochMillis = 9_500,
            intervalMillis = interval,
            isIdempotent = true,
            deadlineEpochMillis = 5_000
        )
        assertEquals(MissedRunPolicy.Action.SKIP, decision.action)
        assertEquals("DEADLINE_EXPIRED", decision.reason)
    }

    @Test
    fun `the next occurrence is derived from the occurrence and not from the recovery`() {
        val next = MissedRunPolicy.nextOccurrenceAfter(1_000, 9_500, interval)
        assertEquals(10_000, next)
        assertTrue(next > 9_500)
    }
}
