# KMP WorkManager Core

Core is the platform-neutral backend SPI v1 and worker runtime. It is published as
`dev.brewkits:kmpworkmanager-core` at the same version as the Android facade.
Core is Kotlin Multiplatform with a JVM target, so Android applications and JVM
Desktop applications can consume the same contracts.

Declare the Core dependency in a JVM project.

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-core:3.5.0")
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

Android and JVM Desktop are the supported first-party platforms.
The Android implementation and its existing `KmpWorkManager.initialize` API live in
`dev.brewkits:kmpworkmanager`, which exposes Core transitively. A built-in Desktop
scheduler is tracked by #8.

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
`BackendConfiguration.minFreeDiskSpaceBytes` cannot appear in Core. This is a breaking
facade migration for the next major release. The Android facade retains the
existing `KmpWorkManagerConfig` constructor, and portable Android constraints
retain their meaning. The existing tolerant JSON configuration ignores the former iOS
setting in persisted JSON. The legacy iOS sources and API snapshots are retained
for the retirement work tracked by #27–#29. They are excluded from the active build
graph because Core has no Native variant.
