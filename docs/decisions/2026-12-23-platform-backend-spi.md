# ADR-001: Stable Platform Backend SPI and capability contract

- **Status:** Proposed
- **Date:** 2026-12-23
- **Issue:** [#4](https://github.com/gazon1/kmpworkmanager/issues/4)

## Context

The current public `BackgroundTaskScheduler` in commonMain is an application-facing facade, not a safe extension point. It combines portable requests with platform-specific trigger/constraint concepts and contains compatibility defaults: `cancelByTag` / `cancelByWorkerClass` do nothing (with a warning), `observeTaskState` emits `Unknown`, and `queryTasks` returns an empty list. Those values cannot distinguish “nothing matched” from “backend does not implement this”.

The engines are genuinely different. Android delegates to WorkManager and AlarmManager. iOS registers a small number of BGTaskScheduler identifiers and uses a persisted queue, dispatcher and executors; the OS decides when or whether to wake the app. The SPI must expose this difference, not flatten it into false parity.

## Decision

Add a versioned, platform-neutral backend SPI in Core. Keep `BackgroundTaskScheduler` as the public application facade and compatibility layer. Built-in Android/iOS artifacts adapt their current engines to the SPI; third parties inject their own backend explicitly. Do not rewrite either engine as part of the first SPI change.

Core owns normalized public contracts, runtime/facade, worker registration, capability validation and compatibility mapping. A backend owns OS scheduling/wakeup, native trigger/constraint mapping, native callbacks, persistence/recovery where required, and truthful reporting of state/query capabilities. Existing platform execution machinery can remain behind adapters initially and be extracted only in later changes protected by conformance tests.

## Proposed Kotlin contract

The following is a concrete proposal for review. Reuse existing common request/result types where their semantics are stable; these declarations illustrate the SPI boundary and can be renamed consistently before implementation.

### Identity and capabilities

```kotlin
@JvmInline
value class BackendId(val value: String)

data class BackendDescriptor(
    val id: BackendId,
    val displayName: String,
    val spiMajor: Int,
    val implementationVersion: String? = null,
)

enum class BackendCapability {
    ONE_TIME, PERIODIC, EXACT_TIME, WINDOWED, CONTENT_URI,
    DEVICE_IDLE, BATTERY_CONSTRAINTS, STORAGE_CONSTRAINTS,
    NETWORK_CONSTRAINTS, UNMETERED_NETWORK_CONSTRAINT, CHARGING_CONSTRAINT,
    TASK_CANCELLATION, TAG_CANCELLATION, WORKER_TYPE_CANCELLATION,
    TASK_STATE_OBSERVATION, TASK_QUERY, EXECUTION_HISTORY,
    TASK_CHAINS, CHAIN_PROGRESS,
    PERSISTENT_SCHEDULE, PROCESS_DEATH_RECOVERY, BOOT_RECOVERY,
    IMMEDIATE_EXECUTION,
}

enum class Guarantee { BEST_EFFORT, GUARANTEED }

data class CapabilitySupport(
    val capability: BackendCapability,
    val guarantee: Guarantee,
    val note: String? = null,
)

data class BackendCapabilities(val supported: Set<CapabilitySupport>) {
    fun supportFor(capability: BackendCapability) =
        supported.firstOrNull { it.capability == capability }
    fun supports(capability: BackendCapability) = supportFor(capability) != null
}
```

Absence means unsupported. Do not add an ambiguous UNKNOWN capability state: support is declared at registration time. Runtime failures are operation failures, not capability changes. Capabilities are deliberately granular: task cancellation does not imply tag cancellation; observation does not imply query; persistent registration does not imply process-death or boot recovery. Guarantee describes the backend contract under documented preconditions, not an OS promise it cannot make.

### Explicit operation results

```kotlin
sealed interface BackendResult<out T> {
    data class Success<T>(val value: T) : BackendResult<T>
    data class Rejected(
        val reason: RejectionReason,
        val message: String? = null,
    ) : BackendResult<Nothing>
    data class Unsupported(
        val capability: BackendCapability,
        val message: String? = null,
    ) : BackendResult<Nothing>
    data class Failure(
        val cause: Throwable,
        val retryable: Boolean = false,
    ) : BackendResult<Nothing>
}

enum class RejectionReason {
    INVALID_REQUEST, OS_POLICY, QUOTA, STORAGE_UNAVAILABLE, BACKEND_NOT_READY
}
```

Unsupported must never be converted to success, an empty query result, or `TaskState.Unknown`. The facade may map results to legacy API behavior, but the SPI retains the distinction.

### Request and execution bridge

```kotlin
data class BackendTaskRequest(
    val id: String,
    val trigger: TaskTrigger,
    val workerKey: String,
    val inputJson: String?,
    val constraints: Constraints,
    val tags: Set<String> = emptySet(),
    val deadlineEpochMillis: Long? = null,
    val policy: ExistingPolicy = ExistingPolicy.REPLACE,
)

data class BackendExecutionRequest(
    val taskId: String,
    val workerKey: String,
    val inputJson: String?,
    val attempt: Int,
)

interface BackendExecutionHost {
    suspend fun execute(request: BackendExecutionRequest): WorkerResult
}
```

Do not introduce parallel trigger/constraint/retry/worker-result hierarchies without need. Existing Android-only trigger types remain explicit and must be gated by capabilities. The execution host is the narrow callback for backend-to-runtime worker invocation. Existing platform worker bridges may remain internal to adapters in the first increment.

### Backend lifecycle and operations

```kotlin
data class BackendContext(
    val executionHost: BackendExecutionHost,
    val logger: BackendLogger,
    val configuration: BackendConfiguration,
)

interface PlatformBackend {
    val descriptor: BackendDescriptor
    val capabilities: BackendCapabilities

    suspend fun start(context: BackendContext)
    suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt>
    suspend fun cancel(id: String): BackendResult<Unit>
    suspend fun cancelByTag(tag: String): BackendResult<Int>
    suspend fun cancelByWorkerKey(workerKey: String): BackendResult<Int>
    fun observeTaskState(id: String): BackendResult<Flow<TaskState>>
    suspend fun queryTasks(query: BackendTaskQuery): BackendResult<List<QueriedTask>>
    suspend fun getExecutionHistory(limit: Int): BackendResult<List<ExecutionRecord>>
    suspend fun clearExecutionHistory(): BackendResult<Unit>
    suspend fun flushPendingProgress(): BackendResult<Unit>
    suspend fun close()
}
```

`BackendLogger` and `BackendConfiguration` are library-owned abstractions; no Android Context, BGTask, Kermit or DI framework type may leak into Core. If a capability is absent, the corresponding operation returns `BackendResult.Unsupported`. Chain support is capability-gated; if a stable normalized chain request cannot be defined in this SPI increment, built-in adapters may retain chain behavior internally and external backends report it unsupported. Do not expose native callback types in public signatures.

### Registration and runtime injection

```kotlin
data class KmpWorkManagerConfig(
    val backend: PlatformBackend,
    val workerFactory: WorkerFactory,
    // Existing configuration fields remain available.
)

interface KmpWorkManagerRuntime {
    val scheduler: BackgroundTaskScheduler
    val backendDescriptor: BackendDescriptor
    val backendCapabilities: BackendCapabilities
    suspend fun close()
}

object KmpWorkManager {
    fun create(config: KmpWorkManagerConfig): KmpWorkManagerRuntime
}
```

This is the target shape. Existing `KmpWorkManager.initialize(...)` overloads remain compatibility conveniences that construct the built-in platform backend. New code gets an instance-scoped runtime and explicit custom-backend injection; no Koin or other DI dependency. Validate SPI major before `start()`; mismatch fails fast. Start/close are instance-scoped, close is idempotent, failed start cleans partial resources, and closing one runtime must not affect another. Runtime close is not task cancellation: durable OS work is cancelled only if explicitly requested and supported.

## Current code mapping

| Current class/file | Platform | SPI role |
|---|---|---|
| `background/domain/BackgroundTaskScheduler.kt` | common | Remains facade; no-op compatibility defaults must not become SPI behavior. |
| `KmpWorkManagerRuntime.kt`, `KmpWorkManagerConfig.kt` | common | Injection, lifecycle and capability exposure integration point. |
| `KmpWorkManager.android.kt` | Android | Compatibility initializer; constructs built-in Android backend. |
| `background/data/NativeTaskScheduler.kt` | Android | Main adapter for WorkManager/AlarmManager scheduling, cancellation and query. |
| `KmpWorker.kt`, `KmpHeavyWorker.kt`, `BaseKmpWorker.kt` | Android | AndroidX execution bridge; eventually delegates worker invocation to execution host. |
| `AndroidWorker.kt`, `AndroidWorkerFactory.kt` | Android | Compatibility adapter to common Worker/WorkerFactory. |
| `AlarmStore.kt`, `AlarmReceiver.kt`, `AlarmBootReceiver.kt`, `BaseAlarmReceiver.kt` | Android | Exact alarm and boot-specific implementation details. |
| `KmpWorkManager.ios.kt` | iOS | Compatibility initializer; constructs built-in iOS backend. |
| `background/data/NativeTaskScheduler.kt` | iOS | Main adapter for BGTaskScheduler submission and queue coordination. |
| `IosBackgroundTaskHandler.kt` | iOS | BGTask callback/expiration bridge. |
| `DynamicTaskDispatcher.kt` | iOS | Dynamic persisted-task dispatch; remains backend-internal initially. |
| `SingleTaskExecutor.kt`, `ChainExecutor.kt` | iOS | Execution/chain engine; remain behind adapter in first SPI increment. |
| `IosFileStorage.kt`, `IosFileCoordinator.kt`, `QueueIndex.kt`, `QueueRecordCodec.kt`, `StorageMigration.kt` | iOS | Persistence, integrity and recovery implementation. |
| `IosNetworkStateProvider.kt`, `StandaloneConstraintGuard.kt` | iOS | Constraint evaluation; advertise only actual support/guarantee. |
| `IosWorker.kt`, `IosWorkerFactory` | iOS | Compatibility adapter to common worker contract. |
| `TaskEventManager.kt`, `EventSyncManager.kt` | common | Move to runtime ownership before promising independent multiple runtimes. |
| `BuiltinWorkerRegistry.kt` | common | Worker registration remains Core/runtime responsibility, not backend capability. |

Source references:
- [BackgroundTaskScheduler](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/background/domain/BackgroundTaskScheduler.kt)
- [Contracts](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/background/domain/Contracts.kt)
- [Runtime](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/KmpWorkManagerRuntime.kt)
- [Android NativeTaskScheduler](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/androidMain/kotlin/dev/brewkits/kmpworkmanager/background/data/NativeTaskScheduler.kt)
- [iOS NativeTaskScheduler](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/iosMain/kotlin/dev/brewkits/kmpworkmanager/background/data/NativeTaskScheduler.kt)
- [iOS handler](https://github.com/gazon1/kmpworkmanager/blob/main/kmpworker/src/iosMain/kotlin/dev/brewkits/kmpworkmanager/background/data/IosBackgroundTaskHandler.kt)
- [Architecture doc](https://github.com/gazon1/kmpworkmanager/blob/main/docs/ARCHITECTURE.md)

## Initial capability mapping (conservative)

| Capability | Android | iOS | Contract note |
|---|---|---|---|
| One-time / periodic | Supported; OS controls exact run time | Best effort; OS opportunistic | Accepted registration is not a promise of execution time. |
| Exact time | AlarmManager, permission/policy dependent | Not equivalent to exact background execution | iOS notification/attempt mode must not be labelled guaranteed exact execution. |
| Windowed | Earliest + deadline check | Earliest + deadline check | iOS cannot force OS execution before deadline; library can skip stale work. |
| Content URI | Supported | Unsupported | Android-only. |
| Device idle, battery, storage | WorkManager/native constraints | Unsupported or partial | Split capabilities; do not infer parity from common Constraints. |
| Network / charging | Native WorkManager support | Partial/best effort via provider/guard | Confirm per individual constraint. |
| Cancellation | Supported | Supported through queue/metadata | Verify exact-alarm path separately. |
| Tag / worker-type cancellation | WorkManager tasks; exact-alarm caveat | Metadata/queue based | Separate capabilities. |
| State observation | WorkManager Flow | Persisted metadata/history; Running can be inferred | iOS Running is best-effort, not native observation. |
| Batch query/history | WorkManager query/history | Internal metadata/history | Coverage and retention differ. |
| Chains/progress | WorkManager continuation | Custom queue/ChainExecutor | No claim of identical semantics. |
| Persistent schedule | WorkManager | File-backed metadata/queue | Persistence does not guarantee OS wake-up. |
| Process-death recovery | WorkManager under OS policy | Recovery when app is relaunched/woken | iOS cannot promise execution after arbitrary process death. |
| Boot recovery | Android integration | Not applicable in same form | Platform-specific. |

Before claiming GUARANTEED, verify code and tests. Distinguish durable registration from guaranteed execution.

## Lifecycle

```text
Application -> create runtime(config)
  -> validate SPI major and capability/config consistency
  -> backend.start(context)
  -> expose BackgroundTaskScheduler facade
Facade operations -> validate required capability -> backend operation -> map result
runtime.close() -> stop new operations -> backend.close() -> release instance resources
```

Callbacks arriving after close must be completed/ignored safely. A failed start must release partially acquired resources. One runtime must never close another runtime's scopes, observers or backend.

## Versioning

- SPI major changes for binary/source incompatible changes or semantic changes invalidating backend behavior.
- Additive capability IDs and backward-compatible optional fields may be minor changes.
- Core rejects unknown SPI major before initialization; no silent downgrade.
- No no-op defaults for required SPI operations.
- Keep facade source compatibility temporarily, but facade must surface missing backend capability rather than treating legacy defaults as support.
- External backend sample must compile against published Core only, without internal/friend APIs, platform source sets or reflection.

## Alternatives

- Extending `BackgroundTaskScheduler` directly was rejected: it mixes application API and backend contract and its defaults hide missing behavior.
- One interface per capability was rejected for v1: fragmented registration/discovery. Start with one SPI and granular capability declarations; extract optional subinterfaces only when justified.
- Moving all execution/persistence to Core immediately was rejected: Android WorkManager and iOS queue/recovery differ; adapters reduce regression risk.
- Hidden expect/actual or static platform selection was rejected: third-party targets need explicit injection.

## Consequences

The SPI enables external backends and machine-readable capability checks while preserving platform differences. Costs include normalized result models, a compatibility adapter, conformance tests and runtime-scoped ownership for currently global event state. Chains, exact alarms and state semantics require special care before being declared stable v1 capabilities.

## Implementation sequence for issue #4

1. Review this ADR and settle public names/semantics.
2. Add platform-neutral SPI types/interfaces in Core; no Android/iOS imports.
3. Add explicit runtime injection and lifecycle; retain existing initialize overloads.
4. Wrap current Android/iOS native schedulers in built-in adapters without changing behavior.
5. Validate declared capabilities and return explicit Unsupported.
6. Test capability mismatch, unsupported operations, lifecycle, idempotent close and declarations.
7. Add external-backend sample depending only on published Core; compile in CI.
8. Extend conformance tests to verify advertised capabilities against behavior.

Out of scope: production JVM backend, Android/iOS executor rewrite, and KSP-based third-party discovery.
