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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

private val logger = LoggerFactory.getLogger("github.rikacelery.v3.platforms.manyvids.ManyVidsRtc")

/** One active HTTP MPEG-TS pull from the separately deployed manyvids-proxy daemon. */
interface ManyVidsRtcStream {
    val input: InputStream

    /** Closes the HTTP body and asks the daemon to stop the corresponding session. */
    fun close()

    /** Returns the daemon-side error after an unexpected EOF, if any. */
    fun endError(): String? = null
}

fun interface ManyVidsRtcStreamLauncher {
    fun launch(room: ManyVidsRoom): ManyVidsRtcStream
}

/**
 * XhRec's only coupling to the daemon: GET /v1/stream?url=... and consume the
 * chunked MPEG-TS response body. The stream id header is used for status/DELETE.
 */
class HttpProxyManyVidsRtcStreamLauncher(
    private val config: ManyVidsConfig
) : ManyVidsRtcStreamLauncher {
    private val baseUrl = config.proxyBaseUrl.trim().trimEnd('/')
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(config.connectTimeoutSeconds.toLong()))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun launch(room: ManyVidsRoom): ManyVidsRtcStream {
        val roomUrl = "https://www.manyvids.com/live/cam/${room.slug}"
        val uri = URI.create("$baseUrl/v1/stream?url=${URLEncoder.encode(roomUrl, StandardCharsets.UTF_8)}")
        val request = withAuth(
            HttpRequest.newBuilder(uri)
                .GET()
                .timeout(Duration.ofSeconds(config.requestTimeoutSeconds.toLong()))
                .header("Accept", "video/mp2t")
        ).build()
        logger.debug("Opening ManyVids proxy stream for {}", room.slug)
        val response: HttpResponse<InputStream> = try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted while opening ManyVids proxy stream", e)
        } catch (e: IOException) {
            throw IOException("cannot reach ManyVids proxy at $baseUrl: ${e.message}", e)
        }
        if (response.statusCode() != 200) {
            val body = response.body().use { stream ->
                runCatching { stream.readNBytes(4096).toString(StandardCharsets.UTF_8) }.getOrDefault("")
            }
            throw IOException("ManyVids proxy returned HTTP ${response.statusCode()}: ${body.take(600)}")
        }
        val sessionId = response.headers().firstValue("X-ManyVids-Stream-Id").orElse(null)
        if (sessionId.isNullOrBlank()) {
            response.body().close()
            throw IOException("ManyVids proxy response missing X-ManyVids-Stream-Id")
        }
        return HttpProxyManyVidsRtcStream(
            input = response.body(),
            sessionId = sessionId,
            statusUri = URI.create("$baseUrl/v1/streams/$sessionId"),
            deleteUri = URI.create("$baseUrl/v1/streams/$sessionId"),
            client = client,
            token = config.apiToken
        )
    }

    private fun withAuth(builder: HttpRequest.Builder): HttpRequest.Builder =
        builder.apply {
            config.apiToken?.takeIf(String::isNotBlank)?.let {
                header("Authorization", "Bearer $it")
            }
        }
}

private class HttpProxyManyVidsRtcStream(
    override val input: InputStream,
    val sessionId: String,
    private val statusUri: URI,
    private val deleteUri: URI,
    private val client: HttpClient,
    private val token: String?
) : ManyVidsRtcStream {
    private val closed = AtomicBoolean(false)

    private fun builder(uri: URI): HttpRequest.Builder =
        HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).apply {
            token?.takeIf(String::isNotBlank)?.let { header("Authorization", "Bearer $it") }
        }

    override fun endError(): String? {
        if (closed.get()) return null
        return try {
            val response = client.send(builder(statusUri).GET().build(), HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 200) return null
            val json = Json.parseToJsonElement(response.body()).jsonObject
            val state = json["state"]?.jsonPrimitive?.contentOrNull
            if (state == "error") {
                json["error"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: "daemon reported an unspecified error"
            } else {
                null
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            input.close()
        } catch (_: IOException) {
            // Closing the body already cancels the daemon's request context.
        }
        try {
            client.send(builder(deleteUri).DELETE().build(), HttpResponse.BodyHandlers.discarding())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            logger.debug("ManyVids proxy DELETE {} failed: {}", sessionId, e.javaClass.simpleName)
        }
    }
}

/**
 * Presents the HTTP MPEG-TS/H.264/AAC response body as a continuous stream.
 * The writer stores those bytes as a raw archive; cuts are reconnect-only.
 */
class ManyVidsRtcDriver(
    private val room: ManyVidsRoom,
    private val launcher: ManyVidsRtcStreamLauncher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bufferSize: Int = 64 * 1024
) : ContinuousDriver {
    init { require(bufferSize > 0) { "bufferSize must be positive" } }

    override suspend fun open(): StreamReader {
        val stream = withContext(ioDispatcher) { launcher.launch(room) }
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
                throw DriverError.Temporary("manyvids proxy HTTP stream read failed: ${e.message ?: e.javaClass.simpleName}")
            }
            if (count < 0) {
                val remoteError = stream.endError()
                if (remoteError != null) {
                    throw DriverError.Temporary("manyvids proxy stream ended with error: $remoteError")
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
