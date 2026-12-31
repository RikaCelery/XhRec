package github.rikacelery.v3.benchmark

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.components.HttpServerComponent
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.components.RoomCatalog
import github.rikacelery.v3.platform.LiveState
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.RuntimeTuning
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.postprocessors.MoveProcessor
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic, loopback-only driver. It never opens a socket or reads credentials. */
private class SyntheticDriver(private val channelId: String, private val segmentBytes: Int) : SegmentedDriver {
    private val next = AtomicInteger(0)
    override val positioning: Positioning? = null

    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
        val seq = next.incrementAndGet()
        return MediaWindow(
            listOf(MediaUnit(ResourceRef("synthetic://$channelId/seg/$seq"), initialization = ResourceRef("synthetic://$channelId/init"))),
            ended = false
        )
    }

    override suspend fun fetch(resource: ResourceRef): ByteArray {
        if (resource.value.endsWith("/init")) {
            return ByteArray(4096) { i -> ((i * 31 + 17) and 0xff).toByte() }
        }
        val n = resource.value.substringAfterLast('/').toIntOrNull() ?: 0
        return ByteArray(segmentBytes) { i ->
            // Cheap non-constant pattern; the point is heap retention, not compressibility.
            if (i == 0) (n and 0xff).toByte() else ((i * 31 + n) and 0xff).toByte()
        }
    }
}

private class SyntheticAdapter(private val segmentBytes: Int) : PlatformAdapter {
    override val id = PlatformId("t31fake")
    override val channels = ChannelResolver { input -> ChannelRef(ChannelKey(id, input), input) }
    override val broadcasts = BroadcastMonitor { channel ->
        BroadcastObservation(
            channel = channel,
            state = LiveState.LIVE,
            observedAt = Instant.now(),
            version = 1,
            episode = EpisodeKey(channel, "t31-episode"),
            accessKind = "public"
        )
    }
    override val media = MediaSourceResolver { request ->
        val id = request.channel.nativeId
        SourceResult.Available(
            MediaSource(
                resource = ResourceRef("synthetic://$id/source"),
                driver = SyntheticDriver(id, segmentBytes),
                capabilities = SourceCapabilities(completeUnits = true, independentlyDecodable = true),
                extension = "mp4",
                quality = "1080p"
            )
        )
    }
}

fun main(args: Array<String>) = runBlocking {
    require(args.size == 5) { "usage: MemoryLoadHarness dir rooms segmentBytes pollIntervalMs previewSamples(0|1)" }
    val work = File(args[0]).absoluteFile
    val count = args[1].toInt()
    val segmentBytes = args[2].toInt()
    val pollMs = args[3].toLong()
    val previewSamples = args[4] == "1"
    require(count in 0..1000 && segmentBytes in 1024..(4 * 1024 * 1024) && pollMs > 0)
    val configDir = File(work, "config").also { it.mkdirs() }
    val outDir = File(work, "out").also { it.mkdirs() }
    val tmpDir = File(work, "tmp").also { it.mkdirs() }
    val rooms = (1..count).map { i ->
        val nativeId = "loadroom%04d".format(i)
        Room(i.toLong(), ChannelRef(ChannelKey(PlatformId("t31fake"), nativeId), nativeId), RoomSettings(), armed = true)
    }
    val catalogFile = File(configDir, "rooms.json")
    catalogFile.writeText(Json.encodeToString(RoomCatalog(nextId = count + 1L, rooms = rooms)))
    val port = System.getenv("T31_PORT")?.toIntOrNull() ?: 0
    val config = SystemConfig(outDir, tmpDir, port, tls = false, configPath = catalogFile.path)
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val tuning = RuntimeTuning(playlistPollInterval = kotlin.time.Duration.parse("${pollMs}ms"))
    val runtime = RecorderRuntime(PlatformRegistry(listOf(SyntheticAdapter(segmentBytes))), config, scope, tuning = tuning, minOutputBytes = 0)
    val processors = if (previewSamples) {
        emptyList()
    } else {
        listOf(MoveProcessor(outDir.path, "yyyy-MM-dd-HHmmss"))
    }
    runtime.processors.setProcessors(processors)
    runtime.start()
    val shutdown = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Nop>()
    val server = HttpServerComponent(config, runtime) { shutdown.complete(Unit) }.start()
    val hook = Thread {
        shutdown.complete(Unit)
        runBlocking { finished.await() }
    }
    Runtime.getRuntime().addShutdownHook(hook)
    println("HARNESS_READY rooms=$count segmentBytes=$segmentBytes pollMs=$pollMs port=$port")
    System.out.flush()
    try {
        shutdown.await()
    } finally {
        try {
            server.stop(1000, 5000)
            runtime.stop()
        } finally {
            scope.cancel()
            finished.complete(Nop)
        }
    }
    println("HARNESS_STOPPED")
}

private object Nop
