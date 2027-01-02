package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.PaymentStateChanged
import github.rikacelery.v3.hooks.EventHook
import github.rikacelery.v3.payments.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRuntimeTest {
    @TempDir lateinit var dir: File
    private val bus = EventBus()
    private val events = mutableListOf<Any>()
    private val platform = PlatformId("paidmock")
    private val channel = ChannelKey(platform, "model-42")
    private val episode = EpisodeKey(channel, "groupShow-1")
    private val account = AccountRef(platform, "a")
    private val tuning = RuntimeTuning(
        playlistPollInterval = 10.milliseconds, sessionStallTimeout = 5.seconds,
        downloaderRetryBackoff = 1.milliseconds, spendMeterInterval = 100.milliseconds,
        paymentRetryInterval = 50.milliseconds, preconfigRetryInterval = 15.seconds,
    )

    init {
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any { events.add(event); return event }
        })
    }

    private fun driver() = object : SegmentedDriver {
        private var n = 0
        override val positioning: Positioning? = null
        override suspend fun readWindow(after: MediaPosition?): MediaWindow =
            MediaWindow(listOf(MediaUnit(ResourceRef("m${++n}"), null, stableId = "s$n")), ended = false)
        override suspend fun fetch(resource: ResourceRef): ByteArray = resource.value.encodeToByteArray()
    }

    private suspend fun TestScope.mount(
        adapter: PlatformAdapter, coordinator: PaymentCoordinator, settings: RoomSettings,
        tuning: RuntimeTuning = this@PaymentRuntimeTest.tuning,
    ): Pair<WriterComponent, SchedulerComponent> {
        val channelData = DataChannel()
        val writer = WriterComponent(channelData, dir, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val sessions = SessionComponent(channelData, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource)
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope, coordinator)
        writer.start(); scheduler.start()
        scheduler.update(Room(1, ChannelRef(channel, "paid-room"), settings, armed = true),
            BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 99, episode, "groupShow"))
        return writer to scheduler
    }

    @Test
    fun `per-minute purchase is single call, meter stops at cap and same episode never repurchases`() = runTest {
        var tokensAvailable = false
        var balance = 1000L
        val purchases = AtomicInteger(0)
        val resolves = AtomicInteger(0)
        val adapter = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(channel, it) }
            override val broadcasts = BroadcastMonitor { BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 99, episode, "groupShow") }
            override suspend fun paidShowKind(channel: ChannelKey) = "perMinute"
            override val access = AccessPlanner { req ->
                val action = PaidAction.GROUP_MINUTE
                val price = 20L
                val ctx = req.payment
                if (ctx?.ledgerHealthy == false) return@AccessPlanner AccessDecision.Wait("needs_review: fail-closed", true)
                if (ctx != null && ctx.dailyTokenCap > 0 && ctx.budgetUsed >= ctx.dailyTokenCap) {
                    return@AccessPlanner AccessDecision.Wait("daily_budget_spent: price=$price", true)
                }
                if (ctx?.blockedActions?.contains(action) == true && !tokensAvailable) {
                    return@AccessPlanner AccessDecision.Wait("same_episode_purchase_blocked", true)
                }
                if (tokensAvailable) {
                    return@AccessPlanner AccessDecision.Reuse(GrantRef(req.episode, account),
                        Quote("existing", req.episode, action, account, price, BillingUnit.PER_MINUTE, null, req.settingsVersion, req.observationVersion))
                }
                if (req.policy["autoPayGroup"]?.jsonPrimitive?.booleanOrNull != true) return@AccessPlanner AccessDecision.Wait("payment_disabled", false)
                AccessDecision.Purchase(Quote("q-${req.observationVersion}", req.episode, action, account, price, BillingUnit.PER_MINUTE, null, req.settingsVersion, req.observationVersion))
            }
            override val grants = object : GrantExecutor, BalanceReader {
                override suspend fun tokens(account: AccountRef) = balance
                override suspend fun purchase(permit: PurchasePermit): GrantResult {
                    purchases.incrementAndGet()
                    tokensAvailable = true
                    return GrantResult.Obtained(GrantRef(permit.quote.episode, account))
                }
                override suspend fun check(operation: OperationId) = GrantResult.Waiting(operation, "paid_token_waiting")
            }
            override val media = MediaSourceResolver {
                resolves.incrementAndGet()
                SourceResult.Available(MediaSource(ResourceRef("entry"), driver(), SourceCapabilities(completeUnits = true, independentlyDecodable = true)))
            }
        }
        val coordinator = PaymentCoordinator(PaymentLedger(File(dir, "payments.json"), 60), bus) { testScheduler.currentTime }
        val settings = RoomSettings(accounts = setOf(account), accessPolicy = buildJsonObject { put("autoPayGroup", true) })
        val (writer, scheduler) = mount(adapter, coordinator, settings)
        try {
            runCurrent()
            assertEquals(1, purchases.get())
            assertEquals(SchedulerState.Recording, scheduler.snapshot().single().state)
            assertEquals(20, coordinator.spentSnapshot().spent24h)
            advanceTimeBy(350)
            runCurrent()
            assertEquals(60, coordinator.spentSnapshot().spent24h, "first minute plus two meter ticks, never 80")
            assertEquals(1, purchases.get(), "metering never calls the paid endpoint again")
            val op = coordinator.snapshot().operations.single()
            assertEquals("obtained", op.state)
            assertEquals(60, op.unsettledAmount)
            assertEquals(3, coordinator.snapshot().charges.size)
            val view = scheduler.snapshot().single()
            assertEquals(SchedulerState.Armed, view.state)
            assertTrue(view.error.orEmpty().contains("daily_budget_spent"), view.error)
            assertEquals("same_episode_purchase_blocked", view.payment?.reasonCode)
            assertEquals(op.operationId, view.payment?.operationId)
            assertTrue(events.filterIsInstance<PaymentStateChanged>().any { it.state == "obtained" })
            advanceTimeBy(500)
            runCurrent()
            assertEquals(60, coordinator.spentSnapshot().spent24h)
            assertEquals(1, purchases.get())

            // Token disappears and user re-activates while same episode is still live: blocked, no purchase.
            coordinator.setDailyCap(200)
            tokensAvailable = false
            scheduler.update(Room(1, ChannelRef(channel, "paid-room"), settings, armed = true),
                BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 99, episode, "groupShow"), reactivate = true)
            runCurrent()
            assertEquals(SchedulerState.Armed, scheduler.snapshot().single().state)
            assertTrue(scheduler.snapshot().single().error.orEmpty().contains("same_episode_purchase_blocked"))
            assertEquals(1, purchases.get())
            assertEquals(3, coordinator.snapshot().charges.size)
            assertEquals(1, resolves.get(), "reactivation was parked before media resolution")
        } finally {
            scheduler.close(); writer.close()
        }
    }

    @Test
    fun `free join waiting is Armed with payment retry not Failed and retired wait retries false has no timer`() = runTest {
        val joinCalls = AtomicInteger(0)
        val adapter = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(channel, it) }
            override val broadcasts = BroadcastMonitor { BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 1, episode, "private") }
            override val access = AccessPlanner { AccessDecision.JoinFree }
            override val grants = object : GrantExecutor {
                override suspend fun joinFree(request: AccessRequest): FreeJoinResult {
                    joinCalls.incrementAndGet()
                    return FreeJoinResult.Waiting("free_token_waiting")
                }
            }
            override val media = MediaSourceResolver { error("must not resolve before token") }
        }
        val coordinator = PaymentCoordinator(PaymentLedger(File(dir, "free.json"), 100), bus) { testScheduler.currentTime }
        val settings = RoomSettings(accounts = setOf(account), accessPolicy = buildJsonObject { put("autoPaySpy", true) })
        val (writer, scheduler) = mount(adapter, coordinator, settings)
        try {
            runCurrent()
            assertEquals(SchedulerState.Armed, scheduler.snapshot().single().state)
            assertEquals("free_token_waiting", scheduler.snapshot().single().error)
            assertEquals(1, joinCalls.get())
            advanceTimeBy(51); runCurrent()
            assertEquals(2, joinCalls.get(), "Waiting is re-planned on paymentRetryInterval")
            assertEquals(SchedulerState.Armed, scheduler.snapshot().single().state)
            assertEquals(0, coordinator.spentSnapshot().spent24h)
            assertTrue(coordinator.snapshot().operations.isEmpty())
        } finally {
            scheduler.close(); writer.close()
        }

        var cappedCalls = 0
        val capped = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(channel, it) }
            override val broadcasts = BroadcastMonitor { BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 99, episode, "groupShow") }
            override val access = AccessPlanner { cappedCalls++; AccessDecision.Wait("rate_above_cap: price=20 cap=10", retry = false) }
            override val media = MediaSourceResolver { error("must not resolve above cap") }
        }
        val (writer2, scheduler2) = mount(capped, coordinator, settings)
        try {
            runCurrent()
            assertEquals(SchedulerState.Armed, scheduler2.snapshot().single().state)
            assertTrue(scheduler2.snapshot().single().error.orEmpty().contains("rate_above_cap"))
            advanceTimeBy(300_000); runCurrent()
            assertEquals(1, cappedCalls, "retry=false must not schedule a timer")
            assertEquals(SchedulerState.Armed, scheduler2.snapshot().single().state)
        } finally {
            scheduler2.close(); writer2.close()
        }
    }

    @Test
    fun `paid flow has its own timeout and cancellation after sending is Unknown without a second call`() = runTest {
        class PaidFake(val mode: String) : TwoPhaseGrantExecutor, BalanceReader {
            val prepares = AtomicInteger(0)
            val sends = AtomicInteger(0)
            override suspend fun tokens(account: AccountRef) = 100L
            override suspend fun preparePurchase(permit: PurchasePermit): PurchasePreparation {
                prepares.incrementAndGet()
                return PurchasePreparation.Ready("prepared")
            }
            override suspend fun sendPurchase(permit: PurchasePermit, ready: PurchasePreparation.Ready): GrantResult {
                sends.incrementAndGet()
                if (mode == "hang") awaitCancellation()
                delay(100.milliseconds)
                return GrantResult.Waiting(permit.operationId, "paid_token_waiting")
            }
            override suspend fun purchase(permit: PurchasePermit): GrantResult = error("two phase expected")
        }
        fun paidAdapter(executor: PaidFake) = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(channel, it) }
            override val broadcasts = BroadcastMonitor { BroadcastObservation(channel, LiveState.LIVE, Instant.now(), 99, episode, "groupShow") }
            override suspend fun paidShowKind(channel: ChannelKey) = "ticket"
            override val access = AccessPlanner { req ->
                val action = PaidAction.TICKET
                if (req.payment?.blockedActions?.contains(action) == true) return@AccessPlanner AccessDecision.Wait("same_episode_purchase_blocked", true)
                AccessDecision.Purchase(Quote("q", req.episode, action, account, 20, BillingUnit.ONE_TIME, null, req.settingsVersion, req.observationVersion))
            }
            override val grants: GrantExecutor = executor
            override val media = MediaSourceResolver { error("no recording expected in this test") }
        }
        val settings = RoomSettings(accounts = setOf(account), accessPolicy = buildJsonObject { put("autoPayTicket", true) })

        // 1) Outer paymentFlowTimeout (50ms) cancels a hung send; Unknown keeps claim+unsettled and later checks don't resend.
        val hangExecutor = PaidFake("hang")
        val hangTuning = tuning.copy(
            paymentFlowTimeout = 50.milliseconds, playlistFetchTimeout = 5.seconds,
            paymentRetryInterval = 1.seconds, preconfigRetryInterval = 1.seconds,
        )
        val c1 = PaymentCoordinator(PaymentLedger(File(dir, "hang.json")), bus) { testScheduler.currentTime }
        val (w1, s1) = mount(paidAdapter(hangExecutor), c1, settings, hangTuning)
        try {
            runCurrent()
            val before = c1.snapshot().operations.single()
            assertEquals("pending", before.state)
            assertNotNull(before.sentAt)
            advanceTimeBy(60); runCurrent()
            val unknown = c1.snapshot().operations.single()
            assertEquals("unknown", unknown.state)
            assertEquals("payment_unknown_cancelled", unknown.reasonCode)
            assertEquals(20, unknown.claimAmount)
            assertEquals(20, unknown.unsettledAmount)
            assertEquals(1, unknown.sentAt?.let { 1 } ?: 0)
            assertTrue(c1.snapshot().charges.isEmpty())
            assertEquals(1, hangExecutor.prepares.get()); assertEquals(1, hangExecutor.sends.get())
            assertEquals(SchedulerState.Armed, s1.snapshot().single().state)
            assertTrue(s1.snapshot().single().error.orEmpty().contains("payment_unknown"))
            advanceTimeBy(1_100); runCurrent()
            assertEquals(1, hangExecutor.prepares.get())
            assertEquals(1, hangExecutor.sends.get(), "retry after Unknown only plans/checks, never sends a second paid call")
            assertEquals(SchedulerState.Armed, s1.snapshot().single().state)
            assertTrue(s1.snapshot().single().error.orEmpty().contains("same_episode_purchase_blocked"))
        } finally { s1.close(); w1.close() }

        // 2) A slow paid send/token poll is not cut by the short playlistFetchTimeout.
        val slowExecutor = PaidFake("slow")
        val slowTuning = tuning.copy(
            paymentFlowTimeout = 5.seconds, playlistFetchTimeout = 10.milliseconds,
            paymentRetryInterval = 1.seconds, preconfigRetryInterval = 1.seconds,
        )
        val c2 = PaymentCoordinator(PaymentLedger(File(dir, "slow.json")), bus) { testScheduler.currentTime }
        val (w2, s2) = mount(paidAdapter(slowExecutor), c2, settings, slowTuning)
        try {
            runCurrent()
            advanceTimeBy(110); runCurrent()
            val waiting = c2.snapshot().operations.single()
            assertEquals("waiting", waiting.state, "playlistFetchTimeout must not cancel the paid flow")
            assertNotNull(waiting.sentAt)
            assertEquals("paid_token_waiting", waiting.reasonCode)
            assertEquals(20, waiting.unsettledAmount)
            assertEquals(20, c2.spentSnapshot().spent24h)
            assertEquals(1, slowExecutor.sends.get())
            val view = s2.snapshot().single()
            assertEquals(SchedulerState.Armed, view.state)
            assertEquals("paid_token_waiting", view.error)
            assertEquals(waiting.operationId, view.payment?.operationId)
        } finally { s2.close(); w2.close() }
    }
}
