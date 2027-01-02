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
import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import github.rikacelery.v3.platforms.hls.fmp4InitSegment
import github.rikacelery.v3.utils.CdnSelector
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Collections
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

    private fun mockProvider(
        evicted: MutableList<String>? = null,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClientProvider {
        val engine = MockEngine(handler)
        val client = HttpClient(engine) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun evict(key: String) { evicted?.add(key) }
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
        evicted: MutableList<String>? = null,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ) = XHamsterLiveAdapter(config = config, httpClientProvider = mockProvider(evicted, handler))

    @Test
    fun `default accounts prefer explicit flags and fall back to the sole configured account`() {
        val only = XHamsterLiveAdapter(XHamsterLiveConfig(accounts = listOf(account)))
        assertEquals(setOf(account.ref()), only.defaultAccounts())
        assertEquals(setOf(account.ref()), only.effectiveAccounts(emptySet()))

        val flagged = XHamsterLiveAccount("backup", 100L, "backup", "cookie")
        val multiple = XHamsterLiveAdapter(XHamsterLiveConfig(accounts = listOf(account, flagged.copy(default = true))))
        assertEquals(setOf(flagged.ref()), multiple.defaultAccounts())
        assertEquals(setOf(account.ref()), multiple.effectiveAccounts(setOf(account.ref())))

        val unflagged = XHamsterLiveAdapter(XHamsterLiveConfig(accounts = listOf(account, flagged)))
        assertEquals(emptySet(), unflagged.defaultAccounts())
        assertEquals(emptySet(), unflagged.effectiveAccounts(emptySet()))
    }

    @Test
    fun `favorites use selected account and updated host without leaking cookies into name lookup`() = runTest {
        val account = XHamsterLiveAccount("local", 42, "alice", "private-cookie")
        val provider = mockProvider { request ->
            assertEquals("new.example", request.url.host)
            when (request.url.encodedPath) {
                "/api/front/users/42/favorites" -> {
                    assertEquals(account.cookie, request.headers[HttpHeaders.Cookie])
                    jsonResponse("""{"modelIds":[17,17]}""")
                }
                "/api/front/v2/models/17/cam" -> {
                    assertNull(request.headers[HttpHeaders.Cookie])
                    jsonResponse("""{"user":{"user":{"username":"room"}}}""")
                }
                else -> error("Unexpected path")
            }
        }
        val adapter = XHamsterLiveAdapter(XHamsterLiveConfig(accounts = listOf(account)), provider)
        try {
            adapter.updateHosts(buildJsonObject {
                put("platformHosts", kotlinx.serialization.json.JsonArray(listOf(
                    kotlinx.serialization.json.JsonPrimitive("new.example")
                )))
            })
            assertEquals(emptyList(), adapter.favoriteIds(listOf(4L)))
            assertEquals(listOf(17L), adapter.favoriteIds(listOf(42L)))
            assertEquals("room", adapter.favoriteName(17))
        } finally {
            adapter.close()
        }
    }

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
        assertEquals(LiveState.LIVE, o6.state)
        assertEquals("p2p", o6.accessKind)
        assertNotNull(o6.episode)
        assertNotEquals(o3.episode, o6.episode)
        assertEquals(LiveState.LIVE, o7.state)
        assertNotEquals(o1.episode, o7.episode)
        a.close()
    }

    @Test
    fun `exclusive private p2p is live but never planned or charged`() = runTest {
        val statuses = ArrayDeque(listOf("p2p", "p2pVoice"))
        val requests = AtomicInteger()
        val a = adapter {
            requests.incrementAndGet()
            jsonResponse("""{"item":{"status":"${statuses.removeFirst()}"}}""")
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val policy = buildJsonObject {
            put("recordFreeSpy", true)
            put("autoPaySpy", true)
            put("autoPayTicket", true)
            put("autoPayGroup", true)
        }
        repeat(2) { index ->
            val observation = a.broadcasts.read(ch)
            assertEquals(LiveState.LIVE, observation.state)
            assertTrue(XHamsterLiveStatus.isP2p(observation.accessKind!!), "status ${observation.accessKind}")
            val decision = a.access.plan(AccessRequest(
                ch, observation.episode!!, setOf(account.ref()), 1, 1,
                policy = policy, accessKind = observation.accessKind
            ))
            assertEquals(AccessDecision.Wait("p2p_show_unsupported", retry = true), decision)
            assertEquals(index + 1, requests.get(), "p2p planning must not call the platform or payment endpoints")
        }
        a.close()
    }

    @Test
    fun `active private recording sends authenticated spy heartbeat`() = runTest {
        val heartbeats = AtomicInteger()
        var heartbeatBody = ""
        var heartbeatCookie = ""
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") ->
                    jsonResponse("""{"cam":{"modelToken":"existing-tok"}}""")
                req.url.encodedPath.endsWith("/config/initial") ->
                    jsonResponse("""{"initial":{"client":{"csrfToken":"csrf-token","csrfTimestamp":"2026-12-29T00:00:00Z"}}}""")
                req.method == HttpMethod.Put && req.url.encodedPath == "/api/front/show/models/42/viewers/99/show" -> {
                    heartbeats.incrementAndGet()
                    heartbeatBody = req.body.toByteArray().decodeToString()
                    heartbeatCookie = req.headers[HttpHeaders.Cookie].orEmpty()
                    jsonResponse("""{"show":{}}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val ep = EpisodeKey(ch, "private-1")
        assertIs<AccessDecision.Reuse>(
            a.access.plan(AccessRequest(ch, ep, setOf(account.ref()), 1, 1, accessKind = "private"))
        )

        // No active private recording yet.
        a.heartbeatActiveSessions(emptySet())
        assertEquals(0, heartbeats.get())

        a.heartbeatActiveSessions(setOf(ch))
        assertEquals(1, heartbeats.get())
        assertEquals(account.cookie, heartbeatCookie)
        assertTrue("\"csrfToken\":\"csrf-token\"" in heartbeatBody, heartbeatBody)
        assertTrue("\"csrfTimestamp\":\"2026-12-29T00:00:00Z\"" in heartbeatBody, heartbeatBody)

        // Once the room/grant is revoked no further heartbeats are sent.
        a.revokeRoom(ch)
        a.heartbeatActiveSessions(setOf(ch))
        assertEquals(1, heartbeats.get())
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
        val granted = assertIs<FreeJoinResult.Obtained>(
            a.grants.joinFree(AccessRequest(ch, ep, accounts, 3, 1, accessKind = "private"))
        )
        assertEquals(account.ref(), granted.grant.account)
        assertEquals(1, spyCalls.get())
        // completed free attempt, verdict gone, no token -> stay in slow free wait, never auto-pay
        val completedWait = assertIs<AccessDecision.Wait>(
            a.access.plan(AccessRequest(ch, ep, accounts, 4, 1, accessKind = "private"))
        )
        assertEquals("free_token_waiting", completedWait.reason)
        assertTrue(completedWait.retry)
        // group show without existing grant and with the ticket switch off -> Armed wait, no purchase
        val groupWait = assertIs<AccessDecision.Wait>(
            a.access.plan(AccessRequest(ch, ep, accounts, 5, 1, accessKind = "groupShow"))
        )
        assertTrue(groupWait.reason.startsWith("payment_disabled"))
        assertFalse(groupWait.retry)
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
    fun `avatar provider prefers avatar thumbnails and falls back to the static preview`() = runTest {
        val webp = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
        val requests = mutableListOf<String>()
        val a = adapter { req ->
            requests.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/api/front/v2/models/77/cam" -> jsonResponse(
                    """{"user":{"user":{"avatarUrlThumb":"https://static.example/avatar-thumb.webp","previewUrl":"https://static.example/preview.webp"}}}"""
                )
                "/avatar-thumb.webp" -> respond(webp, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "77")
        assertContentEquals(webp, assertNotNull(a.avatars).avatar(ch))
        assertTrue(requests.any { it == "/avatar-thumb.webp" })
        assertFalse(requests.any { it == "/preview.webp" })
        a.close()

        val fallbackRequests = mutableListOf<String>()
        val fallback = adapter { req ->
            fallbackRequests.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/api/front/v2/models/78/cam" -> jsonResponse(
                    """{"user":{"user":{"avatarUrlThumb":"","avatarUrl":"","previewUrlThumbBig":"https://static.example/preview.webp"}}}"""
                )
                "/preview.webp" -> respond(webp, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertContentEquals(webp, assertNotNull(fallback.avatars).avatar(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "78")))
        assertTrue(fallbackRequests.any { it == "/preview.webp" })
        fallback.close()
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
    fun `event source parses full live messages for the recording sidecar`() {
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val raw = """{"push":{"channel":"newChatMessage@42","pub":{"data":{"message":{"type":"text","details":{"body":"hello"}}}}}}"""
        val msg = assertNotNull(XHamsterLiveEventSource.parseMessageFrame(raw, setOf(ch)))
        assertEquals(ch, msg.channel)
        assertEquals("newChatMessage", msg.type)
        assertEquals(
            "hello",
            msg.data["message"]?.jsonObject?.get("details")?.jsonObject?.get("body")?.jsonPrimitive?.content
        )
        assertNull(XHamsterLiveEventSource.parseMessageFrame(raw, setOf(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "99"))))
        assertTrue("newChatMessage" in XHamsterLiveEventSource.RECORDING_TOPICS)
        assertTrue("goalChanged" in XHamsterLiveEventSource.RECORDING_TOPICS)
        assertTrue("interactiveToyStatusChanged" in XHamsterLiveEventSource.RECORDING_TOPICS)
    }

    @Test
    fun `media retries distinct hosts and resolves relative paths against successful requests`() = runTest {
        val hosts = XHamsterLiveHosts.DEFAULT_HLS_HOSTS
        val requests = mutableListOf<String>()
        val a = adapter { req ->
            val url = req.url
            requests.add(url.toString())
            when {
                url.encodedPath.endsWith("_auto.m3u8") && url.host == hosts[0] ->
                    respond("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\n../video/live.m3u8?sig=a%2Fb")
                url.encodedPath.endsWith("live.m3u8") && url.host == hosts[1] ->
                    respond("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\npart.mp4?sig=a%2Fb")
                url.encodedPath.endsWith(".mp4") && url.host == hosts[0] -> respond("data")
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertEquals(listOf("media-hls.doppiocdn.org", "media-hls.doppiocdn.net"), hosts)
        val request = SourceRequest(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42"), "720p")
        val source = assertIs<SourceResult.Available>(a.media.resolve(request)).source
        assertTrue(source.resource.value.startsWith("https://${hosts[1]}/hls/42/video/live.m3u8?"))
        val driver = assertIs<SegmentedDriver>(source.driver)
        val unit = driver.readWindow(null).units.single()
        assertEquals("https://${hosts[1]}/hls/42/video/init.mp4", unit.initialization?.value)
        assertEquals("https://${hosts[1]}/hls/42/video/part.mp4?sig=a%2Fb", unit.resource.value)
        assertContentEquals("data".encodeToByteArray(), driver.fetch(unit.initialization!!))
        assertContentEquals("data".encodeToByteArray(), driver.fetch(unit.resource))
        assertTrue(requests.contains("https://${hosts[0]}/hls/42/video/part.mp4?sig=a%2Fb"))
        assertEquals(unit, driver.readWindow(null).units.single())
        val stats = a.cdnSelector.snapshot()
        assertEquals(1L, stats.single { it.kind == CdnSelector.Kind.MASTER && it.host == hosts[0] }.totalSuccesses)
        assertEquals(2L, stats.single { it.kind == CdnSelector.Kind.PLAYLIST && it.host == hosts[1] }.totalSuccesses)
        assertEquals(2L, stats.single { it.kind == CdnSelector.Kind.SEGMENT && it.host == hosts[0] }.totalSuccesses)
        assertEquals(1L, stats.single { it.kind == CdnSelector.Kind.SEGMENT && it.host == hosts[1] }.totalErrors)
        assertTrue(stats.all { it.inFlight == 0 })
        driver.close()
    }

    @Test
    fun `rooms share warm master routing and refresh can return to original variant host`() = runTest {
        val hosts = XHamsterLiveHosts.DEFAULT_HLS_HOSTS
        val masters = mutableListOf<String>()
        var refreshing = false
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("_auto.m3u8") -> {
                    masters.add(req.url.host)
                    when (req.url.host) {
                        hosts[0] -> respond("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\nhttps://origin.example/live.m3u8")
                        hosts[1] -> respond("", HttpStatusCode.ServiceUnavailable)
                        else -> respond("", HttpStatusCode.Forbidden)
                    }
                }
                (req.url.host == "origin.example") == refreshing ->
                    respond("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\npart.mp4")
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        suspend fun resolve(id: String): SegmentedDriver {
            val request = SourceRequest(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, id), "720p")
            val source = assertIs<SourceResult.Available>(a.media.resolve(request)).source
            return assertIs<SegmentedDriver>(source.driver)
        }
        val first = resolve("42")
        assertEquals(listOf(XHamsterLiveHosts.DEFAULT_HLS_MASTER_HOST, hosts[0]), masters)
        masters.clear()
        val second = resolve("43")
        assertEquals(listOf(hosts[1], hosts[0]), masters)
        assertEquals(1L, a.cdnSelector.snapshot().single {
            it.kind == CdnSelector.Kind.MASTER && it.host == XHamsterLiveHosts.DEFAULT_HLS_MASTER_HOST
        }.totalErrors)
        first.readWindow(null)
        refreshing = true
        assertEquals("https://origin.example/part.mp4", first.readWindow(null).units.single().resource.value)
        first.close()
        second.close()
    }

    @Test
    fun `master credentials rejected by every host leave pool health intact`() = runTest {
        val requested = mutableSetOf<String>()
        val a = adapter { req ->
            requested.add(req.url.host)
            val status = if (req.url.host == XHamsterLiveHosts.DEFAULT_HLS_MASTER_HOST) {
                HttpStatusCode.Unauthorized
            } else HttpStatusCode.Forbidden
            respond("", status)
        }
        val result = a.media.resolve(SourceRequest(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42"), "720p"))
        assertTrue(assertIs<SourceResult.Unavailable>(result).reason.contains("403"))
        assertEquals((XHamsterLiveHosts.DEFAULT_HLS_HOSTS + XHamsterLiveHosts.DEFAULT_HLS_MASTER_HOST).toSet(), requested)
        assertTrue(a.cdnSelector.snapshot().all { it.totalErrors == 0L && !it.cooling && it.inFlight == 0 })
    }

    @Test
    fun `cancelled segment request releases lease without charging a failure`() = runTest {
        val started = CompletableDeferred<Unit>()
        val provider = mockProvider {
            started.complete(Unit)
            awaitCancellation()
        }
        val channel = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val selector = CdnSelector("test")
        val driver = XHamsterLiveSegmentedDriver(
            variantUrl = "https://example.org/live.m3u8",
            hlsHosts = listOf("example.org"),
            decryptKey = key,
            timeline = TimelineKey(EpisodeKey(channel, "live"), "720p"),
            httpClientProvider = provider,
            cdnSelector = selector
        )
        val job = launch { driver.fetch(ResourceRef("https://example.org/part.mp4")) }
        started.await()
        assertEquals(1, selector.snapshot().single().inFlight)
        job.cancelAndJoin()
        val stat = selector.snapshot().single()
        assertEquals(0, stat.inFlight)
        assertEquals(0L, stat.totalErrors)
        driver.close()
    }

    @Test
    fun `segment retries distinguish mixed errors from missing units and stop on auth failure`() = runTest {
        val hosts = XHamsterLiveHosts.DEFAULT_HLS_HOSTS
        val attempts = mutableListOf<String>()
        var otherStatus = HttpStatusCode.ServiceUnavailable
        val provider = mockProvider { req ->
            attempts.add(req.url.host)
            val status = if (req.url.host == hosts[0]) HttpStatusCode.NotFound else otherStatus
            respond("", status)
        }
        val channel = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val selector = CdnSelector("test")
        val driver = XHamsterLiveSegmentedDriver(
            variantUrl = "https://${hosts[0]}/live.m3u8",
            hlsHosts = hosts + hosts,
            decryptKey = key,
            timeline = TimelineKey(EpisodeKey(channel, "live"), "720p"),
            httpClientProvider = provider,
            cdnSelector = selector
        )
        val resource = ResourceRef("https://${hosts[0]}/part.mp4")
        assertFailsWith<DriverError.Temporary> { driver.fetch(resource) }
        assertEquals(hosts.sorted(), attempts.sorted())
        attempts.clear()
        otherStatus = HttpStatusCode.NotFound
        assertFailsWith<DriverError.PermanentUnit> { driver.fetch(resource) }
        assertEquals(hosts.sorted(), attempts.sorted())
        attempts.clear()
        otherStatus = HttpStatusCode.OK
        assertFailsWith<DriverError.Temporary> { driver.fetch(resource) }
        assertEquals(hosts.sorted(), attempts.sorted())
        attempts.clear()
        otherStatus = HttpStatusCode.Forbidden
        assertFailsWith<DriverError.Expired> { driver.fetch(resource) }
        assertEquals(hosts[1], attempts.last())
        assertEquals(2L, selector.snapshot().sumOf { it.totalErrors })
        assertTrue(selector.snapshot().all { it.inFlight == 0 })
        driver.close()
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
                while (synchronized(events) { events.count { it is FileReady } } < 2) delay(10)
            }
            val readyFiles = synchronized(events) { events.filterIsInstance<FileReady>() }
            val files = readyFiles.map { it.file.readText() }
            assertEquals(listOf("INITSEG1", "INITSEG3"), files)
            assertEquals(listOf("720p", "720p"), readyFiles.map { it.quality })
            assertEquals(2, masterCalls.get())
            assertTrue(synchronized(events) { events.any { it is SegmentGapDetected } })
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resolver surfaces DRM master key as permanent error rather than unavailable`() = runTest {
        val a = adapter { _ ->
            respond(
                "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\n720p.m3u8",
                HttpStatusCode.OK
            )
        }
        val error = assertFailsWith<DriverError.PermanentUnit> {
            a.media.resolve(SourceRequest(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42"), "720p"))
        }
        assertTrue(error.message!!.contains("DRM-protected stream"))
        a.close()
    }

    @Test
    fun `segmented driver returns an fMP4 window without fetching its init or media`() = runTest {
        val init = fmp4InitSegment("avc1", "enca")
        val requested = mutableListOf<String>()
        val provider = mockProvider { req ->
            val path = req.url.encodedPath
            requested.add(path)
            when {
                path.endsWith("/live.m3u8") -> respond(
                    "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.0,\npart.mp4\n",
                    HttpStatusCode.OK
                )
                path.endsWith("/init.mp4") -> respond(init, HttpStatusCode.OK)
                path.endsWith("/part.mp4") -> respond("PART", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val channel = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val driver = XHamsterLiveSegmentedDriver(
            variantUrl = "https://cdn.example/live.m3u8",
            hlsHosts = listOf("cdn.example"),
            decryptKey = key,
            timeline = TimelineKey(EpisodeKey(channel, "live"), "720p"),
            httpClientProvider = provider,
            cdnSelector = CdnSelector("test")
        )
        val window = driver.readWindow(null)
        assertEquals("init.mp4", window.units.single().initialization?.value?.substringAfterLast('/'))
        assertTrue(requested.any { it.endsWith("/live.m3u8") })
        assertFalse(requested.any { it.endsWith("/init.mp4") }, "readWindow must not fetch init segments")
        assertFalse(requested.any { it.endsWith("/part.mp4") }, "readWindow must not fetch media segments")
        driver.close()
    }

    @Test
    fun `media source resolver injects the pure fMP4 init validator`() = runTest {
        val encrypted = fmp4InitSegment("avc1", "enca")
        val evicted = Collections.synchronizedList(mutableListOf<String>())
        val a = adapter(evicted = evicted) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/master/42_auto.m3u8") -> respond(
                    """
                    #EXTM3U
                    #EXT-X-MOUFLON:PSCH:v2:${XHamsterLiveConfig.DEFAULT_PKEY}
                    #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,FRAME-RATE=30.000
                    https://cdn.example/hls/42/720p.m3u8
                    """.trimIndent(),
                    HttpStatusCode.OK
                )
                path.endsWith("/720p.m3u8") -> respond(
                    "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.0,\n42_1_QdsH2dA1G46tXepO_1779960801.mp4\n",
                    HttpStatusCode.OK
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val result = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "720p")))
        val validator = assertNotNull(result.source.initializationValidator)
        val reason = assertNotNull(validator.rejectionReason(encrypted))
        assertTrue(reason.contains(HlsEncryptionGuard.DRM_MESSAGE))
        assertTrue(reason.contains("enca"))
        assertNotNull(validator.rejectionReason(fmp4InitSegment("encv", "mp4a")))
        assertNull(validator.rejectionReason(fmp4InitSegment("avc1", "mp4a")))
        assertNull(validator.rejectionReason(ByteArray(0)))
        assertNull(validator.rejectionReason("not an mp4".encodeToByteArray()))
        assertTrue("xhlive_master_42" in evicted, "master probe client must be released after resolution")
        assertTrue("xhlive_m3u8_42" in evicted, "variant probe client must be released after resolution")
        (result.source.driver as SegmentedDriver).close()
        assertFalse("xhlive_42_m3u8" in evicted, "an unused resolved driver must not evict the active recording client")
        assertFalse("xhlive_42_seg" in evicted, "an unused resolved driver must not evict the active recording client")
        a.close()
    }
}
