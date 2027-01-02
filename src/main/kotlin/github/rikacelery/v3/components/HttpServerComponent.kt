package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import github.rikacelery.v3.RecorderRuntime
import io.ktor.http.*
import io.ktor.network.tls.certificates.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import io.ktor.utils.io.ClosedWriteChannelException
import org.slf4j.LoggerFactory
import java.io.File
import java.security.KeyStore
import kotlin.time.Duration.Companion.seconds

class HttpServerComponent(
    private val config: SystemConfig,
    private val runtime: RecorderRuntime,
    private val onStopped: () -> Unit = {}
) {
    private val stopping = java.util.concurrent.atomic.AtomicBoolean()
    private val port = config.port
    private val tls = config.tls
    private val apiToken = config.apiToken
    private val logger = LoggerFactory.getLogger("v3.HttpServer")
    private val requestBus = runtime.requests
    private val mseStore = runtime.mse

    fun start(): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
        val useTls = this@HttpServerComponent.tls

        lateinit var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>

        engine = embeddedServer(Netty, applicationEnvironment {
            log = LoggerFactory.getLogger("ktor.application")
        }, {
            if (useTls) {
                // TLS / HTTPS Configuration
                val keyStoreFile = File("xhrec.keystore")
                if (!keyStoreFile.exists()) {
                    val ks = buildKeyStore {
                        certificate("xhrec") {
                            password = "changeit"
                            domains = listOf("127.0.0.1", "0.0.0.0", "localhost")
                        }
                    }
                    ks.saveToFile(keyStoreFile, "changeit")
                    logger.info("Generated self-signed certificate: {}", keyStoreFile.absolutePath)
                }
                val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    keyStoreFile.inputStream().use { load(it, "changeit".toCharArray()) }
                }

                sslConnector(
                    keyStore = keyStore,
                    keyAlias = "xhrec",
                    keyStorePassword = { "changeit".toCharArray() },
                    privateKeyPassword = { "changeit".toCharArray() }
                ) {
                    port = this@HttpServerComponent.port
                    keyStorePath = keyStoreFile
                }
            } else {
                // Standard HTTP Configuration
                connector {
                    port = this@HttpServerComponent.port
                }
            }
        }) {
            installApplication(this)
        }

        engine.start(wait = false)
        val protocol = if (useTls) "HTTPS" else "HTTP"
        logger.info("$protocol server started on port $port")
        return engine
    }

    fun installApplication(application: Application) {
        application.apply {
            install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
            if (apiToken.isNotBlank()) {
                intercept(ApplicationCallPipeline.Plugins) {
                    if (call.request.httpMethod == HttpMethod.Get && call.request.path() in setOf("/", "/favicon.ico")) return@intercept
                    val token = call.request.headers[HttpHeaders.Authorization]
                        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
                        ?: call.request.queryParameters["token"]
                    if (token != apiToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        finish()
                        return@intercept
                    }
                }
            }
            routing {
                dashboardRoutes(runtime)
                roomControlRoutes(runtime, legacy = true)
                paymentRoutes(runtime)
                route("/api/v2") {
                    roomControlRoutes(runtime, legacy = false)
                    paymentRoutes(runtime)
                }
                toolsRoutes(runtime)
                historyRoutes(runtime)
                get("/favicon.ico") { call.respond(HttpStatusCode.NoContent) }
                get("/platforms") { call.respond(runtime.registry.ids.map { it.value }.sorted()) }
                get("/metrics") { call.respondText(runtime.metrics.prometheusText()) }
                get("/graceful-stop") { shutdown(call, disarm = false) }
                get("/stop-server") { shutdown(call, disarm = true) }
                get("/diagnose") {
                    val actor = call.request.queryParameters["actor"]
                    if (actor.isNullOrBlank()) {
                        call.respond(buildJsonObject {
                            put("components", Diagnostics.index()["components"] ?: JsonArray(emptyList()))
                            // Whether any debug tap is currently armed: the taps cost nothing while
                            // this list is empty, so an operator can confirm they were released.
                            put("monitor", buildJsonObject {
                                put("watched", buildJsonArray {
                                    BusMonitor.CATEGORIES.filter { BusMonitor.wants(it) }.forEach { add(JsonPrimitive(it)) }
                                })
                                put("dropped", BusMonitor.dropped.get())
                            })
                            val ledger = runtime.payments.snapshot()
                            put("payments", buildJsonObject {
                                put("healthy", runtime.payments.healthy)
                                put("spent24h", runtime.payments.spentSnapshot().spent24h)
                                put("cap", ledger.dailyTokenCap)
                                put("reserved", ledger.operations.sumOf { it.claimAmount })
                                put("unsettled", ledger.operations.sumOf { it.unsettledAmount })
                                put("operations", ledger.operations.size)
                                put("needsReview", ledger.operations.count { it.state in setOf("unknown", "needs_review") })
                            })
                        })
                        return@get
                    }
                    val component = Diagnostics.get(actor)
                    if (component == null) {
                        call.respondText(
                            "Unknown actor: $actor; known: ${Diagnostics.names()}",
                            status = HttpStatusCode.NotFound
                        )
                        return@get
                    }
                    val section = call.request.queryParameters["section"] ?: Diagnosable.SECTION_SUMMARY
                    val args = call.request.queryParameters.entries().associate { it.key to it.value.first() }
                    val body = try {
                        component.diagnose(section, args)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("diagnose failed actor={} section={}", actor, section, e)
                        buildJsonObject { put("error", e.message ?: e::class.simpleName ?: "diagnose failed") }
                    }
                    call.respond(body)
                }

                // Live tap on the request bus / data channel / event bus: one JSON object per line.
                // The taps are only armed while this connection is open, so nothing pays for them
                // when nobody is watching. A slow client loses the oldest lines instead of stalling
                // anything — the sink is a DROP_OLDEST shared flow.
                get("/debug/stream") {
                    val requested = (call.request.queryParameters["types"]
                        ?: "${BusMonitor.REQUEST},${BusMonitor.DATA}")
                        .split(',')
                        .map { it.trim().lowercase() }
                        .filter { it in BusMonitor.CATEGORIES }
                        .distinct()
                    if (requested.isEmpty()) {
                        call.respondText(
                            "No valid types; use a comma-separated subset of ${BusMonitor.CATEGORIES}",
                            status = HttpStatusCode.BadRequest
                        )
                        return@get
                    }
                    call.respondTextWriter(contentType = ContentType.parse("application/x-ndjson")) {
                        BusMonitor.watch(requested)
                        try {
                            coroutineScope {
                                val out = Channel<JsonObject>(
                                    capacity = 1024,
                                    onBufferOverflow = BufferOverflow.DROP_OLDEST
                                )
                                val pump = launch {
                                    BusMonitor.events.collect { line ->
                                        val kind = line["kind"]?.jsonPrimitive?.content
                                        if (kind != null && kind in requested) out.trySend(line)
                                    }
                                }
                                try {
                                    write(
                                        buildJsonObject {
                                            put("kind", "hello")
                                            put("types", buildJsonArray { requested.forEach { add(JsonPrimitive(it)) } })
                                            put("dropped", BusMonitor.dropped.get())
                                        }.toString() + "\n"
                                    )
                                    flush()
                                    while (true) {
                                        // A heartbeat is not filler: writing is the only way to
                                        // learn that the client went away, so an idle stream must
                                        // still touch the socket or the taps would never be released.
                                        val line = withTimeoutOrNull(kotlin.time.Duration.parse("10s")) {
                                            out.receiveCatching().getOrNull()
                                        }
                                        val payload = line ?: buildJsonObject {
                                            put("kind", "heartbeat")
                                            put("dropped", BusMonitor.dropped.get())
                                        }
                                        write(payload.toString() + "\n")
                                        flush()
                                    }
                                } finally {
                                    pump.cancel()
                                }
                            }
                        } finally {
                            BusMonitor.unwatch(requested)
                        }
                    }
                }
                get("/mse/live") {
                    val id = call.request.queryParameters["id"]?.toLongOrNull()
                        ?: return@get call.respondText("Missing id", status = HttpStatusCode.BadRequest)

                    call.response.header("Cache-Control", "no-cache, no-store")
                    call.respondOutputStream(ContentType.Video.MP4) {
                        val ch = mseStore.subscribe(id)
                        try {
                            for (chunk in ch) {
                                if (!coroutineContext.isActive) break
                                when (chunk) {
                                    is MseStore.SseChunk.Init -> write(chunk.data)
                                    is MseStore.SseChunk.Seg -> {
                                        write(chunk.data)
                                    }
                                    is MseStore.SseChunk.Meta -> {} // skip
                                }
                                flush()
                            }
                        } catch (e: ClosedWriteChannelException) {
                            // client (browser) closed the preview — normal, not an error
                            logger.debug("roomId=$id SSE client disconnected")
                            return@respondOutputStream
                        } catch (e: Exception) {
                            logger.error("roomId=$id SSE stream error: ${e.message}", e)
                            return@respondOutputStream
                        } finally {
                            mseStore.unsubscribe(id, ch)
                        }
                    }
                }
            }
        }
    }

    private suspend fun shutdown(call: ApplicationCall, disarm: Boolean) {
        if (!stopping.compareAndSet(false, true)) {
            call.respondText("Already shutting down...", status = HttpStatusCode.NotAcceptable)
            return
        }
        // Finish draining even if the status tab closes or the OS hook fires concurrently.
        withContext(NonCancellable) {
            try {
                if (disarm) {
                    for (session in runtime.scheduler.snapshot().filter { it.state == SchedulerState.Recording }) {
                        requestBus.request<OkResponse>(DeactivateCmd(session.roomId))
                    }
                }
            } finally {
                try {
                    runtime.stop()
                    call.respondText("Stopping server...\nPost-processing drained.\nOK\n")
                } finally {
                    onStopped()
                }
            }
        }
    }
}
