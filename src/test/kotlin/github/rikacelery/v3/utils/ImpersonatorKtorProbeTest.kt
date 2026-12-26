package github.rikacelery.v3.utils

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.chaturbate.*
import com.github.zhkl0228.impersonator.ImpersonatorFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClientFactory
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

class ImpersonatorKtorProbeTest {
    @Test
    fun `ktor okhttp engine sends impersonator fingerprint`() = runBlocking {
        assumeTrue(System.getenv("XHREC_RUN_FINGERPRINT_PROBE") == "1")
        val api = ImpersonatorFactory.macChrome()
        val base = OkHttpClientFactory.create(api).newHttpClient()
        val client = HttpClient(OkHttp) {
            expectSuccess = false
            // Avoid Ktor's DefaultTransform adding an early `Accept: */*` header; otherwise
            // the impersonator interceptor cannot restore the browser's header order.
            useDefaultTransformers = false
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 30_000
            }
            engine { preconfigured = base }
        }
        try {
            val response = client.get("https://tls.peet.ws/api/all")
            val body = response.bodyAsChannel().toByteArray().decodeToString()
            println("ktor status=${response.status.value} bytes=${body.length}")
            File("/tmp/peet-ktor-impersonator.json").writeText(body)
        } finally {
            client.close()
        }
    }

    @Test
    fun `ClientManager impersonated client sends the same impersonator fingerprint`() = runBlocking {
        assumeTrue(System.getenv("XHREC_RUN_FINGERPRINT_PROBE") == "1")
        val key = "fingerprint_probe"
        val client = DefaultHttpClientProvider.impersonated(key, expectSuccess = false)
        try {
            val response = client.get("https://tls.peet.ws/api/all")
            val body = response.bodyAsChannel().toByteArray().decodeToString()
            println("client-manager status=${response.status.value} bytes=${body.length}")
            File("/tmp/peet-clientmanager-impersonator.json").writeText(body)
        } finally {
            DefaultHttpClientProvider.evict(key)
        }
    }

    @Test
    fun `live Chaturbate room context works through the impersonated Ktor client`() = runBlocking {
        assumeTrue(System.getenv("XHREC_RUN_FINGERPRINT_PROBE") == "1")
        val slug = System.getenv("XHREC_FINGERPRINT_PROBE_ROOM") ?: return@runBlocking
        val api = github.rikacelery.v3.platforms.chaturbate.ChaturbateApiClient(
            github.rikacelery.v3.platforms.chaturbate.ChaturbateHosts.DEFAULT
        )
        try {
            val ctx = api.fetchRoomContext(slug)
            println("chaturbate room status=${ctx.roomStatus} hlsUrlLength=${ctx.hlsSource.length}")
            org.junit.jupiter.api.Assertions.assertTrue(ctx.roomStatus.isNotBlank())
        } finally {
            api.close()
        }
    }

    @Test
    fun `live Chaturbate HLS master loads through the impersonated Ktor client`() = runBlocking {
        assumeTrue(System.getenv("XHREC_RUN_FINGERPRINT_PROBE") == "1")
        val slug = System.getenv("XHREC_FINGERPRINT_PROBE_ROOM") ?: return@runBlocking
        val api = github.rikacelery.v3.platforms.chaturbate.ChaturbateApiClient(
            github.rikacelery.v3.platforms.chaturbate.ChaturbateHosts.DEFAULT
        )
        val key = "fingerprint_live_hls"
        try {
            val ctx = api.fetchRoomContext(slug)
            val origin = api.originForCurrentHost()
            val client = DefaultHttpClientProvider.impersonated(key, expectSuccess = false)
            val response = client.get(ctx.hlsSource) {
                header("Referer", "$origin/")
                header("Origin", origin)
            }
            val body = response.bodyAsChannel().toByteArray().decodeToString()
            println("chaturbate hls status=${response.status.value} host=${java.net.URI(ctx.hlsSource).host} bytes=${body.length}")
            org.junit.jupiter.api.Assertions.assertTrue(response.status.value in 200..299)
        } finally {
            DefaultHttpClientProvider.evict(key)
            api.close()
        }
    }

    @Test
    fun `live Chaturbate resolver reads a window and fetches a segment via impersonated clients`() = runBlocking {
        assumeTrue(System.getenv("XHREC_RUN_FINGERPRINT_PROBE") == "1")
        val slug = System.getenv("XHREC_FINGERPRINT_PROBE_ROOM") ?: return@runBlocking
        val api = ChaturbateApiClient(ChaturbateHosts.DEFAULT)
        val resolver = ChaturbateMediaSourceResolver(api, contextLookup = { null })
        try {
            val result = resolver.resolve(
                SourceRequest(ChannelKey(CHATURBATE_PLATFORM_ID, slug), quality = "highest")
            )
            assertTrue(result is SourceResult.Available, "resolve result: $result")
            val source = (result as SourceResult.Available).source
            val driver = source.driver as SegmentedDriver
            try {
                val window = driver.readWindow(null)
                assertTrue(window.units.isNotEmpty(), "empty media window")
                val bytes = driver.fetch(window.units.first().resource)
                println("chaturbate resolver units=${window.units.size} segmentBytes=${bytes.size} extension=${source.extension}")
                assertTrue(bytes.isNotEmpty(), "empty segment")
            } finally {
                driver.close()
            }
        } finally {
            api.close()
        }
    }
}
