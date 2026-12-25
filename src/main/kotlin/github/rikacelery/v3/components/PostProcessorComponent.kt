package github.rikacelery.v3.components

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.events.FileProcessed
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.postprocessors.Processor
import github.rikacelery.v3.postprocessors.ProcessorCtx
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
                                                    try {
                                                        logger.info("processing {}", event.file)
                                                        processFile(event)
                                                        logger.info("process ok {}", event.file)
                                                    } catch (ex: CancellationException) {
                                                        throw ex
                                                    } catch (ex: Exception) {
                                                        logger.error("processFile failed: {}", ex.message, ex)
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
                                logger.error("roomId={} postprocessor queue closed, dropping FileReady: {}", file.roomId, file.file)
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
                try {
                    logger.info("[{}] running {}", processorName, f.name)
                    val ctx = ProcessorCtx(
                        roomId = event.roomId, roomName = event.roomName,
                        startTime = event.startTime, endTime = event.endTime,
                        durationMs = event.durationMs, quality = event.quality
                    )
                    processor.process(f, ctx)
                } catch (e: Exception) {
                    logger.error("[{}] error: {}", processorName, e.message)
                    listOf(f)
                }
            }
        }
        eventBus.publish(FileProcessed(event.roomId, files.lastOrNull() ?: event.file))
    }
}
