package github.rikacelery.v3.components

import github.rikacelery.v3.core.Actor
import github.rikacelery.v3.core.DataChannel
import github.rikacelery.v3.core.Diagnosable
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.StreamData
import github.rikacelery.v3.data.StreamEnd
import github.rikacelery.v3.data.StreamStart
import github.rikacelery.v3.data.RecordingAttachment
import github.rikacelery.v3.events.EndReason
import github.rikacelery.v3.platform.FileKey
import github.rikacelery.v3.data.DataChannelMsg
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.events.WriterFatal
import github.rikacelery.v3.hooks.WriterHook
import github.rikacelery.v3.utils.LogSafe
import github.rikacelery.v3.utils.MaskingMessageConverter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

data class ActiveFile(
    val file: File,
    val fos: FileOutputStream,
    val roomId: Long,
    val roomName: String,
    val startTime: Instant,
    val quality: String,
    val key: FileKey? = null,
    var bytesWritten: Long = 0
) {
    companion object {
        private val log = LoggerFactory.getLogger(ActiveFile::class.java)
    }

    private val streamLock = Any()
    private val attachmentStreams = linkedMapOf<String, FileOutputStream>()

    @Volatile
    private var closed = false

    /** Appends media bytes; returns false once the file has been closed. */
    fun write(bytes: ByteArray): Boolean = synchronized(streamLock) {
        if (closed) return false
        fos.write(bytes)
        bytesWritten += bytes.size
        true
    }

    /** Appends supplementary bytes to the sidecar for [extension]; false once closed. */
    fun writeAttachment(extension: String, bytes: ByteArray): Boolean = synchronized(streamLock) {
        if (closed) return false
        val stream = attachmentStreams.getOrPut(extension) {
            FileOutputStream(File(file.absolutePath + "." + extension))
        }
        stream.write(bytes)
        true
    }

    fun attachmentExtensions(): Set<String> = synchronized(streamLock) { attachmentStreams.keys.toSet() }

    /** Closes video and attachment streams exactly once. An in-flight write either lands or is skipped. */
    fun closeStreams() {
        synchronized(streamLock) {
            if (closed) return
            closed = true
            try {
                fos.close()
            } catch (e: Exception) {
                log.error("roomId={} platform=- scope=writer event=close_stream_failed stream=media errorClass={}", roomId, LogSafe.errorClass(e))
            }
            for ((extension, stream) in attachmentStreams) {
                try {
                    stream.close()
                } catch (e: Exception) {
                    log.error("roomId={} platform=- scope=writer event=close_stream_failed stream=attachment extension={} errorClass={}", roomId, extension, LogSafe.errorClass(e))
                }
            }
        }
    }

    fun dispose() {
        closeStreams()
        file.delete()
        attachmentExtensions().forEach { File(file.absolutePath + "." + it).delete() }
    }
}

class WriterComponent(
    private val dataChannel: DataChannel,
    private val tmpDir: File,
    private val hooks: List<WriterHook> = emptyList(),
    private val minOutputBytes: Long = 1024,
    eventBus: EventBus,
    parentScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val output: SendChannel<FileReady>? = null,
    private val attachments: Channel<RecordingAttachment>? = null,
) : Actor<Any>("WriterComponent", eventBus, parentScope) {

    private val files = ConcurrentHashMap<Long, ActiveFile>()
    private val failedFiles = ConcurrentHashMap<Long, FileKey>()
    private val fileGenerations = ConcurrentHashMap<Long, FileKey>()
    private val queues = mutableMapOf<Long, Channel<DataChannelMsg>>()
    private val tails = ConcurrentHashMap<Long, Job>()
    private val workersJob = SupervisorJob(scope.coroutineContext[Job])
    private val workersScope = CoroutineScope(scope.coroutineContext + workersJob)
    private var pumpJob: Job? = null
    private var attachmentsJob: Job? = null
    private val timeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")
        .withZone(ZoneId.systemDefault())

    override suspend fun onStart(scope: CoroutineScope) {
        attachmentsJob = attachments?.let { channel ->
            scope.launch {
                for (attachment in channel) {
                    try {
                        recordAttachment(attachment)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("roomId={} platform=- scope=writer event=attachment_write_failed extension={} errorClass={}", attachment.roomId, attachment.extension, LogSafe.errorClass(e), e)
                    }
                }
            }
        }
        pumpJob = scope.launch {
            while (true) {
                val msg = dataChannel.receiveCatching().getOrNull() ?: break
                val queue = queues.getOrPut(msg.roomId) {
                    Channel<DataChannelMsg>(256).also { inbox ->
                        val previous = tails[msg.roomId]
                        val worker = workersScope.launch {
                            previous?.join()
                            for (item in inbox) handleCommand(item)
                        }
                        tails[msg.roomId] = worker
                        worker.invokeOnCompletion { tails.remove(msg.roomId, worker) }
                    }
                }
                // A session waits for each receipt. Other rooms can keep writing while this one closes.
                queue.send(msg)
                if (msg is StreamEnd) {
                    queues.remove(msg.roomId)
                    queue.close()
                }
            }
            queues.values.forEach { it.close() }
            queues.clear()
            workersJob.children.toList().joinAll()
        }
    }

    suspend fun close() {
        attachments?.close()
        attachmentsJob?.join()
        dataChannel.close()
        pumpJob?.join()
        output?.close()
        stop()
    }

    private suspend fun recordAttachment(attachment: RecordingAttachment) {
        val active = files[attachment.roomId]
        if (active == null) {
            logger.debug("roomId={} platform=- scope=writer event=attachment_dropped extension={} bytes={} reason=file_missing", attachment.roomId, attachment.extension, attachment.bytes.size)
            return
        }
        val written = withContext(ioDispatcher) {
            active.writeAttachment(attachment.extension, attachment.bytes)
        }
        if (!written) {
            logger.debug("roomId={} platform=- scope=writer event=attachment_dropped extension={} bytes={} reason=file_closed", attachment.roomId, attachment.extension, attachment.bytes.size)
        }
    }

    private suspend fun handleCommand(msg: DataChannelMsg) {
        try {
            val bytes = process(msg)
            msg.ack?.complete(bytes)
        } catch (e: CancellationException) {
            msg.ack?.cancel()
            throw e
        } catch (e: Exception) {
            try {
                eventBus.publish(WriterFatal(msg.roomId, e.message ?: "writer operation failed"))
            } finally {
                msg.ack?.completeExceptionally(e)
            }
        }
    }

    private suspend fun process(msg: DataChannelMsg): Long {
        val active = files[msg.roomId]
        val key = msg.fileKey
        if (key != null) {
            check(key.session.room.value == msg.roomId)
            if (msg is StreamEnd && active == null && failedFiles.remove(msg.roomId, key)) {
                return 0L
            }
            if (msg is StreamStart) {
                check(active == null) { "Room already owns a file" }
                val last = fileGenerations[msg.roomId]
                check(last == null || key.session.generation > last.session.generation ||
                    (key.session == last.session && key.ordinal > last.ordinal)) { "Stale file start" }
                fileGenerations[msg.roomId] = key
            } else check(active?.key == msg.fileKey) { "Stale file command" }
        } else check(active?.key == null)
        return when (msg) {
            is StreamStart -> {
                handleStreamStart(msg)
                0
            }
            is StreamData -> {
                val before = active?.bytesWritten ?: 0
                handleStreamData(msg)
                (active?.bytesWritten ?: 0) - before
            }
            is StreamEnd -> {
                handleStreamEnd(msg)
                active?.bytesWritten ?: 0
            }
        }
    }

    override suspend fun handle(msg: Any) = Unit

    private suspend fun handleStreamStart(msg: StreamStart) {
        val existing = files.remove(msg.roomId)
        if (existing != null) {
            logger.warn("roomId={} platform=- scope=writer event=duplicate_stream_start action=close_existing reason=NewInit", msg.roomId)
            closeActiveFile(existing, EndReason.NewInit)
        }

        val timestamp = timeFormatter.format(msg.startTime)
        val safeName = msg.roomName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(80)
        val suffix = msg.fileKey?.let { "-${msg.roomId}-${it.session.generation}-${it.ordinal}-${java.util.UUID.randomUUID()}" }.orEmpty()
        require(msg.extension.matches(Regex("[a-zA-Z0-9]{1,12}")))
        var path = "${tmpDir.absolutePath}/$safeName-$timestamp$suffix-init.${msg.extension}"
        try {
            hooks.forEach { path = it.beforeFileOpen(msg.roomId, path) }

            val file = File(path)
            withContext(ioDispatcher) {
                file.parentFile?.mkdirs()
                if (msg.fileKey != null) check(file.createNewFile()) { "Recording already exists" }
                failedFiles.remove(msg.roomId)
                files[msg.roomId] = ActiveFile(
                    file = file,
                    fos = FileOutputStream(file),
                    roomId = msg.roomId, roomName = msg.roomName, startTime = msg.startTime, quality = msg.quality, key = msg.fileKey
                )
            }
            val fileKey = msg.fileKey
            logger.info(
                "roomId={} platform=- scope=writer event=file_open fileKey={}/{} extension={} quality={}",
                msg.roomId, fileKey?.session?.generation ?: "-", fileKey?.ordinal ?: "-", msg.extension, msg.quality
            )
            logger.debug("roomId={} scope=writer event=file_open path={}", msg.roomId, MaskingMessageConverter.maskPath(path))
        } catch (e: Exception) {
            logger.error("roomId={} platform=- scope=writer event=file_open_failed fileKey={}/{} errorClass={}", msg.roomId, msg.fileKey?.session?.generation ?: "-", msg.fileKey?.ordinal ?: "-", LogSafe.errorClass(e), e)
            files.remove(msg.roomId)?.let { runCatching { it.closeStreams() }.onFailure(e::addSuppressed) }
            throw e
        }
    }

    private suspend fun handleStreamData(msg: StreamData) {
        val active = files[msg.roomId] ?: return
        try {
            var data = msg.data
            hooks.forEach { data = it.beforeWrite(msg.roomId, data) }
            logger.trace("Receive {} {}", msg.roomId, msg.meta.url)
            val written = withContext(ioDispatcher) { active.write(data) }
            if (!written) {
                // The bytes belong to a cut that has already closed this file. The data channel is
                // ordered, so this should not happen; dropping them beats reporting a component
                // failure that would disarm the room.
                logger.debug("roomId={} platform=- scope=writer event=late_bytes bytes={} fileKey={}/{} reason=file_closed", msg.roomId, data.size, msg.fileKey?.session?.generation ?: "-", msg.fileKey?.ordinal ?: "-")
            }
        } catch (e: Exception) {
            logger.error("roomId={} platform=- scope=writer event=file_write_failed fileKey={}/{} errorClass={}", msg.roomId, msg.fileKey?.session?.generation ?: "-", msg.fileKey?.ordinal ?: "-", LogSafe.errorClass(e), e)
            files.remove(msg.roomId)?.let { runCatching { it.closeStreams() }.onFailure(e::addSuppressed) }
            msg.fileKey?.let { failedFiles[msg.roomId] = it }
            throw e
        }
    }

    private suspend fun handleStreamEnd(msg: StreamEnd) {
        val active = files.remove(msg.roomId) ?: return
        closeActiveFile(active, msg.reason)
    }

    private suspend fun closeActiveFile(active: ActiveFile, reason: EndReason) {
        withContext(ioDispatcher + NonCancellable) {
            try {
                if (active.bytesWritten == 0L || active.bytesWritten < minOutputBytes) {
                    logger.debug("roomId={} platform=- scope=writer event=file_discard fileKey={}/{} reason={} bytes={} discarded=empty", active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", reason.name, active.bytesWritten)
                    active.dispose()
                    return@withContext
                }
                active.closeStreams()

                val endTime = Instant.now()
                val durationMs = java.time.Duration.between(active.startTime, endTime).toMillis()
                val durFmt = formatDurationHM(durationMs)
                val finalName = active.file.nameWithoutExtension.removeSuffix("-init") +
                    "-$durFmt.${active.file.extension}"
                val finalFile = File(tmpDir, finalName)

                val moved = try {
                    Files.move(active.file.toPath(), finalFile.toPath())
                    true
                } catch (e: Exception) {
                    logger.error("roomId={} platform=- scope=writer event=file_move_failed fileKey={}/{} errorClass={} reason={}", active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", LogSafe.errorClass(e), reason.name, e)
                    false
                }
                if (!moved) {
                    // Never delete the original file if the move failed; publish it as-is.
                    val ready = FileReady(active.roomId, active.file, reason, active.roomName, active.startTime.toEpochMilli(), endTime.toEpochMilli(), durationMs, active.quality)
                    output?.send(ready)
                    eventBus.publish(ready)
                    return@withContext
                }

                if (finalFile.length() == 0L) {
                    finalFile.delete()
                    active.attachmentExtensions().forEach { extension ->
                        File(finalFile.absolutePath + "." + extension).delete()
                        File(active.file.absolutePath + "." + extension).delete()
                    }
                    logger.debug("roomId={} platform=- scope=writer event=file_discard fileKey={}/{} reason={} discarded=empty", active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", reason.name)
                    return@withContext
                }

                for (extension in active.attachmentExtensions()) {
                    val source = File(active.file.absolutePath + "." + extension)
                    if (!source.exists()) continue
                    val destination = File(finalFile.absolutePath + "." + extension)
                    try {
                        Files.move(source.toPath(), destination.toPath())
                        if (destination.length() == 0L) destination.delete()
                    } catch (e: Exception) {
                        logger.warn("roomId={} platform=- scope=writer event=attachment_move_failed fileKey={}/{} extension={} errorClass={}", active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", extension, LogSafe.errorClass(e), e)
                    }
                }

                hooks.forEach { it.afterFileClosed(active.roomId, finalFile) }
                val ready = FileReady(active.roomId, finalFile, reason, active.roomName, active.startTime.toEpochMilli(), endTime.toEpochMilli(), durationMs, active.quality)
                output?.send(ready)
                eventBus.publish(ready)
                logger.info(
                    "roomId={} platform=- scope=writer event=file_close fileKey={}/{} reason={} bytes={} durationMs={} attachments={}",
                    active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", reason.name,
                    active.bytesWritten, durationMs, active.attachmentExtensions().joinToString(",").ifEmpty { "-" }
                )
                logger.debug("roomId={} scope=writer event=file_close path={}", active.roomId, MaskingMessageConverter.maskPath(finalFile.absolutePath))
            } catch (e: Exception) {
                logger.error("roomId={} platform=- scope=writer event=file_close_failed fileKey={}/{} errorClass={}", active.roomId, active.key?.session?.generation ?: "-", active.key?.ordinal ?: "-", LogSafe.errorClass(e), e)
                active.closeStreams()
                throw e
            }
        }
    }

    private fun formatDurationHM(ms: Long): String {
        val h = ms / 3600_000
        val m = (ms % 3600_000) / 60_000
        val s = (ms % 60_000) / 1000
        return if (h > 0) "${h}h${m}m${s}s" else if (m > 0) "${m}m${s}s" else "${s}s"
    }

    // —— Diagnostics ——

    override val diagnoseSections: List<String>
        get() = listOf(Diagnosable.SECTION_SUMMARY, Diagnosable.SECTION_ENTRIES)

    /** `/diagnose?actor=WriterComponent` — open files and their byte counts. */
    override suspend fun diagnose(section: String, args: Map<String, String>): JsonObject {
        val now = Instant.now()
        return baseDiagnose(buildJsonObject {
            put("openFiles", files.size)
            put("minOutputBytes", minOutputBytes)
            put("tmpDir", tmpDir.absolutePath)
            put("entries", buildJsonArray {
                files.values.sortedBy { it.roomId }.forEach { active ->
                    add(buildJsonObject {
                        put("roomId", active.roomId)
                        put("roomName", active.roomName)
                        put("quality", active.quality)
                        put("bytesWritten", active.bytesWritten)
                        put("willKeep", active.bytesWritten >= minOutputBytes)
                        put("openMs", java.time.Duration.between(active.startTime, now).toMillis())
                        put("file", active.file.absolutePath)
                    })
                }
            })
        })
    }
}
