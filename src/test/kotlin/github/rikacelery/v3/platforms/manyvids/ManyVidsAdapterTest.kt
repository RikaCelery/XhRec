package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.AddRoom
import github.rikacelery.v3.events.ActivateRecordingCmd
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.events.SessionExit
import github.rikacelery.v3.exceptions.ModelNotFoundException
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.ServiceLoader
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class ManyVidsAdapterTest {
    @TempDir lateinit var dir: File

    private fun liveHtml(displayName: String = "Abbymora", streamingState: String = "PUBLIC") =
        """<html><head><title>$displayName Live Cam Show &amp; Free Chat - ManyVids</title></head><body><script>self.__next_f.push([1,"{\"roomState\":\"ONLINE\",\"streamingState\":\"$streamingState\"}"])</script><script>var unrelated = "You're not authorized to access this page."</script></body></html>"""

    private fun offlineHtml(displayName: String = "AmberThomson") =
        """<html><head><title>$displayName Live Cam Show &amp; Free Chat - ManyVids</title></head><body><script>self.__next_f.push([1,"{}"])</script></body></html>"""

    private fun notFoundHtml() =
        """<html><head><title></title></head><body><script>self.__next_f.push([1,"NEXT_HTTP_ERROR_FALLBACK;404 You're not authorized to access this page."])</script></body></html>"""

    private fun mockProvider(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ): HttpClientProvider {
        val client = HttpClient(MockEngine(handler)) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
        }
    }

    private fun MockRequestHandleScope.html(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()))

    private fun adapter(
        config: ManyVidsConfig = ManyVidsConfig(cacheTtlMs = 0),
        clockMs: () -> Long = { 1_000L },
        launcher: ManyVidsRtcStreamLauncher = ManyVidsRtcStreamLauncher { error("not launched in this test") },
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ) = ManyVidsAdapter(
        config = config,
        httpClientProvider = mockProvider(handler),
        baseUrlBuilder = { host -> "https://test.$host" },
        rtcLauncher = launcher,
        ioDispatcher = Dispatchers.Unconfined,
        clockMs = clockMs
    )

    @Test
    fun `service loader registers manyvids alongside existing platforms`() {
        val registry = PlatformRegistry(ServiceLoader.load(PlatformAdapter::class.java))
        assertTrue(MANYVIDS_PLATFORM_ID in registry.ids)
        assertTrue(PlatformId("xhamsterlive") in registry.ids)
        assertTrue(PlatformId("chaturbate") in registry.ids)
    }

    @Test
    fun `access policy only accepts recordPublic boolean`() {
        ManyVidsAccessPolicy.validate(buildJsonObject { })
        ManyVidsAccessPolicy.validate(buildJsonObject { put("recordPublic", false) })
        assertFailsWith<IllegalArgumentException> {
            ManyVidsAccessPolicy.validate(buildJsonObject { put("recordPrivate", true) })
        }
        assertFailsWith<IllegalArgumentException> {
            ManyVidsAccessPolicy.validate(buildJsonObject { put("recordPublic", "yes") })
        }
        assertEquals(false, ManyVidsAccessPolicy.fromJson(buildJsonObject { put("recordPublic", false) }).recordPublic)
    }

    @Test
    fun `config parses proxy options and rejects invalid values`() {
        val config = ManyVidsConfig.fromJson(buildJsonObject {
            put("platformHosts", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("www.manyvids.com"))
                add(kotlinx.serialization.json.JsonPrimitive("www.manyvids.com"))
            })
            put("proxyPath", "/app/tools/manyvids-proxy/bin/manyvids-proxy")
            put("ffmpegPath", "/usr/local/bin/ffmpeg")
            put("preset", "ultrafast")
            put("videoBitrate", 2500000)
            put("audioBitrate", 96000)
            put("startTimeoutSeconds", 12)
            put("idleTimeoutSeconds", 7)
            put("cacheTtlMs", 0)
            put("verboseProxy", true)
        })
        assertEquals(listOf("www.manyvids.com"), config.platformHosts)
        assertEquals("/app/tools/manyvids-proxy/bin/manyvids-proxy", config.proxyPath)
        assertEquals("/usr/local/bin/ffmpeg", config.ffmpegPath)
        assertEquals("ultrafast", config.preset)
        assertEquals(2_500_000, config.videoBitrate)
        assertEquals(96_000, config.audioBitrate)
        assertEquals(12, config.startTimeoutSeconds)
        assertEquals(7, config.idleTimeoutSeconds)
        assertEquals(0L, config.cacheTtlMs)
        assertTrue(config.verboseProxy)
        assertFailsWith<IllegalArgumentException> { ManyVidsConfig(preset = "") }
        assertFailsWith<IllegalArgumentException> { ManyVidsConfig(idleTimeoutSeconds = -1) }
        assertFailsWith<IllegalArgumentException> { ManyVidsConfig(platformHosts = listOf("https://www.manyvids.com")) }
    }

    @Test
    fun `page parser handles escaped RSC states and missing room payload`() {
        val live = ManyVidsPageParser.parse("abbymora", liveHtml())
        assertTrue(live.live)
        assertEquals("PUBLIC", live.streamingState)
        assertEquals("public", live.accessKind)
        assertEquals("Abbymora", live.displayName)

        val privateRoom = ManyVidsPageParser.parse("abbymora", liveHtml(streamingState = "PRIVATE"))
        assertEquals(LiveState.LIVE, privateRoom.liveState)
        assertEquals("private", privateRoom.accessKind)

        val offline = ManyVidsPageParser.parse("amberthomson", offlineHtml())
        assertFalse(offline.live)
        assertEquals(LiveState.OFFLINE, offline.liveState)
        assertEquals("AmberThomson", offline.displayName)
        assertNull(offline.accessKind)
    }

    @Test
    fun `channel resolver normalizes URLs and propagates unknown channel`() = runTest {
        val a = adapter { req ->
            when (req.url.encodedPath) {
                "/live/cam/mixed_case" -> html(liveHtml(displayName = "MixedCase"))
                else -> html(notFoundHtml(), HttpStatusCode.NotFound)
            }
        }
        val ref = a.channels.resolve("https://www.manyvids.com/live/cam/Mixed_Case/?utm_source=x")
        assertEquals(ChannelKey(MANYVIDS_PLATFORM_ID, "mixed_case"), ref.key)
        assertEquals("MixedCase", ref.displayName)
        assertFailsWith<ModelNotFoundException> { a.channels.resolve("missing-room") }
        assertFailsWith<IllegalArgumentException> { a.channels.resolve("not a handle") }
        a.close()
    }

    @Test
    fun `broadcast monitor keeps episode across live polls and starts new one after offline`() = runTest {
        var html = liveHtml()
        val a = adapter { html(html) }
        val channel = ChannelKey(MANYVIDS_PLATFORM_ID, "abbymora")
        val first = a.broadcasts.read(channel)
        assertEquals(LiveState.LIVE, first.state)
        assertEquals("public", first.accessKind)
        assertNotNull(first.episode)

        val second = a.broadcasts.read(channel)
        assertEquals(first.episode, second.episode)
        assertEquals(2L, second.version)

        html = offlineHtml("Abbymora")
        val offline = a.broadcasts.read(channel)
        assertEquals(LiveState.OFFLINE, offline.state)
        assertNull(offline.episode)
        assertNull(offline.accessKind)

        html = liveHtml()
        val restarted = a.broadcasts.read(channel)
        assertNotEquals(first.episode, restarted.episode)
        a.close()
    }

    @Test
    fun `access planner allows public and denies private, offline and disabled public`() = runTest {
        var html = liveHtml()
        val a = adapter { html(html) }
        val channel = ChannelKey(MANYVIDS_PLATFORM_ID, "abbymora")
        fun request(
            observation: BroadcastObservation,
            policy: kotlinx.serialization.json.JsonObject = buildJsonObject { },
            accessKind: String? = observation.accessKind
        ) =
            AccessRequest(
                channel = channel,
                episode = observation.episode ?: EpisodeKey(channel, "placeholder"),
                accounts = emptySet(),
                observationVersion = observation.version ?: 0,
                settingsVersion = 1,
                policy = policy,
                accessKind = accessKind
            )

        val public = a.broadcasts.read(channel)
        val allowed = a.access.plan(request(public))
        assertIs<AccessDecision.Reuse>(allowed)
        assertNull(allowed.grant.account)
        assertIs<AccessDecision.Denied>(a.access.plan(request(public, buildJsonObject { put("recordPublic", false) })))

        html = liveHtml(streamingState = "PRIVATE")
        val privateObservation = a.broadcasts.read(channel)
        assertIs<AccessDecision.Denied>(a.access.plan(request(privateObservation)))

        html = offlineHtml()
        val offline = a.broadcasts.read(channel)
        assertIs<AccessDecision.Wait>(a.access.plan(request(offline, accessKind = null)))
        a.close()
    }

    @Test
    fun `media resolver returns continuous MPEG-TS driver that needs reconnect and raw archive`() = runTest {
        var html = liveHtml()
        val a = adapter { html(html) }
        val channel = ChannelKey(MANYVIDS_PLATFORM_ID, "abbymora")
        val observation = a.broadcasts.read(channel)
        val grant = GrantRef(observation.episode!!, null)
        val result = a.media.resolve(SourceRequest(channel, "highest", grant, observation))
        val source = assertIs<SourceResult.Available>(result).source
        assertIs<ManyVidsRtcDriver>(source.driver)
        assertIs<ContinuousDriver>(source.driver)
        assertEquals("ts", source.extension)
        assertFalse(source.capabilities.independentlyDecodable)
        assertFalse(source.capabilities.stablePositions)

        val writer = WriterCapabilities(unitCut = true, independentFiles = true, rawArchive = true)
        val rejected = assertIs<NegotiationResult.Rejected>(
            CapabilityNegotiator.negotiate(source, writer, RecordingRequirements())
        )
        assertTrue("allowed cut boundary" in rejected.missing)
        assertTrue("allowed output" in rejected.missing)
        val accepted = assertIs<NegotiationResult.Accepted>(
            CapabilityNegotiator.negotiate(
                source, writer,
                RecordingRequirements(
                    allowedCuts = setOf(CutPrecision.RECONNECT),
                    allowedOutputs = setOf(OutputMode.RAW_ARCHIVE)
                )
            )
        )
        assertEquals(CutPrecision.RECONNECT, accepted.capabilities.cut)
        assertEquals(OutputMode.RAW_ARCHIVE, accepted.capabilities.output)
        assertFalse(accepted.capabilities.exactResume)

        html = offlineHtml("Abbymora")
        val unavailable = assertIs<SourceResult.Unavailable>(
            a.media.resolve(SourceRequest(channel, "highest"))
        )
        assertTrue(unavailable.reason.contains("offline"))
        a.close()
    }

    @Test
    fun `proxy command forwards native SDK proxy config without browser tooling`() {
        val config = ManyVidsConfig(
            proxyPath = "/app/tools/manyvids-proxy/bin/manyvids-proxy",
            ffmpegPath = "/opt/ffmpeg",
            preset = "ultrafast",
            videoBitrate = 2_500_000,
            audioBitrate = 96_000,
            startTimeoutSeconds = 12,
            idleTimeoutSeconds = 7,
            verboseProxy = true
        )
        val command = DefaultManyVidsRtcStreamLauncher(config)
            .command(ManyVidsRoom("abbymora", "Abbymora", "ONLINE", "PUBLIC"))
        assertEquals("/app/tools/manyvids-proxy/bin/manyvids-proxy", command[0])
        assertTrue(command.contains("--stdout"))
        assertTrue(command.contains("--stop-on-stdin-eof"))
        assertTrue(command.contains("--verbose"))
        assertFalse(command.any { it.contains("node") || it.contains("chrome") || it.contains(".mjs") })
        assertEquals("https://www.manyvids.com/live/cam/abbymora", command[command.indexOf("--url") + 1])
        assertEquals("/opt/ffmpeg", command[command.indexOf("--ffmpeg") + 1])
        assertEquals("ultrafast", command[command.indexOf("--preset") + 1])
        assertEquals("2500000", command[command.indexOf("--video-bitrate") + 1])
        assertEquals("96000", command[command.indexOf("--audio-bitrate") + 1])
        assertEquals("12s", command[command.indexOf("--start-timeout") + 1])
        assertEquals("7s", command[command.indexOf("--idle-timeout") + 1])
        assertFalse(command.any { it == "--out" })
    }

    private class FakeRtcStream(
        private val data: ByteArray,
        private val exit: Int,
        override val lastError: String? = null
    ) : ManyVidsRtcStream {
        override val input: InputStream = ByteArrayInputStream(data)
        var closed = false
        override fun exitValue(): Int = exit
        override fun close() { closed = true }
    }

    @Test
    fun `rtc driver returns helper bytes and closes helper`() = runTest {
        val stream = FakeRtcStream("abcdef".encodeToByteArray(), 0)
        val room = ManyVidsRoom("abbymora", "Abbymora", "ONLINE", "PUBLIC")
        val driver = ManyVidsRtcDriver(room, ManyVidsRtcStreamLauncher { stream }, Dispatchers.Unconfined, bufferSize = 4)
        val reader = driver.open()
        val bytes = mutableListOf<Byte>()
        while (true) {
            val part = reader.read() ?: break
            part.forEach { bytes.add(it) }
        }
        assertEquals("abcdef", bytes.toByteArray().decodeToString())
        reader.close()
        assertTrue(stream.closed)
    }

    @Test
    fun `rtc driver surfaces nonzero helper exit as temporary failure`() = runTest {
        val stream = FakeRtcStream("x".encodeToByteArray(), 7, "gateway discovery failed")
        val room = ManyVidsRoom("abbymora", "Abbymora", "ONLINE", "PUBLIC")
        val driver = ManyVidsRtcDriver(room, ManyVidsRtcStreamLauncher { stream }, Dispatchers.Unconfined, bufferSize = 4)
        val reader = driver.open()
        assertEquals("x", reader.read()?.decodeToString())
        val failure = assertFailsWith<DriverError.Temporary> { reader.read() }
        assertTrue(failure.message!!.contains("exited 7"))
        assertTrue(failure.message!!.contains("gateway discovery failed"))
        reader.close()
        assertTrue(stream.closed)
    }

    @Test
    fun `platform runtime records raw MPEG-TS from manyvids continuous driver`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val exits = Channel<SessionExit>(Channel.UNLIMITED)
        val payload = "TS-ONE-CONTINUOUS-STREAM".encodeToByteArray()
        val stream = FakeRtcStream(payload, 0)
        val launcher = ManyVidsRtcStreamLauncher { stream }
        val adapter = adapter(config = ManyVidsConfig(cacheTtlMs = 0), launcher = launcher) { html(liveHtml()) }
        val runtime = RecorderRuntime(
            PlatformRegistry(listOf(adapter)),
            SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path),
            scope,
            minOutputBytes = 0
        )
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is FileReady) files.send(event)
                if (event is SessionExit) exits.send(event)
                return event
            }
        })
        try {
            runtime.start()
            val settings = RoomSettings(
                requirements = RecordingRequirements(
                    allowedCuts = setOf(CutPrecision.RECONNECT),
                    allowedOutputs = setOf(OutputMode.RAW_ARCHIVE)
                )
            )
            val roomId = runtime.requests.request<github.rikacelery.v3.events.RoomAddedResponse>(
                AddRoom(MANYVIDS_PLATFORM_ID, "abbymora", settings)
            ).roomId
            runtime.requests.request<github.rikacelery.v3.events.OkResponse>(ActivateRecordingCmd(roomId))
            val ready = withTimeout(5.seconds) { files.receive() }
            assertEquals(roomId, ready.roomId)
            assertEquals("ts", ready.file.extension)
            assertContentEquals(payload, ready.file.readBytes())
            withTimeout(5.seconds) { exits.receive() }
            assertTrue(stream.closed)
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }
}
