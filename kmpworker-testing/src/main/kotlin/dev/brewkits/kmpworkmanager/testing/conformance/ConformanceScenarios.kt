package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapability

/**
 * The scenarios every group of the suite consists of.
 *
 * A group with more than one scenario is only verified when every scenario of it ran: a
 * capability whose group ran half of its scenarios has not been exercised. The table below
 * lists the groups that consist of more than one scenario - every other group consists of one.
 * A new group with several scenarios has to be listed here, otherwise a scenario that never
 * runs would go unnoticed.
 */
internal object ConformanceScenarios {

    /** The number of scenarios of every group that consists of more than one. */
    private val counts: Map<String, Int> = mapOf(
        ConformanceCatalog.groupIdOf(BackendCapability.TASK_CANCELLATION)!! to 2
    )

    /** The number of scenarios the group consists of. */
    fun expectedCountOf(group: String): Int = counts[group] ?: 1
}
