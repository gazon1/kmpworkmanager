package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.utils.currentTimeMillis

internal inline fun <T> measureTimeMillis(block: () -> T): Pair<T, Long> {
    val start = currentTimeMillis()
    val result = block()
    val duration = currentTimeMillis() - start
    return Pair(result, duration)
}
