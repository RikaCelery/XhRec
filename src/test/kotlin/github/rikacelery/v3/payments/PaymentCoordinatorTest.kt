package github.rikacelery.v3.payments

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.events.PaymentReconciled
import github.rikacelery.v3.events.PaymentStateChanged
import github.rikacelery.v3.platform.*
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import kotlin.test.*

class PaymentCoordinatorTest {
    @TempDir lateinit var dir: File
    private var now = 1_800_000_000_000L
    private val platform = PlatformId("xhamsterlive")
    private val accountA = AccountRef(platform, "a")
    private val accountB = AccountRef(platform, "b")
    private val bus = EventBus()
    private val events = mutableListOf<Any>()
    private val file get() = File(dir, "payments.json")

    init {
        bus.installHook(object : github.rikacelery.v3.hooks.EventHook {
            override suspend fun intercept(event: Any): Any { events.add(event); return event }
        })
    }

    private fun ledger(cap: Long? = null) = PaymentLedger(file, cap)
    private fun coordinator(cap: Long? = null, l: PaymentLedger = ledger(cap)) = PaymentCoordinator(l, bus) { now }
    private fun channel(id: Long) = ChannelKey(platform, "model-$id")
    private fun room(id: Long, accounts: Set<AccountRef> = setOf(accountA)) =
        Room(id, ChannelRef(channel(id), "room-$id"), RoomSettings(accounts = accounts), armed = true)
    private fun observation(id: Long, state: LiveState = LiveState.LIVE, kind: String? = "groupShow") =
        BroadcastObservation(channel(id), state, Instant.ofEpochMilli(now), 1, EpisodeKey(channel(id), "occ-1"), kind)
    private fun quote(
        room: Room, action: PaidAction, amount: Long, account: AccountRef = accountA,
        validUntil: Instant? = null, settings: Long = 1, observation: Long = 1,
    ) = Quote(
        "q-${room.id}-${action}-$amount", EpisodeKey(room.channel.key, "occ-1"), action, account, amount,
        if (action == PaidAction.TICKET) BillingUnit.ONE_TIME else BillingUnit.PER_MINUTE,
        validUntil, settings, observation,
    )

    private class FakeExecutor(var balance: Long) : GrantExecutor, BalanceReader {
        val purchases = mutableListOf<PurchasePermit>()
        val checks = mutableListOf<OperationId>()
        var next: (PurchasePermit) -> GrantResult = { p -> GrantResult.Obtained(GrantRef(p.quote.episode, p.quote.account)) }
        var entered: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null
        var checkResult: GrantResult? = null
        override suspend fun tokens(account: AccountRef): Long = balance
        override suspend fun purchase(permit: PurchasePermit): GrantResult {
            purchases.add(permit)
            entered?.complete(Unit)
            release?.await()
            return next(permit)
        }
        override suspend fun check(operation: OperationId): GrantResult {
            checks.add(operation)
            return checkResult ?: GrantResult.Waiting(operation, "paid_token_waiting")
        }
    }

    private suspend fun active(coordinator: PaymentCoordinator, id: Long, paidKind: String = "perMinute", accounts: Set<AccountRef> = setOf(accountA)): EpisodeInfo {
        coordinator.observe(room(id, accounts), observation(id), paidKind)
        return coordinator.observe(room(id, accounts), observation(id), paidKind)
    }

    @Test
    fun `ticket reserves available budget and persists atomically before one platform call`() = runTest {
        val c = coordinator(100)
        active(c, 1, "ticket")
        val exec = FakeExecutor(100)
        val r = assertIs<PurchaseOutcome.Obtained>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 60), 1, 1, setOf(accountA), exec))
        assertEquals(accountA, r.grant.account)
        assertEquals(1, exec.purchases.size)
        val data = c.snapshot()
        assertEquals("obtained", data.operations.single().state)
        assertEquals(60, data.charges.single().amount)
        assertEquals(60, data.operations.single().unsettledAmount)
        assertEquals(0, data.operations.single().claimAmount)
        assertTrue(File(dir, "payments.json").exists())
        val loaded = PaymentLedger(file)
        assertEquals("obtained", loaded.data().operations.single().state)
        assertEquals(60, loaded.data().charges.single().amount)
        assertTrue(events.filterIsInstance<PaymentStateChanged>().any { it.state == "pending" })
        assertTrue(events.filterIsInstance<PaymentStateChanged>().any { it.state == "obtained" })
        // A second quote for the same episode/action is blocked even with ample budget and balance.
        val again = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 10), 1, 1, setOf(accountA), exec))
        assertTrue(again.reason.contains("same_episode_purchase_blocked"))
        assertEquals(1, exec.purchases.size)
    }

    @Test
    fun `same account unsettled blocks a second room until the observed balance drops`() = runTest {
        val c = coordinator(0)
        active(c, 1, "ticket")
        active(c, 2, "ticket")
        val exec = FakeExecutor(100)
        assertIs<PurchaseOutcome.Obtained>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 60), 1, 1, setOf(accountA), exec))
        val blocked = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(2), quote(room(2), PaidAction.TICKET, 50), 1, 1, setOf(accountA), exec))
        assertTrue(blocked.reason.contains("insufficient_available"), blocked.reason)
        assertEquals(1, exec.purchases.size)
        assertEquals(60, c.snapshot().operations.single().unsettledAmount)
        exec.balance = 40
        c.refreshBalances(setOf(accountA), exec)
        assertEquals(0, c.snapshot().operations.single().unsettledAmount)
        assertEquals(40, c.planningContext(setOf(accountA), room(2), "ticket").availableByAccount[accountA])
        assertIs<PurchaseOutcome.Obtained>(c.purchase(room(2), quote(room(2), PaidAction.TICKET, 40), 1, 1, setOf(accountA), exec))
        assertEquals(2, exec.purchases.size)
    }

    @Test
    fun `rolling 24h budget never exceeds cap on meter ticks or concurrent reservations`() = runTest {
        val c = coordinator(100)
        active(c, 1, paidKind = "perMinute")
        val exec = FakeExecutor(1000)
        val obtained = assertIs<PurchaseOutcome.Obtained>(c.purchase(room(1), quote(room(1), PaidAction.GROUP_MINUTE, 15), 1, 1, setOf(accountA), exec))
        val op = assertNotNull(obtained.activation)
        repeat(4) { assertEquals("charged", c.chargeMeter(op.operationId, 20)) }
        assertEquals(95, c.spentSnapshot().spent24h)
        assertEquals("daily_budget_spent", c.chargeMeter(op.operationId, 20))
        assertEquals(95, c.spentSnapshot().spent24h, "the non-fitting tick must not add a charge")
        assertEquals(95, c.snapshot().operations.sumOf { it.unsettledAmount })

        // Sliding boundary: a charge exactly 24h old is outside the window.
        now += 1
        val c2 = coordinator(100, PaymentLedger(File(dir, "concurrent.json"), 100))
        active(c2, 10, "ticket")
        active(c2, 11, "ticket")
        active(c2, 12, "ticket")
        val gate = FakeExecutor(1000).apply { entered = CompletableDeferred(); release = CompletableDeferred() }
        val first = async { c2.purchase(room(10), quote(room(10), PaidAction.TICKET, 60), 1, 1, setOf(accountA), gate) }
        gate.entered!!.await()
        val second = async { c2.purchase(room(11), quote(room(11), PaidAction.TICKET, 60, accountB), 1, 1, setOf(accountB), gate) }
        val secondResult = assertIs<PurchaseOutcome.Waiting>(second.await())
        assertTrue(secondResult.reason.contains("daily_budget_spent"), secondResult.reason)
        assertEquals(1, gate.purchases.size)
        gate.release!!.complete(Unit)
        assertIs<PurchaseOutcome.Obtained>(first.await())
        assertEquals(60, c2.spentSnapshot().spent24h)
        assertEquals(1, c2.snapshot().operations.count { it.state == "obtained" })
    }

    @Test
    fun `unknown keeps claim and unsettled while clear write-off and reconcile obey state rules`() = runTest {
        val c = coordinator(100)
        active(c, 1, "ticket")
        val exec = FakeExecutor(100).apply { next = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_503") } }
        val unknown = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 60), 1, 1, setOf(accountA), exec))
        assertTrue(unknown.reason.contains("payment_unknown"))
        val open = c.snapshot().operations.single()
        assertEquals("unknown", open.state)
        assertEquals(60, open.claimAmount)
        assertEquals(60, open.unsettledAmount)
        assertEquals(0, c.spentSnapshot().spent24h)
        // Unknown is a blocker for this episode/action.
        val blocked = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 10), 1, 1, setOf(accountA), exec))
        assertTrue(blocked.reason.contains("same_episode_purchase_blocked"))
        assertFailsWith<PaymentAdminException> { c.writeOff(open.operationId, "x", "op") }.also { assertEquals(409, it.status) }
        assertFailsWith<PaymentAdminException> { c.reconcile(open.operationId, "x", "op", 61) }.also { assertEquals(400, it.status) }
        // Clear unknown: retain a conservative budget charge, release this operation's available-token hold.
        val cleared = c.clear(open.operationId, "lost response", "operator")
        assertEquals("cleared", cleared["state"]?.jsonPrimitive?.content)
        val afterClear = c.snapshot()
        assertEquals("cleared", afterClear.operations.single().state)
        assertEquals(0, afterClear.operations.single().unsettledAmount)
        assertEquals(0, afterClear.operations.single().claimAmount)
        assertEquals(60L, afterClear.charges.sumOf { it.amount })
        assertFailsWith<PaymentAdminException> { c.clear(open.operationId, "again", "op") }.also { assertEquals(409, it.status) }
        // Cleared still blocks this current episode. A new live episode opens a new business key.
        val stillBlocked = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 10), 1, 1, setOf(accountA), exec))
        assertTrue(stillBlocked.reason.contains("same_episode_purchase_blocked"))
        c.observe(room(1), observation(1, LiveState.OFFLINE, null), "ticket")
        active(c, 1, "perMinute")
        val secondQuote = quote(room(1), PaidAction.GROUP_MINUTE, 30)
        exec.next = { p -> GrantResult.Waiting(p.operationId, "paid_token_waiting") }
        val waiting = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), secondQuote, 1, 1, setOf(accountA), exec))
        val waitingOp = c.snapshot().operations.last()
        assertEquals("waiting", waitingOp.state)
        assertEquals(30, waitingOp.unsettledAmount)
        assertTrue(c.spentSnapshot().spent24h == 90L, "waiting first minute is charged")
        assertFailsWith<PaymentAdminException> { c.clear(waitingOp.operationId, "not allowed", "op") }.also { assertEquals(409, it.status) }
        assertFailsWith<PaymentAdminException> { c.reconcile(waitingOp.operationId, "wrong", "op", -1) }
        val written = c.writeOff(waitingOp.operationId, "accepted but stuck", "operator")
        assertEquals("written_off", written["state"]?.jsonPrimitive?.content)
        assertEquals(30, c.snapshot().operations.last().unsettledAmount)
        assertEquals(90, c.spentSnapshot().spent24h)
        val reconciled = c.reconcile(waitingOp.operationId, "partial charge confirmed", "operator", 10)
        assertEquals(10, reconciled["remainingUnsettled"]?.jsonPrimitive?.longOrNull)
        assertEquals("written_off", c.snapshot().operations.last().state)
        assertEquals(10, c.snapshot().operations.last().unsettledAmount)
        assertEquals(90, c.spentSnapshot().spent24h)
        assertTrue(events.filterIsInstance<PaymentReconciled>().any { it.remainingUnsettled == 10L && it.operator == "operator" })
    }


    @Test
    fun `denied releases its reservation and is re-plannable with bounded account attempts`() = runTest {
        val c = coordinator(100)
        active(c, 1, "ticket")
        val exec = FakeExecutor(100).apply { next = { GrantResult.Denied("payment_denied: payment_denied_402") } }
        val first = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20), 1, 1, setOf(accountA), exec))
        assertTrue(first.retry)
        val denied = c.snapshot().operations.single()
        assertEquals("denied", denied.state)
        assertEquals(0, denied.claimAmount)
        assertEquals(0, denied.unsettledAmount)
        assertEquals(0, c.spentSnapshot().spent24h)
        // One same-account retry is still allowed.
        assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20), 1, 1, setOf(accountA), exec))
        // Second explicit denial exhausts the account for this episode/action.
        val third = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20), 1, 1, setOf(accountA), exec))
        assertTrue(third.reason.contains("payment_denied"), third.reason)
        assertFalse(third.retry)
        assertEquals(2, exec.purchases.size)
        // Credentials failures exhaust immediately and never retry that account.
        val l2 = PaymentLedger(File(dir, "cred.json"), 100)
        val c2 = PaymentCoordinator(l2, bus) { now }
        active(c2, 2, "ticket")
        val cred = FakeExecutor(100).apply { next = { GrantResult.Denied("credentials_invalid: credentials_invalid") } }
        c2.purchase(room(2), quote(room(2), PaidAction.TICKET, 20), 1, 1, setOf(accountA), cred)
        val blocked = assertIs<PurchaseOutcome.Waiting>(c2.purchase(room(2), quote(room(2), PaidAction.TICKET, 20), 1, 1, setOf(accountA), cred))
        assertFalse(blocked.retry)
        assertEquals(1, cred.purchases.size)
    }

    @Test
    fun `failed validation has no side effects and corrupt ledger fails closed`() = runTest {
        val c = coordinator(100)
        active(c, 1, "ticket")
        val exec = FakeExecutor(100)
        val stale = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20, settings = 9), 1, 1, setOf(accountA), exec))
        assertTrue(stale.reason.contains("policy_changed"))
        val staleObservation = assertIs<PurchaseOutcome.Waiting>(
            c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20, observation = 8), 1, 1, setOf(accountA), exec)
        )
        assertTrue(staleObservation.reason.contains("policy_changed"))
        val expired = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20, validUntil = Instant.ofEpochMilli(now - 1)), 1, 1, setOf(accountA), exec))
        assertTrue(expired.reason.contains("quote_expired"))
        assertEquals(0, exec.purchases.size)
        assertTrue(c.snapshot().operations.isEmpty() && c.snapshot().charges.isEmpty())
        val noAccount = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20, accountB), 1, 1, setOf(accountA), exec))
        assertTrue(noAccount.reason.contains("no_account"))
        assertEquals(0, exec.purchases.size)

        val corruptFile = File(dir, "bad.json").apply { writeText("{ definitely not json") }
        val bad = PaymentCoordinator(PaymentLedger(corruptFile), bus) { now }
        assertFalse(bad.healthy)
        val badRoom = Room(3, ChannelRef(ChannelKey(platform, "bad-3"), "bad"), RoomSettings(accounts = setOf(accountA)))
        val failClosed = assertIs<PurchaseOutcome.Waiting>(
            bad.purchase(badRoom, Quote("q", EpisodeKey(badRoom.channel.key, "e"), PaidAction.TICKET, accountA, 10, BillingUnit.ONE_TIME, null, 1, 1), 1, 1, setOf(accountA), exec)
        )
        assertTrue(failClosed.reason.contains("needs_review"))
        assertFailsWith<PaymentAdminException> { bad.setDailyCap(50) }.also { assertEquals(409, it.status) }
        assertEquals("{ definitely not json", corruptFile.readText())
    }

    @Test
    fun `adopt existing paid token charges first minute once and keeps old obligation across terminal states`() = runTest {
        val c = coordinator(100)
        active(c, 1, "private")
        val exec = FakeExecutor(200)
        val q = quote(room(1), PaidAction.SPY_MINUTE, 20)
        val first = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(1), q, setOf(accountA), exec))
        assertEquals(1, c.snapshot().charges.size)
        assertEquals(20, c.spentSnapshot().spent24h)
        val opId = assertNotNull(first.activation).operationId
        c.writeOff(opId, "test terminal", "op")
        val again = assertIs<AdoptionOutcome.Accepted>(c.adoptExistingPaid(room(1), q, setOf(accountA), exec))
        assertEquals(opId, again.activation?.operationId)
        assertEquals(1, c.snapshot().charges.size, "token arrival after write-off reuses old first minute")
        assertEquals("charged", c.chargeMeter(opId, 20))
        assertEquals(40, c.spentSnapshot().spent24h)
        assertTrue(exec.purchases.isEmpty())
    }

    @Test
    fun `restart keeps an unconfirmed LIVE episode blocked but offline then live opens a new episode`() = runTest {
        val c = coordinator(100)
        active(c, 1, "ticket")
        val exec = FakeExecutor(100)
        assertIs<PurchaseOutcome.Obtained>(c.purchase(room(1), quote(room(1), PaidAction.TICKET, 20), 1, 1, setOf(accountA), exec))
        c.observe(room(1), observation(1, LiveState.OFFLINE, null), "ticket")
        active(c, 1, "perMinute")
        val unknownExec = FakeExecutor(100).apply { next = { p -> GrantResult.Unknown(p.operationId, "payment_unknown_timeout") } }
        c.purchase(room(1), quote(room(1), PaidAction.GROUP_MINUTE, 20), 1, 1, setOf(accountA), unknownExec)
        c.clear(c.snapshot().operations.last().operationId, "manual", "op")
        // Restart with the same LIVE observation and no offline evidence: same durable episodeRef.
        val restarted = PaymentCoordinator(PaymentLedger(file), bus) { now }
        val info = restarted.observe(room(1), observation(1), "perMinute")
        assertTrue(info.open)
        assertEquals("cleared", restarted.snapshot().operations.last().state)
        val blocked = assertIs<PurchaseOutcome.Waiting>(restarted.purchase(room(1), quote(room(1), PaidAction.GROUP_MINUTE, 20), 1, 1, setOf(accountA), unknownExec))
        assertTrue(blocked.reason.contains("same_episode_purchase_blocked"), blocked.reason)
        // Trusted offline then live creates a new durable ref; old charges still count but old cleared op does not block.
        restarted.observe(room(1), observation(1, LiveState.OFFLINE, null), "perMinute")
        val newInfo = restarted.observe(room(1), observation(1), "perMinute")
        assertTrue(newInfo.open)
        assertNotEquals(info.currentRef, newInfo.currentRef)
        val third = quote(room(1), PaidAction.GROUP_MINUTE, 20).copy(id = "q-new")
        val ok = restarted.purchase(room(1), third, 1, 1, setOf(accountA), FakeExecutor(100))
        assertIs<PurchaseOutcome.Obtained>(ok)
        assertEquals(2, restarted.snapshot().operations.count { it.state == "obtained" })
    }

    @Test
    fun `daily cap override persists while invalid values are rejected and missing override restores stored cap`() {
        val first = PaymentLedger(File(dir, "cap.json"), 50)
        assertEquals(50, first.cap())
        assertEquals(50, PaymentLedger(File(dir, "cap.json")).cap())
        val overridden = PaymentLedger(File(dir, "cap.json"), 30)
        assertEquals(30, overridden.cap())
        assertEquals(30, PaymentLedger(File(dir, "cap.json")).cap())
        assertEquals(0, PaymentLedger.parseNonNegativeLong("0"))
        assertEquals(1234567890123L, PaymentLedger.parseNonNegativeLong("1234567890123"))
        for (bad in listOf("", "-1", "1.5", "abc", "999999999999999999999999")) {
            assertFailsWith<IllegalArgumentException>(bad) { PaymentLedger.parseNonNegativeLong(bad) }
        }
        assertFailsWith<IllegalArgumentException> { PaymentLedger(File(dir, "negative.json"), -1) }
        val version3 = File(dir, "version3.json").apply { writeText("""{"version":3,"dailyTokenCap":10,"charges":[],"operations":[],"accountBalances":{},"episodes":{}}""") }
        assertFalse(PaymentLedger(version3).healthy)
        assertEquals("""{"version":3,"dailyTokenCap":10,"charges":[],"operations":[],"accountBalances":{},"episodes":{}}""", version3.readText())
    }

    @Test
    fun `external observation version equal to quote is accepted while a real change is rejected`() = runTest {
        val c = PaymentCoordinator(PaymentLedger(File(dir, "version.json"), 100), bus) { now }
        active(c, 1, "ticket")
        val exec = FakeExecutor(100)
        val quote = quote(room(1), PaidAction.TICKET, 20, observation = 7)
        // External version 7 while an internal scheduler counter might be 1: compare against the request value.
        val obtained = assertIs<PurchaseOutcome.Obtained>(c.purchase(room(1), quote, 1, 7, setOf(accountA), exec))
        assertEquals(1, exec.purchases.size)
        assertNotNull(obtained.grant)
        active(c, 2, "ticket")
        val changed = assertIs<PurchaseOutcome.Waiting>(c.purchase(room(2), quote(room(2), PaidAction.TICKET, 20, observation = 8), 1, 7, setOf(accountA), exec))
        assertTrue(changed.reason.contains("policy_changed"))
        assertEquals(1, exec.purchases.size)
    }

}
