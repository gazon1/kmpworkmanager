package dev.brewkits.kmpworkmanager.utils

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import java.util.ServiceLoader

/**
 * Resolves the platform sink published by the host artifact.
 *
 * The Android facade ships a `META-INF/services/dev.brewkits.kmpworkmanager.utils.PlatformLogSink`
 * descriptor, so a plain ServiceLoader lookup finds it without any initialization order coupling
 * between the two modules. When no host is present — Core used on its own, e.g. on the JVM — the
 * records go to stdout instead, so nothing is silently dropped.
 */
@OptIn(InternalKmpWorkManagerApi::class)
internal actual fun defaultLogSink(): PlatformLogSink =
    ServiceLoader.load(PlatformLogSink::class.java, PlatformLogSink::class.java.classLoader)
        .firstOrNull() ?: PlatformLogSink { level, tag, message, throwable ->
            println("[${level.name}] $tag: $message")
            throwable?.printStackTrace()
        }
