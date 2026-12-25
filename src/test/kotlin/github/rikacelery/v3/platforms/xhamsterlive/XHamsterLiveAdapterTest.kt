package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.*
import github.rikacelery.v3.exceptions.DeletedException
import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.exceptions.RenameException
import github.rikacelery.v3.hooks.EventHook
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class XHamsterLiveAdapterTest {
    @TempDir lateinit var dir: File
    private val key = XHamsterLiveConfig.DEFAULT_DECRYPT_KEY
    private val account = XHamsterLiveAccount("main", 99L, "viewer", "sid=secret-cookie")

    private fun mockProvider(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClientProvider {
        val engine = MockEngine(handler)
        val client = HttpClient(engine) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
        }
    }

    private fun MockRequestHandleScope.jsonResponse(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

    private fun adapter(
        config: XHamsterLiveConfig = XHamsterLiveConfig(
            accounts = listOf(account),
            spyTokenPollDelay = 1.milliseconds,
            spyTokenPollRetryDelay = 1.milliseconds
        ),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ) = XHamsterLiveAdapter(config = config, httpClientProvider = mockProvider(handler))

    @Test
    fun `ServiceLoader discovers XHamsterLiveAdapter`() {
        val loaded = ServiceLoader.load(PlatformAdapter::class.java).toList()
        assertTrue(loaded.any { it.id == XHAMSTERLIVE_PLATFORM_ID && it is XHamsterLiveAdapter })
    }

    @Test
    fun `access policy validates keys and boolean types`() {
        XHamsterLiveAccessPolicy.validate(buildJsonObject {
            put("recordPublic", true)
            put("recordFreeSpy", false)
            put("autoPayTicket", false)
            put("autoPaySpy", false)
        })
        assertFailsWith<IllegalArgumentException> {
            XHamsterLiveAccessPolicy.validate(buildJsonObject { put("unknown", true) })
        }
        assertFailsWith<IllegalArgumentException> {
            XHamsterLiveAccessPolicy.validate(buildJsonObject { put("recordPublic", "true") })
        }
        assertFailsWith<IllegalArgumentException> {
            XHamsterLiveAccessPolicy.validate(buildJsonObject { put("recordPublic", 1) })
        }
        assertFalse(account.toString().contains("secret-cookie"))
    }

    @Test
    fun `channel resolver handles slug url numeric id and 404 domain errors`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/user-ids/alice") -> jsonResponse("""{"id":42}""")
                req.url.encodedPath.endsWith("/broadcasts/42") -> jsonResponse("""{"item":{"username":"Alice_Live","status":"public"}}""")
                req.url.encodedPath.endsWith("/models/77/cam") -> jsonResponse("""{"user":{"user":{"username":"Bob"}}}""")
                req.url.encodedPath.endsWith("/broadcasts/101") -> jsonResponse("""{"description":"Model has new name: newName=alice2"}""", HttpStatusCode.NotFound)
                req.url.encodedPath.endsWith("/broadcasts/102") -> jsonResponse("""{"description":"model already deleted"}""", HttpStatusCode.NotFound)
                req.url.encodedPath.endsWith("/broadcasts/103") -> jsonResponse("""{"description":"Entity Model not found"}""", HttpStatusCode.NotFound)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertEquals(ChannelRef(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42"), "Alice_Live"), a.channels.resolve("alice"))
        assertEquals(ChannelRef(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42"), "Alice_Live"), a.channels.resolve("https://xhamsterlive.com/alice?ref=1"))
        assertEquals(ChannelRef(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "77"), "Bob"), a.channels.resolve("77"))

        val api = XHamsterLiveApiClient(XHamsterLiveHosts.DEFAULT, mockProvider { req ->
            when (req.url.encodedPath.substringAfterLast("/")) {
                "101" -> jsonResponse("""{"description":"Model has new name: newName=alice2"}""", HttpStatusCode.NotFound)
                "102" -> jsonResponse("""{"description":"model already deleted"}""", HttpStatusCode.NotFound)
                else -> jsonResponse("""{"description":"Entity Model not found"}""", HttpStatusCode.NotFound)
            }
        })
        assertEquals("alice2", assertFailsWith<RenameException> { api.fetchBroadcastInfo("101") }.newName)
        assertFailsWith<DeletedException> { api.fetchBroadcastInfo("102") }
        assertFailsWith<ModelNotFoundException> { api.fetchBroadcastInfo("103") }
        a.close()
    }

    @Test
    fun `broadcast monitor and episode tracker track state transitions`() = runTest {
        val statuses = ArrayDeque(listOf("public", "public", "private", "virtualPrivate", "off", "p2p", "public"))
        val a = adapter {
            val s = statuses.removeFirst()
            jsonResponse("""{"item":{"status":"$s"}}""")
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val o1 = a.broadcasts.read(ch)
        val o2 = a.broadcasts.read(ch)
        val o3 = a.broadcasts.read(ch)
        val o4 = a.broadcasts.read(ch)
        val o5 = a.broadcasts.read(ch)
        val o6 = a.broadcasts.read(ch)
        val o7 = a.broadcasts.read(ch)

        assertEquals(LiveState.LIVE, o1.state)
        assertEquals("public", o1.accessKind)
        assertEquals(o1.episode, o2.episode)
        assertEquals("private", o3.accessKind)
        assertNotEquals(o1.episode, o3.episode)
        assertEquals(o3.episode, o4.episode)
        assertEquals(LiveState.OFFLINE, o5.state)
        assertNull(o5.episode)
        assertEquals(LiveState.OFFLINE, o6.state)
        assertEquals(LiveState.LIVE, o7.state)
        assertNotEquals(o1.episode, o7.episode)
        a.close()
    }

    @Test
    fun `access planner and grant executor handle public group and private free spy`() = runTest {
        val spyCalls = AtomicInteger(0)
        val camCalls = AtomicInteger(0)
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") ->
                    jsonResponse("""{"initial":{"client":{"csrfToken":"t1","csrfTimestamp":"123"}}}""")
                req.url.encodedPath.endsWith("/spy") && req.method == HttpMethod.Put -> {
                    spyCalls.incrementAndGet()
                    jsonResponse("""{}""")
                }
                req.url.encodedPath.endsWith("/models/42/cam") -> {
                    val call = camCalls.incrementAndGet()
                    if (call == 1) {
                        // private existing token
                        jsonResponse("""{"cam":{"modelToken":"existing-tok"}}""")
                    } else if (call == 2) {
                        // private free spy granted, no token yet
                        jsonResponse("""{"cam":{"userFanClub":{"subscription":{"status":"active","tier":"gold"},"benefits":[{"id":"freeSpying","tiers":{"gold":{"isActive":true}}}]}}}""")
                    } else if (call == 3) {
                        // poll returns token after joinFree
                        jsonResponse("""{"cam":{"modelToken":"spy-tok"}}""")
                    } else {
                        // no subscription
                        jsonResponse("""{"cam":{"userFanClub":{"subscription":null}}}""")
                    }
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val ep = EpisodeKey(ch, "private-1")
        val accounts = setOf(account.ref())

        // public allowed / denied
        assertIs<AccessDecision.Reuse>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, accessKind = "public"))
        )
        assertIs<AccessDecision.Denied>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, buildJsonObject { put("recordPublic", false) }, "public"))
        )
        // existing token reuse
        val reused = assertIs<AccessDecision.Reuse>(
            a.access.plan(AccessRequest(ch, ep, accounts, 2, 1, accessKind = "private"))
        )
        assertEquals(account.ref(), reused.grant.account)
        // free spy -> JoinFree -> joinFree() polls and gets grant
        assertIs<AccessDecision.JoinFree>(
            a.access.plan(AccessRequest(ch, ep, accounts, 3, 1, accessKind = "private"))
        )
        val granted = assertNotNull(a.grants.joinFree(AccessRequest(ch, ep, accounts, 3, 1, accessKind = "private")))
        assertEquals(account.ref(), granted.account)
        assertEquals(1, spyCalls.get())
        // no subscription -> Denied
        val denied = assertIs<AccessDecision.Denied>(
            a.access.plan(AccessRequest(ch, ep, accounts, 4, 1, accessKind = "private"))
        )
        assertTrue(denied.reason.contains("no-subscription"))
        // group show without existing grant -> Denied
        assertIs<AccessDecision.Denied>(
            a.access.plan(AccessRequest(ch, ep, accounts, 5, 1, accessKind = "groupShow"))
        )
        a.close()
    }

    @Test
    fun `preview provider returns bytes only for public shows`() = runTest {
        val statuses = ArrayDeque(listOf("public", "private"))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/broadcasts/42") ->
                    jsonResponse("""{"item":{"status":"${statuses.removeFirst()}","snapshotTimestamp":1234,"modelId":42}}""")
                req.url.encodedPath.contains("/thumbs/1234/42") ->
                    respond(jpeg, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        assertContentEquals(jpeg, a.previews.snapshot(ch))
        assertNull(a.previews.snapshot(ch))
        a.close()
    }

    @Test
    fun `event source parses broadcastChanged modelStatusChanged and broadcastStopped`() {
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val tracker = EpisodeTracker()
        val version = AtomicLong(0L)

        val o1 = XHamsterLiveEventSource.parsePushFrame(
            """{"push":{"channel":"broadcastChanged@42","pub":{"data":{"status":"public"}}}}""",
            setOf(ch), tracker, version
        ).single()
        assertEquals(LiveState.LIVE, o1.state)
        assertEquals("public", o1.accessKind)

        val o2 = XHamsterLiveEventSource.parsePushFrame(
            """{"push":{"channel":"modelStatusChanged@42","pub":{"data":{"model":{"status":"private"}}}}}""",
            setOf(ch), tracker, version
        ).single()
        assertEquals(LiveState.LIVE, o2.state)
        assertEquals("private", o2.accessKind)
        assertNotEquals(o1.episode, o2.episode)

        val o3 = XHamsterLiveEventSource.parsePushFrame(
            """{"push":{"channel":"broadcastStopped@42","pub":{"data":{}}}}""",
            setOf(ch), tracker, version
        ).single()
        assertEquals(LiveState.OFFLINE, o3.state)

        // unrelated channel ignored
        assertTrue(
            XHamsterLiveEventSource.parsePushFrame(
                """{"push":{"channel":"broadcastChanged@999","pub":{"data":{"status":"public"}}}}""",
                setOf(ch), tracker, version
            ).isEmpty()
        )
    }

    @Test
    fun `end to end RecorderRuntime records mouflon segments re-resolves on 403 and records 404 gap`() = runBlocking {
        val enc1 = MouflonDecrypter.encode("QdsH2dA1G46tXepO", key).reversed()
        val enc2 = MouflonDecrypter.encode("iRAiezcS7w4MfUvZ", key).reversed()
        val enc3 = MouflonDecrypter.encode("AbCdEfGhIjKlMnOp", key).reversed()
        val mediaPoll = AtomicInteger(0)
        val masterCalls = AtomicInteger(0)
        val events = java.util.Collections.synchronizedList(mutableListOf<Any>())

        val a = XHamsterLiveAdapter(
            config = XHamsterLiveConfig(),
            httpClientProvider = mockProvider { req ->
                val path = req.url.encodedPath
                when {
                    path.endsWith("/user-ids/xhlive-e2e-model") -> jsonResponse("""{"id":42}""")
                    path.endsWith("/broadcasts/42") -> jsonResponse("""{"item":{"username":"xhlive-e2e-model","status":"public"}}""")
                    path.endsWith("/master/42_auto.m3u8") -> {
                        masterCalls.incrementAndGet()
                        respond(
                            """
                            #EXTM3U
                            #EXT-X-MOUFLON:PSCH:v2:${XHamsterLiveConfig.DEFAULT_PKEY}
                            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,FRAME-RATE=30.000
                            https://media-hls.doppiocdn.org/hls/42/720p.m3u8
                            """.trimIndent(),
                            HttpStatusCode.OK
                        )
                    }
                    path.endsWith("/720p.m3u8") -> {
                        when (mediaPoll.incrementAndGet()) {
                            1 -> respond(
                                """
                                #EXTM3U
                                #EXT-X-MAP:URI="init.mp4"
                                #EXT-X-MOUFLON:URI:42_1_${enc1}_1779960801.mp4
                                42_1_hidden_1779960801.mp4
                                """.trimIndent(),
                                HttpStatusCode.OK
                            )
                            2 -> respond("forbidden", HttpStatusCode.Forbidden)
                            else -> respond(
                                """
                                #EXTM3U
                                #EXT-X-MAP:URI="init.mp4"
                                #EXT-X-MOUFLON:URI:42_2_${enc2}_1779960802.mp4
                                42_2_hidden_1779960802.mp4
                                #EXT-X-MOUFLON:URI:42_3_${enc3}_1779960803.mp4
                                42_3_hidden_1779960803.mp4
                                #EXT-X-ENDLIST
                                """.trimIndent(),
                                HttpStatusCode.OK
                            )
                        }
                    }
                    path.endsWith("/init.mp4") -> respond("INIT".encodeToByteArray(), HttpStatusCode.OK)
                    path.contains("42_1_QdsH2dA1G46tXepO_") -> respond("SEG1".encodeToByteArray(), HttpStatusCode.OK)
                    path.contains("42_2_iRAiezcS7w4MfUvZ_") -> respond("missing", HttpStatusCode.NotFound)
                    path.contains("42_3_AbCdEfGhIjKlMnOp_") -> respond("SEG3".encodeToByteArray(), HttpStatusCode.OK)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
        val tuning = github.rikacelery.v3.data.RuntimeTuning(
            playlistPollInterval = 10.milliseconds,
            sessionStallTimeout = 2.seconds
        )
        val runtime = RecorderRuntime(PlatformRegistry(listOf(a)), config, scope, tuning, minOutputBytes = 0)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                events.add(event)
                return event
            }
        })
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(
                AddRoom(XHAMSTERLIVE_PLATFORM_ID, "xhlive-e2e-model", RoomSettings(requirements = RecordingRequirements(requireResume = true)))
            )
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                while (events.filterIsInstance<FileReady>().size < 2) delay(10)
            }
            val files = events.filterIsInstance<FileReady>().map { it.file.readText() }
            assertEquals(listOf("INITSEG1", "INITSEG3"), files)
            assertEquals(2, masterCalls.get())
            assertTrue(events.any { it is SegmentGapDetected })
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }
}
