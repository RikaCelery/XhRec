package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.core.RequestErrorException
import github.rikacelery.v3.core.RequestTimeoutException
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.*
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

fun Route.toolsRoutes(runtime: RecorderRuntime) {
    val requests = runtime.requests
    val registry = runtime.registry
    fun select(call: RoutingCall): Pair<PlatformId, PlatformTools>? {
        val name = call.request.queryParameters["platform"] ?: "xhamsterlive"
        if (name.isBlank()) return null
        val id = PlatformId(name)
        return (registry[id] as? PlatformTools)?.let { id to it }
    }

    get("/mask/status") {
        call.respondText(requests.request<ConfigResponse>(GetMaskStatus).value.toString())
    }
    get("/mask/toggle") {
        call.respondText(requests.request<ConfigResponse>(ToggleMask).value.toString())
    }
    get("/log/level") {
        call.respond(buildJsonObject {
            put("level", requests.request<ConfigResponse>(GetLogLevel).value.toString())
            put("levels", buildJsonArray { LogLevels.LEVELS.forEach { add(it) } })
        })
    }
    post("/log/level") {
        val level = LogLevels.normalize(call.receiveParameters()["level"].orEmpty())
            ?: return@post call.respondText("Unknown log level", status = HttpStatusCode.BadRequest)
        call.respondText(requests.request<ConfigResponse>(SetLogLevel(level)).value.toString())
    }
    get("/cdn/clear-cooldown") {
        val name = call.request.queryParameters["platform"] ?: "xhamsterlive"
        if (name.isBlank()) return@get call.respond(HttpStatusCode.NotFound)
        val selector = (registry[PlatformId(name)] as? CdnSelectorProvider)?.cdnSelector
            ?: return@get call.respond(HttpStatusCode.NotFound)
        selector.clearCooldown(call.request.queryParameters["host"].orEmpty())
        call.respondText("ok")
    }
    get("/config/hosts") {
        val (id, tools) = select(call) ?: return@get call.respond(HttpStatusCode.NotFound)
        val selector = (registry[id] as? CdnSelectorProvider)?.cdnSelector
        call.respond(buildJsonObject {
            tools.hosts().forEach { (key, value) -> put(key, value) }
            put("cdnStats", selector?.dashboardStats() ?: buildJsonObject {})
        })
    }
    post("/config/hosts") {
        val (id, adapter) = select(call) ?: return@post call.respond(HttpStatusCode.NotFound)
        val params = call.receiveParameters()
        val value = buildJsonObject {
            for ((key, current) in adapter.hosts()) {
                val raw = params[key] ?: continue
                val items = raw.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
                if (items.isEmpty()) continue
                put(key, if (current is JsonArray) buildJsonArray { items.forEach { add(it) } }
                    else JsonPrimitive(raw.trim().trimEnd('/')))
            }
        }
        if (value.isEmpty()) return@post call.respondText("Missing hosts", status = HttpStatusCode.BadRequest)
        try {
            adapter.validateHosts(JsonObject(adapter.hosts() + value))
        } catch (_: IllegalArgumentException) {
            return@post call.respondText("Invalid hosts", status = HttpStatusCode.BadRequest)
        }
        requests.request<OkResponse>(SetHosts(id, value))
        call.respondText("Hosts config updated")
    }
    get("/users") {
        val accounts = select(call)?.second?.refreshUsers().orEmpty()
        call.respond(buildJsonArray {
            accounts.forEach { account ->
                add(buildJsonObject {
                    put("id", account.id)
                    put("userId", account.userId)
                    put("username", account.username)
                    put("coins", account.coins)
                    put("default", account.default)
                })
            }
        })
    }
    get("/favorites/candidates") {
        val users = parseIds(call.request.queryParameters["users"])
        if (users.isEmpty()) return@get call.respondText("Missing users", status = HttpStatusCode.BadRequest)
        val (platform, adapter) = select(call) ?: return@get call.respond(buildJsonArray {})
        val known = requests.request<List<Room>>(GetRooms).filter { it.channel.key.platform == platform }
            .associateBy { it.channel.key.nativeId.toLongOrNull() }
        val candidates = withTimeoutOrNull(FAVORITES_TIMEOUT_MS) {
            val ids = adapter.favoriteIds(users)
            ids to adapter.resolveNames(ids.filterNot { it in known })
        } ?: return@get call.respondText("Favorites lookup timed out", status = HttpStatusCode.GatewayTimeout)
        val (ids, fresh) = candidates
        call.respond(buildJsonArray {
            for (id in ids) {
                val name = known[id]?.name ?: fresh[id] ?: continue
                add(buildJsonObject {
                    put("modelId", id)
                    put("name", name)
                    put("existing", id in known)
                })
            }
        })
    }
    post("/favorites/import") {
        val ids = parseIds(call.receiveParameters()["ids"])
        if (ids.isEmpty()) return@post call.respondText("Missing ids", status = HttpStatusCode.BadRequest)
        val (platform, adapter) = select(call) ?: return@post call.respondText("No favorites imported")
        val known = requests.request<List<Room>>(GetRooms).map { it.channel.key }.toSet()
        val added = mutableListOf<String>()
        val completed = try {
            withTimeoutOrNull(FAVORITES_TIMEOUT_MS) {
                val pending = ids.filterNot { ChannelKey(platform, it.toString()) in known }
                for ((id, name) in adapter.resolveNames(pending)) {
                    val ref = ChannelRef(ChannelKey(platform, id.toString()), name)
                    if (requests.request<RoomAddedResponse>(AddRoom(platform, name, favorite = ref)).added) added += name
                }
                true
            }
        } catch (_: RequestTimeoutException) {
            null
        } catch (_: RequestErrorException) {
            false
        }
        val message = if (added.isEmpty()) "No favorites imported"
            else "Imported ${added.size} room(s): ${added.joinToString(", ")}"
        when (completed) {
            null -> call.respondText("$message. Import timed out", status = HttpStatusCode.GatewayTimeout)
            false -> call.respondText("$message. Import failed", status = HttpStatusCode.InternalServerError)
            true -> call.respondText(message)
        }
    }
}

private const val FAVORITES_TIMEOUT_MS = 120_000L

private fun parseIds(value: String?) = value.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }.distinct()

private suspend fun PlatformTools.resolveNames(ids: List<Long>) = coroutineScope {
    val names = mutableMapOf<Long, String>()
    for (batch in ids.chunked(8)) {
        val results = batch.map { id ->
            async {
                try {
                    favoriteName(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll()
        batch.zip(results).forEach { (id, name) -> if (name != null) names[id] = name }
    }
    names
}

private fun CdnSelector.dashboardStats() = buildJsonObject {
    for ((host, rows) in snapshot().groupBy { it.host }) {
        val segment = rows.find { it.kind == CdnSelector.Kind.SEGMENT }
        val playlist = rows.find { it.kind == CdnSelector.Kind.PLAYLIST }
        val master = rows.find { it.kind == CdnSelector.Kind.MASTER }
        val duration = playlist?.estimatedMs ?: master?.estimatedMs
        put(host, buildJsonObject {
            put("estimatedDurationMs", duration?.toLong() ?: -1)
            put("estimateSource", when {
                playlist?.estimatedMs != null -> "playlist"
                master?.estimatedMs != null -> "master"
                else -> "unknown"
            })
            put("segmentMsPerMiB", segment?.estimatedMs)
            put("playlistMs", playlist?.estimatedMs)
            put("masterMs", master?.estimatedMs)
            put("totalErrors", rows.sumOf { it.totalErrors })
            put("totalSuccesses", rows.sumOf { it.totalSuccesses })
            put("failures", segment?.consecutiveFailures ?: 0)
            put("coolingDown", rows.any { it.cooling })
            put("playlistFailures", playlist?.consecutiveFailures ?: 0)
            put("playlistErrors", playlist?.totalErrors ?: 0L)
            put("playlistCoolingDown", playlist?.cooling ?: false)
        })
    }
}
