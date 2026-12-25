# 🏗️ KMP WorkManager Architecture

The supported build separates the platform-neutral runtime and worker contracts from
the platform implementations. **Android and JVM (Desktop)** are the supported targets:
the Android facade is built on WorkManager and AlarmManager, the JVM backend is an
in-process engine, the durable JVM backend is an opt-in engine that persists its
registrations in a caller-owned database, and any third party can implement the same SPI.

## High-level architecture

```mermaid
graph TD
    AndroidApp[Android application] --> Facade[kmpworkmanager Android facade]
    Facade --> Core[kmpworkmanager-core SPI and runtime]
    Facade --> AndroidEngine[WorkManager and AlarmManager]
    JVMApp[JVM Desktop application] --> JvmBackend[kmpworkmanager-jvm backend]
    JvmBackend --> Core
    JVMApp --> DurableBackend[kmpworkmanager-jvm-durable backend]
    DurableBackend --> RoomEngine[kmpworkmanager-room-durable engine]
    RoomEngine --> Core
    RoomEngine --> DurableDb[(Caller-owned RoomDatabase)]
    JVMApp --> External[Custom PlatformBackend]
    External --> Core
    Core --> Contract[WorkerFactory and BackendOperations]
    AndroidEngine --> OS[Android platform scheduling and persistence]
```

Core owns capability checks, runtime admission, worker execution and event flows.
Platform backends own their scheduling, storage and recovery facilities.
See the [Core README](../kmpworker-core/README.md),
[the JVM backend guide](jvm-backend.md),
[the durable JVM backend guide](jvm-durable-backend.md) and the
[external JVM sample](../samples/external-backend/README.md).

A backend advertises only the capabilities it can actually satisfy. An operation the
active backend does not support is rejected with an explicit unsupported result -
never with a silent success.

---

## 🧵 Concurrency & Threading Model

Background work is inherently concurrent. We follow a strict threading policy to ensure zero hangs on the Main thread.

### 1. Threading Policy

- **Android**: All scheduling calls (`enqueue`) are dispatched to `Dispatchers.Default`. The actual work runs on WorkManager's worker pool.
- **JVM**: The backend owns a `SupervisorJob`-scoped executor. One failing task never
  cancels the others, and the executor is closed with the runtime.

### 2. Thread Safety

- The Android facade delegates persistence to WorkManager and to its own chain store.
- The JVM backend keeps its state in memory behind a lock; nothing is written to disk,
  because the backend does not claim process-death survival.

---

## 🛡️ Failure Recovery Matrix (Resilience)

| Event | Android | JVM (Desktop) |
| :--- | :--- | :--- |
| **Process Death** | WorkManager re-runs the work; chain progress is persisted per step. | The in-memory schedule is gone. The backend does not claim process-death recovery. |
| **Disk Full** | `IOException` on write; scheduling is rejected. | Not applicable - nothing is persisted. |
| **Expiration** | The OS stops the work; the chain resumes from the last persisted step. | The work runs to completion or is cancelled; there is no OS expiration. |

---

## 🤖 Android Subsystem: WorkManager Integration

### 1. Immediate Execution Logic
Android's `PeriodicWorkRequest` has a minimum interval of 15 minutes. To support "immediate" first-runs, we dynamically calculate the `flexMs` and `initialDelay` to satisfy WorkManager's internal scheduling window while ensuring the task starts as soon as possible.

---

## 📡 Observability & Telemetry

- **EventBus**: Powered by `SharedFlow` (replay=0, buffer=64). Decoupled UI monitoring.
- **Telemetry Hook**: Pluggable interface for production monitoring (Sentry, Crashlytics). We route internal errors (e.g., migration failures) through this hook. The JVM backend does not ship a telemetry hook.

---

**Last Updated:** December 2026
**Version:** 4.0.0
