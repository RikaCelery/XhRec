package github.rikacelery.v3.events

import kotlin.time.Duration

// ── Echo envelopes ──

data class CommandEnvelope(val id: Long, val command: Request, internal val pending: kotlinx.coroutines.Deferred<*>? = null) {
    val active get() = pending?.isActive != false
    override fun toString() = "CommandEnvelope(#$id $command)"
}
data class CommandAck(val requestId: Long, val body: Any) {
    override fun toString() = "CommandAck(#$requestId $body)"
}

// ── Room commands ──

data class GetRoomName(val roomId: Long) : Request {
    override fun toString() = "GetRoomName(roomId=$roomId)"
}
data class GetRoomConfig(val roomId: Long) : Request {
    override fun toString() = "GetRoomConfig(roomId=$roomId)"
}
data class SetRoomQuality(val roomId: Long, val quality: String) : Request {
    override fun toString() = "SetRoomQuality(roomId=$roomId, quality=$quality)"
}
data class SetRoomTimeLimit(val roomId: Long, val limit: Duration) : Request {
    override fun toString() = "SetRoomTimeLimit(roomId=$roomId, limit=$limit)"
}
data class SetRoomSizeLimit(val roomId: Long, val limitBytes: Long) : Request {
    override fun toString() = "SetRoomSizeLimit(roomId=$roomId, limitBytes=$limitBytes)"
}
data class AddRoom(
    val platform: github.rikacelery.v3.platform.PlatformId,
    val name: String,
    val settings: github.rikacelery.v3.data.RoomSettings = github.rikacelery.v3.data.RoomSettings(),
    val favorite: github.rikacelery.v3.platform.ChannelRef? = null,
    val armed: Boolean = false
) : Request
data class RoomAddedResponse(val roomId: Long, val added: Boolean = true, val name: String = "") : Response
data class RestartRoom(val roomId: Long) : Request
data class SetRoomPolicyFlag(val roomId: Long, val key: String, val enabled: Boolean) : Request
data class RemoveRoom(val roomId: Long) : Request
data class SetRoomSettings(val roomId: Long, val settings: github.rikacelery.v3.data.RoomSettings) : Request
data class SetRoomAccounts(val roomId: Long, val accountIds: Set<String>) : Request
data class SetRoomRateCap(val roomId: Long, val kind: String, val value: Long) : Request
data class SetHosts(val platform: github.rikacelery.v3.platform.PlatformId, val hosts: kotlinx.serialization.json.JsonObject) : Request
data object GetMaskStatus : Request
data object ToggleMask : Request
data object GetLogLevel : Request
data class SetLogLevel(val level: String) : Request

data class CutPoint(
    val roomId: Long,
    val index: Int,
    val roomName: String,
    val startTime: java.time.Instant,
    val reason: EndReason,
    val quality: String = "",
    val generation: Long = 0L
) {
    override fun toString() = "CutPoint(roomId=$roomId, idx=$index, reason=$reason, gen=$generation)"
}

// ── Scheduler commands ──

data class ActivateRecordingCmd(val roomId: Long) : Request {
    override fun toString() = "ActivateRecordingCmd(roomId=$roomId)"
}
data class DeactivateCmd(val roomId: Long) : Request {
    override fun toString() = "DeactivateCmd(roomId=$roomId)"
}
data class BreakCmd(val roomId: Long, val reason: EndReason = EndReason.UserStop) : Request {
    override fun toString() = "BreakCmd(roomId=$roomId, reason=$reason)"
}

// ── Query commands ──

object GetRooms : Request {
    override fun toString() = "GetRooms"
}
object GetSessions : Request {
    override fun toString() = "GetSessions"
}
object GetArmedRoomIds : Request {
    override fun toString() = "GetArmedRoomIds"
}
object GetPreconfiguringRoomIds : Request
object GetRoomDetailedStatus : Request
data class RefreshRoomCmd(val roomId: Long) : Request

data class RoomNameResponse(val name: String) : Response {
    override fun toString() = "RoomNameResponse(name=$name)"
}
data class RoomConfigResponse(
    val settings: github.rikacelery.v3.data.RoomSettings
) : Response {
    override fun toString() = "RoomConfigResponse(quality=${settings.quality}, timeLimit=${settings.timeLimit}, sizeLimitBytes=${settings.sizeLimitBytes})"
}
data class ConfigResponse(val value: Any?) : Response {
    override fun toString() = "ConfigResponse(value=$value)"
}
object OkResponse : Response {
    override fun toString() = "OkResponse"
}
data class ErrorResponse(val message: String) : Response {
    override fun toString() = "ErrorResponse(message=$message)"
}
