@file:Suppress("unused")

package dev.brewkits.kmpworkmanager.jvm.durable

// The durable JVM artifact now delegates to the cross-platform Room Scheduler Engine
// (kmpworker-room-durable). These type aliases preserve the Kotlin source names that the
// pre-Room releases published, so consumers that import the persisted models and the missed
// run policy keep compiling against the one shared implementation.

typealias DurableWorkPayload = dev.brewkits.kmpworkmanager.durable.room.DurableWorkPayload
typealias DurableTrigger = dev.brewkits.kmpworkmanager.durable.room.DurableTrigger
typealias DurableRetryPolicy = dev.brewkits.kmpworkmanager.durable.room.DurableRetryPolicy
typealias DurableChainStep = dev.brewkits.kmpworkmanager.durable.room.DurableChainStep
typealias DurableMissedRunPolicy = dev.brewkits.kmpworkmanager.durable.room.DurableMissedRunPolicy
typealias MissedRunPolicy = dev.brewkits.kmpworkmanager.durable.room.MissedRunPolicy
typealias DurablePayloadCodec = dev.brewkits.kmpworkmanager.durable.room.DurablePayloadCodec
typealias DurableWorkState = dev.brewkits.kmpworkmanager.durable.room.DurableWorkState
typealias DurableQuarantinedItem = dev.brewkits.kmpworkmanager.durable.room.DurableQuarantinedItem
typealias DurableUnresolvedWork = dev.brewkits.kmpworkmanager.durable.room.DurableUnresolvedWork
typealias MalformedPayloadException = dev.brewkits.kmpworkmanager.durable.room.MalformedPayloadException
typealias UnsupportedPayloadVersionException =
    dev.brewkits.kmpworkmanager.durable.room.UnsupportedPayloadVersionException
typealias UnsupportedSchemaVersionException =
    dev.brewkits.kmpworkmanager.durable.room.UnsupportedSchemaVersionException
typealias StorageUnavailableException = dev.brewkits.kmpworkmanager.durable.room.StorageUnavailableException
