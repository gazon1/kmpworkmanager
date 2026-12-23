# Constraints & Triggers Reference

Complete guide to all task triggers and execution constraints in KMP WorkManager.

## Table of Contents

- [Task Triggers](#task-triggers)
- [Calendar Recurrence](#calendar-recurrence)
- [Constraints](#constraints)
- [Platform Support Matrix](#platform-support-matrix)
- [Use Cases by Trigger](#use-cases-by-trigger)
- [Best Practices](#best-practices)

---

## Task Triggers

Triggers define **when** a task should execute. KMP WorkManager supports 9 different trigger types.

### OneTime

Execute a task once after an optional delay.

```kotlin
data class OneTime(
    val initialDelayMs: Long = 0
) : TaskTrigger
```

**Parameters:**
- `initialDelayMs`: Delay in milliseconds before execution (default: 0)

**Platform Support:** ✅ Android

**Example:**

```kotlin
// Execute immediately
TaskTrigger.OneTime()

// Execute after 5 seconds
TaskTrigger.OneTime(initialDelayMs = 5_000)

// Execute after 1 hour
TaskTrigger.OneTime(initialDelayMs = 60 * 60 * 1000)
```

**Use Cases:**
- Immediate background tasks
- Delayed operations (e.g., "delete photo in 24 hours")
- One-off data sync
- User-initiated uploads

**Implementation:**
- **Android**: `OneTimeWorkRequest` with initial delay

---

### Periodic

Execute a task repeatedly at fixed intervals.

```kotlin
data class Periodic(
    val intervalMs: Long,
    val flexMs: Long? = null,
    val initialDelayMs: Long = 0,
    val runImmediately: Boolean = true
) : TaskTrigger
```

**Parameters:**
- `intervalMs`: Interval between executions in milliseconds (minimum: 15 minutes on Android)
- `flexMs`: Flex time window in milliseconds (Android only, optional). Auto-clamped to `[5 min, intervalMs]`.
- `initialDelayMs`: Delay before the very first execution in milliseconds (default: 0)
- `runImmediately`: Whether to run on the first schedule (default: `true`). When `false` and `initialDelayMs == 0`, the first run is deferred by one full `intervalMs`. Setting `runImmediately = false` **and** `initialDelayMs > 0` is ambiguous and throws `IllegalArgumentException`.

**Platform Support:** ✅ Android

**Important:**
- Minimum interval: **15 minutes** (enforced by Android WorkManager)
- Android: WorkManager handles rescheduling automatically

**Example:**

```kotlin
// Every 15 minutes, run immediately (default)
TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000)

// Every 1 hour, but skip the immediate first run
TaskTrigger.Periodic(
    intervalMs = 60 * 60 * 1000,
    runImmediately = false
)

// Every 15 minutes, but wait 1 hour before the very first run
TaskTrigger.Periodic(
    intervalMs = 15 * 60 * 1000,
    initialDelayMs = 60 * 60 * 1000
)

// Every 1 hour with 15-minute flex window (Android)
TaskTrigger.Periodic(
    intervalMs = 60 * 60 * 1000,
    flexMs = 15 * 60 * 1000
)

// Every 24 hours (daily)
TaskTrigger.Periodic(intervalMs = 24 * 60 * 60 * 1000)
```

**Use Cases:**
- News feed sync
- Weather updates
- Stock price fetching
- Social media sync
- Background data refresh
- Health data collection

**Implementation:**
- **Android**: `PeriodicWorkRequest` with interval and flex time

**Flex Time (Android Only):**

Flex time allows the system to run the task within a flexible window:

```kotlin
TaskTrigger.Periodic(
    intervalMs = 60 * 60 * 1000, // 1 hour
    flexMs = 15 * 60 * 1000      // 15 minutes
)
```

This means the task runs between 45-60 minutes after the previous execution, allowing Android to batch tasks for better battery life.

---

### Exact

Execute a task at a precise time (alarm/reminder style).

```kotlin
data class Exact(
    val atEpochMillis: Long
) : TaskTrigger
```

**Parameters:**
- `atEpochMillis`: Exact timestamp in epoch milliseconds

**Platform Support:** ✅ Android (real exact alarm)

**Example:**

```kotlin
// In 1 hour
val oneHourLater = Clock.System.now()
    .plus(1.hours)
    .toEpochMilliseconds()

TaskTrigger.Exact(atEpochMillis = oneHourLater)

// At specific date/time
val specificTime = LocalDateTime(2025, 12, 25, 9, 0) // Christmas 9 AM
    .toInstant(TimeZone.currentSystemDefault())
    .toEpochMilliseconds()

TaskTrigger.Exact(atEpochMillis = specificTime)

// Tomorrow at 8 AM
val tomorrow8AM = Clock.System.now()
    .plus(1.days)
    .toLocalDateTime(TimeZone.currentSystemDefault())
    .let { LocalDateTime(it.year, it.monthNumber, it.dayOfMonth, 8, 0) }
    .toInstant(TimeZone.currentSystemDefault())
    .toEpochMilliseconds()

TaskTrigger.Exact(atEpochMillis = tomorrow8AM)
```

**Use Cases — Android only:**
- Medication reminders
- Meeting notifications
- Scheduled posts
- Wake-up alarms
- Appointment alerts
- Event reminders

**Implementation:**
- **Android**: `AlarmManager.setExactAndAllowWhileIdle()` — real OS-level exact alarm, fires
  even if the app is fully closed.

**Permissions Required:**
- **Android**: `SCHEDULE_EXACT_ALARM` permission (Android 12+)

**Important Notes:**
- **Android**: tasks run even in Doze mode, with precise execution (within seconds). Best for
  user-facing time-sensitive operations.

---

### Windowed

Execute a task within a time window (between start and end time).

```kotlin
data class Windowed(
    val earliest: Long,
    val latest: Long
) : TaskTrigger
```

**Parameters:**
- `earliest`: Window start time in epoch milliseconds
- `latest`: Window end time in epoch milliseconds. It is enforced by the library at execution time (since v3.4.0): a task whose window has already closed is **skipped instead of run late**. Treat it as "do not run after this", not "will run by this".

**Platform Support:** ✅ Android

**Example:**

```kotlin
val now = Clock.System.now().toEpochMilliseconds()

// Execute between 1 minute and 5 minutes from now
TaskTrigger.Windowed(
    earliest = now + 60_000,
    latest   = now + 5 * 60_000
)

// Execute between 2 PM and 4 PM today
val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
val start = LocalDateTime(today.year, today.monthNumber, today.dayOfMonth, 14, 0)
    .toInstant(TimeZone.currentSystemDefault())
    .toEpochMilliseconds()
val end = LocalDateTime(today.year, today.monthNumber, today.dayOfMonth, 16, 0)
    .toInstant(TimeZone.currentSystemDefault())
    .toEpochMilliseconds()

TaskTrigger.Windowed(earliest = start, latest = end)
```

**Use Cases:**
- Off-peak processing (e.g., "run between 2 AM - 4 AM")
- Flexible scheduling
- Battery-friendly background tasks

**Implementation:**
- **Android**: `OneTimeWorkRequest` with delay and flex time window

---

### ContentUri

Trigger a task when content provider changes are detected (Android only).

```kotlin
data class ContentUri(
    val uriString: String,
    val triggerForDescendants: Boolean = true
) : TaskTrigger
```

**Parameters:**
- `uriString`: Content URI to observe
- `triggerForDescendants`: Watch descendant URIs (default: true)

**Platform Support:** ✅ Android only (returns `REJECTED_OS_POLICY` on backends without it)

**Example:**

```kotlin
// Watch for new photos
TaskTrigger.ContentUri(
    uriString = "content://media/external/images/media",
    triggerForDescendants = true
)

// Watch for new videos
TaskTrigger.ContentUri(
    uriString = "content://media/external/video/media"
)

// Watch for new downloads
TaskTrigger.ContentUri(
    uriString = "content://downloads/my_downloads"
)

// Watch specific URI only (no descendants)
TaskTrigger.ContentUri(
    uriString = "content://com.example.app/items/123",
    triggerForDescendants = false
)
```

**Use Cases:**
- Auto-backup new photos
- Process new downloads
- Sync MediaStore changes
- React to file system changes
- Watch for new documents

**Implementation:**
- **Android**: `OneTimeWorkRequest` with `ContentUriTrigger`

**Important:**
- Requires `READ_EXTERNAL_STORAGE` permission for MediaStore URIs
- Task triggers when URI content changes
- Useful for reactive background processing

---

### BatteryLow / BatteryOkay / StorageLow / DeviceIdle (Removed — compile error since v2.3.7)

These were removed as `TaskTrigger` subtypes and are now `DeprecationLevel.ERROR`. Any reference to them causes a **compile error**.

**Migration** — use `systemConstraints` in `Constraints` instead:

```kotlin
// Battery low condition
Constraints(systemConstraints = setOf(SystemConstraint.ALLOW_LOW_BATTERY))

// Require battery not low
Constraints(systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW))

// Storage low allowed
Constraints(systemConstraints = setOf(SystemConstraint.ALLOW_LOW_STORAGE))

// Device idle required
Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))
```

| Old trigger | New `SystemConstraint` | Platform |
|---|---|---|
| `BatteryLow` | `ALLOW_LOW_BATTERY` | Android |
| `BatteryOkay` | `REQUIRE_BATTERY_NOT_LOW` | Android |
| `StorageLow` | `ALLOW_LOW_STORAGE` | Android only |
| `DeviceIdle` | `DEVICE_IDLE` | Android only |

---

## Calendar Recurrence

A wall-clock recurrence - "every day at 03:00", "every Monday at 09:00" - is **not** one of the
triggers above, and it is deliberately not added to them. `Periodic(24h)` is an interval that
drifts across a daylight-saving change; a wall-clock time is not an interval.

The recurrence contract lives in Core, not in a backend:

- `RecurrenceRule.Daily(hour, minute)` and `RecurrenceRule.Weekly(dayOfWeek, hour, minute)` name
  the rule. The wall-clock time is validated when the rule is built.
- `RecurrenceCalculator` turns a rule into the next boundary. The calculation is pure: the
  current time and the time zone are explicit parameters, and nothing inside reads the system
  clock or the system default zone.
- `BackendRecurrenceRequest` is the request a backend takes for a recurring task. The time zone
  travels with the request - a wall-clock time without a zone is not a time.

The rules a caller can rely on: the next boundary is always strictly after now; a local time
that the zone skips runs late rather than never; a local time the zone repeats runs at the first
pass; missed boundaries are not replayed; and the boundary is derived again after every run, so a
long run shifts it instead of producing a catch-up burst.

A backend that implements the recurrence declares `BackendCapability.CALENDAR_RECURRENCE` and
keeps the timer lifecycle - when to wait, when to run the worker, when to ask for the next
boundary. The decision is recorded in
[ADR-002](decisions/2026-12-23-core-calendar-recurrence.md); the JVM backend is the first
consumer, and it is documented in [jvm-backend.md](jvm-backend.md).

---

## Constraints

Constraints define **under what conditions** a task can execute.

### Network Constraints

#### requiresNetwork

```kotlin
requiresNetwork: Boolean = false
```

Whether the task requires any network connectivity.

**Example:**

```kotlin
Constraints(requiresNetwork = true)
```

**Platform Support:** ✅ Android

---

#### requiresUnmeteredNetwork

```kotlin
requiresUnmeteredNetwork: Boolean = false
```

Requires Wi-Fi (unmetered) rather than any network. There is no separate `NetworkType` enum
in the current contract — an earlier draft of this doc showed one (`NOT_REQUIRED`/`CONNECTED`/
`UNMETERED`/`NOT_ROAMING`/`METERED`/`TEMPORARILY_UNMETERED`); it doesn't exist.
`requiresNetwork`/`requiresUnmeteredNetwork` are the only two network-axis fields.

**Example:**

```kotlin
Constraints(requiresNetwork = true, requiresUnmeteredNetwork = true)
```

**Platform Support:** ✅ Android — enforced for standalone tasks and chain steps alike.

**Use Cases:**
- Large file downloads
- Video uploads
- Bulk data sync
- App updates

---

### Battery Constraints

#### requiresCharging

```kotlin
requiresCharging: Boolean = false
```

Whether the device must be charging.

**Example:**

```kotlin
Constraints(requiresCharging = true)
```

**Platform Support:** ✅ Android

**Use Cases:**
- Video transcoding
- ML model training
- Large backups
- Database migrations
- Heavy processing

---

### System Constraints

`requiresBatteryNotLow`, `requiresStorageNotLow`, and `requiresDeviceIdle` as direct
`Constraints` boolean fields do **not exist** — an earlier draft of this doc showed them that
way. They were superseded by a single `systemConstraints: Set<SystemConstraint>` field:

```kotlin
enum class SystemConstraint {
    REQUIRE_BATTERY_NOT_LOW,
    ALLOW_LOW_BATTERY,
    ALLOW_LOW_STORAGE,
    DEVICE_IDLE
}
```

#### REQUIRE_BATTERY_NOT_LOW / ALLOW_LOW_BATTERY

Whether battery must be above the OS-defined "low" threshold. `ALLOW_LOW_BATTERY` overrides
`REQUIRE_BATTERY_NOT_LOW` for that specific task when both are present.

**Example:**

```kotlin
Constraints(systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW))
```

**Platform Support:** ✅ Android — for both chain steps and standalone tasks. Independent of
the separate `KmpWorkManagerRuntime.minBatteryLevelPercent` global runtime knob.

**Use Cases:**
- Background sync
- Image processing
- Non-critical uploads

---

#### ALLOW_LOW_STORAGE

Whether the task may run even with low device storage.

**Example:**

```kotlin
Constraints(systemConstraints = setOf(SystemConstraint.ALLOW_LOW_STORAGE))
```

**Platform Support:** ✅ Android

**Use Cases:**
- File downloads
- Cache operations
- Database writes
- Media processing

---

#### DEVICE_IDLE

Whether the task requires the device to be idle (Android Doze / App Standby).

**Example:**

```kotlin
Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))
```

**Platform Support:** ✅ Android — no Doze-equivalent OS state is required.

**Use Cases:**
- Database maintenance
- Index updates
- Background optimization
- Non-urgent tasks

---

#### allowWhileIdle

```kotlin
allowWhileIdle: Boolean = false
```

Whether task can run in Doze mode (Android).

**Example:**

```kotlin
Constraints(allowWhileIdle = true)
```

**Platform Support:** ✅ Android

**Use Cases:**
- Critical sync tasks
- Important notifications
- Time-sensitive operations

**Note:** Use sparingly - tasks in Doze mode consume battery.

---

### Task Property Constraints

#### isHeavyTask

```kotlin
isHeavyTask: Boolean = false
```

Whether this is a long-running task (>10 minutes).

**Example:**

```kotlin
Constraints(isHeavyTask = true)
```

**Platform Support:** ✅ Android

**Implementation:**
- **Android**: Uses `KmpHeavyWorker` with foreground service

**Use Cases:**
- ML model training (hours)
- Video transcoding (minutes to hours)
- Large database migrations (minutes)
- Bulk file processing (>10 minutes)

**Time Limits:**
- Android: No hard limit (foreground service)

---

#### Task priority (not a `Constraints` field)

`expedited: Boolean` does **not exist** on `Constraints` — an earlier draft of this doc showed
it that way. Expediting is driven by `TaskRequest.priority` instead, which lives on
`TaskRequest` (chain steps only — standalone `enqueue()` has no priority parameter):

```kotlin
enum class TaskPriority { CRITICAL, HIGH, NORMAL, LOW }
```

**Example:**

```kotlin
TaskRequest(workerClassName = "SyncWorker", priority = TaskPriority.CRITICAL)
```

**Platform Support:** `CRITICAL`/`HIGH` map to Android's `setExpedited()` (subject to
delay/heavy/charging/unmetered checks — `NORMAL`/`LOW`, the default, are never expedited).

**Use Cases:**
- User-initiated sync
- Urgent uploads
- Critical updates
- Time-sensitive operations

**Requirements (Android `setExpedited()`):**
- Android 12+
- Task must complete within its expedited quota window
- Limited quota (system falls back to standard work if quota exceeded)

---

### Retry Policy

#### backoffPolicy

```kotlin
backoffPolicy: BackoffPolicy = BackoffPolicy.EXPONENTIAL
```

How to retry failed tasks.

**Options:**
- `BackoffPolicy.EXPONENTIAL` - 30s, 60s, 120s, 240s, ...
- `BackoffPolicy.LINEAR` - 30s, 60s, 90s, 120s, ...

**Example:**

```kotlin
Constraints(
    backoffPolicy = BackoffPolicy.EXPONENTIAL,
    backoffDelayMs = 30_000 // Start with 30 seconds — the default
)
```

**Platform Support:** ✅ Android — honored for standalone-task retry timing **only when
explicitly set**: the 30s/EXPONENTIAL default preserves the previous behavior for callers
who never touch these fields, rather than silently changing every existing caller's retry
timing.

---

#### backoffDelayMs

```kotlin
backoffDelayMs: Long = 30_000
```

Initial retry delay in milliseconds (default: 30 seconds).

**Example:**

```kotlin
Constraints(
    backoffPolicy = BackoffPolicy.LINEAR,
    backoffDelayMs = 5_000 // Start with 5 seconds
)
```

**Platform Support:** ✅ Android (see the explicit-set caveat above)

---

#### maxRetries

```kotlin
maxRetries: Int = -1
```

Hard ceiling on retry attempts. `maxRetries = N` allows at most **N + 1** total runs
(1 initial run + N retries); the scheduler stops rescheduling once the run-attempt count
reaches `N`. This caps both a `WorkerResult.Failure(shouldRetry = true)` and a
`WorkerResult.Retry` that carries no explicit `attemptCap` (a per-result `attemptCap` always
wins over `maxRetries`).

**Applies to one-time and chained tasks only.** Periodic tasks ignore it — a periodic task
runs indefinitely by design, so a total-run ceiling is meaningless.

The default `-1` means **use the platform default** (not a shared value):
- **Android:** uncapped — WorkManager's own quota/backoff governs the upper bound (WorkManager
  has no native max-retry API, so `maxRetries` is enforced inside the worker).

**Example:**

```kotlin
// At most 4 total runs (1 initial + 3 retries), then permanent failure.
Constraints(
    backoffPolicy = BackoffPolicy.EXPONENTIAL,
    backoffDelayMs = 10_000,
    maxRetries = 3
)

// Never retry — the initial run is the only attempt.
Constraints(maxRetries = 0)
```

**Platform Support:** ✅ Android *(one-time & chained tasks; ignored for periodic)*

---

### Existing Policy

#### policy

`ExistingPolicy` is **not** a `Constraints` field — it's a separate parameter to
`enqueue()`/`enqueueChain()`/`TaskChain.withId()`, alongside `constraints`:

```kotlin
enum class ExistingPolicy { KEEP, REPLACE, UPDATE }
```

What to do when a task or chain with the same ID already exists.

**Options:**
- `ExistingPolicy.KEEP` — keep existing, ignore the new request
- `ExistingPolicy.REPLACE` — cancel existing, schedule new
- `ExistingPolicy.UPDATE` (v3.4.0+) — update a periodic task's constraints/input **without**
  resetting its interval timer. Degrades to `REPLACE` for one-time tasks and chains, which
  have no timer anchor to preserve.

**Example:**

```kotlin
// Replace existing task
scheduler.enqueue(id = "sync", trigger = trigger, workerClassName = "SyncWorker",
    policy = ExistingPolicy.REPLACE)

// Keep existing, ignore new request
scheduler.enqueue(id = "sync", trigger = trigger, workerClassName = "SyncWorker",
    policy = ExistingPolicy.KEEP)

// Update a periodic task's constraints without resetting its schedule
scheduler.enqueue(id = "sync", trigger = TaskTrigger.Periodic(900_000), workerClassName = "SyncWorker",
    policy = ExistingPolicy.UPDATE)
```

**Platform Support:** ✅ Android — full parity, all three values.

> **Not supported: `APPEND`/`APPEND_OR_REPLACE`.** An earlier draft of this doc showed a
> fictional `ExistingWorkPolicy` enum with these two values and an `existingWorkPolicy`
> `Constraints` field — neither exists; `Constraints(existingWorkPolicy = ...)` does not
> compile. Appending steps to an already-queued-or-running chain is tracked as a real,
> unimplemented gap — see `docs/ROADMAP.md`'s `ExistingPolicy.APPEND` entry for why it's a
> deliberately deferred milestone rather than a quick addition (`ChainExecutor` reads a
> chain's definition once per execution, not per step, so appending to a running chain today
> would silently be dropped for that invocation).

---

---

## Platform Support Matrix

### Triggers

| Trigger | Android | JVM | Notes |
|---------|---------|-----|-------|
| `OneTime` | ✅ | ✅ | Full support |
| `Periodic` | ✅ | ✅ | 15-min minimum on Android; fixed interval on the JVM |
| `Exact` | ✅ | ⚠️ | Android: AlarmManager. JVM: best effort — nothing wakes the process |
| `Windowed` | ✅ | ✅ | The window end is enforced as a deadline on both |
| `ContentUri` | ✅ | ❌ | Android only |
| `BatteryLow` | ❌ | ❌ | **Removed** — use `SystemConstraint.ALLOW_LOW_BATTERY` |
| `BatteryOkay` | ❌ | ❌ | **Removed** — use `SystemConstraint.REQUIRE_BATTERY_NOT_LOW` |
| `StorageLow` | ❌ | ❌ | **Removed** — use `SystemConstraint.ALLOW_LOW_STORAGE` |
| `DeviceIdle` | ❌ | ❌ | **Removed** — use `SystemConstraint.DEVICE_IDLE` |

### Constraints

This table (and the per-field sections earlier in this document) reflect the actual
`Constraints` fields in `Contracts.kt:87-128`. An earlier revision of this document showed a
pre-refactor shape (`networkType`, `requiresBatteryNotLow`, `requiresStorageNotLow`,
`requiresDeviceIdle`, `expedited` as a `Constraints` field, `existingWorkPolicy`) — corrected
2026-09-02; none of those fields exist. They were superseded by `SystemConstraint`,
`TaskRequest.priority`, and the separate `ExistingPolicy` parameter respectively.

| Constraint | Android | JVM | Notes |
|------------|---------|-----|-------|
| requiresNetwork | ✅ | ❌ | The JVM backend declares no OS-level network constraint |
| requiresUnmeteredNetwork | ✅ | ❌ | The JVM backend declares no OS-level network constraint |
| requiresCharging | ✅ | ❌ | The JVM backend declares no OS-level charging constraint |
| `systemConstraints`: `REQUIRE_BATTERY_NOT_LOW` / `ALLOW_LOW_BATTERY` | ✅ | ❌ | The JVM backend declares no OS-level battery constraint |
| `systemConstraints`: `ALLOW_LOW_STORAGE` | ✅ | ❌ | The JVM backend declares no OS-level storage constraint |
| `systemConstraints`: `DEVICE_IDLE` | ✅ | ❌ | The JVM backend declares no OS-level idle constraint |
| allowWhileIdle | ✅ | ❌ | Android only |
| isHeavyTask | ✅ | ❌ | Android only — the JVM backend has no foreground-service mode |
| backoffPolicy / backoffDelayMs | ✅ | ✅ | Full support |
| maxRetries | ✅ | ✅ | Full support |

The JVM column mirrors the capability table of the JVM backend - a backend that declares a
capability must be able to satisfy it, and one that does not is rejected with an explicit
unsupported result. See [`docs/jvm-backend.md`](jvm-backend.md).

---

## Use Cases by Trigger

### OneTime
- User-initiated uploads
- Delayed actions
- One-off sync
- Export operations

### Periodic
- News feed refresh
- Weather updates
- Health data sync
- Stock prices
- Social media sync

### Exact
- Medication reminders
- Meeting notifications
- Alarms
- Scheduled posts
- Calendar events

### Windowed
- Off-peak processing
- Flexible scheduling
- Battery-friendly tasks

### ContentUri
- Auto-backup photos
- Process downloads
- MediaStore sync
- File watchers

### SystemConstraint (replaces removed Battery/Storage/Idle triggers)
- `ALLOW_LOW_BATTERY` — power-saving mode, reduce sync frequency
- `REQUIRE_BATTERY_NOT_LOW` — resume heavy tasks when battery recovers
- `ALLOW_LOW_STORAGE` — cache cleanup, delete old files
- `DEVICE_IDLE` — database maintenance, index updates, background optimization

---

## Best Practices

### 1. Choose the Right Trigger

**For user-facing time-sensitive tasks:**
```kotlin
TaskTrigger.Exact(atEpochMillis = targetTime)
```

**For background refresh:**
```kotlin
TaskTrigger.Periodic(intervalMs = 30_MINUTES)
```

**For immediate tasks:**
```kotlin
TaskTrigger.OneTime(initialDelayMs = 0)
```

---

### 2. Combine Constraints Wisely

**Good - Battery-safe heavy task:**
```kotlin
scheduler.enqueue(
    id = "ml-training",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "MLWorker",
    constraints = Constraints(
        isHeavyTask = true,
        requiresCharging = true,
        systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)
    )
)
```

**Good - WiFi-only large download:**
```kotlin
scheduler.enqueue(
    id = "video-download",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "DownloadWorker",
    constraints = Constraints(
        requiresNetwork = true,
        requiresUnmeteredNetwork = true
    )
)
```

**Bad - Contradictory constraints:**
```kotlin
// Don't do this! DEVICE_IDLE and TaskPriority.CRITICAL pull in opposite directions —
// a task waiting for device idle has no business also demanding to be expedited.
TaskRequest(
    workerClassName = "Worker",
    priority = TaskPriority.CRITICAL,
    constraints = Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))
)
```

---

### 3. Respect Platform Limitations

**Android:**
```kotlin
// Keep workers fast, or run them as a foreground service
scheduler.enqueue(
    id = "long-task",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "LongWorker",
    constraints = Constraints(isHeavyTask = true)
)
```

**JVM:**
the JVM backend runs the work in the consumer's own process, so a long-running worker
delays every other task. Keep the workers short, or give the application its own
executor.

---

### 4. Test on Both Platforms

Different behavior:
- Android: OS-managed, testable with ADB commands
- JVM: In-process, testable with a plain unit test

---

## Next Steps

- [API Reference](api-reference.md) - Complete API docs
- [Task Chains](task-chains.md) - Build complex workflows
- [Platform Setup](platform-setup.md) - Configuration guide
- [Quick Start](quickstart.md) - Get started in 5 minutes

---

Need help? [Open an issue](https://github.com/brewkits/kmpworkmanager/issues) or ask in [Discussions](https://github.com/brewkits/kmpworkmanager/discussions).
