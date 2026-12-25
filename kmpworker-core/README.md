# KMP WorkManager Core

Core is the platform-neutral backend SPI v1 and worker runtime. It is published as
`com.github.gazon1.kmpworkmanager:kmpworkmanager-core` at the same version as the Android facade.
Core is Kotlin Multiplatform with a JVM target, so Android applications and JVM
Desktop applications can consume the same contracts.

Declare the Core dependency in a JVM project.

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v4.1.0")
}
```

Use `dev.brewkits.kmpworkmanager.backend.BackendRuntime.create(backend, workerFactory)`
to start a fresh `PlatformBackend` with a `WorkerFactory`. Schedule through
`runtime.operations`, collect completion/progress flows, and call `runtime.close()`
when the application is done. Check `BackendResult.Unsupported` when invoking optional
operations. The backend supplies scheduling, persistence, and recovery capabilities.

The [external JVM backend sample](../samples/external-backend) implements a backend
and runs against the published Maven coordinates. Run it with
`scripts/test-core-consumer.sh` from the repository root.

The [Backend Developer Guide](../docs/backend-developer-guide.md) is the canonical guide for
backend authors: it walks through the artifacts, the SPI, the capability and result semantics,
the lifecycle, the conformance suite and the troubleshooting of a third-party backend. The
reusable conformance suite is published as `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing`; see the
[external backend sample](../samples/external-backend/README.md) for a standalone project that
runs it against its own backend.

Core also owns the platform-neutral calendar contract: `RecurrenceRule` names a wall-clock
recurrence (`Daily`, `Weekly`) and `RecurrenceCalculator` calculates the next boundary from an
explicit current time and time zone - pure arithmetic, no system clock, no system zone. A
backend asks Core when the next run is and keeps the timer lifecycle for itself. The decision
is recorded in
[ADR-002](../docs/decisions/2026-12-23-core-calendar-recurrence.md).

Android and JVM Desktop are the supported first-party platforms.
The Android implementation and its existing `KmpWorkManager.initialize` API live in
`com.github.gazon1.kmpworkmanager:kmpworkmanager`, which exposes Core transitively. The official in-process
JVM Desktop backend lives in [`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm`](../kmpworker-jvm/README.md)
and depends on Core only; its capability table is in
[docs/jvm-backend.md](../docs/jvm-backend.md).

## Logging

Core ships the logging facade (`dev.brewkits.kmpworkmanager.utils.Logger`) that the Android
facade re-exports. It is a thin wrapper over [Kermit](https://github.com/touchlab/Kermit) — the
engine owns severity filtering and the writer list, and no Kermit type appears in the public API.

Core is platform-neutral, so it does not bind to a platform logging API. Every record is published
to the sink supplied by the host artifact
(`dev.brewkits.kmpworkmanager.utils.PlatformLogSink`, discovered through `java.util.ServiceLoader`),
which keeps Core free of platform dependencies. A JVM application that depends on Core alone can
install its own sink the same way; without one, records go to stdout.

## Migration boundary

The package names of portable SPI and worker/domain declarations are preserved.
The old facade's `KmpWorkManagerRuntime.create` and `scheduler` remain available
through the Android artifact. Core uses the portable `BackendRuntime` entry point
and `BackendConfiguration` plus an optional explicit logger/event store.

The previous `Constraints.exactAlarmIOSBehavior` constructor/property and
`BackendConfiguration.minFreeDiskSpaceBytes` constructor/property were removed in 4.0.0:
both settings were iOS-only, and the Core contract does not carry platform-specific
policy. Recompile consumers against the new artifacts and drop those arguments when
creating or copying constraints and backend configuration.

The Android facade retains the existing `KmpWorkManagerConfig` constructor, and the
portable Android constraints retain their meaning. The legacy iOS sources and API
snapshots were retired together with the 4.0.0 platform change.
