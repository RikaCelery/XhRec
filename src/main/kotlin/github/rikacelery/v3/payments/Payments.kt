package github.rikacelery.v3.payments

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.events.PaymentReconciled
import github.rikacelery.v3.events.PaymentStateChanged
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlin.math.min

const val PAYMENT_WINDOW_MS = 24L * 60 * 60 * 1000

@Serializable
data class PaymentCharge(
    val at: Long,
    val amount: Long,
    val kind: String,
    val roomId: Long,
    val accountId: String,
    val operationId: String,
)

@Serializable
data class PaymentOperation(
    val operationId: String,
    val businessKey: String,
    val platform: String,
    val nativeId: String,
    val episodeRef: String,
    val action: String,
    val accountId: String,
    val amount: Long,
    val unit: String,
    val state: String,
    val reasonCode: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val sentAt: Long? = null,
    val seenAt: Long? = null,
    val attemptCount: Int = 1,
    val deniedAccounts: List<String> = emptyList(),
    val unsettledAmount: Long = amount,
    val claimAmount: Long = amount,
    val roomId: Long = 0,
    val occurrence: String? = null,
    val clearedAt: Long? = null,
    val clearedBy: String? = null,
    val clearReason: String? = null,
    val writtenOffAt: Long? = null,
    val writtenOffBy: String? = null,
    val writeOffReason: String? = null,
    val reconciledAt: Long? = null,
    val reconciledBy: String? = null,
    val reconcileReason: String? = null,
) {
    val accountKey: String get() = "$platform:$accountId"
}
private val ACCOUNT_DELIMITER = "|"

@Serializable
data class EpisodeState(
    val channelKey: String,
    val platform: String,
    val nativeId: String,
    val generation: Long = 1,
    val currentRef: String? = null,
    val lastState: String? = null,
    val lastAccessKind: String? = null,
    val paidKind: String? = null,
    val lastOccurrence: String? = null,
    val lastObservedAt: Long = 0,
    val open: Boolean = false,
)

@Serializable
data class PaymentStore(
    val version: Int = 1,
    val dailyTokenCap: Long = 0,
    val charges: List<PaymentCharge> = emptyList(),
    val operations: List<PaymentOperation> = emptyList(),
    val accountBalances: Map<String, Long> = emptyMap(),
    val episodes: Map<String, EpisodeState> = emptyMap(),
)

@Serializable
data class PaymentView(
    val state: String,
    val action: String? = null,
    val amount: Long? = null,
    val unit: String? = null,
    val cap: Long = 0,
    val spent: Long = 0,
    val reasonCode: String? = null,
    val needsReview: Boolean = false,
    val operationId: String? = null,
    val unsettledAmount: Long? = null,
    val clearAllowed: Boolean = false,
    val writeOffAllowed: Boolean = false,
    val reconcileAllowed: Boolean = false,
)

data class PaymentActivation(val operationId: String, val action: PaidAction, val accountId: String, val amount: Long)
data class SpentSnapshot(val spent24h: Long, val cap: Long, val kinds: Map<String, Long>)
data class EpisodeInfo(val currentRef: String?, val open: Boolean, val blockedActions: Set<PaidAction>, val paidKind: String?)

sealed interface AuthorizationOutcome {
    data class Granted(val grant: GrantRef, val activation: PaymentActivation? = null) : AuthorizationOutcome
    data class Wait(val reason: String, val retry: Boolean = true) : AuthorizationOutcome
    data class Denied(val reason: String) : AuthorizationOutcome
}
sealed interface PurchaseOutcome {
    data class Obtained(val grant: GrantRef, val activation: PaymentActivation? = null) : PurchaseOutcome
    data class Waiting(val reason: String, val retry: Boolean = true) : PurchaseOutcome
    data class Denied(val reason: String) : PurchaseOutcome
}
sealed interface AdoptionOutcome {
    data class Accepted(val activation: PaymentActivation? = null) : AdoptionOutcome
    data class Wait(val reason: String, val retry: Boolean = true) : AdoptionOutcome
}
class PaymentAdminException(val status: Int, message: String) : Exception(message)

class PaymentLedger(file: File, initialCap: Long? = null) {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = false }
    private val lock = Mutex()
    private val path = file.absoluteFile
    @Volatile private var store = PaymentStore()
    @Volatile var corruptionReason: String? = null
        private set
    val healthy: Boolean get() = corruptionReason == null

    init {
        if (initialCap != null) require(initialCap >= 0) { "dailyTokenCap must be non-negative" }
        if (path.exists()) {
            try {
                val parsed = json.decodeFromString<PaymentStore>(path.readText())
                require(parsed.version == 1) { "unsupported payments version" }
                require(parsed.dailyTokenCap >= 0) { "negative dailyTokenCap" }
                require(parsed.operations.all { it.amount > 0 && it.unsettledAmount >= 0 && it.claimAmount >= 0 })
                require(parsed.charges.all { it.amount > 0 })
                val cappped = parsed.copy(dailyTokenCap = initialCap ?: parsed.dailyTokenCap)
                val recovered = recoverUnfinished(cappped, System.currentTimeMillis())
                store = recovered
                if (recovered != parsed) write(recovered)
            } catch (e: Exception) {
                corruptionReason = e.javaClass.simpleName
                store = PaymentStore(dailyTokenCap = initialCap ?: 0)
            }
        } else {
            store = PaymentStore(dailyTokenCap = initialCap ?: 0)
            if (initialCap != null) {
                try { write(store) } catch (e: Exception) { corruptionReason = e.javaClass.simpleName }
            }
        }
    }

    fun data(): PaymentStore = store
    fun cap(): Long = store.dailyTokenCap

    /** A pending row without sentAt never crossed the wire; one with sentAt is conservatively Unknown. */
    private fun recoverUnfinished(data: PaymentStore, now: Long): PaymentStore {
        var changed = false
        val recovered = data.operations.map { op ->
            if (op.state != "pending") return@map op
            changed = true
            if (op.sentAt != null) op.copy(
                state = "unknown", reasonCode = "recovered_pending_after_send", updatedAt = now
            ) else op.copy(
                state = "denied", reasonCode = "payment_not_sent", claimAmount = 0, unsettledAmount = 0, updatedAt = now
            )
        }
        return if (changed) data.copy(operations = recovered) else data
    }

    private fun write(value: PaymentStore) {
        val target = path.toPath()
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, ".payments-", ".json")
        try {
            Files.writeString(temp, json.encodeToString(value))
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun accountKey(ref: AccountRef) = "${ref.platform.value}:${ref.id}"
    private fun accountKeyString(value: String) = value

    private fun prune(data: PaymentStore, now: Long) =
        data.copy(charges = data.charges.filter { it.at > now - PAYMENT_WINDOW_MS })

    private fun kindOf(action: PaidAction): String = when (action) {
        PaidAction.TICKET -> "ticket"
        PaidAction.GROUP_MINUTE -> "group"
        PaidAction.SPY_MINUTE -> "private"
    }

    private fun spent(data: PaymentStore, now: Long): Long =
        data.charges.asSequence().filter { it.at > now - PAYMENT_WINDOW_MS }.sumOf { it.amount }

    private fun outstandingClaims(data: PaymentStore): Long = data.operations.sumOf { it.claimAmount }
    private fun budgetUsage(data: PaymentStore, now: Long): Long = spent(data, now) + outstandingClaims(data)

    private fun fits(data: PaymentStore, now: Long, amount: Long): Boolean {
        val cap = data.dailyTokenCap
        if (cap == 0L) return true
        val used = budgetUsage(data, now)
        return used < cap && amount > 0 && amount <= cap - used
    }

    private fun available(data: PaymentStore, ref: AccountRef): Long {
        val key = accountKey(ref)
        val tokens = data.accountBalances[key] ?: return 0
        val unsettled = data.operations.filter { it.accountKey == key }.sumOf { it.unsettledAmount }
        return (tokens - unsettled).coerceAtLeast(0)
    }

    private fun reconcileBalance(data: PaymentStore, ref: AccountRef, observed: Long): PaymentStore {
        val key = accountKey(ref)
        val previous = data.accountBalances[key]
        var drop = if (previous != null && observed < previous) previous - observed else 0L
        var operations = data.operations
        if (drop > 0) {
            val indices = operations.indices.filter { operations[it].accountKey == key && operations[it].unsettledAmount > 0 }
                .sortedWith(compareBy<Int>({ operations[it].createdAt }, { operations[it].operationId }))
            for (index in indices) {
                if (drop <= 0) break
                val op = operations[index]
                val dec = min(op.unsettledAmount, drop)
                if (dec > 0) {
                    operations = operations.toMutableList().also { it[index] = op.copy(unsettledAmount = op.unsettledAmount - dec) }
                    drop -= dec
                }
            }
        }
        return data.copy(operations = operations, accountBalances = data.accountBalances + (key to observed))
    }

    private fun currentOps(data: PaymentStore, ref: String, platform: String, nativeId: String, action: PaidAction? = null) =
        data.operations.filter {
            it.episodeRef == ref && it.platform == platform && it.nativeId == nativeId &&
                (action == null || it.action == action.name)
        }

    private fun blockers(data: PaymentStore, ref: String, platform: String, nativeId: String): Set<PaidAction> =
        currentOps(data, ref, platform, nativeId).asSequence()
            .filter { it.state != "denied" }
            .mapNotNull { runCatching { PaidAction.valueOf(it.action) }.getOrNull() }
            .toSet()

    private fun channelKey(channel: ChannelKey) = "${channel.platform.value}:${channel.nativeId}"

    fun currentEpisode(channel: ChannelKey): EpisodeState? = store.episodes[channelKey(channel)]

    /**
     * Updates the durable local episode generation from the latest trusted observation.
     * A restart while LIVE with the same access kind/paid kind stays on the same currentRef;
     * offline/ended evidence closes it and a later LIVE opens a new generation.
     */
    suspend fun observe(channel: ChannelKey, observation: BroadcastObservation, paidKind: String? = null): EpisodeInfo {
        if (!healthy) return EpisodeInfo(null, false, emptySet(), paidKind)
        val now = System.currentTimeMillis()
        var changed = false
        var info: EpisodeInfo? = null
        lock.withLock {
            val data = store
            val key = channelKey(channel)
            val existing = data.episodes[key]
            var next: EpisodeState? = existing
            when (observation.state) {
                LiveState.OFFLINE, LiveState.ENDED -> {
                    val updated = (existing ?: EpisodeState(key, channel.platform.value, channel.nativeId, 0, null)).copy(
                        lastState = observation.state.name, lastAccessKind = observation.accessKind,
                        lastOccurrence = observation.episode?.occurrence ?: existing?.lastOccurrence,
                        lastObservedAt = now, open = false
                    )
                    if (updated != existing) { next = updated; changed = true }
                }
                LiveState.LIVE -> {
                    val kindCompatible = existing == null || existing.lastAccessKind != "groupShow" ||
                        paidKind == null || existing.paidKind == null || existing.paidKind == paidKind
                    val same = existing != null && existing.open && existing.lastState == LiveState.LIVE.name &&
                        existing.lastAccessKind == observation.accessKind && kindCompatible
                    if (!same) {
                        val generation = (existing?.generation ?: 0) + 1
                        next = EpisodeState(
                            channelKey = key, platform = channel.platform.value, nativeId = channel.nativeId,
                            generation = generation, currentRef = "ep:${channel.platform.value}:${channel.nativeId}:g$generation",
                            lastState = LiveState.LIVE.name, lastAccessKind = observation.accessKind,
                            paidKind = paidKind, lastOccurrence = observation.episode?.occurrence,
                            lastObservedAt = now, open = true
                        )
                        changed = true
                    } else if (existing.lastObservedAt == 0L) {
                        next = existing.copy(lastObservedAt = now); changed = true
                    }
                }
                LiveState.UNKNOWN -> Unit
            }
            if (changed && next != null) {
                val updated = data.copy(episodes = data.episodes + (key to next))
                try { write(updated); store = updated } catch (e: Exception) { corruptionReason = e.javaClass.simpleName }
            }
            val ep = store.episodes[key]
            info = if (ep?.open == true && ep.currentRef != null) {
                val ref = ep.currentRef
                EpisodeInfo(ref, true, blockers(store, ref, channel.platform.value, channel.nativeId), ep.paidKind)
            } else EpisodeInfo(ep?.currentRef, false, emptySet(), ep?.paidKind)
        }
        return info!!
    }

    fun episodeInfo(channel: ChannelKey): EpisodeInfo {
        val data = store
        val ep = data.episodes[channelKey(channel)] ?: return EpisodeInfo(null, false, emptySet(), null)
        val ref = ep.currentRef
        return if (ep.open && ref != null) EpisodeInfo(ref, true, blockers(data, ref, channel.platform.value, channel.nativeId), ep.paidKind)
        else EpisodeInfo(ref, false, emptySet(), ep.paidKind)
    }

    /** Reads live balances for all selected accounts and reconciles unsettled oldest-first. */
    suspend fun refreshBalances(accounts: Collection<AccountRef>, reader: BalanceReader?) {
        if (!healthy || reader == null || accounts.isEmpty()) return
        val observed = mutableListOf<Pair<AccountRef, Long>>()
        for (account in accounts) {
            val tokens = try { reader.tokens(account) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (tokens != null && tokens > 0) observed.add(account to tokens)
        }
        if (observed.isEmpty()) return
        lock.withLock {
            if (!healthy) return
            var data = prune(store, clockNow())
            for ((account, tokens) in observed) data = reconcileBalance(data, account, tokens)
            if (data != store) save(data)
        }
    }

    private suspend fun save(data: PaymentStore) {
        try {
            write(data)
            store = data
        } catch (e: Exception) {
            corruptionReason = "persist_${e.javaClass.simpleName}"
            throw e
        }
    }

    fun planningContext(accounts: Collection<AccountRef>, channel: ChannelKey, paidKind: String?): PaymentPlanningContext {
        val data = store
        val ref = data.episodes[channelKey(channel)]?.takeIf { it.open }?.currentRef
        val blocked = if (ref != null) blockers(data, ref, channel.platform.value, channel.nativeId) else emptySet()
        val relevant = if (ref != null) currentOps(data, ref, channel.platform.value, channel.nativeId) else emptyList()
        // Any non-denied obligation for this episode/action means "adopt/continue the old
        // obligation", never "start a new purchase"; availability/fits belong to purchase only.
        val covered = relevant.asSequence().filter { it.state != "denied" }
            .mapNotNull { runCatching { PaidAction.valueOf(it.action) }.getOrNull() }.toSet()
        val exhausted = buildSet {
            for (account in accounts) {
                val denied = relevant.filter { it.accountId == account.id && it.state == "denied" }
                if (denied.any { it.reasonCode == "credentials_invalid" } ||
                    denied.count { it.reasonCode != "payment_retryable" } >= 2) add(account)
            }
        }
        return PaymentPlanningContext(
            ledgerHealthy = healthy,
            dailyTokenCap = data.dailyTokenCap,
            spent24h = spent(data, clockNow()),
            budgetUsed = budgetUsage(data, clockNow()),
            availableByAccount = accounts.associateWith { available(data, it) },
            blockedActions = blocked,
            coveredActions = covered,
            exhaustedAccounts = exhausted,
            paidShowKind = paidKind,
        )
    }

    private var clockOverride: (() -> Long)? = null
    private var bus: EventBus? = null
    private var tuningForLogs: Any? = null
    internal fun attach(bus: EventBus?, clock: (() -> Long)?) {
        this.bus = bus
        this.clockOverride = clock
    }
    private fun clockNow(): Long = clockOverride?.invoke() ?: System.currentTimeMillis()
    private fun nowInstant(now: Long): Instant = Instant.ofEpochMilli(now)

    private suspend fun emitState(op: PaymentOperation) {
        try {
            bus?.publish(PaymentStateChanged(
                roomId = op.roomId, platform = op.platform, episodeRef = op.episodeRef, occurrence = op.occurrence,
                action = runCatching { PaidAction.valueOf(op.action) }.getOrNull(), accountId = op.accountId,
                amount = op.amount, unit = runCatching { BillingUnit.valueOf(op.unit) }.getOrNull(),
                state = op.state, reasonCode = op.reasonCode, operationId = op.operationId,
            ))
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        log.info("payment roomId={} operationId={} action={} account={} amount={} state={} reason={}",
            op.roomId, op.operationId, op.action, op.accountId, op.amount, op.state, op.reasonCode)
    }

    /**
     * Reserves under the ledger lock (balance reconciliation + budget fits + pending persisted),
     * then sends exactly one permit to the platform and applies its result atomically.
     */
    suspend fun purchase(
        room: Room,
        quote: Quote,
        settingsVersion: Long,
        observationVersion: Long,
        selectedAccounts: Set<AccountRef>,
        executor: GrantExecutor?,
    ): PurchaseOutcome {
        if (executor == null) return PurchaseOutcome.Waiting("payment_disabled: no grant executor", retry = false)
        val now = clockNow()
        var pendingOp: PaymentOperation? = null
        var denial: PurchaseOutcome.Waiting? = null
        lock.withLock {
            if (!healthy) { denial = PurchaseOutcome.Waiting("needs_review: payment ledger is fail-closed", retry = true); return@withLock }
            val data0 = prune(store, now)
            val ep = data0.episodes[channelKey(quote.episode.channel)]
            val ref = ep?.takeIf { it.open }?.currentRef
            if (ref == null) { denial = PurchaseOutcome.Waiting("same_episode_purchase_blocked: episode not open", retry = true); return@withLock }
            if (quote.episode.channel != room.channel.key) { denial = PurchaseOutcome.Waiting("policy_changed: wrong channel", retry = false); return@withLock }
            if (quote.settingsVersion != settingsVersion || quote.observationVersion != observationVersion) {
                denial = PurchaseOutcome.Waiting("policy_changed: stale quote", retry = true); return@withLock
            }
            if (quote.validUntil != null && now >= quote.validUntil.toEpochMilli()) {
                denial = PurchaseOutcome.Waiting("quote_expired", retry = true); return@withLock
            }
            if (quote.account !in selectedAccounts) {
                denial = PurchaseOutcome.Waiting("no_account: account no longer selected", retry = false); return@withLock
            }
            val actionName = quote.action.name
            if (QuoteUnit(quote.action) != quote.unit) {
                denial = PurchaseOutcome.Waiting("price_unavailable: invalid billing unit", retry = true); return@withLock
            }
            val relevant = currentOps(data0, ref, quote.episode.channel.platform.value, quote.episode.channel.nativeId, quote.action)
            if (relevant.any { it.state != "denied" }) {
                denial = PurchaseOutcome.Waiting("same_episode_purchase_blocked", retry = true); return@withLock
            }
            if (relevant.any { it.state == "denied" && it.accountId == quote.account.id && it.reasonCode == "credentials_invalid" }) {
                denial = PurchaseOutcome.Waiting("credentials_invalid: account exhausted", retry = false); return@withLock
            }
            if (relevant.count { it.state == "denied" && it.accountId == quote.account.id && it.reasonCode != "payment_retryable" } >= 2) {
                denial = PurchaseOutcome.Waiting("payment_denied: account retry exhausted", retry = false); return@withLock
            }
            val reader = executor as? BalanceReader
            val tokens = try { reader?.tokens(quote.account) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (tokens == null || tokens <= 0) {
                denial = PurchaseOutcome.Waiting("insufficient_balance: balance unavailable", retry = true); return@withLock
            }
            var data = reconcileBalance(data0, quote.account, tokens)
            val avail = available(data, quote.account)
            if (avail < quote.amount) {
                if (data != store) { save(data) }
                denial = PurchaseOutcome.Waiting("insufficient_available: price=${quote.amount} available=$avail", retry = true); return@withLock
            }
            if (!fits(data, now, quote.amount)) {
                if (data != store) { save(data) }
                val remaining = if (data.dailyTokenCap == 0L) Long.MAX_VALUE else (data.dailyTokenCap - budgetUsage(data, now)).coerceAtLeast(0)
                denial = PurchaseOutcome.Waiting("daily_budget_spent: price=${quote.amount} remaining=$remaining", retry = true); return@withLock
            }
            val id = OperationCodec.newId(quote.episode.channel.platform, quote.episode.channel.nativeId, quote.action, quote.account.id)
            val op = PaymentOperation(
                operationId = id.value,
                businessKey = "${quote.episode.channel.platform.value}:${quote.episode.channel.nativeId}:$ref:$actionName",
                platform = quote.episode.channel.platform.value, nativeId = quote.episode.channel.nativeId,
                episodeRef = ref, action = actionName, accountId = quote.account.id,
                amount = quote.amount, unit = quote.unit.name, state = "pending", reasonCode = null,
                createdAt = now, updatedAt = now, sentAt = null, attemptCount = 1,
                unsettledAmount = quote.amount, claimAmount = quote.amount, roomId = room.id, occurrence = ep.lastOccurrence,
            )
            data = data.copy(operations = data.operations + op)
            save(data)
            pendingOp = op
        }
        val reserved = pendingOp ?: return denial ?: PurchaseOutcome.Waiting("payment_pending", retry = true)
        emitState(reserved)
        val permit = PurchasePermit(OperationId(reserved.operationId), quote)
        val result: GrantResult
        if (executor is TwoPhaseGrantExecutor) {
            val prepared: PurchasePreparation = try {
                executor.preparePurchase(permit)
            } catch (e: CancellationException) {
                // preparePurchase is contractually pre-wire: cancellation here proves nothing was sent.
                finalizePurchase(reserved, GrantResult.Denied("not_sent:cancelled_before_send"))
                throw e
            } catch (_: Exception) {
                PurchasePreparation.Failed(GrantResult.Denied("not_sent:prepare_failed"))
            }
            when (prepared) {
                is PurchasePreparation.Failed -> return finalizePurchase(reserved, prepared.result)
                is PurchasePreparation.Ready -> {
                    if (!currentCoroutineContext().isActive) {
                        finalizePurchase(reserved, GrantResult.Denied("not_sent:cancelled_before_send"))
                        throw CancellationException("cancelled before paid send")
                    }
                    if (markSent(reserved.operationId, clockNow()) == null) {
                        return PurchaseOutcome.Waiting("operation released before send", retry = false)
                    }
                    result = try {
                        executor.sendPurchase(permit, prepared)
                    } catch (e: CancellationException) {
                        GrantResult.Unknown(permit.operationId, "payment_unknown_cancelled")
                    } catch (_: Exception) {
                        GrantResult.Unknown(permit.operationId, "payment_unknown_exception")
                    }
                }
            }
        } else {
            if (markSent(reserved.operationId, clockNow()) == null) {
                return PurchaseOutcome.Waiting("operation released before send", retry = false)
            }
            result = try {
                executor.purchase(permit)
            } catch (e: CancellationException) {
                GrantResult.Unknown(permit.operationId, "payment_unknown_cancelled")
            } catch (_: Exception) {
                GrantResult.Unknown(permit.operationId, "payment_unknown_exception")
            }
        }
        return finalizePurchase(reserved, result)
    }

    /** Persists sentAt=sending under the ledger lock before any wire call. Null means admin released it first. */
    private suspend fun markSent(operationId: String, now: Long): PaymentOperation? {
        var marked: PaymentOperation? = null
        withContext(NonCancellable) {
            lock.withLock {
                val index = store.operations.indexOfFirst { it.operationId == operationId }
                if (index < 0) return@withLock
                val op = store.operations[index]
                if (op.state != "pending" || op.sentAt != null) return@withLock
                val next = op.copy(sentAt = now, updatedAt = now)
                val data = store.copy(operations = store.operations.toMutableList().also { it[index] = next })
                save(data)
                marked = next
            }
        }
        return marked
    }

    /** Always runs NonCancellable so cancellation/timeout cannot skip the Unknown/cleared outcome. */
    private suspend fun finalizePurchase(reserved: PaymentOperation, result: GrantResult): PurchaseOutcome =
        withContext(NonCancellable) {
            var outcome: PurchaseOutcome = PurchaseOutcome.Waiting("payment_pending", retry = true)
            var changedOp: PaymentOperation? = null
            lock.withLock {
                val finish = clockNow()
                var data = prune(store, finish)
                val index = data.operations.indexOfFirst { it.operationId == reserved.operationId }
                if (index < 0) return@withLock
                var op = data.operations[index]
                if (op.state != "pending") {
                    // clear/write-off/adoption already finalized this row; never overwrite its audit state.
                    outcome = PurchaseOutcome.Waiting("operation already ${op.state}", retry = spendGuard(op))
                    return@withLock
                }
                val hasCharge = data.charges.any { it.operationId == op.operationId }
                fun chargeFirst() {
                    val charge = PaymentCharge(finish, op.amount, kindOf(PaidAction.valueOf(op.action)), op.roomId, op.accountId, op.operationId)
                    data = data.copy(charges = data.charges + charge)
                }
                when (result) {
                    is GrantResult.Obtained -> {
                        op = op.copy(state = "obtained", reasonCode = null, sentAt = op.sentAt ?: finish, claimAmount = 0, seenAt = op.seenAt ?: finish, updatedAt = finish)
                        if (!hasCharge) chargeFirst()
                        outcome = PurchaseOutcome.Obtained(result.grant, activationFor(op, data.charges.any { it.operationId == op.operationId }))
                    }
                    is GrantResult.Waiting -> {
                        op = op.copy(state = "waiting", reasonCode = (result.reason.ifBlank { "paid_token_waiting" }).safeCode(), sentAt = op.sentAt ?: finish, claimAmount = 0, updatedAt = finish)
                        if (!hasCharge) chargeFirst()
                        outcome = PurchaseOutcome.Waiting(op.reasonCode ?: "paid_token_waiting", retry = true)
                    }
                    is GrantResult.Unknown -> {
                        op = op.copy(state = "unknown", reasonCode = (result.reason.ifBlank { "payment_unknown" }).safeCode(), sentAt = op.sentAt ?: finish, claimAmount = op.claimAmount.coerceAtLeast(op.amount), updatedAt = finish)
                        outcome = PurchaseOutcome.Waiting("payment_unknown: ${op.reasonCode}", retry = true)
                    }
                    is GrantResult.Denied -> {
                        val reason = result.reason
                        val sent = !reason.startsWith("not_sent:")
                        val code = when {
                            reason.startsWith("not_sent:") -> "payment_not_sent"
                            reason.startsWith("payment_retryable") || reason.startsWith("payment_transient") -> "payment_retryable"
                            reason.startsWith("credentials_invalid") -> "credentials_invalid"
                            else -> "payment_denied"
                        }
                        op = op.copy(
                            state = "denied", reasonCode = code, sentAt = if (sent) (op.sentAt ?: finish) else null,
                            claimAmount = 0, unsettledAmount = 0, updatedAt = finish
                        )
                        outcome = PurchaseOutcome.Waiting(reason.safeCode(), retry = true)
                    }
                }
                data = data.copy(operations = data.operations.toMutableList().also { it[index] = op })
                save(data)
                changedOp = op
            }
            changedOp?.let { emitState(it) }
            outcome
        }

    private fun spendGuard(op: PaymentOperation): Boolean = op.state !in setOf("denied", "cleared", "written_off")

    private fun QuoteUnit(action: PaidAction) = if (action == PaidAction.TICKET) BillingUnit.ONE_TIME else BillingUnit.PER_MINUTE
    private fun activationFor(op: PaymentOperation, charged: Boolean): PaymentActivation? {
        val action = runCatching { PaidAction.valueOf(op.action) }.getOrNull() ?: return null
        if (action == PaidAction.TICKET || !charged) return null
        return PaymentActivation(op.operationId, action, op.accountId, op.amount)
    }

    /**
     * Existing modelToken on an otherwise unpaid show: for per-minute paid kinds this is a
     * conservative first-minute charge. If this episode/action already owns an obligation,
     * it is adopted without a second charge or a new purchase.
     */
    suspend fun adoptExistingPaid(room: Room, quote: Quote, selectedAccounts: Set<AccountRef>, executor: GrantExecutor?): AdoptionOutcome {
        val now = clockNow()
        var outcome: AdoptionOutcome = AdoptionOutcome.Wait("payment_pending", retry = true)
        var changed: PaymentOperation? = null
        val actionName = quote.action.name
        lock.withLock {
            if (!healthy) { outcome = AdoptionOutcome.Wait("needs_review: payment ledger is fail-closed", retry = true); return@withLock }
            if (quote.account !in selectedAccounts) { outcome = AdoptionOutcome.Wait("no_account: account no longer selected", retry = false); return@withLock }
            var data = prune(store, now)
            val ep = data.episodes[channelKey(quote.episode.channel)]
            val ref = ep?.takeIf { it.open }?.currentRef ?: run {
                outcome = AdoptionOutcome.Wait("same_episode_purchase_blocked: episode not open", retry = true); return@withLock
            }
            val reader = executor as? BalanceReader
            val relevant = currentOps(data, ref, quote.episode.channel.platform.value, quote.episode.channel.nativeId, quote.action)
                .filter { it.state != "denied" }
            val existing = relevant.maxByOrNull { it.createdAt }
            if (existing != null) {
                val action = runCatching { PaidAction.valueOf(existing.action) }.getOrNull() ?: quote.action
                val terminal = existing.state in setOf("cleared", "written_off")
                val alreadyCharged = data.charges.any { it.operationId == existing.operationId }
                when {
                    alreadyCharged -> {
                        // (a) Old obligation already charged: reuse it, keep terminal audit states,
                        // never re-check current price/available/fits and never add a second charge.
                        var op = existing
                        if (!terminal && op.state in setOf("waiting", "unknown", "needs_review", "pending")) {
                            op = op.copy(state = "obtained", reasonCode = null, claimAmount = 0, seenAt = now, updatedAt = now)
                        } else if (op.claimAmount != 0L) {
                            op = op.copy(claimAmount = 0, updatedAt = now)
                        }
                        if (op != existing) {
                            data = data.copy(operations = data.operations.map { if (it.operationId == op.operationId) op else it })
                            save(data)
                            changed = op
                        }
                        outcome = AdoptionOutcome.Accepted(activationFor(op, true))
                    }
                    existing.claimAmount > 0 || existing.unsettledAmount > 0 -> {
                        // (b) This operation still holds its reservation (pending/unknown/needs_review):
                        // convert that same hold into the first-minute charge, without rechecking
                        // available/fits against itself and without adding unsettled twice.
                        val charge = PaymentCharge(now, existing.amount, kindOf(action), existing.roomId, existing.accountId, existing.operationId)
                        val op = existing.copy(
                            state = if (terminal) existing.state else "obtained",
                            reasonCode = if (terminal) existing.reasonCode else null,
                            claimAmount = 0, seenAt = now, updatedAt = now
                        )
                        data = data.copy(
                            charges = data.charges + charge,
                            operations = data.operations.map { if (it.operationId == op.operationId) op else it }
                        )
                        save(data)
                        changed = op
                        outcome = AdoptionOutcome.Accepted(activationFor(op, true))
                    }
                    else -> {
                        // (c) No reservation survives (for example a cleared, never-sent pending row):
                        // this is a fresh first-minute charge and must pass balance/budget checks once.
                        val tokens = try { reader?.tokens(quote.account) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        if (tokens == null || tokens <= 0) { outcome = AdoptionOutcome.Wait("insufficient_balance: balance unavailable", retry = true); return@withLock }
                        data = reconcileBalance(data, quote.account, tokens)
                        val avail = available(data, quote.account)
                        if (avail < existing.amount) {
                            if (data != store) save(data)
                            outcome = AdoptionOutcome.Wait("insufficient_available: price=${existing.amount} available=$avail", retry = true)
                            return@withLock
                        }
                        if (!fits(data, now, existing.amount)) {
                            if (data != store) save(data)
                            outcome = AdoptionOutcome.Wait("daily_budget_spent", retry = true)
                            return@withLock
                        }
                        val charge = PaymentCharge(now, existing.amount, kindOf(action), existing.roomId, existing.accountId, existing.operationId)
                        val op = existing.copy(
                            state = if (terminal) existing.state else "obtained",
                            reasonCode = if (terminal) existing.reasonCode else null,
                            claimAmount = 0, unsettledAmount = existing.unsettledAmount + existing.amount,
                            seenAt = now, updatedAt = now
                        )
                        data = data.copy(
                            charges = data.charges + charge,
                            operations = data.operations.map { if (it.operationId == op.operationId) op else it }
                        )
                        save(data)
                        changed = op
                        outcome = AdoptionOutcome.Accepted(activationFor(op, true))
                    }
                }
                return@withLock
            }
            val tokens = try { reader?.tokens(quote.account) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (tokens == null || tokens <= 0) { outcome = AdoptionOutcome.Wait("insufficient_balance: balance unavailable", retry = true); return@withLock }
            data = reconcileBalance(data, quote.account, tokens)
            val avail = available(data, quote.account)
            if (avail < quote.amount) {
                if (data != store) save(data)
                outcome = AdoptionOutcome.Wait("insufficient_available: price=${quote.amount} available=$avail", retry = true)
                return@withLock
            }
            if (!fits(data, now, quote.amount)) {
                if (data != store) save(data)
                outcome = AdoptionOutcome.Wait("daily_budget_spent: price=${quote.amount}", retry = true)
                return@withLock
            }
            val id = OperationCodec.newId(quote.episode.channel.platform, quote.episode.channel.nativeId, quote.action, quote.account.id)
            val op = PaymentOperation(
                operationId = id.value,
                businessKey = "${quote.episode.channel.platform.value}:${quote.episode.channel.nativeId}:$ref:$actionName",
                platform = quote.episode.channel.platform.value, nativeId = quote.episode.channel.nativeId,
                episodeRef = ref, action = actionName, accountId = quote.account.id, amount = quote.amount,
                unit = quote.unit.name, state = "obtained", reasonCode = "existing_paid_token",
                createdAt = now, updatedAt = now, sentAt = null, seenAt = now, attemptCount = 1,
                unsettledAmount = quote.amount, claimAmount = 0, roomId = room.id, occurrence = ep.lastOccurrence,
            )
            val charge = PaymentCharge(now, quote.amount, kindOf(quote.action), room.id, quote.account.id, op.operationId)
            data = data.copy(charges = data.charges + charge, operations = data.operations + op)
            save(data)
            changed = op
            outcome = AdoptionOutcome.Accepted(activationFor(op, true))
        }
        changed?.let { emitState(it) }
        return outcome
    }

    /** Slow read-only recovery for waiting/unknown/needs_review obligations through GrantExecutor.check. */
    suspend fun checkOutstanding(room: Room, info: EpisodeInfo, actions: Set<PaidAction>, executor: GrantExecutor?) {
        if (!healthy || executor == null || !info.open || info.currentRef == null) return
        val candidates = store.operations.filter {
            it.episodeRef == info.currentRef && it.platform == room.channel.key.platform.value &&
                it.nativeId == room.channel.key.nativeId && it.state in setOf("waiting", "unknown", "needs_review") &&
                (actions.isEmpty() || it.action in actions.map(PaidAction::name))
        }
        for (op in candidates) {
            val result = try { executor.check(OperationId(op.operationId)) } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
            if (result !is GrantResult.Obtained) continue
            val now = clockNow()
            var changed: PaymentOperation? = null
            lock.withLock {
                var data = prune(store, now)
                val index = data.operations.indexOfFirst { it.operationId == op.operationId }
                if (index < 0) return@withLock
                val cur = data.operations[index]
                if (cur.state in setOf("denied", "cleared", "written_off")) return@withLock
                var next = cur.copy(state = "obtained", reasonCode = null, claimAmount = 0, seenAt = now, updatedAt = now)
                if (data.charges.none { it.operationId == cur.operationId }) {
                    val action = runCatching { PaidAction.valueOf(cur.action) }.getOrNull() ?: return@withLock
                    data = data.copy(charges = data.charges + PaymentCharge(now, cur.amount, kindOf(action), cur.roomId, cur.accountId, cur.operationId))
                }
                data = data.copy(operations = data.operations.toMutableList().also { it[index] = next })
                save(data)
                changed = next
            }
            changed?.let { emitState(it) }
        }
    }

    suspend fun chargeMeter(operationId: String, amount: Long): String {
        if (amount <= 0) return "invalid"
        val now = clockNow()
        return lock.withLock {
            if (!healthy) return@withLock "needs_review"
            var data = prune(store, now)
            val index = data.operations.indexOfFirst { it.operationId == operationId }
            if (index < 0) return@withLock "invalid"
            val op = data.operations[index]
            if (op.state == "denied") return@withLock "invalid"
            if (!fits(data, now, amount)) {
                if (data != store) save(data)
                return@withLock "daily_budget_spent"
            }
            val action = runCatching { PaidAction.valueOf(op.action) }.getOrNull() ?: return@withLock "invalid"
            val charge = PaymentCharge(now, amount, kindOf(action), op.roomId, op.accountId, op.operationId)
            val next = op.copy(unsettledAmount = op.unsettledAmount + amount, updatedAt = now)
            data = data.copy(charges = data.charges + charge, operations = data.operations.toMutableList().also { it[index] = next })
            save(data)
            "charged"
        }
    }

    fun spentSnapshot(): SpentSnapshot {
        val data = prune(store, clockNow())
        val kinds = listOf("ticket", "group", "private").associateWith { kind -> data.charges.filter { it.kind == kind }.sumOf { it.amount } }
        return SpentSnapshot(spent(data, clockNow()), data.dailyTokenCap, kinds)
    }

    suspend fun setDailyCap(cap: Long) {
        require(cap >= 0) { "cap must be non-negative" }
        if (!healthy) throw PaymentAdminException(409, "payment ledger is fail-closed")
        lock.withLock {
            val next = prune(store, clockNow()).copy(dailyTokenCap = cap)
            save(next)
        }
    }

    private fun adminFields(operationId: String, reason: String, operator: String): Triple<String, String, String> {
        if (operationId.isBlank()) throw PaymentAdminException(400, "operationId is required")
        if (reason.isBlank()) throw PaymentAdminException(400, "reason is required")
        val op = operator.trim().ifBlank { "api" }.take(80)
        return Triple(operationId.trim(), reason.trim().take(500), op)
    }

    suspend fun clear(operationId: String, reason: String, operator: String): JsonObject {
        val (id, why, by) = adminFields(operationId, reason, operator)
        val now = clockNow()
        var out: PaymentOperation? = null
        var changed: PaymentOperation? = null
        var chargeToAdd: PaymentCharge? = null
        lock.withLock {
            if (!healthy) throw PaymentAdminException(409, "payment ledger is fail-closed")
            var data = prune(store, now)
            val index = data.operations.indexOfFirst { it.operationId == id }
            if (index < 0) throw PaymentAdminException(404, "unknown operationId")
            val op = data.operations[index]
            val allowed = when (op.state) {
                "pending" -> op.sentAt == null
                "unknown", "needs_review" -> true
                else -> false
            }
            if (!allowed) throw PaymentAdminException(409, "operation state ${op.state} cannot be cleared")
            val provenUnsent = op.state == "pending" && op.sentAt == null
            val hasCharge = data.charges.any { it.operationId == id }
            var next = op.copy(
                state = "cleared", reasonCode = "cleared", clearedAt = now, clearedBy = by, clearReason = why,
                claimAmount = 0, unsettledAmount = 0, updatedAt = now
            )
            if (!provenUnsent && !hasCharge) {
                val action = runCatching { PaidAction.valueOf(op.action) }.getOrNull()
                if (action != null) {
                    chargeToAdd = PaymentCharge(now, op.amount, kindOf(action), op.roomId, op.accountId, id)
                    data = data.copy(charges = data.charges + chargeToAdd)
                }
            }
            data = data.copy(operations = data.operations.toMutableList().also { it[index] = next })
            save(data)
            out = next
        }
        out?.let { emitState(it) }
        return buildJsonObject {
            put("cleared", true); put("operationId", id); put("state", "cleared")
            put("clearedAt", now); put("clearedBy", by); put("reason", why)
            put("budgetChargeRetained", chargeToAdd != null || out?.let { op -> store.charges.any { it.operationId == op.operationId } } == true)
        }
    }

    suspend fun writeOff(operationId: String, reason: String, operator: String): JsonObject {
        val (id, why, by) = adminFields(operationId, reason, operator)
        val now = clockNow()
        var out: PaymentOperation? = null
        lock.withLock {
            if (!healthy) throw PaymentAdminException(409, "payment ledger is fail-closed")
            val data = prune(store, now)
            val index = data.operations.indexOfFirst { it.operationId == id }
            if (index < 0) throw PaymentAdminException(404, "unknown operationId")
            val op = data.operations[index]
            if (op.state !in setOf("waiting", "obtained")) throw PaymentAdminException(409, "operation state ${op.state} cannot be written off")
            val next = op.copy(
                state = "written_off", reasonCode = "written_off", writtenOffAt = now, writtenOffBy = by,
                writeOffReason = why, updatedAt = now
            )
            val updated = data.copy(operations = data.operations.toMutableList().also { it[index] = next })
            save(updated); out = next
        }
        out?.let { emitState(it) }
        return buildJsonObject {
            put("writtenOff", true); put("operationId", id); put("state", "written_off")
            put("writtenOffAt", now); put("writtenOffBy", by); put("reason", why)
            put("unsettledAmountRetained", out?.unsettledAmount ?: 0)
        }
    }

    suspend fun reconcile(operationId: String, reason: String, operator: String, remainingUnsettled: Long?): JsonObject {
        val (id, why, by) = adminFields(operationId, reason, operator)
        val remaining = remainingUnsettled ?: 0L
        if (remaining < 0) throw PaymentAdminException(400, "remainingUnsettled must be non-negative")
        val now = clockNow()
        var out: PaymentOperation? = null
        lock.withLock {
            if (!healthy) throw PaymentAdminException(409, "payment ledger is fail-closed")
            val data = prune(store, now)
            val index = data.operations.indexOfFirst { it.operationId == id }
            if (index < 0) throw PaymentAdminException(404, "unknown operationId")
            val op = data.operations[index]
            if (op.unsettledAmount <= 0) throw PaymentAdminException(409, "operation has no unsettled amount")
            if (op.state !in setOf("waiting", "obtained", "unknown", "needs_review", "written_off")) {
                throw PaymentAdminException(409, "operation state ${op.state} cannot be reconciled")
            }
            if (remaining > op.unsettledAmount) throw PaymentAdminException(400, "remainingUnsettled exceeds current unsettledAmount")
            val next = op.copy(
                unsettledAmount = remaining, reconciledAt = now, reconciledBy = by, reconcileReason = why, updatedAt = now
            )
            val updated = data.copy(operations = data.operations.toMutableList().also { it[index] = next })
            save(updated); out = next
        }
        val op = out!!
        try {
            bus?.publish(PaymentReconciled(op.roomId, op.platform, op.episodeRef, runCatching { PaidAction.valueOf(op.action) }.getOrNull(), op.accountId, op.operationId, remaining, by, why))
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        log.info("payment reconcile operationId={} remainingUnsettled={} operator={}", id, remaining, by)
        return buildJsonObject {
            put("reconciled", true); put("operationId", id); put("state", op.state)
            put("remainingUnsettled", remaining); put("reconciledAt", now); put("operator", by); put("reason", why)
            put("unsettledAmount", op.unsettledAmount)
        }
    }

    fun viewFor(room: Room): PaymentView? {
        val data = store
        val channel = room.channel.key
        val ep = data.episodes[channelKey(channel)]
        val liveRef = ep?.takeIf { it.open }?.currentRef
        val candidates = data.operations.filter { it.platform == channel.platform.value && it.nativeId == channel.nativeId }
        val chosen = (if (liveRef != null) candidates.filter { it.episodeRef == liveRef } else emptyList()).maxByOrNull { it.updatedAt }
            ?: candidates.maxByOrNull { it.updatedAt }
        val spentNow = spent(prune(data, clockNow()), clockNow())
        if (chosen == null) return null
        val blocked = liveRef != null && chosen.episodeRef == liveRef && chosen.state != "denied" &&
            blockers(data, liveRef, channel.platform.value, channel.nativeId).contains(runCatching { PaidAction.valueOf(chosen.action) }.getOrNull())
        return PaymentView(
            state = chosen.state,
            action = chosen.action,
            amount = chosen.amount,
            unit = chosen.unit,
            cap = data.dailyTokenCap,
            spent = spentNow,
            reasonCode = if (blocked) "same_episode_purchase_blocked" else chosen.reasonCode,
            needsReview = !healthy || chosen.state in setOf("unknown", "needs_review") || blocked,
            operationId = chosen.operationId,
            unsettledAmount = chosen.unsettledAmount,
            clearAllowed = healthy && ((chosen.state == "pending" && chosen.sentAt == null) || chosen.state in setOf("unknown", "needs_review")),
            writeOffAllowed = healthy && chosen.state in setOf("waiting", "obtained"),
            reconcileAllowed = healthy && chosen.unsettledAmount > 0 && chosen.state in setOf("waiting", "obtained", "unknown", "needs_review", "written_off"),
        )
    }

    private fun String.safeCode(): String = replace('\n', ' ').replace('\r', ' ').take(160)
    companion object {
        private val log = LoggerFactory.getLogger(PaymentLedger::class.java)
        fun parseNonNegativeLong(raw: String): Long {
            require(raw.isNotEmpty() && raw.all(Char::isDigit)) { "must be a non-negative integer" }
            return raw.toLongOrNull() ?: throw IllegalArgumentException("value out of range")
        }
    }
}

/** Runtime-owned facade; holds no global state and exposes only safe operations. */
class PaymentCoordinator(val ledger: PaymentLedger, bus: EventBus? = null, clock: (() -> Long)? = null) {
    init { ledger.attach(bus, clock) }
    val healthy get() = ledger.healthy
    val corruptionReason get() = ledger.corruptionReason
    suspend fun observe(room: Room, observation: BroadcastObservation, paidKind: String?) = ledger.observe(room.channel.key, observation, paidKind)
    suspend fun refreshBalances(accounts: Set<AccountRef>, executor: GrantExecutor?) = ledger.refreshBalances(accounts, executor as? BalanceReader)
    suspend fun checkOutstanding(room: Room, info: EpisodeInfo, actions: Set<PaidAction>, executor: GrantExecutor?) = ledger.checkOutstanding(room, info, actions, executor)
    fun planningContext(accounts: Set<AccountRef>, room: Room, paidKind: String?) = ledger.planningContext(accounts, room.channel.key, paidKind)
    suspend fun purchase(room: Room, quote: Quote, settingsVersion: Long, observationVersion: Long, selectedAccounts: Set<AccountRef>, executor: GrantExecutor?) =
        ledger.purchase(room, quote, settingsVersion, observationVersion, selectedAccounts, executor)
    suspend fun adoptExistingPaid(room: Room, quote: Quote, selectedAccounts: Set<AccountRef>, executor: GrantExecutor?) =
        ledger.adoptExistingPaid(room, quote, selectedAccounts, executor)
    suspend fun chargeMeter(operationId: String, amount: Long) = ledger.chargeMeter(operationId, amount)
    fun spentSnapshot() = ledger.spentSnapshot()
    suspend fun setDailyCap(cap: Long) = ledger.setDailyCap(cap)
    suspend fun clear(operationId: String, reason: String, operator: String = "api") = ledger.clear(operationId, reason, operator)
    suspend fun writeOff(operationId: String, reason: String, operator: String = "api") = ledger.writeOff(operationId, reason, operator)
    suspend fun reconcile(operationId: String, reason: String, operator: String = "api", remainingUnsettled: Long? = null) =
        ledger.reconcile(operationId, reason, operator, remainingUnsettled)
    fun episodeInfo(channel: ChannelKey) = ledger.episodeInfo(channel)
    fun viewFor(room: Room) = ledger.viewFor(room)
    fun snapshot() = ledger.data()
}
