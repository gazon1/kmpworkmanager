@file:JvmName("TimeUtils_androidKt")

package dev.brewkits.kmpworkmanager.utils

import kotlinx.datetime.Clock
import kotlin.jvm.JvmName

fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

internal fun currentTimeMillis(clock: Clock): Long = clock.now().toEpochMilliseconds()
