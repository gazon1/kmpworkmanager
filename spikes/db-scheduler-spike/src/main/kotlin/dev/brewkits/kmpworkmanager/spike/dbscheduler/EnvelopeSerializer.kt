package dev.brewkits.kmpworkmanager.spike.dbscheduler

import com.github.kagkarlsson.scheduler.serializer.Serializer

/**
 * db-scheduler serializer backed by kotlinx.serialization JSON.
 *
 * db-scheduler defaults to `Serializer.DEFAULT_JAVA_SERIALIZER` (Java object serialization). The
 * spike explicitly installs this serializer instead, so the persisted `task_data` blob is UTF-8
 * JSON and stays readable across JVM/library upgrades.
 */
class EnvelopeSerializer : Serializer {

    override fun serialize(data: Any?): ByteArray {
        require(data is WorkEnvelope) {
            "db-scheduler may only persist WorkEnvelope payloads, got ${data?.javaClass?.name}"
        }
        return EnvelopeCodec.encode(data).toByteArray(Charsets.UTF_8)
    }

    override fun <T : Any> deserialize(clazz: Class<T>, serializedData: ByteArray): T {
        require(clazz == WorkEnvelope::class.java) {
            "db-scheduler may only deserialize WorkEnvelope payloads, got ${clazz.name}"
        }
        @Suppress("UNCHECKED_CAST")
        return EnvelopeCodec.decode(String(serializedData, Charsets.UTF_8)) as T
    }
}

