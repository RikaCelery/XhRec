package github.rikacelery.v3.platform

import kotlinx.coroutines.flow.Flow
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
    val previews: PreviewProvider? get() = null
    fun validatePolicy(policy: JsonObject) {
        require(policy.isEmpty()) { "Unsupported access policy" }
    }
    fun validateSourceOptions(options: JsonObject) {
        require(options.isEmpty()) { "Unsupported source options" }
    }
    val events: PlatformEventSource? get() = null
}
fun interface PreviewProvider { suspend fun snapshot(channel: ChannelKey): ByteArray? }
fun interface ChannelResolver { suspend fun resolve(input: String): ChannelRef }
fun interface BroadcastMonitor { suspend fun read(channel: ChannelKey): BroadcastObservation }
fun interface PlatformEventSource { fun observe(channels: Set<ChannelKey>): Flow<BroadcastObservation> }
@kotlinx.serialization.Serializable
enum class LiveState { LIVE, OFFLINE, ENDED, UNKNOWN }
data class BroadcastObservation(val channel: ChannelKey, val state: LiveState, val observedAt: Instant, val version: Long? = null, val episode: EpisodeKey? = null, val accessKind: String? = null)

data class AccessRequest(val channel: ChannelKey, val episode: EpisodeKey, val accounts: Set<AccountRef>, val observationVersion: Long, val settingsVersion: Long,
    val policy: JsonObject = JsonObject(emptyMap()), val accessKind: String? = null
) {
    init { require(episode.channel == channel && accounts.all { it.platform == channel.platform }) }
}
data class GrantRef(val episode: EpisodeKey, val account: AccountRef?) {
    init { require(account == null || account.platform == episode.channel.platform) }
}
sealed interface AccessDecision {
    data class Reuse(val grant: GrantRef) : AccessDecision
    data object JoinFree : AccessDecision
    data class Wait(val reason: String) : AccessDecision
    data class Denied(val reason: String) : AccessDecision
}
fun interface AccessPlanner { suspend fun plan(request: AccessRequest): AccessDecision }
interface GrantExecutor { suspend fun joinFree(request: AccessRequest): GrantRef? }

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
