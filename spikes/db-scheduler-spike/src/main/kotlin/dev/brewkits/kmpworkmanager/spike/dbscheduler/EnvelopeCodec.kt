package dev.brewkits.kmpworkmanager.spike.dbscheduler

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Raised when a persisted payload carries a schema version this build cannot interpret. */
class UnsupportedSchemaVersionException(val foundVersion: Int) :
    IllegalStateException(
        "Unsupported durable payload schema version $foundVersion " +
            "(this build understands ${WorkEnvelope.CURRENT_SCHEMA_VERSION}). " +
            "The payload was NOT dispatched and NOT dropped silently."
    )

/** Raised when a persisted payload is not a well-formed envelope. */
class MalformedPayloadException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Versioned JSON codec for [WorkEnvelope].
 *
 * The version is checked *before* the payload is decoded, so an unknown version fails visibly
 * instead of being silently coerced into a default shape.
 */
object EnvelopeCodec {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = false
    }

    fun encode(envelope: WorkEnvelope): String = json.encodeToString(WorkEnvelope.serializer(), envelope)

    fun decode(raw: String): WorkEnvelope {
        val element = try {
            json.parseToJsonElement(raw)
        } catch (error: Throwable) {
            throw MalformedPayloadException("Durable payload is not valid JSON", error)
        }
        val obj = element as? JsonObject
            ?: throw MalformedPayloadException("Durable payload is not a JSON object")
        val version = obj["schemaVersion"]?.jsonPrimitive?.intOrNull
            ?: throw MalformedPayloadException("Durable payload has no schemaVersion")
        if (version != WorkEnvelope.CURRENT_SCHEMA_VERSION) {
            throw UnsupportedSchemaVersionException(version)
        }
        return try {
            json.decodeFromString(WorkEnvelope.serializer(), raw)
        } catch (error: Throwable) {
            throw MalformedPayloadException("Durable payload does not match the envelope schema", error)
        }
    }
}

