package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HostFailover
import github.rikacelery.v3.utils.HttpClientProvider
import github.rikacelery.v3.utils.LogSafe
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.TextContent
import io.ktor.http.formUrlEncode
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

internal const val CHATURBATE_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

class ChaturbateRateLimitException(
    message: String,
    val httpStatus: Int? = null,
    val retryAfterMs: Long = 180_000L
) : RuntimeException(message)

data class ChaturbateOnlineRoom(
    val username: String,
    val currentShow: String
)

data class ChaturbateRoomContext(
    val roomStatus: String,
    val hlsSource: String,
    val cmafEdge: Boolean = false,
    val broadcasterUsername: String? = null,
    val restricted: Boolean = false,
    val roomUid: String? = null,
)

data class ChaturbateAblyAuth(
    val token: String,
    val channels: Map<String, String>,
    val host: String,
    val fallbackHosts: List<String> = emptyList(),
)

class ChaturbateApiClient(
    private val hosts: ChaturbateHosts,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    private val thumbUrlBuilder: (String, String) -> String = { host, slug -> "https://$host/ri/$slug.jpg" },
    private val clientKeyPrefix: String = "cb",
    private val bulkCacheTtlMs: Long = 20_000L,
    private val rateLimitCooldownMs: Long = 180_000L,
    private val affiliateWm: String = "DkfRj",
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val logger = LoggerFactory.getLogger(ChaturbateApiClient::class.java)
    private val failover = HostFailover(hosts.platformHosts)
    private val apiKey = "${clientKeyPrefix}_api"
    private val thumbKey = "${clientKeyPrefix}_thumb"
    private val thumbClient by lazy {
        httpClientProvider.impersonated(
            thumbKey,
            expectSuccess = false,
            cookieJarKey = CHATURBATE_ANONYMOUS_COOKIE_JAR
        )
    }

    private fun apiClient(cookieJarKey: String): HttpClient =
        httpClientProvider.impersonated(apiKey, expectSuccess = false, cookieJarKey = cookieJarKey)

    private val bulkMutex = Mutex()
    @Volatile private var cachedSnapshot: Map<String, ChaturbateOnlineRoom>? = null
    @Volatile private var cachedAtMs: Long = 0L
    @Volatile private var rateLimitedUntilMs: Long = 0L

    fun refererFor(slug: String): String {
        val host = failover.currentHost() ?: ChaturbateHosts.DEFAULT_PLATFORM_HOSTS.first()
        return baseUrlBuilder(host).trimEnd('/') + "/$slug/"
    }

    fun originForCurrentHost(): String {
        val host = failover.currentHost() ?: ChaturbateHosts.DEFAULT_PLATFORM_HOSTS.first()
        return baseUrlBuilder(host).trimEnd('/')
    }

    /**
     * The public site origin a browser player uses for mmcdn. StreaMonitor always sends this
     * origin/referer for playlists and segments, even after the API host failed over to en.*.
     */
    fun mediaOrigin(): String = baseUrlBuilder(hosts.platformHosts.first()).trimEnd('/')

    private fun apiUrl(host: String, path: String): String =
        baseUrlBuilder(host.trim().trimEnd('/')).trimEnd('/') + "/" + path.trimStart('/')

    private fun checkCooldown() {
        if (rateLimitCooldownMs <= 0L) return
        val remaining = rateLimitedUntilMs - clockMs()
        if (remaining > 0L) {
            throw ChaturbateRateLimitException(
                "chaturbate rate-limit/cloudflare cooldown active (${remaining}ms remaining)",
                retryAfterMs = remaining
            )
        }
    }

    private fun recordRateLimit(reason: String, httpStatus: Int? = null): Nothing {
        if (rateLimitCooldownMs > 0L) {
            rateLimitedUntilMs = clockMs() + rateLimitCooldownMs
        }
        throw ChaturbateRateLimitException(reason, httpStatus, rateLimitCooldownMs)
    }

    suspend fun fetchOnlineRoomsSnapshot(): Map<String, ChaturbateOnlineRoom>? = bulkMutex.withLock {
        val existing = cachedSnapshot
        if (existing != null && bulkCacheTtlMs > 0L && (clockMs() - cachedAtMs) < bulkCacheTtlMs) {
            return@withLock existing
        }
        checkCooldown()
        val host = failover.currentHost() ?: return@withLock null
        val url = apiUrl(host, "affiliates/api/onlinerooms/?format=json&wm=$affiliateWm")
        val client = apiClient(CHATURBATE_ANONYMOUS_COOKIE_JAR)
        val response = try {
            client.get(url) {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("chaturbate onlinerooms request failed: {}", e.javaClass.simpleName, e)
            return@withLock null
        }
        val status = response.status.value
        val body = response.bodyAsChannel().toByteArray().decodeToString()
        if (isCloudflareOrRateLimit(status, response.headers, body)) {
            recordRateLimit("chaturbate onlinerooms blocked (HTTP $status)", status)
        }
        if (status !in 200..299) {
            return@withLock null
        }
        val array = runCatching { Json.parseToJsonElement(body).jsonArray }.getOrElse {
            if (isHtmlChallenge(body)) {
                recordRateLimit("chaturbate onlinerooms returned HTML challenge (HTTP $status)", status)
            }
            return@withLock null
        }
        val map = HashMap<String, ChaturbateOnlineRoom>(array.size)
        for (elem in array) {
            val obj = elem as? JsonObject ?: continue
            val username = obj["username"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: continue
            val currentShow = obj["current_show"]?.jsonPrimitive?.contentOrNull.orEmpty()
            map[username.lowercase()] = ChaturbateOnlineRoom(username = username, currentShow = currentShow)
        }
        cachedSnapshot = map
        cachedAtMs = clockMs()
        failover.markSuccess(host)
        return@withLock map
    }

    suspend fun fetchRoomContext(
        slug: String,
        cookie: String = "",
        cookieJarKey: String = CHATURBATE_ANONYMOUS_COOKIE_JAR
    ): ChaturbateRoomContext {
        checkCooldown()
        var lastErr: Throwable? = null
        val tried = HashSet<String>()
        val client = apiClient(cookieJarKey)
        val cookieHeader = if (cookie.isNotEmpty()) {
            var seeded = false
            for (host in hosts.platformHosts) {
                if (httpClientProvider.seedImpersonatedCookies(
                        cookieJarKey,
                        baseUrlBuilder(host).trimEnd('/') + "/",
                        cookie
                    )
                ) seeded = true
            }
            if (seeded) "" else cookie
        } else cookie
        repeat(failover.hosts.size.coerceAtLeast(1)) {
            val host = failover.currentHost() ?: throw IllegalStateException("no chaturbate host configured")
            if (!tried.add(host)) return@repeat
            val referer = apiUrl(host, "$slug/")
            try {
                val result = if (cookie.isBlank()) {
                    val ajax = fetchEdgeHlsAjax(client, host, slug, cookieHeader, referer)
                    ajax ?: fetchContextPrimary(client, host, slug, cookieHeader, referer)
                } else {
                    val primary = fetchContextPrimary(client, host, slug, cookieHeader, referer)
                    if (primary != null) {
                        if (ChaturbateStatus.isPublic(primary.roomStatus) && primary.hlsSource.isBlank()) {
                            fetchEdgeHlsAjax(client, host, slug, cookieHeader, referer) ?: primary
                        } else primary
                    } else {
                        fetchEdgeHlsAjax(client, host, slug, cookieHeader, referer)
                    }
                }
                if (result != null) {
                    failover.markSuccess(host)
                    return result
                }
                lastErr = IllegalStateException("chaturbate context unavailable on $host")
                failover.markFailure(host)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelNotFoundException) {
                throw e
            } catch (e: ChaturbateRateLimitException) {
                throw e
            } catch (e: Exception) {
                val failure: Throwable = if (e is SecurityException) {
                    IllegalStateException(
                        "Chaturbate TLS impersonation failed (${e.message ?: "SecurityException"}). " +
                            "Run with OpenJDK/Temurin 17 or the official Docker image; Oracle JRE and other strict JCE runtimes " +
                            "may reject the shaded BouncyCastle provider.",
                        e,
                    )
                } else e
                lastErr = failure
                logger.warn(
                    "chaturbate host {} request failed: errorClass={} reason={}",
                    host, LogSafe.errorClass(failure), LogSafe.reason(failure), failure
                )
                failover.markFailure(host)
            }
        }
        throw lastErr ?: IllegalStateException("no chaturbate host available")
    }

    private suspend fun fetchContextPrimary(
        client: HttpClient,
        host: String,
        slug: String,
        cookieHeader: String,
        referer: String
    ): ChaturbateRoomContext? {
        val res = client.get(apiUrl(host, "api/chatvideocontext/$slug/")) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
            header(HttpHeaders.Referrer, referer)
            if (cookieHeader.isNotEmpty()) header("Cookie", cookieHeader)
        }
        val status = res.status.value
        val body = res.bodyAsChannel().toByteArray().decodeToString()
        if (status == HttpStatusCode.NotFound.value && res.headers["cf-mitigated"] == null) {
            throw ModelNotFoundException("Model not found: $slug")
        }
        if (isCloudflareOrRateLimit(status, res.headers, body)) {
            recordRateLimit("chaturbate chatvideocontext blocked (HTTP $status)", status)
        }
        if (status !in 200..299) return null
        val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val roomStatus = json["room_status"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val hlsSource = json["hls_source"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return ChaturbateRoomContext(
            roomStatus = roomStatus,
            hlsSource = hlsSource,
            cmafEdge = json["cmaf_edge"]?.jsonPrimitive?.booleanOrNull ?: false,
            broadcasterUsername = json["broadcaster_username"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
            restricted = ChaturbateStatus.isPublic(roomStatus) && hlsSource.isBlank(),
            roomUid = json["room_uid"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
        )
    }

    /** Resolve the stable room uid used by Chaturbate's Ably push channels. */
    suspend fun fetchRoomUid(slug: String, cookieJarKey: String = CHATURBATE_ANONYMOUS_COOKIE_JAR): String? {
        checkCooldown()
        val client = apiClient(cookieJarKey)
        val tried = HashSet<String>()
        repeat(failover.hosts.size.coerceAtLeast(1)) {
            val host = failover.currentHost() ?: return null
            if (!tried.add(host)) return null
            val referer = apiUrl(host, "$slug/")
            try {
                val ctx = fetchContextPrimary(client, host, slug, "", referer)
                val uid = ctx?.roomUid
                if (uid != null) {
                    failover.markSuccess(host)
                    return uid
                }
                failover.markFailure(host)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelNotFoundException) {
                throw e
            } catch (e: ChaturbateRateLimitException) {
                throw e
            } catch (e: Exception) {
                logger.warn("chaturbate host {} room uid failed: {}", host, e.javaClass.simpleName, e)
                failover.markFailure(host)
            }
        }
        return null
    }

    /**
     * Obtain an Ably access token for recording-room event topics. Anonymous is sufficient for
     * public room events; the room page supplies the CSRF token used by push_service/auth.
     */
    suspend fun fetchAblyAuth(
        csrfSlug: String,
        roomUids: Collection<String>,
        cookieJarKey: String = CHATURBATE_ANONYMOUS_COOKIE_JAR,
    ): ChaturbateAblyAuth? {
        if (roomUids.isEmpty()) return null
        checkCooldown()
        val client = apiClient(cookieJarKey)
        val tried = HashSet<String>()
        val topics = buildJsonObject {
            for (uid in roomUids.distinct()) {
                for (topic in ChaturbateEventSource.ROOM_TOPICS) {
                    put("$topic#$topic:$uid", buildJsonObject { put("broadcaster_uid", uid) })
                }
            }
        }
        repeat(failover.hosts.size.coerceAtLeast(1)) {
            val host = failover.currentHost() ?: return null
            if (!tried.add(host)) return null
            val origin = baseUrlBuilder(host).trimEnd('/')
            val referer = "$origin/$csrfSlug/"
            try {
                val page = client.get(referer) {
                    header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                    header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
                }
                val html = page.bodyAsChannel().toByteArray().decodeToString()
                if (page.status.value !in 200..299) {
                    failover.markFailure(host)
                    return@repeat
                }
                val csrf = Regex("csrftoken:\\s*'([^']+)'").find(html)?.groupValues?.get(1).orEmpty()
                val response = client.post(apiUrl(host, "push_service/auth/")) {
                    header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                    header(HttpHeaders.Origin, origin)
                    header(HttpHeaders.Referrer, referer)
                    header("X-Requested-With", "XMLHttpRequest")
                    header("X-CSRFToken", csrf)
                    header(HttpHeaders.Accept, "application/json")
                    setBody(TextContent(
                        Parameters.build {
                            append("presence_id", "-xhrec" + System.currentTimeMillis())
                            append("topics", topics.toString())
                            append("backend", "a")
                        }.formUrlEncode(),
                        ContentType.Application.FormUrlEncoded
                    ))
                }
                val body = response.bodyAsChannel().toByteArray().decodeToString()
                if (response.status.value !in 200..299) {
                    failover.markFailure(host)
                    return@repeat
                }
                val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@repeat
                val token = json["token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return@repeat
                val channels = (json["channels"] as? JsonObject)?.mapNotNull { (key, value) ->
                    value.jsonPrimitive.contentOrNull?.let { key to it }
                }?.toMap().orEmpty()
                val settings = json["settings"] as? JsonObject
                val realtimeHost = settings?.get("host")?.jsonPrimitive?.contentOrNull
                    ?.takeIf(String::isNotBlank) ?: return@repeat
                val fallbacks = (settings["fallback_hosts"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                failover.markSuccess(host)
                return ChaturbateAblyAuth(token, channels, realtimeHost, fallbacks)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("chaturbate ably auth failed on {}: {}", host, e.javaClass.simpleName, e)
                failover.markFailure(host)
            }
        }
        return null
    }

    private suspend fun fetchEdgeHlsAjax(
        client: HttpClient,
        host: String,
        slug: String,
        cookieHeader: String,
        referer: String
    ): ChaturbateRoomContext? {
        val origin = baseUrlBuilder(host.trim().trimEnd('/')).trimEnd('/')
        val response = client.post(apiUrl(host, "get_edge_hls_url_ajax/")) {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.Referrer, referer)
            header("X-Requested-With", "XMLHttpRequest")
            header(HttpHeaders.Accept, "application/json, text/plain, */*")
            header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
            header(HttpHeaders.CacheControl, "no-cache")
            header(HttpHeaders.Pragma, "no-cache")
            if (cookieHeader.isNotEmpty()) header("Cookie", cookieHeader)
            setBody(TextContent(
                Parameters.build {
                    append("room_slug", slug)
                    append("bandwidth", "high")
                }.formUrlEncode(),
                ContentType.Application.FormUrlEncoded
            ))
        }
        val status = response.status.value
        val body = response.bodyAsChannel().toByteArray().decodeToString()
        if (status == HttpStatusCode.NotFound.value && response.headers["cf-mitigated"] == null) {
            throw ModelNotFoundException("Model not found: $slug")
        }
        if (isCloudflareOrRateLimit(status, response.headers, body)) {
            recordRateLimit("chaturbate get_edge_hls_url_ajax blocked (HTTP $status)", status)
        }
        if (status !in 200..299) return null
        val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val roomStatus = json["room_status"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = json["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val cmafEdge = json["cmaf_edge"]?.jsonPrimitive?.booleanOrNull ?: false
        val success = json["success"]?.jsonPrimitive?.booleanOrNull
        if (roomStatus.isBlank() && success == false) return null
        return ChaturbateRoomContext(
            roomStatus = roomStatus,
            hlsSource = url,
            cmafEdge = cmafEdge,
            broadcasterUsername = null,
            restricted = ChaturbateStatus.isPublic(roomStatus) && url.isBlank()
        )
    }

    suspend fun fetchThumbnail(slug: String): ByteArray? {
        val url = thumbUrlBuilder(hosts.thumbHost, slug)
        val response = thumbClient.get(url) {
            header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
        }
        if (response.status.value !in 200..299) return null
        return response.bodyAsChannel().toByteArray().takeIf { it.isNotEmpty() }
    }

    fun close() {
        httpClientProvider.evict(apiKey)
        httpClientProvider.evict(thumbKey)
    }

    companion object {
        private val CHALLENGE_MARKERS = listOf(
            "cloudflare",
            "just a moment",
            "attention required",
            "cf-challenge",
            "turnstile",
            "verify you are human"
        )

        private fun isHtmlChallenge(body: String): Boolean {
            val lower = body.trimStart().lowercase()
            if (!lower.startsWith("<!doctype html") && !lower.startsWith("<html")) return false
            return CHALLENGE_MARKERS.any { it in lower }
        }

        internal fun isCloudflareOrRateLimit(status: Int, headers: Headers, body: String): Boolean {
            if (headers["cf-mitigated"] != null) return true
            if (status == 429 || status == 403 || status == 503) return true
            return isHtmlChallenge(body)
        }
    }
}
