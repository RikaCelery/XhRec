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

class HttpServerComponent(private val config: SystemConfig, private val runtime: RecorderRuntime) {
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
                    val token = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
                        ?: call.request.queryParameters["token"]
                    if (token != apiToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        finish()
                        return@intercept
                    }
                }
            }
            routing {
                get("/") { call.respondText("XhRec • /platforms /list /status /metrics /diagnose") }
                get("/platforms") { call.respond(runtime.registry.ids.map { it.value }.sorted()) }
                get("/list") { call.respond(requestBus.request<List<Room>>(GetRooms)) }
                get("/status") { call.respond(requestBus.request<List<RoomSession>>(GetSessions)) }
                get("/dashboard") {
                    call.respond(buildJsonObject {
                        put("rooms", Json.encodeToJsonElement(requestBus.request<List<Room>>(GetRooms)))
                        put("sessions", Json.encodeToJsonElement(runtime.scheduler.snapshot()))
                    })
                }
                get("/metrics") { call.respondText(runtime.metrics.prometheusText()) }
                get("/add") {
                    call.command {
                        val platform = PlatformId(parameter("platform"))
                        val name = parameter("name")
                        val result = requestBus.request<RoomAddedResponse>(AddRoom(platform, name))
                        if (request.queryParameters["active"] == "true") {
                            requestBus.request<OkResponse>(ActivateRecordingCmd(result.roomId))
                        }
                        result.roomId.toString()
                    }
                }
                get("/activate") { call.command { execute(ActivateRecordingCmd(roomId())) } }
                get("/deactivate") { call.command { execute(DeactivateCmd(roomId())) } }
                get("/remove") { call.command { execute(RemoveRoom(roomId())) } }
                get("/break") { call.command { execute(BreakCmd(roomId())) } }
                get("/restart") { call.command { execute(RefreshRoomCmd(roomId())) } }
                get("/quality") { call.command { execute(SetRoomQuality(roomId(), parameter("q"))) } }
                get("/limit") { call.command {
                    val time = parameter("seconds").toLong()
                    execute(SetRoomTimeLimit(roomId(), if (time == 0L) kotlin.time.Duration.INFINITE else time.seconds))
                } }
                get("/sizelimit") { call.command {
                    execute(SetRoomSizeLimit(roomId(), SizeStrSerializer.parseSizeString(parameter("size"))))
                } }
                post("/settings") {
                    call.command { execute(SetRoomSettings(roomId(), receive<RoomSettings>())) }
                }
                get("/preview/latest") {
                    val id = call.request.queryParameters["id"]?.toLongOrNull()
                    val room = requestBus.request<List<Room>>(GetRooms).find { it.id == id }
                    val bytes = room?.let { runtime.preview.snapshot(it) }
                    if (bytes == null) call.respond(HttpStatusCode.NotFound)
                    else call.respondBytes(bytes, ContentType.Image.JPEG)
                }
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

    private fun ApplicationCall.parameter(name: String) = requireNotNull(request.queryParameters[name])
    private fun ApplicationCall.roomId() = parameter("id").toLong()

    private suspend fun execute(request: Request): String {
        requestBus.request<OkResponse>(request)
        return "OK"
    }

    private suspend fun ApplicationCall.command(action: suspend ApplicationCall.() -> String) {
        try {
            respondText(action())
        } catch (e: CancellationException) {
            throw e
        } catch (e: RequestErrorException) {
            respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
        } catch (e: IllegalArgumentException) {
            respond(HttpStatusCode.BadRequest)
        }
    }
}
