package github.rikacelery.v3

import github.rikacelery.v3.bootstrap.Bootstrap
import github.rikacelery.v3.components.*
import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.ml.PredictionSampleStore
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.postprocessors.MoveProcessor
import github.rikacelery.v3.utils.CdnSelectorProvider
import github.rikacelery.v3.utils.PredictionStore
import github.rikacelery.v3.utils.getOptionOrEnv
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.apache.commons.cli.DefaultParser
import org.apache.commons.cli.Options
import java.io.File
import java.util.ServiceLoader

class RecorderRuntime(
    val registry: PlatformRegistry,
    config: SystemConfig,
    private val scope: CoroutineScope,
    tuning: RuntimeTuning = RuntimeTuning(),
    minOutputBytes: Long = 1024
) {
    val bus = EventBus()
    val requests = RequestBus(bus, scope)
    val preview = PreviewComponent(registry)
    val mse = MseStore()
    private val data = DataChannel().apply { installHook(mse) }
    private val readyFiles = Channel<FileReady>(Channel.UNLIMITED)
    private val downloader = DownloaderComponent(bus, tuning)
    private val sessions = SessionComponent(data, downloader, bus, tuning)
    val scheduler = SchedulerComponent(registry, sessions, tuning, bus, scope)
    private val cdnSelectors = registry.ids.mapNotNull { (registry[it] as? CdnSelectorProvider)?.cdnSelector }
    private val predictions = PredictionStore(
        File(config.configPath).resolveSibling("xhrec-predictions.json").path,
        scope,
        selectors = cdnSelectors
    )
    val metrics = MetricComponent(bus, scope, cdnSelectors)
    val processors = PostProcessorComponent(readyFiles, bus, scope)
    private val writer = WriterComponent(data, config.tmpDir, minOutputBytes = minOutputBytes,
        eventBus = bus, parentScope = scope, output = readyFiles)
    private val rooms = RoomComponent(registry, ConfigComponent(File(config.configPath)), scheduler, tuning, bus, scope)
    private val actors = listOf(metrics, writer, scheduler, rooms)

    suspend fun start() {
        check(requests.awaitSubscribed())
        processors.start()
        for (component in actors) {
            component.start()
            if (component === rooms) rooms.awaitInitialized()
            check(component.awaitSubscribed()) { "Startup failed: ${component.name}" }
        }
        predictions.start()
    }

    suspend fun stop() {
        rooms.close()
        scheduler.close()
        writer.close()
        processors.close()
        metrics.stop()
        predictions.stop()
        registry.close()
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
    val cli = DefaultParser().parse(options, args.toList().toTypedArray())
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
    PredictionSampleStore.configure(File(config.configPath).absoluteFile.parentFile)
    val runtime = RecorderRuntime(registry, config, scope)
    val processors = Bootstrap().processors(File(cli.getOptionOrEnv("post", "postprocessor.json")))
    runtime.processors.setProcessors(processors.ifEmpty { listOf(MoveProcessor(config.outputDir.path, "yyyy-MM-dd-HHmmss")) })
    runtime.start()
    val server = HttpServerComponent(config, runtime).start()
    val done = CompletableDeferred<Unit>()
    val hook = Thread {
        runBlocking {
            server.stop(1000, 5000)
            try {
                runtime.stop()
                PredictionSampleStore.flush()
            } finally {
                scope.cancel()
                done.complete(Unit)
            }
        }
    }
    Runtime.getRuntime().addShutdownHook(hook)
    done.await()
}
