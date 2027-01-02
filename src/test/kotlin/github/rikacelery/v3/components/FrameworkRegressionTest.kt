package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.hooks.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class FrameworkRegressionTest {
    @TempDir lateinit var dir: File
    private val id = PlatformId("mock")
    private val key = ChannelKey(id, "mock-room-regression")
    private val episode = EpisodeKey(key, "one")
    private val timeline = TimelineKey(episode, "one")
    private fun pos(n: Int) = MediaPosition(timeline, n.toString())
    private val session = SessionKey(RoomId(1), 1)
    private val tuning = RuntimeTuning(playlistPollInterval = 10.milliseconds,
        sessionStallTimeout = 30.milliseconds, downloaderRetryBackoff = 1.milliseconds,
        paymentRetryInterval = 15.seconds)
    private val config get() = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
    private val bus = EventBus()
    private val events = mutableListOf<Any>()

    init {
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                events.add(event)
                return event
            }
        })
    }

    private open inner class Driver : SegmentedDriver {
        override val positioning: Positioning? = null
        var closed = 0
        override suspend fun close() { closed++ }
        override suspend fun fetch(resource: ResourceRef) = resource.value.encodeToByteArray()
        override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(1)), true)
    }

    private fun unit(n: Int, init: String? = null) =
        MediaUnit(ResourceRef(n.toString()), pos(n), initialization = init?.let(::ResourceRef))

    private fun source(driver: SegmentedDriver) = MediaSource(ResourceRef("entry"), driver,
        SourceCapabilities(true, driver.positioning != null, true), timeline)

    private open inner class Adapter : PlatformAdapter {
        override val id = this@FrameworkRegressionTest.id
        override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
        override val media = MediaSourceResolver { SourceResult.Available(source(Driver())) }
    }

    private suspend fun TestScope.record(
        driver: SegmentedDriver, settings: RoomSettings = RoomSettings(),
        previous: WriteCheckpoint? = null, hook: WriterHook? = null, download: DownloaderHook? = null
    ): SessionResult {
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, listOfNotNull(hook), 0, bus, backgroundScope, StandardTestDispatcher(testScheduler))
        writer.start()
        writer.awaitSubscribed()
        val downloader = DownloaderComponent(bus, tuning, hooks = listOfNotNull(download))
        val sessions = SessionComponent(channel, downloader, bus, tuning, clock = testScheduler.timeSource)
        return try {
            sessions.record(Room(1, ChannelRef(key, "room"), settings), session, source(driver),
                NegotiatedCapabilities(CutPrecision.COMPLETE_UNIT, OutputMode.INDEPENDENT, true),
                previous, SessionComponent.Control()) {}
        } finally {
            writer.stop()
        }
    }

    private fun contents() = events.filterIsInstance<FileReady>().map { it.file.readText() }

    @Test fun `failed second file keeps first checkpoint and emits one fatal without stale end`() = runTest {
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(1), unit(2)), true)
        }
        val hook = object : WriterHook {
            override suspend fun beforeFileOpen(roomId: Long, path: String) = path
            override suspend fun beforeWrite(roomId: Long, data: ByteArray): ByteArray {
                if (data.decodeToString() == "2") throw IOException("disk full")
                return data
            }
            override suspend fun afterFileClosed(roomId: Long, file: File) {}
        }
        val result = record(driver, RoomSettings(sizeLimitBytes = 1), hook = hook)
        assertEquals(EndReason.WriterError, result.reason)
        assertEquals("disk full", result.failure)
        assertTrue(result.retryable)
        assertEquals(pos(1), result.checkpoint?.position)
        assertEquals(listOf("1"), contents())
        assertEquals("disk full", events.filterIsInstance<WriterFatal>().single().error)
        assertEquals(1, driver.closed)
    }

    @Test fun `overlap and gap retain cursor on every read and skip old units`() = runTest {
        val cursors = mutableListOf<MediaPosition?>()
        val driver = object : Driver() {
            override val positioning = object : Positioning {
                override fun compare(a: MediaPosition, b: MediaPosition) = when {
                    a.value.toInt() < b.value.toInt() -> PositionOrder.BEFORE
                    a == b -> PositionOrder.EQUAL
                    else -> PositionOrder.AFTER
                }
                override fun align(previous: MediaPosition, next: MediaWindow) = Alignment.Gap("missing 10")
            }
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                cursors.add(after)
                return if (cursors.size == 1) MediaWindow(listOf(unit(8), unit(9)))
                else MediaWindow(listOf(unit(8), unit(9), unit(11)), true)
            }
        }
        val checkpoint = WriteCheckpoint(FileKey(session, 0), 1, pos(9))
        val result = record(driver, previous = checkpoint)
        assertNull(result.failure)
        assertEquals(listOf<MediaPosition?>(pos(9), pos(9)), cursors)
        assertEquals(listOf("11"), contents())
        assertEquals(1, events.filterIsInstance<DownloadStarted>().size)
    }

    @Test fun `resource fallback deduplicates sliding windows and failed batches stall`() = runTest {
        val driver = object : Driver() {
            var reads = 0
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1), unit(++reads)), reads == 3)
        }
        record(driver)
        assertEquals(listOf("123"), contents())
        val bad = object : Driver() {
            var reads = 0
            override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(++reads)))
            override suspend fun fetch(resource: ResourceRef): ByteArray = throw DriverError.PermanentUnit("gone")
        }
        val result = record(bad)
        assertEquals("No media progress", result.failure)
        assertTrue(result.retryable)
        assertEquals(4, bad.reads)
        assertEquals(4, events.filterIsInstance<SegmentGapDetected>().size)
    }

    @Test fun `init uses hooks retries and metrics once then reuses bytes at size cuts`() = runTest {
        var attempts = 0
        val hooked = mutableListOf<String>()
        var filtered = 0
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow((1..3).map { unit(it, "I") }, true)
            override suspend fun fetch(resource: ResourceRef): ByteArray {
                if (resource.value == "I" && ++attempts == 1) throw DriverError.Temporary("again")
                return super.fetch(resource)
            }
        }
        val hook = object : DownloaderHook {
            override suspend fun beforeDownload(url: String) = url.also { hooked.add(url) }
            override suspend fun onDownloadResult(roomId: Long, result: DownloadResult) = result.also { filtered++ }
        }
        assertNull(source(driver).initializationValidator)
        assertNull(record(driver, RoomSettings(sizeLimitBytes = 2), download = hook).failure)
        assertEquals(2, attempts)
        assertEquals(1, hooked.count { it == "I" })
        assertEquals(4, filtered)
        assertEquals(4, events.filterIsInstance<SegmentDownloaded>().size)
        assertEquals(listOf("I1", "I2", "I3"), contents())
    }

    @Test fun `time starts again at a new init and at a time rotation`() = runTest {
        val driver = object : Driver() {
            var reads = 0
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                val n = ++reads
                return MediaWindow(listOf(unit(n, if (n == 1) "A" else "B")), n == 5)
            }
        }
        record(driver, RoomSettings(timeLimit = 15.milliseconds))
        assertEquals(listOf("A1", "B23", "B45"), contents())
        assertEquals(listOf(EndReason.NewInit, EndReason.TimeLimit, EndReason.StreamEnd),
            events.filterIsInstance<FileReady>().map { it.reason })
    }

    @Test fun `postprocessor channel bypasses lossy bus and subscriptions are independent with reconnect events`() = runTest {
        val files = kotlinx.coroutines.channels.Channel<FileReady>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val processed = mutableListOf<String>()
        val processor = PostProcessorComponent(files, bus, backgroundScope)
        processor.setProcessors(listOf(object : github.rikacelery.v3.postprocessors.Processor() {
            override suspend fun process(input: File, ctx: github.rikacelery.v3.postprocessors.ProcessorCtx): List<File> {
                processed.add(input.name)
                return listOf(input)
            }
        }))
        processor.start()
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any? = if (event is FileReady) null else event
        })
        files.send(FileReady(1, File(dir, "kept.bin"), EndReason.StreamEnd, "room", 0, 1, 1, "q"))
        files.close()
        withTimeout(1.seconds) { processor.close() }
        assertEquals(listOf("kept.bin"), processed)
        val opens = mutableListOf<ChannelKey>()
        val adapter = object : Adapter() {
            override val events = PlatformEventSource { keys ->
                flow {
                    val channel = keys.single()
                    opens.add(channel)
                    emit(BroadcastObservation(channel, LiveState.LIVE, Instant.now()))
                    if (channel != key) throw IOException("lost")
                    awaitCancellation()
                }
            }
        }
        // Keep one channel per batch here to exercise the original per-room reconnect semantics.
        val live = LiveEventSource(PlatformRegistry(listOf(adapter)), backgroundScope, tuning, bus,
            channelsPerSubscription = 1) {}
        val first = Room(1, ChannelRef(key, "one"))
        val second = Room(2, ChannelRef(ChannelKey(id, "b"), "two"))
        live.update(listOf(first))
        runCurrent()
        live.update(listOf(first, second))
        runCurrent()
        advanceTimeBy(1001)
        runCurrent()
        live.update(listOf(first))
        runCurrent()
        assertEquals(1, opens.count { it == key })
        assertEquals(2, opens.count { it == second.channel.key })
        assertTrue(events.filterIsInstance<SubscriptionChanged>().any { !it.connected && it.error == "IOException" })
        live.update(emptyList())
    }


    @Test fun `live end retries transient failures and settings versions only change with settings`() = runTest {
        val versions = mutableListOf<Long>()
        var calls = 0
        val adapter = object : Adapter() {
            override val access = AccessPlanner { request ->
                versions.add(request.settingsVersion)
                when (versions.size) {
                    1 -> AccessDecision.Wait("waiting for grant")
                    4 -> AccessDecision.Denied("no access")
                    else -> AccessDecision.Reuse(GrantRef(episode, null))
                }
            }
            override val media = MediaSourceResolver {
                when (++calls) {
                    1 -> throw java.net.ConnectException("connection refused")
                    2 -> SourceResult.Unavailable("try later")
                    else -> SourceResult.Available(source(Driver()))
                }
            }
        }
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val sessions = SessionComponent(channel, DownloaderComponent(bus, tuning), bus, tuning)
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        val room = Room(1, ChannelRef(key, "mock-room-regression"), armed = true)
        val live = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode)
        scheduler.update(room, live)
        runCurrent()
        for (message in listOf("waiting for grant", "connection refused", "try later", "no access")) {
            assertEquals(message, scheduler.snapshot().single().error)
            advanceTimeBy(15000)
            runCurrent()
        }
        assertEquals(4, versions.size)
        scheduler.update(room, live, reactivate = true)
        withTimeout(5.seconds) {
            while (events.none { it is SessionExit }) delay(5)
        }
        scheduler.update(room, live)
        advanceTimeBy(15001)
        runCurrent()
        assertEquals(6, versions.size)
        assertTrue(versions.all { it == 1L })
        scheduler.update(room.copy(settings = RoomSettings(quality = "other")), live)
        runCurrent()
        withTimeout(5.seconds) { while (versions.size < 7) delay(5) }
        assertEquals(2L, versions.last())
        scheduler.close()
        writer.close()
    }

    @Test fun `expired source immediately resolves again and runtime closes adapter`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var calls = 0
        var closed = 0
        val expired = object : Driver() {
            override suspend fun fetch(resource: ResourceRef): ByteArray = throw DriverError.Expired("grant expired")
        }
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                SourceResult.Available(source(if (++calls == 1) expired else Driver()))
            }
            override suspend fun close() { closed++ }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 0)
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                while (dir.listFiles().orEmpty().none { it.extension == "bin" && !it.name.contains("-init.") }) delay(5)
            }
            runtime.stop()
            assertEquals(2, calls)
            assertEquals(1, expired.closed)
            assertEquals(1, closed)
        } finally { scope.cancel() }
    }

    @Test fun `failed channel resolution exposes a safe actionable reason`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val adapter = object : Adapter() {
            override val channels = ChannelResolver {
                throw IllegalStateException("chaturbate get_edge_hls_url_ajax blocked (HTTP 403) https://cb.example/room?token=SECRET")
            }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        val log = org.slf4j.LoggerFactory.getLogger("RoomComponent") as ch.qos.logback.classic.Logger
        val app = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
        log.addAppender(app)
        try {
            runtime.start()
            val e = assertFailsWith<RequestErrorException> {
                runtime.requests.request<RoomAddedResponse>(AddRoom(id, "blocked-room"))
            }
            assertTrue(e.message.orEmpty().contains("Channel resolution failed: chaturbate get_edge_hls_url_ajax blocked (HTTP 403)"))
            assertFalse(e.message.orEmpty().contains("SECRET"))
            assertFalse(e.message.orEmpty().contains("https://"))
            val failure = app.list.single { it.formattedMessage.contains("event=resolve_failed") }
            val stack = failure.throwableProxy
            assertNotNull(stack, "resolution failure must carry its throwable for stack logging")
            assertTrue(stack.className.contains("IllegalStateException"))
            assertTrue(stack.stackTraceElementProxyArray.any { it.toString().contains("FrameworkRegressionTest") })
            assertTrue(failure.formattedMessage.contains("reason="))
            assertFalse(failure.formattedMessage.contains("SECRET"))
            assertTrue(runtime.requests.request<List<Room>>(GetRooms).isEmpty())
            assertFalse(File(config.configPath).exists())
            runtime.stop()
        } finally {
            log.detachAppender(app); app.stop(); scope.cancel()
        }
    }

    @Test fun `timed out add cannot commit late resolution`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val release = CompletableDeferred<Unit>()
        val resolved = CompletableDeferred<Unit>()
        val adapter = object : Adapter() {
            override val channels = ChannelResolver {
                withContext(NonCancellable) { release.await() }
                resolved.complete(Unit)
                ChannelRef(key, "mock-room-regression")
            }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        try {
            runtime.start()
            assertFailsWith<RequestTimeoutException> {
                runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"), 100)
            }
            release.complete(Unit)
            withTimeout(5.seconds) { resolved.await() }
            delay(50)
            assertTrue(runtime.requests.request<List<Room>>(GetRooms).isEmpty())
            assertFalse(File(config.configPath).exists())
            runtime.stop()
        } finally { scope.cancel() }
    }

    @Test fun `continuous limits reconnect immediately without waiting for preparation backoff`() = runTest {
        for (reason in listOf(EndReason.SizeLimit, EndReason.TimeLimit)) {
            var calls = 0
            var closes = 0
            val adapter = object : Adapter() {
                override val media = MediaSourceResolver {
                    val current = ++calls
                    val driver = object : ContinuousDriver {
                        override suspend fun open() = object : StreamReader {
                            var sent = false
                            override suspend fun read(): ByteArray? {
                                if (sent || current > 1) awaitCancellation()
                                sent = true
                                return byteArrayOf(1)
                            }
                            override suspend fun close() { closes++ }
                        }
                    }
                    SourceResult.Available(MediaSource(ResourceRef("input"), driver, SourceCapabilities()))
                }
            }
            val channel = DataChannel()
            val writer = WriterComponent(channel, dir, minOutputBytes = 0, eventBus = bus,
                parentScope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
            val sessions = SessionComponent(channel, DownloaderComponent(bus, tuning), bus, tuning,
                clock = testScheduler.timeSource)
            val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
            val settings = RoomSettings(
                timeLimit = if (reason == EndReason.TimeLimit) 10.milliseconds else kotlin.time.Duration.INFINITE,
                sizeLimitBytes = if (reason == EndReason.SizeLimit) 1 else 0,
                requirements = RecordingRequirements(setOf(CutPrecision.RECONNECT),
                    allowedOutputs = setOf(OutputMode.RAW_ARCHIVE))
            )
            writer.start()
            scheduler.start()
            scheduler.update(Room(1, ChannelRef(key, "room"), settings, true), null)
            advanceTimeBy(11)
            runCurrent()
            assertEquals(2, calls)
            assertEquals(reason, events.filterIsInstance<SessionExit>().last().reason)
            scheduler.close()
            assertEquals(2, closes)
            writer.close()
        }
    }

    @Test fun `limit changes retain session and manual cut forwards reason`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val exits = kotlinx.coroutines.channels.Channel<SessionExit>(4)
        val firstRead = CompletableDeferred<Unit>()
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                SourceResult.Available(source(object : Driver() {
                    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                        firstRead.complete(Unit)
                        awaitCancellation()
                    }
                }))
            }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is SessionExit) exits.send(event)
                return event
            }
        })
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                firstRead.await()
                runtime.requests.request<OkResponse>(SetRoomSizeLimit(room.roomId, 50))
                runtime.requests.request<OkResponse>(SetRoomTimeLimit(room.roomId, 60.seconds))
                runtime.requests.request<OkResponse>(BreakCmd(room.roomId, EndReason.NewInit))
                assertEquals(EndReason.NewInit, exits.receive().reason)
            }
            runtime.stop()
        } finally { scope.cancel() }
    }

    @Test fun `ActivateRecordingCmd recovers an already-armed Failed room end-to-end`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var calls = 0
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                if (++calls == 1) throw IllegalStateException("fatal prep")
                SourceResult.Available(source(Driver()))
            }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 0)
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                while (runtime.scheduler.snapshot().single().state != SchedulerState.Failed) delay(5)
            }
            assertEquals("fatal prep", runtime.scheduler.snapshot().single().error)
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                while (dir.listFiles().orEmpty().none { it.extension == "bin" && !it.name.contains("-init.") }) delay(5)
            }
            assertEquals(2, calls)
            runtime.stop()
        } finally { scope.cancel() }
    }

    @Test fun `multiple changes while stopping close old session once and apply final intent`() = runTest {
        val started = CompletableDeferred<Unit>()
        val releaseClose = CompletableDeferred<Unit>()
        val resolvedQualities = mutableListOf<String>()
        val exits = mutableListOf<SessionExit>()
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is SessionExit) exits.add(event)
                return event
            }
        })
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver { request ->
                resolvedQualities.add(request.quality)
                if (resolvedQualities.size == 1) {
                    SourceResult.Available(source(object : Driver() {
                        override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                        override suspend fun close() {
                            releaseClose.await()
                        }
                    }))
                } else {
                    SourceResult.Available(source(Driver()))
                }
            }
        }
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val sessions = SessionComponent(channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource)
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        val base = Room(1, ChannelRef(key, "room"), RoomSettings(quality = "q1"), armed = true)
        val obs = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode)
        scheduler.update(base, obs)
        runCurrent()
        assertEquals(SchedulerState.Recording, scheduler.snapshot().single().state)
        started.await()
        scheduler.update(base.copy(armed = false), obs)
        scheduler.update(base.copy(armed = true), obs)
        scheduler.update(base.copy(armed = true, settings = RoomSettings(quality = "q2")), obs)
        runCurrent()
        assertEquals(SchedulerState.Stopping, scheduler.snapshot().single().state)
        releaseClose.complete(Unit)
        runCurrent()
        assertEquals(2, exits.size, "exits=$exits")
        assertEquals(listOf("q1", "q2"), resolvedQualities)
        assertEquals(EndReason.UserStop, exits.first().reason)
        scheduler.close()
        writer.close()
    }

    @Test fun `write ack timeout releases writer ownership for next session`() = runTest {
        val shortTuning = tuning.copy(sessionCutTimeout = 30.milliseconds)
        val blockFirst = CompletableDeferred<Unit>()
        var attempts = 0
        val hook = object : WriterHook {
            override suspend fun beforeFileOpen(roomId: Long, path: String) = path
            override suspend fun beforeWrite(roomId: Long, data: ByteArray): ByteArray {
                if (++attempts == 1) blockFirst.await()
                return data
            }
            override suspend fun afterFileClosed(roomId: Long, file: File) {}
        }
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, listOf(hook), 0, bus, backgroundScope,
            StandardTestDispatcher(testScheduler))
        writer.start()
        writer.awaitSubscribed()
        val sessions = SessionComponent(channel, DownloaderComponent(bus, shortTuning), bus, shortTuning,
            clock = testScheduler.timeSource)
        try {
            val driver = object : Driver() {
                override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(1)), true)
            }
            val first = async {
                sessions.record(Room(1, ChannelRef(key, "room")), SessionKey(RoomId(1), 1), source(driver),
                    NegotiatedCapabilities(CutPrecision.COMPLETE_UNIT, OutputMode.INDEPENDENT, false),
                    null, SessionComponent.Control()) {}
            }
            advanceTimeBy(50)
            runCurrent()
            blockFirst.complete(Unit)
            val firstResult = first.await()
            assertEquals(EndReason.WriterError, firstResult.reason)
            runCurrent()
            val second = sessions.record(Room(1, ChannelRef(key, "room")), SessionKey(RoomId(1), 2), source(driver),
                NegotiatedCapabilities(CutPrecision.COMPLETE_UNIT, OutputMode.INDEPENDENT, false),
                null, SessionComponent.Control()) {}
            assertNull(second.failure)
            assertEquals(listOf("1", "1"), contents())
        } finally {
            blockFirst.complete(Unit)
            writer.stop()
        }
    }

    @Test fun `close failure emits WriterError and WriterFatal while preserving prior checkpoint`() = runTest {
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(1), unit(2)), true)
        }
        var closed = 0
        val hook = object : WriterHook {
            override suspend fun beforeFileOpen(roomId: Long, path: String) = path
            override suspend fun beforeWrite(roomId: Long, data: ByteArray) = data
            override suspend fun afterFileClosed(roomId: Long, file: File) {
                if (++closed == 2) throw IOException("rename hook failed")
            }
        }
        val result = record(driver, RoomSettings(sizeLimitBytes = 1), hook = hook)
        assertEquals(EndReason.WriterError, result.reason)
        assertEquals("rename hook failed", result.failure)
        assertEquals(pos(1), result.checkpoint?.position)
        assertTrue(events.filterIsInstance<WriterFatal>().any { it.error == "rename hook failed" })
    }

    @Test fun `persistent DriverError Expired refreshes once then backs off`() = runTest {
        var calls = 0
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                calls++
                SourceResult.Available(source(object : Driver() {
                    override suspend fun fetch(resource: ResourceRef): ByteArray = throw DriverError.Expired("still expired")
                }))
            }
        }
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val sessions = SessionComponent(channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource)
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        val room = Room(1, ChannelRef(key, "room"), armed = true)
        scheduler.update(room, BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode))
        runCurrent()
        assertEquals(2, calls)
        assertEquals(SchedulerState.Failed, scheduler.snapshot().single().state)
        assertEquals("still expired", scheduler.snapshot().single().error)
        advanceTimeBy(14999)
        runCurrent()
        assertEquals(2, calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, calls)
        scheduler.close()
        writer.close()
    }

    @Test
    fun `writer error retries while room remains live and succeeds after space recovers`() = runTest {
        val retryTuning = tuning.copy(preconfigRetryInterval = 100.milliseconds)
        var opens = 0
        var firstOpen = true
        val hook = object : WriterHook {
            override suspend fun beforeFileOpen(roomId: Long, path: String): String {
                opens++
                return path
            }
            override suspend fun beforeWrite(roomId: Long, data: ByteArray): ByteArray {
                if (firstOpen) {
                    firstOpen = false
                    throw IOException("No space left on device")
                }
                return data
            }
            override suspend fun afterFileClosed(roomId: Long, file: File) {}
        }
        val channel = DataChannel()
        val writer = WriterComponent(
            channel, dir, listOf(hook), 0, bus, backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        val sessions = SessionComponent(
            channel, DownloaderComponent(bus, retryTuning), bus, retryTuning,
            clock = testScheduler.timeSource
        )
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(Adapter())), sessions, retryTuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        try {
            val room = Room(1, ChannelRef(key, "room"), armed = true)
            scheduler.update(room, BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode))
            runCurrent()
            val failed = scheduler.snapshot().single()
            assertEquals(SchedulerState.Failed, failed.state)
            assertTrue(failed.error.orEmpty().contains("No space left on device"), failed.error)
            assertEquals(1, opens)

            advanceTimeBy(99)
            runCurrent()
            assertEquals(1, opens, "must wait for the retry interval")

            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, opens, "an armed live room must retry its writer failure")
            assertEquals(1, events.filterIsInstance<WriterFatal>().size)
            assertTrue(events.filterIsInstance<FileReady>().any { !it.file.name.contains("-init.") })

            scheduler.update(
                room,
                BroadcastObservation(key, LiveState.OFFLINE, Instant.now(), episode = null, accessKind = null)
            )
            runCurrent()
            val opensAfterOffline = opens
            advanceTimeBy(500)
            runCurrent()
            assertEquals(opensAfterOffline, opens, "an offline room must stop retrying")
        } finally {
            scheduler.close()
            writer.close()
        }
    }

    @Test fun `out of order downloads commit in order and retain gaps across rotations`() = runTest {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        val gate3 = CompletableDeferred<Unit>()
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1), unit(2), unit(3)), true)
            override suspend fun fetch(resource: ResourceRef): ByteArray = when (resource.value) {
                "1" -> { gate1.await(); "1".encodeToByteArray() }
                "2" -> { gate2.await(); throw DriverError.PermanentUnit("missing 2") }
                "3" -> { gate3.await(); "3".encodeToByteArray() }
                else -> super.fetch(resource)
            }
        }
        val task = async { record(driver, RoomSettings(sizeLimitBytes = 1)) }
        runCurrent()
        gate3.complete(Unit)
        runCurrent()
        assertTrue(contents().isEmpty())
        gate2.complete(Unit)
        runCurrent()
        assertTrue(contents().isEmpty())
        gate1.complete(Unit)
        val result = task.await()
        assertNull(result.failure)
        assertEquals(listOf("1", "3"), contents())
        assertEquals(pos(3), result.checkpoint?.position)
        assertEquals(listOf(MediaGap(1, "missing 2")), result.checkpoint?.gaps)
    }

    @Test fun `hot updating size and time limits rotates without re-resolving media`() = runTest {
        var resolves = 0
        var reads = 0
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                resolves++
                SourceResult.Available(source(object : Driver() {
                    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                        val n = ++reads
                        return MediaWindow(listOf(unit(n)), n == 6)
                    }
                }))
            }
        }
        val channel = DataChannel()
        val writer = WriterComponent(channel, dir, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val sessions = SessionComponent(channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource)
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        val room = Room(1, ChannelRef(key, "room"), RoomSettings(sizeLimitBytes = 0, timeLimit = kotlin.time.Duration.INFINITE), armed = true)
        val obs = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode)
        scheduler.update(room, obs)
        runCurrent()
        scheduler.update(room.copy(settings = room.settings.copy(sizeLimitBytes = 1)), obs)
        runCurrent()
        advanceTimeBy(15)
        runCurrent()
        scheduler.update(room.copy(settings = room.settings.copy(sizeLimitBytes = 100, timeLimit = 10.milliseconds)), obs)
        runCurrent()
        advanceTimeBy(40)
        runCurrent()
        assertEquals(1, resolves)
        val reasons = events.filterIsInstance<FileReady>().map { it.reason }
        assertTrue(EndReason.SizeLimit in reasons, "expected SizeLimit in $reasons")
        assertTrue(EndReason.TimeLimit in reasons, "expected TimeLimit in $reasons")
        scheduler.close()
        writer.close()
    }

    @Test fun `cancelled prepare releases driver and runtime stop finishes cleanup before adapter close`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val allowReturn = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val driver = object : Driver() {
            override suspend fun close() {
                order.add("driver-close")
            }
        }
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver {
                entered.complete(Unit)
                withContext(NonCancellable) { allowReturn.await() }
                SourceResult.Available(source(driver))
            }
            override suspend fun close() {
                order.add("adapter-close")
            }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 0)
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) { entered.await() }
            val stopping = async { runtime.stop() }
            delay(50)
            allowReturn.complete(Unit)
            withTimeout(5.seconds) { stopping.await() }
            assertEquals(listOf("driver-close", "adapter-close"), order)
        } finally {
            allowReturn.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun `runtime stop closes writer channel and finishes in-flight postprocessing`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val processed = java.util.Collections.synchronizedList(mutableListOf<String>())
        val adapter = object : Adapter() {
            override val media = MediaSourceResolver { SourceResult.Available(source(Driver())) }
        }
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 0)
        runtime.processors.setProcessors(listOf(object : github.rikacelery.v3.postprocessors.Processor() {
            override suspend fun process(input: File, ctx: github.rikacelery.v3.postprocessors.ProcessorCtx): List<File> {
                delay(50)
                processed.add(input.readText())
                return listOf(input)
            }
        }))
        try {
            runtime.start()
            val room = runtime.requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room.roomId))
            withTimeout(5.seconds) {
                while (dir.listFiles().orEmpty().none { it.extension == "bin" && !it.name.contains("-init.") }) delay(5)
            }
            runtime.stop()
            assertEquals(listOf("1"), processed)
        } finally {
            scope.cancel()
        }
    }

    @Test fun `AddRoom timeout during persistence leaves no ghost room or file`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val enteredSave = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val savedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val configFile = File(config.configPath)
        val pausingConfig = object : ConfigComponent(configFile) {
            override suspend fun save(catalog: RoomCatalog) {
                if (savedOnce.compareAndSet(false, true)) {
                    enteredSave.complete(Unit)
                    withContext(NonCancellable) { releaseSave.await() }
                }
                super.save(catalog)
            }
        }
        val adapter = object : Adapter() {
            override val channels = ChannelResolver { ChannelRef(key, "mock-room-regression") }
        }
        val registry = PlatformRegistry(listOf(adapter))
        val data = DataChannel()
        val downloader = DownloaderComponent(bus, tuning)
        val sessions = SessionComponent(data, downloader, bus, tuning)
        val scheduler = SchedulerComponent(registry, sessions, tuning, bus, scope)
        val requests = RequestBus(bus, scope)
        val rooms = RoomComponent(registry, pausingConfig, scheduler, tuning, bus, scope)
        try {
            assertTrue(requests.awaitSubscribed())
            scheduler.start()
            rooms.start()
            rooms.awaitInitialized()
            assertTrue(scheduler.awaitSubscribed())
            assertTrue(rooms.awaitSubscribed())
            assertFailsWith<RequestTimeoutException> {
                requests.request<RoomAddedResponse>(AddRoom(id, "mock-room-regression"), 100)
            }
            withTimeout(5.seconds) { enteredSave.await() }
            releaseSave.complete(Unit)
            delay(100)
            assertTrue(requests.request<List<Room>>(GetRooms).isEmpty())
            assertFalse(configFile.exists())
            rooms.close()
            scheduler.close()
        } finally {
            releaseSave.complete(Unit)
            rooms.stop()
            scheduler.stop()
            data.close()
            scope.cancel()
        }
    }

    @Test fun `old timeline checkpoint does not leak on failure and empty ended resume exits cleanly`() = runTest {
        val otherTimeline = TimelineKey(EpisodeKey(key, "old-episode"), "one")
        val oldCheckpoint = WriteCheckpoint(FileKey(session, 0), 10, MediaPosition(otherTimeline, "5"))
        val failing = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?): MediaWindow = throw DriverError.Temporary("boom")
        }
        val failedResult = record(failing, previous = oldCheckpoint)
        assertNull(failedResult.checkpoint)

        val emptyEnded = object : Driver() {
            override val positioning = object : Positioning {
                override fun compare(a: MediaPosition, b: MediaPosition) = PositionOrder.EQUAL
                override fun align(previous: MediaPosition, next: MediaWindow) = Alignment.Unknown
            }
            override suspend fun readWindow(after: MediaPosition?) = MediaWindow(emptyList(), ended = true)
        }
        val sameCheckpoint = WriteCheckpoint(FileKey(session, 0), 10, pos(5))
        val endedResult = record(emptyEnded, previous = sameCheckpoint)
        assertNull(endedResult.failure)
        assertEquals(pos(5), endedResult.checkpoint?.position)
    }
}
