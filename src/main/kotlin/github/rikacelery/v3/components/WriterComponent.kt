package github.rikacelery.v3.components

import github.rikacelery.v3.core.Actor
import github.rikacelery.v3.core.DataChannel
import github.rikacelery.v3.core.Diagnosable
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.StreamData
import github.rikacelery.v3.data.StreamEnd
import github.rikacelery.v3.data.StreamStart
import github.rikacelery.v3.events.EndReason
import github.rikacelery.v3.platform.FileKey
import github.rikacelery.v3.data.DataChannelMsg
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.events.WriterFatal
import github.rikacelery.v3.hooks.WriterHook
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
    private val streamLock = Any()

    @Volatile
    private var closed = false

    /** Appends media bytes; returns false once the file has been closed. */
    fun write(bytes: ByteArray): Boolean = synchronized(streamLock) {
        if (closed) return false
        fos.write(bytes)
        bytesWritten += bytes.size
        true
    }

    /** Closes the stream exactly once. An in-flight write either lands or is skipped. */
    fun closeStreams() {
        synchronized(streamLock) {
            if (closed) return
            closed = true
            fos.close()
        }
    }

    fun dispose() {
        closeStreams()
        file.delete()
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
    private val output: SendChannel<FileReady>? = null
) : Actor<Any>("WriterComponent", eventBus, parentScope) {

    private val files = ConcurrentHashMap<Long, ActiveFile>()
    private val failedFiles = ConcurrentHashMap<Long, FileKey>()
    private val fileGenerations = ConcurrentHashMap<Long, FileKey>()
    private val queues = mutableMapOf<Long, Channel<DataChannelMsg>>()
    private val tails = ConcurrentHashMap<Long, Job>()
    private val workersJob = SupervisorJob(scope.coroutineContext[Job])
    private val workersScope = CoroutineScope(scope.coroutineContext + workersJob)
    private var pumpJob: Job? = null
    private val timeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")
        .withZone(ZoneId.systemDefault())

    override suspend fun onStart(scope: CoroutineScope) {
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
        dataChannel.close()
        pumpJob?.join()
        output?.close()
        stop()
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
            logger.info("roomId=${msg.roomId} duplicate StreamStart, closing existing file")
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
            logger.info("Opened file: $path")
        } catch (e: Exception) {
            logger.error("roomId=${msg.roomId} failed to open file: ${e.message}", e)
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
                logger.warn("roomId={} {} bytes arrived after the file was closed", msg.roomId, data.size)
            }
        } catch (e: Exception) {
            logger.error("roomId=${msg.roomId} failed to write data: ${e.message}", e)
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
                    logger.info("Closed file: ${active.file.absolutePath}, reason=$reason (empty)")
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
                    logger.error("Failed to move {} to {}: {}", active.file.absolutePath, finalFile.absolutePath, e.message)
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
                    logger.info("Remove empty file: ${finalFile.absolutePath}, reason=$reason")
                    return@withContext
                }

                hooks.forEach { it.afterFileClosed(active.roomId, finalFile) }
                val ready = FileReady(active.roomId, finalFile, reason, active.roomName, active.startTime.toEpochMilli(), endTime.toEpochMilli(), durationMs, active.quality)
                output?.send(ready)
                eventBus.publish(ready)
                logger.info("Closed file: ${finalFile.absolutePath}, reason=$reason")
            } catch (e: Exception) {
                logger.error("roomId=${active.roomId} failed to close file: ${e.message}", e)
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
