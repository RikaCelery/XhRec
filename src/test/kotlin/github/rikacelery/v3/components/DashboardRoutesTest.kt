package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class DashboardRoutesTest {
    @TempDir lateinit var dir: File

    @Test
    fun `exclusive private p2p is displayed as private live status`() {
        for (kind in listOf("p2p", "p2pVoice")) {
            val session = RoomSession(1, SchedulerState.Armed, LiveState.LIVE, "", accessKind = kind)
            assertEquals("private", session.liveStatus(), kind)
        }
    }

    private fun mockAdapter(platform: String, supportsPolicyKeys: Set<String> = setOf("recordPublic")) = object : PlatformAdapter {
        override val id = PlatformId(platform)
        override fun validatePolicy(policy: JsonObject) {
            require(policy.keys.all { it in supportsPolicyKeys }) { "Unsupported policy key" }
        }
        override val channels = ChannelResolver { input -> ChannelRef(ChannelKey(id, "$platform-$input"), input) }
        override val media = MediaSourceResolver { error("unused") }
    }

    @Test
    fun `root serves dashboard without auth and protects API endpoints`() = testApplication {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "tok-123")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(
            PlatformRegistry(listOf(mockAdapter("xhamsterlive"), mockAdapter("chaturbate"))),
            config,
            scope
        )
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }

            val root = client.get("/")
            assertEquals(HttpStatusCode.OK, root.status)
            assertEquals("no-referrer", root.headers["Referrer-Policy"])
            assertEquals(HttpStatusCode.NoContent, client.get("/favicon.ico").status)
            val html = root.bodyAsText()
            assertTrue("id=\"login\"" in html)
            assertTrue("/platforms" in html)
            assertFalse("<a :href=\"info.url\"" in html)
            assertTrue("{{info.label}}" in html)

            for (path in listOf("/dashboard", "/list", "/status", "/api/v2/list", "/api/v2/status", "/platforms")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status, "expected 401 for $path")
                val bearer = client.get(path) { header(HttpHeaders.Authorization, "Bearer tok-123") }
                assertEquals(HttpStatusCode.OK, bearer.status, "expected 200 (Bearer) for $path")
                val query = client.get("$path?token=tok-123")
                assertEquals(HttpStatusCode.OK, query.status, "expected 200 (query) for $path")
            }
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `dashboard disambiguates same-name rooms across platforms and exposes filter flags`() = testApplication {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val xh = mockAdapter("xhamsterlive", setOf("recordPublic", "recordFreeSpy"))
        val cb = mockAdapter("chaturbate", setOf("recordPublic", "recordPrivate", "recordGroup"))
        val runtime = RecorderRuntime(PlatformRegistry(listOf(xh, cb)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }

            val xhRoom = runtime.requests.request<RoomAddedResponse>(AddRoom(xh.id, "shared"))
            val cbRoom = runtime.requests.request<RoomAddedResponse>(AddRoom(cb.id, "shared"))
            assertNotEquals(xhRoom.roomId, cbRoom.roomId)
            runtime.requests.request<OkResponse>(SetRoomAccounts(xhRoom.roomId, setOf("main")))

            runtime.bus.publish(DownloadStarted(xhRoom.roomId, 1, "https://cdn.example/xh.mp4", 1000L))
            runtime.bus.publish(DownloadStarted(cbRoom.roomId, 1, "https://cdn.example/cb.m4s", 2000L))
            // Allow MetricComponent actor to consume published events.
            runtime.requests.request<Map<Long, Map<String, Any>>>(GetRoomDetailedStatus)

            val payload = Json.parseToJsonElement(
                client.get("/dashboard?token=test").bodyAsText()
            ).jsonObject

            val rooms = payload.getValue("rooms").jsonArray
            assertEquals(2, rooms.size)
            val xhJson = rooms.first { it.jsonObject["id"]?.jsonPrimitive?.long == xhRoom.roomId }.jsonObject
            val cbJson = rooms.first { it.jsonObject["id"]?.jsonPrimitive?.long == cbRoom.roomId }.jsonObject
            assertEquals("xhamsterlive", xhJson["platform"]?.jsonPrimitive?.content)
            assertEquals("xhamsterlive-shared", xhJson["nativeId"]?.jsonPrimitive?.content)
            assertEquals(listOf("main"), xhJson["accounts"]?.jsonArray?.map { it.jsonPrimitive.content })
            assertEquals(emptyList(), cbJson["accounts"]?.jsonArray?.map { it.jsonPrimitive.content })
            assertEquals(true, xhJson["recordFreeSpy"]?.jsonPrimitive?.boolean)
            assertEquals("chaturbate", cbJson["platform"]?.jsonPrimitive?.content)
            assertEquals("chaturbate-shared", cbJson["nativeId"]?.jsonPrimitive?.content)
            assertEquals(false, cbJson["recordFreeSpy"]?.jsonPrimitive?.boolean)
            assertEquals(false, cbJson["recordPrivate"]?.jsonPrimitive?.boolean)
            assertEquals(false, cbJson["recordGroup"]?.jsonPrimitive?.boolean)

            val statuses = payload.getValue("statuses").jsonObject
            assertEquals(2, statuses.size)
            assertTrue(statuses.keys.any { it.startsWith("xhamsterlive:shared#${xhRoom.roomId}") })
            assertTrue(statuses.keys.any { it.startsWith("chaturbate:shared#${cbRoom.roomId}") })

            val listv2 = payload.getValue("listv2").jsonArray
            assertEquals(2, listv2.size)
            val legacyList = Json.parseToJsonElement(client.get("/list?token=test").bodyAsText()).jsonArray
            assertEquals(2, legacyList.size)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `dashboard status and metrics expose effective resolved quality without restarting on limit edits`() = testApplication {
        val resolveCount = java.util.concurrent.atomic.AtomicInteger(0)
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("qmock")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { request ->
                resolveCount.incrementAndGet()
                val ep = EpisodeKey(request.channel, "live-1")
                val timeline = TimelineKey(ep, "960p")
                val driver = object : SegmentedDriver {
                    override val positioning: Positioning? = null
                    private var emitted = false
                    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                        if (!emitted) {
                            emitted = true
                            return MediaWindow(
                                listOf(
                                    MediaUnit(
                                        resource = ResourceRef("https://secret.example/s1?token=hide-me"),
                                        position = MediaPosition(timeline, "2212"),
                                        stableId = "2212",
                                        initialization = ResourceRef("https://secret.example/init.mp4?token=hide-me")
                                    )
                                )
                            )
                        }
                        awaitCancellation()
                    }
                    override suspend fun fetch(resource: ResourceRef): ByteArray = "DATA".encodeToByteArray()
                }
                SourceResult.Available(
                    MediaSource(
                        resource = ResourceRef("live"),
                        driver = driver,
                        capabilities = SourceCapabilities(completeUnits = true, stablePositions = true, independentlyDecodable = true),
                        timeline = timeline,
                        extension = "ts",
                        quality = "960p"
                    )
                )
            }
        }
        val startedLabels = java.util.Collections.synchronizedList(mutableListOf<String>())
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 0)
        runtime.bus.installHook(object : github.rikacelery.v3.hooks.EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is DownloadStarted) startedLabels.add(event.url)
                return event
            }
        })
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val added = runtime.requests.request<RoomAddedResponse>(
                AddRoom(adapter.id, "qroom", armed = true)
            )
            withTimeout(5_000) {
                while (runtime.scheduler.snapshot().firstOrNull { it.roomId == added.roomId }?.state != SchedulerState.Recording) {
                    delay(10)
                }
            }
            val dashboard = Json.parseToJsonElement(client.get("/dashboard?token=test").bodyAsText()).jsonObject
            assertEquals("highest", dashboard.getValue("rooms").jsonArray.single().jsonObject["quality"]?.jsonPrimitive?.content)
            val session = dashboard.getValue("listv2").jsonArray.single().jsonObject.getValue("session").jsonObject
            assertEquals(true, session["active"]?.jsonPrimitive?.boolean)
            assertEquals("960p", session["quality"]?.jsonPrimitive?.content)

            val v2Status = Json.parseToJsonElement(client.get("/api/v2/status?token=test").bodyAsText()).jsonArray.single().jsonObject
            assertEquals("960p", v2Status["quality"]?.jsonPrimitive?.content)

            val metrics = client.get("/metrics?token=test").bodyAsText()
            assertTrue("xhrec_quality{roomId=\"${added.roomId}\",quality=\"960p\"} 1" in metrics)
            withTimeout(5_000) {
                while (synchronized(startedLabels) { startedLabels.size } < 2) delay(10)
            }
            val labels = synchronized(startedLabels) { startedLabels.toList() }
            assertEquals(listOf("task=1/-1 [init]", "task=1/0 [seq=2212]"), labels)
            assertTrue(labels.none { "hide-me" in it || "secret.example" in it })

            // Updating timeLimit while recording must not mistake "960p" != "highest" for a quality change.
            assertEquals(HttpStatusCode.OK, client.get("/limit?id=${added.roomId}&seconds=120&token=test").status)
            delay(50)
            assertEquals(1, resolveCount.get())
            val afterDashboard = Json.parseToJsonElement(client.get("/dashboard?token=test").bodyAsText()).jsonObject
            assertEquals(
                "960p",
                afterDashboard.getValue("listv2").jsonArray.single().jsonObject.getValue("session").jsonObject["quality"]?.jsonPrimitive?.content
            )
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
