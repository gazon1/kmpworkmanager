@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi::class)

package dev.brewkits.kmpworkmanager.backend

import dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
import dev.brewkits.kmpworkmanager.background.domain.EventSyncManager
import dev.brewkits.kmpworkmanager.background.domain.ExecutionId
import dev.brewkits.kmpworkmanager.background.domain.ExecutionOutcome
import dev.brewkits.kmpworkmanager.background.domain.ProgressListener
import dev.brewkits.kmpworkmanager.background.domain.RuntimeEventContext
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.validateTaskTag
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.persistence.EventStore
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An independently owned runtime. The checked operations expose explicit SPI results. */
interface BackendRuntime {
    val operations: BackendOperations
    val backendDescriptor: BackendDescriptor
    val backendCapabilities: BackendCapabilities
    val completionEvents: SharedFlow<TaskCompletionEvent>
    val progressEvents: SharedFlow<TaskProgressEvent>
    /** Replays unconsumed persisted events into this runtime's completion stream. */
    suspend fun syncEvents(eventStore: EventStore): Int
    suspend fun close()

    companion object {
        /**
         * Starts a fresh backend with registered workers and optional completion-event storage.
         * The caller owns the runtime and must close it outside its operations or workers.
         *
         * Ownership:
         * - [backend] is claimed by this runtime and released when the runtime closes. An
         *   instance that is already owned by a live runtime is rejected with an
         *   [IllegalStateException]; create one backend instance per runtime.
         * - [eventStore] and [scope] stay caller-owned. The runtime never closes the store and
         *   never cancels the scope; it only cancels its own child job.
         * - [telemetry] is owned by this runtime instance. It receives the worker lifecycle
         *   events of the workers executed through the runtime's execution host and is never
         *   shared with another runtime or with process-wide state.
         *
         * A failed start is rolled back: the runtime stops admitting work, closes the backend
         * exactly once and releases the ownership when that cleanup succeeded. The startup
         * failure stays the primary error; a failing cleanup is attached to it.
         */
        @Suppress("TooGenericExceptionCaught") // Any startup failure must release partial resources.
        suspend fun create(
            backend: PlatformBackend,
            workerFactory: WorkerFactory,
            configuration: BackendConfiguration = BackendConfiguration(),
            logger: BackendLogger = BackendLogger { _, tag, message, cause ->
                println("[$tag] $message${cause?.let { "\n${it.stackTraceToString()}" }.orEmpty()}")
            },
            eventStore: EventStore? = null,
            telemetry: TelemetryHook? = null,
            scope: CoroutineScope? = null
        ): BackendRuntime {
            // The ownership is claimed before the runtime exists: a runtime that is created
            // for a backend that is already owned must not leave anything behind. The
            // runtime registers a child job in the caller-owned scope, and that job would
            // stay active in the scope of a runtime that never came up.
            BackendOwnership.acquire(backend)
            val runtime = try {
                RuntimeImpl(
                    backend, workerFactory, configuration, logger, eventStore,
                    telemetry = telemetry, ownerScope = scope
                )
            } catch (cause: Throwable) {
                // The runtime could not be created, so nobody owns the backend any more.
                // The construction failure stays the primary error.
                BackendOwnership.release(backend)
                throw cause
            }
            try {
                runtime.start()
            } catch (cause: Throwable) {
                try {
                    runtime.close()
                } catch (cleanup: Throwable) {
                    cause.addSuppressed(cleanup)
                }
                throw cause
            }
            return runtime
        }
    }
}

@Suppress("TooManyFunctions") // The SPI/facade exposes independent operations on one interface.
internal class RuntimeImpl(
    private val backend: PlatformBackend,
    private val workerFactory: WorkerFactory,
    private val configuration: BackendConfiguration,
    private val backendLogger: BackendLogger,
    eventStore: EventStore? = null,
    private val externalCompletions: SharedFlow<TaskCompletionEvent>? = null,
    private val externalProgress: SharedFlow<TaskProgressEvent>? = null,
    private val telemetry: TelemetryHook? = null,
    ownerScope: CoroutineScope? = null
) : BackendRuntimeIntegration {
    override val backendDescriptor = backend.descriptor
    override val backendCapabilities = backend.capabilities

    init {
        require(backendDescriptor.spiMajor == BACKEND_SPI_MAJOR) {
            "Backend ${backendDescriptor.id.value} requires SPI major ${backendDescriptor.spiMajor}; " +
                "Core supports $BACKEND_SPI_MAJOR"
        }
    }

    private val lock = SynchronizedObject()
    private val closeMutex = Mutex()
    // The runtime job is a child of the caller-owned scope, so cancelling the caller's scope
    // stops the runtime's work while closing the runtime never cancels the caller's scope.
    private val job = SupervisorJob(ownerScope?.coroutineContext?.get(Job))
    private var accepting = false
    private var closed = false
    private var closeFailure: Throwable? = null
    // The backend is closed exactly once per runtime. The result is shared by every caller,
    // including the rollback of a failed start.
    private val backendCloseStarted = atomic(false)
    private val backendCloseResult = CompletableDeferred<Throwable?>()
    // The ownership is released exactly once per runtime, whoever releases it first.
    private val ownershipReleased = atomic(false)
    // The rollback of a failed start runs on a runtime-owned scope: the runtime job is already
    // cancelled when a start fails, but the backend close must still run to completion.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val completions = MutableSharedFlow<TaskCompletionEvent>(1, 32, BufferOverflow.DROP_OLDEST)
    private val progress = MutableSharedFlow<TaskProgressEvent>(1, 32, BufferOverflow.DROP_OLDEST)
    private val events = RuntimeEventContext(
        eventStore, backendLogger, { completions.tryEmit(it) }, { progress.tryEmit(it) }
    )
    private val eventContext = if (externalCompletions == null) events else kotlin.coroutines.EmptyCoroutineContext
    private val scope = CoroutineScope(
        (ownerScope?.coroutineContext ?: kotlin.coroutines.EmptyCoroutineContext) +
            job + Dispatchers.Default + eventContext
    )
    override val completionEvents: SharedFlow<TaskCompletionEvent> = completions.asSharedFlow()
    override val progressEvents: SharedFlow<TaskProgressEvent> = progress.asSharedFlow()

    override val operations: BackendOperations = CheckedOperations()

    /**
     * Starts the backend.
     *
     * A failed start is rolled back: the runtime stops admitting work, cancels its own job and
     * closes the backend exactly once. The close is asynchronous because [PlatformBackend.close]
     * is a suspending function and this method is not, but it is tracked: [close] awaits the
     * same result and reports its failure. The ownership of the backend is released only when
     * that cleanup succeeded.
     */
    @Suppress("TooGenericExceptionCaught") // A backend may fail with any exception.
    override fun start() {
        // The execution host is ready before start registers native callbacks. A backend may
        // resume durable work during start; the application facade is exposed only afterwards.
        synchronized(lock) { accepting = true }
        try {
            backend.start(BackendContext(
                executionHost = executionHost(),
                logger = backendLogger,
                configuration = configuration
            ))
        } catch (cause: Throwable) {
            // A half-started runtime must not admit work and must not keep the backend.
            synchronized(lock) { accepting = false }
            job.cancel()
            cleanupScope.launch {
                // The failure of the rollback is reported by close(), which awaits the same
                // result; nothing may escape the cleanup scope.
                runCatching {
                    if (closeBackendOnce() == null) {
                        // The backend is clean again: the instance may be claimed by another
                        // runtime, even if the caller never closes this one.
                        releaseOwnership()
                    }
                }
            }
            throw cause
        }
        externalCompletions?.let { source ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                source.drop(source.replayCache.size).collect { completions.emit(it) }
            }
        }
        externalProgress?.let { source ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                source.drop(source.replayCache.size).collect { progress.emit(it) }
            }
        }
    }

    /**
     * The execution host the backend talks to.
     *
     * It answers two questions: how a worker is run, and whether a worker key can be resolved at
     * all. The second one is what lets a backend that recovers persisted work tell a renamed
     * worker from a missing one - see [BackendExecutionHost.supports].
     */
    private fun executionHost(): BackendExecutionHost = object : BackendExecutionHost {
        override suspend fun execute(request: BackendExecutionRequest): WorkerResult =
            this@RuntimeImpl.execute(request)

        override fun supports(workerKey: String): Boolean {
            // A factory that does not publish its worker keys cannot answer the question: the
            // backend then discovers a missing worker when the first execution fails. A factory
            // that publishes them gets an exact answer, and a renamed worker is unresolved work
            // instead of a failed run.
            val keys = workerFactory.supportedWorkerKeys()
            return if (keys.isEmpty()) true else workerKey in keys
        }
    }

    private fun unavailable(): BackendResult.Rejected = BackendResult.Rejected(RejectionReason.BACKEND_NOT_READY)

    private fun checkCapabilities(required: Set<BackendCapability>): BackendResult.Unsupported? =
        required.firstOrNull { !backendCapabilities.supports(it) }?.let { BackendResult.Unsupported(it) }

    private fun <T> syncCall(required: Set<BackendCapability>, operation: () -> BackendResult<T>): BackendResult<T> =
        synchronized(lock) {
            if (!accepting) return@synchronized unavailable()
            checkCapabilities(required) ?: capture(operation)
        }

    // Register work as a child of this runtime, while preserving the caller's dispatcher and
    // caller cancellation. Closing the runtime cancels and joins only its own operations.
    private suspend fun <T> asyncCall(
        required: Set<BackendCapability>,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        operation: suspend () -> BackendResult<T>
    ): BackendResult<T> {
        val callerContext = currentCoroutineContext().minusKey(Job).minusKey(RuntimeEventContext)
        val deferred = synchronized(lock) {
            if (!accepting) return unavailable()
            checkCapabilities(required)?.let { return it }
            scope.async(callerContext, start = start) { capture { operation() } }
        }
        return try {
            deferred.await()
        } finally {
            if (!deferred.isCompleted) withContext(NonCancellable) { deferred.cancelAndJoin() }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Worker factories and execution can throw application exceptions.
    private suspend fun execute(request: BackendExecutionRequest): WorkerResult {
        val result = asyncCall(emptySet()) {
            val execution = try {
                executeWorker(request)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                WorkerExecution(WorkerResult.Failure(cause.message ?: "Worker execution failed"), 0L)
            }

            // Workers can return a result even after their coroutine has been cancelled.
            currentCoroutineContext().ensureActive()
            val outcome = execution.outcome
            val completion = when (outcome) {
                is WorkerResult.Success -> TaskCompletionEvent(
                    request.workerKey, true, outcome.message.orEmpty(), outcome.data
                )
                is WorkerResult.Failure -> if (outcome.shouldRetry) null else TaskCompletionEvent(
                    request.workerKey, false, outcome.message
                )
                is WorkerResult.Retry -> null
            }
            completion?.let { TaskEventManager.emit(it) }
            notifyOutcome(request, outcome, execution.durationMs, execution.workerStarted)
            BackendResult.Success(outcome)
        }
        return when (result) {
            is BackendResult.Success -> result.value
            is BackendResult.Failure -> WorkerResult.Failure(result.cause.message ?: "Worker execution failed")
            else -> WorkerResult.Failure("Runtime is closed or not ready")
        }
    }

    /**
     * Runtime-owned telemetry for the worker lifecycle.
     *
     * The mapping is the same for every backend, because the runtime owns worker resolution
     * and execution:
     * - success: `onTaskCompleted(success = true)`;
     * - terminal failure: `onTaskCompleted(success = false)` **and** `onTaskFailed`;
     * - retry (explicit or legacy flag): `onTaskFailed` only — the run is not terminal;
     * - cancellation: no event, the run was not completed by the worker.
     *
     * Chain-level events stay backend-specific: only the backend that owns the chain engine
     * knows when a chain completed, failed or was skipped.
     */
    private fun notifyStarted(request: BackendExecutionRequest, startedAtMs: Long) {
        val hook = telemetry ?: return
        emitTelemetry("onTaskStarted") {
            hook.onTaskStarted(
                TelemetryHook.TaskStartedEvent(
                    taskName = request.workerKey,
                    platform = backendDescriptor.id.value,
                    startedAtMs = startedAtMs
                )
            )
        }
    }

    /**
     * Runs a telemetry callback, keeping a broken hook from breaking the worker.
     *
     * A hook that throws and a logger that throws while reporting the broken hook are both
     * contained: neither may fail the worker that the telemetry describes. Every exception
     * of the synchronous callback is a telemetry error, including a [CancellationException]:
     * a callback must never cancel the worker it observes. The real cancellation of a
     * worker or of the runtime is handled by the execution and the lifecycle, not here.
     */
    @Suppress("TooGenericExceptionCaught") // A hook may throw anything.
    private inline fun emitTelemetry(event: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: Throwable) {
            runCatching {
                backendLogger.log(Logger.Level.WARN, "KmpWorkManager", "Telemetry $event failed", cause)
            }
        }
    }

    private fun notifyOutcome(
        request: BackendExecutionRequest,
        outcome: WorkerResult,
        durationMs: Long,
        workerStarted: Boolean
    ) {
        val hook = telemetry ?: return
        val platform = backendDescriptor.id.value
        val retryCount = request.attempt
        when (outcome) {
            is WorkerResult.Success -> emitTelemetry("onTaskCompleted") {
                hook.onTaskCompleted(
                    TelemetryHook.TaskCompletedEvent(
                        taskName = request.workerKey,
                        platform = platform,
                        success = true,
                        durationMs = durationMs
                    )
                )
            }

            is WorkerResult.Failure -> {
                // A completion event means that a worker really ran. A worker that could
                // not be created or resolved never started, so only the failure is reported.
                if (!outcome.shouldRetry && workerStarted) {
                    emitTelemetry("onTaskCompleted") {
                        hook.onTaskCompleted(
                            TelemetryHook.TaskCompletedEvent(
                                taskName = request.workerKey,
                                platform = platform,
                                success = false,
                                durationMs = durationMs,
                                errorMessage = outcome.message
                            )
                        )
                    }
                }
                emitTelemetry("onTaskFailed") {
                    hook.onTaskFailed(
                        TelemetryHook.TaskFailedEvent(
                            taskName = request.workerKey,
                            platform = platform,
                            error = outcome.message,
                            durationMs = durationMs,
                            retryCount = retryCount
                        )
                    )
                }
            }

            is WorkerResult.Retry -> emitTelemetry("onTaskFailed") {
                hook.onTaskFailed(
                    TelemetryHook.TaskFailedEvent(
                        taskName = request.workerKey,
                        platform = platform,
                        error = outcome.reason,
                        durationMs = durationMs,
                        retryCount = retryCount
                    )
                )
            }
        }
    }

    // ThrowsCount: the third throw is the rethrow of a real cancellation.
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // Worker code may throw anything.
    private suspend fun executeWorker(request: BackendExecutionRequest): WorkerExecution {
        val worker = try {
            workerFactory.createWorker(request.workerKey)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            // The worker was never created: the worker lifecycle did not start, so the
            // failure is reported without a completion event.
            return WorkerExecution(
                WorkerResult.Failure(cause.message ?: "Worker execution failed"),
                0L,
                workerStarted = false
            )
        } ?: return WorkerExecution(
            WorkerResult.Failure("Worker not registered: ${request.workerKey}"),
            0L,
            workerStarted = false
        )
        val executionJob = currentCoroutineContext()[Job]
        val cleanup: Result<Unit>
        var durationMs = 0L
        val outcome: WorkerResult
        try {
            outcome = try {
                // The environment is prepared before the measurement starts: preparing the
                // worker is not part of the worker run.
                val environment = WorkerEnvironment(
                    progressListener = object : ProgressListener {
                        override fun onProgressUpdate(progress: WorkerProgress) {
                            if (executionJob?.isActive == true) {
                                val event = TaskProgressEvent(request.taskId, request.workerKey, progress)
                                this@RuntimeImpl.progress.tryEmit(event)
                                request.progressListener?.onProgressUpdate(progress)
                            }
                        }
                    },
                    isCancelled = { executionJob?.isCancelled == true }
                )
                // The worker exists from now on: report the start of the run. The start hook
                // is not part of the measured run either, so the measurement starts after it.
                notifyStarted(request, RuntimeClock.epochMillis())
                // The duration is measured with a monotonic source and covers doWork() only:
                // creating and closing the worker, and the telemetry callbacks, are not part
                // of the worker run.
                val startMark = RuntimeClock.markNow()
                try {
                    worker.doWork(request.inputJson, environment)
                } finally {
                    durationMs = RuntimeClock.elapsedMillis(startMark)
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                // Only an application error of the worker becomes a worker failure. A fatal
                // error (an Error, an AssertionError) is not an ordinary failure of the
                // worker: it reaches the caller unchanged.
                WorkerResult.Failure(cause.message ?: "Worker execution failed")
            }
        } finally {
            cleanup = runCatching { worker.close() }
        }

        cleanup.exceptionOrNull()?.let { cause ->
            // A real cancellation and a fatal error are not a worker failure: they are
            // propagated as they are.
            if (cause is CancellationException || cause !is Exception) {
                throw cause
            }
            if (outcome is WorkerResult.Success) {
                // The worker ran successfully, but its cleanup failed: the run is a failure,
                // and it keeps the duration that was measured for doWork(). The cleanup is
                // not part of the measurement, but the failure must not throw the measured
                // duration away.
                runCatching {
                    backendLogger.log(
                        Logger.Level.WARN, "KmpWorkManager", "Worker '${request.workerKey}' close failed", cause
                    )
                }
                return WorkerExecution(
                    WorkerResult.Failure(cause.message ?: "Worker execution failed"),
                    durationMs,
                    workerStarted = true
                )
            }
            // An already failed or retryable execution keeps its outcome even if cleanup fails.
            runCatching {
                backendLogger.log(
                    Logger.Level.WARN, "KmpWorkManager", "Worker '${request.workerKey}' close failed", cause
                )
            }
        }
        return WorkerExecution(outcome, durationMs)
    }

    override suspend fun syncEvents(eventStore: EventStore): Int = asyncCall(emptySet()) {
        BackendResult.Success(EventSyncManager.syncEventsTo(eventStore, events.completion, backendLogger))
    }.valueOrThrow()

    /**
     * Closes the runtime: stops admission, cancels and joins the runtime-owned work, then
     * closes the backend exactly once.
     *
     * Close policy (see the platform-backend ADR):
     * - At-most-once: [PlatformBackend.close] is invoked a single time per runtime. It is
     *   not retried after a failure, because the SPI does not require backends to be
     *   re-entrant. Backends must therefore release every independently releasable resource
     *   even when one cleanup step fails.
     * - Deterministic failure: the first failure is reported to the caller and remembered, so
     *   a later [close] rethrows the same failure instead of silently reporting success.
     *   Concurrent callers observe the same outcome.
     * - The backend close is always attempted: a failing cancellation or join cleanup does
     *   not skip `backend.close()`. The join failure stays the primary cause and the backend
     *   failure is attached as a suppressed exception.
     * - No new work is admitted from the moment close starts.
     * - Caller-owned resources (an event store, a caller-owned scope) are never closed here.
     */
    @Suppress("TooGenericExceptionCaught") // Cleanup must run even when a step fails.
    override suspend fun close() = withContext(NonCancellable) {
        closeMutex.withLock {
            closeFailure?.let { throw it }
            if (closed) return@withLock
            synchronized(lock) { accepting = false }
            var failure: Throwable? = null
            // The backend is closed *before* the runtime's job is cancelled. A closed
            // backend completes the waiters of its executions with a terminal outcome, and
            // a waiter that is cancelled together with the runtime's job would never learn
            // how the execution ended - it would only see a cancellation.
            val backendFailure = closeBackendOnce()
            if (backendFailure != null) {
                failure = backendFailure
            }
            try {
                job.cancelAndJoin()
            } catch (cause: Throwable) {
                if (failure == null) failure = cause else failure.addSuppressed(cause)
            }
            closed = true
            cleanupScope.cancel()
            val error = failure
            if (error == null) {
                releaseOwnership()
            } else {
                closeFailure = error
                throw error
            }
        }
    }

    /**
     * Releases the ownership of the backend instance, at most once per runtime.
     *
     * The flag matters: a rollback of a failed start and a later close of the same runtime
     * both release, and a second release would take the claim away from the runtime that
     * claimed the instance in the meantime.
     */
    private fun releaseOwnership() {
        if (ownershipReleased.compareAndSet(false, true)) {
            BackendOwnership.release(backend)
        }
    }

    /**
     * Closes the backend exactly once and returns its failure, if any.
     *
     * The first caller performs the close; every later caller — including the rollback of a
     * failed start and a concurrent close — awaits the very same result. A failing close is
     * never retried: the SPI does not require a backend to be re-entrant.
     */
    @Suppress("TooGenericExceptionCaught") // A backend cleanup may fail with any exception.
    private suspend fun closeBackendOnce(): Throwable? {
        if (backendCloseStarted.compareAndSet(false, true)) {
            val failure = try {
                backend.close()
                null
            } catch (cause: Throwable) {
                cause
            }
            backendCloseResult.complete(failure)
        }
        return backendCloseResult.await()
    }

    override fun stopAccepting() {
        synchronized(lock) { accepting = false }
        job.cancel()
    }

    @Suppress("TooGenericExceptionCaught") // Close the observer channel with the original backend error.
    override fun observe(source: Flow<TaskState>): Flow<TaskState> = channelFlow {
        val observer = synchronized(lock) {
            if (!accepting) throw BackendRejectedException(RejectionReason.BACKEND_NOT_READY)
            scope.launch {
                try {
                    source.collect { send(it) }
                    channel.close()
                } catch (cause: Throwable) {
                    channel.close(cause)
                }
            }
        }
        observer.invokeOnCompletion { channel.close(it) }
        awaitClose { observer.cancel() }
    }

    @Suppress("TooManyFunctions") // One checked implementation per SPI operation.
    private inner class CheckedOperations : BackendOperations {
        override suspend fun enqueue(request: BackendTaskRequest) = asyncCall(request.requiredCapabilities()) {
            validateRequest(request.id, request.workerKey, request.tags)?.let { return@asyncCall it }
            request.expiredDeadline()?.let { return@asyncCall it }
            request.unsupportedCombination()?.let { return@asyncCall it }
            backend.enqueue(request)
        }

        override suspend fun enqueueChain(request: BackendChainRequest): BackendResult<ScheduleReceipt> {
            val policyRejection = validateChainPolicy(request.policy)
            val required = if (policyRejection == null) request.requiredCapabilities() else emptySet()
            return asyncCall(required) {
                policyRejection ?: validateChainRequest(request) ?: backend.enqueueChain(request)
            }
        }

        override fun cancel(id: String) = syncCall(setOf(BackendCapability.TASK_CANCELLATION)) { backend.cancel(id) }
        override fun cancelAll() = syncCall(setOf(BackendCapability.ALL_TASK_CANCELLATION)) { backend.cancelAll() }
        override fun cancelByTag(tag: String) = syncCall(setOf(BackendCapability.TAG_CANCELLATION)) {
            backend.cancelByTag(tag)
        }
        override fun cancelByWorkerKey(workerKey: String) =
            syncCall(setOf(BackendCapability.WORKER_TYPE_CANCELLATION)) { backend.cancelByWorkerKey(workerKey) }
        override fun observeTaskState(id: String): BackendResult<Flow<TaskState>> =
            syncCall(setOf(BackendCapability.TASK_STATE_OBSERVATION)) {
                when (val result = backend.observeTaskState(id)) {
                    is BackendResult.Success -> BackendResult.Success(observe(result.value))
                    is BackendResult.Unsupported -> result
                    is BackendResult.Failure -> result
                    is BackendResult.Rejected -> result
                }
            }
        override suspend fun queryTasks(query: BackendTaskQuery) = asyncCall(setOf(BackendCapability.TASK_QUERY)) {
            backend.queryTasks(query)
        }
        override suspend fun getExecutionHistory(limit: Int) = asyncCall(setOf(BackendCapability.EXECUTION_HISTORY)) {
            if (limit < 0) BackendResult.Rejected(RejectionReason.INVALID_REQUEST)
            else backend.getExecutionHistory(limit)
        }
        override suspend fun clearExecutionHistory() = asyncCall(setOf(BackendCapability.EXECUTION_HISTORY)) {
            backend.clearExecutionHistory()
        }
        override fun flushPendingProgress() = syncCall(setOf(BackendCapability.CHAIN_PROGRESS)) {
            backend.flushPendingProgress()
        }

        override suspend fun runNow(request: BackendRunNowRequest) =
            asyncCall(setOf(BackendCapability.IMMEDIATE_EXECUTION)) {
                if (request.id.isBlank()) {
                    BackendResult.Rejected(RejectionReason.INVALID_REQUEST, "The task id must not be blank")
                } else {
                    backend.runNow(request)
                }
            }

        override suspend fun awaitExecution(executionId: ExecutionId) =
            // The observation starts undispatched: a caller that awaits an execution has to
            // be subscribed to it *now*, not one dispatch later - a backend that is closed
            // in between would answer "unknown" for an execution it knows.
            asyncCall(setOf(BackendCapability.EXECUTION_OUTCOME_OBSERVATION), start = CoroutineStart.UNDISPATCHED) {
                backend.awaitExecution(executionId)
            }
    }

    override suspend fun <T> dispatch(action: suspend () -> T): T =
        asyncCall(emptySet()) { BackendResult.Success(action()) }.valueOrThrow()

    override fun <T> dispatchSync(action: () -> T): T =
        syncCall(emptySet()) { BackendResult.Success(action()) }.valueOrThrow()

}

/**
 * The result of one worker run.
 *
 * The duration is the measured duration of the doWork() call alone, in milliseconds.
 *
 * @param workerStarted whether the worker lifecycle really started. A worker that could
 *   not be created or resolved never started: its failure is reported as a failure only,
 *   without a completion event.
 */
internal class WorkerExecution(
    val outcome: WorkerResult,
    val durationMs: Long,
    val workerStarted: Boolean = true
)

@Suppress("TooGenericExceptionCaught") // Convert exceptions from arbitrary backend implementations.
@InternalKmpWorkManagerApi
inline fun <T> capture(operation: () -> BackendResult<T>): BackendResult<T> = try {
    operation()
} catch (cause: CancellationException) {
    throw cause
} catch (cause: Exception) {
    BackendResult.Failure(cause)
}

@InternalKmpWorkManagerApi
fun validateRequest(id: String, workerKey: String, tags: Set<String>): BackendResult.Rejected? = try {
    require(id.isNotBlank() && workerKey.isNotBlank()) { "Task id and worker key must not be blank" }
    tags.forEach(::validateTaskTag)
    null
} catch (cause: IllegalArgumentException) {
    BackendResult.Rejected(RejectionReason.INVALID_REQUEST, cause.message)
}

@InternalKmpWorkManagerApi
fun <T> BackendResult<T>.valueOrThrow(): T = when (this) {
    is BackendResult.Success -> value
    is BackendResult.Unsupported -> throw UnsupportedBackendCapabilityException(capability, message)
    is BackendResult.Rejected -> throw BackendRejectedException(reason, message)
    is BackendResult.Failure -> throw cause
}
