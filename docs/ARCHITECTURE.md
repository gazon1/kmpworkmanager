# 🏗️ KMP WorkManager Architecture

The supported build separates platform-neutral runtime and worker contracts from the
Android scheduler. The JVM artifact is also available to third-party JVM backend
authors; the first-party Desktop engine is tracked by #8.

## High-level architecture

```mermaid
graph TD
    AndroidApp[Android application] --> Facade[kmpworkmanager Android facade]
    Facade --> Core[kmpworkmanager-core SPI and runtime]
    Facade --> AndroidEngine[WorkManager and AlarmManager]
    JVMApp[JVM Desktop application] --> Core
    JVMApp --> External[Custom PlatformBackend]
    External --> Core
    Core --> Contract[WorkerFactory and BackendOperations]
    AndroidEngine --> OS[Android platform scheduling and persistence]
```

Core owns capability checks, runtime admission, worker execution and event flows.
Platform backends own their scheduling, storage and recovery facilities.
See the [Core README](../kmpworker-core/README.md) and
[external JVM sample](../samples/external-backend/README.md).

The following sections document the historical iOS engine and Android integration
from the original multiplatform implementation. The iOS sources are retained
pending retirement issues #27–#29.

## 🧵 Concurrency & Threading Model

Background work is inherently concurrent. We follow a strict threading policy to ensure zero hangs on the Main thread.

### 1. Threading Policy
- **Android**: All scheduling calls (`enqueue`) are dispatched to `Dispatchers.Default`. The actual work runs on WorkManager's worker pool.
- **iOS**: 
    - **Scheduling**: Offloaded to a dedicated GCD-backed `IosDispatchers.IO`. 
    - **Execution**: Workers run within a `Managed Scope`. If the OS expiration handler fires, we use an `AtomicInt` flag and `Job.cancel()` to ensure a sub-second graceful shutdown.

### 2. Thread Safety
We use a **Double-Locking & Mutex** strategy for the iOS `AppendOnlyQueue`:
- `queueMutex`: Protects the physical file write operations.
- `progressMutex`: Independent lock for tracking step-level completion in chains, preventing deadlocks when a worker tries to update progress while the queue is being drained.

---

## 🍎 iOS Execution Engine: The "Master Dispatcher" Pattern

iOS's `BGTaskScheduler` normally requires every task ID to be hardcoded in `Info.plist`. To support **Dynamic Task IDs**, we developed a proprietary dispatching system.

### 1. The Append-Only Binary Queue
- **Integrity**: Every record is prefixed with a CRC32 checksum.
- **Resilience**: If the app is killed during a write, the system detects the corruption point and truncates the file to the last known-good state.
- **O(1) Memory**: (v2.4.3) Powered by **Okio**. Peak RAM remains constant regardless of queue size.

---

## 🛡️ Failure Recovery Matrix (Resilience)

| Event | System Behavior | Recovery Action |
| :--- | :--- | :--- |
| **Process Death** | Immediate kill by OS. | Current step status is saved. Next wake-up resumes from exactly that step. |
| **Queue Corruption**| Binary file parity mismatch. | System identifies the CRC32 failure point and truncates the file to preserve history. |
| **Disk Full** | `IOException` on write. | Scheduling returns `REJECTED_OS_POLICY`. Library enters "Safety Mode" to prevent crashes. |
| **iOS Expiration** | System calls `expirationHandler`. | `ChainExecutor` stops current worker, flushes all pending progress, and marks task for immediate resume. |

---

## 🤖 Android Subsystem: WorkManager Integration

### 1. Immediate Execution Logic
Android's `PeriodicWorkRequest` has a minimum interval of 15 minutes. To support "immediate" first-runs, we dynamically calculate the `flexMs` and `initialDelay` to satisfy WorkManager's internal scheduling window while ensuring the task starts as soon as possible.

---

## 📡 Observability & Telemetry

- **EventBus**: Powered by `SharedFlow` (replay=0, buffer=64). Decoupled UI monitoring.
- **Telemetry Hook**: Pluggable interface for production monitoring (Sentry, Crashlytics). We route internal errors (e.g., migration failures) through this hook.

---

**Last Updated:** May 2026
**Version:** 2.5.0
