# Troubleshooting Guide

Common issues and solutions for KMP WorkManager.

---

## Table of Contents

- [Installation Issues](#installation-issues)
- [Android Issues](#android-issues)
- [JVM Desktop Issues](#jvm-desktop-issues)
- [Task Execution Issues](#task-execution-issues)
- [Performance Issues](#performance-issues)
- [Security Issues](#security-issues)
- [Build Issues](#build-issues)

---

## Installation Issues

### Dependency Resolution Failures

**Problem:** Gradle fails to resolve `com.github.gazon1.kmpworkmanager:kmpworkmanager`

```
Could not find com.github.gazon1.kmpworkmanager:kmpworkmanager:<tag>
```

**Solutions:**
1. Verify the JitPack repository is in `settings.gradle.kts`:
   ```kotlin
   repositories {
       mavenCentral()
       google()
       maven { url = uri("https://jitpack.io") }
   }
   ```

2. Check the immutable `vX.Y.Z` tag is correct (for example `v4.1.0` - see
   [docs/releasing.md](releasing.md) and the JitPack lookup page):
   ```kotlin
   implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.0.0")
   ```

3. Clear Gradle cache:
   ```bash
   ./gradlew clean
   ./gradlew --refresh-dependencies
   ```

### `KoinApplicationAlreadyStartedException`

**Problem:** seen on v2.2.1 and earlier, where the library called global `startKoin`
and collided with the host app's Koin.

**Solution:** upgrade. v2.2.2 moved Android to a private, isolated Koin instance, and
**v3.3.0 removed Koin from the library entirely** — there is nothing left to collide
with. `KmpWorkManager.initialize()` needs no DI framework; if your app uses Koin, bind
`KmpWorkManager.getInstance()` from your own module. See
[`MIGRATION_V3.3.0.md`](./MIGRATION_V3.3.0.md).

---

## Android Issues

### Tasks Not Executing

**Problem:** Tasks scheduled but never run

**Debugging Steps:**

1. **Check Constraints:**
   ```kotlin
   // Verify constraints are met
   val constraints = Constraints(
       requiresNetwork = true, // Is network available?
       requiresCharging = false // Don't require charging for testing
   )
   ```

2. **Check Logcat:**
   ```bash
   adb logcat | grep "KMP_"
   ```

3. **Verify WorkManager Status:**
   ```bash
   adb shell dumpsys jobscheduler | grep kmpwork
   ```

**Common Causes:**
- Device in Doze mode
- Constraints not met (no network, battery low)
- App force-stopped by user
- Battery optimization enabled

**Solutions:**
- Disable battery optimization during development
- Use `setExactAndAllowWhileIdle()` for exact alarms
- Check WorkManager status in Settings

### Exact Alarms Not Working

**Problem:** Alarms don't fire at exact time (Android)

**Required Permission (Android 12+):**
```xml
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
```

**Request Permission:**
```kotlin
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    val alarmManager = getSystemService(AlarmManager::class.java)
    if (!alarmManager.canScheduleExactAlarms()) {
        // Request permission
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
        startActivity(intent)
    }
}
```

**On the JVM backend**, there is no OS alarm primitive at all. `TaskTrigger.Exact` is
honoured only as far as the in-process timer allows: the JVM backend fires the task on the
calling JVM's own clock, and nothing survives the process. Do not treat it as a durable
exact-time guarantee — see [JVM Desktop Issues](#jvm-desktop-issues).

### Heavy Tasks Failing

**Problem:** `ForegroundServiceStartNotAllowedException` on Android 12+

**Required Setup:**
```xml
<!-- AndroidManifest.xml -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />

<service
    android:name="androidx.work.impl.foreground.SystemForegroundService"
    android:foregroundServiceType="dataSync"
    tools:node="merge" />
```

**Usage:**
```kotlin
scheduler.enqueue(
    id = "heavy-task",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "HeavyWorker",
    constraints = Constraints(isHeavyTask = true) // Enable foreground service
)
```

---

## JVM Desktop Issues

The JVM backend is an **in-process** backend: it schedules work on the JVM that hosts it.
There is no operating-system scheduler, no wake-up after the process exits, and no durable
queue. These are the most common surprises.

### Tasks Never Execute

**Problem:** A task is accepted by the scheduler but the worker never runs.

**Common Causes:**
1. **Process exited.** Everything scheduled in-process dies with the JVM. A desktop app that
   is closed never runs its pending tasks.
2. **Thread pool exhausted.** The backend runs workers on a bounded dispatcher; a long
   blocking worker can starve the pool.
3. **Constraints not met.** The JVM backend supports only a subset of constraints — see the
   capability table in [platform-setup.md](./platform-setup.md).
4. **Task rejected.** Unsupported operations come back as `ScheduleResult.REJECTED_OS_POLICY`
   rather than as a silent success.

**Solutions:**

1. **Check the schedule result.** Treat a non-`ACCEPTED` result as a hard failure:
   ```kotlin
   val result = scheduler.enqueue(
       id = "sync",
       trigger = TaskTrigger.OneTime(),
       workerClassName = "SyncWorker"
   )
   if (result != ScheduleResult.ACCEPTED) {
       Logger.e("sync", "not scheduled: $result")
   }
   ```

2. **Keep the host JVM alive** for as long as you expect deferred work to run. Desktop apps
   that quit on window close will never deliver it.

3. **Do not rely on OS-managed background transfer.** The JVM backend cannot claim
   process-death survival; run long transfers in a foreground thread you control.

### Exact Timing Is Only Best-Effort

**Problem:** `TaskTrigger.Exact` runs later than requested.

**Solution:** the JVM backend has no OS alarm service, so exact timing degrades to a plain
in-process timer. Under load, or when the JVM is busy, the delay grows. Treat the exact
trigger as "as soon as possible" on the JVM and reserve real exact alarms for Android.

### Chains Fail After the Host JVM Dies

**Problem:** A chain stops mid-execution.

**Solution:** chains are executed step by step in the same process. If the JVM exits between
two steps, the remaining steps are lost — there is no chain recovery or atomicity guarantee on
the JVM backend. Restart the chain from your own durable storage if you need that guarantee.

### Desktop Build Fails to Resolve Dependencies

**Problem:** the JVM variant of an artifact cannot be found.

**Solution:** every published module ships an explicit `-jvm` variant. If your build only
declares `com.github.gazon1.kmpworkmanager:kmpworkmanager-core`, the Gradle metadata should still select the
JVM variant automatically; if it does not, declare the JVM artifact explicitly:

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v4.0.0")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.0.0")
}
```

## Task Execution Issues

### Worker Not Found

**Problem:** `Worker factory returned null for: MyWorker`

**Cause:** Worker not registered in factory

**Android Solution:**
```kotlin
class MyWorkerFactory : AndroidWorkerFactory {
    override fun createWorker(workerClassName: String): AndroidWorker? {
        return when (workerClassName) {
            "MyWorker" -> MyWorker() // Add this line
            else -> null
        }
    }
}
```

**JVM Solution:**
```kotlin
class MyWorkerFactory : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? {
        return when (workerClassName) {
            "MyWorker" -> MyWorker() // Add this line
            else -> null
        }
    }
}
```

### Task Chains Not Completing

**Problem:** Chain stops at certain step

**Debugging:**
```kotlin
// Enable debug logging
Logger.setMinLevel(Logger.Level.DEBUG_LEVEL)

// Check chain progress (JVM backend)
when (val result = runtime.operations.queryTasks(BackendTaskQuery())) {
    is BackendResult.Success ->
        result.value.forEach { Logger.d("Chain", "${it.id} is ${it.state}") }
    is BackendResult.Unsupported -> Logger.w("Chain", "querying is not supported")
    is BackendResult.Rejected -> Logger.e("Chain", "query rejected: ${result.reason}")
    is BackendResult.Failure -> Logger.e("Chain", "query failed", result.cause)
}
```

**Common Causes:**
- Worker returns `WorkerResult.Failure`
- Exception thrown in worker
- Timeout exceeded

**Solution:**
```kotlin
class MyWorker : CommonWorker {
    override suspend fun doWork(input: String?): WorkerResult {
        return try {
            // Your work here
            WorkerResult.Success()
        } catch (e: Exception) {
            Logger.e("MyWorker failed", e)
            WorkerResult.Failure(e.message ?: "Unknown error")
        }
    }
}
```

### URL Validation Failures

**Problem:** `Invalid or unsafe URL` error

**Cause:** SSRF protection blocking URL

**Check URL:**
```kotlin
if (!SecurityValidator.validateURL(url)) {
    // URL is blocked
    // Reason: localhost, private IP, or invalid scheme
}
```

**Allowed:**
- `https://api.example.com`
- `http://public-domain.com`
- Public IPs (8.8.8.8, etc.)

**Blocked:**
- `http://localhost`
- `http://127.0.0.1`
- `http://10.0.0.1` (private IP)
- `http://192.168.x.x` (private network)
- `file:///path` (invalid scheme)

**Solution:** Use public URLs only, or whitelist specific internal URLs in your code

---

## Performance Issues

### Slow Task Execution

**Problem:** Tasks take longer than expected

**Android Debugging:**
```bash
# Check WorkManager workers
adb shell dumpsys activity service WorkManagerService

# Monitor task execution
adb logcat | grep "KmpWorker"
```

**JVM Debugging:**
```kotlin
// Inspect the recent execution history
when (val result = runtime.operations.getExecutionHistory(limit = 20)) {
    is BackendResult.Success ->
        result.value.forEach { Logger.i("History", "${it.taskId} -> ${it.result}") }
    else -> Logger.w("History", "not available: $result")
}
```

**Common Causes:**
- Network latency
- Large file operations
- Inefficient worker logic
- CPU-intensive operations

**Solutions:**
1. Profile worker code
2. Use chunked operations for large data
3. Add progress reporting
4. Optimize algorithms

### High Memory Usage

**Problem:** App crashes with OOM

**Check:**
```kotlin
// JVM queue size
val queueSize = (runtime.operations.queryTasks(BackendTaskQuery()) as? BackendResult.Success)
    ?.value?.size ?: 0
if (queueSize > 1000) {
    Logger.w("Large queue: $queueSize tasks")
}
```

**Solutions:**
1. Limit queue size (v2.3.1+ uses O(1) memory)
2. Reduce file sizes (100MB upload limit)
3. Clear completed chains
4. Use pagination for large operations

---

## Security Issues

### SSRF Attack Blocked

**Problem:** Legitimate internal API blocked

**Workaround:**
```kotlin
// Option 1: Use public domain/IP
url = "https://public-api.yourcompany.com"

// Option 2: Extend SecurityValidator (advanced)
object MySecurityValidator {
    fun validateURL(url: String): Boolean {
        // Add your custom whitelist
        if (url.startsWith("https://internal.mycompany.com")) {
            return true
        }
        return SecurityValidator.validateURL(url)
    }
}
```

**Note:** Carefully consider security implications before whitelisting internal URLs

### Path Traversal Blocked

**Problem:** Valid file path rejected

**Check:**
```kotlin
val path = "/valid/path/file.txt"
if (!SecurityValidator.validateFilePath(path)) {
    // Contains ".." or invalid characters
}
```

**Solution:** Use absolute paths without ".." components

---

## Build Issues

### Compilation Errors

**Problem:** Kotlin compilation fails

**Common Causes:**
1. Kotlin version mismatch
2. Missing expect/actual implementations
3. Conflicting dependencies

**Solutions:**
```kotlin
// Verify Kotlin version (2.1.21+)
kotlin {
    jvmToolchain(17)
}

// Clean and rebuild
./gradlew clean build
```

### Missing Platform Dependencies

**Problem:** `Cannot find symbol` on platform-specific code

**Solution:** Ensure proper source set configuration:
```kotlin
kotlin {
    sourceSets {
        androidMain.dependencies {
            implementation(libs.androidx.work.runtime.ktx)
        }
        jvmMain.dependencies {
            // JVM platform dependencies
        }
    }
}
```

---

## Getting Help

If your issue isn't covered here:

1. **Check Documentation:**
   - [README.md](../README.md)
   - [API Reference](api-reference.md)
   - [Architecture](ARCHITECTURE.md)

2. **Search Issues:**
   - [GitHub Issues](https://github.com/brewkits/kmpworkmanager/issues)

3. **Ask Community:**
   - [GitHub Discussions](https://github.com/brewkits/kmpworkmanager/discussions)

4. **Report Bug:**
   - Include: OS, version, logs, reproducible example
   - Use issue template

5. **Security Issues:**
   - Use [GitHub Security Advisories](https://github.com/brewkits/kmpworkmanager/security/advisories/new) — see [SECURITY.md](../SECURITY.md)
   - **Do not** post publicly

---

## Debug Checklist

Before asking for help, try:

- [ ] Enable verbose logging
- [ ] Check platform logs (Logcat/Console)
- [ ] Verify dependencies are up to date
- [ ] Test on physical device (not just simulator)
- [ ] Check permissions in the Android manifest
- [ ] Review worker factory registration
- [ ] Verify constraints are met
- [ ] Clear app data and test fresh install
- [ ] Check for known issues in GitHub

---

**Last Updated:** December 23, 2026
**Version:** 4.0.0
