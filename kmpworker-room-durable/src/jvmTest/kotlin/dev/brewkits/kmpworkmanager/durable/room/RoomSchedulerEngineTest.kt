package dev.brewkits.kmpworkmanager.durable.room

import androidx.room3.RoomDatabase
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.durable.room.testing.TestNote
import dev.brewkits.kmpworkmanager.durable.room.testing.TestDatabase
import dev.brewkits.kmpworkmanager.durable.room.testing.openTestDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic engine-level invariants (issue #87 / #88).
 *
 * Every scenario uses an injected clock and explicit synchronization; no assertion depends on
 * an arbitrary sleep. The engine runs without its polling dispatcher here, so every claim and
 * transition is driven exactly.
 */
class RoomSchedulerEngineTest {

    private class Fixture(
        val db: TestDatabase,
        val clock: MutableClock,
        val hooks: EngineHooks = EngineHooks(),
        ownerId: String = "owner-1",
        val engine: RoomSchedulerEngine = RoomSchedulerEngine(
            db = db,
            clock = clock,
            ownerId = ownerId,
            leaseDurationMs = 1_000L,
            ownerLeaseDurationMs = 2_000L,
            hooks = hooks
        )
    )

    private fun withEngine(
        name: String = "engine",
        startAt: Long = 1_000_000L,
        block: suspend (Fixture) -> Unit
    ) {
        val db = openTestDatabase(name, BundledSQLiteDriver())
        val clock = MutableClock(startAt)
        val fixture = Fixture(db, clock)
        return try {
            runBlockingCompat {
                fixture.engine.initializeSchema(SchedulerSchema.LEGACY_SCHEDULER_TABLE, clock.now)
                fixture.engine.acquireOwner(clock.now)
                block(fixture)
            }
        } finally {
            fixture.engine.close()
            db.close()
        }
    }

    private suspend fun register(
        fixture: Fixture,
        id: String,
        dueAt: Long = fixture.clock.now,
        policy: ExistingPolicy = ExistingPolicy.REPLACE,
        workerKey: String = "worker",
        isIdempotent: Boolean = true,
        inputJson: String? = null
    ): RegistrationResult {
        val payload = DurableWorkPayload(
            workId = id,
            workerKey = workerKey,
            inputJson = inputJson,
            isIdempotent = isIdempotent,
            trigger = DurableTrigger.OneTime((dueAt - fixture.clock.now).coerceAtLeast(0)),
            createdAtEpochMillis = fixture.clock.now,
            updatedAtEpochMillis = fixture.clock.now
        )
        return fixture.engine.register(
            payload = payload,
            payloadJson = DurablePayloadCodec.encode(payload),
            dueAtMs = dueAt,
            policy = policy,
            now = fixture.clock.now
        )
    }

    @Test
    fun `a registration is one transaction and a failure before metadata leaves nothing`() = withEngine {
        val fixture = it
        fixture.hooks.afterRegistrationTaskWrite = { throw IllegalStateException("injected failure") }

        assertFailsWith<IllegalStateException> {
            register(fixture, "atomic")
        }

        assertNull(runBlockingCompat { fixture.engine.taskRow("atomic") }, "the scheduler row must roll back")
        assertNull(runBlockingCompat { fixture.engine.metaRow("atomic") }, "the metadata must roll back")
    }

    @Test
    fun `UPDATE rolls back the scheduler payload when metadata write fails`() = withEngine {
        val fixture = it
        register(
            fixture, "update-atomic",
            dueAt = fixture.clock.now + 60_000,
            workerKey = "worker-old",
            inputJson = """{"v":1}"""
        )
        val beforeTask = assertNotNull(runBlockingCompat { fixture.engine.taskRow("update-atomic") })
        val beforeMeta = assertNotNull(runBlockingCompat { fixture.engine.metaRow("update-atomic") })
        fixture.hooks.afterRegistrationTaskWrite = { throw IllegalStateException("injected metadata failure") }

        val payload = DurableWorkPayload(
            workId = "update-atomic",
            workerKey = "worker-new",
            inputJson = """{"v":2}""",
            isIdempotent = false,
            trigger = DurableTrigger.OneTime(120_000),
            createdAtEpochMillis = fixture.clock.now,
            updatedAtEpochMillis = fixture.clock.now
        )
        assertFailsWith<IllegalStateException> {
            fixture.engine.register(
                payload = payload,
                payloadJson = DurablePayloadCodec.encode(payload),
                dueAtMs = fixture.clock.now + 120_000,
                policy = ExistingPolicy.UPDATE,
                now = fixture.clock.now
            )
        }

        assertEquals(
            beforeTask,
            assertNotNull(runBlockingCompat { fixture.engine.taskRow("update-atomic") }),
            "the scheduler payload change must roll back"
        )
        assertEquals(
            beforeMeta,
            assertNotNull(runBlockingCompat { fixture.engine.metaRow("update-atomic") }),
            "the metadata change must roll back"
        )
    }

    @Test
    fun `a registration commits the scheduler row and metadata together`() = withEngine {
        val fixture = it
        val result = register(fixture, "committed", inputJson = """{"v":1}""")
        assertIs<RegistrationResult.Success>(result)
        val task = assertNotNull(runBlockingCompat { fixture.engine.taskRow("committed") })
        val meta = assertNotNull(runBlockingCompat { fixture.engine.metaRow("committed") })
        assertEquals(SchedulerTaskStatus.PENDING, task.status)
        assertEquals(DurableWorkState.ENQUEUED, meta.state)
        assertEquals("""{"v":1}""", DurablePayloadCodec.decode(task.payloadJson).inputJson)
    }

    @Test
    fun `KEEP REPLACE and UPDATE follow the existing-work policy`() = withEngine {
        val fixture = it
        val t0 = fixture.clock.now
        register(fixture, "work", dueAt = t0 + 60_000, inputJson = """{"v":1}""")
        val before = assertNotNull(runBlockingCompat { fixture.engine.taskRow("work") })

        // KEEP keeps payload and schedule.
        val kept = register(fixture, "work", dueAt = t0 + 120_000, policy = ExistingPolicy.KEEP, inputJson = """{"v":2}""")
        assertIs<RegistrationResult.Success>(kept)
        assertEquals(RegistrationOutcome.KEPT, kept.outcome)
        assertEquals(before.version, assertNotNull(runBlockingCompat { fixture.engine.taskRow("work") }).version)

        // UPDATE keeps schedule, changes payload.
        val updated = register(fixture, "work", dueAt = t0 + 120_000, policy = ExistingPolicy.UPDATE, inputJson = """{"v":3}""")
        assertIs<RegistrationResult.Success>(updated)
        assertEquals(RegistrationOutcome.UPDATED, updated.outcome)
        val afterUpdate = assertNotNull(runBlockingCompat { fixture.engine.taskRow("work") })
        assertEquals(before.dueAtMs, afterUpdate.dueAtMs, "UPDATE moved the schedule")
        assertEquals("""{"v":3}""", DurablePayloadCodec.decode(afterUpdate.payloadJson).inputJson)

        // REPLACE replaces payload and schedule.
        val replaced = register(fixture, "work", dueAt = t0 + 90_000, policy = ExistingPolicy.REPLACE, inputJson = """{"v":4}""")
        assertIs<RegistrationResult.Success>(replaced)
        assertEquals(RegistrationOutcome.REPLACED, replaced.outcome)
        val afterReplace = assertNotNull(runBlockingCompat { fixture.engine.taskRow("work") })
        assertEquals(t0 + 90_000, afterReplace.dueAtMs)
        assertEquals("""{"v":4}""", DurablePayloadCodec.decode(afterReplace.payloadJson).inputJson)
    }

    @Test
    fun `UPDATE of a missing registration is rejected and may not change the trigger kind`() = withEngine {
        val fixture = it
        val missing = register(fixture, "missing", policy = ExistingPolicy.UPDATE)
        assertIs<RegistrationResult.Rejected>(missing)
        assertEquals(dev.brewkits.kmpworkmanager.backend.RejectionReason.UNKNOWN_TASK, missing.reason)

        register(fixture, "periodic", dueAt = fixture.clock.now + 100_000)
        val payload = DurableWorkPayload(
            workId = "periodic",
            workerKey = "worker",
            trigger = DurableTrigger.Periodic(900_000L, initialDelayMs = 100_000),
            createdAtEpochMillis = fixture.clock.now,
            updatedAtEpochMillis = fixture.clock.now
        )
        val result = fixture.engine.register(
            payload, DurablePayloadCodec.encode(payload), fixture.clock.now + 100_000,
            ExistingPolicy.UPDATE, fixture.clock.now
        )
        assertIs<RegistrationResult.Rejected>(result)
    }

    @Test
    fun `concurrent claims of one due row have exactly one winner`() = withEngine {
        val fixture = it
        register(fixture, "race")
        val results = runBlockingCompat {
            coroutineScope {
                (1..8).map { async { fixture.engine.claimNext(fixture.clock.now, 1_000L) } }.awaitAll()
            }
        }
        val winners = results.filter { it.claim != null }
        assertEquals(1, winners.size, "exactly one claimant must win: ${results.map { it.claim?.workId }}")
        val claim = winners.single().claim!!
        val row = assertNotNull(runBlockingCompat { fixture.engine.taskRow("race") })
        assertEquals(SchedulerTaskStatus.CLAIMED, row.status)
        assertEquals(claim.version, row.version)
        val executions = runBlockingCompat { fixture.engine.executions(10) }.filter { it.workId == "race" }
        assertEquals(1, executions.size, "only the winner creates an execution record")
    }

    @Test
    fun `a stale claim cannot heartbeat or mutate a recovered row`() = withEngine {
        val fixture = it
        register(fixture, "stale")
        val clock = fixture.clock
        val first = assertNotNull(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.claim)

        // The lease expires and a new owner recovers the row.
        clock.advance(2_500L)
        val second = RoomSchedulerEngine(
            db = fixture.db,
            clock = clock,
            ownerId = "owner-2",
            leaseDurationMs = 1_000L,
            ownerLeaseDurationMs = 2_000L
        )
        runBlockingCompat {
            second.acquireOwner(clock.now)
            val expired = second.expiredClaims(clock.now)
            assertEquals(listOf("stale"), expired.map {
                (it as ExpiredClaim.Decoded).claim.workId
            })
            val recovered = second.withClaim(first, clock.now) {
                updateMeta(
                    state = DurableWorkState.ENQUEUED,
                    attempt = 1,
                    finishedAt = clock.now,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null
                )
                rescheduleTask(SchedulerNext.Schedule(clock.now))
                finishExecution(ExecutionDbStatus.FAILED, "interrupted", null, clock.now)
            }
            assertIs<FencedResult.Applied<*>>(recovered)

            // The stale owner is fenced out of every mutation.
            assertTrue(!fixture.engine.heartbeat(first, clock.now, 1_000L), "a stale owner heartbeat must be refused")
            assertFailsWith<OwnershipLostException> {
                fixture.engine.withClaim(first, clock.now) {
                    updateMeta(state = DurableWorkState.SUCCEEDED, now = clock.now)
                }
            }
        }
        val meta = assertNotNull(runBlockingCompat { fixture.engine.metaRow("stale") })
        assertEquals(DurableWorkState.ENQUEUED, meta.state)
        assertEquals(1, meta.attempt)
    }

    @Test
    fun `a claim holds no Room connection or transaction while the worker runs`() = withEngine {
        val fixture = it
        register(fixture, "detached")
        val claim = assertNotNull(runBlockingCompat { fixture.engine.claimNext(fixture.clock.now, 1_000L) }.claim)

        val inTransaction = runBlockingCompat {
            fixture.db.useWriterConnection { it.inTransaction() }
        }
        assertTrue(!inTransaction, "a detached claim must not keep a transaction open")

        // Another write on the same database succeeds while the claim is detached.
        runBlockingCompat {
            fixture.db.noteDao().put(TestNote("note", "concurrent"))
            assertEquals("concurrent", fixture.db.noteDao().find("note")?.body)
        }
        assertNotNull(claim)
    }

    @Test
    fun `a claim honors the metadata gate`() = withEngine {
        val fixture = it
        register(fixture, "no-meta")
        val now = fixture.clock.now
        runBlockingCompat {
            fixture.engine.writeTransaction(now) { connection ->
                SchedulerStore.deleteMeta(connection, "no-meta")
            }
        }
        val claim = runBlockingCompat { fixture.engine.claimNext(now, 1_000L) }.claim
        assertNull(claim, "a row without metadata must never be claimed")
        assertEquals(SchedulerTaskStatus.PENDING, assertNotNull(runBlockingCompat { fixture.engine.taskRow("no-meta") }).status)
    }

    @Test
    fun `a heartbeat extends the lease and an expired lease is recovered`() = withEngine {
        val fixture = it
        val clock = fixture.clock
        register(fixture, "lease")
        val claim = assertNotNull(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.claim)
        clock.advance(600L)
        assertTrue(runBlockingCompat { fixture.engine.heartbeat(claim, clock.now, 1_000L) })

        // The lease now runs until claimedAt + 600 + 1000 = 1_600.
        clock.advance(900L)
        assertTrue(runBlockingCompat { fixture.engine.expiredClaims(clock.now) }.isEmpty())
        clock.advance(101L)
        assertEquals(1, runBlockingCompat { fixture.engine.expiredClaims(clock.now) }.size)
    }

    @Test
    fun `an absolute retry deadline is persisted and never made eligible early`() = withEngine {
        val fixture = it
        val clock = fixture.clock
        register(fixture, "retry")
        val claim = assertNotNull(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.claim)
        val retryDue = clock.now + 5_000L
        runBlockingCompat {
            fixture.engine.withClaim(claim, clock.now) {
                updateMeta(
                    state = DurableWorkState.ENQUEUED,
                    attempt = 1,
                    error = "transient",
                    nextAttemptAt = retryDue,
                    finishedAt = clock.now,
                    currentExecutionId = null,
                    setCurrentExecutionId = true,
                    currentIsFollowUp = false,
                    setRunningStepIndex = true,
                    runningStepIndex = null
                )
                rescheduleTask(SchedulerNext.Schedule(retryDue, lastError = "transient"))
            }
        }
        clock.now = retryDue - 1
        runBlockingCompat { fixture.engine.renewOwner(clock.now) }
        assertNull(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.claim)
        assertTrue(runBlockingCompat { fixture.engine.expiredClaims(clock.now) }.isEmpty())
        val meta = assertNotNull(runBlockingCompat { fixture.engine.metaRow("retry") })
        assertEquals(retryDue, meta.nextAttemptAt)
        assertEquals(1, meta.attempt)

        clock.now = retryDue
        assertNotNull(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.claim)
    }

    @Test
    fun `cancellation before claim writes intent and removes the row while a running item is rejected`() = withEngine {
        val fixture = it
        register(fixture, "cancel-pending")
        val cancelled = runBlockingCompat { fixture.engine.cancel("cancel-pending", fixture.clock.now) }
        assertEquals(CancelOutcome.Cancelled, cancelled)
        assertNull(runBlockingCompat { fixture.engine.taskRow("cancel-pending") })
        assertEquals(
            DurableWorkState.CANCELLED,
            assertNotNull(runBlockingCompat { fixture.engine.metaRow("cancel-pending") }).state
        )
        // Idempotent repeat.
        assertEquals(CancelOutcome.Cancelled, runBlockingCompat { fixture.engine.cancel("cancel-pending", fixture.clock.now) })

        register(fixture, "cancel-running")
        assertNotNull(runBlockingCompat { fixture.engine.claimNext(fixture.clock.now, 1_000L) }.claim)
        assertEquals(CancelOutcome.CurrentlyExecuting, runBlockingCompat { fixture.engine.cancel("cancel-running", fixture.clock.now) })
        assertEquals(
            SchedulerTaskStatus.CLAIMED,
            assertNotNull(runBlockingCompat { fixture.engine.taskRow("cancel-running") }).status
        )
    }

    @Test
    fun `a cancel and a claim of the same pending row serialize to one explicit outcome`() = withEngine {
        val fixture = it
        repeat(10) { round ->
            val id = "race-$round"
            register(fixture, id)
            val result = runBlockingCompat {
                coroutineScope {
                    val claim = async { fixture.engine.claimNext(fixture.clock.now, 1_000L) }
                    val cancel = async { fixture.engine.cancel(id, fixture.clock.now) }
                    claim.await() to cancel.await()
                }
            }
            val claim = result.first.claim
            val cancel = result.second
            if (cancel == CancelOutcome.CurrentlyExecuting) {
                assertNotNull(claim, "only a claimant that owns the row may refuse cancellation")
                assertEquals(id, claim.workId)
            } else {
                assertEquals(CancelOutcome.Cancelled, cancel)
                assertNull(claim, "a cancelled row must not be claimable")
            }
        }
    }

    @Test
    fun `a second owner is refused until the owner lease expires`() = withEngine {
        val fixture = it
        val clock = fixture.clock
        val second = RoomSchedulerEngine(
            db = fixture.db,
            clock = clock,
            ownerId = "owner-2",
            leaseDurationMs = 1_000L,
            ownerLeaseDurationMs = 2_000L
        )
        val refusal = assertFailsWith<DurableOwnershipException> {
            runBlockingCompat { second.acquireOwner(clock.now) }
        }
        assertEquals("owner-1", refusal.ownerId)

        clock.advance(2_001L)
        runBlockingCompat { second.acquireOwner(clock.now) }
        assertTrue(!runBlockingCompat { fixture.engine.isCurrentOwner(clock.now) })
        assertTrue(runBlockingCompat { fixture.engine.claimNext(clock.now, 1_000L) }.ownershipLost)

        // A clean release lets the first owner take over again immediately.
        runBlockingCompat { second.releaseOwner() }
        runBlockingCompat { fixture.engine.acquireOwner(clock.now) }
    }

    @Test
    fun `an undecodable row is quarantined and never claimed`() = withEngine {
        val fixture = it
        val now = fixture.clock.now
        runBlockingCompat {
            fixture.engine.writeTransaction(now) { connection ->
                connection.updateCount(
                    """
                    INSERT INTO ${SchedulerSchema.TASK_TABLE}
                        (work_id, payload_json, due_at_ms, status, claim_owner, lease_expires_at_ms,
                         version, created_at_ms, updated_at_ms, last_error)
                    VALUES ('corrupt', '{not-json', ?, 'PENDING', NULL, NULL, 1, ?, ?, NULL)
                    """.trimIndent(),
                    now, now, now
                )
                SchedulerStore.upsertMetadata(
                    connection,
                    DurableWorkPayload(
                        workId = "corrupt",
                        workerKey = "worker",
                        trigger = DurableTrigger.OneTime(0),
                        createdAtEpochMillis = now,
                        updatedAtEpochMillis = now
                    ),
                    DurableWorkState.ENQUEUED
                )
            }
        }
        val claim = runBlockingCompat { fixture.engine.claimNext(now, 1_000L) }.claim
        assertNull(claim)
        val quarantined = runBlockingCompat {
            fixture.engine.read { SchedulerStore.quarantined(it) }
        }
        assertEquals(1, quarantined.size)
        assertEquals("corrupt", quarantined.single().workId)
        assertTrue(quarantined.single().payloadBytes.isNotEmpty())
        assertEquals(DurableWorkState.UNRESOLVED, assertNotNull(runBlockingCompat { fixture.engine.metaRow("corrupt") }).state)
        assertNull(runBlockingCompat { fixture.engine.taskRow("corrupt") })
    }

    @Test
    fun `the execution ledger records the outcome that awaitExecution reports`() = withEngine {
        val fixture = it
        register(fixture, "ledger")
        val claim = assertNotNull(runBlockingCompat { fixture.engine.claimNext(fixture.clock.now, 1_000L) }.claim)
        runBlockingCompat {
            fixture.engine.withClaim(claim, fixture.clock.now) {
                finishExecution(ExecutionDbStatus.SUCCEEDED, "ok", """{"answer":42}""", fixture.clock.now)
                deleteTask()
                updateMeta(state = DurableWorkState.SUCCEEDED, finishedAt = fixture.clock.now, terminal = true, now = fixture.clock.now)
            }
        }
        val execution = assertNotNull(runBlockingCompat { fixture.engine.executionRow(claim.executionId) })
        assertEquals(ExecutionDbStatus.SUCCEEDED, execution.status)
        assertEquals("ok", execution.message)
        assertEquals("""{"answer":42}""", execution.outputJson)
    }
}
