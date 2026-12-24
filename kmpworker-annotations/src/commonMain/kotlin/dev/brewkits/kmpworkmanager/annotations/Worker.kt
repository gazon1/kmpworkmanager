package dev.brewkits.kmpworkmanager.annotations

/**
 * Marks a worker class for automatic factory generation via KSP.
 *
 * **Usage:**
 * ```kotlin
 * // Android worker
 * @Worker("SyncWorker")
 * class SyncWorker : AndroidWorker {
 *     override suspend fun doWork(input: String?): WorkerResult { ... }
 * }
 *
 * // Portable worker — usable by the Android facade and the JVM backend alike
 * @Worker("UploadWorker")
 * class UploadWorker : Worker {
 *     override suspend fun doWork(input: String?): WorkerResult { ... }
 * }
 * ```
 *
 * **Generated code (automatic):**
 * ```kotlin
 * // AndroidWorkerFactoryGenerated.kt
 * class AndroidWorkerFactoryGenerated : AndroidWorkerFactory {
 *     val providers: MutableMap<String, () -> AndroidWorker?> = mutableMapOf(
 *         "SyncWorker" to { SyncWorker() }
 *     )
 *     override fun createWorker(workerClassName: String): AndroidWorker? =
 *         providers[workerClassName]?.invoke()
 * }
 *
 * // WorkerFactoryGenerated.kt  (portable — implements the Core SPI factory)
 * class WorkerFactoryGenerated : WorkerFactory {
 *     val providers: MutableMap<String, () -> Worker?> = mutableMapOf(
 *         "UploadWorker" to { UploadWorker() }
 *     )
 *     override fun createWorker(workerClassName: String): Worker? =
 *         providers[workerClassName]?.invoke()
 * }
 * ```
 *
 * **Benefits:**
 * - No manual factory boilerplate
 * - DI-framework-agnostic (override individual `providers` entries)
 * - Compile-time worker discovery
 *
 * **Requirements:**
 * - KSP plugin enabled in build.gradle.kts
 * - `kmpworker-ksp` dependency added
 *
 * @param name Worker name used in `TaskRequest(workerClassName = ...)` calls.
 *   Defaults to the class simple name. Strongly recommended to set explicitly — if the
 *   class is renamed or obfuscated by ProGuard/R8, persisted tasks whose stored name
 *   matches the old simple name will silently fail to find the factory entry.
 * @param aliases Additional lookup keys that resolve to this worker. Use for safe migration
 *   when renaming a worker: add the old name as an alias so tasks already persisted in the
 *   queue with the old name continue to execute after the class is renamed.
 *
 *   ```kotlin
 *   // Old: @Worker("SyncWorker")
 *   // New — after rename, keep old key alive via aliases:
 *   @Worker(name = "UploadWorker", aliases = ["SyncWorker"])
 *   class UploadWorker : AndroidWorker { ... }
 *   ```
 *
 *   Both `"UploadWorker"` and `"SyncWorker"` will resolve to `UploadWorker` in the
 *   generated factory. Remove the alias once all devices have drained their queues.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Worker(
    val name: String = "",
    val aliases: Array<String> = []
)
