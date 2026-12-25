package sample.jitpack.android

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.testing.FakeBackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.testing.conformance.BackendConformanceTest
import org.junit.Assert.assertNotNull
import org.junit.Test

// Compiles and runs against the published Android test doubles and the reusable conformance
// suite. Resolution of the Android unit-test compile/runtime classpaths is asserted by
// `verifyJitpackClasspaths`.
class AndroidTestProbe {
    @Test
    fun publishedTestArtifactsResolve() {
        val scheduler: BackgroundTaskScheduler = FakeBackgroundTaskScheduler()
        assertNotNull(scheduler)
        assertNotNull(BackendConformanceTest::class.java)
    }
}
