package dev.brewkits.kmpworkmanager.utils

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import java.util.ServiceLoader

@OptIn(InternalKmpWorkManagerApi::class)
internal actual fun defaultLogSink(): PlatformLogSink =
    ServiceLoader.load(PlatformLogSink::class.java, PlatformLogSink::class.java.classLoader)
        .firstOrNull() ?: PlatformLogSink { _, message -> println(message) }
