package example.kspconsumer.android

import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.generated.AndroidWorkerFactoryGenerated
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compiles against the *generated* Android factory. If KSP did not run, or generated the
 * wrong package/class, this test source would not compile.
 */
class GeneratedAndroidFactoryTest {

    @Test
    fun `generated android factory resolves the annotated worker`() {
        val factory: AndroidWorkerFactory = AndroidWorkerFactoryGenerated()

        val worker = factory.createWorker("AndroidSyncWorker")
        assertNotNull(worker)
        assertTrue(worker is AndroidSyncWorker)
    }

    @Test
    fun `generated android factory returns null for an unknown worker`() {
        val factory = AndroidWorkerFactoryGenerated()
        assertNull(factory.createWorker("NoSuchWorker"))
    }

    @Test
    fun `generated android factory exposes the worker key`() {
        val factory = AndroidWorkerFactoryGenerated()
        assertTrue(factory.providers.containsKey("AndroidSyncWorker"))
    }
}
