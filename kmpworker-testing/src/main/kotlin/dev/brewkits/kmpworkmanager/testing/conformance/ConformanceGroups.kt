package dev.brewkits.kmpworkmanager.testing.conformance

/**
 * The aggregation of the scenarios of a group.
 *
 * A group can consist of more than one scenario, and its outcome is the outcome of its worst
 * scenario: a failure is never overwritten by a success, and a skip never becomes a pass.
 */
internal object ConformanceGroups {

    /** The outcome of a group: the worst outcome of its scenarios. */
    fun aggregate(group: String, groupScenarios: List<ConformanceScenarioResult>): ConformanceGroupResult {
        val status = when {
            groupScenarios.any { it.status == ConformanceStatus.FAILED } -> ConformanceStatus.FAILED
            groupScenarios.any { it.status == ConformanceStatus.SKIPPED } -> ConformanceStatus.SKIPPED
            else -> ConformanceStatus.PASSED
        }
        val reason = if (groupScenarios.size == 1) groupScenarios.single().reason else describe(groupScenarios)
        return ConformanceGroupResult(group, status, reason)
    }

    /** The reason of a group that consists of more than one scenario. */
    private fun describe(groupScenarios: List<ConformanceScenarioResult>): String? {
        val failed = groupScenarios.filter { it.status == ConformanceStatus.FAILED }
        val skipped = groupScenarios.filter { it.status == ConformanceStatus.SKIPPED }
        val parts = mutableListOf<String>()
        if (failed.isNotEmpty()) {
            parts += "${failed.size} of ${groupScenarios.size} scenarios failed: " +
                failed.joinToString("; ") { detail(it) }
        }
        if (skipped.isNotEmpty()) {
            parts += "${skipped.size} of ${groupScenarios.size} scenarios skipped: " +
                skipped.joinToString("; ") { detail(it) }
        }
        if (parts.isEmpty()) return "${groupScenarios.size} scenarios passed"
        return parts.joinToString("; ")
    }

    /** The description of one scenario in the reason of its group. */
    private fun detail(scenario: ConformanceScenarioResult): String =
        "${scenario.scenario}: ${scenario.reason ?: scenario.status.name}"
}
