package dev.brewkits.kmpworkmanager.jvm.durable

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import dev.brewkits.kmpworkmanager.testing.conformance.ConformanceOptions
import dev.brewkits.kmpworkmanager.testing.conformance.DurableConformanceProfile
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope

/**
 * The shared conformance suite, run against the durable JVM backend.
 *
 * The suite is the *same* one the in-process backend is proven against: the durable backend
 * does not get a suite of its own, it gets the shared one - in the durable profile, which adds
 * the guarantee the in-process backend cannot express: a registration that survives the close
 * of the backend.
 *
 * Every test of this class owns its own database file: the suite creates one backend per test,
 * and a backend that shares its storage with another one would see the work of the other one.
 * The durable group is the exception - it needs the *same* storage twice, and it uses the
 * profile below for it.
 */
class DurableBackendConformanceSuiteTest : BackendConformanceTest() {

    /** The number of the backends this class created: every one of them owns a database. */
    private val backends = AtomicInteger()

    /** The storage of the durable group: it is opened twice, by the same profile. */
    private val durableStorage by lazy { TestSqliteDataSource(newDatabaseFile("conformance-durable")) }

    /** The durable seam of this run: the same storage, opened again. */
    private val durable by lazy {
        object : DurableConformanceProfile {
            override fun open(scope: CoroutineScope): PlatformBackend =
                DurableJvmBackend(durableStorage, testConfig())

            override fun reopen(scope: CoroutineScope): PlatformBackend =
                DurableJvmBackend(durableStorage, testConfig())

            // Long enough that the work item is still pending when the backend is closed,
            // short enough to keep the suite quick.
            override val dueDelayMs: Long get() = 1_500L
        }
    }

    override fun options(): ConformanceOptions = ConformanceOptions(
        expectedCapabilities = durableJvmBackendCapabilities.supported.map { it.capability }.toSet()
    )

    override fun createBackend(scope: CoroutineScope): PlatformBackend = DurableJvmBackend(
        TestSqliteDataSource(newDatabaseFile("conformance-${backends.incrementAndGet()}")),
        testConfig()
    )

    override fun durableProfile(): DurableConformanceProfile = durable

    override fun enabledGroups(): Set<String>? = null
}
