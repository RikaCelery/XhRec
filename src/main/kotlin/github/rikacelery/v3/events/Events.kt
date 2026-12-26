package github.rikacelery.v3.events

import java.io.File

// ── Room Events ──

data class RoomAdded(val roomId: Long, val name: String) {
    override fun toString() = "RoomAdded(roomId=$roomId, name=$name)"
}
data class RoomRenamed(val roomId: Long, val oldName: String, val newName: String) {
    override fun toString() = "RoomRenamed(roomId=$roomId, $oldName → $newName)"
}
data class RoomRemoved(val roomId: Long, val name: String) {
    override fun toString() = "RoomRemoved(roomId=$roomId, name=$name)"
}
data class RoomStatusChanged(val roomId: Long, val oldStatus: String, val newStatus: String) {
    override fun toString() = "RoomStatusChanged(roomId=$roomId, $oldStatus → $newStatus)"
}
// ── Recording Events ──

data class RecordingStarted(val roomId: Long, val quality: String = "") {
    override fun toString() = "RecordingStarted(roomId=$roomId, quality=$quality)"
}
data class RecordingStopped(val roomId: Long) {
    override fun toString() = "RecordingStopped(roomId=$roomId)"
}
data class SessionExit(val roomId: Long, val checkpoint: github.rikacelery.v3.platform.WriteCheckpoint?, val reason: EndReason)
/** Downloader cut-point confirmation: the StreamEnd has entered the DataChannel FIFO */
data class CutPointDone(val roomId: Long, val generation: Long, val reason: EndReason) {
    override fun toString() = "CutPointDone(roomId=$roomId, gen=$generation, reason=$reason)"
}
data class FileReady(val roomId: Long, val file: File, val reason: EndReason, val roomName: String, val startTime: Long, val endTime: Long, val durationMs: Long, val quality: String) {
    override fun toString() = "FileReady(roomId=$roomId, file=${file.name}, reason=$reason, duration=${durationMs}ms)"
}
data class FileProcessed(val roomId: Long, val file: File) {
    override fun toString() = "FileProcessed(roomId=$roomId, file=${file.name})"
}

// ── Download Events ──

data class DownloadStarted(
    val roomId: Long,
    val idx: Int,
    val url: String,
    val timestamp: Long
) {
    override fun toString() = "DownloadStarted(roomId=$roomId, idx=$idx)"
}
data class SegmentDownloaded(
    val roomId: Long,
    val idx: Int,
    val originalUrl: String,
    val durationMs: Long,
    val proxied: Boolean,
    val bytes: Int,
    val generation: Long
) {
    override fun toString() = "SegmentDownloaded(roomId=$roomId, idx=$idx, bytes=$bytes, duration=${durationMs}ms, gen=$generation)"
}
data class DownloadError(
    val roomId: Long,
    val idx: Int?,
    val url: String?,
    val reason: String
) {
    override fun toString() = "DownloadError(roomId=$roomId, idx=$idx, reason=$reason)"
}
data class SegmentGapDetected(
    val roomId: Long,
    val gap: Int
) {
    override fun toString() = "SegmentGapDetected(roomId=$roomId, gap=$gap)"
}
/**
 * How many playlist entries a poll skipped because the resume mark already covered them.
 *
 * This is the ordinary steady state, not a fault: the media playlist is a sliding window that
 * re-lists segments already written, so a healthy poll skips the overlap and enqueues only what is
 * new. It is reported so the same number is visible in the metrics as in the logs — a rising skip
 * counter while `downloaded_total` stands still is a stalled room.
 */
data class SegmentsSkipped(
    val roomId: Long,
    val count: Int
) {
    override fun toString() = "SegmentsSkipped(roomId=$roomId, count=$count)"
}
data class PlaylistRefreshed(
    val roomId: Long,
    val latencyMs: Long,
    val maxSegmentId: Int
) {
    override fun toString() = "PlaylistRefreshed(roomId=$roomId, latency=${latencyMs}ms, maxSeg=$maxSegmentId)"
}

// ── Platform Events ──

data class SubscriptionChanged(
    val channel: github.rikacelery.v3.platform.ChannelKey,
    val connected: Boolean,
    val error: String? = null
)

data class WriterFatal(val roomId: Long, val error: String) {
    override fun toString() = "WriterFatal(roomId=$roomId, error=$error)"
}
/** Published when the platform WebSocket connection is lost / established. */
object WsDisconnected {
    override fun toString() = "WsDisconnected"
}
object WsReconnected {
    override fun toString() = "WsReconnected"
}
/** Published when a graceful shutdown is requested; every component starts its stop flow */
object StopEvent {
    override fun toString() = "StopEvent"
}
// ── Misc ──

enum class EndReason { SizeLimit, TimeLimit, StreamEnd, UserStop, NewInit, StatusChanged, WriterError }

/** Safe payment audit event. Never carries cookies, CSRF values, tokens, URLs or raw responses. */
data class PaymentStateChanged(
    val roomId: Long,
    val platform: String,
    val episodeRef: String,
    val occurrence: String?,
    val action: github.rikacelery.v3.platform.PaidAction?,
    val accountId: String?,
    val amount: Long,
    val unit: github.rikacelery.v3.platform.BillingUnit?,
    val state: String,
    val reasonCode: String?,
    val operationId: String,
)
data class PaymentReconciled(
    val roomId: Long,
    val platform: String,
    val episodeRef: String,
    val action: github.rikacelery.v3.platform.PaidAction?,
    val accountId: String?,
    val operationId: String,
    val remainingUnsettled: Long,
    val operator: String,
    val reason: String,
)

interface Request
interface Response
