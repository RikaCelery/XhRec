package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.BroadcastObservation
import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.platform.PlatformLiveMessage
import github.rikacelery.v3.platform.PlatformEventSource
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HostFailover
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class XHamsterLiveEventSource(
    private val hosts: XHamsterLiveHosts,
    private val apiClient: XHamsterLiveApiClient,
    private val episodeTracker: EpisodeTracker,
    private val versionGen: AtomicLong,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val wsUrlBuilder: (String) -> String = { host -> "wss://$host/connection/websocket" },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Pace subscribe frames: the server silently drops a fast burst beyond its per-connection budget. */
    private val subscribeChannelDelayMs: Long = 25
) : PlatformEventSource {
    private val failover = HostFailover(hosts.webSocketHosts)
    fun updateHosts(next: XHamsterLiveHosts) = failover.updateHosts(next.webSocketHosts)

    private val seq = AtomicInteger(0)

    private fun subscribeStream(channels: Set<ChannelKey>, topics: List<String>): Flow<String> = channelFlow {
        if (channels.isEmpty()) return@channelFlow
        val token = apiClient.fetchGuestWsToken()
        val host = failover.currentHost() ?: throw IOException("no WebSocket host configured")
        val client = httpClientProvider.proxied("xhlive_ws", http1 = true)
        var frames = 0
        try {
            client.webSocket(wsUrlBuilder(host)) {
                send(Frame.Text("""{"connect":{"token":"$token","name":"js"},"id":${seq.incrementAndGet()}}"""))
                for ((index, channel) in channels.withIndex()) {
                    for (topic in topics) {
                        send(Frame.Text("""{"subscribe":{"channel":"$topic@${channel.nativeId}"},"id":${seq.incrementAndGet()}}"""))
                    }
                    if (index < channels.size - 1 && subscribeChannelDelayMs > 0) delay(subscribeChannelDelayMs)
                }
                for (frame in incoming) {
                    frames++
                    if (frame !is Frame.Text) continue
                    val text = frame.readText()
                    if (text == "{}") {
                        send(Frame.Text("{}"))
                        continue
                    }
                    for (line in text.lines()) {
                        if (line.isBlank()) continue
                        send(line)
                    }
                }
            }
            if (frames == 0) {
                failover.markFailure(host)
                throw IOException("WebSocket closed without frames")
            }
            failover.markSuccess(host)
        } catch (e: IOException) {
            failover.markFailure(host)
            throw e
        }
    }.flowOn(ioDispatcher)

    override fun observe(channels: Set<ChannelKey>): Flow<BroadcastObservation> =
        subscribeStream(channels, STATUS_TOPICS).transform { line ->
            for (obs in parsePushFrame(line, channels, episodeTracker, versionGen)) emit(obs)
        }

    override fun observeMessages(channels: Set<ChannelKey>): Flow<PlatformLiveMessage> =
        subscribeStream(channels, RECORDING_TOPICS).mapNotNull { line -> parseMessageFrame(line, channels) }

    companion object {
        val STATUS_TOPICS = listOf(
            "broadcastChanged",
            "modelStatusChanged",
            "broadcastStarted",
            "broadcastStopped",
            "streamChanged",
            "broadcastSettingsChanged"
        )

        /**
         * Full topic set v1 subscribed while a room was recording. These feed the `.event`
         * sidecar used by external cutters; idle rooms only need STATUS_TOPICS.
         */
        val RECORDING_TOPICS = listOf(
            "userBanned", "broadcastChanged", "streamChanged",
            "newChatMessage", "newTip", "userJoined", "userLeft",
            "broadcastStarted", "broadcastStopped", "broadcastSettingsChanged",
            "modelShowed", "modelChanged", "moodChanged", "goalUpdated",
            "lovenseLevelChanged", "lovenseStatus", "modelAwayChanged",
            "groupShow",
            "modelDiscountActivated", "modelStatusChanged", "topicChanged",
            "tipMenuUpdated", "goalChanged", "userUpdated",
            "interactiveToyStatusChanged", "deleteChatMessages",
            "tipMenuLanguageDetected", "fanClubUpdated", "modelAppUpdated",
            "newKing",
            "privateStartedV3", "privateEndedV3"
        )

        internal fun parseMessageFrame(rawLine: String, subscribed: Set<ChannelKey>): PlatformLiveMessage? {
            val json = runCatching { Json.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: return null
            val push = json["push"]?.jsonObject ?: return null
            val channelField = push["channel"]?.jsonPrimitive?.contentOrNull ?: return null
            val topic = channelField.substringBefore("@")
            val nativeId = channelField.substringAfter("@", "")
            val key = subscribed.firstOrNull { it.nativeId == nativeId } ?: return null
            val data = push["pub"]?.jsonObject?.get("data")?.jsonObject ?: return null
            return PlatformLiveMessage(key, topic, data)
        }

        internal fun parsePushFrame(
            rawLine: String,
            subscribed: Set<ChannelKey>,
            tracker: EpisodeTracker,
            versionGen: AtomicLong,
            now: Instant = Instant.now()
        ): List<BroadcastObservation> {
            val json = runCatching { Json.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: return emptyList()
            val push = json["push"]?.jsonObject ?: return emptyList()
            val channelField = push["channel"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
            val topic = channelField.substringBefore("@")
            val nativeId = channelField.substringAfter("@", "")
            val key = subscribed.firstOrNull { it.nativeId == nativeId } ?: return emptyList()
            val data = push["pub"]?.jsonObject?.get("data")?.jsonObject ?: return emptyList()
            val rawStatus = when (topic) {
                "broadcastChanged", "modelStatusChanged" ->
                    data["status"]?.jsonPrimitive?.contentOrNull
                        ?: data["model"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
                        ?: "offline"
                "broadcastStopped" -> "off"
                else -> return emptyList()
            }
            return listOf(tracker.observe(key, rawStatus, observedAt = now, version = versionGen.incrementAndGet()))
        }
    }
}
