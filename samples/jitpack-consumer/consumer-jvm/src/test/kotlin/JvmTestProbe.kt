package sample.jitpack

import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import org.junit.Assert.assertNotNull
import org.junit.Test

// Compiles and runs against the published reusable conformance suite. The test classpaths
// (including the published test doubles) are separately resolved and asserted by
// `verifyJitpackClasspaths`, and the test-double API is compiled against in
// `JvmTestDoubleCompileProbe.kt`.
class JvmTestProbe {
    @Test
    fun publishedConformanceSuiteResolves() {
        assertNotNull(BackendConformanceTest::class.java)
    }
}
