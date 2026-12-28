package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.core.RequestBus
import github.rikacelery.v3.core.RequestErrorException
import github.rikacelery.v3.core.RequestTimeoutException
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SizeStrSerializer
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.PlatformId
import github.rikacelery.v3.platforms.xhamsterlive.XHAMSTERLIVE_PLATFORM_ID
import github.rikacelery.v3.payments.PaymentLedger
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private fun ApplicationCall.required(key: String): String =
    requireNotNull(request.queryParameters[key]?.takeIf(String::isNotBlank)) { "Missing $key" }

private fun ApplicationCall.roomId(): Long = required("id").toLong()
private fun Parameters.flag(key: String): Boolean? = this[key]?.let {
    requireNotNull(it.toBooleanStrictOrNull()) { "Expected true or false for $key" }
}

private fun timeLimit(raw: String): Duration {
    val seconds = raw.toLong()
    require(seconds >= 0) { "Time limit must be non-negative" }
    return if (seconds == 0L) Duration.INFINITE else seconds.seconds
}

private suspend fun ApplicationCall.command(action: suspend ApplicationCall.() -> String) {
    try {
        respondText(action())
    } catch (e: RequestErrorException) {
        respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
    } catch (e: IllegalArgumentException) {
        respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
    } catch (_: RequestTimeoutException) {
        respondText("Room command timed out", status = HttpStatusCode.GatewayTimeout)
    }
}

private suspend fun RequestBus.execute(command: Request, message: String): String {
    request<OkResponse>(command)
    return message
}

internal fun Route.roomControlRoutes(runtime: RecorderRuntime, legacy: Boolean) {
    val bus = runtime.requests
    get("/add") {
        call.command {
            val query = request.queryParameters
            val name = required("name")
            val platform = query["platform"]?.let(::PlatformId)
                ?: if (legacy) XHAMSTERLIVE_PLATFORM_ID else throw IllegalArgumentException("Missing platform")
            val settings = RoomSettings(
                quality = query["quality"] ?: "highest",
                timeLimit = timeLimit(query["limit"] ?: "0"),
                sizeLimitBytes = SizeStrSerializer.parseSizeString(query["size"].orEmpty()),
                accessPolicy = buildJsonObject {
                    query.flag("autopayTicket")?.let { put("autoPayTicket", it) }
                    query.flag("autoPaySpy")?.let { put("autoPaySpy", it) }
                    query.flag("autoPayGroup")?.let { put("autoPayGroup", it) }
                    query["maxTicketRate"]?.let { put("maxTicketRate", PaymentLedger.parseNonNegativeLong(it.trim())) }
                    query["maxGroupRate"]?.let { put("maxGroupRate", PaymentLedger.parseNonNegativeLong(it.trim())) }
                },
                sourceOptions = buildJsonObject {
                    query["pkey"]?.takeIf(String::isNotBlank)?.let { put("pkey", it) }
                }
            )
            val result = bus.request<RoomAddedResponse>(
                AddRoom(platform, name, settings, armed = query.flag("active") ?: false), timeoutMs = 30_000
            )
            if (legacy && query["platform"] == null) "Room added: ${result.name}" else result.roomId.toString()
        }
    }
    get("/remove") { call.command { bus.execute(RemoveRoom(roomId()), if (legacy) "Removed" else "OK") } }
    get("/activate") { call.command { bus.execute(ActivateRecordingCmd(roomId()), if (legacy) "Activated" else "OK") } }
    get("/deactivate") { call.command { bus.execute(DeactivateCmd(roomId()), if (legacy) "Deactivated" else "OK") } }
    get("/break") { call.command {
        bus.execute(BreakCmd(roomId(), if (legacy) EndReason.NewInit else EndReason.UserStop), if (legacy) "Break signaled" else "OK")
    } }
    get("/restart") { call.command {
        if (legacy) bus.execute(RestartRoom(roomId()), "Restarted") else bus.execute(RefreshRoomCmd(roomId()), "OK")
    } }
    get("/filter") { call.command {
        val kind = required("kind")
        val key = when (kind) {
            "public" -> "recordPublic"
            "freespy" -> "recordFreeSpy"
            "private" -> "recordPrivate"
            "group" -> "recordGroup"
            "ticket" -> "autoPayTicket"
            "paidspy" -> "autoPaySpy"
            "autogroup" -> "autoPayGroup"
            else -> throw IllegalArgumentException("Unknown recording filter")
        }
        val enabled = requireNotNull(request.queryParameters.flag("v")) { "Missing v" }
        bus.execute(SetRoomPolicyFlag(roomId(), key, enabled), "Filter $kind set to $enabled")
    } }
    get("/quality") { call.command {
        val quality = request.queryParameters["q"] ?: if (legacy) "highest" else required("q")
        bus.execute(SetRoomQuality(roomId(), quality), if (legacy) "Quality set to $quality" else "OK")
    } }
    get("/limit") { call.command {
        val value = request.queryParameters["seconds"] ?: required("v")
        bus.execute(SetRoomTimeLimit(roomId(), timeLimit(value)), if (legacy) "Time limit set to ${value}s" else "OK")
    } }
    get("/sizelimit") { call.command {
        val value = request.queryParameters["size"] ?: required("v")
        bus.execute(SetRoomSizeLimit(roomId(), SizeStrSerializer.parseSizeString(value)), if (legacy) "Size limit set to $value" else "OK")
    } }
    get("/accounts") { call.command {
        val ids = request.queryParameters["accounts"].orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        bus.execute(SetRoomAccounts(roomId(), ids), if (legacy) "Room accounts updated" else "OK")
    } }
    post("/settings") { call.command { bus.execute(SetRoomSettings(roomId(), receive<RoomSettings>()), "OK") } }
}
