# Platform Setup Guide

Comprehensive guide for configuring KMP WorkManager on Android and JVM Desktop.

## Table of Contents

- [Android Setup](#android-setup)
- [JVM Desktop Setup](#jvm-desktop-setup)
- [Testing Background Tasks](#testing-background-tasks)
- [Troubleshooting](#troubleshooting)

---

## Android Setup

### 1. Dependencies

Add the JitPack repository and the dependency to your Gradle files:

```kotlin
// settings.gradle.kts
repositories {
    mavenCentral()
    google()
    maven { url = uri("https://jitpack.io") }
}
```

Add to your `build.gradle.kts`:

```kotlin
kotlin {
    sourceSets {
        androidMain.dependencies {
            // KMP WorkManager (required)
            implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.1.0")

            // WorkManager (optional - already included transitively)
            implementation("androidx.work:work-runtime-ktx:2.11.0")

            // For Kotlin coroutines support
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
        }
    }
}
```

---

### 2. AndroidManifest.xml Configuration

#### Required Permissions

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <!-- Schedule exact alarms (Android 12+) -->
    <uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />

    <!-- Post notifications (Android 13+) -->
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <!-- Foreground service for heavy tasks -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />

    <!-- Wake lock (for exact alarms) -->
    <uses-permission android:name="android.permission.WAKE_LOCK" />

    <!-- Internet (if your tasks need network) -->
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <application
        android:name=".KMPWorkManagerApp"
        ...>

        <!-- WorkManager Worker -->
        <provider
            android:name="androidx.startup.InitializationProvider"
            android:authorities="${applicationId}.androidx-startup"
            android:exported="false"
            tools:node="merge">
            <meta-data
                android:name="androidx.work.WorkManagerInitializer"
                android:value="androidx.startup" />
        </provider>

        <!-- Alarm Receiver for exact alarms -->
        <receiver
            android:name="dev.brewkits.kmpworkmanager.sample.background.data.AlarmReceiver"
            android:enabled="true"
            android:exported="false" />

    </application>
</manifest>
```

---

### 3. Application Class Setup

Create an Application class to initialize the library:

```kotlin
class KMPWorkManagerApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Initialize KmpWorkManager with your worker factory
        // (Uses AndroidWorkerFactoryGenerated if you use kmpworker-ksp)
        KmpWorkManager.initialize(
            context = this,
            workerFactory = AndroidWorkerFactoryGenerated()
        )
    }
}
```

Register in `AndroidManifest.xml`:

```xml
<application
    android:name=".KMPWorkManagerApp"
    ...>
</application>
```

---

### 4. Request Runtime Permissions (Android 13+)

For Android 13+, request notification permission at runtime:

```kotlin
class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            println("Notification permission granted")
        } else {
            println("Notification permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        }

        // Request exact alarm permission for Android 12+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = getSystemService(AlarmManager::class.java)
            if (!alarmManager.canScheduleExactAlarms()) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).also {
                    startActivity(it)
                }
            }
        }
    }
}
```

---

### 5. ProGuard Rules (if using R8/ProGuard)

Add to `proguard-rules.pro`:

```proguard
# Keep WorkManager classes
-keep class androidx.work.** { *; }
-keep class dev.brewkits.kmpworkmanager.sample.background.** { *; }

# Keep Kotlin coroutines
-keepclassmembernames class kotlinx.** { *; }
```

---

### 6. Worker Implementation

Implement workers using the `AndroidWorker` interface. Add `@Worker(name = ...)` so the KSP plugin generates `AndroidWorkerFactoryGenerated` automatically — no manual factory boilerplate needed.

```kotlin
// androidMain
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

@Worker(name = "SyncWorker")
class SyncWorker : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        return try {
            // Your sync logic here
            WorkerResult.Success("Sync complete")
        } catch (e: Exception) {
            WorkerResult.Retry(reason = "Sync failed: ${e.message}")
        }
    }
}

@Worker(name = "UploadWorker")
class UploadWorker : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        return try {
            // Your upload logic here
            WorkerResult.Success("Upload complete")
        } catch (e: Exception) {
            WorkerResult.Retry(reason = "Upload failed: ${e.message}")
        }
    }
}
```

The `name` value must match the `workerClassName` passed to `scheduler.enqueue(...)`. KSP generates `AndroidWorkerFactoryGenerated` containing all `@Worker`-annotated classes — pass it to `KmpWorkManager.initialize(workerFactory = AndroidWorkerFactoryGenerated())`.

---

### 7. Android-Specific Features

#### Heavy Tasks (Foreground Service)

For tasks longer than 10 minutes, set `isHeavyTask = true`:

```kotlin
scheduler.enqueue(
    id = "ml-training",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "MLTrainingWorker",
    constraints = Constraints(
        isHeavyTask = true,
        requiresCharging = true
    )
)
```

This uses `KmpHeavyWorker` which runs as a foreground service.

#### Expedited Work

`expedited` is **not** a `Constraints` field. Expediting on Android is driven by
`TaskRequest.priority` instead — `CRITICAL`/`HIGH` map to `setExpedited()` (subject to
delay/heavy/charging/unmetered checks); this is chain-step-only (`TaskRequest`), since plain
`enqueue()` has no priority parameter:

```kotlin
scheduler.beginWith(
    TaskRequest(workerClassName = "SyncWorker", priority = TaskPriority.CRITICAL)
).enqueue(id = "urgent-sync")
```

#### ContentUri Triggers

Monitor MediaStore changes:

```kotlin
scheduler.enqueue(
    id = "media-observer",
    trigger = TaskTrigger.ContentUri(
        uriString = "content://media/external/images/media",
        triggerForDescendants = true
    ),
    workerClassName = "MediaSyncWorker"
)
```

#### Exact Alarms: Persistence and Recovery

`TaskTrigger.Exact` is backed by `AlarmManager`, and `AlarmManager` forgets its alarms:
at a reboot, at a force stop of the app, and whenever the OS reclaims them. The library
persists the metadata of every exact alarm, and one **reconciliation** brings the persisted
records and the alarms of `AlarmManager` back in line. The same operation runs from three
triggers:

| Trigger | What happened | What the reconciliation does |
|---|---|---|
| The app process starts (e.g. after a force stop) | AlarmManager dropped the registrations, the metadata survived | The alarms that are still to come are armed again |
| `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` | The device rebooted or the app was updated | Same as above |
| `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` | The user granted (or revoked) the `SCHEDULE_EXACT_ALARM` permission | Same as above |

The reconciliation is **idempotent** — calling it twice arms the same alarms, not twice as
many — and it is **race-safe**: the record of an alarm is read again right before it is
armed, so a cancellation or a replacement that happens during the reconciliation wins over
the older snapshot.

**The policy of an overdue alarm.** An alarm whose time has passed while the app was not
running is **dropped, not fired**. Its metadata is removed and a warning is logged, so the
loss is visible instead of turning into a burst of catch-up runs. If your app needs a
different behaviour, schedule the task again when it detects that the window has passed.

**A missing permission never deletes a record.** While `SCHEDULE_EXACT_ALARM` is not
granted, the reconciliation does nothing and the metadata stays where it is — it is restored
as soon as the permission is available (the permission-changed broadcast) or at the next
start of the app.

**Consumer requirement.** The library declares the receiver that reacts to the
permission-changed broadcast in its own manifest, which is merged into the manifest of the
consumer app — no code and no manifest entry is needed in the app. If your app declares a
receiver with the same name (`dev.brewkits.kmpworkmanager.background.data.ExactAlarmPermissionReceiver`),
the app's own declaration wins the merge, and it has to listen to
`android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` itself. The merge is
verified by the Gradle task `verifyExactAlarmRecoveryManifest`.

---

## JVM Desktop Setup

> [!NOTE]
> **The JVM backend is in-process.**
>
> The JVM backend schedules work on the JVM's own executor. It does **not** use an OS
> scheduler, does not survive process death and does not provide OS-managed background
> transfer. Use the Android backend when the work must survive a restart.

### 1. Dependencies

Add the JitPack repository (see [Android Setup](#android-setup)) and the dependencies to your
`build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.1.0")  // JVM backend (includes Core)
    // Optional - only if you use the built-in HTTP workers.
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:v4.1.0")
}
```

### 2. Create the runtime

The backend owns its own lifecycle. Create one runtime per application and keep it
alive for as long as the application runs:

```kotlin
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.jvm.JvmBackend

val runtime = BackendRuntime.create(JvmBackend(), MyWorkerFactory())
val scheduler = runtime.scheduler
```

### 3. Worker implementation

Implement the portable `Worker` interface - the same interface the Android facade uses,
so a worker can be shared between the two targets:

```kotlin
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

@Worker(name = "SyncWorker")
class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        if (env.isCancelled()) return WorkerResult.Failure("Cancelled")
        return WorkerResult.Success("Synced")
    }
}
```

With `kmpworker-ksp` applied, the portable factory is generated for you:

```kotlin
val runtime = BackendRuntime.create(JvmBackend(), WorkerFactoryGenerated())
```

### 4. Shutdown

Close the runtime when the application terminates, so pending work is released cleanly:

```kotlin
runtime.close()
```

### 5. JVM-specific notes

* The backend runs on the JVM's own threads - there is no background daemon and no
  process-death recovery.
* File downloads and uploads use the JVM file system; the partial-file policy of the
  HTTP workers is unchanged.
* There is no push channel and no telemetry hook on the JVM backend.

Full details: [`docs/jvm-backend.md`](jvm-backend.md).

---

## Testing Background Tasks

### Android Testing

#### 1. Force Run WorkManager Task

```bash
# View all scheduled tasks
adb shell dumpsys jobscheduler | grep KmpWorker

# Force run a task (requires WorkManager Test helpers)
adb shell am broadcast -a androidx.work.diagnostics.REQUEST_DIAGNOSTICS

# Check WorkManager database
adb shell sqlite3 /data/data/YOUR.PACKAGE.NAME/databases/androidx.work.workdatabase "SELECT * FROM WorkSpec"
```

#### 2. Test Doze Mode

```bash
# Unplug device
adb shell dumpsys battery unplug

# Enter Doze mode
adb shell dumpsys deviceidle force-idle

# Exit Doze mode
adb shell dumpsys deviceidle unforce

# Reset battery
adb shell dumpsys battery reset
```

#### 3. Test Exact Alarms

```bash
# Check if app can schedule exact alarms
adb shell dumpsys alarm | grep YOUR.PACKAGE.NAME

# View next alarm
adb shell dumpsys alarm | grep -A 20 "Next alarm clock"
```

---

### JVM Desktop Testing

#### 1. Run the work directly

The fastest loop is a plain unit test - the backend runs in the same JVM as the test:

```kotlin
val runtime = BackendRuntime.create(JvmBackend(), SampleWorkerFactory())
runtime.scheduler.enqueue(
    id = "sync",
    trigger = TaskTrigger.OneTime(initialDelayMs = 0),
    workerClassName = "SyncWorker"
)
```

#### 2. Inspect the state

```kotlin
runtime.scheduler.observeTaskState("sync").collect { state -> println(state) }
runtime.scheduler.queryTasks()
```

#### 3. Verify with the published consumer

```sh
scripts/test-jvm-backend-consumer.sh
```

---

## Troubleshooting

### Android Issues

#### Tasks Not Running

**Problem**: Scheduled tasks never execute

**Solutions**:

1. Check WorkManager initialization:
   ```kotlin
   val workManager = WorkManager.getInstance(context)
   val workInfos = workManager.getWorkInfosForUniqueWork("task-id").get()
   println("Work state: ${workInfos.firstOrNull()?.state}")
   ```

2. Verify constraints are met:
   ```bash
   adb shell dumpsys battery unplug
   adb shell svc wifi enable
   ```

3. Check for Doze mode restrictions:
   ```bash
   adb shell dumpsys battery unplug
   adb shell dumpsys deviceidle whitelist +YOUR.PACKAGE.NAME
   ```

---

#### Exact Alarms Not Triggering

**Problem**: `TaskTrigger.Exact` doesn't fire (Android)

**Solutions**:

1. Check permission:
   ```kotlin
   val alarmManager = getSystemService(AlarmManager::class.java)
   val canSchedule = alarmManager.canScheduleExactAlarms()
   println("Can schedule exact alarms: $canSchedule")
   ```

2. Request permission manually:
   ```kotlin
   val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
   startActivity(intent)
   ```

3. Verify `AlarmReceiver` is registered in `AndroidManifest.xml`

4. Check that the alarm was not dropped as overdue: the library drops an exact alarm whose
   time has passed while the app was not running instead of firing it late. The drop is
   logged with the tag `ExactAlarm` (`Alarm '<id>' was due at ... and is overdue`).

5. If the app was force-stopped or the device rebooted, the alarm is restored at the next
   start of the app (or at the boot broadcast). See
   [Exact Alarms: Persistence and Recovery](#exact-alarms-persistence-and-recovery).

> **On the JVM backend, exact alarms do not exist.** The JVM backend advertises no
> `EXACT_TIME` capability - an exact trigger is rejected with an explicit unsupported
> result. Use `TaskTrigger.OneTime` or `TaskTrigger.Windowed` there.

---

#### Foreground Service Crashes

**Problem**: `KmpHeavyWorker` crashes with `ForegroundServiceStartNotAllowedException`

**Solutions**:

1. Add foreground service permission:
   ```xml
   <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
   ```

2. Request notification permission on Android 13+

3. Create proper notification channel:
   ```kotlin
   val channel = NotificationChannel(
       "heavy_task_channel",
       "Heavy Tasks",
       NotificationManager.IMPORTANCE_LOW
   )
   notificationManager.createNotificationChannel(channel)
   ```

---

### JVM Desktop Issues

#### Tasks Not Running

**Problem**: A scheduled task never executes.

**Solutions**:

1. Check that the runtime is still alive - the backend is in-process, so a closed
   runtime stops executing work.
2. Check that the worker factory resolves the worker name. The name must match the
   `workerClassName` passed to `enqueue(...)`.
3. A busy JVM delays the executor. Long-running work blocks other tasks - use a
   dedicated thread pool or the Android backend for heavy work.

#### Process Restarted, Work Lost

**Problem**: Tasks are gone after the application restarts.

**Solution**: This is expected. The JVM backend has no durable queue and no
process-death recovery. Use the Android backend (WorkManager) or implement a backend
with its own persistence.



### Android

1. **Use `TaskRequest.priority = TaskPriority.CRITICAL`/`HIGH` for urgent chain steps** (< 10 minutes) — `expedited` is not a real `Constraints` field
2. **Use `isHeavyTask = true` for long tasks** (> 10 minutes)
3. **Always handle `Result.retry()` for transient failures**
4. **Request permissions before scheduling tasks**
5. **Test in Doze mode** to ensure tasks run when expected

---

### JVM Desktop

1. **Treat the JVM backend as in-process.** Anything that must survive a restart needs
   the Android backend or a custom backend with its own persistence.
2. **Keep workers short**, or run heavy work on a dedicated executor.
3. **Close the runtime** on shutdown so pending work is released cleanly.

---

## Next Steps

- [Quick Start Guide](quickstart.md) - Get started quickly
- [API Reference](api-reference.md) - Complete API documentation
- [Task Chains](task-chains.md) - Build complex workflows
- [Constraints & Triggers](constraints-triggers.md) - All trigger types

---

Need help? [Open an issue](https://github.com/brewkits/kmpworkmanager/issues) or ask in [Discussions](https://github.com/brewkits/kmpworkmanager/discussions).
