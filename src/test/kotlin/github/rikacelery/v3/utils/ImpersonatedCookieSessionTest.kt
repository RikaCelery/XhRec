package github.rikacelery.v3.utils

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImpersonatedCookieSessionTest {
    private lateinit var server: HttpServer
    private var port: Int = 0

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
        port = server.address.port
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val cookie = exchange.requestHeaders.getFirst("Cookie")
            when (exchange.requestURI.path) {
                "/setA" -> {
                    exchange.responseHeaders.add("Set-Cookie", "sid=A; Path=/; Max-Age=3600")
                    respond(exchange, "A")
                }
                "/setB" -> {
                    exchange.responseHeaders.add("Set-Cookie", "sid=B; Path=/; Max-Age=3600")
                    respond(exchange, "B")
                }
                else -> respond(exchange, cookie.orEmpty())
            }
        } finally {
            exchange.close()
        }
    }

    private fun respond(exchange: HttpExchange, text: String) {
        val bytes = text.encodeToByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private suspend fun cookieEcho(client: io.ktor.client.HttpClient, path: String): String =
        client.get("http://127.0.0.1:$port$path").bodyAsChannel().toByteArray().decodeToString()

    @Test
    fun `impersonated clients share cookies within a jar and isolate account jars`() = runBlocking {
        val key = "cookie_probe_${System.nanoTime()}"
        val jarA = "$key-a"
        val jarB = "$key-b"
        val a = DefaultHttpClientProvider.impersonated(key, expectSuccess = false, cookieJarKey = jarA)
        val b = DefaultHttpClientProvider.impersonated(key, expectSuccess = false, cookieJarKey = jarB)
        try {
            cookieEcho(a, "/setA")
            assertTrue(cookieEcho(a, "/echo").contains("sid=A"))
            assertFalse(cookieEcho(b, "/echo").contains("sid=A"), "a different jar must not see account A's cookie")
            cookieEcho(b, "/setB")
            val echoA = cookieEcho(a, "/echo")
            assertTrue(echoA.contains("sid=A"))
            assertFalse(echoA.contains("sid=B"), "account B's cookie must not leak into account A's jar")
        } finally {
            DefaultHttpClientProvider.evict(key)
        }
    }

    @Test
    fun `seeded account cookies are sent from the impersonated jar without a manual header`() = runBlocking {
        val key = "cookie_seed_probe_${System.nanoTime()}"
        val jar = "$key-jar"
        val otherJar = "$key-other"
        assertTrue(DefaultHttpClientProvider.seedImpersonatedCookies(jar, "http://127.0.0.1:$port/", "sessionid=seed; theme=dark"))
        val seeded = DefaultHttpClientProvider.impersonated(key, expectSuccess = false, cookieJarKey = jar)
        val other = DefaultHttpClientProvider.impersonated(key, expectSuccess = false, cookieJarKey = otherJar)
        try {
            val echo = cookieEcho(seeded, "/echo")
            assertTrue(echo.contains("sessionid=seed"), "seeded cookie missing: $echo")
            assertTrue(echo.contains("theme=dark"), "seeded cookie missing: $echo")
            assertFalse(cookieEcho(other, "/echo").contains("sessionid=seed"))
        } finally {
            DefaultHttpClientProvider.evict(key)
        }
    }
}