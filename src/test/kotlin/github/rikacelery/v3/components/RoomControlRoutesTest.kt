package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.GetRooms
import github.rikacelery.v3.platform.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class RoomControlRoutesTest {
    @TempDir lateinit var dir: File

    private fun adapter(platform: String, policyKeys: Set<String> = setOf("recordPublic")) = object : PlatformAdapter {
        override val id = PlatformId(platform)
        override fun validatePolicy(policy: JsonObject) {
            require(policy.keys.all { it in policyKeys }) { "Unsupported policy key for $platform" }
        }
        override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
        override val media = MediaSourceResolver { error("not needed") }
    }

    @Test
    fun `legacy and v2 room control routes support lifecycle limits filters and settings`() = testApplication {
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(
            PlatformRegistry(
                listOf(
                    adapter("xhamsterlive", setOf("recordPublic", "recordFreeSpy", "autoPayTicket", "autoPaySpy")),
                    adapter("chaturbate", setOf("recordPublic", "recordPrivate", "recordGroup"))
                )
            ),
            config,
            scope
        )
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }

            // Legacy /add defaults to xhamsterlive; v2 requires platform.
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v2/add?name=a&token=test").status)
            val legacyAdd = client.get("/add?name=xh-room&quality=720p&limit=60&size=500M&active=true&token=test")
            assertEquals(HttpStatusCode.OK, legacyAdd.status)
            assertEquals("Room added: xh-room", legacyAdd.bodyAsText())

            val v2Add = client.get("/api/v2/add?platform=chaturbate&name=cb-room&quality=1080p&token=test")
            assertEquals(HttpStatusCode.OK, v2Add.status)
            val cbId = v2Add.bodyAsText().toLong()

            val xhId = runtime.requests.request<List<Room>>(GetRooms).first { it.name == "xh-room" }.id

            // Filters: chaturbate accepts private/group, rejects unknown or freespy.
            assertEquals(HttpStatusCode.OK, client.get("/filter?id=$cbId&kind=private&v=true&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/filter?id=$cbId&kind=group&v=true&token=test").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/filter?id=$cbId&kind=freespy&v=true&token=test").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/filter?id=$cbId&kind=bogus&v=true&token=test").status)

            // Quality / limit / sizelimit / activate / deactivate / break / restart.
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/quality?id=$cbId&q=480p&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/limit?id=$cbId&seconds=120&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/limit?id=$cbId&v=90&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/sizelimit?id=$cbId&size=1G&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/sizelimit?id=$cbId&v=2G&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/activate?id=$cbId&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/break?id=$cbId&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/restart?id=$cbId&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/restart?id=$cbId&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/deactivate?id=$cbId&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/accounts?id=$cbId&accounts=main,backup&token=test").status)

            val updatedCb = runtime.requests.request<List<Room>>(GetRooms).first { it.id == cbId }
            assertEquals("480p", updatedCb.settings.quality)
            assertEquals(90.seconds, updatedCb.settings.timeLimit)
            assertEquals(2L * 1024 * 1024 * 1024, updatedCb.settings.sizeLimitBytes)
            assertEquals(true, updatedCb.settings.accessPolicy["recordPrivate"]?.jsonPrimitive?.boolean)
            assertEquals(true, updatedCb.settings.accessPolicy["recordGroup"]?.jsonPrimitive?.boolean)
            assertEquals(setOf("main", "backup"), updatedCb.settings.accounts.map { it.id }.toSet())
            assertTrue(updatedCb.settings.accounts.all { it.platform == PlatformId("chaturbate") })
            assertFalse(updatedCb.armed)

            // POST /settings
            val newSettings = RoomSettings(quality = "720p", timeLimit = 30.seconds, sizeLimitBytes = 0L)
            val postSettings = client.post("/api/v2/settings?id=$xhId&token=test") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(newSettings))
            }
            assertEquals(HttpStatusCode.OK, postSettings.status)
            val updatedXh = runtime.requests.request<List<Room>>(GetRooms).first { it.id == xhId }
            assertEquals("720p", updatedXh.settings.quality)
            assertEquals(30.seconds, updatedXh.settings.timeLimit)

            // Remove
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/remove?id=$cbId&token=test").status)
            assertEquals(listOf(xhId), runtime.requests.request<List<Room>>(GetRooms).map { it.id })
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `graceful stop preserves armed state and stop server disarms and rejects duplicate call`() = testApplication {
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val stopped = AtomicInteger(0)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter("xhamsterlive"))), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime) { stopped.incrementAndGet() }.installApplication(this) }
            client.get("/add?name=keep-armed&active=true&token=test")
            val res1 = client.get("/graceful-stop?token=test")
            assertEquals(HttpStatusCode.OK, res1.status)
            assertTrue("OK" in res1.bodyAsText())
            assertEquals(1, stopped.get())
            assertTrue(ConfigComponent(file).load().rooms.single().armed)

            val res2 = client.get("/stop-server?token=test")
            assertEquals(HttpStatusCode.NotAcceptable, res2.status)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
