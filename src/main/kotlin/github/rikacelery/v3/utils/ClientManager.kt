package github.rikacelery.v3.utils

import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import com.github.zhkl0228.impersonator.ImpersonatorFactory
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClientFactory
import okhttp3.Protocol
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Process-wide HTTP client ownership.
 *
 * Callers still ask for a client by a stable key (`cb_<slug>_m3u8`, `xhlive_<id>_seg`, ...), but a
 * key is only a lease. The underlying Ktor/OkHttp transport is shared by all keys with the same
 * transport profile (kind, flags, role/pool policy, proxy, TLS profile and impersonated cookie
 * jar). The old design built one OkHttpClient + Dispatcher + ConnectionPool per key: at 1000 rooms
 * that was ~2000 extra dispatcher threads, ~2000 pooled sockets and hundreds of MiB of native/heap
 * memory (t37). Now anonymous Chat rooms share one transport; each logged-in cookie jar remains a
 * separate transport and is never merged.
 *
 * Ownership rules:
 *  - [removeClient] releases only that key's leases. A shared transport is closed exactly once,
 *    only after its last lease is gone; another room's client is never closed underneath it.
 *  - [close] closes every live transport once and clears the process-wide state.
 *  - single-shot paid clients are deliberately not cached or shared.
 */
object ClientManager {
    private val logger = LoggerFactory.getLogger(ClientManager::class.java)

    private enum class Kind(val label: String) {
        DIRECT("direct"), PROXIED("proxied"), IMPERSONATED("impersonated")
    }

    private const val DEFAULT_HTTP_MAX_REQUESTS = 256
    private const val IMPERSONATION_TLS_PROFILE = "macChrome"

    /**
     * The human-paced clients: a playlist, master or preconfig request every few seconds. They are
     * the ones where a pooled connection can sit idle long enough for the peer (or a proxy) to drop
     * it silently, so they get a shorter idle policy, HTTP/2 keep-alive pings and connection
     * telemetry. Bulk segment clients keep the longer pool and stay free of per-request listener
     * overhead; their own stall watchdog already abandons dead connections.
     */
    private fun roleOf(key: String): String = when {
        key.startsWith("m3u8_") -> "playlist"
        key.startsWith("master_") -> "master"
        key.startsWith("preconfig_") -> "preconfig"
        // Driver-owned real keys: cb_<slug>_{m3u8,seg}, xhlive_<id>_{m3u8,seg}.
        key.startsWith("cb_") && key.endsWith("_m3u8") -> "playlist"
        key.startsWith("cb_") && key.endsWith("_seg") -> "download"
        key.startsWith("xhlive_") && key.endsWith("_m3u8") -> "playlist"
        key.startsWith("xhlive_") && key.endsWith("_seg") -> "download"
        // Per-resolution probe/master clients (evicted by their resolvers when the probe ends).
        key.startsWith("cb_m3u8_") -> "playlist"
        key.startsWith("xhlive_m3u8_") -> "playlist"
        key.startsWith("xhlive_master_") -> "master"
        key.startsWith("dl_") -> "download"
        key.startsWith("px_") -> "proxy"
        else -> "other"
    }

    private fun isPlaylistLikeRole(role: String): Boolean =
        role == "playlist" || role == "master" || role == "preconfig"

    /** Short idle pool for human-paced control requests; longer pool for bulk segment downloads. */
    private fun isStreamKey(key: String): Boolean = isPlaylistLikeRole(roleOf(key))

    /**
     * A stream client polls every few seconds, so a connection idle for more than 30s is not doing
     * useful work — but it can still be a socket the peer quietly dropped. Dropping it early costs
     * one handshake that would have to happen anyway. Bulk clients keep the 5 minute pool.
     */
    private fun newPool(stream: Boolean): ConnectionPool =
        if (stream) ConnectionPool(4, 30, TimeUnit.SECONDS)
        else ConnectionPool(16, 5, TimeUnit.MINUTES)

    /** Parse `XHREC_HTTP_MAX_REQUESTS`; invalid/non-positive values fall back to 256. */
    internal fun httpMaxRequests(raw: String?): Int =
        raw?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_HTTP_MAX_REQUESTS

    private fun newDispatcher(): Dispatcher {
        val max = httpMaxRequests(System.getenv("XHREC_HTTP_MAX_REQUESTS"))
        return Dispatcher().apply {
            maxRequests = max
            maxRequestsPerHost = max
            // Queueing stays inside OkHttp's asynchronous dispatcher; we never block callers on a
            // semaphore. Excess calls wait here and run as in-flight slots become available.
        }
    }

    /** No HttpRequestRetry, no redirect replay, no OkHttp connection retry. For paid writes only. */
    fun newSingleShotClient(key: String, expectSuccess: Boolean): HttpClient {
        logger.debug("create single-shot client key={} expectSuccess={}", key, expectSuccess)
        return HttpClient(OkHttp) {
            this.expectSuccess = expectSuccess
            install(HttpTimeout) {
                requestTimeoutMillis = 60_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
            engine {
                config {
                    followRedirects(false)
                    followSslRedirects(false)
                    retryOnConnectionFailure(false)
                }
            }
        }
    }

    private data class TransportProfile(
        val kind: Kind,
        val http1: Boolean,
        val expectSuccess: Boolean,
        val role: String,
        val proxy: String?,
        val cookieJarKey: String?,
        val tlsProfile: String?,
    )

    private data class LeaseId(
        val kind: Kind,
        val key: String,
        val http1: Boolean,
        val expectSuccess: Boolean,
        val cookieJarKey: String?,
    )

    private class Transport(
        val profile: TransportProfile,
        val dispatcher: Dispatcher,
        val pool: ConnectionPool,
        val poolMaxIdleConnections: Int,
        val poolKeepAliveSeconds: Long,
        val client: HttpClient,
    ) {
        var leases: Int = 0
        private var closed: Boolean = false

        @Synchronized
        fun closeOnce() {
            if (closed) return
            closed = true
            runCatching { client.close() }
        }

        @Synchronized
        fun isClosed(): Boolean = closed
    }

    private data class Lease(
        val baseKey: String,
        val transport: Transport,
    )

    private val transports = HashMap<TransportProfile, Transport>()
    private val leases = HashMap<LeaseId, Lease>()
    // cookieJarKey -> cookie storage. Cookies are shared by keys using one jar/token and never
    // merged between accounts. Entries survive individual key evictions (login state persists).
    private val impersonatedCookies = HashMap<String, AcceptAllCookiesStorage>()
    private val lock = Any()

    private fun cookieStorage(cookieJarKey: String): AcceptAllCookiesStorage =
        impersonatedCookies.getOrPut(cookieJarKey) { AcceptAllCookiesStorage() }

    private fun HttpClientConfig<OkHttpConfig>.configureClient() {
        install(HttpTimeout) {
            requestTimeoutMillis = 60_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 30_000
        }
        install(Logging) {
            logger = object : Logger {
                override fun log(message: String) {
                    if (this@ClientManager.logger.isTraceEnabled)
                        this@ClientManager.logger.trace("http-client {}", MaskingMessageConverter.maskForSensitiveOutput(message.replace("\n", " ")))
                }
            }
            level = LogLevel.INFO
        }
        install(WebSockets)
        install(HttpRequestRetry) {
            // Retry transport failures (incl. timeouts) in-place, but NOT HTTP status errors:
            // a 404/4xx must surface immediately (expired assignments are permanent and
            // the segment-level retry loop switches host instead of burning time here).
            retryOnExceptionIf(maxRetries = 3) { _, cause ->
                cause !is ResponseException
            }
            constantDelay(300)
        }
    }

    private fun buildDirect(profile: TransportProfile, pool: ConnectionPool, dispatcher: Dispatcher): HttpClient {
        val stream = isPlaylistLikeRole(profile.role)
        val listener = if (stream) ConnectionStatsListener(profile.role) else null
        return HttpClient(OkHttp) {
            configureClient()
            this.expectSuccess = profile.expectSuccess
            engine {
                config {
                    dispatcher(dispatcher)
                    connectionPool(pool)
                    followSslRedirects(true)
                    followRedirects(true)
                    if (profile.http1) protocols(listOf(Protocol.HTTP_1_1))
                    if (listener != null) {
                        // PINGs notice a connection the peer dropped without a GOAWAY/RST; ignored
                        // on HTTP/1.1.
                        pingInterval(20, TimeUnit.SECONDS)
                        eventListener(listener)
                    }
                }
            }
        }
    }

    private fun buildProxied(profile: TransportProfile, pool: ConnectionPool, dispatcher: Dispatcher): HttpClient {
        val stream = isPlaylistLikeRole(profile.role)
        val listener = if (stream) ConnectionStatsListener(profile.role) else null
        return HttpClient(OkHttp) {
            configureClient()
            this.expectSuccess = profile.expectSuccess
            install(ContentNegotiation) {
                json()
            }
            install(WebSockets) {
            }
            engine {
                profile.proxy?.let { proxyEnv ->
                    val url = Url(proxyEnv)
                    proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(url.host, url.port))
                }
                config {
                    dispatcher(dispatcher)
                    connectionPool(pool)
                    followSslRedirects(true)
                    followRedirects(true)
                    if (profile.http1) protocols(listOf(Protocol.HTTP_1_1))
                    if (listener != null) {
                        pingInterval(20, TimeUnit.SECONDS)
                        eventListener(listener)
                    }
                }
            }
        }
    }

    private fun buildImpersonated(profile: TransportProfile, pool: ConnectionPool, dispatcher: Dispatcher): HttpClient {
        val stream = isPlaylistLikeRole(profile.role)
        val cookies = cookieStorage(requireNotNull(profile.cookieJarKey))
        val builder = OkHttpClientFactory.create(ImpersonatorFactory.macChrome())
            .newHttpClient()
            .newBuilder()
            .dispatcher(dispatcher)
            .connectionPool(pool)
            .followSslRedirects(true)
            .followRedirects(true)
        profile.proxy?.let { proxyEnv ->
            val url = Url(proxyEnv)
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(url.host, url.port)))
        }
        if (stream) builder.pingInterval(20, TimeUnit.SECONDS)
        val materialized = builder.build()
        return HttpClient(OkHttp) {
            configureClient()
            // Ktor's DefaultTransform adds `Accept: */*` at the front of the request headers.
            // The impersonator interceptor rewrites browser headers in place but cannot move an
            // existing key, so that default would change the browser's header order.
            useDefaultTransformers = false
            this.expectSuccess = profile.expectSuccess
            install(HttpCookies) { storage = cookies }
            engine { preconfigured = materialized }
        }
    }

    private fun createTransport(profile: TransportProfile): Transport {
        val dispatcher = newDispatcher()
        val stream = isPlaylistLikeRole(profile.role)
        val pool = newPool(stream)
        val client = when (profile.kind) {
            Kind.DIRECT -> buildDirect(profile, pool, dispatcher)
            Kind.PROXIED -> buildProxied(profile, pool, dispatcher)
            Kind.IMPERSONATED -> buildImpersonated(profile, pool, dispatcher)
        }
        logger.debug(
            "create shared transport kind={} role={} http1={} expectSuccess={} proxy={} cookieJar={} maxRequests={}",
            profile.kind.label, profile.role, profile.http1, profile.expectSuccess,
            profile.proxy != null, profile.cookieJarKey != null, dispatcher.maxRequests
        )
        return Transport(
            profile = profile,
            dispatcher = dispatcher,
            pool = pool,
            poolMaxIdleConnections = if (stream) 4 else 16,
            poolKeepAliveSeconds = if (stream) 30L else 300L,
            client = client,
        )
    }

    private fun acquire(
        kind: Kind,
        key: String,
        http1: Boolean,
        expectSuccess: Boolean,
        requestedCookieJarKey: String?,
    ): HttpClient = synchronized(lock) {
        val effectiveHttp1 = if (kind == Kind.IMPERSONATED) false else http1
        val cookieJarKey = if (kind == Kind.IMPERSONATED) requestedCookieJarKey else null
        val leaseId = LeaseId(kind, key, effectiveHttp1, expectSuccess, cookieJarKey)
        leases[leaseId]?.let { return it.transport.client }

        val proxyEnv = if (kind == Kind.DIRECT) null else (System.getenv("http_proxy") ?: System.getenv("HTTP_PROXY"))
        val profile = TransportProfile(
            kind = kind,
            http1 = effectiveHttp1,
            expectSuccess = expectSuccess,
            role = roleOf(key),
            proxy = proxyEnv,
            cookieJarKey = cookieJarKey,
            tlsProfile = if (kind == Kind.IMPERSONATED) IMPERSONATION_TLS_PROFILE else null,
        )
        val transport = transports[profile] ?: createTransport(profile).also { transports[profile] = it }
        transport.leases++
        leases[leaseId] = Lease(key, transport)
        transport.client
    }

    fun getClient(key: String): HttpClient = getClient(key, http1 = false)

    fun getClient(key: String, http1: Boolean, expectSuccess: Boolean = true): HttpClient =
        acquire(Kind.DIRECT, key, http1, expectSuccess, requestedCookieJarKey = null)

    /**
     * Browser-programmed (TLS + HTTP/2) client. Only the impersonated path knows how to preserve
     * the browser header order, so it does not expose an `http1` switch. Keys sharing a
     * [cookieJarKey] share transport/cookies; different jars never share a transport.
     */
    fun getImpersonatedClient(key: String, expectSuccess: Boolean = true, cookieJarKey: String = key): HttpClient =
        acquire(Kind.IMPERSONATED, key, http1 = false, expectSuccess, requestedCookieJarKey = cookieJarKey)

    /**
     * Put an explicit account Cookie header into the session's persistent jar with Path=/. This is
     * the browser equivalent of the user having logged in; Ktor's HttpCookies plugin then supplies
     * it on the token request and all later playlist/segment requests of the same session.
     */
    suspend fun seedImpersonatedCookies(cookieJarKey: String, url: String, cookieHeader: String): Boolean {
        val cookies = parseClientCookiesHeader(cookieHeader)
        if (cookies.isEmpty()) return false
        val target = Url(url)
        val storage = synchronized(lock) { cookieStorage(cookieJarKey) }
        for ((name, value) in cookies) {
            storage.addCookie(
                target,
                Cookie(
                    name = name,
                    value = value,
                    encoding = CookieEncoding.RAW,
                    domain = target.host,
                    path = "/"
                )
            )
        }
        return true
    }

    fun getProxiedClient(key: String): HttpClient = getProxiedClient(key, http1 = false)

    fun getProxiedClient(key: String, http1: Boolean, expectSuccess: Boolean = true): HttpClient =
        acquire(Kind.PROXIED, key, http1, expectSuccess, requestedCookieJarKey = null)

    /**
     * Release every lease for [key] (across direct/proxied/impersonated and flag variants).
     * Shared transports stay open while another key still leases them; only the last lease closes
     * the Ktor/OkHttp client, its Dispatcher and ConnectionPool exactly once. A later key gets a
     * fresh transport if no live lease remains.
     */
    fun removeClient(key: String) {
        val closing = ArrayList<Transport>()
        val releasedKinds = ArrayList<String>()
        synchronized(lock) {
            val matching = leases.entries.filter { it.value.baseKey == key }
            for (entry in matching) {
                val id = entry.key
                val lease = leases.remove(id) ?: continue
                releasedKinds += id.kind.label
                val transport = lease.transport
                transport.leases = (transport.leases - 1).coerceAtLeast(0)
                if (transport.leases == 0 && transports.remove(transport.profile, transport)) {
                    closing += transport
                }
            }
        }
        closing.forEach { it.closeOnce() }
        if (releasedKinds.isNotEmpty()) {
            logger.debug("Evicted client key={} kinds={} closedTransports={}", key, releasedKinds.distinct(), closing.size)
        }
    }

    /** Close and remove every client a room's recording may have created (legacy integer key form). */
    fun removeRoomClients(roomId: Long) {
        listOf("m3u8", "master", "preconfig").forEach { kind ->
            val key = "${kind}_$roomId"
            if (leases.keys.any { it.key == key }) logger.debug("roomId={} released legacy per-room client kind={}", roomId, kind)
            removeClient(key)
        }
    }

    /** Close every live transport once and clear all leases/cookies. Called once on shutdown. */
    fun close() {
        val all = synchronized(lock) {
            val snapshot = transports.values.toList()
            transports.clear()
            leases.clear()
            impersonatedCookies.clear()
            snapshot.forEach { it.leases = 0 }
            snapshot
        }
        all.forEach { it.closeOnce() }
    }

    // ── Internal diagnostics (tests/ops visibility; never drives routing) ─────────────
    internal data class TransportDiagnostics(
        val kind: String,
        val role: String,
        val http1: Boolean,
        val expectSuccess: Boolean,
        val proxy: String?,
        val cookieJarKey: String?,
        val tlsProfile: String?,
        val leases: Int,
        val maxRequests: Int,
        val maxRequestsPerHost: Int,
        val poolMaxIdleConnections: Int,
        val poolKeepAliveSeconds: Long,
        val closed: Boolean,
    )

    internal data class Diagnostics(
        val liveLeases: Int,
        val liveTransports: Int,
        val transports: List<TransportDiagnostics>,
    )

    internal fun diagnostics(): Diagnostics = synchronized(lock) {
        Diagnostics(
            liveLeases = leases.size,
            liveTransports = transports.size,
            transports = transports.values.map { transport ->
                val profile = transport.profile
                TransportDiagnostics(
                    kind = profile.kind.label,
                    role = profile.role,
                    http1 = profile.http1,
                    expectSuccess = profile.expectSuccess,
                    proxy = profile.proxy,
                    cookieJarKey = profile.cookieJarKey,
                    tlsProfile = profile.tlsProfile,
                    leases = transport.leases,
                    maxRequests = transport.dispatcher.maxRequests,
                    maxRequestsPerHost = transport.dispatcher.maxRequestsPerHost,
                    poolMaxIdleConnections = transport.poolMaxIdleConnections,
                    poolKeepAliveSeconds = transport.poolKeepAliveSeconds,
                    closed = transport.isClosed(),
                )
            }
        )
    }

    internal fun roleForTest(key: String): String = roleOf(key)
    internal fun isStreamKeyForTest(key: String): Boolean = isStreamKey(key)
}
