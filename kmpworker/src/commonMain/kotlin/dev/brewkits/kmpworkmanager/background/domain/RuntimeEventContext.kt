package dev.brewkits.kmpworkmanager.background.domain

import dev.brewkits.kmpworkmanager.persistence.EventStore
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Routes suspension-based legacy event helpers to an independently owned runtime. */
internal class RuntimeEventContext(
    val store: EventStore?,
    val completion: (TaskCompletionEvent) -> Unit,
    val progress: (TaskProgressEvent) -> Unit
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RuntimeEventContext>
}
