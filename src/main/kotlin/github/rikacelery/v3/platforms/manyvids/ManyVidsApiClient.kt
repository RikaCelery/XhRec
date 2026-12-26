package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

private const val MANYVIDS_BROWSER_UA =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

class ManyVidsApiClient(
    private val hosts: List<String>,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    private val cacheTtlMs: Long = 10_000L,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private data class CachedRoom(val room: ManyVidsRoom, val fetchedAtMs: Long)

    private val cache = ConcurrentHashMap<String, CachedRoom>()
    private val clientKey = "manyvids_page"
    private val pageClient: HttpClient by lazy {
        httpClientProvider.impersonated(
            clientKey,
            expectSuccess = false,
            cookieJarKey = "manyvids:anonymous"
        )
    }

    private fun pageUrl(host: String, slug: String): String =
        baseUrlBuilder(host.trim().trimEnd('/')).trimEnd('/') + "/live/cam/" + slug

    suspend fun fetchRoom(slug: String, force: Boolean = false): ManyVidsRoom {
        val now = clockMs()
        if (!force) {
            val cached = cache[slug]
            if (cached != null && cacheTtlMs > 0 && now - cached.fetchedAtMs < cacheTtlMs) {
                return cached.room
            }
        }
        var lastError: Exception? = null
        for (host in hosts) {
            try {
                val room = fetchFromHost(host, slug)
                cache[slug] = CachedRoom(room, now)
                return room
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelNotFoundException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("no manyvids platform host configured")
    }

    private suspend fun fetchFromHost(host: String, slug: String): ManyVidsRoom {
        val response = pageClient.get(pageUrl(host, slug)) {
            header(HttpHeaders.UserAgent, MANYVIDS_BROWSER_UA)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
            header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
            header(HttpHeaders.CacheControl, "no-cache")
            header(HttpHeaders.Pragma, "no-cache")
        }
        val status = response.status.value
        val body = response.bodyAsChannel().toByteArray().decodeToString()
        if (status == HttpStatusCode.NotFound.value) {
            throw ModelNotFoundException("manyvids channel not found: $slug")
        }
        if (status !in 200..299) {
            throw IllegalStateException("manyvids page HTTP $status from $host")
        }
        return ManyVidsPageParser.parse(slug, body)
    }

    fun close() {
        cache.clear()
        httpClientProvider.evict(clientKey)
    }
}
