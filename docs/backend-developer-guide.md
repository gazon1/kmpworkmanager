# Platform Backend Developer Guide

This guide is for developers who want to **implement, test, publish and maintain an
independent KMP WorkManager backend** with the public Core/SPI API - without any private
knowledge of this repository.

Everything in here describes behaviour that is implemented and covered by tests. Where a
guarantee does not exist yet, the guide says so instead of describing a plan.

| | |
|---|---|
| The contract | [ADR-001: Platform Backend SPI](decisions/2026-12-23-platform-backend-spi.md) |
| The public API | [`kmpworker-core/README.md`](../kmpworker-core/README.md), [API reference](api-reference.md) |
| A working backend | [`samples/external-backend`](../samples/external-backend) - a third-party backend in a standalone project |
| The conformance suite | `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing` - see section 8 |
| The in-process JVM backend | [docs/jvm-backend.md](jvm-backend.md) |

---

## 1. Choose the artifact

Four artifacts matter to a backend author. They are published through JitPack from the same
Git tag, at the same version, under the group `com.github.gazon1.kmpworkmanager`.

| Artifact | Maven coordinate | Module | What it is |
|---|---|---|---|
| Core / SPI | `com.github.gazon1.kmpworkmanager:kmpworkmanager-core` | `kmpworker-core` | The platform-neutral contract: `PlatformBackend`, `BackendOperations`, `BackendRuntime`, the domain models (`TaskTrigger`, `TaskState`, `Worker`, `WorkerFactory`, `WorkerResult`, ...). Depends on the Kotlin standard library, coroutines, serialization and datetime only. |
| Android facade | `com.github.gazon1.kmpworkmanager:kmpworkmanager` | `kmpworker` | The Android application API (`KmpWorkManager.initialize(...)`) and the Android backend on top of WorkManager/AlarmManager. Depends on Core transitively. Android artifact: `kmpworkmanager-android`. |
| JVM backend | `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm` | `kmpworker-jvm` | The official **in-process** backend for JVM Desktop. Depends on Core only - no Android facade, no native engine. JVM artifact: `kmpworkmanager-jvm-jvm`. |
| Testing artifact | `com.github.gazon1.kmpworkmanager:kmpworkmanager-testing` | `kmpworker-testing` | The reusable, capability-aware conformance suite (this guide, section 8). Test-only. |

There is also the legacy test-double artifact `com.github.gazon1.kmpworkmanager:kmpworker-testing` (module
`kmpworker-testing-android`, published for Android and for the JVM): `FakeBackgroundTaskScheduler`
for code that talks to the old Android facade API. It is unrelated to the conformance suite and it
is not needed by a backend author.

### Minimal dependency snippets

An **Android application** that uses the built-in Android backend:

*Gradle snippet - not a Kotlin source file.*

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:v4.2.1")
}
```

A **JVM Desktop application** that uses the built-in in-process JVM backend:

*Gradle snippet - not a Kotlin source file.*

```kotlin
dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:v4.2.1")
}
```

A **third-party backend author** - the backend is a library of its own that Core consumers add:

*Gradle snippet - not a Kotlin source file.*

```kotlin
dependencies {
    // The backend implementation itself.
    api("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:v4.2.1")

    // Test-only: the reusable conformance suite.
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:v4.2.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
```

### API vs runtime vs test-only

- `kmpworkmanager-core` is an **API** dependency of a backend library: the SPI types appear in
  your public signatures, so consumers need them on their compile classpath.
- `kmpworkmanager-jvm` and `kmpworkmanager` are **runtime** dependencies of an application.
- `kmpworkmanager-testing` is **test-only**. It ships test classes; it must never end up in a
  production dependency graph.

### Version alignment and compatibility

Every artifact of a release carries the same version (`VERSION_NAME` in `gradle.properties`).
Core validates the SPI major version of every backend it starts: `BackendDescriptor.spiMajor` must equal `BACKEND_SPI_MAJOR` (currently `1`), otherwise
the runtime refuses the backend with an `IllegalStateException`. A backend that declares a
different SPI major is not compatible with that Core release - bump the backend, not the
declaration.

Within SPI v1 the contract only grows in a compatible way: new optional operations get a
default implementation that answers `BackendResult.Unsupported`, new capabilities are added to
the enum. Binary compatibility of the published API is validated with the binary-compatibility
validator; the API dumps live in `api/<module>.api` and a change to them is an intentional,
reviewed change.

---

## 2. Understand the architecture

### Core vs backend responsibilities

| Core owns | The backend owns |
|---|---|
| The lifecycle of a runtime: starting the backend, routing operations to it, closing it. | When a task actually runs. |
| Worker resolution: `WorkerFactory` -> `Worker`, execution, the worker lifecycle, progress and completion events, telemetry. | The schedule: when, how often, with which constraints. |
| The result contract: `BackendResult.Success` / `Rejected` / `Unsupported` / `Failure`. | The capability declaration, and the truthfulness of it. |
| The portable recurrence contract (`RecurrenceRule`, `RecurrenceCalculator` - pure arithmetic). | The timer lifecycle around it. |
| Request validation that is capability-free (blank id, a deadline that already passed, a deadline on periodic work). | Backend-specific limits (for example: an exact alarm that cannot carry tags). |

The backend never calls a worker by itself. It asks Core to do it, through the
`BackendExecutionHost` it receives in `start()`:

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
    override fun start(context: BackendContext) {
        synchronized(lock) {
            // A backend that is already closed stays closed: it accepts no work any more.
            if (!closed && backendJob.isActive) host = context.executionHost
        }
    }
```

and later:

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
                executionHost.execute(
                    BackendExecutionRequest(request.id, request.workerKey, request.inputJson)
                )
```

`execute` resolves the worker through the runtime `WorkerFactory`, runs it, closes it and
reports the outcome as a `WorkerResult`. It is the only way to run work, and it is the reason a
backend never needs to know anything about the application worker classes.

### The public entry points

| Type | Role |
|---|---|
| `PlatformBackend` | The contract a backend implements: `descriptor`, `capabilities`, `start(context)`, the `BackendOperations` and `close()`. |
| `BackendOperations` | The operations: `enqueue`, `enqueueChain`, `cancel`, `cancelAll`, `cancelByTag`, `cancelByWorkerKey`, `observeTaskState`, `queryTasks`, `getExecutionHistory`, `clearExecutionHistory`, `flushPendingProgress`. Every optional operation has a default that answers `BackendResult.Unsupported(capability)`. |
| `BackendRuntime` | Owns one backend instance: `BackendRuntime.create(backend, workerFactory, ...)` starts it, `runtime.operations` routes calls to it, `runtime.close()` closes it. |
| `BackendContext` | What Core hands to `start()`: the `BackendExecutionHost`, a `BackendLogger` and a `BackendConfiguration`. |
| `WorkerFactory` | Resolves a worker key to a `Worker` instance. It belongs to the application, not to the backend. |

### Lifecycle

```
  construct/configure          start                 accept operations        execute/observe        close
  -------------------         -----                 ------------------        ---------------        -----
  new MyBackend(scope)   ->   backend.start(ctx)  ->  operations.enqueue(..)  ->  host.execute(..)  ->  runtime.close()
  descriptor, capabilities    (registers            (checked against the       (Core resolves the       (at-most-once,
  are fixed for the lifetime  callbacks, keeps      declared capabilities)      worker, runs it)        deterministic)
```

### Ownership

- The **runtime** owns the backend instance: it closes it exactly once and never closes a
  caller-owned scope, event store or worker factory.
- The **backend** owns what it creates: its own coroutine scope/job, its own threads, its own
  files, its own database handles. Everything the backend creates must be released by
  `close()`.
- The **caller** owns the scope it hands in. A backend that is given a scope must treat it as
  read-only: it may add children to it, it must never cancel it.
- **One backend instance per runtime.** Core claims the instance when the runtime is created;
  a second runtime for the same instance is rejected.

---

## 3. Implement the smallest backend

The complete, working example is the standalone consumer project
[`samples/external-backend`](../samples/external-backend). Its backend is
[`InlineBackend`](../samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt);
the snippets below are taken from that file and are executable as they stand.

### 3.1 Declare the identity and the capabilities

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
class InlineBackend(scope: CoroutineScope? = null) : PlatformBackend {

    override val descriptor: BackendDescriptor = BackendDescriptor(
        id = BackendId("example.inline"),
        displayName = "Inline sample",
        spiMajor = BACKEND_SPI_MAJOR
    )

    override val capabilities: BackendCapabilities = BackendCapabilities(
        setOf(
            CapabilitySupport(
                BackendCapability.ONE_TIME,
                Guarantee.GUARANTEED,
                "One-time tasks with an optional delay"
            ),
            CapabilitySupport(
                BackendCapability.IMMEDIATE_EXECUTION,
                Guarantee.BEST_EFFORT,
                "A registered task starts at once"
            ),
            CapabilitySupport(
                BackendCapability.TASK_CANCELLATION,
                Guarantee.BEST_EFFORT,
                "A task that has not run yet is dropped"
            )
        )
    )
```

The declaration is a promise: **every capability you advertise must pass its conformance
test** (section 8). The capability set is fixed for the lifetime of the runtime - Core checks
that it does not change while the runtime is alive.

`Guarantee.GUARANTEED` means the backend honours the documented operation and its
preconditions; `Guarantee.BEST_EFFORT` means the platform may interfere (timing, OS policy,
process lifetime). The sample declares `ONE_TIME` as guaranteed and the two others as best
effort, because a delayed run depends on the process staying alive.

### 3.2 Own the scope, take the execution host

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
    /** The job of the backend. A child of the caller's job when one was supplied. */
    private val backendJob: Job = SupervisorJob(scope?.coroutineContext?.get(Job))

    /** The scope the tasks of this backend run in. */
    private val backendScope: CoroutineScope = CoroutineScope(
        (scope?.coroutineContext?.minusKey(Job) ?: EmptyCoroutineContext) + backendJob
    )

    /**
     * The lock of the task states.
     *
     * Every transition of a task - the registration, the reservation of an execution, the
     * completion of one - happens under this lock, so two requests that arrive at the same
     * time are ordered instead of interleaved. The lock is never held while a worker runs or
     * while a coroutine waits: only the short state transitions are guarded.
     */
    private val lock = Any()

    /** The state of every task this backend owns, by task id. */
    private val tasks = HashMap<String, TaskState>()

    /** The host that runs the workers. Guarded by [lock]. */
    private var host: BackendExecutionHost? = null

    /** Whether the backend is closed. Guarded by [lock]. */
    private var closed: Boolean = false

    /**
     * Whether the backend accepts work.
     *
     * A backend is ready when it is not closed, when its own job is still alive - the scope
     * of the caller is the parent of that job, and the cancellation of that scope ends the
     * backend - and when it has a host that runs its workers. Guarded by [lock].
     */
    private fun isReady(): Boolean = !closed && backendJob.isActive && host != null

    override fun start(context: BackendContext) {
        synchronized(lock) {
            // A backend that is already closed stays closed: it accepts no work any more.
            if (!closed && backendJob.isActive) host = context.executionHost
        }
    }
```

The backend job is a **child** of the caller job: cancelling the caller scope stops the
backend, and closing the backend never cancels the caller scope.

The state of the tasks is guarded by **one lock**, and the lock is only held for the short
transitions of that state - never while a worker runs and never while a coroutine waits. A
backend that keeps its state in several independent maps has to make every compound step
("is there an execution? create one, register the job") atomic by itself; the sample keeps
one state per task instead, so that step is a single transition.

The lifecycle of the backend is guarded by the same lock: `host` and `closed` are read and
written under it only. The readiness check of an operation and the acceptance of that
operation are therefore one atomic step - an operation that is accepted before the close is
really accepted, and an operation that arrives after the close finds the closed state and is
refused.

The readiness of a backend is **three** conditions, not one: it is not closed, its own job is
still alive and it has a host. The second condition matters because the backend job is a child
of the caller job: when the caller cancels its scope, the backend stops with it and must not
accept work any more - a backend that keeps accepting registrations after its scope was
cancelled hands out receipts for work that will never run.

### 3.3 Enqueue, dispatch the worker, answer explicitly

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
    override suspend fun enqueue(request: BackendTaskRequest): BackendResult<ScheduleReceipt> {
        val trigger = when (val value = request.trigger) {
            is TaskTrigger.OneTime -> value
            is TaskTrigger.Periodic -> return BackendResult.Unsupported(BackendCapability.PERIODIC)
            is TaskTrigger.Exact -> return BackendResult.Unsupported(BackendCapability.EXACT_TIME)
            is TaskTrigger.Windowed -> return BackendResult.Unsupported(BackendCapability.WINDOWED)
            is TaskTrigger.ContentUri -> return BackendResult.Unsupported(BackendCapability.CONTENT_URI)
        }
        var scheduled: Job? = null
        var replaced: Job? = null
        var running: Job? = null
        synchronized(lock) {
            // The readiness of the backend and the registration of the task are one step: a
            // close that wins the race refuses the registration, and a registration that
            // wins the race is a registration the backend really owns.
            val executionHost = host
            if (executionHost == null || !isReady()) {
                return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
            }
            val state = tasks.getOrPut(request.id) { TaskState() }
            // The sample always replaces: arming the same id again drops the previous run
            // and the follow-up that was reserved for it. The execution that is running keeps
            // its slot until its worker has physically exited.
            replaced = state.scheduledJob
            running = state.active?.job
            state.generation += 1
            val generation = state.generation
            state.request = request
            state.followUpId = null
            // The task runs in the scope of the backend, not in the caller's coroutine: a task
            // outlives the enqueue that armed it. The job starts lazily, so the state of the
            // task is registered before the coroutine can run the worker.
            val job = backendScope.launch(start = CoroutineStart.LAZY) {
                if (trigger.initialDelayMs > 0) delay(trigger.initialDelayMs)
                runScheduled(executionHost, request, generation)
            }
            state.scheduledJob = job
            scheduled = job
        }
        // The jobs of the replaced registration are cancelled outside of the lock: a
        // cancelled coroutine may resume on this thread and would deadlock on the lock.
        replaced?.cancel()
        running?.cancel()
        scheduled?.start()
        return BackendResult.Success(ScheduleReceipt(request.id))
    }
```

Five rules are visible here:

1. A trigger the backend does not implement is answered with
   `BackendResult.Unsupported(capability)` - never with a silent success.
2. The readiness check of the backend and the registration of the task are one atomic step: a
   close that wins the race refuses the registration with
   `BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)`, and a registration that wins
   the race is a registration the backend really owns.
3. The work runs in a **backend-owned** scope, so it outlives the `enqueue` call. The
   job starts lazily and is started by the caller of `enqueue`: the state of the task is
   registered before the coroutine can run the worker, so a request that arrives in between
   finds the task and never starts a second worker.
4. Every registration carries a **generation**. The scheduled run of an older generation finds
   the newer registration and returns without running anything: a replaced registration never
   runs its request, and the completion of an older execution never touches the state of the
   newer registration.
5. `ScheduleReceipt` acknowledges *registration*. It does not promise that the task ever runs.

### 3.4 Cancel and close

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
    override fun cancel(id: String): BackendResult<Unit> {
        var scheduled: Job? = null
        var running: Job? = null
        synchronized(lock) {
            val state = tasks[id] ?: return BackendResult.Success(Unit)
            // The registration of the task is invalidated: the follow-up that was reserved
            // for it is gone with it, and a run-now for the task is unknown from now on.
            state.request = null
            state.followUpId = null
            state.generation += 1
            scheduled = state.scheduledJob
            state.scheduledJob = null
            running = state.active?.job
            if (state.active == null) {
                // Nothing runs: the state of the task is gone for good.
                tasks.remove(id)
            }
            // A worker that still runs owns the slot of the task until it has physically
            // exited: the state of the task stays as a tombstone until then, and a
            // registration that arrives in the meantime waits for the same slot.
        }
        // The jobs are cancelled outside of the lock: a cancelled coroutine may resume on this
        // thread and would deadlock on the lock.
        // The slot of the task is *not* released here: the request to cancel a worker is not
        // the proof that the worker has exited.
        scheduled?.cancel()
        running?.cancel()
        return BackendResult.Success(Unit)
    }

    override suspend fun close() {
        var jobs: List<Job> = emptyList()
        var released: List<CompletableDeferred<Unit>> = emptyList()
        synchronized(lock) {
            // The close is atomic: from here on the backend refuses every operation, and no
            // registration of this backend is left behind.
            closed = true
            host = null
            jobs = tasks.values.flatMap { listOfNotNull(it.scheduledJob, it.active?.job) }
            released = tasks.values.mapNotNull { it.slotFree }
            tasks.clear()
        }
        // The jobs of the backend are cancelled outside of the lock: a cancelled coroutine may
        // resume on this thread and would deadlock on the lock.
        jobs.forEach { it.cancel() }
        released.forEach { it.complete(Unit) }
        // Only the backend-owned job is cancelled: a scope handed in by the caller stays alive.
        backendJob.cancel()
    }
```

`close()` is called **at most once** per runtime, and it is never retried after a failure. A
backend must therefore release every independently releasable resource even if one cleanup step
fails - collect the failures, release everything, and rethrow at the end.

The close is atomic with respect to the operations: it takes the same lock as the registration
and the reservation of an execution, so from the moment it sets the closed state the backend
refuses every operation and no registration of the backend is left behind. The jobs are
cancelled outside of the lock - a cancelled coroutine may resume on the thread that cancelled
it, and it would deadlock on the lock that thread already holds.

The cancellation of a task and the exit of its worker are two different events, and a backend
must not confuse them. `cancel(id)` invalidates the *registration*: the request is dropped, the
reserved follow-up is dropped and a later `runNow` of that task does not know the task any
more. The *slot* of the task - the guarantee that at most one worker of one task id runs at a
time - stays with the worker that still runs: a worker that ignores its cancellation is still
running, and a registration that arrives in the meantime waits for the same slot instead of
starting a second worker of the same task id. The state of such a task is a tombstone: it
exists as long as the worker runs, and it is gone with the execution that owned the slot.

### 3.5 Start a registered task right now

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
    override suspend fun runNow(request: BackendRunNowRequest): BackendResult<RunNowReceipt> {
        var execution: Job? = null
        var dropped: Job? = null
        val receipt = synchronized(lock) {
            // The readiness of the backend and the reservation of the execution are one step:
            // a receipt of [RunNowDisposition.STARTED] always names an execution the backend
            // really accepted.
            val executionHost = host
            if (executionHost == null || !isReady()) {
                return BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)
            }
            val state = tasks[request.id]
                ?: return BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "No task registered with id '${request.id}'"
                )
            if (state.request == null) {
                // The registration of the task was cancelled: the task is unknown to the
                // backend now, although its worker may still be running.
                return BackendResult.Rejected(
                    RejectionReason.UNKNOWN_TASK,
                    "The task '${request.id}' was cancelled"
                )
            }
            val active = state.active
            if (active != null && active.generation != state.generation) {
                // The execution that runs belongs to an older registration: it cannot satisfy
                // the request of the current one, and it must not reserve a follow-up for it.
                return BackendResult.Rejected(
                    RejectionReason.INVALID_REQUEST,
                    "A previous registration is still running"
                )
            }
            val reserved = state.followUpId
            if (reserved != null) {
                // The one pending follow-up of the task: the request joins it.
                return BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, reserved)
                )
            }
            if (active != null) {
                if (active.isImmediate) {
                    // An immediate execution is running: the request is coalesced into it.
                    return BackendResult.Success(
                        RunNowReceipt(request.id, RunNowDisposition.COALESCED, active.executionId)
                    )
                }
                // A scheduled execution is running: the request reserves the one follow-up.
                val followUp = newExecutionId(request.id)
                state.followUpId = followUp
                return BackendResult.Success(
                    RunNowReceipt(request.id, RunNowDisposition.QUEUED, followUp)
                )
            }
            // Nothing runs: the pending schedule is dropped and the work starts at once.
            val executionId = newExecutionId(request.id)
            val registered = state.request!!
            val generation = state.generation
            dropped = state.scheduledJob
            // The pending schedule is dropped: the coroutine of the old registration must
            // not run the request of a registration that is not the current one any more.
            state.scheduledJob = null
            val job = backendScope.launch(start = CoroutineStart.LAZY) {
                try {
                    executionHost.execute(
                        BackendExecutionRequest(
                            request.id,
                            registered.workerKey,
                            registered.inputJson
                        )
                    )
                } finally {
                    completeExecution(executionHost, request.id, executionId)
                }
            }
            // A job that is cancelled before its body runs never reaches the finally block:
            // the completion handler releases the slot of the task in that case too. The
            // handling of a completion is idempotent, so the finally block and the handler
            // never finish one execution twice.
            job.invokeOnCompletion { completeExecution(executionHost, request.id, executionId) }
            state.active = ActiveExecution(executionId, generation, isImmediate = true, job = job)
            state.slotFree = CompletableDeferred()
            execution = job
            BackendResult.Success(RunNowReceipt(request.id, RunNowDisposition.STARTED, executionId))
        }
        // Outside of the lock: the dropped schedule is cancelled, and the execution that was
        // accepted is started.
        dropped?.cancel()
        execution?.start()
        return receipt
    }
```

`runNow` is the operation behind the `IMMEDIATE_EXECUTION` capability: it starts a task that
was already registered, without touching its schedule. The contract is the same on every
backend, and it has five outcomes:

| The state of the task | The receipt |
| --- | --- |
| The task was never registered | `Rejected(UNKNOWN_TASK)` |
| The task was cancelled | `Rejected(UNKNOWN_TASK)` - the registration is gone even if its worker still runs |
| The running execution belongs to an older registration | `Rejected(INVALID_REQUEST)` - an execution of a previous registration never satisfies the request of the current one |
| Only a scheduled run is waiting for its trigger | The waiting run is dropped, the work starts at once - `STARTED` |
| An *immediate* execution is running | No second execution starts - `COALESCED` with the identity of that execution |
| A *scheduled* execution is running | The one pending follow-up of the task is reserved - `QUEUED` |
| The follow-up is already reserved | The request joins it - `QUEUED` with the same identity |

The receipt names the execution that satisfies the request, so the caller can await *that*
execution - it does not promise that the work is finished.

The reservation of the execution is atomic as well: the readiness check of the backend, the
lookup of the task and the reservation of the execution happen in one critical section. A
`STARTED` receipt therefore always names an execution the backend really accepted; a request
that lost the race against a close is answered with
`BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)` instead.

The follow-up is what keeps the contract honest: it starts only after the worker of the
running execution has physically exited, so two executions of one task never run at the same
time, and the backlog of a task never grows beyond one follow-up. A backend that coalesces a
request into a running *scheduled* execution instead of reserving the follow-up loses that
request: the work would never run.

Every execution belongs to the generation of the registration it started for. A registration
that replaces an older one does not inherit its execution: the request of the new registration
is neither coalesced into the execution of the older one nor queued behind it - that
execution belongs to a registration that is not current any more, and it cannot satisfy the
request of the current one. Such a request is refused with
`BackendResult.Rejected(RejectionReason.INVALID_REQUEST)` and it reserves no follow-up: the
current registration runs its own work when the slot of the task becomes free.

The sample is in-process, so it has no follow-up of its own beyond the one it reserves here -
but the rule is the rule: it reserves the follow-up, it joins it, and it starts it only after
the previous worker exited.

### 3.6 The worker factory belongs to the application

*Executable excerpt - `samples/external-backend/src/main/kotlin/example/backend/InlineBackend.kt`.*

```kotlin
/** The worker factory of the sample: one worker that echoes its input. */
class EchoWorkerFactory : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? =
        if (workerClassName == "Echo") EchoWorker else null
}

/** A worker that succeeds with the input it was given. */
object EchoWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        WorkerResult.Success(input)
}
```

The backend never resolves workers itself; Core does it through the `WorkerFactory` the
application registered.

### 3.7 What the sample implements - and what it does not

| | Sample |
|---|---|
| Implemented | `enqueue` for a one-time trigger (with or without an initial delay), `runNow(id)` for a task that was already registered, `cancel(id)` for a task that has not run yet, `start`, `close`. |
| Declared capabilities | `ONE_TIME` (guaranteed), `IMMEDIATE_EXECUTION` and `TASK_CANCELLATION` (best effort). |
| Intentionally absent | Periodic, exact, windowed and content-URI triggers, chains, tags, deadlines, query, state observation, execution history, cancellation by tag, by worker key or of all tasks. Each of them answers `BackendResult.Unsupported` with the missing capability. |
| Durability | None. The sample is in-process only. |

---

## 4. Understand result and capability semantics

### The four results

| Result | Meaning | When the backend returns it |
|---|---|---|
| `BackendResult.Success(value)` | The operation was carried out. `ScheduleReceipt` acknowledges registration, not execution. | The work was accepted. |
| `BackendResult.Unsupported(capability, message?)` | The backend does not implement this operation. The capability is named. | The operation needs a capability the backend does not declare - or a combination that cannot be honoured. |
| `BackendResult.Rejected(reason, message?)` | The operation is understood but refused. `RejectionReason` is one of `INVALID_REQUEST`, `OS_POLICY`, `QUOTA`, `STORAGE_UNAVAILABLE`, `BACKEND_NOT_READY`, `DEADLINE_ALREADY_PASSED`, `UNKNOWN_TASK`. | The request is invalid, the platform policy forbids it, a quota is exhausted, storage is unavailable, the backend is not ready (not started, or already closed), or the request names a task that is not registered with this backend. |
| `BackendResult.Failure(cause, retryable?)` | The operation was attempted and failed. | An unexpected error while carrying out the operation. |

**An absent capability is not a successful no-op.** `BackendResult.Success(Unit)` for a cancel that
did nothing is a lie: the caller believes the task was cancelled. Answer `Unsupported` instead -
the runtime even checks the declared capabilities before it calls the backend, so a missing
capability normally never reaches the implementation.

### `BEST_EFFORT` vs `GUARANTEED`

`Guarantee.GUARANTEED` means: *for the documented operation and its preconditions, the backend
honours the request.* `Guarantee.BEST_EFFORT` means: *the platform may interfere* - timing, OS
policy, Doze, exact-alarm permission, or the lifetime of the process. The guarantee never
promises an exact execution time; it describes the backend own behaviour.

### Capability mismatch

The rule of the contract:

> **An advertised capability must pass its conformance test.** A missing implementation must
> fail the run - it must never be skipped.

The suite enforces it in both directions:

- capability **advertised** -> the matching test group runs; if the implementation is missing,
  the group fails and the run fails;
- capability **absent** -> the matching test group is skipped with a reason that names the
  capability, and the skip is visible in the report and in the JUnit XML.

### Trigger and constraint mapping

The runtime derives the capabilities a request needs before it calls the backend:

| Request | Required capability |
|---|---|
| `TaskTrigger.OneTime` | `ONE_TIME` |
| `TaskTrigger.Periodic` (+ `flexMs`) | `PERIODIC` (+ `PERIODIC_FLEX`) |
| `TaskTrigger.Exact` | `EXACT_TIME` |
| `TaskTrigger.Windowed` | `WINDOWED` |
| `TaskTrigger.ContentUri` | `CONTENT_URI` |
| `constraints.requiresNetwork` | `NETWORK_CONSTRAINTS` |
| `constraints.requiresUnmeteredNetwork` | `UNMETERED_NETWORK_CONSTRAINT` |
| `constraints.requiresCharging` | `CHARGING_CONSTRAINT` |
| `constraints.allowWhileIdle` | `ALLOW_WHILE_IDLE` |
| `SystemConstraint.DEVICE_IDLE` | `DEVICE_IDLE` |
| battery system constraints | `BATTERY_CONSTRAINTS` |
| `SystemConstraint.ALLOW_LOW_STORAGE` | `STORAGE_CONSTRAINTS` |
| non-empty `tags` | `TASK_TAGS` |
| `deadlineEpochMillis` | `TASK_DEADLINE` |
| a chain | `TASK_CHAINS` (+ the capabilities of its steps) |

Platform timing and OS policy prevent exact parity: an `EXACT_TIME` task needs the exact-alarm
permission on Android, a periodic task with a flex window is clamped by the OS, and the
in-process JVM backend cannot wake a process that is not running. A backend that cannot honour a
request answers `Unsupported` with a message that says why.

---

## 5. Lifecycle, concurrency and cancellation

### Startup failure and partial-start cleanup

`BackendRuntime.create` calls `backend.start(context)`. If it throws, Core rolls the start back:
the runtime stops admitting work, cancels its own job and closes the backend exactly once. The
startup failure stays the primary error; a failing cleanup is attached to it as a suppressed
exception. A backend that fails half-way through `start()` must release what it already created
inside its own `start()` (or in `close()`, which Core calls during the rollback).

### Close

- **At-most-once.** `PlatformBackend.close()` is called exactly once per runtime and is never
  retried after a failure. Release every independently releasable resource even when one step
  fails.
- **Deterministic.** The first failure is reported to the caller of `close()` and remembered: a
  later `close()` rethrows the same failure instead of reporting a success.
- **No new work.** From the moment `close()` starts, the runtime admits no further operations;
  an operation that arrives afterwards is answered with
  `BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)`.
- **Atomic with respect to the operations.** The close and the operations of the backend share
  one lock: the readiness check of an operation and the acceptance of that operation are one
  step. An operation that was accepted before the close is really accepted - the close may
  cancel the accepted work - and an operation that arrives after the close is refused. A
  backend must never answer `Rejected(UNKNOWN_TASK)` for a task that was registered: it is
  closed, not forgetful.
- **Close does not cancel durable schedules.** Removing work is the job of an explicit cancel
  operation, not of `close()`.
- **Caller-owned resources are never closed.** An event store, a caller-owned scope and the
  worker factory belong to the caller.

### Concurrency

The SPI requires the operations to be safe to call concurrently. `enqueue` and `queryTasks` are
suspending; `cancel`, `cancelAll`, `cancelByTag`, `cancelByWorkerKey` and `observeTaskState` are
not. The runtime serialises the state it owns, but two concurrent `enqueue` calls with the same
task id reach the backend at the same time: the backend decides which one wins, and it has to
decide it the same way every time (the built-in JVM backend keeps exactly one loop per task
identity).

The backend owns the state of its tasks, and that state is guarded by one lock. Two rules
follow from it, and both of them are visible from the outside:

- **A scheduled run belongs to the registration that created it.** Every registration carries a
  generation, and the run of an older generation finds the newer registration and returns
  without running anything. A registration that was replaced never runs its request, and the
  completion of an older execution never clears the state of the newer registration.
- **A cancellation request is not the proof that the worker exited.** The slot of a task stays
  busy until the worker of the running execution has physically exited, so two executions of
  one task never run at the same time - not even when the worker of the first one ignores its
  cancellation. A run that waits for the slot waits for the worker, and the follow-up of a
  run-now starts only after that worker exited.

### Cancellation

Two different situations, with two different guarantees:

| Situation | What the backend does | What the caller observes |
|---|---|---|
| **Queued cancellation** - the task has not started yet | Remove the task from the schedule. | `BackendResult.Success(Unit)`. The task never runs. |
| **Running cancellation** - a worker is executing | Request the cancellation of the running worker. | `BackendResult.Success(Unit)` acknowledges the *request*; it does not promise that the worker has already stopped. |

Cooperative cancellation is only asserted when the backend advertises it as guaranteed: the
worker decides how fast it stops, and it observes the request through
`WorkerEnvironment.isCancelled()`. A backend that cannot stop a running worker must not claim
that it does.

### Late callbacks and event isolation

- A callback that arrives after `close()` must be answered, not crash the process. A backend
  that uses callbacks (a scheduler tick, an alarm, a platform listener) must unregister them in
  `close()` and must tolerate a callback that was already in flight.
- Two runtimes never see each other work: two independent runtimes can run side by side with
  the same task ids and the same worker keys. Nothing may be stored in process-wide mutable
  state.

### The conformance groups that cover this

| Guarantee | Group in the suite |
|---|---|
| Startup | `startup` |
| Startup failure and cleanup | `startup-failure` |
| Immutable capability declaration | `capability-declaration` |
| Explicit unsupported result | `unsupported-operation` |
| Close, idempotency, ownership | `close`, `scope-ownership` |
| Close racing with an operation | `close-race` |
| Late callback after close | `late-callbacks` |
| Two independent runtimes | `runtime-isolation` |
| Cancellation before / while running | `cancellation` |
| Cancellation of all tasks, by tag, by worker key | `cancel-all`, `cancel-by-tag`, `cancel-by-worker-key` |
| Worker success, failure, retry, progress | `worker-failure`, `worker-retry`, `worker-progress` |
| Duplicate enqueue | `duplicate-enqueue` |

---

## 6. Persistence and recovery guarantees

### The in-process JVM backend

`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm` is **in-process only**. Its schedule lives in memory:

- nothing is persisted - no database, no schedule file;
- a task armed while the process was alive is **gone** when the process ends;
- a task whose window passed while the process was closed is **not** replayed on the next start;
- no boot handling, no process-death recovery.

The backend states this itself in its capability declaration: `ONE_TIME` is `BEST_EFFORT` with
the note *Runs in the consumer JVM process; a task armed after the process ends never runs*.

### The durable JVM backend

There is **no durable JVM backend in this release**. A persistent, restartable JVM scheduler is
planned (issues #42-#45) but is not part of the published artifacts. This guide therefore
documents no SQLite setup, no schema, no migration path, no backup/restore procedure, no
at-least-once replay and no crash/restart behaviour: there is nothing shipped to document. When
it ships, it gets its own opt-in consumer profile (section 8) and its own capability table.

### The capability vocabulary (what each name means)

| Capability | Meaning | Shipped today? |
|---|---|---|
| `PERSISTENT_SCHEDULE` | The registration survives the close of the backend and of the process; the receipt is returned only after the schedule was committed. | Android only (WorkManager database + AlarmStore). The in-process JVM backend does **not** advertise it. |
| `PROCESS_DEATH_RECOVERY` | Work that was queued, due or interrupted is reconciled in a **new** process. Idempotent and non-idempotent work must be distinguished. | Android only (WorkManager/AlarmManager under OS policy). |
| `BOOT_RECOVERY` | The work is started again **after the operating system booted the device**. A reconciliation that happens when the *application* starts is not boot recovery. | Android only, and only with the required manifest entries and permissions. |
| `TASK_STATE_OBSERVATION`, `TASK_QUERY`, `EXECUTION_HISTORY` | Three separate guarantees about *stored* state, *stored* tasks and *stored* history. Each has its own capability and its own test. A backend may offer one without the others. | The in-process JVM backend offers all three, but only for the lifetime of the process. |

Never infer one of these from a generic persistence flag: a backend that persists its
*schedule* need not persist its *state*, its *query* result or its *history*.

### What a host launcher is (and is not)

Reconciling pending work when a process starts is **not** the same as starting the process after
a reboot. A consumer that wants work to run after a reboot configures a host launcher itself -
systemd, Windows Task Scheduler, launchd or an equivalent - and that launcher is outside the
library. The library never installs a boot service, and no backend may advertise `BOOT_RECOVERY`
because its scheduler engine happens to have a primitive for it.

### Exactly-once side effects

Recovery is **at-least-once**: a work item that was interrupted by a crash may run again in the
new process. A backend author therefore has to classify the work:

- **idempotent work** - may run again without harm (a sync that upserts, a report that is
  rewritten);
- **non-idempotent work** - must not run twice (a payment, an increment that is not idempotent).

No backend of this library can promise exactly-once *external* side effects. The contract a
durable backend offers is: the interruption is visible to the worker (through the attempt
number and the cancellation), and the caller decides what is safe to repeat.

### Replay semantics

Missed-run semantics (`SKIP`, `RUN_ONCE`, bounded `REPLAY_ALL`), deadline precedence, replay
limits, stable occurrence identity, time-zone/DST rules and the fixed-delay periodic rule are
part of the durable JVM backend work (#44) and are **not** implemented yet. The Core contract
that *is* implemented is the portable recurrence arithmetic (`RecurrenceRule`,
`RecurrenceCalculator`, ADR-002): it computes the next boundary from an explicit current time
and time zone. The periodic task of the in-process JVM backend is a **fixed interval measured
from the end of the previous run** - it never fires a catch-up burst after a long sleep, and it
is not a wall-clock recurrence.

### Deployment boundary

The supported deployment is a **single process** per application. Even a scheduler engine that
could coordinate several processes does not make this library multi-process safe: the Core
runtime owns process-wide state (the worker registry, the event bus) and the durable artifacts
of this repository are not released. Do not market multi-process support.

---

## 7. Recurrence and platform adapter boundaries

| Layer | Owns | Does not own |
|---|---|---|
| **Core** | The portable recurrence contract: `RecurrenceRule` (`Daily`, `Weekly`), `RecurrenceCalculator` - pure arithmetic from an explicit current time and time zone, no system clock, no system zone. | Timers, alarms, wake-ups, the enumeration of missed occurrences. |
| **A backend** | The timer lifecycle: when to arm, when to re-arm, what to do with a missed occurrence. | The recurrence arithmetic - it asks Core for the next boundary. |
| **The Android backend** | WorkManager and AlarmManager: exact alarms, the boot receiver, the constraints WorkManager understands. | Anything Core already owns. |
| **The in-process JVM backend** | Coroutine-driven loops for the lifetime of the process. | Wall-clock recurrence across restarts, boot, persistence. |

- **Fixed interval vs wall-clock recurrence.** A `TaskTrigger.Periodic` is a fixed interval (the
  JVM backend measures it from the end of the previous run). A wall-clock recurrence - every day
  at 03:00, every Monday at 09:00 - is the `RecurrenceRule` contract of Core. They are
  different things and a backend must not silently treat one as the other.
- **SPI v1 triggers are unchanged.** The trigger set of SPI v1 is `OneTime`, `Periodic`, `Exact`,
  `Windowed`, `ContentUri`. A daily/weekly recurrence is expressed through the recurrence
  contract, **not** through a new `TaskTrigger.Daily` or `TaskTrigger.Weekly` variant.
- **The Android adapter** is WorkManager plus AlarmManager. Exact alarms need the exact-alarm
  permission (`SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM`), the platform clamps flex windows,
  Doze and battery restrictions apply, and the boot receiver needs its manifest entries. These
  are Android platform facts - read the Android documentation of this repository for the details
  rather than trusting a generic statement.
- **The durable JVM backend** owns the enumeration and the replay of missed occurrences (planned,
  #44). Core does not: the portable contract is the calculation of the next boundary only.

---

## 8. Conformance and compatibility

### Add the suite and run it

*Gradle snippet - not a Kotlin source file.*

```kotlin
dependencies {
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:v4.2.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
```

*Executable excerpt - `samples/external-backend/src/test/kotlin/example/backend/InlineBackendConformanceTest.kt`.*

```kotlin
class InlineBackendConformanceTest : BackendConformanceTest() {
    override fun createBackend(scope: CoroutineScope): PlatformBackend = InlineBackend(scope)
}
```

That is the whole integration. The test classes live in the published artifact, the ordinary
Gradle `test` task discovers them, and every group owns its own backend, scope and cleanup - the
cleanup runs even when an assertion failed. The suite uses virtual time (`kotlinx-coroutines-test`)
and explicit synchronisation primitives; it never sleeps.

The working example is
[`InlineBackendConformanceTest`](../samples/external-backend/src/test/kotlin/example/backend/InlineBackendConformanceTest.kt)
in the standalone consumer project.

### Reading the report

The suite prints a report and writes the same information into the JUnit XML:

```
KMP WorkManager backend conformance report
  backend: example.inline (Inline sample), implementation version: unknown
  profile: IN_PROCESS
  declared capabilities (3): [IMMEDIATE_EXECUTION, ONE_TIME, TASK_CANCELLATION]
  groups: 16 passed, 0 failed, 23 skipped, 0 advertised but not covered
  PASSED one-time
  SKIPPED query - capability TASK_QUERY is not advertised by backend 'example.inline'
```

The four states are:

| State | Meaning |
|---|---|
| `PASSED` | The group ran and the guarantee holds. |
| `FAILED` | The group ran and the guarantee does not hold. The reason is in the report and in the JUnit failure. |
| `SKIPPED` | The group did not run because the backend does not advertise the capability it needs. The reason names the capability. A skip is never counted as a pass. |
| `NOT_COVERED` | The backend advertises a capability whose guarantee the suite cannot check **yet** (the durable capabilities - `PERSISTENT_SCHEDULE`, `PROCESS_DEATH_RECOVERY`, `BOOT_RECOVERY`). The report lists them, so an advertised-but-unchecked capability is visible instead of silently green. |

The run **fails** when the backend advertises a capability whose group was skipped or failed, or
when the group never ran at all. That is the mechanism that turns a missing implementation into a
failure instead of a skip.

A group can consist of more than one scenario - the cancellation group has two: a task that is
cancelled before it runs, and a task that is cancelled while it runs. The immediate-execution
group has four: a task that asks for an immediate run, a run-now during a running immediate
execution, a run-now during a running scheduled execution, and the follow-up that starts only
after the running worker exited. Every scenario
counts, and
the group is only as good as its worst scenario: a group with one failed and one passed scenario
is **failed**, and a group with one skipped scenario is **skipped** - a skip is never turned into a
pass by the scenario next to it. The reason of such a group names the scenarios:

```
  PASSED cancellation - 2 scenarios passed
  FAILED cancellation - 1 of 2 scenarios failed: a task that is cancelled while it runs stops the worker: the worker observed the cancellation
```

The group also counts as **not** verified when only some of its scenarios ran: an advertised
capability whose group ran half of its scenarios has not been exercised, and the run fails.

### Adding a test for a new capability

1. Add the capability to `BackendCapability` (Core) - a new enum constant is a compatible change.
2. Add the group to `ConformanceCatalog` with the capability it needs and its coverage.
3. Add the group to `BackendConformanceTest`, gated with `requireCapability(...)` so that a
   backend without the capability skips the group with a reason.
4. If the group consists of more than one scenario, list it in `ConformanceScenarios` - a group
   whose scenarios did not all run is not a verified group.
5. Run the suite against the built-in backends (`kmpworker-jvm`, the Android backend) and against
   the consumer sample.

### Compatibility policy

- **SPI major/minor.** `BackendDescriptor.spiMajor` must match `BACKEND_SPI_MAJOR` of the Core
  release the backend is used with. Within SPI v1, new optional operations and new capabilities
  are added in a compatible way; the `Unsupported` default keeps old backends working.
- **Binary API validation.** Every published module has an API dump (`api/<module>.api`) and the
  `apiCheck` task fails when the public ABI changed without an intentional dump update.
- **Publication alignment.** All artifacts of a release carry the same version, and the staging
  repository is checked by `verifyMavenStaging` - a missing artifact fails the build.

The suite is built and checked in the module `kmpworker-testing` and published as
`com.github.gazon1.kmpworkmanager:kmpworkmanager-testing`:

```sh
./gradlew :kmpworker-testing:check
./gradlew :kmpworker-testing:apiCheck
```

The module `kmpworker-testing-android` of this repository is a different thing: it publishes the
legacy test double `FakeBackgroundTaskScheduler` of the old Android facade API, under the
coordinates `com.github.gazon1.kmpworkmanager:kmpworker-testing` and `com.github.gazon1.kmpworkmanager:kmpworker-testing-android`.

### Linux/JDK 17 consumer verification

```sh
env -u ANDROID_HOME -u ANDROID_SDK_ROOT scripts/test-core-consumer.sh
```

The script stages Core and the conformance suite into `build/maven-central-staging` and runs the
standalone consumer, which resolves the published coordinates and executes both its own tests
and the conformance suite. A JDK 17 is enough: no Android SDK, no Xcode, no Kotlin/Native.

### Platform support policy

The supported first-party platforms are **Android and JVM Desktop**. Core and the JVM consumer
build without the Android SDK, without Xcode and without Kotlin/Native. There is no iOS target in
Core and no iOS build requirement - the legacy iOS sources of the Android facade module are not a
supported platform of this contract.

---

## 9. Troubleshooting

| Symptom | Likely cause | Where to look / how to fix |
|---|---|---|
| `BackendResult.Unsupported(capability)` on an operation you expected to work | The backend does not advertise the capability the request needs (trigger, constraint, tag or deadline). | Compare the request with the capability table in section 4. Either implement the capability and declare it, or remove the request feature. The message of the result names the capability. |
| The conformance suite fails with *advertises X, but the group y never ran* or *... was skipped* | The backend advertises a capability it does not implement. | Implement the operation or remove the capability from the declaration. The report names both the capability and the group. |
| The conformance suite fails with *declares ... but the consumer expects ...* | The capability set of the backend does not match `ConformanceOptions.expectedCapabilities`. | Align the declaration with the expectations of the consumer, or drop the expectation. |
| `IllegalStateException: Backend ... requires SPI major X; Core supports 1` | The backend declares an SPI major the Core release does not understand. | Set `spiMajor = BACKEND_SPI_MAJOR` of the Core release you depend on, and publish the backend against that Core version. |
| `IllegalStateException: the backend instance is already owned by a live runtime` | The same backend instance was handed to a second runtime. | Create one backend instance per runtime. A backend that has to be shared needs its own shared state - not a shared instance. |
| `BackendResult.Rejected(BACKEND_NOT_READY)` right after `enqueue` | The runtime was closed, or the start failed. | Check the lifecycle: the backend is usable only between a successful `start()` and `close()`. |
| `BackendResult.Rejected(INVALID_REQUEST)` | A blank task id, a blank worker key, an invalid tag, or an empty chain. | Validate the request before enqueueing; the message names the field. |
| `BackendResult.Rejected(DEADLINE_ALREADY_PASSED)` | The deadline is in the past - the task could never start. | Re-arm with a future deadline. A deadline that has passed is skipped, not executed late. |
| The worker never runs, but the enqueue succeeded | The receipt only acknowledges the registration. The worker key was not registered in the `WorkerFactory`, or the schedule never came due. | `WorkerFactory.createWorker(key)` must return a worker for the key; an unresolved key is reported as a worker failure (Worker not registered), not as a missing task. For a due-time problem, check the trigger and the process lifetime. |
| The worker runs with the wrong input | The backend passes `request.inputJson` to `BackendExecutionRequest.inputJson`. | The payload of a request is what the worker receives; the id and the payload are separate. |
| A worker failure is reported as a success, or the other way round | The worker returned `WorkerResult.Failure` / `Retry` / `Success` - the runtime does not reinterpret it. | `WorkerResult.Failure` is a terminal failure, `WorkerResult.Retry` asks the backend for another attempt, `WorkerResult.Success` is a success. A failing `close()` of the worker turns a successful run into a failure. |
| `close()` throws, and a later `close()` throws again | The first close failed; the runtime remembers the failure and rethrows it. | Fix the cleanup: release every independently releasable resource even when one step fails, and rethrow the collected failure at the end. The failure is never silently reported as a success. |
| An operation that races with `close()` fails unexpectedly | From the moment `close()` starts, no new work is admitted. | That is the contract: the result is `Rejected(BACKEND_NOT_READY)`. Do not start operations after closing the runtime. |
| The caller-owned scope is cancelled after closing the runtime | The backend cancelled the scope it was given. | A backend may add children to a caller-owned scope, never cancel it. Cancel only the backend-owned job. |
| Storage unavailable / a migration fails | Only relevant for a persistent backend - the in-process JVM backend has no storage, and the durable JVM backend is not released. | Do not add a database to an in-process backend. When the durable backend ships, its setup and migration behaviour are documented with it. |

---

## See also

- [ADR-001: Platform Backend SPI](decisions/2026-12-23-platform-backend-spi.md) - the decision
  record behind this guide.
- [ADR-002: Core calendar recurrence](decisions/2026-12-23-core-calendar-recurrence.md).
- [Core README](../kmpworker-core/README.md) and [API reference](api-reference.md).
- [JVM backend](jvm-backend.md) - the in-process reference implementation and its capability table.
- [The external backend sample](../samples/external-backend) - the working third-party backend.
