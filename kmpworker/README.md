# KMP WorkManager Android Facade

[![JitPack](https://jitpack.io/v/gazon1/kmpworkmanager.svg)](https://jitpack.io/#gazon1/kmpworkmanager)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Kotlin](https://img.shields.io/badge/kotlin-2.1.21-blue.svg?logo=kotlin)](http://kotlinlang.org)
[![Platform](https://img.shields.io/badge/platform-android-lightgrey)](https://kotlinlang.org/docs/multiplatform.html)

The Android compatibility artifact (`com.github.gazon1.kmpworkmanager:kmpworkmanager`) provides
WorkManager and AlarmManager integration and exposes the portable
[Core SPI and runtime](../kmpworker-core/README.md) transitively.
Android and JVM Desktop are the supported first-party platforms; JVM backend
authors consume Core directly.

See the [root README](../README.md) for current installation instructions.
The sections below document previous releases. iOS was removed in 4.0.0 - see the
[4.0.0 migration guide](../docs/MIGRATION_V4.0.0.md).

---

## ⚠️ Migrating to Factory Pattern

The library uses a **worker factory pattern** (introduced in v2.x) that replaces the old hardcoded worker registration. If you are upgrading from an early version, follow the guide below.

> **Note on versioning**: `v2.x.y` is the Maven artifact version (e.g. `2.4.0`).
> The migration steps below apply if you are coming from a pre-v2.0 release.

### Key Changes
- ✅ **Worker factory pattern** replaces hardcoded workers
- **iOS Info.plist auto-reading** - removed in 4.0.0 (iOS is no longer a supported platform)
- ❌ **`WorkerTypes` object removed** (define your own)
- ❌ **`kmpWorkerModule()` removed in v3.3.0** — use `KmpWorkManager.initialize(workerFactory = …)`

### Getting Started
Follow the quick start guide below to integrate KMP WorkManager in your project.

### Quick Migration Example

**Before (pre-v3.3)**:
```kotlin
startKoin {
    modules(kmpWorkerModule(workerFactory = MyWorkerFactory()))  // ❌ No longer works
}
```

**After (v3.3+)** — no DI framework required:
```kotlin
// 1. Create worker factory
class MyWorkerFactory : AndroidWorkerFactory {
    override fun createWorker(workerClassName: String) = when (workerClassName) {
        "SyncWorker" -> SyncWorker()
        else -> null
    }
}

// 2. Initialize directly
KmpWorkManager.initialize(
    context = this,                   // Android only
    workerFactory = MyWorkerFactory()
)
```

---

## Features

**Unified API** - Single interface across the Android facade and the JVM backend
✅ **Multiple Trigger Types** - OneTime, Periodic, Exact, Windowed, ContentUri (Android)
✅ **Task Chains** - Sequential and parallel task execution with state restoration
✅ **Constraints** - Network, charging, battery, storage requirements
✅ **ExistingPolicy** - KEEP or REPLACE duplicate tasks
✅ **Type-Safe Serialization** - Reified inline extensions for automatic JSON conversion
✅ **Professional Logging** - 5-level structured logging (VERBOSE, DEBUG, INFO, WARN, ERROR)
✅ **Data Integrity** - CRC32 validation with automatic corruption recovery (v2.1.3+)
✅ **Self-Healing Architecture** - Automatic recovery from file corruption and race conditions (v2.2.0+)
✅ **O(1) Queue Performance** - 13-40x faster than v2.0 with intelligent compaction (v2.0.2+)
✅ **Optimized Maintenance** - Smart scheduling runs immediately if overdue (v2.2.0+)
**Timeout Protection** - Automatic timeout handling per task type (v2.1.4+)
✅ **Production Ready** - 60+ tests including integration and stress tests (v2.2.0+)

## Installation

### Gradle (Kotlin DSL)

```kotlin
commonMain.dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.1.0")
}
```

### Version Catalog

```toml
[versions]
kmpworkmanager = "v4.1.0"

[libraries]
kmpworkmanager = { module = "com.github.gazon1.kmpworkmanager:kmpworkmanager", version.ref = "kmpworkmanager" }
```

## Quick Start

### 1. Define Worker Identifiers

```kotlin
// commonMain - MyWorkers.kt
object MyWorkers {
    const val SYNC = "SyncWorker"
    const val UPLOAD = "UploadWorker"
}
```

### 2. Implement Workers

**Android:**

```kotlin
// androidMain - SyncWorker.kt
class SyncWorker : AndroidWorker {
    override suspend fun doWork(input: String?): Boolean {
        // Your sync logic
        delay(2000)
        TaskEventBus.emit(TaskCompletionEvent("Sync", true, "✅ Synced"))
        return true
    }
}
```

### 3. Create Worker Factory

**Android:**

```kotlin
// androidMain - MyWorkerFactory.kt
class MyWorkerFactory : AndroidWorkerFactory {
    override fun createWorker(workerClassName: String): AndroidWorker? {
        return when (workerClassName) {
            MyWorkers.SYNC -> SyncWorker()
            MyWorkers.UPLOAD -> UploadWorker()
            else -> null
        }
    }
}
```

### 4. Initialize Koin with Factory

**Android:**

```kotlin
// Android - Application.kt
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(
            context = this,
            workerFactory = MyWorkerFactory()
        )
    }
}
```

### 5. Schedule Tasks

```kotlin
class MyViewModel(
    private val scheduler: BackgroundTaskScheduler
) {
    suspend fun scheduleSync() {
        scheduler.enqueue(
            id = "data-sync",
            trigger = TaskTrigger.OneTime(initialDelayMs = 5000),
            workerClassName = MyWorkers.SYNC,  // ✅ Use your constant
            constraints = Constraints(requiresNetwork = true)
        )
    }
}
```

## Usage Examples

### One-Time Task

```kotlin
scheduler.enqueue(
    id = "upload-task",
    trigger = TaskTrigger.OneTime(initialDelayMs = 10_000),
    workerClassName = MyWorkers.UPLOAD,  // Use constant from MyWorkers
    constraints = Constraints(
        requiresNetwork = true,
        requiresCharging = false
    )
)
```

### Periodic Task

```kotlin
scheduler.enqueue(
    id = "periodic-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 900_000), // 15 min
    workerClassName = MyWorkers.SYNC,  // Use constant from MyWorkers
    policy = ExistingPolicy.KEEP
)
```

### Task Chains

```kotlin
// Define your workers first
object MyWorkers {
    const val DOWNLOAD = "DownloadWorker"
    const val PROCESS = "ProcessWorker"
    const val UPLOAD = "UploadWorker"
}

// Sequential: Download → Process → Upload
scheduler.beginWith(TaskRequest(MyWorkers.DOWNLOAD))
    .then(TaskRequest(MyWorkers.PROCESS))
    .then(TaskRequest(MyWorkers.UPLOAD))
    .enqueue()

// Parallel: (Download ∥ Sync) → Process
scheduler.beginWith(
    listOf(
        TaskRequest(MyWorkers.DOWNLOAD),
        TaskRequest(MyWorkers.SYNC)
    )
)
    .then(TaskRequest(MyWorkers.PROCESS))
    .enqueue()
```

### Type-Safe Serialization

Use extension functions for automatic JSON serialization of input data:

```kotlin
// 1. Define your data model
@Serializable
data class UploadData(
    val fileUrl: String,
    val fileName: String,
    val size: Long
)

// 2. Pass object directly (no manual JSON conversion!)
scheduler.enqueue(
    id = "upload-file",
    trigger = TaskTrigger.OneTime(),
    workerClassName = MyWorkers.UPLOAD,
    input = UploadData(
        fileUrl = "https://example.com/file.zip",
        fileName = "data.zip",
        size = 1024000
    ),
    constraints = Constraints(requiresNetwork = true)
)

// 3. Worker receives JSON string
class UploadWorker : AndroidWorker {
    override suspend fun doWork(input: String?): Boolean {
        val data = input?.let { Json.decodeFromString<UploadData>(it) }
        // Use data.fileUrl, data.fileName, data.size
        return uploadFile(data)
    }
}
```

**Type-safe chains**:

```kotlin
@Serializable
data class DownloadRequest(val url: String, val priority: Int)

@Serializable
data class ProcessRequest(val inputPath: String, val format: String)

// Sequential with typed input
scheduler.beginWith(
    workerClassName = MyWorkers.DOWNLOAD,
    input = DownloadRequest("https://...", priority = 1)
)
    .then(TaskRequest(MyWorkers.PROCESS))
    .enqueue()

// Parallel with typed inputs
scheduler.beginWith(
    TaskSpec(MyWorkers.FETCH_USERS, input = FetchRequest("/users")),
    TaskSpec(MyWorkers.FETCH_POSTS, input = FetchRequest("/posts"))
)
    .then(TaskRequest(MyWorkers.MERGE_DATA))
    .enqueue()
```

**Benefits**:
- ✅ Compile-time type safety
- ✅ No manual JSON conversion
- ✅ Refactoring-friendly (rename fields, IDE updates all)
- ✅ Reduce boilerplate code

### Android-Only Triggers

```kotlin
// Define Android-specific workers
object AndroidWorkers {
    const val MEDIA = "MediaWorker"
    const val CLEANUP = "CleanupWorker"
}

// Content URI monitoring
scheduler.enqueue(
    id = "media-observer",
    trigger = TaskTrigger.ContentUri(
        uriString = "content://media/external/images/media",
        triggerForDescendants = true
    ),
    workerClassName = AndroidWorkers.MEDIA
)

// Device idle
scheduler.enqueue(
    id = "maintenance",
    trigger = TaskTrigger.DeviceIdle,
    workerClassName = AndroidWorkers.CLEANUP
)
```

### Logging

The library exposes a small, stable logging facade (`dev.brewkits.kmpworkmanager.utils.Logger`) backed internally by [Kermit](https://github.com/touchlab/Kermit). Kermit types are an implementation detail and do not appear in the public API.

```kotlin
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags

Logger.i(LogTags.WORKER, "Task completed successfully")
Logger.e(LogTags.SCHEDULER, "Failed to schedule", exception)

// Lazy overloads: the message lambda is only evaluated when the level is enabled.
Logger.v(LogTags.QUEUE) { "Queue depth: ${queue.size}" }
```

**Levels and filtering.** Five levels, in increasing severity: `VERBOSE`, `DEBUG_LEVEL`, `INFO`, `WARN`, `ERROR` (methods `v/d/i/w/e`). The standalone `Logger` facade defaults to `VERBOSE` (log everything), but `KmpWorkManager.initialize` applies `KmpWorkManagerConfig.logLevel`, whose own default is `INFO`. In normal library usage the effective threshold is therefore `INFO` unless you lower it:

```kotlin
val config = KmpWorkManagerConfig(logLevel = Logger.Level.DEBUG_LEVEL)
// or at runtime:
Logger.setMinLevel(Logger.Level.INFO)
```

**Custom loggers (exclusive routing).** Implement `CustomLogger` to route records to analytics/crash reporting. When a custom logger is installed it is the *only* destination — the platform writer is bypassed (routing is exclusive, not additive). Pass `null` to restore native platform output:

```kotlin
class AnalyticsLogger : CustomLogger {
    override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
        // ...
    }
}
Logger.setCustomLogger(AnalyticsLogger())   // platform output is bypassed
Logger.setCustomLogger(null)                // restores Logcat
```

The original `Throwable` is passed through to `CustomLogger.log` (not a pre-stringified stack trace).

**Platform output.** The facade is platform-neutral: it lives in Core (`com.github.gazon1.kmpworkmanager:kmpworkmanager-core`) and publishes every record to the sink supplied by the host artifact — `dev.brewkits.kmpworkmanager.utils.PlatformLogSink`, discovered through `java.util.ServiceLoader`. Core therefore pulls in no platform SDK, and the host decides where the text ends up.

On Android the facade registers a sink that writes to Logcat: the caller's tag becomes the Logcat tag, the message text is passed through unchanged, and the original `Throwable` is handed to `android.util.Log` as a throwable. `%`, `%@`, and `%s` in caller-supplied messages are therefore emitted literally and are never interpreted as format specifiers. When no host sink is present (Core used on its own, e.g. on the JVM), records go to stdout.

**Dependency/version note.** Kermit is pinned at `co.touchlab:kermit:2.0.6` and is a Core dependency. Newer releases (2.0.8/2.1.0 and 2.2.x) are compiled with Kotlin 2.2/2.3 metadata, which this project's Kotlin 2.1.21 toolchain cannot consume; 2.0.6 is the newest release built with compatible (Kotlin 2.0.x) metadata. The version is centralized in `gradle/libs.versions.toml`.

**Sample app sink.** The `composeApp` sample demonstrates an application-owned log sink: it configures its own Kermit logger with the platform writer plus a `LogStoreBridge` (a Kermit `LogWriter`) that forwards records into the in-app `LogStore`/log viewer through a bounded, ordered queue with an explicit coroutine scope and `shutdown()` lifecycle. That bridge and the `LogStore`/viewer remain sample-only code; nothing sample-specific is shipped in the library artifact.

## Platform Support Matrix

| Feature | Android | JVM (Desktop) |
|---------|---------|----------------|
| OneTime Tasks | OK WorkManager | OK in-process timer |
| Periodic Tasks | OK 15min minimum | OK in-process timer |
| Exact Alarms | OK `AlarmManager` | Best effort - an in-process timer, no OS alarm service |
| Task Chains | OK Continuation API | OK in-process chain runner |
| Constraints (Network, Charging) | OK Full support | Partial - see the JVM backend capability table |
| ContentUri Triggers | OK Supported | Android only |
| Battery/Storage Triggers | OK Supported | Android only |
| Device Idle | OK Supported | Android only |
| Device Idle | ✅ Supported | ❌ Android only |

## JVM Desktop Limitations

The JVM backend runs **inside your own process**. It is not an operating-system
scheduler, and it makes no promises that only an OS scheduler can keep:

- **No OS-managed scheduling**: the backend arms its own timers. Nothing wakes the
  process to run a task later.
- **No process-death survival**: a task that was armed and then lost with the process
  never runs.
- **No OS-managed background transfer**: the HTTP workers are ordinary calls.
- **Best-effort timing**: an "exact" trigger is an in-process timer, so the delay
  grows when the JVM is busy.
- **Good for**: desktop tools, local services and CI - places where the process is
  alive and the work is worth doing soon.

### Example: Handling JVM Uncertainty

```kotlin
// BAD: relying on a scheduled task to run after the desktop app is closed
scheduler.enqueue(
    id = "critical-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 900_000),
    workerClassName = "SyncWorker"
)

// GOOD: do the important work in the foreground, and re-arm the opportunistic one
class MyApp {
    fun onStart() {
        scope.launch {
            repository.syncNow()
            scheduler.enqueue(
                id = "cache-refresh",
                trigger = TaskTrigger.Periodic(intervalMs = 900_000),
                workerClassName = "CacheRefreshWorker"
            )
        }
    }
}
```

See [docs/jvm-backend.md](../docs/jvm-backend.md) for the full capability table.

---

## Android Specific

### WorkManager Configuration

```kotlin
// build.gradle.kts
android {
    defaultConfig {
        manifestPlaceholders["workManagerInitProvider"] = "androidx.startup"
    }
}
```

### Exact Alarms

`TaskTrigger.Exact` works out of the box via `AlarmManager.setExactAndAllowWhileIdle` — no
subclassing needed. Requires the `SCHEDULE_EXACT_ALARM` permission on Android 12+ (see
`docs/platform-setup.md`). On the JVM backend the same trigger is an in-process
timer — best effort only, and it stops when the process exits.

## Requirements

- **Kotlin**: 2.1.21+
- **Android**: API 26+ (Android 8.0)

## Documentation

- [Full Documentation](https://github.com/brewkits/kmpworkmanager)
- [API Reference](https://github.com/brewkits/kmpworkmanager/wiki)
- [Migration Guide](https://github.com/brewkits/kmpworkmanager/blob/main/CHANGELOG.md)

## License

```
Copyright 2026 Brewkits

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

## Contributing

Contributions are welcome! Please read [CONTRIBUTING.md](../CONTRIBUTING.md) first.

## Support

- **Issues**: [GitHub Issues](https://github.com/brewkits/kmpworkmanager/issues)
- **Discussions**: [GitHub Discussions](https://github.com/brewkits/kmpworkmanager/discussions)

---

## ⭐ Star Us on GitHub!

If KMP WorkManager saves you time, please give us a star!

It helps other developers discover this project.

[⬆️ Back to Top](#kmp-workmanager)

---

Made with ❤️ by **Nguyễn Tuấn Việt** at **Brewkits**

**Support**: [GitHub Issues](https://github.com/brewkits/kmpworkmanager/issues) • **Security**: see [SECURITY.md](https://github.com/brewkits/kmpworkmanager/blob/main/SECURITY.md)
