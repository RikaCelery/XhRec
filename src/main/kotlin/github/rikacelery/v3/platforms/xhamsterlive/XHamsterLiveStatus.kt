package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.BroadcastObservation
import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.platform.EpisodeKey
import github.rikacelery.v3.platform.LiveState
import java.time.Instant

object XHamsterLiveStatus {
    const val PUBLIC = "public"
    const val GROUP_SHOW = "groupShow"
    const val P2P_SHOW = "p2p"
    const val P2P_VOICE_SHOW = "p2pVoice"

    val P2P_VARIANTS = setOf(P2P_SHOW, P2P_VOICE_SHOW)
    val PRIVATE_VARIANTS = setOf("private", "virtualPrivate") + P2P_VARIANTS
    val OFFLINE_VARIANTS = setOf("off", "offline", "idle")

    fun isPublic(status: String): Boolean = status == PUBLIC
    fun isGroupShow(status: String): Boolean = status == GROUP_SHOW
    fun isOffline(status: String): Boolean = status in OFFLINE_VARIANTS
    fun isP2p(status: String): Boolean = status in P2P_VARIANTS
    fun isPrivate(status: String): Boolean =
        status.isNotEmpty() && !isPublic(status) && !isGroupShow(status) && !isOffline(status)

    fun toLiveState(rawStatus: String): LiveState = when {
        rawStatus.isBlank() -> LiveState.UNKNOWN
        isOffline(rawStatus) -> LiveState.OFFLINE
        else -> LiveState.LIVE
    }

    fun toAccessKind(rawStatus: String): String? = when {
        rawStatus.isBlank() -> null
        isPublic(rawStatus) -> PUBLIC
        isGroupShow(rawStatus) -> GROUP_SHOW
        isP2p(rawStatus) -> rawStatus
        isPrivate(rawStatus) -> "private"
        else -> rawStatus
    }
}

enum class FreeSpyVerdict(val wire: String) {
    Granted("granted"),
    NoSubscription("no-subscription"),
    SubscriptionInactive("subscription-inactive"),
    NoBenefit("no-benefit"),
    BenefitInactive("benefit-inactive");

    val granted: Boolean get() = this == Granted
}

enum class PaidShowKind(val wire: String) {
    TICKET("ticket"),
    PER_MINUTE("perMinute");

    companion object {
        fun fromWire(value: String?): PaidShowKind? = when (value?.trim()?.lowercase()) {
            "ticket" -> TICKET
            "perminute", "group" -> PER_MINUTE
            else -> null
        }
    }
}

/** Tracks live episode boundaries per channel across polling and push updates. */
class EpisodeTracker {
    private data class Slot(
        var lastAccessKind: String? = null,
        var sequence: Long = 0L,
        var currentEpisode: EpisodeKey? = null
    )

    private val slots = mutableMapOf<ChannelKey, Slot>()

    @Synchronized
    fun observe(
        channel: ChannelKey,
        rawStatus: String,
        observedAt: Instant = Instant.now(),
        version: Long? = null
    ): BroadcastObservation {
        val state = XHamsterLiveStatus.toLiveState(rawStatus)
        val accessKind = XHamsterLiveStatus.toAccessKind(rawStatus)
        val slot = slots.getOrPut(channel) { Slot() }
        val episode = when (state) {
            LiveState.LIVE -> {
                val existing = slot.currentEpisode
                if (existing != null && slot.lastAccessKind == accessKind) {
                    existing
                } else {
                    slot.sequence++
                    slot.lastAccessKind = accessKind
                    EpisodeKey(channel, "${accessKind ?: "live"}-${slot.sequence}").also {
                        slot.currentEpisode = it
                    }
                }
            }
            LiveState.OFFLINE, LiveState.ENDED -> {
                slot.lastAccessKind = accessKind
                slot.currentEpisode = null
                null
            }
            LiveState.UNKNOWN -> null
        }
        return BroadcastObservation(
            channel = channel,
            state = state,
            observedAt = observedAt,
            version = version,
            episode = episode,
            accessKind = accessKind
        )
    }
}
