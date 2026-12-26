package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.BroadcastObservation
import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.platform.EpisodeKey
import github.rikacelery.v3.platform.LiveState
import java.time.Instant

object ChaturbateStatus {
    const val PUBLIC = "public"
    const val PRIVATE = "private"
    const val GROUP = "group"
    const val HIDDEN = "hidden"
    const val AWAY = "away"
    const val OFFLINE = "offline"
    const val PASSWORD = "password protected"

    private val PRIVATE_VARIANTS = setOf(PRIVATE, HIDDEN, PASSWORD)
    private val OFFLINE_VARIANTS = setOf(OFFLINE, AWAY)

    private fun normalized(rawStatus: String): String = rawStatus.trim().lowercase()

    fun isPublic(rawStatus: String): Boolean = normalized(rawStatus) == PUBLIC
    fun isGroup(rawStatus: String): Boolean = normalized(rawStatus) == GROUP
    fun isOffline(rawStatus: String): Boolean = normalized(rawStatus) in OFFLINE_VARIANTS
    fun isPrivate(rawStatus: String): Boolean = normalized(rawStatus) in PRIVATE_VARIANTS

    fun toLiveState(rawStatus: String): LiveState = when {
        rawStatus.isBlank() -> LiveState.UNKNOWN
        isOffline(rawStatus) -> LiveState.OFFLINE
        else -> LiveState.LIVE
    }

    fun toAccessKind(rawStatus: String): String? {
        val norm = normalized(rawStatus)
        return when {
            norm.isEmpty() -> null
            norm == PUBLIC -> PUBLIC
            norm == GROUP -> GROUP
            norm in PRIVATE_VARIANTS -> PRIVATE
            norm in OFFLINE_VARIANTS -> OFFLINE
            else -> norm
        }
    }
}

/** Tracks live episode boundaries per channel across polling updates. */
class ChaturbateEpisodeTracker {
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
        val state = ChaturbateStatus.toLiveState(rawStatus)
        val accessKind = ChaturbateStatus.toAccessKind(rawStatus)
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
