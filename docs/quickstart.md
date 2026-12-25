# Quick Start

Let's get KMP WorkManager running in your project. Should take about 5 minutes.

## Table of Contents

- [Installation](#installation)
- [Android Setup](#android-setup)
- [JVM Desktop Setup](#jvm-desktop-setup)
- [Your First Task](#your-first-task)
- [Create a Worker](#create-a-worker)
- [Next Steps](#next-steps)

---

## Installation

Add the JitPack repository to `settings.gradle.kts`:

```kotlin
repositories {
    mavenCentral()
    google()
    maven { url = uri("https://jitpack.io") }
}
```

Add KMP WorkManager to your `build.gradle.kts` (module level):

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.1.0")
            // Optional — only if you use the built-in HTTP workers (Http*/ParallelHttp*).
            // Requires Ktor 3; see docs/MIGRATION_V3.0.0.md.
            implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:v4.1.0")
        }
    }
}
```

Sync your project with Gradle files.

---

## Android Setup

### Step 1: Add Required Permissions

Add these permissions to your `AndroidManifest.xml`:

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <!-- Required for scheduling exact alarms (Android 12+) -->
    <uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />

    <!-- Required for notifications (Android 13+) -->
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <!-- Required for heavy tasks using foreground services -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />

    <application>
        <!-- Your app content -->
    </application>
</manifest>
```

### Step 2: Initialize in your Application class

Create or update your `Application` class:

```kotlin
class MyApp : Application() {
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

Update your `AndroidManifest.xml` to reference the Application class:

```xml
<application
    android:name=".MyApp"
    ...>
</application>
```

### Step 3: Add WorkManager Dependency (Optional)

KMP WorkManager uses WorkManager internally, but you may want to add it explicitly:

```kotlin
androidMain.dependencies {
    implementation("androidx.work:work-runtime-ktx:2.11.0")
}
```

---

## JVM Desktop Setup

### Step 1: Dependencies

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.1.0") // JVM backend (includes Core)
}
```

### Step 2: Create the runtime

The JVM backend runs inside your application's own process. Create one runtime and keep
it alive:

```kotlin
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.jvm.JvmBackend

val runtime = BackendRuntime.create(JvmBackend(), WorkerFactoryGenerated())
val scheduler = runtime.scheduler
```

> **The JVM backend is in-process.** It does not survive process death and it does not
> use an OS scheduler. If the work must survive a restart, use the Android backend.

---

## Your First Task

Now you're ready to schedule your first background task!

### 1. Inject the Scheduler

```kotlin
class MyViewModel(
    private val scheduler: BackgroundTaskScheduler
) {
    // Your code here
}
```

Or reach it directly, without any DI framework:

```kotlin
val scheduler: BackgroundTaskScheduler =
    KmpWorkManager.getInstance().backgroundTaskScheduler
```

### 2. Schedule a Periodic Task

```kotlin
suspend fun scheduleDataSync() {
    val result = scheduler.enqueue(
        id = "data-sync",
        trigger = TaskTrigger.Periodic(
            intervalMs = 15 * 60 * 1000 // 15 minutes
        ),
        workerClassName = "SyncWorker",
        constraints = Constraints(
            requiresNetwork = true,
            requiresCharging = false
        )
    )

    when (result) {
        ScheduleResult.ACCEPTED -> println("Task scheduled successfully!")
        ScheduleResult.REJECTED_OS_POLICY -> println("OS rejected the task (e.g. battery saver, permissions)")
        ScheduleResult.DEADLINE_ALREADY_PASSED -> println("Scheduled time is in the past")
        ScheduleResult.THROTTLED -> println("Too many tasks scheduled")
    }
}
```

### 3. Schedule a One-Time Task

```kotlin
suspend fun uploadFile() {
    scheduler.enqueue(
        id = "file-upload",
        trigger = TaskTrigger.OneTime(
            initialDelayMs = 0 // Execute immediately
        ),
        workerClassName = "UploadWorker",
        constraints = Constraints(
            requiresNetwork = true,
            requiresUnmeteredNetwork = true, // WiFi only
            backoffPolicy = BackoffPolicy.EXPONENTIAL,
            backoffDelayMs = 10_000 // Retry after 10 seconds
        )
    )
}
```

---

## Run a Task Right Now

A registered task can be started without waiting for its schedule - and the result of the
request tells you what happened to it:

```kotlin
suspend fun syncNow() {
    when (val outcome = scheduler.runNow("data-sync")) {
        is RunNowOutcome.Started -> {
            // The task is running. Wait for *this* run to finish.
            val result = scheduler.awaitExecution(outcome.executionId)
            if (result is ExecutionOutcome.Failed) println("failed: ${result.message}")
        }
        is RunNowOutcome.Coalesced -> println("sharing an execution already requested")
        is RunNowOutcome.Queued -> println("will run again after the current run")
        is RunNowOutcome.UnknownTask -> println("no such task")
        is RunNowOutcome.Rejected -> println("refused: ${outcome.reason}")
    }
}
```

The contract is the same on Android and on the JVM backend: two executions of one task
never run side by side. Requests during a running execution share one pending follow-up.

---

## Optional: Resolve Workers from Koin

If your application uses Koin, the optional `kmpworkmanager-koin` artifact resolves the
workers for you - without putting Koin into any other artifact of this library:

```kotlin
dependencies {
    implementation("dev.brewkits:kmpworkmanager-koin:4.0.0")
}
```

```kotlin
val koin = koinApplication {
    modules(module {
        factory<Worker>(named("data-sync")) { SyncWorker(get()) }
    })
}.koin

val runtime = BackendRuntime.create(
    backend = backend,
    workerFactory = koinWorkerFactory(koin),
)
```

See [the Koin integration guide](koin-integration.md) for the full contract.

---

## Create a Worker

Implement the actual work that will be executed in the background. KMP WorkManager encourages writing the core logic in your `commonMain` module and using platform-specific wrappers. 

We highly recommend using `kmpworker-ksp` to auto-generate the worker factories.

### 1. Shared Logic (commonMain)

```kotlin
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        return try {
            // Your sync logic here
            println("Syncing data from server...")
            
            // Check for OS cancellation
            if (env.isCancelled()) return WorkerResult.Failure("Cancelled")

            WorkerResult.Success("Data synced successfully")
        } catch (e: Exception) {
            WorkerResult.Failure("Sync failed: ${e.message}")
        }
    }
}
```

### 2. Android Wrapper (androidMain)

```kotlin
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        SyncWorker().doWork(input, env)
}
```

### 3. Portable Wrapper (commonMain / jvmMain)

A portable worker works with the Android facade and the JVM backend alike:

```kotlin
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

@Worker(name = "SyncWorker")
class SyncWorkerPortable : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        SyncWorker().doWork(input, env)
}
```

*Note: The `name` value (`"SyncWorker"`) must match the `workerClassName` you pass to `scheduler.enqueue(...)`. Setting it explicitly also protects against silent breakage if ProGuard/R8 renames the wrapper class.*

*By annotating these with `@Worker`, the KSP processor generates `AndroidWorkerFactoryGenerated` and `WorkerFactoryGenerated`, which you pass to the initialization of the backend you use.*

---

## Next Steps

That's it! You now have KMP WorkManager set up. Here's what you can do next:

1. **[Explore all triggers](constraints-triggers.md)** - Learn about 9 different trigger types
2. **[Build task chains](task-chains.md)** - Execute sequential and parallel workflows
3. **[Configure constraints](constraints-triggers.md#constraints)** - Fine-tune when tasks run
4. **[Platform-specific setup](platform-setup.md)** - Advanced Android & JVM Desktop configuration
5. **[API Reference](api-reference.md)** - Complete API documentation
6. **[Koin integration](koin-integration.md)** - Optional DI adapter, if you use Koin

---

## Common Issues

### Android: Tasks Not Running

1. **Check initialization**: Ensure `KmpWorkManager.initialize()` runs in `Application.onCreate()`
2. **Check permissions**: Verify all required permissions are in AndroidManifest.xml
3. **Check constraints**: Tasks won't run if constraints aren't met (e.g., no network)
4. **Check Doze mode**: Test with `adb shell dumpsys battery unplug` and `adb shell dumpsys deviceidle force-idle`

### JVM: Tasks Not Running

1. **Check the runtime is alive**: the backend is in-process - a closed runtime stops executing work.
2. **Check the worker factory**: the worker name must match the `workerClassName` passed to `enqueue(...)`.
3. **Check the executor**: a busy JVM delays the work.

### Tasks Running But No Events

Make sure you're collecting events from `TaskEventBus`:

```kotlin
@Composable
fun MyScreen() {
    LaunchedEffect(Unit) {
        TaskEventBus.events.collect { event ->
            println("Task event: ${event.taskName} - ${event.message}")
        }
    }
}
```

---

## Need Help?

- Read the [API Reference](api-reference.md)
- Check the [Platform Setup Guide](platform-setup.md)
- Browse [GitHub Issues](https://github.com/brewkits/kmpworkmanager/issues)
- Ask in [GitHub Discussions](https://github.com/brewkits/kmpworkmanager/discussions)

Happy scheduling! 🚀
