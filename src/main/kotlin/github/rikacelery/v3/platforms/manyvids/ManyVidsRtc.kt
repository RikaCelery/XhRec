package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.platform.ContinuousDriver
import github.rikacelery.v3.platform.DriverError
import github.rikacelery.v3.platform.StreamReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private val logger = LoggerFactory.getLogger("github.rikacelery.v3.platforms.manyvids.ManyVidsRtc")

/** A running Agora proxy process. Implementations own the process lifetime. */
interface ManyVidsRtcStream {
    val input: InputStream

    /** Null while still running, or the process exit code after it exits. */
    fun exitValue(): Int?

    /** Closes the proxy's stdin and waits briefly for its graceful exit. */
    fun close()

    /** Recent diagnostic tail. Must never contain tokens or signed URLs. */
    val lastError: String? get() = null
}

fun interface ManyVidsRtcStreamLauncher {
    fun launch(room: ManyVidsRoom): ManyVidsRtcStream
}

/**
 * Launches the native Go proxy that uses Agora's official Server Gateway SDK and
 * outputs standard MPEG-TS (H.264/AAC) on stdout.
 */
class DefaultManyVidsRtcStreamLauncher(
    private val config: ManyVidsConfig
) : ManyVidsRtcStreamLauncher {
    override fun launch(room: ManyVidsRoom): ManyVidsRtcStream {
        val command = command(room)
        logger.debug("Starting manyvids Agora proxy for {}", room.slug)
        val builder = ProcessBuilder(command)
        configureNativeLibraryPath(builder)
        val process = builder.start()
        return ProcessManyVidsRtcStream(process, room.slug)
    }

    internal fun command(room: ManyVidsRoom): List<String> = buildList {
        add(config.proxyPath)
        add("--url")
        add("https://www.manyvids.com/live/cam/${room.slug}")
        add("--stdout")
        add("--stop-on-stdin-eof")
        add("--ffmpeg")
        add(config.ffmpegPath)
        add("--preset")
        add(config.preset)
        add("--video-bitrate")
        add(config.videoBitrate.toString())
        add("--audio-bitrate")
        add(config.audioBitrate.toString())
        add("--start-timeout")
        add("${config.startTimeoutSeconds}s")
        add("--idle-timeout")
        add("${config.idleTimeoutSeconds}s")
        if (config.verboseProxy) add("--verbose")
    }

    private fun configureNativeLibraryPath(builder: ProcessBuilder) {
        val proxyFile = File(config.proxyPath)
        val parent = proxyFile.parentFile ?: return
        val nativeDir = File(parent, "native")
        if (!nativeDir.isDirectory) return
        val osName = System.getProperty("os.name").lowercase()
        val variable = when {
            osName.contains("mac") -> "DYLD_LIBRARY_PATH"
            osName.contains("win") -> "PATH"
            else -> "LD_LIBRARY_PATH"
        }
        val environment = builder.environment()
        val previous = environment[variable]?.takeIf(String::isNotBlank)
        environment[variable] = if (previous == null) {
            nativeDir.absolutePath
        } else {
            nativeDir.absolutePath + File.pathSeparator + previous
        }
    }
}

private class ProcessManyVidsRtcStream(
    private val process: Process,
    slug: String
) : ManyVidsRtcStream {
    override val input: InputStream = process.inputStream
    private val tailLock = Any()
    private val tail = ArrayDeque<String>()
    private val closed = AtomicBoolean(false)

    init {
        Thread({
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { raw ->
                        val line = raw.take(600)
                        synchronized(tailLock) {
                            if (tail.size >= 40) tail.removeFirst()
                            tail.addLast(line)
                        }
                        logger.debug("manyvids-proxy[{}] {}", slug, line)
                    }
                }
            } catch (e: IOException) {
                logger.debug("manyvids-proxy[{}] stderr reader ended: {}", slug, e.javaClass.simpleName)
            }
        }, "manyvids-proxy-stderr-$slug").apply {
            isDaemon = true
            start()
        }
    }

    override fun exitValue(): Int? = if (process.isAlive) null else process.exitValue()

    override val lastError: String?
        get() = synchronized(tailLock) { tail.joinToString(" | ").takeLast(1200) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            // Already closed.
        }
        // The framework stops reading at a cut boundary. Keep draining stdout so the
        // proxy can flush its final MPEG-TS packets and stop ffmpeg instead of blocking
        // on a full pipe or leaving an orphan child process behind.
        val drainer = Thread({
            val buffer = ByteArray(8 * 1024)
            try {
                process.inputStream.use { input ->
                    while (input.read(buffer) >= 0) {
                        // Bytes after the cut cannot join the closed writer file.
                    }
                }
            } catch (_: IOException) {
                // Process was terminated.
            }
        }, "manyvids-proxy-drain").apply {
            isDaemon = true
            start()
        }
        var interrupted = false
        try {
            if (process.waitFor(5, TimeUnit.SECONDS)) return
            process.destroy()
            if (process.waitFor(2, TimeUnit.SECONDS)) return
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (process.isAlive) process.destroyForcibly()
            try {
                drainer.join(1000)
            } catch (_: InterruptedException) {
                interrupted = true
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}

/**
 * Presents the proxy's MPEG-TS/H.264/AAC stdout as a continuous stream to the
 * framework. The writer stores those bytes as a raw archive; cuts are reconnect-only.
 */
class ManyVidsRtcDriver(
    private val room: ManyVidsRoom,
    private val launcher: ManyVidsRtcStreamLauncher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bufferSize: Int = 64 * 1024
) : ContinuousDriver {
    init { require(bufferSize > 0) { "bufferSize must be positive" } }

    override suspend fun open(): StreamReader {
        val stream = launcher.launch(room)
        return ManyVidsRtcReader(stream, ioDispatcher, bufferSize)
    }
}

private class ManyVidsRtcReader(
    private val stream: ManyVidsRtcStream,
    private val ioDispatcher: CoroutineDispatcher,
    private val bufferSize: Int
) : StreamReader {
    private val closed = AtomicBoolean(false)

    override suspend fun read(): ByteArray? {
        if (closed.get()) return null
        val buffer = ByteArray(bufferSize)
        while (true) {
            val count = try {
                runInterruptible(ioDispatcher) { stream.input.read(buffer) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw DriverError.Temporary("manyvids rtc stream read failed: ${e.javaClass.simpleName}")
            }
            if (count < 0) {
                val exit = stream.exitValue()
                if (exit != null && exit != 0) {
                    throw DriverError.Temporary("manyvids Agora proxy exited $exit: ${stream.lastError.orEmpty()}")
                }
                return null
            }
            if (count > 0) return if (count == buffer.size) buffer else buffer.copyOf(count)
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable + ioDispatcher) {
            stream.close()
        }
    }
}
