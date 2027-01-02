package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.ChannelKey
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChaturbateEventSourceTest {
    @Test
    fun `ably message frame maps native room event to channel and sidecar type`() {
        val key = ChannelKey(CHATURBATE_PLATFORM_ID, "nanabigbobo")
        val raw = """{"action":15,"channel":"room:grouped:GGPMJ55:3","messages":[{"name":"x","data":"{\"_topic\":\"RoomMessageTopic\",\"message\":\"hello\",\"from_username\":\"viewer\"}"}]}"""
        val event = ChaturbateEventSource.parseAblyFrame(raw, mapOf("GGPMJ55" to key)).single()
        assertEquals(key, event.channel)
        assertEquals("RoomMessageTopic", event.type)
        assertEquals("hello", event.data["message"]?.jsonPrimitive?.content)
        assertEquals("viewer", event.data["from_username"]?.jsonPrimitive?.content)
    }

    @Test
    fun `ably non-message frames and other room channels are ignored`() {
        val key = ChannelKey(CHATURBATE_PLATFORM_ID, "nanabigbobo")
        assertTrue(ChaturbateEventSource.parseAblyFrame("""{"action":11,"channel":"room:grouped:GGPMJ55:3"}""", mapOf("GGPMJ55" to key)).isEmpty())
        val other = """{"action":15,"channel":"room:grouped:OTHER:3","messages":[{"data":"{\"_topic\":\"RoomMessageTopic\"}"}]}"""
        assertTrue(ChaturbateEventSource.parseAblyFrame(other, mapOf("GGPMJ55" to key)).isEmpty())
    }

    @Test
    fun `event token request includes room topics and returns ably channels`() = runBlocking {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { req: HttpRequestData ->
            requests += "${req.method.value} ${req.url.encodedPath}"
            when {
                req.url.encodedPath.endsWith("/alice/") -> respond(
                    "<script>csrftoken: 'csrf123'</script>",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString())
                )
                req.url.encodedPath.endsWith("/push_service/auth/") -> {
                    val body = req.body.toByteArray().decodeToString()
                    assertTrue("RoomMessageTopic%23RoomMessageTopic%3AUID123" in body)
                    assertTrue("RoomTipAlertTopic%23RoomTipAlertTopic%3AUID123" in body)
                    assertTrue("broadcaster_uid" in body)
                    respond(
                        """{"token":"jwt-token","channels":{"RoomMessageTopic#RoomMessageTopic:UID123":"room:grouped:UID123:3"},"settings":{"host":"realtime.pa.highwebmedia.com","fallback_hosts":["fallback.pa.highwebmedia.com"]}}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    )
                }
                else -> error("unexpected request ${req.method.value} ${req.url}")
            }
        })
        val provider = object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun impersonated(key: String, expectSuccess: Boolean, cookieJarKey: String): HttpClient = client
        }
        val api = ChaturbateApiClient(ChaturbateHosts.DEFAULT, httpClientProvider = provider)
        val auth = assertNotNull(api.fetchAblyAuth("alice", listOf("UID123")))
        assertEquals("jwt-token", auth.token)
        assertEquals("realtime.pa.highwebmedia.com", auth.host)
        assertEquals(listOf("fallback.pa.highwebmedia.com"), auth.fallbackHosts)
        assertEquals("room:grouped:UID123:3", auth.channels["RoomMessageTopic#RoomMessageTopic:UID123"])
        assertEquals(listOf("GET /alice/", "POST /push_service/auth/"), requests)
        assertTrue(ChaturbateEventSource.ROOM_TOPICS.containsAll(listOf("RoomMessageTopic", "RoomTipAlertTopic", "RoomTipGoalProgressTopic")))
        val url = ChaturbateEventSource.defaultAblyUrl("realtime.pa.highwebmedia.com", "jwt-token")
        assertTrue(url.startsWith("wss://realtime.pa.highwebmedia.com/?"))
        assertTrue("access_token=jwt-token" in url)
        assertFalse(" " in url)
        api.close()
        client.close()
    }

    @Test
    fun `room uid is parsed from primary room context`() = runBlocking {
        val client = HttpClient(MockEngine { req: HttpRequestData ->
            assertTrue(req.url.encodedPath.endsWith("/api/chatvideocontext/alice/"))
            respond(
                """{"room_status":"public","hls_source":"https://example.invalid/live.m3u8","room_uid":"UID123","broadcaster_username":"alice"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            )
        })
        val provider = object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun impersonated(key: String, expectSuccess: Boolean, cookieJarKey: String): HttpClient = client
        }
        val api = ChaturbateApiClient(ChaturbateHosts.DEFAULT, httpClientProvider = provider)
        assertEquals("UID123", api.fetchRoomUid("alice"))
        api.close()
        client.close()
    }
}
