package dev.brewkits.kmpworkmanager.jvm.durable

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
 * The version is checked **before** the payload is decoded, so an unknown version fails visibly
 * instead of being silently coerced into a default shape. Unknown *fields* are rejected as well:
 * a payload that carries a field this build does not know is a payload of a different version,
 * and treating it as this version would silently drop a field the newer release relies on.
 */
object DurablePayloadCodec {

    /** The schema version this build reads and writes. */
    const val CURRENT_SCHEMA_VERSION: Int = 1

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = false
    }

    /** Encodes a payload into the bytes that are stored in the database. */
    fun encode(payload: DurableWorkPayload): String =
        json.encodeToString(DurableWorkPayload.serializer(), payload)

    /**
     * Decodes a persisted payload.
     *
     * @throws UnsupportedPayloadVersionException when the payload was written by a release with a
     * different schema version.
     * @throws MalformedPayloadException when the payload is not valid JSON or does not match the
     * schema of this version.
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // The codec reports every shape of a broken payload.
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
