package dev.brewkits.kmpworkmanager.durable.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Raised when a persisted payload carries a schema version this build cannot interpret. */
class UnsupportedPayloadVersionException(val foundVersion: Int) : IllegalStateException(
    "Unsupported durable payload schema version $foundVersion (this build understands " +
        "${DurablePayloadCodec.CURRENT_SCHEMA_VERSION}). The work item was NOT executed and NOT " +
        "dropped: it stays registered as unresolved work with a diagnostic."
)

/** Raised when a persisted payload is not a well-formed envelope. */
class MalformedPayloadException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * The versioned JSON codec of the durable payload.
 *
 * The version is checked before the payload is decoded, and unknown fields are rejected: both
 * failures are how a payload of another release is reported instead of guessed.
 */
object DurablePayloadCodec {

    const val CURRENT_SCHEMA_VERSION: Int = 1

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = false
    }

    fun encode(payload: DurableWorkPayload): String =
        json.encodeToString(DurableWorkPayload.serializer(), payload)

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    fun decode(raw: String): DurableWorkPayload {
        val element = try {
            json.parseToJsonElement(raw)
        } catch (error: Throwable) {
            throw MalformedPayloadException("The durable payload is not valid JSON", error)
        }
        val obj = element as? JsonObject
            ?: throw MalformedPayloadException("The durable payload is not a JSON object")
        val version = obj["schemaVersion"]?.jsonPrimitive?.intOrNull
            ?: throw MalformedPayloadException("The durable payload has no schemaVersion")
        if (version != CURRENT_SCHEMA_VERSION) {
            throw UnsupportedPayloadVersionException(version)
        }
        return try {
            json.decodeFromString(DurableWorkPayload.serializer(), raw)
        } catch (error: Throwable) {
            throw MalformedPayloadException("The durable payload does not match the payload schema", error)
        }
    }
}
