package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import github.rikacelery.v3.RecorderRuntime
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class HttpRoutesTest {
    @TempDir lateinit var dir: File

    @Test
    fun `routes require platform identity and reject unregistered adapters`() = testApplication {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(emptyList()), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/list").status)
            assertEquals("[]", client.get("/platforms?token=test").bodyAsText())
            assertEquals(HttpStatusCode.BadRequest, client.get("/add?name=a&token=test").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/add?name=a&platform=unknown&token=test").status)
            assertEquals("[]", client.get("/list?token=test").bodyAsText())
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `unauthorized writes have no effect on room or persisted configuration`() = testApplication {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "secret")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("mock")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("must not activate") }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(adapter.id, "mock-http-room"))
            val file = File(config.configPath)
            val before = file.readText()
            for (route in listOf("activate", "remove", "quality")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get("/$route?id=${room.roomId}&q=low").status)
            }
            assertEquals(before, file.readText())
            assertFalse(runtime.requests.request<List<Room>>(GetRooms).single().armed)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
