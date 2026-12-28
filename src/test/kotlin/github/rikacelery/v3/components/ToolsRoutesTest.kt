package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RuntimeTuning
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.events.GetRooms
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.xhamsterlive.*
import github.rikacelery.v3.utils.CdnSelector
import github.rikacelery.v3.utils.CdnSelectorProvider
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class ToolsRoutesTest {
    @TempDir lateinit var dir: File

    private fun tokensProvider(tokens: () -> Long, calls: AtomicInteger? = null): HttpClientProvider {
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("/api/front/v3/config/initial")) {
                if (request.headers[HttpHeaders.Cookie]?.contains("private-cookie") == true) {
                    calls?.incrementAndGet()
                }
                respond(
                    """{"initial":{"client":{"user":{"tokens":${tokens()}}}}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
        }
    }

    @Test
    fun `hosts persist and account credentials stay private`() = testApplication {
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val account = XHamsterLiveAccount("internal", 42, "alice", "private-cookie")
        val adapter = XHamsterLiveAdapter(
            XHamsterLiveConfig(accounts = listOf(account)),
            httpClientProvider = tokensProvider({ 0L })
        )
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val users = client.get("/users?token=test").bodyAsText()
            assertEquals(setOf("id", "userId", "username", "coins", "default"),
                Json.parseToJsonElement(users).jsonArray.single().jsonObject.keys)
            assertEquals("internal",
                Json.parseToJsonElement(users).jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
            assertTrue(Json.parseToJsonElement(users).jsonArray.single().jsonObject.getValue("default").jsonPrimitive.boolean)
            val hosts = client.submitForm("/config/hosts?token=test", parameters {
                append("thumbHost", "cdn.example")
            })
            assertEquals(HttpStatusCode.OK, hosts.status)
            assertEquals("cdn.example", adapter.hosts()["thumbHost"]?.jsonPrimitive?.content)
            assertEquals(adapter.hosts(), ConfigComponent(file).load().hosts[adapter.id.value])
            assertFalse(file.readText().contains(account.cookie))
            adapter.cdnSelector.recordFailure("cdn.example", CdnSelector.Kind.PLAYLIST)
            assertTrue(adapter.cdnSelector.snapshot().single().cooling)
            client.get("/cdn/clear-cooldown?host=cdn.example&token=test")
            assertFalse(adapter.cdnSelector.snapshot().single().cooling)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `users refresh fetches live tokens and atomically persists only coins`() = testApplication {
        val xhlFile = File(dir, "xhamsterlive.json")
        xhlFile.writeText(
            """{"custom":"keep","accounts":[{"id":"main","userId":42,"username":"alice","cookie":"private-cookie","coins":0,"note":"keep"}]}"""
        )
        val calls = AtomicInteger()
        val adapter = XHamsterLiveAdapter(
            XHamsterLiveConfig.fromEnvOrFile(xhlFile.path),
            httpClientProvider = tokensProvider({ 123_456L }, calls)
        )
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(
            PlatformRegistry(listOf(adapter)), config, scope,
            tuning = RuntimeTuning(accountRefreshInterval = kotlin.time.Duration.ZERO)
        )
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val users = Json.parseToJsonElement(client.get("/users?token=test").bodyAsText()).jsonArray
            assertEquals(123_456L, users.single().jsonObject.getValue("coins").jsonPrimitive.long)
            assertEquals(1, calls.get())

            val saved = Json.parseToJsonElement(xhlFile.readText()).jsonObject
            val account = saved.getValue("accounts").jsonArray.single().jsonObject
            assertEquals(123_456L, account.getValue("coins").jsonPrimitive.long)
            assertEquals("private-cookie", account.getValue("cookie").jsonPrimitive.content)
            assertEquals("keep", account.getValue("note").jsonPrimitive.content)
            assertEquals("keep", saved.getValue("custom").jsonPrimitive.content)

            // Within the short per-account TTL /users reuses the just-refreshed snapshot.
            client.get("/users?token=test")
            assertEquals(1, calls.get())
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `runtime periodically refreshes account coins from the website`() = runBlocking {
        val xhlFile = File(dir, "xhamsterlive.json")
        xhlFile.writeText(
            """{"accounts":[{"id":"main","userId":42,"username":"alice","cookie":"private-cookie","coins":999}]}"""
        )
        val tokens = AtomicLong(0L)
        val calls = AtomicInteger()
        val adapter = XHamsterLiveAdapter(
            XHamsterLiveConfig.fromEnvOrFile(xhlFile.path),
            httpClientProvider = tokensProvider({ tokens.get() }, calls),
            balanceRefreshTtlMs = 0
        )
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(
            PlatformRegistry(listOf(adapter)), config, scope,
            tuning = RuntimeTuning(accountRefreshInterval = 100.milliseconds)
        )
        suspend fun savedCoins(): Long =
            Json.parseToJsonElement(xhlFile.readText()).jsonObject
                .getValue("accounts").jsonArray.single().jsonObject
                .getValue("coins").jsonPrimitive.long
        suspend fun awaitSavedCoins(expected: Long) = withTimeout(5_000) {
            while (savedCoins() != expected) delay(20)
        }
        runtime.start()
        try {
            withTimeout(3_000) { while (calls.get() == 0) delay(20) }
            // A real zero balance must be persisted too, not mistaken for a failed fetch.
            awaitSavedCoins(0L)
            tokens.set(111L)
            awaitSavedCoins(111L)
            tokens.set(222L)
            awaitSavedCoins(222L)
            assertTrue(calls.get() >= 3)
            assertEquals(222L, adapter.users().single().coins)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `mask toggle log level and cdn-only adapter clear cooldown work`() = testApplication {
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val selector = CdnSelector("cdn-only")
        val cdnOnlyAdapter = object : PlatformAdapter, CdnSelectorProvider {
            override val id = PlatformId("cdnonly")
            override val cdnSelector = selector
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(cdnOnlyAdapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }

            val initialMask = client.get("/mask/status?token=test").bodyAsText().toBoolean()
            val toggled = client.get("/mask/toggle?token=test").bodyAsText().toBoolean()
            assertEquals(!initialMask, toggled)
            assertEquals(toggled, ConfigComponent(file).load().mask)
            // Restore original mask state.
            client.get("/mask/toggle?token=test")

            val logInfo = Json.parseToJsonElement(client.get("/log/level?token=test").bodyAsText()).jsonObject
            assertTrue("levels" in logInfo && "level" in logInfo)
            val originalLevel = logInfo.getValue("level").jsonPrimitive.content
            assertEquals(
                HttpStatusCode.BadRequest,
                client.submitForm("/log/level?token=test", parameters { append("level", "NOT_A_LEVEL") }).status
            )
            assertEquals(
                HttpStatusCode.OK,
                client.submitForm("/log/level?token=test", parameters { append("level", "DEBUG") }).status
            )
            assertEquals("DEBUG", ConfigComponent(file).load().logLevel)
            client.submitForm("/log/level?token=test", parameters { append("level", originalLevel) })

            selector.recordFailure("edge.cdnonly", CdnSelector.Kind.SEGMENT)
            assertTrue(selector.snapshot().single().cooling)
            assertEquals(HttpStatusCode.OK, client.get("/cdn/clear-cooldown?platform=cdnonly&host=edge.cdnonly&token=test").status)
            assertFalse(selector.snapshot().single().cooling)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }

    @Test
    fun `favorites candidates and import add disarmed rooms idempotently`() = testApplication {
        val file = File(dir, "rooms.json")
        val config = SystemConfig(dir, dir, 0, false, file.path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val mockClient = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.contains("/favorites") -> respond(
                    """{"modelIds":[101,102]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                path.endsWith("/models/101/cam") -> respond(
                    """{"user":{"user":{"username":"fav_one"}}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                path.endsWith("/models/102/cam") -> respond(
                    """{"user":{"user":{"username":"fav_two"}}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                else -> respond("{}", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }) { expectSuccess = false }
        val provider = object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean) = mockClient
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean) = mockClient
        }
        val account = XHamsterLiveAccount("acc1", 42, "alice", "cookie=1")
        val adapter = XHamsterLiveAdapter(XHamsterLiveConfig(accounts = listOf(account)), httpClientProvider = provider)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }

            val candidates = Json.parseToJsonElement(
                client.get("/favorites/candidates?users=42&token=test").bodyAsText()
            ).jsonArray
            assertEquals(2, candidates.size)
            assertEquals("fav_one", candidates[0].jsonObject["name"]?.jsonPrimitive?.content)
            assertEquals(false, candidates[0].jsonObject["existing"]?.jsonPrimitive?.boolean)

            val firstImport = client.submitForm("/favorites/import?token=test", parameters { append("ids", "101,102") })
            assertEquals(HttpStatusCode.OK, firstImport.status)
            assertTrue("Imported 2 room(s)" in firstImport.bodyAsText())
            val rooms = runtime.requests.request<List<Room>>(GetRooms)
            assertEquals(2, rooms.size)
            assertTrue(rooms.none { it.armed })

            val secondImport = client.submitForm("/favorites/import?token=test", parameters { append("ids", "101,102") })
            assertEquals(HttpStatusCode.OK, secondImport.status)
            assertEquals("No favorites imported", secondImport.bodyAsText())
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
