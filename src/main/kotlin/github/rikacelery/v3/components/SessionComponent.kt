package github.rikacelery.v3.components

import github.rikacelery.v3.core.DataChannel
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.core.RoomStateRegistry
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.LogSafe
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory

private const val INITIALIZATION_CACHE_CAPACITY = 16

/**
 * Identity of an fMP4 initialization segment, independent of which CDN mirror or signed query
 * delivered it. XHamsterLive rotates the `#EXT-X-MAP` host between its .org/.net mirrors while
 * serving the same init file; comparing the full ResourceRef rotated the recording every poll.
 */
private fun initializationIdentity(ref: ResourceRef): String {
    val raw = ref.value
    return runCatching {
        val uri = java.net.URI(raw)
        if (uri.isAbsolute && !uri.rawPath.isNullOrEmpty()) uri.rawPath
        else raw.substringBefore('?').substringBefore('#')
    }.getOrElse { raw.substringBefore('?').substringBefore('#') }
}

private fun sameInitialization(left: ResourceRef?, right: ResourceRef?): Boolean =
    if (left == null || right == null) left == right
    else initializationIdentity(left) == initializationIdentity(right)

data class SessionResult(val reason: EndReason, val checkpoint: WriteCheckpoint?, val failure: String? = null,
    val retryable: Boolean = false, val refreshSource: Boolean = false, val madeProgress: Boolean = false
)

/** One coroutine owns admission, commit and rotation. Only the reads run concurrently. */
class SessionComponent(
    private val channel: DataChannel,
    private val downloader: DownloaderComponent,
    private val events: EventBus,
    private val tuning: RuntimeTuning,
    private val batchSize: Int = 8,
    private val clock: kotlin.time.TimeSource = kotlin.time.TimeSource.Monotonic
) {
    private val logger = LoggerFactory.getLogger(SessionComponent::class.java)
    init { require(batchSize > 0) }

    class Control {
        internal val limits = MutableStateFlow<RoomSettings?>(null)
        private val reason = AtomicReference<EndReason?>()
        internal val interrupt = Channel<Unit>(Channel.CONFLATED)
        val stopped: EndReason? get() = reason.get()

        fun stop(why: EndReason) {
            if (reason.compareAndSet(null, why)) interrupt.trySend(Unit)
        }
    }

    private suspend fun <T> read(control: Control, block: suspend () -> T): T? = supervisorScope {
        if (control.stopped != null) return@supervisorScope null
        val task = async { block() }
        try {
            kotlinx.coroutines.selects.select {
                control.interrupt.onReceive { null }
                task.onAwait { it }
            }
        } finally {
            task.cancel()
        }
    }

    suspend fun record(
        room: Room,
        session: SessionKey,
        source: MediaSource,
        capabilities: NegotiatedCapabilities,
        previous: WriteCheckpoint?,
        control: Control,
        started: suspend () -> Unit
    ): SessionResult = coroutineScope {
        require(session.room.value == room.id)
        require(source.timeline == null || source.timeline.episode.channel == room.channel.key)
        control.limits.compareAndSet(null, room.settings)
        val sameTimelinePrevious = previous?.takeIf { source.timeline != null && it.position?.timeline == source.timeline }
        val output = Output(room, session, source, this, control, capabilities.cut, sameTimelinePrevious)
        val startedNs = System.nanoTime()
        val platform = room.channel.key.platform.value
        val episode = source.timeline?.episode?.occurrence ?: "-"
        logger.info(
            "roomId={} platform={} scope=session event=start session={} generation={} quality={} extension={} accessKind={} episode={} resume={}",
            room.id, platform, session.generation, session.generation,
            source.quality?.takeIf(String::isNotBlank) ?: room.settings.quality, source.extension,
            "-", episode, sameTimelinePrevious != null
        )
        fun finish(result: SessionResult): SessionResult {
            logger.info(
                "roomId={} platform={} scope=session event=end session={} generation={} endReason={} failure={} retryable={} refreshSource={} madeProgress={} durationMs={}",
                room.id, platform, session.generation, session.generation, result.reason.name,
                LogSafe.reason(result.failure), result.retryable, result.refreshSource, result.madeProgress,
                (System.nanoTime() - startedNs) / 1_000_000
            )
            return result
        }
        var failure: Exception? = null
        var reason = EndReason.StreamEnd
        try {
            control.stopped?.let { return@coroutineScope finish(SessionResult(it, previous)) }
            output.open()
            started()
            when (val driver = source.driver) {
                is SegmentedDriver -> segmented(output, driver, control, previous)
                is ContinuousDriver -> continuous(output, driver, control)
                else -> error("Unsupported media driver")
            }
            reason = control.stopped ?: EndReason.StreamEnd
        } catch (e: Exception) {
            if (e is CancellationException && !isActive) throw e
            failure = e
            reason = if (e is WriteFailure) EndReason.WriterError else EndReason.StreamEnd
        } finally {
            withContext(NonCancellable) {
                try {
                    output.close(reason)
                } catch (e: Exception) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                    reason = EndReason.WriterError
                }
                if (source.driver is SegmentedDriver) {
                    try {
                        withTimeout(tuning.sessionCutTimeout) { source.driver.close() }
                    } catch (e: Exception) {
                        if (failure == null) failure = e else failure.addSuppressed(e)
                    }
                }
            }
        }
        val error = failure
        finish(SessionResult(
            reason,
            output.checkpoint ?: sameTimelinePrevious,
            error?.message ?: error?.javaClass?.simpleName,
            retryable = error != null && generateSequence<Throwable>(error) { it.cause }.any {
                it is DriverError.Temporary || it is java.io.IOException || it is TimeoutCancellationException
            },
            refreshSource = error is DriverError.Expired,
            madeProgress = output.madeProgress
        ))
    }


    private suspend fun continuous(output: Output, driver: ContinuousDriver, control: Control) {
        val reader = withTimeout(tuning.playlistFetchTimeout) { driver.open() }
        try {
            while (control.stopped == null) {
                val data = read(control) { withTimeout(tuning.sessionStallTimeout) { reader.read() } } ?: break
                if (data.isEmpty()) continue
                output.write(data, null)
                if (output.sizeReached) control.stop(EndReason.SizeLimit)
            }
        } finally {
            withContext(NonCancellable) { withTimeout(tuning.sessionCutTimeout) { reader.close() } }
        }
    }

    private suspend fun segmented(
        output: Output,
        driver: SegmentedDriver,
        control: Control,
        previous: WriteCheckpoint?
    ) {
        val seen = CircleCache(4096)
        val positioning = driver.positioning
        var cursor = previous?.position?.takeIf { positioning != null && it.timeline == output.source.timeline }
        var first = true
        var index = 0
        var lastProgress = clock.markNow()
        while (control.stopped == null) {
            val window = read(control) {
                withTimeout(tuning.playlistFetchTimeout) { driver.readWindow(cursor) }
            } ?: break
            if (output.source.capabilities.stablePositions && output.source.timeline != null) {
                check(window.units.all { it.position?.timeline == output.source.timeline }) {
                    "Missing or inconsistent media position"
                }
            }
            val units = if (first && previous != null) {
                when (val next = ResumePlanner.plan(output.source, previous, window)) {
                    is ResumeDecision.ResumeAt -> window.units.dropWhile { it.position != next.next }
                    is ResumeDecision.Restart -> {
                        val last = previous.position
                        val overlap = last != null && last.timeline == output.source.timeline &&
                            positioning != null && window.units.all { unit ->
                                val pos = unit.position ?: return@all false
                                positioning.compare(last, pos) in setOf(PositionOrder.AFTER, PositionOrder.EQUAL)
                            }
                        if (overlap) {
                            if (window.ended) break
                            if (lastProgress.elapsedNow() >= tuning.sessionStallTimeout && window.units.isNotEmpty()) {
                                // The origin can finish one media playlist and start another on the
                                // same episode/timeline with lower sequence ids. Its whole window
                                // then lies before the old checkpoint, so waiting for a "successor"
                                // can never succeed. After a stall, treat it as a fresh numbering
                                // generation and start a new file from this window.
                                cursor = null
                                window.units
                            } else {
                                read(control) { delay(tuning.playlistPollInterval) }
                                continue
                            }
                        } else {
                            check(!output.room.settings.requirements.requireResume) { "Cannot resume" }
                            window.units
                        }
                    }
                }
            } else window.units
            first = false
            val fresh = units.filter { unit ->
                val position = unit.position
                if (position != null && cursor != null && positioning != null) {
                    when (positioning.compare(cursor, position)) {
                        PositionOrder.EQUAL, PositionOrder.AFTER -> return@filter false
                        PositionOrder.INCOMPARABLE -> error("Media timeline changed")
                        PositionOrder.BEFORE -> Unit
                    }
                }
                if (position == null || positioning == null) {
                    if (!seen.add(unit.stableId ?: unit.resource.value)) return@filter false
                }
                if (position != null && positioning != null) cursor = position
                true
            }
            for (batch in fresh.chunked(batchSize)) {
                if (control.stopped != null) break
                // Fetch and validate this batch's initializations through the Downloader
                // before admitting or launching any media for it.
                output.prefetchInitializations(driver, batch)
                try {
                    if (control.stopped != null) break
                    // Admit the batch before launching any fetch. Commit only contiguous ready slots.
                    val firstSeq = index
                    val admitted = batch.map { output.accept() }
                    index += batch.size
                    coroutineScope {
                        val results = Channel<Pair<Long, DownloadResult>>(batch.size)
                        for ((i, unit) in batch.withIndex()) launch {
                            val result = downloader.fetch(
                                output.session,
                                firstSeq + i,
                                driver,
                                unit.resource,
                                detail = segmentDetail(unit)
                            )
                            results.send(admitted[i] to result)
                        }
                        var committed = 0
                        repeat(batch.size) {
                            val (seq, result) = results.receive()
                            output.stage(seq, result)
                            while (true) {
                                val ready = output.nextReady() ?: break
                                val unit = batch[committed++]
                                when (ready) {
                                    is DownloadResult.Success -> {
                                        output.prepareUnit(unit.initialization)
                                        output.write(ready.data, unit.position)
                                        lastProgress = clock.markNow()
                                    }
                                    is DownloadResult.Failed -> output.gap(ready.reason)
                                    is DownloadResult.CutPoint -> error("Invalid driver result")
                                }
                            }
                        }
                    }
                } finally {
                    output.clearPrefetchedInitializations()
                }
            }
            if (window.ended || control.stopped != null) break
            if (lastProgress.elapsedNow() >= tuning.sessionStallTimeout) throw DriverError.Temporary("No media progress")
            read(control) { delay(tuning.playlistPollInterval) }
        }
    }

    private fun segmentDetail(unit: MediaUnit): String = when {
        unit.position != null -> "seq=${unit.position.value}"
        !unit.stableId.isNullOrBlank() -> "id=${unit.stableId.substringBefore('?').substringBefore('#').substringAfterLast('/')}"
        else -> "media"
    }

    private class WriteFailure(cause: Throwable) : Exception(cause.message, cause)

    private inner class Output(val room: Room, val session: SessionKey, val source: MediaSource,
        val scope: CoroutineScope, val control: Control, val precision: CutPrecision,
        private val sameTimelinePrevious: WriteCheckpoint?
    ) {
        private var ordinal = 0L
        private var ledger: SegmentLedger? = null
        private var initialization: ResourceRef? = null
        private val initializationCache = LinkedHashMap<ResourceRef, ByteArray>(
            INITIALIZATION_CACHE_CAPACITY, 0.75f, true
        )
        private var prefetchedInitializations: Map<ResourceRef, ByteArray> = emptyMap()
        private var initIndex = -1
        private var timer: Job? = null
        private var writerFailed = false
        private var writeTimedOut = false
        private var pendingOpenKey: FileKey? = null
        private var bytes = 0L
        private var index = 0
        private val sessionGaps = sameTimelinePrevious?.gaps?.toMutableList() ?: mutableListOf()
        private val platform = room.channel.key.platform.value
        private val sessionStartedNs = System.nanoTime()
        private var firstSegmentLogged = false
        private var gapCount = 0
        var madeProgress = false
            private set
        var checkpoint: WriteCheckpoint? = null
            private set
        @Volatile private var timeBoundary = false

        fun accept() = checkNotNull(ledger).accept()
        fun stage(sequence: Long, result: DownloadResult) = checkNotNull(ledger).stage(sequence, result)
        fun nextReady() = checkNotNull(ledger).nextReady()

        /**
         * Fetch/validate this batch's distinct init references, in order, through the
         * Downloader (which owns permits, hooks, retries and the deadline). Accepted
         * bytes enter the session-local LRU. Nothing is written to the writer here.
         */
        suspend fun prefetchInitializations(driver: SegmentedDriver, batch: List<MediaUnit>) {
            prefetchedInitializations = emptyMap()
            val ready = linkedMapOf<ResourceRef, ByteArray>()
            for (init in batch.mapNotNull { it.initialization }.distinct()) {
                val cached = initializationCache[init]
                if (cached != null) {
                    ready[init] = cached
                    continue
                }
                val bytes = when (val result = downloader.fetch(session, initIndex--, driver, init, detail = "init")) {
                    is DownloadResult.Success -> result.data
                    // A transport failure, including a driver-level PermanentUnit
                    // turned into Failed by the Downloader, stays retryable here.
                    is DownloadResult.Failed -> throw DriverError.Temporary(result.reason)
                    is DownloadResult.CutPoint -> error("Invalid initialization")
                }
                // Downloader has already applied onDownloadResult hooks to Success bytes.
                // Only the validator can turn confirmed protected content into a
                // permanent, non-retryable content rejection.
                val refusal = source.initializationValidator?.rejectionReason(bytes)
                if (refusal != null) throw DriverError.PermanentUnit(refusal)
                cacheInitialization(init, bytes)
                ready[init] = bytes
            }
            prefetchedInitializations = ready
        }

        fun clearPrefetchedInitializations() {
            prefetchedInitializations = emptyMap()
        }

        private fun cacheInitialization(init: ResourceRef, bytes: ByteArray) {
            initializationCache.remove(init)
            initializationCache[init] = bytes
            while (initializationCache.size > INITIALIZATION_CACHE_CAPACITY) {
                val eldest = initializationCache.keys.firstOrNull() ?: break
                initializationCache.remove(eldest)
            }
        }

        val sizeReached get() = checkNotNull(control.limits.value).sizeLimitBytes.let { it > 0 && bytes >= it }

        private suspend fun writeCommand(msg: DataChannelMsg): Long {
            try {
                return withTimeout(tuning.sessionCutTimeout) {
                    channel.send(msg)
                    requireNotNull(msg.ack).await()
                }
            } catch (e: Exception) {
                if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                writerFailed = true
                if (e is TimeoutCancellationException) writeTimedOut = true
                throw WriteFailure(e)
            }
        }

        suspend fun open(next: SegmentLedger? = null) {
            val key = FileKey(session, ordinal++)
            pendingOpenKey = key
            try {
                val effectiveQuality = source.quality?.takeIf(String::isNotBlank) ?: room.settings.quality
                writeCommand(StreamStart(room.id, room.name, Instant.now(), effectiveQuality,
                    key, CompletableDeferred(), source.extension))
            } finally {
                if (!writerFailed) pendingOpenKey = null
            }
            ledger = next ?: SegmentLedger(key)
            timeBoundary = false
            val opened = clock.markNow()
            timer = scope.launch {
                control.limits.filterNotNull().map { it.timeLimit }.distinctUntilChanged().collectLatest { limit ->
                    timeBoundary = false
                    if (limit.isFinite()) {
                        delay((limit - opened.elapsedNow()).coerceAtLeast(kotlin.time.Duration.ZERO))
                        if (precision == CutPrecision.RECONNECT) control.stop(EndReason.TimeLimit)
                        else timeBoundary = true
                    }
                }
            }
            bytes = 0
            index = 0
            initialization = null
        }

        suspend fun prepareUnit(init: ResourceRef?) {
            val changed = index > 0 && !sameInitialization(init, initialization)
            if (sizeReached || (timeBoundary && index > 0) || changed) {
                val reason = when {
                    changed -> EndReason.NewInit
                    sizeReached -> EndReason.SizeLimit
                    else -> EndReason.TimeLimit
                }
                val currentLedger = checkNotNull(ledger)
                val oldKey = currentLedger.file
                val oldBytes = bytes
                val nextKey = FileKey(session, ordinal)
                val next = currentLedger.rotate(nextKey)
                logger.info(
                    "roomId={} platform={} scope=session event=rotate session={} generation={} reason={} oldFileKey={}/{} newFileKey={}/{} oldBytes={} quality={}",
                    room.id, platform, session.generation, session.generation, reason.name,
                    oldKey.session.generation, oldKey.ordinal, nextKey.session.generation, nextKey.ordinal,
                    oldBytes, source.quality?.takeIf(String::isNotBlank) ?: room.settings.quality
                )
                close(reason)
                open(next)
            }
            if (init != null && initialization == null) {
                // Prefetch already fetched and validated these bytes. The batch map
                // keeps an init that was evicted by an oversized same batch in flight;
                // it is not reused by later batches.
                val data = initializationCache[init] ?: prefetchedInitializations[init]
                    ?: error("Missing initialization bytes")
                write(data, null, true)
                initialization = init
            }
        }

        suspend fun write(data: ByteArray, position: MediaPosition?, init: Boolean = false) {
            val current = checkNotNull(ledger)
            if (!init && source.driver is ContinuousDriver) current.accept()
            val sequence = current.nextSequence
            val count = writeCommand(StreamData(room.id, data, index++,
                DownloadMeta("unit/$sequence", 0, false, Instant.now()), current.file, CompletableDeferred(), init))
            if (count <= 0) throw WriteFailure(IllegalStateException("No bytes written"))
            bytes += count
            if (init) current.addInitialization(count)
            else check(current.complete(session, sequence, UnitResult.Written(count, position)))
            if (!init) {
                val wasFirst = !madeProgress
                madeProgress = true
                if (wasFirst && !firstSegmentLogged) {
                    firstSegmentLogged = true
                    logger.info(
                        "roomId={} platform={} scope=session event=first_segment session={} generation={} fileOrdinal={} segmentIndex={} bytes={} elapsedMs={} quality={}",
                        room.id, platform, session.generation, session.generation, current.file.ordinal, index - 1, count,
                        (System.nanoTime() - sessionStartedNs) / 1_000_000, source.quality?.takeIf(String::isNotBlank) ?: room.settings.quality
                    )
                }
                RoomStateRegistry.update(room.id) { lastProgressAtMs = System.currentTimeMillis() }
            }
        }

        suspend fun gap(reason: String) {
            val current = checkNotNull(ledger)
            check(current.complete(session, current.nextSequence, UnitResult.Failed(reason)))
            gapCount++
            val safe = LogSafe.reason(reason)
            if (gapCount == 1) {
                logger.warn(
                    "roomId={} platform={} scope=session event=segment_gap session={} generation={} nextSequence={} reason={} count={}",
                    room.id, platform, session.generation, session.generation, current.nextSequence, safe, gapCount
                )
            } else {
                logger.debug(
                    "roomId={} platform={} scope=session event=segment_gap session={} generation={} nextSequence={} reason={} count={}",
                    room.id, platform, session.generation, session.generation, current.nextSequence, safe, gapCount
                )
            }
            events.publish(SegmentGapDetected(room.id, 1))
        }

        suspend fun close(reason: EndReason) {
            timer?.cancelAndJoin()
            val current = ledger
            if (current != null) {
                ledger = null
                if (writerFailed) {
                    val end = StreamEnd(room.id, EndReason.WriterError, current.file, CompletableDeferred())
                    try {
                        withTimeout(tuning.sessionCutTimeout) {
                            channel.send(end)
                            end.ack!!.await()
                        }
                    } catch (_: Exception) {}
                    return
                }
                current.truncateUncommitted()
                current.freeze(current.file.ordinal, reason.name)
                writeCommand(StreamEnd(room.id, reason, current.file, CompletableDeferred()))
                val receipt = checkNotNull(current.acknowledgeClose(session))
                sessionGaps.addAll(receipt.gaps)
                if (receipt.checkpoint?.position != null) {
                    checkpoint = receipt.checkpoint.copy(gaps = sessionGaps.toList())
                } else if (checkpoint != null && receipt.gaps.isNotEmpty()) {
                    checkpoint = checkpoint!!.copy(gaps = sessionGaps.toList())
                } else if (checkpoint == null && receipt.gaps.isNotEmpty()) {
                    checkpoint = (sameTimelinePrevious ?: receipt.checkpoint)?.copy(gaps = sessionGaps.toList())
                }
                events.publish(CutPointDone(room.id, session.generation, reason))
            } else if (writeTimedOut && pendingOpenKey != null) {
                val key = pendingOpenKey!!
                pendingOpenKey = null
                val end = StreamEnd(room.id, EndReason.WriterError, key, CompletableDeferred())
                try {
                    withTimeout(tuning.sessionCutTimeout) {
                        channel.send(end)
                        end.ack!!.await()
                    }
                } catch (_: Exception) {}
            }
        }
    }
}

class CircleCache(private val capacity: Int) {
    private val set = LinkedHashSet<String>()

    /**
     * Records [url] and reports whether it is new. Repeats are always reported as seen, even when
     * the cache is full — and a genuinely new url evicts only the oldest entry. The previous
     * implementation cleared the whole set when full and returned `true`, so the constantly
     * re-listed init URL was reported as new and re-injected into the middle of the file.
     */
    @Synchronized fun add(url: String): Boolean {
        if (set.contains(url)) return false
        if (set.size >= capacity) {
            set.firstOrNull()?.let { set.remove(it) }
        }
        return set.add(url)
    }
    @Synchronized fun remove(url: String) = set.remove(url)
    @Synchronized fun clear() = set.clear()
}
