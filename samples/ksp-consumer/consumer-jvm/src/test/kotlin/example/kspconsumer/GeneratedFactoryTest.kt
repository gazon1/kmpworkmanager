package example.kspconsumer

import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.generated.WorkerFactoryGenerated
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Compiles against the *generated* factory. If KSP did not run, or generated the wrong
 * package/class, this test source would not compile - which is exactly the failure mode
 * the CI job guards against.
 */
class GeneratedFactoryTest {

    @Test
    fun `generated factory resolves the annotated worker`() {
        val factory: WorkerFactory = WorkerFactoryGenerated()

        val worker = assertNotNull(factory.createWorker("PortableSyncWorker"))
        assertIs<PortableSyncWorker>(worker)
    }

    @Test
    fun `generated factory returns null for an unknown worker`() {
        val factory = WorkerFactoryGenerated()
        assertNull(factory.createWorker("NoSuchWorker"))
    }

    @Test
    fun `generated factory exposes the worker key`() {
        val factory = WorkerFactoryGenerated()
        assertTrue(factory.providers.containsKey("PortableSyncWorker"))
    }
}
