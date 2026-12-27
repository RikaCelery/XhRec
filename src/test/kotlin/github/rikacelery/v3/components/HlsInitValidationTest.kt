package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.hooks.*
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import github.rikacelery.v3.platforms.hls.fmp4InitSegment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.Collections
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class HlsInitValidationTest {
    @TempDir lateinit var dir: File
    private val id = PlatformId("mock-init")
    private val key = ChannelKey(id, "mock-room-init")
    private val episode = EpisodeKey(key, "one")
    private val timeline = TimelineKey(episode, "one")
    private val session = SessionKey(RoomId(1), 1)
    private val tuning = RuntimeTuning(
        playlistPollInterval = 10.milliseconds,
        playlistFetchTimeout = 5.seconds,
        sessionStallTimeout = 1.seconds,
        downloaderDeadline = 5.seconds,
        downloaderRetryBackoff = 1.milliseconds,
    )
    private val bus = EventBus()
    private val events = Collections.synchronizedList(mutableListOf<Any>())
    private val messages = Collections.synchronizedList(mutableListOf<DataChannelMsg>())
    private val drmValidator = InitializationValidator { HlsEncryptionGuard.initRejectionReason(it) }

    init {
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                events.add(event)
                return event
            }
        })
    }

    private fun pos(n: Int) = MediaPosition(timeline, n.toString())

    private fun unit(n: Int, init: String? = null) =
        MediaUnit(ResourceRef("m$n"), pos(n), n.toString(), initialization = init?.let(::ResourceRef))

    private open inner class Driver : SegmentedDriver {
        override val positioning: Positioning? = null
        val fetches = Collections.synchronizedList(mutableListOf<String>())
        var closed = 0
        override suspend fun close() { closed++ }
        override suspend fun fetch(resource: ResourceRef): ByteArray {
            fetches.add(resource.value)
            return load(resource)
        }
        open suspend fun load(resource: ResourceRef): ByteArray = resource.value.encodeToByteArray()
        override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(unit(1, "I")), true)
    }

    private fun attachCapture(channel: DataChannel) {
        channel.installHook(object : DataHook {
            override suspend fun intercept(msg: DataChannelMsg): DataChannelMsg {
                messages.add(msg)
                return msg
            }
        })
    }

    private suspend fun TestScope.record(
        driver: SegmentedDriver,
        validator: InitializationValidator? = null,
        settings: RoomSettings = RoomSettings(),
        tuning: RuntimeTuning = this@HlsInitValidationTest.tuning,
        download: List<DownloaderHook> = emptyList(),
        writer: List<WriterHook> = emptyList(),
        batchSize: Int = 8,
        session: SessionKey = this@HlsInitValidationTest.session,
        previous: WriteCheckpoint? = null,
    ): SessionResult {
        val channel = DataChannel()
        attachCapture(channel)
        val writerComponent = WriterComponent(
            channel, dir, writer, 0, bus, backgroundScope, StandardTestDispatcher(testScheduler)
        )
        writerComponent.start()
        writerComponent.awaitSubscribed()
        val downloader = DownloaderComponent(bus, tuning, hooks = download)
        val sessions = SessionComponent(
            channel, downloader, bus, tuning, batchSize = batchSize, clock = testScheduler.timeSource
        )
        return try {
            sessions.record(
                Room(1, ChannelRef(key, "room"), settings),
                session,
                MediaSource(
                    ResourceRef("entry"), driver, SourceCapabilities(true, driver.positioning != null, true),
                    timeline, "mp4", validator
                ),
                NegotiatedCapabilities(CutPrecision.COMPLETE_UNIT, OutputMode.INDEPENDENT, true),
                previous, SessionComponent.Control()
            ) {}
        } finally {
            writerComponent.stop()
        }
    }

    private fun fileBytes() = events.filterIsInstance<FileReady>().map { it.file.readBytes() }
    private fun contents() = events.filterIsInstance<FileReady>().map { it.file.readText() }
    private fun noFilesInDir() = dir.listFiles().orEmpty().none { it.isFile }

    @Test
    fun `confirmed encrypted init is a permanent content failure with zero media requests and bytes`() = runTest {
        for ((payload, entry) in listOf(
            fmp4InitSegment("encv", "mp4a") to "encv",
            fmp4InitSegment("avc1", "enca") to "enca"
        )) {
            events.clear()
            messages.clear()
            var validations = 0
            val validator = InitializationValidator {
                validations++
                HlsEncryptionGuard.initRejectionReason(it)
            }
            val driver = object : Driver() {
                override suspend fun readWindow(after: MediaPosition?) =
                    MediaWindow(listOf(unit(1, "I"), unit(2, "I")), ended = true)
                override suspend fun load(resource: ResourceRef): ByteArray =
                    if (resource.value == "I") payload else super.load(resource)
            }
            val result = record(driver, validator)
            val failure = assertNotNull(result.failure)
            assertTrue(failure.contains(HlsEncryptionGuard.DRM_MESSAGE), failure)
            assertTrue(failure.contains(entry), failure)
            assertFalse(result.retryable)
            assertFalse(result.refreshSource)
            assertFalse(result.madeProgress)
            assertEquals(listOf("I"), driver.fetches)
            assertEquals(1, driver.closed)
            assertEquals(1, validations)
            val stream = messages.toList()
            assertIs<StreamStart>(stream.first())
            assertIs<StreamEnd>(stream.last())
            assertTrue(stream.none { it is StreamData }, "no init or media bytes may be sent before a successful commit")
            assertTrue(events.filterIsInstance<FileReady>().isEmpty())
            assertTrue(noFilesInDir())
        }
    }

    @Test
    fun `persistent temporary init failure exhausts downloader retries and stays retryable`() = runTest {
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") throw DriverError.Temporary("init temporary") else super.load(resource)
        }
        val result = record(driver, drmValidator)
        assertEquals("init temporary", result.failure)
        assertTrue(result.retryable)
        assertFalse(result.refreshSource)
        assertFalse(result.madeProgress)
        assertEquals(listOf("I", "I", "I"), driver.fetches)
        assertTrue(events.filterIsInstance<SegmentDownloaded>().isEmpty())
        assertTrue(messages.none { it is StreamData })
        assertTrue(noFilesInDir())
    }

    @Test
    fun `driver permanent transport error on init becomes a retryable session failure`() = runTest {
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") throw DriverError.PermanentUnit("segment HTTP 404") else super.load(resource)
        }
        val result = record(driver, drmValidator)
        assertEquals("segment HTTP 404", result.failure)
        assertTrue(result.retryable, "only the content validator may create a permanent init rejection")
        assertFalse(result.refreshSource)
        assertFalse(result.madeProgress)
        assertEquals(listOf("I"), driver.fetches)
        assertTrue(messages.none { it is StreamData })
    }

    @Test
    fun `empty init body is a retryable downloader failure and is not validated or cached`() = runTest {
        var validations = 0
        val validator = InitializationValidator {
            validations++
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") ByteArray(0) else super.load(resource)
        }
        val result = record(driver, validator)
        assertEquals("Empty media unit", result.failure)
        assertTrue(result.retryable)
        assertFalse(result.refreshSource)
        assertEquals(listOf("I"), driver.fetches)
        assertEquals(0, validations)
        assertTrue(messages.none { it is StreamData })
    }

    @Test
    fun `expired init fetch propagates refreshSource without permanent content rejection`() = runTest {
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") throw DriverError.Expired("grant expired") else super.load(resource)
        }
        val result = record(driver, drmValidator)
        assertEquals("grant expired", result.failure)
        assertFalse(result.retryable)
        assertTrue(result.refreshSource)
        assertEquals(listOf("I"), driver.fetches)
        assertTrue(messages.none { it is StreamData })
    }

    @Test
    fun `hung init is bounded by downloaderDeadline and becomes a retryable failure`() = runTest {
        val shortDeadline = tuning.copy(downloaderDeadline = 50.milliseconds, playlistFetchTimeout = 5.seconds)
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray {
                if (resource.value == "I") {
                    delay(10.seconds)
                    return "late".encodeToByteArray()
                }
                return super.load(resource)
            }
        }
        val started = testScheduler.currentTime
        val result = record(driver, drmValidator, tuning = shortDeadline)
        val elapsed = testScheduler.currentTime - started
        assertNotNull(result.failure)
        assertTrue(result.retryable, "downloaderDeadline must be a retryable failure, got ${result.failure}")
        assertFalse(result.refreshSource)
        assertFalse(result.madeProgress)
        assertTrue(elapsed >= 50, "init was not bounded by downloaderDeadline: elapsed=$elapsed")
        assertTrue(elapsed < 5_000, "playlistFetchTimeout / session budget handled the init instead: elapsed=$elapsed")
        assertEquals(listOf("I"), driver.fetches)
        assertTrue(messages.none { it is StreamData })
    }

    @Test
    fun `cancellation while prefetching init propagates and closes resources`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray {
                if (resource.value == "I") {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                return super.load(resource)
            }
        }
        val job = async { record(driver, drmValidator) }
        entered.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf("I"), driver.fetches)
        assertEquals(1, driver.closed)
        assertTrue(messages.none { it is StreamData })
        assertTrue(noFilesInDir())
    }

    @Test
    fun `onDownloadResult init failure is retryable and never invokes validator or cache`() = runTest {
        val plain = fmp4InitSegment("avc1", "mp4a")
        var validations = 0
        val validator = InitializationValidator {
            validations++
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val before = mutableListOf<String>()
        val after = mutableListOf<DownloadResult>()
        val hook = object : DownloaderHook {
            override suspend fun beforeDownload(url: String) = url.also { before.add(it) }
            override suspend fun onDownloadResult(roomId: Long, result: DownloadResult): DownloadResult {
                after.add(result)
                return DownloadResult.Failed(0, "I", "hook rejected init")
            }
        }
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") plain else super.load(resource)
        }
        val result = record(driver, validator, download = listOf(hook))
        assertEquals("hook rejected init", result.failure)
        assertTrue(result.retryable)
        assertFalse(result.refreshSource)
        assertEquals(listOf("I"), driver.fetches)
        assertEquals(listOf("I"), before)
        assertEquals(1, after.size)
        assertEquals(0, validations)
        assertTrue(messages.none { it is StreamData })
    }

    @Test
    fun `validator inspects the final Success bytes rewritten by onDownloadResult`() = runTest {
        val plain = fmp4InitSegment("avc1", "mp4a")
        val encrypted = fmp4InitSegment("encv", "mp4a")
        val validated = mutableListOf<ByteArray>()
        val validator = InitializationValidator {
            validated.add(it.copyOf())
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val hook = object : DownloaderHook {
            override suspend fun beforeDownload(url: String) = url
            override suspend fun onDownloadResult(roomId: Long, result: DownloadResult): DownloadResult {
                if (result is DownloadResult.Success && result.data.contentEquals(plain)) {
                    return DownloadResult.Success(encrypted, result.meta)
                }
                return result
            }
        }
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") plain else super.load(resource)
        }
        val result = record(driver, validator, download = listOf(hook))
        val failure = assertNotNull(result.failure)
        assertTrue(failure.contains(HlsEncryptionGuard.DRM_MESSAGE), failure)
        assertTrue(failure.contains("encv"), failure)
        assertFalse(result.retryable)
        assertFalse(result.refreshSource)
        assertEquals(listOf("I"), driver.fetches)
        assertEquals(1, validated.size)
        assertContentEquals(encrypted, validated.single())
        assertTrue(messages.none { it is StreamData })
        assertTrue(noFilesInDir())
    }

    @Test
    fun `validated init is fetched retried and hooked once then reused for every size limited file`() = runTest {
        val plain = fmp4InitSegment("avc1", "mp4a")
        var attempts = 0
        var validations = 0
        val before = mutableListOf<String>()
        val after = mutableListOf<DownloadResult>()
        val validated = mutableListOf<ByteArray>()
        val validator = InitializationValidator {
            validations++
            validated.add(it.copyOf())
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow((1..3).map { unit(it, "I") }, ended = true)
            override suspend fun load(resource: ResourceRef): ByteArray {
                if (resource.value == "I") {
                    if (++attempts == 1) throw DriverError.Temporary("again")
                    return plain
                }
                return super.load(resource)
            }
        }
        val hook = object : DownloaderHook {
            override suspend fun beforeDownload(url: String) = url.also { before.add(it) }
            override suspend fun onDownloadResult(roomId: Long, result: DownloadResult): DownloadResult =
                result.also { after.add(it) }
        }
        val result = record(driver, validator, RoomSettings(sizeLimitBytes = 2), download = listOf(hook))
        assertNull(result.failure)
        assertEquals(2, attempts)
        assertEquals(1, before.count { it == "I" })
        assertEquals(4, before.size)
        assertEquals(4, after.size)
        assertEquals(1, validations)
        assertContentEquals(plain, validated.single())
        assertEquals(4, events.filterIsInstance<SegmentDownloaded>().size)
        assertEquals(4, events.filterIsInstance<DownloadStarted>().size)
        val expected = (1..3).map { plain + "m$it".encodeToByteArray() }
        assertEquals(3, fileBytes().size)
        expected.zip(fileBytes()).forEach { (want, got) -> assertContentEquals(want, got) }
        assertEquals(
            listOf(EndReason.SizeLimit, EndReason.SizeLimit, EndReason.StreamEnd),
            events.filterIsInstance<FileReady>().map { it.reason }
        )
    }

    @Test
    fun `accepted init is not written when no media unit commits`() = runTest {
        val plain = fmp4InitSegment("avc1", "mp4a")
        var validations = 0
        val validator = InitializationValidator {
            validations++
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1, "I")), ended = true)
            override suspend fun load(resource: ResourceRef): ByteArray = when (resource.value) {
                "I" -> plain
                "m1" -> throw DriverError.PermanentUnit("gone")
                else -> super.load(resource)
            }
        }
        val result = record(driver, validator)
        assertNull(result.failure)
        assertEquals(listOf("I", "m1"), driver.fetches)
        assertEquals(1, validations)
        assertEquals(1, events.filterIsInstance<SegmentGapDetected>().size)
        val stream = messages.toList()
        assertIs<StreamStart>(stream.first(), "output.open() still sends StreamStart before prefetch")
        assertIs<StreamEnd>(stream.last(), "the empty opened file is closed through the existing lifecycle")
        assertTrue(stream.none { it is StreamData }, "prefetched init must not be sent as StreamData without a committed media unit")
        assertTrue(events.filterIsInstance<FileReady>().isEmpty())
        assertTrue(noFilesInDir())
    }

    @Test
    fun `encrypted init in a later batch rejects only that batch and keeps the earlier file`() = runTest {
        val plain = fmp4InitSegment("avc1", "mp4a")
        val encrypted = fmp4InitSegment("encv", "mp4a")
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1, "A"), unit(2, "B")), ended = true)
            override suspend fun load(resource: ResourceRef): ByteArray = when (resource.value) {
                "A" -> plain
                "B" -> encrypted
                else -> super.load(resource)
            }
        }
        val result = record(driver, drmValidator, batchSize = 1)
        val failure = assertNotNull(result.failure)
        assertTrue(failure.contains(HlsEncryptionGuard.DRM_MESSAGE), failure)
        assertTrue(failure.contains("encv"), failure)
        assertFalse(result.retryable)
        assertFalse(result.refreshSource)
        assertTrue(result.madeProgress)
        assertEquals(listOf("A", "m1", "B"), driver.fetches)
        val expected = plain + "m1".encodeToByteArray()
        val files = fileBytes()
        assertEquals(1, files.size)
        assertContentEquals(expected, files.single())
        val file = events.filterIsInstance<FileReady>().single()
        assertEquals(EndReason.StreamEnd, file.reason)
        val data = messages.filterIsInstance<StreamData>()
        assertEquals(listOf(true, false), data.map { it.initialization })
        assertTrue(data.none { it.initialization && it.data.contentEquals(encrypted) }, "rejected init B must not be written")
        assertTrue(data.none { !it.initialization && it.data.contentEquals("m2".encodeToByteArray()) }, "batch 2 media must not be fetched or written")
    }

    @Test
    fun `session LRU keeps sixteen inits and refetches revalidates the evicted oldest`() = runTest {
        var reads = 0
        var validations = 0
        val validator = InitializationValidator {
            validations++
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                reads++
                return if (reads == 1) MediaWindow((1..17).map { unit(it, "I$it") })
                else MediaWindow(listOf(unit(18, "I1")), ended = true)
            }
        }
        val result = record(driver, validator)
        assertNull(result.failure)
        assertEquals(listOf("I1", "I1"), driver.fetches.filter { it == "I1" })
        for (i in 2..17) assertEquals(1, driver.fetches.count { it == "I$i" }, "I$i should have been fetched once")
        assertEquals(18, validations, "the evicted I1 must be validated again after its refetch")
        assertEquals((1..17).map { "I${it}m$it" } + "I1m18", contents())
    }

    @Test
    fun `validated init cache is not shared between session outputs`() = runTest {
        var validations = 0
        val validator = InitializationValidator {
            validations++
            HlsEncryptionGuard.initRejectionReason(it)
        }
        val first = object : Driver() {}
        val second = object : Driver() {}
        assertNull(record(first, validator, session = SessionKey(RoomId(1), 1)).failure)
        assertNull(record(second, validator, session = SessionKey(RoomId(1), 2)).failure)
        assertEquals(listOf("I", "m1"), first.fetches)
        assertEquals(listOf("I", "m1"), second.fetches)
        assertEquals(2, validations)
        assertEquals(listOf("Im1", "Im1"), contents())
    }

    @Test
    fun `changing init rotates files and writes each file's own init before its media`() = runTest {
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1, "A"), unit(2, "B"), unit(3, "B")), ended = true)
        }
        val result = record(driver, drmValidator)
        assertNull(result.failure)
        assertEquals(listOf("A", "B", "m1", "m2", "m3"), driver.fetches)
        assertEquals(listOf("Am1", "Bm2m3"), contents())
        assertEquals(
            listOf(EndReason.NewInit, EndReason.StreamEnd),
            events.filterIsInstance<FileReady>().map { it.reason }
        )
        val data = messages.filterIsInstance<StreamData>()
        assertEquals(listOf(true, false, true, false, false), data.map { it.initialization })
        assertEquals(listOf("A", "m1", "B", "m2", "m3"), data.map { it.data.decodeToString() })
        assertEquals(2, messages.count { it is StreamStart })
        assertEquals(2, messages.count { it is StreamEnd })
    }

    @Test
    fun `CDN mirror and signed-query changes for the same init path do not rotate files`() = runTest {
        val first = "https://media-hls.doppiocdn.org/b-hls/room/init_abc.mp4?token=old"
        val second = "https://media-hls.doppiocdn.net/b-hls/room/init_abc.mp4?token=new"
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?) =
                MediaWindow(listOf(unit(1, first), unit(2, second)), ended = true)
        }
        val result = record(driver, drmValidator)
        assertNull(result.failure)
        assertEquals(listOf(first + "m1m2"), contents())
        assertEquals(listOf(EndReason.StreamEnd), events.filterIsInstance<FileReady>().map { it.reason })
        val data = messages.filterIsInstance<StreamData>()
        assertEquals(listOf(true, false, false), data.map { it.initialization })
        assertEquals(1, messages.count { it is StreamStart })
        assertEquals(1, messages.count { it is StreamEnd })
    }

    @Test
    fun `a restarted live sequence behind the old checkpoint restarts after the stall grace period`() = runTest {
        val previousPosition = MediaPosition(timeline, "200")
        val previous = WriteCheckpoint(FileKey(session, 0), 1, previousPosition)
        var reads = 0
        val driver = object : Driver() {
            override val positioning = github.rikacelery.v3.platforms.xhamsterlive.XHamsterLivePositioning
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                reads++
                // The origin restarted numbering at 107..109 while the persisted checkpoint says 200.
                return MediaWindow(listOf(107, 108, 109).map { unit(it, "I") }, ended = reads >= 5)
            }
        }
        val result = record(
            driver,
            tuning = tuning.copy(sessionStallTimeout = 30.milliseconds, playlistPollInterval = 10.milliseconds),
            previous = previous
        )
        assertNull(result.failure)
        assertEquals(listOf("Im107m108m109"), contents())
        assertEquals(listOf(EndReason.StreamEnd), events.filterIsInstance<FileReady>().map { it.reason })
        assertEquals(1, messages.count { it is StreamStart })
        assertEquals(listOf(true, false, false, false), messages.filterIsInstance<StreamData>().map { it.initialization })
    }

    @Test
    fun `permanent playlist failure after a plaintext window keeps the earlier sealed file`() = runTest {
        var reads = 0
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                if (++reads == 1) return MediaWindow(listOf(unit(1)), ended = false)
                throw DriverError.PermanentUnit("${HlsEncryptionGuard.DRM_MESSAGE} (METHOD=SAMPLE-AES)")
            }
        }
        val result = record(driver)
        val failure = assertNotNull(result.failure)
        assertTrue(failure.contains(HlsEncryptionGuard.DRM_MESSAGE))
        assertFalse(result.retryable)
        assertFalse(result.refreshSource)
        assertTrue(result.madeProgress)
        assertEquals(listOf("m1"), driver.fetches)
        assertEquals(2, reads)
        assertEquals(listOf("m1"), contents())
        val ready = events.filterIsInstance<FileReady>().single()
        assertEquals(EndReason.StreamEnd, ready.reason)
        assertEquals(1, events.filterIsInstance<SegmentDownloaded>().size)
    }

    @Test
    fun `scheduler keeps confirmed encrypted init Failed without retrying after preconfig interval`() = runTest {
        val encrypted = fmp4InitSegment("encv", "mp4a")
        var resolves = 0
        val driver = object : Driver() {
            override suspend fun load(resource: ResourceRef): ByteArray =
                if (resource.value == "I") encrypted else super.load(resource)
        }
        val adapter = object : PlatformAdapter {
            override val id = this@HlsInitValidationTest.id
            override val channels = ChannelResolver { ChannelRef(key, it) }
            override val media = MediaSourceResolver {
                resolves++
                SourceResult.Available(MediaSource(
                    ResourceRef("entry"), driver, SourceCapabilities(true, false, true), timeline, "mp4", drmValidator
                ))
            }
        }
        val channel = DataChannel()
        attachCapture(channel)
        val writer = WriterComponent(
            channel, dir, emptyList(), 0, bus, backgroundScope, StandardTestDispatcher(testScheduler)
        )
        val sessions = SessionComponent(
            channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource
        )
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        try {
            val room = Room(1, ChannelRef(key, "room"), armed = true)
            val observation = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode)
            scheduler.update(room, observation)
            runCurrent()
            val failed = scheduler.snapshot().single()
            assertEquals(SchedulerState.Failed, failed.state)
            val error = assertNotNull(failed.error)
            assertTrue(error.contains(HlsEncryptionGuard.DRM_MESSAGE), error)
            assertTrue(error.contains("encv"), error)
            assertEquals(1, resolves)
            assertEquals(listOf("I"), driver.fetches)
            assertEquals(1, driver.closed)

            advanceTimeBy(15_001)
            runCurrent()
            assertEquals(1, resolves, "a confirmed encrypted init must not be resolved again")
            assertEquals(listOf("I"), driver.fetches, "neither init nor media may be fetched again")
            assertEquals(SchedulerState.Failed, scheduler.snapshot().single().state)
            assertTrue(messages.none { it is StreamData })
            assertTrue(noFilesInDir())
        } finally {
            scheduler.close()
            writer.close()
        }
    }

    @Test
    fun `scheduler keeps a permanent playlist rejection Failed without retrying on virtual clock`() = runTest {
        var resolves = 0
        var reads = 0
        val driver = object : Driver() {
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                reads++
                throw DriverError.PermanentUnit("${HlsEncryptionGuard.DRM_MESSAGE} (METHOD=SAMPLE-AES)")
            }
        }
        val adapter = object : PlatformAdapter {
            override val id = this@HlsInitValidationTest.id
            override val channels = ChannelResolver { ChannelRef(key, it) }
            override val media = MediaSourceResolver {
                resolves++
                SourceResult.Available(MediaSource(
                    ResourceRef("entry"), driver, SourceCapabilities(true, false, true), timeline, "ts", drmValidator
                ))
            }
        }
        val channel = DataChannel()
        attachCapture(channel)
        val writer = WriterComponent(
            channel, dir, emptyList(), 0, bus, backgroundScope, StandardTestDispatcher(testScheduler)
        )
        val sessions = SessionComponent(
            channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource
        )
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        try {
            val room = Room(1, ChannelRef(key, "room"), armed = true)
            val observation = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode)
            scheduler.update(room, observation)
            runCurrent()
            val failed = scheduler.snapshot().single()
            assertEquals(SchedulerState.Failed, failed.state)
            assertTrue(failed.error.orEmpty().contains(HlsEncryptionGuard.DRM_MESSAGE))
            assertEquals(1, resolves)
            assertEquals(1, reads)
            assertEquals(1, driver.closed, "driver.close is invoked once by record cleanup")

            advanceTimeBy(15_001)
            runCurrent()
            assertEquals(1, resolves, "a permanent playlist rejection must not resolve again")
            assertEquals(1, reads, "a permanent playlist rejection must not be retried")
            assertEquals(SchedulerState.Failed, scheduler.snapshot().single().state)
            assertTrue(messages.none { it is StreamData })
            assertTrue(noFilesInDir())
        } finally {
            scheduler.close()
            writer.close()
        }
    }
}
