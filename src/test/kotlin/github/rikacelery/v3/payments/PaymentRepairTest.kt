package github.rikacelery.v3.payments

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import kotlin.test.*

class PaymentRepairTest {
    @TempDir lateinit var dir: File
    private var now = 1_800_000_000_000L
    private val platform = PlatformId("xhamsterlive")
    private val account = AccountRef(platform, "a")
    private val bus = EventBus()

    private fun ledger(name: String, cap: Long = 0) = PaymentLedger(File(dir, name), cap)
    private fun coordinator(name: String, cap: Long = 0, l: PaymentLedger = ledger(name, cap)) = PaymentCoordinator(l, bus) { now }
    private fun channel(id: Long = 1) = ChannelKey(platform, "model-$id")
    private fun room(id: Long = 1) = Room(id, ChannelRef(channel(id), "room-$id"), RoomSettings(accounts = setOf(account)), armed = true)
    private fun obs(id: Long = 1, state: LiveState = LiveState.LIVE) =
        BroadcastObservation(channel(id), state, Instant.ofEpochMilli(now), 7, EpisodeKey(channel(id), "occ-$id"), if (state == LiveState.LIVE) "groupShow" else null)
    private fun quote(id: Long = 1, action: PaidAction = PaidAction.GROUP_MINUTE, amount: Long = 20) =
        Quote("q-$id-$action-$amount", EpisodeKey(channel(id), "occ-$id"), action, account, amount,
            if (action == PaidAction.TICKET) BillingUnit.ONE_TIME else BillingUnit.PER_MINUTE, null, 1, 1)

    private suspend fun open(c: PaymentCoordinator, id: Long = 1, kind: String = "perMinute") {
        c.observe(room(id), obs(id), kind)
    }

    private class FakeExecutor(var balance: Long) : GrantExecutor, BalanceReader {
        val purchases = mutableListOf<PurchasePermit>()
        var next: (PurchasePermit) -> GrantResult = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_503") }
        override suspend fun tokens(account: AccountRef): Long = balance
        override suspend fun purchase(permit: PurchasePermit): GrantResult { purchases.add(permit); return next(permit) }
    }

    private class GateTwoPhase(var balance: Long) : TwoPhaseGrantExecutor, BalanceReader {
        var prepareGate: CompletableDeferred<Unit>? = null
        var sendGate: CompletableDeferred<Unit>? = null
        val prepareEntered = CompletableDeferred<Unit>()
        val sendEntered = CompletableDeferred<Unit>()
        var prepareCalls = 0
        var sendCalls = 0
        var prepareFailure: GrantResult? = null
        var sendResult: GrantResult? = null
        override suspend fun tokens(account: AccountRef): Long = balance
        override suspend fun preparePurchase(permit: PurchasePermit): PurchasePreparation {
            prepareCalls++
            prepareEntered.complete(Unit)
            prepareFailure?.let { return PurchasePreparation.Failed(it) }
            prepareGate?.await()
            return PurchasePreparation.Ready("prepared")
        }
        override suspend fun sendPurchase(permit: PurchasePermit, ready: PurchasePreparation.Ready): GrantResult {
            sendCalls++
            sendEntered.complete(Unit)
            sendGate?.await()
            return sendResult ?: GrantResult.Unknown(permit.operationId, "payment_unknown_timeout")
        }
        override suspend fun purchase(permit: PurchasePermit): GrantResult = error("two-phase only")
    }

    @Test
    fun `two-phase persists sentAt before wire rejects concurrent clear and turns cancellation into Unknown`() = runTest {
        val c = coordinator("two-phase.json")
        open(c)
        val executor = GateTwoPhase(100).apply { prepareGate = CompletableDeferred() }
        val job = async { c.purchase(room(), quote(), 1, 1, setOf(account), executor) }
        executor.prepareEntered.await()
        val pending = c.snapshot().operations.single()
        assertEquals("pending", pending.state)
        assertNull(pending.sentAt)
        assertEquals(20, pending.claimAmount)
        assertEquals(0, executor.prepareCalls + executor.sendCalls - 1, "only the pre-wire prepare ran")
        // Before sentAt is persisted this pending row is still provably unsent and can be cleared.
        val cleared = c.clear(pending.operationId, "not sent yet", "op")
        assertEquals("cleared", cleared["state"]?.let { it as kotlinx.serialization.json.JsonPrimitive }?.content)
        executor.prepareGate!!.complete(Unit)
        val released = assertIs<PurchaseOutcome.Waiting>(job.await())
        assertFalse(released.retry)
        assertEquals(0, executor.sendCalls, "a concurrently cleared operation must never reach the wire")
        val after = c.snapshot()
        assertEquals("cleared", after.operations.single().state)
        assertEquals(0, after.operations.single().claimAmount)
        assertEquals(0, after.operations.single().unsettledAmount)
        assertTrue(after.charges.isEmpty())
        assertNull(after.operations.single().sentAt)

        // Once sentAt is durable, clear is 409 and cancellation during the wire call finalizes Unknown.
        val c2 = coordinator("two-phase-send.json")
        open(c2)
        val executor2 = GateTwoPhase(100).apply { sendGate = CompletableDeferred() }
        val job2 = async { c2.purchase(room(), quote(), 1, 1, setOf(account), executor2) }
        executor2.sendEntered.await()
        val sending = c2.snapshot().operations.single()
        assertEquals("pending", sending.state)
        assertNotNull(sending.sentAt)
        assertEquals(20, sending.claimAmount)
        assertEquals(20, sending.unsettledAmount)
        val denied = assertFailsWith<PaymentAdminException> { c2.clear(sending.operationId, "cannot clear sent", "op") }
        assertEquals(409, denied.status)
        job2.cancelAndJoin()
        val unknown = c2.snapshot().operations.single()
        assertEquals("unknown", unknown.state)
        assertNotNull(unknown.sentAt)
        assertEquals(20, unknown.claimAmount)
        assertEquals(20, unknown.unsettledAmount)
        assertTrue(c2.snapshot().charges.isEmpty(), "Unknown never invents a charge")
        assertEquals(1, executor2.prepareCalls)
        assertEquals(1, executor2.sendCalls)
        // Unknown remains clearable and clear conservatively materializes its charge.
        val clearedUnknown = c2.clear(unknown.operationId, "lost response", "op")
        assertEquals("cleared", clearedUnknown["state"]?.let { it as kotlinx.serialization.json.JsonPrimitive }?.content)
        assertEquals(20, c2.snapshot().charges.sumOf { it.amount })
        assertEquals(0, c2.snapshot().operations.single().unsettledAmount)
    }

    @Test
    fun `cancellation in pre-wire prepare releases reservation and restart recovers pending rows`() = runTest {
        val c = coordinator("pre-cancel.json")
        open(c)
        val executor = GateTwoPhase(100).apply { prepareGate = CompletableDeferred() }
        val job = async { c.purchase(room(), quote(), 1, 1, setOf(account), executor) }
        executor.prepareEntered.await()
        job.cancelAndJoin()
        val op = c.snapshot().operations.single()
        assertEquals("denied", op.state)
        assertEquals("payment_not_sent", op.reasonCode)
        assertEquals(0, op.claimAmount)
        assertEquals(0, op.unsettledAmount)
        assertNull(op.sentAt)
        assertTrue(c.snapshot().charges.isEmpty())
        assertEquals(0, executor.sendCalls)
        assertEquals(100, c.planningContext(setOf(account), room(), "perMinute").availableByAccount[account])

        val native = "recover-42"
        val ep = EpisodeKey(ChannelKey(platform, native), "old-occurrence")
        fun pending(id: String, sentAt: Long?) = PaymentOperation(
            operationId = id, businessKey = "k-$id", platform = platform.value, nativeId = native,
            episodeRef = "ep:${platform.value}:$native:g1", action = PaidAction.TICKET.name, accountId = account.id,
            amount = 15, unit = BillingUnit.ONE_TIME.name, state = "pending", reasonCode = null,
            createdAt = now - 1000, updatedAt = now - 1000, sentAt = sentAt, attemptCount = 1,
            unsettledAmount = 15, claimAmount = 15, roomId = 9,
        )
        val file = File(dir, "recover.json")
        val json = Json { prettyPrint = true; encodeDefaults = true }
        file.writeText(json.encodeToString(PaymentStore(
            dailyTokenCap = 30, operations = listOf(pending("was-sent", now - 10), pending("never-sent", null)),
            episodes = mapOf("${platform.value}:$native" to EpisodeState("${platform.value}:$native", platform.value, native, 1, "ep:${platform.value}:$native:g1", "LIVE", "groupShow", "ticket", "old-occurrence", now, true))
        )))
        val recovered = PaymentLedger(file)
        assertTrue(recovered.healthy)
        val sent = recovered.data().operations.single { it.operationId == "was-sent" }
        val unsent = recovered.data().operations.single { it.operationId == "never-sent" }
        assertEquals("unknown", sent.state)
        assertEquals("recovered_pending_after_send", sent.reasonCode)
        assertEquals(15, sent.claimAmount)
        assertEquals(15, sent.unsettledAmount)
        assertEquals(now - 10, sent.sentAt)
        assertEquals("denied", unsent.state)
        assertEquals("payment_not_sent", unsent.reasonCode)
        assertEquals(0, unsent.claimAmount)
        assertEquals(0, unsent.unsettledAmount)
        assertNull(unsent.sentAt)
        assertTrue(recovered.data().charges.isEmpty())
        val reloaded = PaymentLedger(file).data().operations.associateBy { it.operationId }
        assertEquals("unknown", reloaded["was-sent"]?.state)
        assertEquals("denied", reloaded["never-sent"]?.state)
        // old episode reference retained in the fixture; the recovery must not lose audit fields
        assertEquals("old-occurrence", recovered.currentEpisode(ChannelKey(platform, native))?.lastOccurrence)
        assertEquals(ep.occurrence, recovered.currentEpisode(ChannelKey(platform, native))?.lastOccurrence)
    }

    @Test
    fun `covered includes every non-denied obligation and adoption converts an existing hold once`() = runTest {
        val c = coordinator("covered.json", 100)
        open(c)
        val executor = FakeExecutor(100).apply { next = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_503") } }
        c.purchase(room(), quote(), 1, 1, setOf(account), executor)
        val ctxPending = c.planningContext(setOf(account), room(), "perMinute")
        assertTrue(PaidAction.GROUP_MINUTE in ctxPending.blockedActions)
        assertTrue(PaidAction.GROUP_MINUTE in ctxPending.coveredActions)
        // Token arrives while the Unknown hold is still larger than the observed balance:
        // adoption converts the same reservation into the first charge, never doubles it or rechecks itself.
        executor.balance = 5
        val adopted = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(), quote(), setOf(account), executor))
        assertNotNull(adopted.activation)
        val op = c.snapshot().operations.single()
        assertEquals("obtained", op.state)
        assertEquals(0, op.claimAmount)
        assertEquals(20, op.unsettledAmount)
        assertEquals(1, c.snapshot().charges.size)
        assertEquals(20, c.spentSnapshot().spent24h)
        // Already charged obligations reuse even with tokens below price and a tight/full budget.
        now += 1
        c.setDailyCap(20)
        val again = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(), quote(), setOf(account), executor))
        assertEquals(op.operationId, again.activation?.operationId)
        assertEquals(1, c.snapshot().charges.size)
        assertEquals(20, op.unsettledAmount)
        // Cleared/written_off audit state stays terminal while activation still uses the old charge.
        c.writeOff(op.operationId, "terminal", "op")
        val afterWriteOff = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(), quote(), setOf(account), executor))
        assertEquals(op.operationId, afterWriteOff.activation?.operationId)
        assertEquals("written_off", c.snapshot().operations.single().state)
        assertEquals(1, c.snapshot().charges.size)
        val ctxTerminal = c.planningContext(setOf(account), room(), "perMinute")
        assertTrue(PaidAction.GROUP_MINUTE in ctxTerminal.coveredActions)
        assertTrue(PaidAction.GROUP_MINUTE in ctxTerminal.blockedActions)

        // Unknown cleared: covered still includes the cleared obligation even though unsettled was released.
        val c2 = coordinator("cleared-cover.json", 100)
        open(c2, 2)
        val ex2 = FakeExecutor(100).apply { next = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_503") } }
        c2.purchase(room(2), quote(2), 1, 1, setOf(account), ex2)
        val unknownId = c2.snapshot().operations.single().operationId
        c2.clear(unknownId, "lost", "op")
        val ctxCleared = c2.planningContext(setOf(account), room(2), "perMinute")
        assertEquals("cleared", c2.snapshot().operations.single().state)
        assertTrue(PaidAction.GROUP_MINUTE in ctxCleared.coveredActions)
        // A new observable episode clears covered/blocked for the new business key; old charges remain spent.
        c2.observe(room(2), obs(2, LiveState.OFFLINE), "perMinute")
        open(c2, 2)
        val ctxNew = c2.planningContext(setOf(account), room(2), "perMinute")
        assertTrue(ctxNew.coveredActions.isEmpty())
        assertTrue(ctxNew.blockedActions.isEmpty())
        assertEquals(20, c2.spentSnapshot().spent24h)
    }

    @Test
    fun `cleared unsent pending charges exactly one first minute when a late external token arrives`() = runTest {
        val c = coordinator("adopt-c.json", 100)
        open(c)
        val executor = GateTwoPhase(100).apply { prepareGate = CompletableDeferred() }
        val job = async { c.purchase(room(), quote(), 1, 1, setOf(account), executor) }
        executor.prepareEntered.await()
        val pending = c.snapshot().operations.single()
        c.clear(pending.operationId, "cancel before send", "op")
        executor.prepareGate!!.complete(Unit)
        job.await()
        assertEquals(0, executor.sendCalls)
        assertTrue(c.snapshot().charges.isEmpty())
        val first = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(), quote(), setOf(account), executor))
        assertNotNull(first.activation)
        val op = c.snapshot().operations.single()
        assertEquals("cleared", op.state)
        assertEquals(0, op.claimAmount)
        assertEquals(20, op.unsettledAmount)
        assertEquals(1, c.snapshot().charges.size)
        assertEquals(20, c.spentSnapshot().spent24h)
        // A second sighting/reuse is still the same old obligation and does not charge again.
        val second = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(), quote(), setOf(account), executor))
        assertNotNull(second.activation)
        assertEquals(1, c.snapshot().charges.size)
        assertEquals(20, c.snapshot().operations.single().unsettledAmount)
    }

    @Test
    fun `cancellation from reader or check propagates and transient denials keep slow retry available`() = runTest {
        val c = coordinator("cancel-reader.json", 100)
        open(c)
        val cancellingReader = object : GrantExecutor, BalanceReader {
            override suspend fun tokens(account: AccountRef): Long = throw CancellationException("stop reader")
        }
        assertFailsWith<CancellationException> { c.refreshBalances(setOf(account), cancellingReader) }
        val cancellingPurchaseReader = object : GrantExecutor, BalanceReader {
            override suspend fun tokens(account: AccountRef): Long = throw CancellationException("stop purchase reader")
        }
        assertFailsWith<CancellationException> {
            c.purchase(room(), quote(), 1, 1, setOf(account), cancellingPurchaseReader)
        }
        assertTrue(c.snapshot().operations.isEmpty(), "cancellation before reservation leaves no pending row")

        val unknownExec = FakeExecutor(100).apply { next = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_503") } }
        c.purchase(room(), quote(), 1, 1, setOf(account), unknownExec)
        val info = c.episodeInfo(channel())
        val cancellingCheck = object : GrantExecutor {
            override suspend fun check(operation: OperationId): GrantResult = throw CancellationException("stop check")
        }
        assertFailsWith<CancellationException> { c.checkOutstanding(room(), info, setOf(PaidAction.GROUP_MINUTE), cancellingCheck) }
        assertEquals("unknown", c.snapshot().operations.single().state)

        // 429/transient denials never exhaust the account; they remain slow-retryable.
        val c2 = coordinator("transient.json", 100)
        open(c2, 3)
        val transient = FakeExecutor(100).apply { next = { p -> GrantResult.Denied("payment_retryable: payment_transient_429") } }
        repeat(3) {
            val result = assertIs<PurchaseOutcome.Waiting>(c2.purchase(room(3), quote(3), 1, 1, setOf(account), transient))
            assertTrue(result.retry)
        }
        assertEquals(3, transient.purchases.size)
        assertTrue(account !in c2.planningContext(setOf(account), room(3), "perMinute").exhaustedAccounts)
        assertEquals(0, c2.snapshot().operations.sumOf { it.claimAmount })
        assertEquals(0, c2.snapshot().operations.sumOf { it.unsettledAmount })
        assertTrue(c2.spentSnapshot().spent24h == 0L)
    }
}
