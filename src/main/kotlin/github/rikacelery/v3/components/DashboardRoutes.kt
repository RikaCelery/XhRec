package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.events.GetRoomDetailedStatus
import github.rikacelery.v3.events.GetRooms
import github.rikacelery.v3.events.GetSessions
import github.rikacelery.v3.platform.LiveState
import github.rikacelery.v3.platforms.xhamsterlive.XHamsterLiveStatus
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import kotlin.time.Duration

fun Route.dashboardRoutes(runtime: RecorderRuntime) {
    val requests = runtime.requests
    val json = Json { encodeDefaults = true }
    get("/") {
        call.response.header("Referrer-Policy", "no-referrer")
        call.respondText(dashboardPage, ContentType.Text.Html)
    }
    get("/api/v2/list") { call.respond(requests.request<List<Room>>(GetRooms)) }
    get("/api/v2/status") { call.respond(requests.request<List<RoomSession>>(GetSessions)) }
    get("/list") {
        val rooms = requests.request<List<Room>>(GetRooms)
        val sessions = runtime.scheduler.snapshot().associateBy { it.roomId }
        call.respond(buildJsonArray {
            for (room in rooms) {
                val session = sessions[room.id]
                add(buildJsonArray {
                    add(session.liveStatus())
                    add(if (room.armed) "listening" else "")
                    add(if (session?.state == SchedulerState.Recording) "recording" else "")
                    add(room.name)
                    add(room.id.toString())
                    add(room.settings.quality)
                    add(room.limitMillis().div(1000).toString())
                })
            }
        })
    }
    get("/status") {
        val rooms = requests.request<List<Room>>(GetRooms)
        call.respond(runtime.transferStatus(rooms))
    }
    get("/dashboard") {
        val rooms = requests.request<List<Room>>(GetRooms)
        val sessions = runtime.scheduler.snapshot()
        val byId = sessions.associateBy { it.roomId }
        val statuses = runtime.transferStatus(rooms)
        call.respond(buildJsonObject {
            put("rooms", buildJsonArray {
                for (room in rooms) {
                    add(buildJsonObject {
                        json.encodeToJsonElement(room).jsonObject.forEach { (key, value) -> put(key, value) }
                        putLegacyRoom(room, byId[room.id])
                    })
                }
            })
            put("sessions", json.encodeToJsonElement(sessions))
            put("statuses", statuses)
            put("spend", spendJson(runtime))
            put("listv2", buildJsonArray {
                for (room in rooms) {
                    val session = byId[room.id]
                    add(buildJsonObject {
                        put("room", buildJsonObject { putLegacyRoom(room, session) })
                        put("listening", room.armed)
                        put("session", buildJsonObject {
                            put("status", when (session?.state) {
                                SchedulerState.Armed -> "Listening"
                                SchedulerState.Preparing -> "Fetching"
                                SchedulerState.Disabled, null -> if (room.armed) "Listening" else ""
                                else -> session.state.name
                            })
                            put("active", session?.state == SchedulerState.Recording)
                            put("quality", if (session?.state == SchedulerState.Recording) session.quality else "")
                            put("startTime", if (session?.state == SchedulerState.Recording) {
                                runtime.metrics.recordingStartTime(room.id) ?: 0L
                            } else 0L)
                            session?.error?.let { put("error", it) }
                        })
                    })
                }
            })
            put("metrics", runtime.metrics.prometheusText())
        })
    }
}

private val dashboardPage by lazy {
    checkNotNull(RecorderRuntime::class.java.getResource("/vue.html")).readText()
}

private fun Room.limitMillis() = if (settings.timeLimit == Duration.INFINITE) 0L else settings.timeLimit.inWholeMilliseconds

internal fun RoomSession?.liveStatus() = when (this?.status) {
    LiveState.LIVE -> if (accessKind in XHamsterLiveStatus.RTC_VARIANTS) "private" else accessKind ?: "live"
    LiveState.OFFLINE, LiveState.ENDED -> "offline"
    else -> "unknown"
}

private fun JsonObjectBuilder.putLegacyRoom(room: Room, session: RoomSession?) {
    put("id", room.id)
    put("name", room.name)
    put("platform", room.channel.key.platform.value)
    put("nativeId", room.channel.key.nativeId)
    put("status", session.liveStatus())
    put("quality", room.settings.quality)
    put("timeLimit", room.limitMillis())
    put("sizeLimitBytes", room.settings.sizeLimitBytes)
    put("accounts", buildJsonArray {
        room.settings.accounts.forEach { add(it.id) }
    })
    val policy = room.settings.accessPolicy
    put("recordPublic", policy["recordPublic"] ?: JsonPrimitive(true))
    put("recordFreeSpy", policy["recordFreeSpy"] ?: JsonPrimitive(room.channel.key.platform.value == "xhamsterlive"))
    put("recordPrivate", policy["recordPrivate"] ?: JsonPrimitive(false))
    put("recordGroup", policy["recordGroup"] ?: JsonPrimitive(false))
    put("autoPayTicket", policy["autoPayTicket"] ?: JsonPrimitive(false))
    put("autoPaySpy", policy["autoPaySpy"] ?: JsonPrimitive(false))
    put("autoPayGroup", policy["autoPayGroup"] ?: JsonPrimitive(false))
    put("maxTicketRate", policy["maxTicketRate"] ?: JsonPrimitive(0))
    put("maxGroupRate", policy["maxGroupRate"] ?: JsonPrimitive(0))
}

private suspend fun RecorderRuntime.transferStatus(rooms: List<Room>): JsonObject {
    val details = requests.request<Map<Long, Map<String, Any>>>(GetRoomDetailedStatus)
    val names = rooms.groupingBy { it.name }.eachCount()
    val used = names.keys.toMutableSet()
    return buildJsonObject {
        for (room in rooms) {
            val data = details[room.id] ?: continue
            val running = data["running"] as Map<*, *>
            if (running.isEmpty() && (data["success"] as Number).toLong() == 0L &&
                (data["failed"] as Number).toLong() == 0L) continue
            var key = room.name
            if (names[key] != 1) {
                key = "${room.channel.key.platform.value}:${room.name}#${room.id}"
                while (!used.add(key)) key += "#"
            }
            put(key, buildJsonObject {
                put("id", room.id)
                put("name", room.name)
                put("platform", room.channel.key.platform.value)
                for ((field, value) in data) {
                    if (value is Number) put(field, value)
                }
                put("running", buildJsonObject {
                    for ((url, info) in running) {
                        val metadata = info as Map<*, *>
                        put(url as String, buildJsonObject {
                            put("type", metadata["type"] as String)
                            put("startAt", metadata["startAt"] as Number)
                        })
                    }
                })
            })
        }
    }
}
