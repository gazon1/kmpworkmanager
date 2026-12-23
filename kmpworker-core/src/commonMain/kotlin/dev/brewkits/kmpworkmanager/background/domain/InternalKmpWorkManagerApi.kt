package dev.brewkits.kmpworkmanager.background.domain

/**
 * Marks APIs that are part of the KMP WorkManager implementation internals.
 *
 * These APIs are public only to allow access from library integrations and tests
 * across module boundaries. They are not stable and may change without notice.
 *
 * **Not part of the stable SPI.** Annotate integration call sites with
 * `@OptIn(InternalKmpWorkManagerApi::class)` to explicitly acknowledge this.
 *
 */
@RequiresOptIn(
    message = "This is an internal KMP WorkManager API intended for library integration and testing. " +
        "It may change or be removed without notice. " +
        "Annotate your call site with @OptIn(InternalKmpWorkManagerApi::class) to proceed.",
    level = RequiresOptIn.Level.WARNING
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FIELD,
    AnnotationTarget.CONSTRUCTOR
)
annotation class InternalKmpWorkManagerApi
