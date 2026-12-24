package dev.brewkits.kmpworkmanager.background.domain

/**
 * Marks APIs that are only available on the Android platform.
 *
 * This annotation serves as a compile-time warning to help developers understand
 * platform limitations and avoid using Android-specific features on other backends.
 *
 * **Example**:
 * ```kotlin
 * @OptIn(AndroidOnly::class)
 * scheduler.enqueue(
 *     id = "media-observer",
 *     trigger = TaskTrigger.ContentUri(/* ... */),  // Android-only trigger
 *     workerClassName = "MediaWorker"
 * )
 * // A backend without this capability returns REJECTED_OS_POLICY / Unsupported
 * ```
 *
 * **Common Android-Only Features**:
 * - `TaskTrigger.ContentUri` - Content URI monitoring
 * - `TaskTrigger.Exact` - Exact alarm scheduling
 * - `Constraints.requiresCharging` - Charging requirement
 * - `Constraints.systemConstraints` - Battery/storage/idle constraints
 * - `Constraints.backoffPolicy` - Automatic retry behavior
 *
 * See [Architecture](../../../docs/ARCHITECTURE.md) for the capability contract every backend
 * implementation must honour.
 */
@RequiresOptIn(
    message = "This API is Android-only and returns REJECTED_OS_POLICY or is unsupported on other backends. " +
            "Annotate your call site with @OptIn(AndroidOnly::class) to explicitly acknowledge this. " +
            "See documentation for platform-specific behavior.",
    level = RequiresOptIn.Level.ERROR
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FIELD,
    AnnotationTarget.CONSTRUCTOR
)
annotation class AndroidOnly
