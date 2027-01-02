package github.rikacelery.v3.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import java.time.Instant

interface PlatformAdapter {
    val id: PlatformId
    suspend fun close() {}
    val channels: ChannelResolver
    val media: MediaSourceResolver
    val broadcasts: BroadcastMonitor? get() = null
    val access: AccessPlanner? get() = null
    val grants: GrantExecutor? get() = null
    /** Account refs used when a room has no explicit account selection. */
    fun defaultAccounts(): Set<AccountRef> = emptySet()
    /** Explicit room accounts win; otherwise inherit the adapter default. */
    fun effectiveAccounts(selected: Set<AccountRef>): Set<AccountRef> =
        selected.ifEmpty { defaultAccounts() }
    val previews: PreviewProvider? get() = null
    /** Static avatar/fallback illustration used when no live preview sample exists. */
    val avatars: AvatarProvider? get() = null
    fun validatePolicy(policy: JsonObject) {
        require(policy.isEmpty()) { "Unsupported access policy" }
    }
    fun validateSourceOptions(options: JsonObject) {
        require(options.isEmpty()) { "Unsupported source options" }
    }
    val events: PlatformEventSource? get() = null
    /** Runtime-only paid-show classification; never persisted into RoomSettings. */
    suspend fun paidShowKind(channel: ChannelKey): String? = null
    /** Periodic keep-alive for active recording sessions; adapters without heartbeats ignore it. */
    suspend fun heartbeatActiveSessions(activeChannels: Set<ChannelKey>) {}
    /** Drop in-memory tokens/leases for a removed or deactivated room; never touches the ledger. */
    fun revokeRoom(channel: ChannelKey) {}
}
fun interface PreviewProvider { suspend fun snapshot(channel: ChannelKey): ByteArray? }
fun interface AvatarProvider { suspend fun avatar(channel: ChannelKey): ByteArray? }
fun interface ChannelResolver { suspend fun resolve(input: String): ChannelRef }
fun interface BroadcastMonitor { suspend fun read(channel: ChannelKey): BroadcastObservation }
data class PlatformLiveMessage(val channel: ChannelKey, val type: String, val data: JsonObject)
fun interface PlatformEventSource {
    fun observe(channels: Set<ChannelKey>): Flow<BroadcastObservation>
    /** Full live messages for active recordings; adapters without message support emit none. */
    fun observeMessages(channels: Set<ChannelKey>): Flow<PlatformLiveMessage> = emptyFlow()
}
@kotlinx.serialization.Serializable
enum class LiveState { LIVE, OFFLINE, ENDED, UNKNOWN }
data class BroadcastObservation(val channel: ChannelKey, val state: LiveState, val observedAt: Instant, val version: Long? = null, val episode: EpisodeKey? = null, val accessKind: String? = null)

@JvmInline value class OperationId(val value: String)
enum class PaidAction { TICKET, GROUP_MINUTE, SPY_MINUTE }
enum class BillingUnit { ONE_TIME, PER_MINUTE }
data class PaidOperationDescriptor(val platform: PlatformId, val nativeId: String, val action: PaidAction, val accountId: String)
/** Encodes only routing identifiers (never credentials) in the public OperationId. */
object OperationCodec {
    private val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    private val decoder = java.util.Base64.getUrlDecoder()
    fun newId(platform: PlatformId, nativeId: String, action: PaidAction, accountId: String): OperationId {
        val raw = listOf("v1", platform.value, nativeId, action.name, accountId, java.util.UUID.randomUUID().toString()).joinToString("|")
        return OperationId("xho_" + encoder.encodeToString(raw.encodeToByteArray()))
    }
    fun decode(id: OperationId): PaidOperationDescriptor? {
        if (!id.value.startsWith("xho_")) return null
        return try {
            val parts = String(decoder.decode(id.value.removePrefix("xho_"))).split("|")
            if (parts.size < 5 || parts[0] != "v1") return null
            PaidOperationDescriptor(PlatformId(parts[1]), parts[2], PaidAction.valueOf(parts[3]), parts[4])
        } catch (_: Exception) {
            null
        }
    }
}

data class Quote(
    val id: String,
    val episode: EpisodeKey,
    val action: PaidAction,
    val account: AccountRef,
    val amount: Long,
    val unit: BillingUnit,
    val validUntil: Instant?,
    val settingsVersion: Long,
    val observationVersion: Long,
) {
    init {
        require(id.isNotBlank() && amount > 0)
        require((action == PaidAction.TICKET) == (unit == BillingUnit.ONE_TIME))
    }
}
data class PurchasePermit(val operationId: OperationId, val quote: Quote)
sealed interface GrantResult {
    data class Obtained(val grant: GrantRef) : GrantResult
    data class Waiting(val operationId: OperationId, val reason: String) : GrantResult
    data class Denied(val reason: String) : GrantResult
    data class Unknown(val operationId: OperationId, val reason: String) : GrantResult
}
sealed interface FreeJoinResult {
    data class Obtained(val grant: GrantRef) : FreeJoinResult
    data class Waiting(val reason: String) : FreeJoinResult
    data class Denied(val reason: String) : FreeJoinResult
}
/** Split paid transport so the ledger can durably mark "sending" between preparation and the wire. */
sealed interface PurchasePreparation {
    data class Ready(val handle: Any? = null) : PurchasePreparation
    data class Failed(val result: GrantResult) : PurchasePreparation
}
interface TwoPhaseGrantExecutor : GrantExecutor {
    /** Must not send the paid request. Only prepares CSRF/host state or proves it cannot be sent. */
    suspend fun preparePurchase(permit: PurchasePermit): PurchasePreparation
    /** Performs the single paid request; cancellation after the wire call begins must return Unknown. */
    suspend fun sendPurchase(permit: PurchasePermit, ready: PurchasePreparation.Ready): GrantResult
}

/** Read-only payment facts supplied by the runtime-owned ledger to an adapter's planner. */
data class PaymentPlanningContext(
    val ledgerHealthy: Boolean = true,
    val dailyTokenCap: Long = 0,
    val spent24h: Long = 0,
    val budgetUsed: Long = spent24h,
    val availableByAccount: Map<AccountRef, Long> = emptyMap(),
    val blockedActions: Set<PaidAction> = emptySet(),
    val coveredActions: Set<PaidAction> = emptySet(),
    val exhaustedAccounts: Set<AccountRef> = emptySet(),
    val paidShowKind: String? = null,
)
/** Optional capability on a platform's GrantExecutor for runtime-side balance reads. */
interface BalanceReader { suspend fun tokens(account: AccountRef): Long? }

data class AccessRequest(val channel: ChannelKey, val episode: EpisodeKey, val accounts: Set<AccountRef>, val observationVersion: Long, val settingsVersion: Long,
    val policy: JsonObject = JsonObject(emptyMap()), val accessKind: String? = null,
    val payment: PaymentPlanningContext? = null
) {
    init { require(episode.channel == channel && accounts.all { it.platform == channel.platform }) }
}
data class GrantRef(val episode: EpisodeKey, val account: AccountRef?) {
    init { require(account == null || account.platform == episode.channel.platform) }
}
sealed interface AccessDecision {
    data class Reuse(val grant: GrantRef, val paid: Quote? = null) : AccessDecision
    data object JoinFree : AccessDecision
    data class Purchase(val quote: Quote) : AccessDecision
    data class Wait(val reason: String, val retry: Boolean = true) : AccessDecision
    data class Denied(val reason: String) : AccessDecision
}
fun interface AccessPlanner { suspend fun plan(request: AccessRequest): AccessDecision }
interface GrantExecutor {
    suspend fun joinFree(request: AccessRequest): FreeJoinResult = FreeJoinResult.Denied("unsupported")
    suspend fun purchase(permit: PurchasePermit): GrantResult = GrantResult.Denied("unsupported")
    suspend fun check(operation: OperationId): GrantResult = GrantResult.Denied("unsupported")
}

data class SourceRequest(val channel: ChannelKey, val quality: String, val grant: GrantRef? = null, val observation: BroadcastObservation? = null,
    val options: JsonObject = JsonObject(emptyMap())) {
    init {
        require(grant == null || grant.episode.channel == channel)
        require(observation == null || observation.channel == channel)
    }
}
fun interface MediaSourceResolver { suspend fun resolve(request: SourceRequest): SourceResult }
sealed interface SourceResult {
    data class Available(val source: MediaSource) : SourceResult
    data class Unavailable(val reason: String) : SourceResult
}
class PlatformRegistry(adapters: Iterable<PlatformAdapter>) {
    private val entries: Map<PlatformId, PlatformAdapter>
    init {
        val list = adapters.toList()
        require(list.map { it.id }.toSet().size == list.size) { "duplicate platform ID" }
        entries = list.associateBy { it.id }
    }
    suspend fun close() {
        var failure: Exception? = null
        for (adapter in entries.values) {
            try {
                adapter.close()
            } catch (e: Exception) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }

    val ids: Set<PlatformId> get() = entries.keys.toSet()
    operator fun get(id: PlatformId): PlatformAdapter? = entries[id]
    fun require(id: PlatformId): PlatformAdapter = entries[id] ?: throw IllegalArgumentException("unknown platform: ${id.value}")
}
