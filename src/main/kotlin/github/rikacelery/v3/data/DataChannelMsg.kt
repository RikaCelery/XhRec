package github.rikacelery.v3.data

import github.rikacelery.v3.events.EndReason
import java.time.Instant
import github.rikacelery.v3.platform.FileKey
import kotlinx.coroutines.CompletableDeferred

sealed interface DataChannelMsg {
    val roomId: Long
    val fileKey: FileKey?
    // Only the writer completes this after processing the command.
    val ack: CompletableDeferred<Long>?
}

data class StreamStart(
    override val roomId: Long,
    val roomName: String,
    val startTime: Instant,
    val quality: String,
    override val fileKey: FileKey? = null,
    override val ack: CompletableDeferred<Long>? = null,
    val extension: String = "mp4"
) : DataChannelMsg

data class StreamData(
    override val roomId: Long,
    val data: ByteArray,
    val segmentIndex: Int,
    val meta: DownloadMeta,
    override val fileKey: FileKey? = null,
    override val ack: CompletableDeferred<Long>? = null,
    val initialization: Boolean = false
) : DataChannelMsg {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamData) return false
        return roomId == other.roomId &&
            segmentIndex == other.segmentIndex &&
            data.contentEquals(other.data) &&
            meta == other.meta && fileKey == other.fileKey && initialization == other.initialization
    }
    override fun hashCode(): Int {
        var result = roomId.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + segmentIndex
        result = 31 * result + meta.hashCode()
        return result
    }
}

data class StreamEnd(
    override val roomId: Long,
    val reason: EndReason,
    override val fileKey: FileKey? = null,
    override val ack: CompletableDeferred<Long>? = null
) : DataChannelMsg

data class DownloadMeta(
    val url: String,
    val fetchDurationMs: Long,
    val proxied: Boolean,
    val timestamp: Instant
)
