package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.RuntimeTuning
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.*
import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.hooks.EventHook
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import github.rikacelery.v3.platforms.hls.fmp4InitSegment
import github.rikacelery.v3.platforms.xhamsterlive.MouflonDecrypter
import github.rikacelery.v3.platforms.xhamsterlive.XHAMSTERLIVE_PLATFORM_ID
import github.rikacelery.v3.platforms.xhamsterlive.XHamsterLiveAdapter
import github.rikacelery.v3.platforms.xhamsterlive.XHamsterLiveConfig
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Collections
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ChaturbateAdapterTest {
    @TempDir lateinit var dir: File
    private val account = ChaturbateAccount("main", "viewer", "sessionid=secret-cb-cookie")

    private fun mockProvider(
        evicted: MutableList<String>? = null,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClientProvider {
        val client = HttpClient(MockEngine(handler)) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun evict(key: String) { evicted?.add(key) }
        }
    }
    private fun MockRequestHandleScope.jsonResponse(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

    private fun adapter(
        config: ChaturbateConfig = ChaturbateConfig(accounts = listOf(account), bulkUpdate = false),
        clockMs: () -> Long = System::currentTimeMillis,
        evicted: MutableList<String>? = null,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ) = ChaturbateAdapter(config = config, httpClientProvider = mockProvider(evicted, handler), clockMs = clockMs)

    @Test
    fun `ServiceLoader discovers both xhamsterlive and chaturbate adapters`() {
        val registry = PlatformRegistry(ServiceLoader.load(PlatformAdapter::class.java))
        assertTrue(XHAMSTERLIVE_PLATFORM_ID in registry.ids)
        assertTrue(CHATURBATE_PLATFORM_ID in registry.ids)
    }

    @Test
    fun `access policy validates keys and account redacts cookie`() {
        ChaturbateAccessPolicy.validate(buildJsonObject {
            put("recordPublic", true)
            put("recordPrivate", false)
            put("recordGroup", false)
        })
        assertFailsWith<IllegalArgumentException> {
            ChaturbateAccessPolicy.validate(buildJsonObject { put("autoPayTicket", true) })
        }
        assertFailsWith<IllegalArgumentException> {
            ChaturbateAccessPolicy.validate(buildJsonObject { put("recordPublic", "yes") })
        }
        assertFalse(account.toString().contains("secret-cb-cookie"))
    }

    @Test
    fun `default accounts parse default flag and use sole account fallback`() {
        val sole = ChaturbateAdapter(ChaturbateConfig(accounts = listOf(account)), httpClientProvider = mockProvider { error("no network") })
        assertEquals(setOf(account.ref()), sole.effectiveAccounts(emptySet()))

        val config = ChaturbateConfig.fromJson(buildJsonObject {
            put("accounts", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("id", "primary"); put("username", "a"); put("cookie", "x"); put("default", true) })
                add(buildJsonObject { put("id", "backup"); put("username", "b"); put("cookie", "y") })
            })
        })
        val flagged = ChaturbateAdapter(config, httpClientProvider = mockProvider { error("no network") })
        assertEquals(setOf(AccountRef(CHATURBATE_PLATFORM_ID, "primary")), flagged.defaultAccounts())
        assertEquals(setOf(AccountRef(CHATURBATE_PLATFORM_ID, "backup")), flagged.effectiveAccounts(setOf(AccountRef(CHATURBATE_PLATFORM_ID, "backup"))))
    }

    @Test
    fun `channel resolver normalizes slug url and propagates 404`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") && req.method == HttpMethod.Post -> {
                    val body = req.body.toByteArray().decodeToString()
                    assertEquals("XMLHttpRequest", req.headers["X-Requested-With"])
                    assertTrue("bandwidth=high" in body)
                    when {
                        "room_slug=alice_1" in body ->
                            jsonResponse("""{"room_status":"public","url":"https://edge.example/master.m3u8","cmaf_edge":true}""")
                        "room_slug=missing" in body ->
                            jsonResponse("""{"detail":"Not found"}""", HttpStatusCode.NotFound)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertEquals(
            ChannelRef(ChannelKey(CHATURBATE_PLATFORM_ID, "alice_1"), "alice_1"),
            a.channels.resolve("https://chaturbate.com/Alice_1/?tour=xyz")
        )
        assertEquals(
            ChannelRef(ChannelKey(CHATURBATE_PLATFORM_ID, "alice_1"), "alice_1"),
            a.channels.resolve("alice_1")
        )
        assertFailsWith<ModelNotFoundException> { a.channels.resolve("missing") }
        a.close()
    }

    @Test
    fun `channel resolution maps impersonation SecurityException to actionable JRE guidance`() = runTest {
        val a = adapter(config = ChaturbateConfig(bulkUpdate = false)) { _ ->
            throw SecurityException("JCE cannot authenticate the provider BC")
        }
        val e = assertFailsWith<IllegalStateException> { a.channels.resolve("alice") }
        assertTrue(e.message.orEmpty().contains("JCE cannot authenticate the provider BC"))
        assertTrue(e.message.orEmpty().contains("OpenJDK/Temurin 17"))
        assertTrue(e.message.orEmpty().contains("Oracle JRE"))
        a.close()
    }

    @Test
    fun `channel resolver uses context without depending on bulk onlinerooms`() = runTest {
        val bulkCalls = AtomicInteger(0)
        val contextCalls = AtomicInteger(0)
        val a = adapter(config = ChaturbateConfig(bulkUpdate = true, bulkCacheTtlMs = 20_000L)) { req ->
            when {
                req.url.encodedPath.endsWith("/affiliates/api/onlinerooms/") -> {
                    bulkCalls.incrementAndGet()
                    respond("Too Many Requests", HttpStatusCode.TooManyRequests)
                }
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") -> {
                    contextCalls.incrementAndGet()
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/alice.m3u8"}""")
                }
                req.url.encodedPath.endsWith("/api/chatvideocontext/alice/") -> {
                    contextCalls.incrementAndGet()
                    jsonResponse("""{"room_status":"public","hls_source":"https://edge.example/alice.m3u8","broadcaster_username":"Alice"}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ref = a.channels.resolve("alice")
        assertEquals(ChannelKey(CHATURBATE_PLATFORM_ID, "alice"), ref.key)
        assertEquals("alice", ref.displayName) // edge response carries no broadcaster_username
        assertEquals(0, bulkCalls.get())
        assertEquals(1, contextCalls.get())
        a.close()
    }

    @Test
    fun `anonymous context calls get_edge_hls_url_ajax first and falls back to chatvideocontext`() = runTest {
        val callOrder = mutableListOf<String>()
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") && req.method == HttpMethod.Post -> {
                    callOrder.add("ajax")
                    jsonResponse("""{"success":false}""")
                }
                req.url.encodedPath.endsWith("/api/chatvideocontext/fallback_room/") -> {
                    callOrder.add("context")
                    jsonResponse("""{"room_status":"public","hls_source":"https://edge.example/fb.m3u8","broadcaster_username":"Fallback_Room"}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ref = a.channels.resolve("fallback_room")
        assertEquals("Fallback_Room", ref.displayName)
        assertEquals(listOf("ajax", "context"), callOrder)
        a.close()
    }

    @Test
    fun `bulkUpdate polls onlinerooms once per TTL skips offline rooms and avoids repeat ajax for public`() = runTest {
        var now = 1_000L
        val bulkCalls = AtomicInteger(0)
        val ajaxCalls = AtomicInteger(0)
        val a = adapter(
            config = ChaturbateConfig(bulkUpdate = true, bulkCacheTtlMs = 20_000L),
            clockMs = { now }
        ) { req ->
            when {
                req.url.encodedPath.endsWith("/affiliates/api/onlinerooms/") -> {
                    bulkCalls.incrementAndGet()
                    assertEquals("json", req.url.parameters["format"])
                    assertEquals("DkfRj", req.url.parameters["wm"])
                    jsonResponse("""[{"username":"Alice_Live","current_show":"public"},{"username":"Bob_Priv","current_show":"private"}]""")
                }
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") && req.method == HttpMethod.Post -> {
                    ajaxCalls.incrementAndGet()
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/alice.m3u8","cmaf_edge":true}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val alice = ChannelKey(CHATURBATE_PLATFORM_ID, "alice_live")
        val offline = ChannelKey(CHATURBATE_PLATFORM_ID, "nobody_offline")
        val bob = ChannelKey(CHATURBATE_PLATFORM_ID, "bob_priv")

        assertEquals(LiveState.LIVE, a.broadcasts.read(alice).state)
        assertEquals(LiveState.OFFLINE, a.broadcasts.read(offline).state)
        assertEquals("private", a.broadcasts.read(bob).accessKind)
        assertEquals(1, bulkCalls.get())
        assertEquals(1, ajaxCalls.get())

        // Second poll within TTL stays cached and does not re-call ajax for already-public room.
        now += 5_000L
        assertEquals(LiveState.LIVE, a.broadcasts.read(alice).state)
        assertEquals(LiveState.OFFLINE, a.broadcasts.read(offline).state)
        assertEquals(1, bulkCalls.get())
        assertEquals(1, ajaxCalls.get())
        a.close()
    }

    @Test
    fun `cloudflare and rate limit responses fast fail with cooldown without retries`() = runTest {
        var now = 10_000L
        val calls = AtomicInteger(0)
        var mode = "cf403"
        val a = adapter(
            config = ChaturbateConfig(bulkUpdate = false, rateLimitCooldownMs = 180_000L),
            clockMs = { now }
        ) { req ->
            calls.incrementAndGet()
            when (mode) {
                "cf403" -> respond(
                    "<html><title>Just a moment...</title>Cloudflare</html>",
                    HttpStatusCode.Forbidden,
                    headersOf("cf-mitigated", "challenge")
                )
                "429" -> respond("Too Many Requests", HttpStatusCode.TooManyRequests)
                "html" -> respond("<!doctype html><html><head><title>Just a moment...</title></head><body>Verify you are human</body></html>", HttpStatusCode.OK)
                else -> jsonResponse("""{"room_status":"public","url":"https://edge.example/ok.m3u8"}""")
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "angel_exist")

        assertFailsWith<ChaturbateRateLimitException> { a.broadcasts.read(ch) }
        assertEquals(1, calls.get())

        // Within cooldown: fails locally without hitting HTTP.
        now += 60_000L
        assertFailsWith<ChaturbateRateLimitException> { a.broadcasts.read(ch) }
        assertEquals(1, calls.get())

        // After cooldown: 429 triggers another cooldown immediately.
        now += 130_000L
        mode = "429"
        assertFailsWith<ChaturbateRateLimitException> { a.broadcasts.read(ch) }
        assertEquals(2, calls.get())

        // After cooldown: HTML challenge with 200 triggers cooldown immediately.
        now += 181_000L
        mode = "html"
        assertFailsWith<ChaturbateRateLimitException> { a.broadcasts.read(ch) }
        assertEquals(3, calls.get())

        // After cooldown: normal response succeeds.
        now += 181_000L
        mode = "ok"
        assertEquals(LiveState.LIVE, a.broadcasts.read(ch).state)
        assertEquals(4, calls.get())
        a.close()
    }

    @Test
    fun `restricted room with empty url is denied in access planner and unavailable in resolver`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") && req.method == HttpMethod.Post ->
                    jsonResponse("""{"room_status":"public","url":"","cmaf_edge":false}""")
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "geo_blocked")
        val ep = EpisodeKey(ch, "public-1")
        val obs = a.broadcasts.read(ch)
        assertEquals(LiveState.LIVE, obs.state)

        val decision = assertIs<AccessDecision.Denied>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, accessKind = "public"))
        )
        assertTrue("restricted" in decision.reason)

        val sourceResult = assertIs<SourceResult.Unavailable>(
            a.media.resolve(SourceRequest(ch, "highest", null, obs))
        )
        assertTrue("restricted" in sourceResult.reason)
        a.close()
    }

    @Test
    fun `proactive CMAF rewrite probes live-c-fhls first and falls back to original on 404`() = runTest {
        val probedUrls = mutableListOf<String>()
        var failCmaf = false
        val a = adapter { req ->
            val url = req.url.toString()
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/live-edge/amlst:cb/playlist.m3u8","cmaf_edge":true}""")
                req.url.encodedPath.endsWith("/live-c-fhls/amlst:cb/playlist_sfm4s.m3u8") -> {
                    probedUrls.add(url)
                    if (failCmaf) respond("not found", HttpStatusCode.NotFound)
                    else respond("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXT-X-MAP:URI=\"init.m4s\"\n#EXTINF:2.0,\nseg_1.m4s\n", HttpStatusCode.OK)
                }
                req.url.encodedPath.endsWith("/live-edge/amlst:cb/playlist.m3u8") -> {
                    probedUrls.add(url)
                    respond("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val obs = a.broadcasts.read(ch)

        val first = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest", null, obs)))
        assertEquals("mp4", first.source.extension)
        assertEquals(listOf("https://edge.example/live-c-fhls/amlst:cb/playlist_sfm4s.m3u8"), probedUrls)
        (first.source.driver as SegmentedDriver).close()

        probedUrls.clear()
        failCmaf = true
        val second = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest", null, obs)))
        assertEquals("ts", second.source.extension)
        assertEquals(
            listOf(
                "https://edge.example/live-c-fhls/amlst:cb/playlist_sfm4s.m3u8",
                "https://edge.example/live-edge/amlst:cb/playlist.m3u8"
            ),
            probedUrls
        )
        (second.source.driver as SegmentedDriver).close()
        a.close()
    }

    @Test
    fun `status AJAX sends same-origin headers and fails over to en chaturbate com on 500`() = runTest {
        val ajaxHosts = mutableListOf<String>()
        val a = adapter(config = ChaturbateConfig(bulkUpdate = false)) { req ->
            if (req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/")) {
                ajaxHosts.add(req.url.host)
                assertEquals("XMLHttpRequest", req.headers["X-Requested-With"])
                assertEquals("https://${req.url.host}", req.headers[HttpHeaders.Origin])
                assertEquals("https://${req.url.host}/alice/", req.headers[HttpHeaders.Referrer])
                assertEquals("en-US,en;q=0.9", req.headers[HttpHeaders.AcceptLanguage])
                assertEquals("no-cache", req.headers[HttpHeaders.CacheControl])
                assertEquals("no-cache", req.headers[HttpHeaders.Pragma])
                if (req.url.host == "chaturbate.com") {
                    respond("server error", HttpStatusCode.InternalServerError)
                } else {
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/ok.m3u8"}""")
                }
            } else {
                respond("server error", HttpStatusCode.InternalServerError)
            }
        }
        val obs = a.broadcasts.read(ChannelKey(CHATURBATE_PLATFORM_ID, "alice"))
        assertEquals(LiveState.LIVE, obs.state)
        assertEquals(listOf("chaturbate.com", "en.chaturbate.com"), ajaxHosts)
        a.close()
    }

    @Test
    fun `media resolver and driver send Origin and Referer headers and keep LL-HLS unrewritten`() = runTest {
        val seen = mutableListOf<Pair<String, Pair<String?, String?>>>()
        val a = adapter { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/v1/edge/streams/origin.cb/llhls.m3u8?token=t1","cmaf_edge":true}""")
                path.endsWith("/llhls.m3u8") -> {
                    seen.add("master" to (req.headers[HttpHeaders.Origin] to req.headers[HttpHeaders.Referrer]))
                    respond(
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,FRAME-RATE=30.000\n720p.m3u8\n",
                        HttpStatusCode.OK
                    )
                }
                path.endsWith("/720p.m3u8") -> {
                    seen.add("media" to (req.headers[HttpHeaders.Origin] to req.headers[HttpHeaders.Referrer]))
                    respond("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.m4s\n", HttpStatusCode.OK)
                }
                path.endsWith("/seg_1.m4s") -> {
                    seen.add("seg" to (req.headers[HttpHeaders.Origin] to req.headers[HttpHeaders.Referrer]))
                    respond("DATA".encodeToByteArray(), HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val obs = a.broadcasts.read(ch)
        val available = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "720p", null, obs)))
        val driver = available.source.driver as SegmentedDriver
        driver.readWindow(null)
        driver.readWindow(null)
        driver.fetch(ResourceRef("https://edge.example/v1/edge/streams/origin.cb/seg_1.m4s"))
        val expected: Pair<String?, String?> = "https://chaturbate.com" to "https://chaturbate.com/"
        assertEquals(
            listOf("master" to expected, "media" to expected, "media" to expected, "seg" to expected),
            seen
        )
        driver.close()
        a.close()
    }

    @Test
    fun `master URL context is single-use and subsequent resolve fetches a fresh token`() = runTest {
        val ajaxCalls = AtomicInteger(0)
        val resolvedMasters = mutableListOf<String>()
        val a = adapter { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/get_edge_hls_url_ajax/") -> {
                    val n = ajaxCalls.incrementAndGet()
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/v1/edge/streams/origin.cb/llhls.m3u8?token=t$n","cmaf_edge":true}""")
                }
                path.endsWith("/llhls.m3u8") -> {
                    resolvedMasters.add(req.url.toString())
                    respond("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.m4s\n", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val obs = a.broadcasts.read(ch)
        val ep = assertNotNull(obs.episode)
        assertEquals(1, ajaxCalls.get())

        val grant1 = assertIs<AccessDecision.Reuse>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, accessKind = "public"))
        ).grant
        val s1 = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest", grant1, obs)))
        (s1.source.driver as SegmentedDriver).close()
        assertEquals(1, ajaxCalls.get())

        val grant2 = assertIs<AccessDecision.Reuse>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 2, 1, accessKind = "public"))
        ).grant
        val s2 = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest", grant2, obs)))
        (s2.source.driver as SegmentedDriver).close()
        assertEquals(2, ajaxCalls.get())
        assertEquals(
            listOf(
                "https://edge.example/v1/edge/streams/origin.cb/llhls.m3u8?token=t1",
                "https://edge.example/v1/edge/streams/origin.cb/llhls.m3u8?token=t2"
            ),
            resolvedMasters
        )
        a.close()
    }

    @Test
    fun `broadcast monitor handles ajax primary fallback and episode transitions`() = runTest {
        val statuses = ArrayDeque(listOf("public", "public", "private", "hidden", "away", "offline", "group"))
        val ajaxCalls = AtomicInteger(0)
        val contextCalls = AtomicInteger(0)
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") && req.method == HttpMethod.Post -> {
                    val call = ajaxCalls.incrementAndGet()
                    val s = statuses.removeFirst()
                    if (call == 2) {
                        jsonResponse("""{"success":false}""")
                    } else {
                        jsonResponse("""{"room_status":"$s","url":"https://edge.example/ajax.m3u8","cmaf_edge":true}""")
                    }
                }
                req.url.encodedPath.endsWith("/api/chatvideocontext/alice/") -> {
                    contextCalls.incrementAndGet()
                    jsonResponse("""{"room_status":"public","hls_source":"https://edge.example/m.m3u8"}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "alice")
        val o1 = a.broadcasts.read(ch)
        val o2 = a.broadcasts.read(ch)
        val o3 = a.broadcasts.read(ch)
        val o4 = a.broadcasts.read(ch)
        val o5 = a.broadcasts.read(ch)
        val o6 = a.broadcasts.read(ch)
        val o7 = a.broadcasts.read(ch)

        assertEquals(7, ajaxCalls.get())
        assertEquals(1, contextCalls.get())
        assertEquals(LiveState.LIVE, o1.state)
        assertEquals("public", o1.accessKind)
        assertEquals(o1.episode, o2.episode)
        assertEquals("private", o3.accessKind)
        assertNotEquals(o1.episode, o3.episode)
        assertEquals(o3.episode, o4.episode)
        assertEquals(LiveState.OFFLINE, o5.state)
        assertEquals(LiveState.OFFLINE, o6.state)
        assertEquals("group", o7.accessKind)
        a.close()
    }

    @Test
    fun `access planner and previews enforce policy and status`() = runTest {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/pub.m3u8"}""")
                req.url.encodedPath.endsWith("/api/chatvideocontext/alice/") -> {
                    val hasCookie = req.headers["Cookie"]?.contains("secret-cb-cookie") == true
                    if (hasCookie) jsonResponse("""{"room_status":"private","hls_source":"https://edge.example/priv.m3u8"}""")
                    else jsonResponse("""{"room_status":"public","hls_source":"https://edge.example/pub.m3u8"}""")
                }
                req.url.host == "thumb.live.mmcdn.com" && req.url.encodedPath.endsWith("/ri/alice.jpg") ->
                    respond(jpeg, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "alice")
        val ep = EpisodeKey(ch, "public-1")

        // The offline avatar path fetches the room image directly without asking for a live context.
        assertContentEquals(jpeg, assertNotNull(a.avatars).avatar(ch))

        assertIs<AccessDecision.Reuse>(a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, accessKind = "public")))
        assertIs<AccessDecision.Denied>(
            a.access.plan(AccessRequest(ch, ep, emptySet(), 1, 1, buildJsonObject { put("recordPublic", false) }, "public"))
        )
        assertIs<AccessDecision.Denied>(a.access.plan(AccessRequest(ch, ep, setOf(account.ref()), 1, 1, accessKind = "private")))
        assertIs<AccessDecision.Denied>(a.access.plan(AccessRequest(ch, ep, setOf(account.ref()), 1, 1, accessKind = "group")))

        val allowedPrivate = assertIs<AccessDecision.Reuse>(
            a.access.plan(
                AccessRequest(
                    ch, ep, setOf(account.ref()), 1, 1,
                    buildJsonObject { put("recordPrivate", true) }, "private"
                )
            )
        )
        assertEquals(account.ref(), allowedPrivate.grant.account)
        assertContentEquals(jpeg, a.previews.snapshot(ch))
        a.close()
    }

    @Test
    fun `end to end RecorderRuntime records CMAF mp4 resumes across break handles 403 and switches quality`() = runBlocking {
        val mediaPoll = AtomicInteger(0)
        val masterCalls = AtomicInteger(0)
        val gateProbe = java.util.concurrent.atomic.AtomicBoolean(false)
        val probeGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val events = Collections.synchronizedList(mutableListOf<Any>())
        val readyCh = Channel<FileReady>(Channel.UNLIMITED)
        val exitCh = Channel<SessionExit>(Channel.UNLIMITED)

        val a = adapter { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/live/master.m3u8","cmaf_edge":true}""")
                path.endsWith("/live/master.m3u8") -> {
                    masterCalls.incrementAndGet()
                    if (gateProbe.get()) probeGate.await()
                    respond(
                        """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,FRAME-RATE=30.000
                        720p.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,FRAME-RATE=30.000
                        360p.m3u8
                        """.trimIndent(),
                        HttpStatusCode.OK
                    )
                }
                path.endsWith("/live/720p.m3u8") -> {
                    when (mediaPoll.incrementAndGet()) {
                        1 -> respond(
                            """
                            #EXTM3U
                            #EXT-X-MEDIA-SEQUENCE:10
                            #EXT-X-MAP:URI="init720.m4s"
                            #EXTINF:2.0,
                            seg_10.m4s
                            """.trimIndent(),
                            HttpStatusCode.OK
                        )
                        2 -> respond("forbidden", HttpStatusCode.Forbidden)
                        else -> respond(
                            """
                            #EXTM3U
                            #EXT-X-MEDIA-SEQUENCE:11
                            #EXT-X-MAP:URI="init720.m4s"
                            #EXTINF:2.0,
                            seg_11.m4s
                            #EXTINF:2.0,
                            seg_12.m4s
                            """.trimIndent(),
                            HttpStatusCode.OK
                        )
                    }
                }
                path.endsWith("/live/360p.m3u8") -> respond(
                    """
                    #EXTM3U
                    #EXT-X-MEDIA-SEQUENCE:5
                    #EXT-X-MAP:URI="init360.m4s"
                    #EXTINF:2.0,
                    seg_5.m4s
                    #EXT-X-ENDLIST
                    """.trimIndent(),
                    HttpStatusCode.OK
                )
                path.endsWith("init720.m4s") -> respond("I720".encodeToByteArray(), HttpStatusCode.OK)
                path.endsWith("init360.m4s") -> respond("I360".encodeToByteArray(), HttpStatusCode.OK)
                path.endsWith("seg_10.m4s") -> respond("S10".encodeToByteArray(), HttpStatusCode.OK)
                path.endsWith("seg_11.m4s") -> respond("missing", HttpStatusCode.NotFound)
                path.endsWith("seg_12.m4s") -> respond("S12".encodeToByteArray(), HttpStatusCode.OK)
                path.endsWith("seg_5.m4s") -> respond("S5".encodeToByteArray(), HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
        val tuning = RuntimeTuning(playlistPollInterval = 10.milliseconds, sessionStallTimeout = 2.seconds)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(a)), config, scope, tuning, minOutputBytes = 0)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                events.add(event)
                if (event is FileReady) readyCh.send(event)
                if (event is SessionExit) exitCh.send(event)
                return event
            }
        })
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(
                AddRoom(CHATURBATE_PLATFORM_ID, "cb-e2e", RoomSettings(requirements = RecordingRequirements(requireResume = true)))
            )
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))

            val f1 = withTimeout(15.seconds) { readyCh.receive() }
            val e1 = withTimeout(15.seconds) { exitCh.receive() }
            assertEquals("mp4", f1.file.extension)
            assertEquals("720p", f1.quality)
            assertEquals("I720S10", f1.file.readText())
            assertEquals("10", e1.checkpoint?.position?.value)

            // Wait for the refreshed session to be recording, then change target quality
            // while it is still active. The probe fetch is held until that session ends,
            // deterministically covering probe Ready arriving after Finished.
            withTimeout(10.seconds) {
                while (synchronized(events) { events.count { it is RecordingStarted } } < 2) delay(10.milliseconds)
            }
            gateProbe.set(true)
            val mastersBeforeProbe = masterCalls.get()
            runtime.requests.request<OkResponse>(SetRoomQuality(room.roomId, "360p"))
            withTimeout(10.seconds) {
                while (masterCalls.get() <= mastersBeforeProbe) delay(10.milliseconds)
            }

            val f2 = withTimeout(15.seconds) { readyCh.receive() }
            assertEquals("720p", f2.quality)
            assertEquals("I720S12", f2.file.readText())
            assertTrue(synchronized(events) { events.any { it is SegmentGapDetected } })

            withTimeout(15.seconds) { exitCh.receive() }
            // Give the scheduler's actor a turn to process Finished before the probe reply.
            delay(150.milliseconds)
            probeGate.complete(Unit)
            val f3 = withTimeout(15.seconds) { readyCh.receive() }
            assertEquals("360p", f3.quality)
            assertEquals("I360S5", f3.file.readText())
            assertEquals(4, masterCalls.get())
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `end to end MPEG-TS stream produces ts output without init segment`() = runBlocking {
        val readyCh = Channel<FileReady>(Channel.UNLIMITED)
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/ts/playlist.m3u8"}""")
                req.url.encodedPath.endsWith("/ts/playlist.m3u8") -> respond(
                    """
                    #EXTM3U
                    #EXT-X-MEDIA-SEQUENCE:1
                    #EXTINF:2.0,
                    seg_1.ts
                    #EXT-X-ENDLIST
                    """.trimIndent(),
                    HttpStatusCode.OK
                )
                req.url.encodedPath.endsWith("/ts/seg_1.ts") -> respond("TSBYTES".encodeToByteArray(), HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(a)), config, scope, minOutputBytes = 0)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is FileReady) readyCh.send(event)
                return event
            }
        })
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(CHATURBATE_PLATFORM_ID, "cb-ts"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            val file = withTimeout(15.seconds) { readyCh.receive() }
            assertEquals("ts", file.file.extension)
            assertEquals("TSBYTES", file.file.readText())
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `xhamsterlive and chaturbate record same room name concurrently with full isolation`() = runBlocking {
        val enc = MouflonDecrypter.encode("QdsH2dA1G46tXepO", XHamsterLiveConfig.DEFAULT_DECRYPT_KEY).reversed()
        val xh = XHamsterLiveAdapter(
            config = XHamsterLiveConfig(),
            httpClientProvider = mockProvider { req ->
                val path = req.url.encodedPath
                when {
                    path.endsWith("/user-ids/shared-model") -> jsonResponse("""{"id":555}""")
                    path.endsWith("/broadcasts/555") -> jsonResponse("""{"item":{"username":"shared-model","status":"public"}}""")
                    path.endsWith("/master/555_auto.m3u8") -> respond(
                        """
                        #EXTM3U
                        #EXT-X-MOUFLON:PSCH:v2:${XHamsterLiveConfig.DEFAULT_PKEY}
                        #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,FRAME-RATE=30.000
                        https://media-hls.doppiocdn.org/hls/555/720p.m3u8
                        """.trimIndent(),
                        HttpStatusCode.OK
                    )
                    path.endsWith("/555/720p.m3u8") -> respond(
                        """
                        #EXTM3U
                        #EXT-X-MAP:URI="init.mp4"
                        #EXT-X-MOUFLON:URI:555_1_${enc}_1779960801.mp4
                        555_1_hidden_1779960801.mp4
                        #EXT-X-ENDLIST
                        """.trimIndent(),
                        HttpStatusCode.OK
                    )
                    path.endsWith("/555/init.mp4") -> respond("XH_INIT_".encodeToByteArray(), HttpStatusCode.OK)
                    path.contains("555_1_QdsH2dA1G46tXepO_") -> respond("XH_SEG".encodeToByteArray(), HttpStatusCode.OK)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        )
        val cb = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/cb/playlist.m3u8"}""")
                req.url.encodedPath.endsWith("/cb/playlist.m3u8") -> respond(
                    """
                    #EXTM3U
                    #EXT-X-MEDIA-SEQUENCE:1
                    #EXTINF:2.0,
                    seg_1.ts
                    #EXT-X-ENDLIST
                    """.trimIndent(),
                    HttpStatusCode.OK
                )
                req.url.encodedPath.endsWith("/cb/seg_1.ts") -> respond("CB_TS".encodeToByteArray(), HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val readyCh = Channel<FileReady>(Channel.UNLIMITED)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(xh, cb)), config, scope, minOutputBytes = 0)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is FileReady) readyCh.send(event)
                return event
            }
        })
        try {
            runtime.start()
            val xhRoom = runtime.requests.request<RoomAddedResponse>(AddRoom(XHAMSTERLIVE_PLATFORM_ID, "shared-model"))
            val cbRoom = runtime.requests.request<RoomAddedResponse>(AddRoom(CHATURBATE_PLATFORM_ID, "shared-model"))
            assertNotEquals(xhRoom.roomId, cbRoom.roomId)
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(xhRoom.roomId))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(cbRoom.roomId))
            val files = withTimeout(15.seconds) { listOf(readyCh.receive(), readyCh.receive()) }
            assertEquals("XH_INIT_XH_SEG", files.single { it.roomId == xhRoom.roomId }.file.readText())
            assertEquals("mp4", files.single { it.roomId == xhRoom.roomId }.file.extension)
            assertEquals("CB_TS", files.single { it.roomId == cbRoom.roomId }.file.readText())
            assertEquals("ts", files.single { it.roomId == cbRoom.roomId }.file.extension)
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `account and anonymous contexts use and seed distinct cookie jars`() = runTest {
        val jarKeys = Collections.synchronizedList(mutableListOf<String>())
        val seeds = Collections.synchronizedList(mutableListOf<Triple<String, String, String>>())
        val cookieHeaders = Collections.synchronizedList(mutableListOf<String?>())
        val client = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/pub.m3u8"}""")
                request.url.encodedPath.endsWith("/api/chatvideocontext/alice/") -> {
                    cookieHeaders.add(request.headers["Cookie"])
                    jsonResponse("""{"room_status":"public","hls_source":"https://edge.example/account.m3u8"}""")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }) { expectSuccess = false }
        val provider = object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun impersonated(key: String, expectSuccess: Boolean, cookieJarKey: String): HttpClient {
                jarKeys.add(cookieJarKey)
                return client
            }
            override suspend fun seedImpersonatedCookies(
                cookieJarKey: String,
                url: String,
                cookieHeader: String
            ): Boolean {
                seeds.add(Triple(cookieJarKey, url, cookieHeader))
                return true
            }
        }
        val api = ChaturbateApiClient(ChaturbateHosts.DEFAULT, httpClientProvider = provider)
        val accountKey = chaturbateCookieJarKey(AccountRef(CHATURBATE_PLATFORM_ID, "main"))
        try {
            api.fetchRoomContext("alice", "sessionid=secret-cb-cookie", accountKey)
            assertTrue(seeds.any { it.first == accountKey && it.third == "sessionid=secret-cb-cookie" })
            assertTrue(jarKeys.contains(accountKey))
            assertTrue(cookieHeaders.all { it == null }, "a seeded cookie must not also be sent as a raw Cookie header")

            api.fetchRoomContext("alice")
            assertTrue(jarKeys.contains(CHATURBATE_ANONYMOUS_COOKIE_JAR))
            assertNotEquals(accountKey, CHATURBATE_ANONYMOUS_COOKIE_JAR)
        } finally {
            api.close()
        }
    }

    @Test
    fun `CMAF fallback gets a fresh token instead of reusing the burned one`() = runTest {
        val ajax = AtomicInteger(0)
        val probed = Collections.synchronizedList(mutableListOf<String>())
        val evicted = Collections.synchronizedList(mutableListOf<String>())
        val a = adapter(evicted = evicted) { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/get_edge_hls_url_ajax/") -> {
                    val token = "t${ajax.incrementAndGet()}"
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/live-edge/amlst:cb/playlist.m3u8?token=$token","cmaf_edge":true}""")
                }
                path.endsWith("/live-c-fhls/amlst:cb/playlist_sfm4s.m3u8") -> {
                    probed.add(req.url.toString())
                    respond("", HttpStatusCode.NotFound)
                }
                path.endsWith("/live-edge/amlst:cb/playlist.m3u8") -> {
                    probed.add(req.url.toString())
                    respond("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val result = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest")))
        assertEquals("ts", result.source.extension)
        assertEquals(
            listOf(
                "https://edge.example/live-c-fhls/amlst:cb/playlist_sfm4s.m3u8?token=t1",
                "https://edge.example/live-edge/amlst:cb/playlist.m3u8?token=t2"
            ),
            probed
        )
        assertEquals(2, ajax.get())
        assertTrue("cb_m3u8_cb" in evicted, "resolution probe client must be evicted before the resolver returns")
        (result.source.driver as SegmentedDriver).close()
        assertFalse("cb_cb_m3u8" in evicted, "an unused resolved driver must not evict the active recording client")
        assertFalse("cb_cb_seg" in evicted, "an unused resolved driver must not evict the active recording client")
        a.close()
    }

    @Test
    fun `segmented driver returns an fMP4 window without fetching its init or media`() = runTest {
        val init = fmp4InitSegment("encv", "mp4a")
        val requested = mutableListOf<String>()
        val provider = mockProvider { req ->
            val path = req.url.encodedPath
            requested.add(path)
            when {
                path.endsWith("/live/playlist_sfm4s.m3u8") -> respond(
                    "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.0,\nseg_1.m4s\n",
                    HttpStatusCode.OK
                )
                path.endsWith("/live/init.mp4") -> respond(init, HttpStatusCode.OK)
                path.endsWith("/live/seg_1.m4s") -> respond("S1", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val channel = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val driver = ChaturbateSegmentedDriver(
            variantUrl = "https://edge.example/live/playlist_sfm4s.m3u8",
            timeline = TimelineKey(EpisodeKey(channel, "live"), "720p"),
            httpClientProvider = provider
        )
        val window = driver.readWindow(null)
        assertEquals("init.mp4", window.units.single().initialization?.value?.substringAfterLast('/'))
        assertTrue(requested.any { it.endsWith("/live/playlist_sfm4s.m3u8") })
        assertFalse(requested.any { it.endsWith("/live/init.mp4") }, "readWindow must not fetch init segments")
        assertFalse(requested.any { it.endsWith("seg_1.m4s") }, "readWindow must not fetch media segments")
        driver.close()
    }

    @Test
    fun `media source resolver injects the pure fMP4 init validator`() = runTest {
        val encrypted = fmp4InitSegment("encv", "mp4a")
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/get_edge_hls_url_ajax/") ->
                    jsonResponse("""{"room_status":"public","url":"https://edge.example/live/playlist_sfm4s.m3u8","cmaf_edge":false}""")
                req.url.encodedPath.endsWith("/live/playlist_sfm4s.m3u8") -> respond(
                    "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.0,\nseg_1.m4s\n",
                    HttpStatusCode.OK
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "cb-init-validator")
        val result = assertIs<SourceResult.Available>(a.media.resolve(SourceRequest(ch, "highest")))
        val validator = assertNotNull(result.source.initializationValidator)
        val reason = assertNotNull(validator.rejectionReason(encrypted))
        assertTrue(reason.contains(HlsEncryptionGuard.DRM_MESSAGE))
        assertTrue(reason.contains("encv"))
        assertNotNull(validator.rejectionReason(fmp4InitSegment("avc1", "enca")))
        assertNull(validator.rejectionReason(fmp4InitSegment("avc1", "mp4a")))
        assertNull(validator.rejectionReason(ByteArray(0)))
        assertNull(validator.rejectionReason("not an mp4".encodeToByteArray()))
        (result.source.driver as SegmentedDriver).close()
        a.close()
    }

    @Test
    fun `segmented driver rejects a midstream playlist switch to DRM without downloading new media`() = runTest {
        val calls = AtomicInteger()
        val requested = mutableListOf<String>()
        val provider = mockProvider { req ->
            val path = req.url.encodedPath
            requested.add(path)
            when {
                path.endsWith("/live/playlist.m3u8") && calls.incrementAndGet() == 1 -> respond(
                    "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n",
                    HttpStatusCode.OK
                )
                path.endsWith("/live/playlist.m3u8") -> respond(
                    "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:2\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXT-X-KEY:METHOD=NONE,URI=\"https://none.example/key?token=TOP_SECRET\"\n#EXTINF:2.0,\nseg_2.ts\n",
                    HttpStatusCode.OK
                )
                path.endsWith("seg_2.ts") -> respond("S2", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val channel = ChannelKey(CHATURBATE_PLATFORM_ID, "cb")
        val driver = ChaturbateSegmentedDriver(
            variantUrl = "https://edge.example/live/playlist.m3u8",
            timeline = TimelineKey(EpisodeKey(channel, "live"), "720p"),
            httpClientProvider = provider
        )
        assertEquals("seg_1.ts", driver.readWindow(null).units.single().resource.value.substringAfterLast('/'))
        val error = assertFailsWith<DriverError.PermanentUnit> { driver.readWindow(null) }
        assertTrue(error.message!!.contains("DRM-protected stream"))
        assertTrue(error.message!!.contains("SAMPLE-AES"))
        assertFalse(requested.any { it.endsWith("seg_2.ts") })
        driver.close()
    }
}
