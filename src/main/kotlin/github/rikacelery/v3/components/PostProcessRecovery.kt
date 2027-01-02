package github.rikacelery.v3.components

import github.rikacelery.v3.data.Room
import github.rikacelery.v3.events.EndReason
import github.rikacelery.v3.events.FileReady
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class RecoveredRecording(
    val file: File,
    val roomId: Long?,
    val parsedRoomName: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
)

private val recoveredLogger = LoggerFactory.getLogger("PostProcessRecovery")
private val stampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")
private val v2Tail = Regex("""^(\d+)-(\d+)-(\d+)-([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$""")
private val stampedName = Regex("""^(.*)-(\d{4}-\d{2}-\d{2}-\d{6})(?:-(.*))?$""")
private val durationSuffix = Regex("""^(.*)-((?:\d+h)?(?:\d+m)?(?:\d+s)?)$""")
private val durationParts = Regex("""^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?$""")
private val recoverableExtensions = setOf("mp4", "ts", "mkv", "mov", "flv", "m4s", "webm")

private fun parseDurationMs(text: String): Long? {
    if (text.isEmpty()) return null
    val match = durationParts.matchEntire(text) ?: return null
    val hours = match.groupValues[1].toLongOrNull() ?: 0L
    val minutes = match.groupValues[2].toLongOrNull() ?: 0L
    val seconds = match.groupValues[3].toLongOrNull() ?: 0L
    return ((hours * 60 + minutes) * 60 + seconds) * 1000L
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "${hours}h${minutes}m${seconds}s"
    else if (minutes > 0) "${minutes}m${seconds}s"
    else "${seconds}s"
}

private fun parseStartMs(stamp: String): Long? = runCatching {
    LocalDateTime.parse(stamp, stampFormat).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}.getOrNull()

private data class ParsedName(
    val roomId: Long?,
    val roomName: String,
    val startTimeMs: Long,
    val durationMs: Long?,
    val interrupted: Boolean,
)

private fun parseRecordingName(file: File): ParsedName? {
    var stem = file.nameWithoutExtension
    val interrupted = stem.endsWith("-init")
    if (interrupted) stem = stem.removeSuffix("-init")
    var durationMs: Long? = null
    if (!interrupted) {
        val durationMatch = durationSuffix.matchEntire(stem) ?: return null
        durationMs = parseDurationMs(durationMatch.groupValues[2]) ?: return null
        stem = durationMatch.groupValues[1]
    }
    val stampMatch = stampedName.matchEntire(stem) ?: return null
    val prefix = stampMatch.groupValues[1]
    val startTimeMs = parseStartMs(stampMatch.groupValues[2]) ?: return null
    val afterStamp = stampMatch.groupValues[3].takeIf { it.isNotEmpty() }
    val tail = afterStamp?.let { v2Tail.matchEntire(it) }
    val roomId = tail?.groupValues?.get(1)?.toLongOrNull()
    if (afterStamp != null && tail == null) return null
    return ParsedName(roomId, prefix, startTimeMs, durationMs, interrupted)
}

/**
 * Finds sealed recordings and interrupted active files left in the temp directory by an earlier
 * process. This runs before components start, so every matching file belongs to the previous run.
 * Interrupted `-init` files are renamed as if the writer had closed them at their last mtime.
 */
internal suspend fun recoverPendingPostprocessing(tmpDir: File, minBytes: Long): List<RecoveredRecording> =
    withContext(Dispatchers.IO) {
        if (!tmpDir.isDirectory) return@withContext emptyList()
        val recovered = mutableListOf<RecoveredRecording>()
        tmpDir.listFiles().orEmpty().forEach { original ->
            if (!original.isFile || original.name.startsWith(".")) return@forEach
            if (original.extension.lowercase() !in recoverableExtensions) return@forEach
            if (original.length() <= 0L || original.length() < minBytes) return@forEach
            val parsed = parseRecordingName(original) ?: return@forEach
            var file = original
            val endTimeMs: Long
            val durationMs: Long
            if (parsed.interrupted) {
                endTimeMs = maxOf(original.lastModified(), parsed.startTimeMs)
                durationMs = endTimeMs - parsed.startTimeMs
                val stem = original.nameWithoutExtension.removeSuffix("-init")
                var destination = File(tmpDir, "$stem-${formatDuration(durationMs)}.${original.extension}")
                var suffix = 1
                while (destination.exists()) {
                    destination = File(tmpDir, "$stem-${formatDuration(durationMs)}-recovered-${suffix++}.${original.extension}")
                }
                try {
                    Files.move(original.toPath(), destination.toPath())
                    // Keep sidecars (e.g. .event attachments) paired with the sealed recording.
                    tmpDir.listFiles().orEmpty()
                        .filter { it.isFile && it.name.startsWith(original.name + ".") }
                        .forEach { sidecar ->
                            val suffix = sidecar.name.removePrefix(original.name)
                            runCatching {
                                Files.move(sidecar.toPath(), File(tmpDir, destination.name + suffix).toPath())
                            }.onFailure {
                                recoveredLogger.warn("Could not move interrupted recording attachment {}: {}", sidecar.name, it.javaClass.simpleName)
                            }
                        }
                    recoveredLogger.info("Sealed interrupted recording {} -> {}", original.name, destination.name)
                    file = destination
                } catch (e: Exception) {
                    recoveredLogger.warn("Could not seal interrupted recording {}: {}", original.name, e.javaClass.simpleName)
                    return@forEach
                }
            } else {
                durationMs = parsed.durationMs ?: return@forEach
                endTimeMs = parsed.startTimeMs + durationMs
            }
            recovered += RecoveredRecording(file, parsed.roomId, parsed.roomName, parsed.startTimeMs, endTimeMs, durationMs)
        }
        recovered.sortedBy { it.startTimeMs }
    }

internal fun RecoveredRecording.toFileReady(rooms: List<Room>): FileReady {
    val room = roomId?.let { id -> rooms.firstOrNull { it.id == id } }
        ?: rooms.firstOrNull { it.name == parsedRoomName }
    return FileReady(
        roomId = room?.id ?: roomId ?: 0L,
        file = file,
        reason = EndReason.StreamEnd,
        roomName = room?.name ?: parsedRoomName,
        startTime = startTimeMs,
        endTime = endTimeMs,
        durationMs = durationMs,
        quality = room?.settings?.quality.orEmpty(),
    )
}
