package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.AddRoom
import github.rikacelery.v3.events.GetRooms
import github.rikacelery.v3.events.RoomAddedResponse
import github.rikacelery.v3.platform.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.*

class HistoryRoutesTest {
    @TempDir lateinit var dir: File

    private fun adapter(platform: String) = object : PlatformAdapter {
        override val id = PlatformId(platform)
        override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
        override val media = MediaSourceResolver { error("inactive room") }
        override val previews = PreviewProvider {
            val image = BufferedImage(16, 9, BufferedImage.TYPE_INT_RGB)
            val output = ByteArrayOutputStream()
            ImageIO.write(image, "jpg", output)
            output.toByteArray()
        }
    }

    @Test
    fun previewsAndGridResolveTheSamePlatformRoom() = testApplication {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter("first"), adapter("second"))), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            for (platform in listOf("first", "second")) {
                runtime.requests.request<RoomAddedResponse>(AddRoom(PlatformId(platform), "same"))
            }
            val room = runtime.requests.request<List<Room>>(GetRooms).first { it.channel.key.platform.value == "first" }
            val id = room.id
            runtime.preview.collect(listOf(room))
            assertEquals(HttpStatusCode.BadRequest, client.get("/preview/index?name=same&token=test").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/preview/index?name=same&platform=second&token=test").status)
            val index = Json.parseToJsonElement(client.get("/preview/index?id=$id&token=test").bodyAsText()).jsonObject
            assertEquals(1, index.getValue("count").jsonPrimitive.int)
            assertEquals(0, index.getValue("samples").jsonArray.single().jsonObject.getValue("index").jsonPrimitive.int)
            val sprite = client.get("/preview/sprite?name=same&platform=first&token=test")
            assertEquals(HttpStatusCode.OK, sprite.status)
            val image = ImageIO.read(sprite.readRawBytes().inputStream())
            assertEquals(1920, image.width)
            assertEquals(720, image.height)
            assertEquals(HttpStatusCode.OK, client.get("/preview/latest?id=$id&token=test").status)

            runtime.history.sample(mapOf(id to "groupShow"))
            val grid = Json.parseToJsonElement(client.get("/model/schedule/grid?id=$id&forecast=1&token=test").bodyAsText()).jsonObject
            val slots = grid.getValue("history").jsonArray.single().jsonObject.getValue("slots").jsonPrimitive.content
            assertEquals(144, slots.length)
            assertTrue('2' in slots)
            assertEquals(144, grid.getValue("forecast").jsonArray.single().jsonObject.getValue("slots").jsonArray.size)
            assertEquals(HttpStatusCode.OK, client.get("/model/schedule?id=$id&token=test").status)
            assertEquals(HttpStatusCode.OK, client.get("/model/schedule/all?token=test").status)

            val mlStatus = Json.parseToJsonElement(client.get("/ml/status?token=test").bodyAsText()).jsonObject
            assertTrue("scheduleSamples" in mlStatus && "scheduleModelReady" in mlStatus)
            val mlTrain = Json.parseToJsonElement(client.get("/ml/train?token=test").bodyAsText()).jsonObject
            assertEquals(true, mlTrain["ok"]?.jsonPrimitive?.boolean)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `preview latest detects PNG and WebP content types and collect preserves the native PNG`() = testApplication {
        val pngBytes = ByteArrayOutputStream().also { out ->
            val argb = BufferedImage(16, 9, BufferedImage.TYPE_INT_ARGB)
            ImageIO.write(argb, "png", out)
        }.toByteArray()
        val webpBytes = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0, 0, 0, 0,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte()
        )
        var nextBytes: ByteArray = pngBytes
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("imgmock")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
            override val previews = PreviewProvider { nextBytes }
        }
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val added = runtime.requests.request<RoomAddedResponse>(AddRoom(adapter.id, "img-room"))
            val room = runtime.requests.request<List<Room>>(GetRooms).single()

            // Before collect(): /preview/latest falls back to live snapshot bytes and preserves PNG/WebP content types.
            val pngRes = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, pngRes.status)
            assertEquals(ContentType.Image.PNG, pngRes.contentType())

            nextBytes = webpBytes
            val webpRes = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, webpRes.status)
            assertEquals(ContentType("image", "webp"), webpRes.contentType())

            // collect() keeps the original PNG sample; latest serves it without conversion.
            nextBytes = pngBytes
            runtime.preview.collect(listOf(room))
            val collected = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, collected.status)
            assertEquals(ContentType.Image.PNG, collected.contentType())
            assertContentEquals(pngBytes, collected.readRawBytes())
            val sprite = client.get("/preview/sprite?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, sprite.status)
            assertEquals(ContentType.Image.JPEG, sprite.contentType())
            assertNotNull(ImageIO.read(sprite.readRawBytes().inputStream()))
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `offline XHammer avatar is served as cached WebP when no live samples exist`() = testApplication {
        val webp = Base64.getDecoder().decode(
            "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAwA0JaQAA3AA/vuUAAA="
        )
        var avatarFetches = 0
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("xhamsterlive")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
            override val previews = PreviewProvider { null }
            override val avatars = AvatarProvider { avatarFetches++; webp }
        }
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val added = runtime.requests.request<RoomAddedResponse>(AddRoom(adapter.id, "214193862"))
            val index = Json.parseToJsonElement(client.get("/preview/index?id=${added.roomId}&token=test").bodyAsText()).jsonObject
            assertEquals(0, index.getValue("count").jsonPrimitive.int)
            assertTrue(index.getValue("avatar").jsonPrimitive.boolean)
            assertTrue(index.getValue("avatarAt").jsonPrimitive.long > 0L)

            val latest = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, latest.status)
            assertEquals(ContentType("image", "webp"), latest.contentType())
            assertContentEquals(webp, latest.readRawBytes())
            assertContentEquals(webp, client.get("/preview/latest?id=${added.roomId}&token=test").readRawBytes())
            assertEquals(1, avatarFetches, "avatar should be fetched once and then served from disk")
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `collect decodes and preserves a WebP platform snapshot with the Java WebP plugin`() = testApplication {
        val webp = Base64.getDecoder().decode(
            "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAwA0JaQAA3AA/vuUAAA="
        )
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("xhamsterlive")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
            override val previews = PreviewProvider { webp }
        }
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val added = runtime.requests.request<RoomAddedResponse>(AddRoom(adapter.id, "214193862"))
            val room = runtime.requests.request<List<Room>>(GetRooms).single()
            runtime.preview.collect(listOf(room))
            val index = Json.parseToJsonElement(client.get("/preview/index?id=${added.roomId}&token=test").bodyAsText()).jsonObject
            assertEquals(1, index.getValue("count").jsonPrimitive.int)
            val latest = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, latest.status)
            assertEquals(ContentType("image", "webp"), latest.contentType())
            assertContentEquals(webp, latest.readRawBytes())
            val sprite = client.get("/preview/sprite?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, sprite.status)
            assertEquals(ContentType.Image.JPEG, sprite.contentType())
            assertNotNull(ImageIO.read(sprite.readRawBytes().inputStream()))
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `prefer avatar serves the offline avatar even when a recent live sample exists`() = testApplication {
        val webp = Base64.getDecoder().decode(
            "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAwA0JaQAA3AA/vuUAAA="
        )
        val png = ByteArrayOutputStream().also { out ->
            ImageIO.write(BufferedImage(16, 9, BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("xhamsterlive")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
            override val previews = PreviewProvider { png }
            override val avatars = AvatarProvider { webp }
        }
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val added = runtime.requests.request<RoomAddedResponse>(AddRoom(adapter.id, "214193862"))
            val room = runtime.requests.request<List<Room>>(GetRooms).single()
            val index = Json.parseToJsonElement(client.get("/preview/index?id=${added.roomId}&token=test").bodyAsText()).jsonObject
            assertEquals(0, index.getValue("count").jsonPrimitive.int)
            assertTrue(index.getValue("avatar").jsonPrimitive.boolean)
            // A live/recording request (avatar=0) must use the live snapshot, never the cached avatar.
            val liveOnly = client.get("/preview/latest?id=${added.roomId}&avatar=0&token=test")
            assertEquals(HttpStatusCode.OK, liveOnly.status)
            assertEquals(ContentType.Image.PNG, liveOnly.contentType())
            assertContentEquals(png, liveOnly.readRawBytes())
            runtime.preview.collect(listOf(room))
            val collectedIndex = Json.parseToJsonElement(client.get("/preview/index?id=${added.roomId}&token=test").bodyAsText()).jsonObject
            assertEquals(1, collectedIndex.getValue("count").jsonPrimitive.int)
            val avatar = client.get("/preview/latest?id=${added.roomId}&avatar=1&token=test")
            assertEquals(HttpStatusCode.OK, avatar.status)
            assertEquals(ContentType("image", "webp"), avatar.contentType())
            assertContentEquals(webp, avatar.readRawBytes())
            val sample = client.get("/preview/latest?id=${added.roomId}&token=test")
            assertEquals(HttpStatusCode.OK, sample.status)
            assertEquals(ContentType.Image.PNG, sample.contentType())
            assertContentEquals(png, sample.readRawBytes())
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
