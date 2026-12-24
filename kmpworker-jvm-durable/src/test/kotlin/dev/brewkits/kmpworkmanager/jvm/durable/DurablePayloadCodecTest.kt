
package dev.brewkits.kmpworkmanager.jvm.durable

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The versioned payload contract (issue #40).
 *
 * The persisted payload is the only thing that survives a restart, so it has to be
 * deterministic, versioned and independent of the Kotlin class layout. These tests cover the
 * round trip of every supported trigger, the behaviour of an unknown field or an unknown
 * version, and the defaults of a payload that an older release wrote.
 */
class DurablePayloadCodecTest {

    private fun payload(
        trigger: DurableTrigger = DurableTrigger.OneTime(0),
        inputJson: String? = null,
        isIdempotent: Boolean = true,
        tags: List<String> = emptyList(),
        chainSteps: List<List<DurableChainStep>> = emptyList()
    ) = DurableWorkPayload(
        workId = "work-1",
        workerKey = "worker",
        inputJson = inputJson,
        isIdempotent = isIdempotent,
        trigger = trigger,
        tags = tags,
        chainSteps = chainSteps
    )

    @Test
    fun `every supported trigger survives a round trip`() {
        val triggers = listOf(
            DurableTrigger.OneTime(delayMs = 1_500),
            DurableTrigger.Exact(atEpochMillis = 1_700_000_000_000),
            DurableTrigger.Periodic(
                intervalMs = 60_000,
                flexMs = 5_000,
                initialDelayMs = 250,
                runImmediately = false
            )
        )
        triggers.forEach { trigger ->
            val original = payload(trigger = trigger)
            val decoded = DurablePayloadCodec.decode(DurablePayloadCodec.encode(original))
            assertEquals(original, decoded, "the trigger ${trigger} did not survive the round trip")
        }
    }

    @Test
    fun `the constraints of a work item survive a round trip`() {
        val original = payload(
            inputJson = """{"secret":"value"}""",
            isIdempotent = false,
            tags = listOf("a", "b")
        ).copy(
            deadlineEpochMillis = 1_800_000_000_000,
            retryPolicy = DurableRetryPolicy(maxRetries = 5, backoffPolicy = "LINEAR", backoffDelayMs = 10)
        )
        val decoded = DurablePayloadCodec.decode(DurablePayloadCodec.encode(original))
        assertEquals(original, decoded)
        assertEquals(false, decoded.isIdempotent)
        assertEquals(listOf("a", "b"), decoded.tags)
        assertEquals(5, decoded.retryPolicy.maxRetries)
    }

    @Test
    fun `a chain survives a round trip`() {
        val original = payload(
            chainSteps = listOf(
                listOf(DurableChainStep(workerKey = "a", inputJson = """{"x":1}""")),
                listOf(DurableChainStep(workerKey = "b", isIdempotent = false))
            )
        ).copy(completedStepIndex = 1)
        val decoded = DurablePayloadCodec.decode(DurablePayloadCodec.encode(original))
        assertEquals(original, decoded)
        assertEquals(1, decoded.completedStepIndex)
    }

    @Test
    fun `an unknown field is rejected instead of being dropped`() {
        val raw = """{"schemaVersion":1,"workId":"w","workerKey":"k","futureField":true}"""
        val failure = assertFailsWith<MalformedPayloadException> {
            DurablePayloadCodec.decode(raw)
        }
        assertTrue(failure.message!!.contains("schema"), failure.message!!)
    }

    @Test
    fun `an unknown version is reported instead of being guessed`() {
        val raw = """{"schemaVersion":99,"workId":"w","workerKey":"k"}"""
        val failure = assertFailsWith<UnsupportedPayloadVersionException> {
            DurablePayloadCodec.decode(raw)
        }
        assertEquals(99, failure.foundVersion)
    }

    @Test
    fun `a malformed payload is reported`() {
        assertFailsWith<MalformedPayloadException> { DurablePayloadCodec.decode("not json") }
        assertFailsWith<MalformedPayloadException> { DurablePayloadCodec.decode("[1,2,3]") }
        assertFailsWith<MalformedPayloadException> { DurablePayloadCodec.decode("""{"workId":"w"}""") }
    }

    @Test
    fun `a payload of the previous release decodes with the documented defaults`() {
        // The payload of the previous release carries the version 1 and does not know the
        // fields that were added later. The missing fields take their default: the work item
        // is not lost because a newer field is missing.
        val raw = """
            {"schemaVersion":1,"workId":"legacy","workerKey":"worker","trigger":{"type":"one-time","delayMs":0}}
        """.trimIndent()
        val decoded = DurablePayloadCodec.decode(raw)
        assertEquals("legacy", decoded.workId)
        assertEquals(true, decoded.isIdempotent)
        assertEquals(emptyList(), decoded.tags)
        assertEquals(0, decoded.completedStepIndex)
    }

    @Test
    fun `the worker key is the identity and never a class name`() {
        val original = payload().copy(workerKey = "com.example.MyWorker")
        val decoded = DurablePayloadCodec.decode(DurablePayloadCodec.encode(original))
        assertEquals("com.example.MyWorker", decoded.workerKey)
    }

    @Test
    fun `the persisted payload is deterministic`() {
        val original = payload(tags = listOf("a", "b"), inputJson = """{"x":1}""")
        assertEquals(DurablePayloadCodec.encode(original), DurablePayloadCodec.encode(original))
    }
}
