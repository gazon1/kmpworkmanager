# Core / Platform Backend SPI boundary audit

- Date: 2026-12-23
- Target: default branch `main`
- Scope: issue [#26](https://github.com/gazon1/kmpworkmanager/issues/26)
- Result: **SPI v1 is structurally platform-neutral, but the repository does not yet provide a separately published Core artifact or a JVM external-consumer proof.** No SPI major redesign is justified by this audit.

## 1. Executive summary

The accepted SPI implementation is a sound starting point:

- `PlatformBackend`, `BackendOperations`, capability declarations, `BackendResult`, `BackendContext`, `BackendExecutionHost` and runtime factory are declared in `kmpworker/src/commonMain`.
- The SPI-facing signatures use Kotlin/common library types and the library's common worker/domain contracts. The inspected SPI declarations do not expose Android framework, AndroidX, Foundation, UIKit, Darwin or BGTaskScheduler types.
- `BackendCapabilities` snapshots the supplied set into a private map, rejects duplicate capability declarations and exposes read-only queries.
- Missing capabilities are checked before backend dispatch. Optional backend operations default to explicit `Unsupported`; cancellation is rethrown by the exception capture path.
- Runtime tests already cover incompatible SPI major, duplicate capabilities, callback execution during startup, cleanup after partial startup, unsupported operations, independent runtime/event ownership, close idempotency, worker cleanup and cancellation.

However, **this is not yet a separately consumable Core**. The SPI is in the monolithic `:kmpworker` module/artifact, which currently declares Android and iOS targets and does not declare `jvm()`. The external sample is also not a JVM consumer. The architecture decision is ahead of the actual module/publication layout.

## 2. Findings

### F-01 — No separately published Core boundary yet

**Severity: HIGH — blocks the claim that SPI can be consumed independently.**

Evidence:

- `settings.gradle.kts` includes `:kmpworker`, `:kmpworker-http`, `:kmpworker-annotations`, `:kmpworker-ksp`, `:kmpworker-testing` and `:composeApp`; there is no `:kmpworker-core`.
- `kmpworker/src/commonMain/kotlin/dev/brewkits/kmpworkmanager/backend/` contains the SPI implementation.
- `kmpworker/build.gradle.kts` declares `androidTarget()` and `iosX64/iosArm64/iosSimulatorArm64`; it calls `jvmToolchain(17)` but does not declare `jvm()`.
- The published artifact is currently `dev.brewkits:kmpworkmanager`, not a separately published Core coordinate.

The common source-set dependencies inspected are portable (coroutines, serialization, atomicfu, datetime and Okio), which is positive. But source-set portability is not the same as a published artifact boundary: the current artifact still carries platform target variants and platform facade/implementation APIs.

**Required action:** #5 must extract a real Core artifact containing only portable contracts/runtime dependencies. Keep the current artifact as a compatibility facade/backend during migration. Do not rename the current monolithic artifact to “Core” by documentation alone.

### F-02 — Existing external-backend sample does not prove JVM/Core consumption

**Severity: HIGH — current acceptance evidence is invalid for the intended Linux/JVM contract.**

Evidence:

- `samples/external-backend/build.gradle.kts` declares `androidTarget()`, `iosArm64()`, `iosSimulatorArm64()`, `iosX64()` and `jvmToolchain(17)`, but no `jvm()`.
- Its dependency is `dev.brewkits:kmpworkmanager:<version>`, i.e. the current monolithic artifact, not a separately published Core artifact.
- README verification invokes `compileDebugKotlinAndroid`; iOS verification is documented for macOS. There is no JVM consumer compile/test command.
- The sample is described as compile-only, and its inline execution function is not a runnable JVM conformance fixture.

**Required action:** update #11 and complete it after #5/#8: use a real `jvm()` target, resolve Core from a staging Maven repository, and run a JVM test that instantiates the external backend and exercises enqueue, worker execution, cancellation/close and unsupported operations. The fixture must not use `project(":kmpworker")`, friend paths or repository internals.

### F-03 — Public common API still contains iOS-specific types and semantics

**Severity: HIGH for the platform-removal migration; MEDIUM for the SPI boundary.**

Evidence in common source:

- `background/domain/IosLiveActivityBridge.kt` declares a public `expect class IosLiveActivityBridge` in `commonMain`; Android has a no-op actual and iOS has the implementation.
- `workers/config/IosBackgroundDownloadConfig.kt` and `IosBackgroundUploadConfig.kt` are public common declarations for background URLSession/App Group behavior.
- `background/domain/Contracts.kt` exposes `ExactAlarmIOSBehavior` and stores it in public `Constraints`.
- `KmpWorkManagerConfig.minFreeDiskSpaceBytes` is documented as iOS-only; `androidForegroundNotificationTitle` is Android-only; the config is passed to the public runtime factory.
- Public KDoc in `TaskTrigger`, `Constraints`, `ExecutionRecord`, `WorkerDiagnostics`, `AndroidOnly` and other domain contracts still describes iOS behavior as current.

The tracked `kmpworker.klib.api` is explicitly an iOS-target API dump and includes public iOS implementation declarations, including iOS worker/factory and storage/scheduler types; some signatures expose Foundation types such as `NSURL`. These are not leaks from `PlatformBackend` into common SPI signatures, but they are public iOS API and their removal is a breaking platform/API change.

**Required action:** #5/#27 must classify and remove/move these declarations deliberately. Do not move iOS-specific types into Core to preserve a facade. If a future iOS backend needs them, they belong in its own artifact. Removing public declarations/targets must be part of a documented breaking release. Preserve portable concepts such as worker contracts, result models, execution records and generic triggers where their semantics remain valid.

### F-04 — Android opt-in annotation and platform documentation are inconsistent

**Severity: MEDIUM — can mislead external backend authors and callers.**

Evidence:

- `TaskTrigger.ContentUri` is annotated with `@AndroidOnly`, and `BackendTaskRequest.trigger` exposes the sealed `TaskTrigger` type to every backend implementation.
- `AndroidOnly.kt` describes Exact alarms and several constraints as Android-only, and its opt-in message says unsupported behavior is returned on iOS.
- `TaskTrigger.Exact` itself is not annotated with `@AndroidOnly`; it is also part of the public portable request model.
- `Constraints` fields such as charging/system constraints are not consistently annotated despite the AndroidOnly documentation describing them as platform-limited.
- `CapabilityValidation.kt` has a file-level opt-in to consume the Android-only trigger in common code.

This is not a native-type leak, and an external backend can opt in, as the current sample does. The defect is the mixed contract language: platform-specific support should be expressed through backend capabilities and operation outcomes, not by saying that a common request type is categorically Android-only when an independent backend may choose its own mapping.

**Required action:** during Core extraction, define the portable meaning of each trigger/constraint once. Keep Android-only conveniences/annotations in the Android facade. Retain source compatibility where required; do not remove enum entries or data-class constructor parameters in a minor release. Update KDoc to describe capability-dependent support rather than obsolete Android/iOS parity.

### F-05 — Custom backends do not receive the configured telemetry hook

**Severity: MEDIUM — behavioral inconsistency between built-in and injected backends.**

Evidence:

- Public `KmpWorkManagerConfig` exposes `telemetryHook: TelemetryHook?`.
- Public `BackendContext` contains only `executionHost`, `logger` and `BackendConfiguration`; `BackendConfiguration` currently contains only disk-space and battery thresholds.
- The custom runtime path in `backend/KmpWorkManagerRuntime.kt` publishes completion/progress events through runtime flows, but does not invoke `config.telemetryHook`.
- Built-in platform engines still use the process-wide `KmpWorkManagerRuntimeContainer` telemetry helpers.

Consequently, a consumer that switches from built-in initialization to injected `PlatformBackend` can retain the same `KmpWorkManagerConfig` but lose telemetry callbacks. The current SPI does not state that telemetry is intentionally backend-owned or unsupported for injected backends.

**Required action:** create a focused follow-up to decide and test one contract: (a) telemetry is runtime-owned and emitted consistently for every backend, or (b) telemetry is explicitly a legacy built-in-only feature and the public docs/config say so. Prefer runtime-owned event reporting for worker lifecycle because the runtime already owns worker resolution/execution. Do not pass the entire legacy config object to arbitrary backends as an expedient.

### F-06 — Backend close failure is terminal but not explicitly specified/tested

**Severity: MEDIUM — resource cleanup edge case.**

Evidence:

- `RuntimeImpl.close()` sets `accepting = false`, cancels/joins the runtime job, calls `backend.close()`, then sets `closed = true` in `finally`.
- If `backend.close()` throws, the first caller receives the exception, but subsequent `close()` calls return early because `closed` is already true. There is no retry path.
- Existing `BackendRuntimeTest` covers idempotent concurrent close and worker `close()` failures, but not a backend whose own `close()` throws or a concurrent operation racing with close.

This may be a valid at-most-once policy, but it must be intentional. A backend can partially release resources and throw; callers cannot currently retry cleanup.

**Required action:** specify whether backend close is strictly at-most-once or retryable after failure. Add tests for close throwing, repeated close, partial release, concurrent enqueue/cancel/observe and late execution callback. Do not blindly call backend close repeatedly: implementations may not be re-entrant. The contract should require backend close to be internally failure-safe if at-most-once is retained.

## 3. Lifecycle and contract verification

| Invariant | Current evidence | Audit result |
|---|---|---|
| SPI major rejected before backend start | `incompatibleMajorIsRejectedBeforeStart` | Covered |
| Duplicate capabilities rejected | `duplicateCapabilityDeclarationsAreRejected` | Covered |
| Backend can execute during startup callback | `backendCanResumeDurableWorkDuringStart` | Covered |
| Partial startup invokes cleanup | `failedStartClosesPartialResourcesAndPreservesFailure` | Covered |
| Missing capability prevents invocation | `missingCapabilityPreventsBackendInvocationAndFacadeThrows` | Covered |
| Backend may explicitly return Unsupported despite declaration | `declaredButUnimplementedOperationStillReturnsUnsupported` | Covered |
| Close idempotency and callback rejection | `closeIsIdempotentAndRejectsNewOperationsAndCallbacks` | Covered |
| Runtime/event/worker isolation | `workerAndEventsBelongToTheRuntimeAndCloseStopsOnlyItsWork` | Covered |
| Caller cancellation and worker cleanup | cancellation tests in `BackendRuntimeTest` | Covered |
| Backend's own close throws | no matching test found | Gap |
| Concurrent operation vs close race | no dedicated test found | Gap |
| Independent JVM consumer using published Core | sample currently has no JVM target and no Core artifact | Not demonstrated |
| Reusable external backend conformance suite | Android conformance test exists; current testing module is not yet the full SPI suite | Follow-up #10 |

The current runtime design has good foundations: capabilities are captured as an immutable value object; the runtime stops admission before cancelling its owned job; asynchronous operations are children of the runtime scope; worker cleanup is in `finally`; cancellation exceptions are preserved; observer flows are tied to runtime lifetime. No evidence in this source review justifies replacing the runtime architecture or changing SPI major 1.

## 4. API inventory and classification

| API / area | Classification | Decision for Core |
|---|---|---|
| `PlatformBackend`, `BackendOperations`, `BackendContext`, `BackendExecutionHost`, `BackendResult`, capabilities | Portable SPI | Keep |
| `Worker`, `WorkerFactory`, `WorkerEnvironment`, `WorkerResult`, progress | Portable execution contract | Keep |
| `TaskRequest`, `ExistingPolicy`, `TaskState`, `ExecutionRecord`, event models | Portable domain, with platform-specific KDoc to clean | Keep/clean |
| `TaskTrigger.OneTime/Periodic/Windowed/Exact` | Portable request shapes; actual support is capability-dependent | Keep semantics; document accurately |
| `TaskTrigger.ContentUri`, `AndroidOnly` | Android-specific API/capability | Keep in Android compatibility layer or represent as portable capability-specific request only if justified |
| `Constraints.exactAlarmIOSBehavior` / `ExactAlarmIOSBehavior` | iOS legacy compatibility behavior | Do not put in Core; major-version migration |
| `IosLiveActivityBridge` | iOS host integration | Move to future iOS artifact or remove |
| `IosBackgroundDownloadConfig`, `IosBackgroundUploadConfig` | iOS URLSession feature config | Move to future iOS HTTP artifact or remove |
| `KmpWorkManagerConfig.minFreeDiskSpaceBytes` | Historical iOS storage configuration | Keep only in compatibility facade if still needed; do not treat as universal Core setting |
| `KmpWorkManagerConfig.androidForegroundNotificationTitle` | Android integration config | Keep in Android facade/backend config |
| AndroidX WorkManager, AlarmManager, Android worker/receiver/service | Android adapter | Keep outside Core |
| Foundation/UIKit/Darwin/BGTaskScheduler, iOS queue/storage/URLSession | iOS adapter | Remove from supported artifact; future separate backend only |

## 5. Required follow-ups / ownership

- **#5 Core extraction:** make Core a real published module; move portable contracts/runtime only; remove iOS-specific common declarations from Core; keep legacy facade compatibility deliberate.
- **#8 JVM backend:** add a real `jvm()` target and validate in-process semantics.
- **#10 conformance suite:** turn capability/lifecycle rules into reusable tests for third-party backends.
- **#11 external backend sample:** make it a real JVM consumer of the published Core artifact and execute it on Linux.
- **#27 iOS retirement:** remove iOS implementation and iOS-only public APIs/targets as a breaking release.
- **#30 release/docs:** update POM descriptions, README, KDoc, migration notes and API validation policy.
- New focused follow-ups are needed for telemetry consistency (#32) and backend-close failure semantics (#33).

## 6. Decision

**SPI v1 is acceptable as the starting contract; do not redesign it or reopen #4.** The audit did not find Android/Apple native types in the inspected public SPI method signatures. The main blocker is the missing published Core/JVM consumer boundary, not a fundamental flaw in `PlatformBackend`.

Before deleting iOS, complete #5 and #8, then make the external JVM consumer (#11) compile against the staged Core artifact. Treat the iOS-specific common/public API list above as explicit breaking-release migration scope. Preserve the existing runtime lifecycle model and add the missing close/telemetry tests through focused follow-ups.
