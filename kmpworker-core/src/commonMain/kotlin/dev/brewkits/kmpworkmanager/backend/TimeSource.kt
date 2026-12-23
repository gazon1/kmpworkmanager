package dev.brewkits.kmpworkmanager.backend

/**
 * Wall-clock reading used for telemetry timestamps and durations.
 *
 * Kept behind a single function so the runtime never mixes several clock sources and so a
 * platform can swap the implementation without touching the runtime logic.
 */
internal expect fun currentTimeMillis(): Long
