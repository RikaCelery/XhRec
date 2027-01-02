package github.rikacelery.v3.components

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.events.FileProcessed
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.postprocessors.Processor
import github.rikacelery.v3.postprocessors.ProcessorCtx
import github.rikacelery.v3.utils.LogSafe
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import java.util.Hashtable
import java.util.concurrent.ConcurrentHashMap

class PostProcessorComponent(
    private val input: ReceiveChannel<FileReady>,
    private val eventBus: EventBus,
    parentScope: CoroutineScope,
    maxConcurrency: Int = 4
) {
    private val logger = LoggerFactory.getLogger("PostProcessorComponent")
    private val scope = CoroutineScope(
        parentScope.coroutineContext +
            SupervisorJob(parentScope.coroutineContext[Job]) +
            CoroutineName("PostProcessorComponent") +
            CoroutineExceptionHandler { ctx, t -> logger.error("Unhandled exception in {}", ctx[CoroutineName], t) }
    )
    private val workersJob = SupervisorJob(scope.coroutineContext[Job])
    private val workersScope = CoroutineScope(scope.coroutineContext + workersJob)
    private val semaphore = Semaphore(maxConcurrency)
    private val rooms = ConcurrentHashMap<Long, RoomQueue>()
    val jobs = Hashtable<String, Job>()

    @Volatile
    private var processors: List<Processor> = emptyList()
    val processorCount: Int get() = processors.size
    private var pumpJob: Job? = null

    private class RoomQueue {
        val channel = Channel<FileReady>(Channel.UNLIMITED)
        var inFlight = 0
    }

    fun setProcessors(procs: List<Processor>) {
        processors = procs
    }

    fun start() {
        check(pumpJob == null) { "PostProcessorComponent already started" }
        val done = Channel<Long>(Channel.UNLIMITED)
        pumpJob = scope.launch {
            try {
                while (true) {
                    val keepGoing = select {
                        input.onReceiveCatching { result ->
                            val file = result.getOrNull() ?: return@onReceiveCatching false
                            val rp = rooms.getOrPut(file.roomId) {
                                RoomQueue().also { q ->
                                    workersScope.launch {
                                        for (event in q.channel) {
                                            val trackJob = workersScope.launch {
                                                semaphore.withPermit {
                                                    val startedNs = System.nanoTime()
                                                    val processorNames = processors.joinToString(",") { it::class.simpleName ?: "?" }.ifEmpty { "-" }
                                                    try {
                                                        logger.info(
                                                            "roomId={} platform=- scope=postprocessor event=file_start file={} processors={}",
                                                            event.roomId, LogSafe.reason(event.file.name), processorNames
                                                        )
                                                        processFile(event)
                                                        logger.info(
                                                            "roomId={} platform=- scope=postprocessor event=file_done file={} processors={} durationMs={}",
                                                            event.roomId, LogSafe.reason(event.file.name), processorNames,
                                                            (System.nanoTime() - startedNs) / 1_000_000
                                                        )
                                                    } catch (ex: CancellationException) {
                                                        throw ex
                                                    } catch (ex: Exception) {
                                                        logger.warn(
                                                            "roomId={} platform=- scope=postprocessor event=file_failed file={} errorClass={} fileKept=true",
                                                            event.roomId, LogSafe.reason(event.file.name), LogSafe.errorClass(ex), ex
                                                        )
                                                    }
                                                }
                                            }
                                            val key = event.file.toString()
                                            jobs[key] = trackJob
                                            trackJob.invokeOnCompletion { jobs.remove(key) }
                                            try {
                                                trackJob.join()
                                            } finally {
                                                done.trySend(event.roomId)
                                            }
                                        }
                                    }
                                }
                            }
                            rp.inFlight++
                            val sent = rp.channel.trySend(file)
                            if (sent.isFailure) {
                                rp.inFlight--
                                logger.error("roomId={} platform=- scope=postprocessor event=queue_closed dropped=true file={}", file.roomId, LogSafe.reason(file.file.name))
                            }
                            true
                        }
                        done.onReceive { roomId ->
                            val rp = rooms[roomId]
                            if (rp != null && --rp.inFlight <= 0) {
                                rooms.remove(roomId)
                                rp.channel.close()
                            }
                            true
                        }
                    }
                    if (!keepGoing) break
                }
                rooms.values.forEach { it.channel.close() }
                rooms.clear()
                if (scope.isActive) {
                    workersJob.children.toList().joinAll()
                }
            } finally {
                done.close()
            }
        }
    }

    suspend fun close() {
        pumpJob?.join()
        scope.cancel()
    }

    fun stop() {
        scope.cancel()
    }

    private suspend fun processFile(event: FileReady) {
        var files = listOf(event.file)
        for (processor in processors) {
            val processorName = processor::class.simpleName ?: "?"
            files = files.flatMap { f ->
                val processorStarted = System.nanoTime()
                try {
                    logger.debug("roomId={} platform=- scope=postprocessor event=processor_start processor={} file={}", event.roomId, processorName, LogSafe.reason(f.name))
                    val ctx = ProcessorCtx(
                        roomId = event.roomId, roomName = event.roomName,
                        startTime = event.startTime, endTime = event.endTime,
                        durationMs = event.durationMs, quality = event.quality
                    )
                    val outputs = processor.process(f, ctx)
                    logger.debug(
                        "roomId={} platform=- scope=postprocessor event=processor_done processor={} outputs={} durationMs={}",
                        event.roomId, processorName, outputs.size, (System.nanoTime() - processorStarted) / 1_000_000
                    )
                    outputs
                } catch (e: Exception) {
                    logger.warn(
                        "roomId={} platform=- scope=postprocessor event=processor_failed processor={} errorClass={} fileKept=true durationMs={}",
                        event.roomId, processorName, LogSafe.errorClass(e), (System.nanoTime() - processorStarted) / 1_000_000, e
                    )
                    listOf(f)
                }
            }
        }
        eventBus.publish(FileProcessed(event.roomId, files.lastOrNull() ?: event.file))
    }
}
