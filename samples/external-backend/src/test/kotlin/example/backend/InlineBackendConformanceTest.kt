package example.backend

import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import kotlinx.coroutines.CoroutineScope

/**
 * The published conformance suite, run against the sample backend.
 *
 * The suite comes from the published `dev.brewkits:kmpworkmanager-testing` artifact: the
 * consumer does not copy a single test into its own sources, it only says which backend it
 * wants to be checked.
 */
class InlineBackendConformanceTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = InlineBackend(scope)
}
