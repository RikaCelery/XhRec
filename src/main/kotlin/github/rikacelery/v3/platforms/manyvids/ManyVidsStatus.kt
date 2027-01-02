package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.platform.BroadcastObservation
import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.platform.EpisodeKey
import github.rikacelery.v3.platform.LiveState
import org.jsoup.Jsoup
import java.time.Instant

data class ManyVidsRoom(
    val slug: String,
    val displayName: String,
    val roomState: String?,
    val streamingState: String?
) {
    val live: Boolean
        get() = roomState.equals("ONLINE", ignoreCase = true) &&
            streamingState?.trim()?.lowercase()?.let { it.isNotEmpty() && it != "offline" && it != "ended" } == true

    val accessKind: String?
        get() = streamingState?.trim()?.lowercase()?.takeIf { live && it.isNotEmpty() }

    val liveState: LiveState
        get() = if (live) LiveState.LIVE else LiveState.OFFLINE
}

object ManyVidsPageParser {
    private val roomStatePattern = Regex("\"roomState\"\\s*:\\s*\"([^\"]+)\"")
    private val streamingStatePattern = Regex("\"streamingState\"\\s*:\\s*\"([^\"]+)\"")

    fun parse(slug: String, html: String): ManyVidsRoom {
        val title = Jsoup.parse(html).title()
        // The live page bundles contain the unauthorized-page string as ordinary JS,
        // so only treat it as a not-found signal when there is also no room title.
        if (html.contains("NEXT_HTTP_ERROR_FALLBACK;404") ||
            html.contains("NEXT_HTTP_ERROR_FALLBACK;403") ||
            (title.isBlank() && html.contains("You're not authorized to access this page."))
        ) {
            throw ModelNotFoundException("manyvids channel not found: $slug")
        }
        val displayName = title.substringBefore(" Live Cam Show").trim().ifEmpty { slug }
        // The Next.js RSC payload may quote its JSON with backslashes. Normalizing
        // quotes lets the same small parser handle live, cached and plain HTML.
        val normalized = if (html.contains("\\\"")) html.replace("\\\"", "\"") else html
        val roomState = roomStatePattern.find(normalized)?.groupValues?.get(1)
        val streamingState = streamingStatePattern.find(normalized)?.groupValues?.get(1)
        return ManyVidsRoom(slug, displayName, roomState, streamingState)
    }
}

/** Tracks live episode identity separately for each public/private streaming state. */
class ManyVidsEpisodeTracker {
    private data class Slot(
        var lastAccessKind: String? = null,
        var sequence: Long = 0L,
        var currentEpisode: EpisodeKey? = null
    )

    private val slots = mutableMapOf<ChannelKey, Slot>()

    @Synchronized
    fun observe(
        channel: ChannelKey,
        room: ManyVidsRoom,
        observedAt: Instant = Instant.now(),
        version: Long? = null
    ): BroadcastObservation {
        val state = room.liveState
        val kind = room.accessKind
        val slot = slots.getOrPut(channel) { Slot() }
        val episode = if (state == LiveState.LIVE) {
            val existing = slot.currentEpisode
            if (existing != null && slot.lastAccessKind == kind) {
                existing
            } else {
                val next = EpisodeKey(channel, "${kind ?: "live"}-${++slot.sequence}")
                slot.lastAccessKind = kind
                next.also { slot.currentEpisode = it }
            }
        } else {
            slot.lastAccessKind = kind
            slot.currentEpisode = null
            null
        }
        return BroadcastObservation(
            channel = channel,
            state = state,
            observedAt = observedAt,
            version = version,
            episode = episode,
            accessKind = kind
        )
    }
}
