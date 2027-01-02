package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.exceptions.DeletedException
import github.rikacelery.v3.exceptions.ModelNotFoundException
import github.rikacelery.v3.exceptions.RenameException
import github.rikacelery.v3.utils.*
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.*
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

private val RENAME_REGEX = Regex("Model has new name: newName=(.*)")
private const val FREE_SPYING = "freeSpying"
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

sealed interface PaidCallOutcome {
    data object Accepted : PaidCallOutcome
    data class Rejected(val code: String) : PaidCallOutcome
    data class Retryable(val code: String) : PaidCallOutcome
    data class NotSent(val code: String) : PaidCallOutcome
    data class Unknown(val code: String) : PaidCallOutcome
}
data class PreparedPaidCall(
    val cookie: String,
    val url: String,
    val put: Boolean,
    val body: String,
)
sealed interface PaidPreparation {
    data class Ready(val call: PreparedPaidCall) : PaidPreparation
    data class Failed(val code: String) : PaidPreparation
}

private fun JsonElement.primitiveText(name: String): String? =
    ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull

internal fun throwBroadcast404(body: String): Nothing {
    val reason = runCatching { Json.parseToJsonElement(body).String("description") }.getOrNull()
        ?: throw IllegalStateException("request api failed")
    when {
        reason.matches(RENAME_REGEX) -> throw RenameException(RENAME_REGEX.find(reason)!!.groupValues[1])
        reason == "model already deleted" -> throw DeletedException()
        else -> throw ModelNotFoundException(reason)
    }
}

class XHamsterLiveApiClient(
    @Volatile private var hosts: XHamsterLiveHosts,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    private val thumbUrlBuilder: (String, Long, String) -> String = { host, ts, id ->
        "https://$host/thumbs/$ts/$id"
    },
    private val clientKeyPrefix: String = "xhlive"
) {
    private val logger = LoggerFactory.getLogger(XHamsterLiveApiClient::class.java)
    private val failover = HostFailover(hosts.platformHosts)
    private val apiKey = "${clientKeyPrefix}_api"
    private val thumbKey = "${clientKeyPrefix}_thumb"
    private val apiClient by lazy { httpClientProvider.proxied(apiKey, http1 = true, expectSuccess = false) }
    private val paidClient: Lazy<HttpClient> = lazy { httpClientProvider.singleShot("${clientKeyPrefix}_paid", expectSuccess = false) }
    private val thumbClient by lazy { httpClientProvider.direct(thumbKey, expectSuccess = false) }

    private fun is4xx(e: Throwable): Boolean =
        e is ClientRequestException && e.response.status.value in 400..499

    private fun apiUrl(host: String, path: String): String =
        baseUrlBuilder(host.trim().trimEnd('/')).trimEnd('/') + "/" + path.trimStart('/')

    private suspend fun <T> withHostFallback(
        stopIf: (Throwable) -> Boolean = { false },
        block: suspend (String) -> T
    ): T {
        var lastErr: Throwable? = null
        val tried = HashSet<String>()
        repeat(failover.hosts.size.coerceAtLeast(1)) {
            val host = failover.currentHost() ?: throw IllegalStateException("no platform host configured")
            if (!tried.add(host)) return@repeat
            try {
                val result = block(host)
                failover.markSuccess(host)
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stopIf(e)) throw e
                lastErr = e
                logger.warn("xhamsterlive host {} request failed: {}", host, e.javaClass.simpleName, e)
                failover.markFailure(host)
            }
        }
        throw lastErr ?: IllegalStateException("no platform host available")
    }

    private suspend fun ensure2xx(host: String, response: HttpResponse): HttpResponse {
        val status = response.status.value
        if (status !in 200..299) {
            val msg = "HTTP $status from $host"
            if (status in 400..499) throw ClientRequestException(response, msg)
            throw IllegalStateException(msg)
        }
        return response
    }

    fun updateHosts(next: XHamsterLiveHosts) {
        hosts = next
        failover.updateHosts(next.platformHosts)
    }

    suspend fun favoriteIds(account: XHamsterLiveAccount): List<Long> {
        val response = withHostFallback { host ->
            withRetry(3) {
                ensure2xx(host, apiClient.get(apiUrl(host, "api/front/users/${account.userId}/favorites")) {
                    header(HttpHeaders.Cookie, account.cookie)
                })
            }
        }
        val ids = Json.parseToJsonElement(response.bodyAsText()).jsonObject["modelIds"] as? JsonArray
        return ids.orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }
    }

    suspend fun fetchGuestWsToken(): String {
        val response = withHostFallback { host ->
            withRetry(3) {
                ensure2xx(host, apiClient.get(apiUrl(host, "api/front/v3/config/initial")))
            }
        }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
            .PathSingle("initial.client.websocket.token").asString()
    }

    suspend fun fetchInitial(cookie: String): JsonObject {
        val response = withHostFallback { host ->
            withRetry(3) {
                ensure2xx(host, apiClient.get(apiUrl(host, "api/front/v3/config/initial")) {
                    if (cookie.isNotEmpty()) header("Cookie", cookie)
                })
            }
        }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun fetchUserFromCookie(cookie: String, accountId: String = "account"): XHamsterLiveAccount {
        val userData = fetchInitial(cookie).PathSingle("initial.client.user")
        return XHamsterLiveAccount(
            id = accountId,
            userId = userData.Long("id"),
            username = userData.String("username"),
            cookie = cookie
        )
    }

    suspend fun fetchRoomIdBySlug(slug: String): Long {
        val response = withHostFallback(stopIf = { it is ModelNotFoundException }) { host ->
            withRetry(3, stopIf = { it is ModelNotFoundException || is4xx(it) }) {
                val res = apiClient.get(apiUrl(host, "api/front/users/user-ids/$slug"))
                if (res.status == HttpStatusCode.NotFound) {
                    throw ModelNotFoundException("Model not found: $slug")
                }
                ensure2xx(host, res)
            }
        }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
            .PathSingleOrNull("id")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?.toLongOrNull()
            ?: throw ModelNotFoundException("no id for model $slug")
    }

    suspend fun fetchBroadcastInfo(modelId: String): JsonObject {
        val domainBusiness: (Throwable) -> Boolean = {
            it is RenameException || it is DeletedException || it is ModelNotFoundException
        }
        val noRetry: (Throwable) -> Boolean = { domainBusiness(it) || is4xx(it) }
        return withHostFallback(stopIf = domainBusiness) { host ->
            withRetry(3, stopIf = noRetry) {
                val response = apiClient.get(apiUrl(host, "api/front/v2/broadcasts/$modelId"))
                val body = response.bodyAsText()
                val status = response.status.value
                when {
                    status in 200..299 -> Json.parseToJsonElement(body).jsonObject
                    status == 404 -> throwBroadcast404(body)
                    status in 400..499 -> throw ClientRequestException(response, "HTTP $status from $host")
                    else -> throw IllegalStateException("HTTP $status from $host")
                }
            }
        }
    }

    suspend fun fetchCamInfo(modelId: String, cookie: String = ""): JsonObject {
        val response = withHostFallback { host ->
            withRetry(3, stopIf = ::is4xx) {
                ensure2xx(host, apiClient.get(apiUrl(host, "api/front/v2/models/$modelId/cam")) {
                    if (cookie.isNotEmpty()) header("Cookie", cookie)
                })
            }
        }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    fun camModelToken(cam: JsonObject): String? =
        (cam.PathSingleOrNull("cam.modelToken") as? JsonPrimitive)?.contentOrNull?.ifBlank { null }

    fun freeSpyVerdict(cam: JsonObject): FreeSpyVerdict {
        val subscription = cam.PathSingleOrNull("cam.userFanClub.subscription")
        if (subscription == null || subscription is JsonNull) return FreeSpyVerdict.NoSubscription
        if (subscription.primitiveText("status") != "active") return FreeSpyVerdict.SubscriptionInactive
        val tier = subscription.primitiveText("tier").orEmpty()
        val benefits = cam.PathSingleOrNull("cam.userFanClub.benefits") as? JsonArray
            ?: return FreeSpyVerdict.NoBenefit
        val benefit = benefits.firstOrNull { (it as? JsonObject)?.primitiveText("id") == FREE_SPYING }
            ?: return FreeSpyVerdict.NoBenefit
        if (tier.isBlank()) return FreeSpyVerdict.BenefitInactive
        val active = (benefit.PathSingleOrNull("tiers.$tier.isActive") as? JsonPrimitive)?.booleanOrNull == true
        return if (active) FreeSpyVerdict.Granted else FreeSpyVerdict.BenefitInactive
    }

    /** Reads the authenticated balance used for available-token checks; failures return null. */
    suspend fun fetchAccountTokens(cookie: String): Long? {
        if (cookie.isBlank()) return null
        return try {
            val raw = fetchInitial(cookie).PathSingleOrNull("initial.client.user.tokens") as? JsonPrimitive ?: return null
            if (raw.isString || raw.booleanOrNull != null) return null
            raw.longOrNull?.takeIf { it >= 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * A paid platform call is sent at most once. It deliberately bypasses withRetry,
     * HostFailover and redirect replay. CSRF is read from the payer's own initial payload
     * before anything is sent; a failure there proves no paid request was issued.
     */
    private suspend fun preparePaidCall(
        account: XHamsterLiveAccount,
        path: String,
        put: Boolean,
    ): PaidPreparation {
        val initial = try {
            fetchInitial(account.cookie)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return PaidPreparation.Failed("csrf_unavailable")
        }
        val csrfToken = (initial.PathSingleOrNull("initial.client.csrfToken") as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: return PaidPreparation.Failed("csrf_unavailable")
        val csrfTimestamp = (initial.PathSingleOrNull("initial.client.csrfTimestamp") as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: return PaidPreparation.Failed("csrf_unavailable")
        val host = failover.currentHost() ?: hosts.platformHosts.firstOrNull()
            ?: return PaidPreparation.Failed("no_platform_host")
        val body = buildJsonObject {
            put("csrfToken", csrfToken)
            put("csrfTimestamp", csrfTimestamp)
        }.toString()
        return PaidPreparation.Ready(PreparedPaidCall(account.cookie, apiUrl(host, path), put, body))
    }

    suspend fun prepareGroupShow(modelId: String, account: XHamsterLiveAccount): PaidPreparation =
        preparePaidCall(account, "api/front/show/models/$modelId/groupShows/${account.userId}", put = false)

    suspend fun prepareSpyShow(modelId: String, account: XHamsterLiveAccount): PaidPreparation =
        preparePaidCall(account, "api/front/show/models/$modelId/viewers/${account.userId}/spy?source=proposePrivate", put = true)

    /** Exactly one wire call. No prepared request may exist without this being the only sender. */
    suspend fun sendPrepared(call: PreparedPaidCall): PaidCallOutcome {
        if (!currentCoroutineContext().isActive) return PaidCallOutcome.NotSent("cancelled_before_send")
        val response: HttpResponse = try {
            if (call.put) {
                paidClient.value.put(call.url) {
                    header("Cookie", call.cookie)
                    contentType(ContentType.Application.Json)
                    setBody(call.body)
                }
            } else {
                paidClient.value.post(call.url) {
                    header("Cookie", call.cookie)
                    contentType(ContentType.Application.Json)
                    setBody(call.body)
                }
            }
        } catch (e: CancellationException) {
            return PaidCallOutcome.Unknown("payment_unknown_cancelled")
        } catch (_: Exception) {
            return PaidCallOutcome.Unknown("payment_unknown_transport")
        }
        return when (val status = response.status.value) {
            in 200..299 -> PaidCallOutcome.Accepted
            401, 403 -> PaidCallOutcome.Rejected("credentials_invalid")
            408, 429 -> PaidCallOutcome.Retryable("payment_transient_$status")
            in 400..499 -> PaidCallOutcome.Rejected("payment_denied_$status")
            else -> PaidCallOutcome.Unknown("payment_unknown_$status")
        }
    }

    private suspend fun paidCall(account: XHamsterLiveAccount, path: String, put: Boolean): PaidCallOutcome =
        when (val prepared = preparePaidCall(account, path, put)) {
            is PaidPreparation.Failed -> PaidCallOutcome.NotSent(prepared.code)
            is PaidPreparation.Ready -> sendPrepared(prepared.call)
        }

    suspend fun paidGroupShow(modelId: String, account: XHamsterLiveAccount): PaidCallOutcome =
        paidCall(account, "api/front/show/models/$modelId/groupShows/${account.userId}", put = false)

    suspend fun paidSpyShow(modelId: String, account: XHamsterLiveAccount): PaidCallOutcome =
        paidCall(account, "api/front/show/models/$modelId/viewers/${account.userId}/spy?source=proposePrivate", put = true)

    /**
     * Keeps an active private-show viewer session alive. The browser sends this PUT with the
     * account's CSRF values; it is not a purchase and may be retried.
     */
    suspend fun heartbeatSpyShow(modelId: String, account: XHamsterLiveAccount): Boolean {
        if (account.cookie.isBlank()) return false
        val initial = try {
            fetchInitial(account.cookie)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        val csrfToken = (initial.PathSingleOrNull("initial.client.csrfToken") as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: return false
        val csrfTimestamp = (initial.PathSingleOrNull("initial.client.csrfTimestamp") as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: return false
        val body = buildJsonObject {
            put("csrfToken", csrfToken)
            put("csrfTimestamp", csrfTimestamp)
        }.toString()
        return try {
            withHostFallback(stopIf = { is4xx(it) }) { host ->
                val response = apiClient.put(apiUrl(host, "api/front/show/models/$modelId/viewers/${account.userId}/show")) {
                    header(HttpHeaders.Cookie, account.cookie)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                ensure2xx(host, response)
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun fetchThumbnail(snapshotTimestamp: Long, modelId: String): ByteArray? {
        val url = thumbUrlBuilder(hosts.thumbHost, snapshotTimestamp, modelId)
        val response = thumbClient.get(url) {
            header(HttpHeaders.UserAgent, BROWSER_UA)
        }
        if (response.status.value !in 200..299) return null
        return response.body<ByteArray>().takeIf { it.isNotEmpty() }
    }

    /**
     * XHammerLive's cam payload exposes avatar/preview images for offline rooms. Prefer the
     * avatar thumbnail, then the full avatar, then the model's static preview image. URLs are
     * returned by the platform's own API and were absolute static-proxy.strpst.com URLs in the
     * live responses; relative forms are resolved defensively.
     */
    suspend fun fetchAvatar(modelId: String): ByteArray? {
        val cam = try {
            fetchCamInfo(modelId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val user = cam["user"]?.jsonObject?.get("user")?.jsonObject ?: return null
        val fields = listOf(
            "avatarUrlThumb", "avatarUrl", "avatarUrlOriginal",
            "previewUrlThumbBig", "previewUrlThumbSmall", "previewUrl"
        )
        val origin = baseUrlBuilder(hosts.platformHosts.first()).trimEnd('/')
        for (field in fields) {
            val raw = (user[field] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val url = when {
                raw.startsWith("https://", ignoreCase = true) -> raw
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("/") -> origin + raw
                else -> continue
            }
            try {
                val response = thumbClient.get(url) {
                    header(HttpHeaders.UserAgent, BROWSER_UA)
                    header(HttpHeaders.Accept, "image/avif,image/webp,image/*,*/*;q=0.8")
                    header(HttpHeaders.Referrer, "https://${hosts.webHost}/")
                }
                if (response.status.value in 200..299) {
                    val bytes = response.body<ByteArray>()
                    if (bytes.isNotEmpty()) return bytes
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try the next image field; an empty/rejected avatar is common on offline rooms.
            }
        }
        return null
    }

    fun close() {
        if (paidClient.isInitialized()) paidClient.value.close()
        httpClientProvider.evict(apiKey)
        httpClientProvider.evict(thumbKey)
    }
}
