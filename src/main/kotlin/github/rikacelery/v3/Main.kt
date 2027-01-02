package github.rikacelery.v3

import github.rikacelery.v3.bootstrap.Bootstrap
import github.rikacelery.v3.components.*
import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.ml.PredictionEngine
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.postprocessors.MoveProcessor
import github.rikacelery.v3.payments.*
import github.rikacelery.v3.utils.CdnSelectorProvider
import github.rikacelery.v3.utils.PredictionStore
import github.rikacelery.v3.utils.LogLevels
import github.rikacelery.v3.utils.SensitiveStringRegistry
import github.rikacelery.v3.utils.getOptionOrEnv
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import org.apache.commons.cli.DefaultParser
import org.apache.commons.cli.Options
import org.slf4j.LoggerFactory
import java.io.File
import java.util.ServiceLoader

class RecorderRuntime(
    val registry: PlatformRegistry,
    private val config: SystemConfig,
    private val scope: CoroutineScope,
    tuning: RuntimeTuning = RuntimeTuning(),
    minOutputBytes: Long = 1024,
    dailyTokenCapOverride: Long? = null,
    paymentsOverride: PaymentCoordinator? = null
) {
    private val logger = LoggerFactory.getLogger(RecorderRuntime::class.java)
    val bus = EventBus()
    val payments: PaymentCoordinator = paymentsOverride ?: PaymentCoordinator(
        PaymentLedger(File(config.configPath).absoluteFile.resolveSibling("payments.json"), dailyTokenCapOverride), bus
    )
    val requests = RequestBus(bus, scope)
    val preview = PreviewComponent(registry, config.tmpDir)
    private val tmpDir = config.tmpDir
    private val recoveryMinBytes = minOutputBytes
    private val modelDir = File(config.configPath).absoluteFile.parentFile
    private val sampleInterval = tuning.previewSampleInterval
    private val accountRefreshInterval = tuning.accountRefreshInterval
    private val spyHeartbeatInterval = tuning.spyHeartbeatInterval
    private var sampling: Job? = null
    private var previews: Job? = null
    private var accountRefresh: Job? = null
    private var spyHeartbeats: Job? = null
    val mse = MseStore()
    private val data = DataChannel().apply { installHook(mse) }
    private val readyFiles = Channel<FileReady>(Channel.UNLIMITED)
    private val downloader = DownloaderComponent(bus, tuning)
    private val sessions = SessionComponent(data, downloader, bus, tuning)
    val scheduler = SchedulerComponent(registry, sessions, tuning, bus, scope, payments)
    private val cdnSelectors = registry.ids.mapNotNull { (registry[it] as? CdnSelectorProvider)?.cdnSelector }
    private val predictions = PredictionStore(
        File(config.configPath).resolveSibling("xhrec-predictions.json").path,
        scope,
        selectors = cdnSelectors
    )
    val history get() = predictions.history
    val metrics = MetricComponent(bus, scope, cdnSelectors)
    val processors = PostProcessorComponent(readyFiles, bus, scope)
    private val recordingAttachments = Channel<RecordingAttachment>(capacity = 1024)
    private val writer = WriterComponent(data, config.tmpDir, minOutputBytes = minOutputBytes,
        eventBus = bus, parentScope = scope, output = readyFiles, attachments = recordingAttachments)
    private val rooms = RoomComponent(
        registry, ConfigComponent(File(config.configPath)), scheduler, tuning, bus, scope,
        attachments = recordingAttachments
    )
    private val actors = listOf(metrics, writer, scheduler, rooms)

    suspend fun start() {
        check(requests.awaitSubscribed())
        val recovered = try {
            recoverPendingPostprocessing(tmpDir, recoveryMinBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoggerFactory.getLogger(RecorderRuntime::class.java)
                .warn("Failed to scan pending recordings for postprocessing: {}", e.javaClass.simpleName)
            emptyList()
        }
        PredictionEngine.start(scope, modelDir)
        processors.start()
        for (component in actors) {
            component.start()
            if (component === rooms) rooms.awaitInitialized()
            check(component.awaitSubscribed()) { "Startup failed: ${component.name}" }
        }
        predictions.start()
        val roomCount = try { requests.request<List<Room>>(GetRooms).size } catch (e: CancellationException) { throw e } catch (_: Exception) { -1 }
        logger.info(
            "scope=runtime event=started platforms={} rooms={} processors={} httpPort={} tls={} logLevel={} mask={} recoveredPostprocessing={}",
            registry.ids.joinToString(",") { it.value }, roomCount, processors.processorCount,
            config.port, config.tls, LogLevels.currentOrDefault(), SensitiveStringRegistry.enabled, recovered.size
        )
        if (recovered.isNotEmpty()) {
            val rooms = try {
                requests.request<List<Room>>(GetRooms)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val ready = recovered.map { it.toFileReady(rooms) }
            ready.forEach { readyFiles.trySend(it) }
            LoggerFactory.getLogger(RecorderRuntime::class.java)
                .info("Queued {} recovered recording(s) for postprocessing", ready.size)
        }
        sampling = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val sessions = scheduler.snapshot()
                history.sample(sessions.associate {
                    val status = if (it.status == LiveState.LIVE) it.accessKind ?: it.status.name else it.status.name
                    it.roomId to status
                })
                delay(60_000)
            }
        }
        previews = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val sessions = scheduler.snapshot()
                val targets = sessions.filter { it.status == LiveState.LIVE && it.accessKind in setOf(null, "public") }.map { it.roomId }.toSet()
                if (targets.isNotEmpty()) {
                    val rooms = try {
                        requests.request<List<Room>>(GetRooms)
                    } catch (e: RequestTimeoutException) {
                        emptyList()
                    }
                    preview.collect(rooms.filter { it.armed && it.id in targets })
                }
                delay(sampleInterval)
            }
        }
        if (accountRefreshInterval.isPositive()) {
            accountRefresh = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    for (id in registry.ids) {
                        val tools = registry[id] as? PlatformTools ?: continue
                        if (!tools.backgroundAccountRefresh) continue
                        try {
                            withTimeoutOrNull(30_000) { tools.refreshUsers() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Keep trying on the next interval; a failed refresh must not stop recording.
                        }
                    }
                    delay(accountRefreshInterval.inWholeMilliseconds)
                }
            }
        }
        if (spyHeartbeatInterval.isPositive()) {
            spyHeartbeats = scope.launch(Dispatchers.IO) {
                val intervalMs = spyHeartbeatInterval.inWholeMilliseconds.coerceAtLeast(1L)
                val tickMs = minOf(intervalMs, 5_000L)
                val lastSent = mutableMapOf<ChannelKey, Long>()
                while (isActive) {
                    val activeIds = scheduler.snapshot()
                        .filter { it.state == SchedulerState.Recording && it.accessKind == "private" }
                        .map { it.roomId }.toSet()
                    var activeChannels: Set<ChannelKey> = emptySet()
                    if (activeIds.isNotEmpty()) {
                        val rooms = try {
                            requests.request<List<Room>>(GetRooms)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        activeChannels = rooms.filter { it.id in activeIds }.map { it.channel.key }.toSet()
                    }
                    lastSent.keys.retainAll(activeChannels)
                    val now = System.currentTimeMillis()
                    val due = activeChannels.filter { channel ->
                        lastSent[channel]?.let { now - it >= intervalMs } ?: true
                    }.toSet()
                    if (due.isNotEmpty()) {
                        lastSent.putAll(due.associateWith { now })
                        for (id in registry.ids) {
                            val adapter = registry[id] ?: continue
                            try {
                                adapter.heartbeatActiveSessions(due)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Heartbeat failure must not stop recording; retry next interval.
                            }
                        }
                    }
                    delay(tickMs)
                }
            }
        }
    }

    private val stopLock = Mutex()
    private var stopped = false

    suspend fun stop() = stopLock.withLock {
        if (stopped) return@withLock
        stopped = true
        val stopStart = System.nanoTime()
        logger.info("scope=runtime event=stop_requested activeSessions={}", scheduler.snapshot().count { it.state == SchedulerState.Recording })
        sampling?.cancelAndJoin()
        previews?.cancelAndJoin()
        accountRefresh?.cancelAndJoin()
        spyHeartbeats?.cancelAndJoin()
        rooms.close()
        recordingAttachments.close()
        scheduler.close()
        writer.close()
        processors.close()
        metrics.stop()
        PredictionEngine.stop()
        predictions.stop()
        registry.close()
        logger.info("scope=runtime event=stopped durationMs={}", (System.nanoTime() - stopStart) / 1_000_000)
    }
}

fun main(vararg args: String) = runBlocking {
    val options = Options()
        .addOption("f", "file", true, "rooms.json path")
        .addOption("o", "output", true, "output directory")
        .addOption("t", "tmp", true, "temporary directory")
        .addOption("p", "port", true, "HTTP port")
        .addOption("s", "tls", true, "TLS enabled")
        .addOption("post", true, "postprocessor.json path")
        .addOption("dailyTokens", true, "global rolling 24h token budget (0 = unlimited)")
    val cli = DefaultParser().parse(options, args.toList().toTypedArray())
    val dailyTokenCap = cli.getOptionValue("dailyTokens")?.let(PaymentLedger::parseNonNegativeLong)
        ?: System.getenv("XHREC_DAILYTOKENS")?.let(PaymentLedger::parseNonNegativeLong)
    val config = SystemConfig(
        outputDir = File(cli.getOptionOrEnv("output", "out")),
        tmpDir = File(cli.getOptionOrEnv("tmp", "tmp")),
        port = cli.getOptionOrEnv("port", "8090").toInt(),
        tls = cli.getOptionOrEnv("tls", "true").toBooleanStrict(),
        configPath = cli.getOptionOrEnv("file", "rooms.json"),
        apiToken = System.getenv("XHREC_API_TOKEN").orEmpty()
    )
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val registry = PlatformRegistry(ServiceLoader.load(PlatformAdapter::class.java))
    val runtime = RecorderRuntime(registry, config, scope, dailyTokenCapOverride = dailyTokenCap)
    val processors = Bootstrap().processors(File(cli.getOptionOrEnv("post", "postprocessor.json")))
    runtime.processors.setProcessors(processors.ifEmpty { listOf(MoveProcessor(config.outputDir.path, "yyyy-MM-dd-HHmmss")) })
    runtime.start()
    val shutdown = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val server = HttpServerComponent(config, runtime) { shutdown.complete(Unit) }.start()
    val hook = Thread {
        shutdown.complete(Unit)
        runBlocking { finished.await() }
    }
    Runtime.getRuntime().addShutdownHook(hook)
    try {
        shutdown.await()
    } finally {
        try {
            server.stop(1000, 5000)
            runtime.stop()
        } finally {
            scope.cancel()
            finished.complete(Unit)
        }
    }
}
