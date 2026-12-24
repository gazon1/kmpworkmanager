package dev.brewkits.kmpworkmanager.testing.conformance

import dev.brewkits.kmpworkmanager.backend.PlatformBackend
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CoroutineScope

/**
 * The reusable suite, run against the built-in JVM backend.
 *
 * This is the proof that the published suite is usable: the same class a backend author
 * writes, run against a backend that was not written for it.
 */
class JvmBackendConformanceSuiteTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = JvmBackend(scope = scope)
}
