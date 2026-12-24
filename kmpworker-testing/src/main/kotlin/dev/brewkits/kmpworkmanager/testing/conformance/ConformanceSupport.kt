package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendCapabilities
import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import kotlinx.coroutines.CoroutineScope

/**
 * Creates the backend instance the conformance suite exercises.
 *
 * One instance per test: the suite never shares a backend between tests, so a test that
 * leaves work behind cannot influence the next one.
 */
fun interface ConformanceBackendFactory {
    /**
     * Creates a fresh, not yet started backend.
     *
     * @param scope the scope the test runs in. A backend that schedules work of its own
     * should derive its own scope from it, so the suite can drive it with virtual time.
     */
    fun createBackend(scope: CoroutineScope): PlatformBackend
}

/**
 * Knobs of the conformance suite.
 *
 * The defaults are the strict ones: the suite believes what the backend advertises and
 * fails when the advertised behavior is missing.
 */
class ConformanceOptions(
    /**
     * The capabilities the consumer believes the backend implements.
     *
     * `null` means "whatever the backend declares" - the suite then only checks that every
     * declared capability is exercised. A set means "this is the contract" - a backend that
     * declares more or less than this fails the suite.
     */
    val expectedCapabilities: Set<BackendCapability>? = null,
    /**
     * Require a running worker to stop when a cancellation was accepted.
     *
     * The SPI only guarantees that a cancellation is *acknowledged*. A backend that declares
     * `TASK_CANCELLATION` as [dev.brewkits.kmpworkmanager.backend.Guarantee.GUARANTEED] has to
     * stop the worker; one that declares it as `BEST_EFFORT` may only request it. This flag
     * turns the request into a requirement for every backend.
     */
    val requireCooperativeCancellation: Boolean = false,
    /**
     * The delay used by the tests that arm a task in the future.
     *
     * Long enough that the task cannot run on its own, short enough to stay inside the
     * virtual clock of a test.
     */
    val futureDelayMs: Long = 60_000L
)

/** How a conformance group ended. */
enum class ConformanceStatus {
    /** The group ran and every assertion held. */
    PASSED,

    /** The group ran and an assertion did not hold. */
    FAILED,

    /** The group did not run because the backend does not advertise the capability it needs. */
    SKIPPED,

    /**
     * The backend advertises the capability, but this suite cannot express the guarantee
     * through the public SPI - yet. Such a group is reported, never silently ignored.
     */
    NOT_COVERED
}

/** One group of the conformance suite and how it ended. */
data class ConformanceGroupResult(
    val group: String,
    val status: ConformanceStatus,
    val reason: String? = null
)

/**
 * The result of one conformance run.
 *
 * The report separates the four outcomes a reader has to tell apart: what passed, what
 * failed, what was skipped (and why), and what the backend advertises but this suite cannot
 * check yet.
 */
class ConformanceReport(
    val backendId: String,
    val backendName: String,
    val implementationVersion: String?,
    val declaredCapabilities: Set<BackendCapability>,
    val profile: ConformanceProfile = ConformanceProfile.IN_PROCESS,
    val results: List<ConformanceGroupResult>
) {
    /** The groups that passed. */
    val passed: List<ConformanceGroupResult> get() = results.filter { it.status == ConformanceStatus.PASSED }

    /** The groups that failed. */
    val failed: List<ConformanceGroupResult> get() = results.filter { it.status == ConformanceStatus.FAILED }

    /** The groups that were skipped, with the reason. */
    val skipped: List<ConformanceGroupResult> get() = results.filter { it.status == ConformanceStatus.SKIPPED }

    /** The advertised guarantees this suite cannot check yet. */
    val notCovered: List<ConformanceGroupResult> get() = results.filter { it.status == ConformanceStatus.NOT_COVERED }

    /** A human readable report, meant for a CI log. */
    fun render(): String = buildString {
        appendLine("KMP WorkManager backend conformance report")
        appendLine("  backend: $backendId ($backendName), implementation version: ${implementationVersion ?: UNKNOWN}")
        appendLine("  profile: ${profile.name}")
        appendLine(
            "  declared capabilities (${declaredCapabilities.size}): " +
                declaredCapabilities.sortedBy { it.name }
        )
        appendLine(
            "  groups: ${passed.size} passed, ${failed.size} failed, " +
                "${skipped.size} skipped, ${notCovered.size} advertised but not covered"
        )
        results.forEach { result ->
            val detail = result.reason?.let { " - $it" } ?: ""
            appendLine("  ${result.status.name} ${result.group}$detail")
        }
    }
}

private const val UNKNOWN: String = "unknown"

/** The capabilities the backend under test declared. */
typealias DeclaredCapabilities = BackendCapabilities
