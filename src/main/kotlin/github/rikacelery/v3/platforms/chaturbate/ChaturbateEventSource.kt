package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.BroadcastObservation
import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.platform.PlatformEventSource
import github.rikacelery.v3.platform.PlatformLiveMessage
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Chaturbate live events over Ably. Event topics are authorized per room by
 * `push_service/auth/`; the resulting token is scoped to the requested room channels.
 */
class ChaturbateEventSource(
    private val apiClient: ChaturbateApiClient,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val wsUrlBuilder: (String, String) -> String = { host, token -> defaultAblyUrl(host, token) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PlatformEventSource {
    override fun observe(channels: Set<ChannelKey>): Flow<BroadcastObservation> = emptyFlow()

    override fun observeMessages(channels: Set<ChannelKey>): Flow<PlatformLiveMessage> = channelFlow {
        if (channels.isEmpty()) return@channelFlow
        val roomsByUid = linkedMapOf<String, ChannelKey>()
        for (channel in channels) {
            val uid = apiClient.fetchRoomUid(channel.nativeId) ?: continue
            roomsByUid[uid] = channel
        }
        if (roomsByUid.isEmpty()) return@channelFlow
        val auth = apiClient.fetchAblyAuth(channels.first().nativeId, roomsByUid.keys) ?: return@channelFlow
        val ablyChannels = auth.channels.values.distinct()
        if (ablyChannels.isEmpty()) return@channelFlow
        val client = httpClientProvider.proxied("cb_realtime", http1 = true, expectSuccess = true)
        var connected = false
        var lastError: Exception? = null
        for (host in (listOf(auth.host) + auth.fallbackHosts).distinct()) {
            try {
                client.webSocket(wsUrlBuilder(host, auth.token)) {
                    for (channel in ablyChannels) {
                        send(Frame.Text(buildJsonObject {
                            put("action", 10)
                            put("channel", channel)
                            putJsonObject("params") {}
                            put("flags", 327680)
                        }.toString()))
                    }
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val raw = frame.readText()
                        val json = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
                        when (json["action"]?.jsonPrimitive?.intOrNull) {
                            0 -> send(Frame.Text("""{"action":0}"""))
                            4, 11, 12 -> connected = true
                            6, 7, 8, 9 -> throw IOException("Ably connection closed/error")
                            15 -> {
                                connected = true
                                for (msg in parseAblyFrame(raw, roomsByUid)) send(msg)
                            }
                        }
                    }
                }
                if (connected) return@channelFlow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Chaturbate event connection failed")
    }.flowOn(ioDispatcher)

    companion object {
        val ROOM_TOPICS = listOf(
            "RoomMessageTopic",
            "RoomTipAlertTopic",
            "RoomStatusTopic",
            "RoomSettingsTopic",
            "RoomEnterLeaveTopic",
            "RoomFanClubJoinedTopic",
            "RoomPurchaseTopic",
            "RoomShortcodeTopic",
            "RoomTipGoalUpdateTopic",
            "RoomTipGoalProgressTopic",
            "RoomTipMenuTopic",
            "RoomTitleChangeTopic",
        )

        internal fun defaultAblyUrl(host: String, token: String): String {
            val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.toString())
            return "wss://$host/?access_token=$encoded&format=json&heartbeats=true&v=3&agent=ably-js%2F2.12.0%20browser&remainPresentFor=5000"
        }

        /**
         * Extract CB event objects from an Ably MESSAGE frame. The native CB topic id becomes the
         * event `type` and the complete CB payload is kept as `data`.
         */
        internal fun parseAblyFrame(
            rawLine: String,
            roomsByUid: Map<String, ChannelKey>,
        ): List<PlatformLiveMessage> {
            val json = runCatching { Json.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: return emptyList()
            if (json["action"]?.jsonPrimitive?.intOrNull != 15) return emptyList()
            val channelName = json["channel"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
            val parts = channelName.split(':')
            val channel = roomsByUid.entries.firstOrNull { it.key in parts }?.value ?: return emptyList()
            val messages = json["messages"] as? JsonArray ?: return emptyList()
            return messages.mapNotNull { element ->
                val envelope = element as? JsonObject ?: return@mapNotNull null
                val data = when (val raw = envelope["data"]) {
                    is JsonObject -> raw
                    is JsonPrimitive -> raw.contentOrNull?.let { content ->
                        runCatching { Json.parseToJsonElement(content).jsonObject }.getOrNull()
                    }
                    else -> null
                } ?: return@mapNotNull null
                val type = data["_topic"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: envelope["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                PlatformLiveMessage(channel, type, data)
            }
        }
    }
}
