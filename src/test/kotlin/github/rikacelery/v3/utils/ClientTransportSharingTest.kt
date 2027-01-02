package github.rikacelery.v3.utils

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * t37: a caller key is only a lease; the Ktor/OkHttp transport is shared by profile. These tests
 * use only loopback HTTP and no credentials. They specifically guard the ownership boundary:
 * evicting one room may never close a shared Dispatcher/ConnectionPool underneath another room.
 */
class ClientTransportSharingTest {
    private class LoopbackServer {
        private val executor = Executors.newCachedThreadPool()
        val hits = AtomicInteger(0)
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.createContext("/ok") { exchange ->
                hits.incrementAndGet()
                respond(exchange, "ok")
            }
            server.createContext("/echo") { exchange ->
                respond(exchange, exchange.requestHeaders.getFirst("Cookie").orEmpty())
            }
            server.executor = executor
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

        private fun respond(exchange: HttpExchange, text: String) {
            try {
                val bytes = text.encodeToByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } finally {
                exchange.close()
            }
        }

        fun stop() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private lateinit var http: LoopbackServer
    private val tag = System.nanoTime()

    @BeforeEach
    fun setUp() {
        ClientManager.close()
        http = LoopbackServer()
    }

    @AfterEach
    fun tearDown() {
        ClientManager.close()
        http.stop()
    }

    private suspend fun HttpClient.echo(path: String = "/echo"): String =
        get("${http.baseUrl}$path").bodyAsChannel().toByteArray().decodeToString()

    @Test
    fun `real driver and probe keys map to the expected role and pool policy`() {
        assertEquals("playlist", ClientManager.roleForTest("cb_model_${tag}_m3u8"))
        assertEquals("download", ClientManager.roleForTest("cb_model_${tag}_seg"))
        assertEquals("playlist", ClientManager.roleForTest("xhlive_${tag}_m3u8"))
        assertEquals("download", ClientManager.roleForTest("xhlive_${tag}_seg"))
        assertEquals("playlist", ClientManager.roleForTest("cb_m3u8_model_$tag"))
        assertEquals("master", ClientManager.roleForTest("xhlive_master_$tag"))
        assertEquals("playlist", ClientManager.roleForTest("xhlive_m3u8_$tag"))
        assertEquals("playlist", ClientManager.roleForTest("m3u8_legacy_$tag"))
        assertEquals("master", ClientManager.roleForTest("master_legacy_$tag"))
        assertEquals("preconfig", ClientManager.roleForTest("preconfig_legacy_$tag"))
        assertEquals("download", ClientManager.roleForTest("dl_legacy_$tag"))
        assertEquals("proxy", ClientManager.roleForTest("px_legacy_$tag"))
        assertEquals("other", ClientManager.roleForTest("api_other_$tag"))

        for (key in listOf("cb_x_${tag}_m3u8", "xhlive_${tag}_m3u8", "cb_m3u8_x_$tag", "xhlive_m3u8_$tag", "xhlive_master_$tag", "m3u8_legacy_$tag", "master_legacy_$tag", "preconfig_legacy_$tag")) {
            assertTrue(ClientManager.isStreamKeyForTest(key), "control key must use the 30s pool: $key")
        }
        for (key in listOf("cb_x_${tag}_seg", "xhlive_${tag}_seg", "dl_legacy_$tag", "px_legacy_$tag", "api_other_$tag")) {
            assertFalse(ClientManager.isStreamKeyForTest(key), "bulk/other key must keep the long pool: $key")
        }

        val playlist = "cb_${tag}_m3u8"
        val otherPlaylistKey = "cb_sibling_${tag}_m3u8"
        val download = "cb_${tag}_seg"
        val playlistClient = ClientManager.getClient(playlist)
        val sibling = ClientManager.getClient(otherPlaylistKey)
        val downloadClient = ClientManager.getClient(download)
        val http1Playlist = ClientManager.getClient(playlist, http1 = true)
        assertSame(playlistClient, sibling, "same role/flags share one transport")
        assertNotSame(playlistClient, downloadClient, "playlist and segment policy must not share a transport")
        assertNotSame(playlistClient, http1Playlist, "http1 flag is part of the transport profile")

        val diagnostics = ClientManager.diagnostics()
        val playlistProfile = diagnostics.transports.single { it.kind == "direct" && it.role == "playlist" && !it.http1 }
        assertEquals(2, playlistProfile.leases)
        assertEquals(256, playlistProfile.maxRequests)
        assertEquals(256, playlistProfile.maxRequestsPerHost)
        assertEquals(4, playlistProfile.poolMaxIdleConnections)
        assertEquals(30L, playlistProfile.poolKeepAliveSeconds)
        val downloadProfile = diagnostics.transports.single { it.kind == "direct" && it.role == "download" }
        assertEquals(256, downloadProfile.maxRequests)
        assertEquals(256, downloadProfile.maxRequestsPerHost)
        assertEquals(16, downloadProfile.poolMaxIdleConnections)
        assertEquals(300L, downloadProfile.poolKeepAliveSeconds)
    }

    @Test
    fun `bounded dispatcher env parsing falls back on invalid values`() {
        assertEquals(256, ClientManager.httpMaxRequests(null))
        assertEquals(256, ClientManager.httpMaxRequests(""))
        assertEquals(256, ClientManager.httpMaxRequests("0"))
        assertEquals(256, ClientManager.httpMaxRequests("-8"))
        assertEquals(256, ClientManager.httpMaxRequests("not-a-number"))
        assertEquals(64, ClientManager.httpMaxRequests("64"))
        assertEquals(512, ClientManager.httpMaxRequests(" 512 "))
    }

    @Test
    fun `evicting one key keeps sibling transport alive and only last lease closes`() = runBlocking {
        val keyA = "cb_shareA_${tag}_m3u8"
        val keyB = "cb_shareB_${tag}_m3u8"
        val keyC = "cb_shareC_${tag}_m3u8"
        val keyD = "cb_shareD_${tag}_m3u8"
        val a = ClientManager.getClient(keyA)
        val b = ClientManager.getClient(keyB)
        assertSame(a, b, "same profile keys must share the same Ktor client/transport")
        assertEquals("ok", b.get("${http.baseUrl}/ok").bodyAsText())
        assertEquals(1, http.hits.get())

        ClientManager.removeClient(keyA)
        // B's transport must not be closed by A's lease release: pooled/idle transport is still live.
        assertEquals("ok", b.get("${http.baseUrl}/ok").bodyAsText())
        val c = ClientManager.getClient(keyC)
        assertSame(b, c, "a new key attaches to the existing live transport after another key evicted")
        assertEquals("ok", c.get("${http.baseUrl}/ok").bodyAsText())
        val liveBeforeLast = ClientManager.diagnostics().transports.single { it.kind == "direct" && it.role == "playlist" }
        assertEquals(2, liveBeforeLast.leases, "only B and C leases remain; A was removed")
        assertFalse(liveBeforeLast.closed)

        ClientManager.removeClient(keyB)
        assertEquals("ok", c.get("${http.baseUrl}/ok").bodyAsText())
        val liveLast = ClientManager.diagnostics().transports.single { it.kind == "direct" && it.role == "playlist" }
        assertEquals(1, liveLast.leases)

        ClientManager.removeClient(keyC)
        assertTrue(ClientManager.diagnostics().transports.none { it.kind == "direct" && it.role == "playlist" },
            "last lease releases/closes the transport exactly once")
        ClientManager.removeClient(keyC) // idempotent; must not throw or double-close

        val d = ClientManager.getClient(keyD)
        assertNotSame(c, d, "a key acquired after full release gets a fresh transport")
        assertEquals("ok", d.get("${http.baseUrl}/ok").bodyAsText())
    }

    @Test
    fun `impersonated transports share within a cookie jar and isolate account jars`() = runBlocking {
        val jarA = "acctA_$tag"
        val jarB = "acctB_$tag"
        val keyA1 = "cb_jarA1_${tag}_m3u8"
        val keyA2 = "cb_jarA2_${tag}_m3u8"
        val keyB = "cb_jarB_${tag}_m3u8"
        assertTrue(ClientManager.seedImpersonatedCookies(jarA, "${http.baseUrl}/", "sessionid=A_secret; theme=dark"))
        assertTrue(ClientManager.seedImpersonatedCookies(jarB, "${http.baseUrl}/", "sessionid=B_secret"))

        val a1 = ClientManager.getImpersonatedClient(keyA1, expectSuccess = false, cookieJarKey = jarA)
        val a2 = ClientManager.getImpersonatedClient(keyA2, expectSuccess = false, cookieJarKey = jarA)
        val b = ClientManager.getImpersonatedClient(keyB, expectSuccess = false, cookieJarKey = jarB)
        assertSame(a1, a2, "anonymous/account keys sharing one cookie jar share one transport")
        assertNotSame(a1, b, "different account cookie jars must never share a transport")

        val cookieA = a1.echo()
        assertTrue(cookieA.contains("sessionid=A_secret"), "account A cookie missing: $cookieA")
        assertTrue(cookieA.contains("theme=dark"), "account A extra cookie missing: $cookieA")
        assertFalse(cookieA.contains("sessionid=B_secret"), "account B cookie leaked into A: $cookieA")
        val cookieB = b.echo()
        assertTrue(cookieB.contains("sessionid=B_secret"), "account B cookie missing: $cookieB")
        assertFalse(cookieB.contains("sessionid=A_secret"), "account A cookie leaked into B: $cookieB")
        assertTrue(a2.echo().contains("sessionid=A_secret"), "same jar keys must share the seeded cookies")

        val diag = ClientManager.diagnostics()
        val profileA = diag.transports.single {
            it.kind == "impersonated" && it.role == "playlist" && it.cookieJarKey == jarA && it.tlsProfile == "macChrome"
        }
        val profileB = diag.transports.single {
            it.kind == "impersonated" && it.role == "playlist" && it.cookieJarKey == jarB && it.tlsProfile == "macChrome"
        }
        assertEquals(2, profileA.leases)
        assertEquals(1, profileB.leases)

        ClientManager.removeClient(keyA1)
        assertTrue(a2.echo().contains("sessionid=A_secret"), "evicting one key in jar A must not disturb jar A sibling or its cookies")
        val afterEvictA1 = ClientManager.diagnostics().transports.single {
            it.kind == "impersonated" && it.role == "playlist" && it.cookieJarKey == jarA
        }
        assertEquals(1, afterEvictA1.leases)

        ClientManager.removeClient(keyA2)
        assertTrue(b.echo().contains("sessionid=B_secret"), "closing jar A's last lease must not affect account B's transport")
        assertTrue(ClientManager.diagnostics().transports.none {
            it.kind == "impersonated" && it.role == "playlist" && it.cookieJarKey == jarA
        })
        // Seeded cookies survive key/transport eviction within the same jar, without crossing jars.
        val a3 = ClientManager.getImpersonatedClient("cb_jarA3_${tag}_m3u8", expectSuccess = false, cookieJarKey = jarA)
        assertNotSame(a1, a3)
        assertTrue(a3.echo().contains("sessionid=A_secret"))
        assertFalse(a3.echo().contains("sessionid=B_secret"))
    }

    @Test
    fun `concurrent requests on one shared transport all succeed`() = runBlocking {
        val count = 128
        val keys = (1..count).map { "m3u8_load_${tag}_$it" }
        val clients = keys.map { ClientManager.getClient(it) }
        val shared = clients.first()
        assertTrue(clients.all { it === shared }, "all playlist keys should map to one shared client")
        val profile = ClientManager.diagnostics().transports.single { it.kind == "direct" && it.role == "playlist" }
        assertEquals(count, profile.leases)
        assertEquals(256, profile.maxRequests)
        assertEquals(256, profile.maxRequestsPerHost)

        val bodies = coroutineScope {
            clients.map { client ->
                async(Dispatchers.IO) { client.get("${http.baseUrl}/ok").bodyAsText() }
            }.awaitAll()
        }
        assertEquals(count, bodies.size)
        assertTrue(bodies.all { it == "ok" })
        assertEquals(count, http.hits.get(), "every queued request must complete successfully")
        keys.forEach { ClientManager.removeClient(it) }
        assertTrue(ClientManager.diagnostics().transports.none { it.kind == "direct" && it.role == "playlist" })
    }
}
