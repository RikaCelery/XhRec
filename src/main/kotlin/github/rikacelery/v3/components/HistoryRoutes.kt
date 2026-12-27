package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.events.GetRooms
import github.rikacelery.v3.ml.PredictionEngine
import github.rikacelery.v3.utils.ModelSchedule
import github.rikacelery.v3.utils.ScheduleHistory
import github.rikacelery.v3.utils.MaskingMessageConverter
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private suspend fun ApplicationCall.historyRoom(runtime: RecorderRuntime): Room? {
    val query = request.queryParameters
    val id = query["id"]?.takeIf { it.isNotEmpty() }
    val name = query["name"]?.takeIf { it.isNotEmpty() }
    if (id == null && name == null || id != null && id.toLongOrNull() == null) {
        respond(HttpStatusCode.BadRequest, buildJsonObject {
            put("error", if (id == null) "name or id parameter required" else "invalid id")
        })
        return null
    }
    val rooms = runtime.requests.request<List<Room>>(GetRooms).filter {
        (query["platform"] == null || it.channel.key.platform.value == query["platform"]) &&
            if (id != null) it.id == id.toLong() else it.name == name
    }
    if (rooms.size != 1) {
        val missing = rooms.isEmpty()
        respond(if (missing) HttpStatusCode.NotFound else HttpStatusCode.BadRequest, buildJsonObject {
            put("error", if (missing) "room not found" else "ambiguous name, specify platform or id")
        })
    }
    return rooms.singleOrNull()
}

private fun JsonObjectBuilder.identity(room: Room) {
    put("roomId", room.id)
    put("platform", room.channel.key.platform.value)
    put("name", MaskingMessageConverter.maskCredentials(room.name))
}

private fun mlStatus(training: Boolean) = buildJsonObject {
    val status = PredictionEngine.status()
    if (training) put("ok", true) else {
        put("dataDir", MaskingMessageConverter.maskCredentials(MaskingMessageConverter.maskPath(status.dataDir)))
        put("scheduleTrees", status.scheduleTrees)
        put("cdnTrees", 0)
    }
    put("cdnSamples", 0)
    put("cdnModelReady", false)
    put("scheduleSamples", status.scheduleSamples)
    put("scheduleModelReady", status.scheduleModelReady)
}

fun Route.historyRoutes(runtime: RecorderRuntime) {
    get("/ml/status") { call.respond(mlStatus(false)) }
    get("/ml/train") {
        withContext(Dispatchers.IO) { PredictionEngine.trainAll() }
        call.respond(mlStatus(true))
    }
    get("/model/schedule/all") {
        val rooms = runtime.requests.request<List<Room>>(GetRooms)
        call.respond(buildJsonArray {
            for (room in rooms) {
                val snapshot = ModelSchedule.snapshot(room.id) ?: continue
                add(buildJsonObject {
                    identity(room)
                    put("totalRecordings", snapshot.totalCount)
                    put("topHours", buildJsonArray {
                        snapshot.topHours.take(3).forEach { add(it.first) }
                    })
                    snapshot.nextPredictedHour?.let { put("nextPredictedHour", it) }
                })
            }
        })
    }
    get("/model/schedule") {
        val room = call.historyRoom(runtime) ?: return@get
        val snapshot = ModelSchedule.snapshot(room.id)
        call.respond(buildJsonObject {
            put("roomId", room.id)
            put("totalRecordings", snapshot?.totalCount ?: 0L)
            if (snapshot == null) {
                put("message", "No data available")
            } else {
                put("lastStartTime", snapshot.lastStartTime)
                put("recentCount", snapshot.recentCount)
                put("hourDistribution", buildJsonArray {
                    snapshot.hourDistribution.forEach { add((it * 100).toInt()) }
                })
                put("topHours", buildJsonArray {
                    snapshot.topHours.forEach { (hour, value) ->
                        add(buildJsonObject {
                            put("hour", hour)
                            put("probability", (value * 100).toInt())
                        })
                    }
                })
                snapshot.nextPredictedHour?.let { put("nextPredictedHour", it) }
            }
        })
    }
    get("/model/schedule/grid") {
        val room = call.historyRoom(runtime) ?: return@get
        val query = call.request.queryParameters
        val days = query["days"]?.toIntOrNull()?.coerceIn(1, ScheduleHistory.KEEP_DAYS.toInt()) ?: 7
        val forecast = query["forecast"]?.toIntOrNull()?.coerceIn(0, 7) ?: 3
        call.respond(buildJsonObject {
            identity(room)
            put("slotMinutes", ScheduleHistory.SLOT_MINUTES)
            put("history", buildJsonArray {
                runtime.history.history(room.id, days).forEach { day ->
                    add(buildJsonObject {
                        put("date", day.date)
                        put("slots", day.slots)
                    })
                }
            })
            put("forecast", buildJsonArray {
                runtime.history.forecast(room.id, forecast).forEach { day ->
                    add(buildJsonObject {
                        put("date", day.date)
                        put("slots", buildJsonArray {
                            day.slots.forEach { add(Math.round(it * 100).toInt()) }
                        })
                    })
                }
            })
        })
    }
    get("/preview/latest") {
        val room = call.historyRoom(runtime) ?: return@get
        val avatarMode = call.request.queryParameters["avatar"]
        val bytes = runtime.preview.latest(
            room,
            preferAvatar = avatarMode == "1",
            allowAvatarFallback = avatarMode != "0"
        ) ?: return@get call.respond(HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(bytes, detectImageContentType(bytes))
    }
    get("/preview/sprite") {
        val room = call.historyRoom(runtime) ?: return@get
        val sprite = runtime.preview.sprite(room) ?: return@get call.respond(HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(sprite, ContentType.Image.JPEG)
    }
    get("/preview/index") {
        val room = call.historyRoom(runtime) ?: return@get
        val timestamps = runtime.preview.index(room)
        val avatarAt = runtime.preview.avatarAt(room)
        if (timestamps.isEmpty() && avatarAt == null) return@get call.respond(HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respond(buildJsonObject {
            put("roomId", room.id)
            put("count", timestamps.size)
            put("avatar", avatarAt != null)
            put("avatarAt", avatarAt ?: 0L)
            put("columns", 6)
            put("rows", 4)
            put("cellWidth", 320)
            put("cellHeight", 180)
            put("samples", buildJsonArray {
                timestamps.forEachIndexed { index, timestamp ->
                    add(buildJsonObject {
                        put("index", index)
                        put("at", timestamp)
                    })
                }
            })
        })
    }
}

private fun detectImageContentType(bytes: ByteArray): ContentType = when {
    bytes.size >= 4 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() -> ContentType.Image.PNG
    bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte() -> ContentType("image", "webp")
    else -> ContentType.Image.JPEG
}
