package dev.brewkits.kmpworkmanager.durable.room

import kotlinx.coroutines.runBlocking

internal actual fun platformEpochMillis(): Long = System.currentTimeMillis()

internal actual fun <T> runBlockingCompat(block: suspend () -> T): T = runBlocking { block() }
