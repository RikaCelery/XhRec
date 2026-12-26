package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.hooks.EventHook
import kotlinx.coroutines.channels.Channel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class RecordingPipelineTest {
    @TempDir lateinit var dir: File
    private val config get() = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path)
    private val files = Channel<FileReady>(Channel.UNLIMITED)
    private val exits = Channel<SessionExit>(Channel.UNLIMITED)

    private class Fake(val name: String, val driver: SegmentedDriver) : PlatformAdapter {
        override val id = PlatformId(name)
        override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), "same-name") }
        override val media = MediaSourceResolver {
            SourceResult.Available(MediaSource(ResourceRef("entry"), driver,
                SourceCapabilities(completeUnits = true, independentlyDecodable = true)))
        }
    }

    private fun driver(vararg units: String) = object : SegmentedDriver {
        override val positioning = null
        override suspend fun readWindow(after: MediaPosition?) =
            MediaWindow(units.map { MediaUnit(ResourceRef(it)) }, ended = true)
        override suspend fun fetch(resource: ResourceRef) = resource.value.encodeToByteArray()
    }

    private fun runtime(scope: CoroutineScope, vararg adapters: PlatformAdapter): RecorderRuntime {
        val runtime = RecorderRuntime(PlatformRegistry(adapters.toList()), config, scope, minOutputBytes = 0)
        runtime.bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is FileReady) files.send(event)
                if (event is SessionExit) exits.send(event)
                return event
            }
        })
        return runtime
    }

    private suspend fun RecorderRuntime.add(platform: PlatformAdapter, settings: RoomSettings = RoomSettings()): Long =
        requests.request<RoomAddedResponse>(AddRoom(platform.id, "42", settings)).roomId

    @Test
    fun `same channel on different platforms records independently and IDs survive removal and restart`() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val a = Fake("a", driver("one", "two"))
            val b = Fake("b", driver("three"))
            try {
                val runtime = runtime(scope, a, b)
                runtime.start()
                val first = runtime.add(a, RoomSettings(sizeLimitBytes = 3))
                val second = runtime.add(b)
                assertNotEquals(first, second)
                runtime.requests.request<OkResponse>(ActivateRecordingCmd(first))
                runtime.requests.request<OkResponse>(ActivateRecordingCmd(second))
                val written = withTimeout(5.seconds) { List(3) { files.receive() } }
                assertEquals(listOf("one", "two"), written.filter { it.roomId == first }.map { it.file.readText() })
                assertEquals("three", written.single { it.roomId == second }.file.readText())
                assertEquals(3, written.map { it.file }.distinct().size)
                runtime.requests.request<OkResponse>(RemoveRoom(first))
                runtime.requests.request<OkResponse>(DeactivateCmd(second))
                runtime.stop()
                val next = runtime(scope, a, b)
                next.start()
                assertEquals(second, next.requests.request<List<Room>>(GetRooms).single().id)
                assertTrue(next.add(a) > second)
                next.stop()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `stop drains admitted units in order and initialization stays with its own file`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val driver = object : SegmentedDriver {
            override val positioning = null
            override suspend fun readWindow(after: MediaPosition?) = MediaWindow(listOf(
                MediaUnit(ResourceRef("1"), initialization = ResourceRef("A")),
                MediaUnit(ResourceRef("2"), initialization = ResourceRef("A")),
                MediaUnit(ResourceRef("3"), initialization = ResourceRef("B"))
            ))
            override suspend fun fetch(resource: ResourceRef): ByteArray {
                if (resource.value == "1") release.await()
                if (resource.value == "3") finished.complete(Unit)
                return resource.value.encodeToByteArray()
            }
        }
        val platform = Fake("a", driver)
        try {
            val runtime = runtime(scope, platform)
            runtime.start()
            val id = runtime.add(platform)
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(id))
            withTimeout(5.seconds) { finished.await() }
            runtime.requests.request<OkResponse>(DeactivateCmd(id))
            withTimeout(5.seconds) {
                while (runtime.scheduler.snapshot().single().state != SchedulerState.Stopping) delay(5)
                release.complete(Unit)
                assertEquals("A12", files.receive().file.readText())
                assertEquals("B3", files.receive().file.readText())
                assertEquals(EndReason.UserStop, exits.receive().reason)
            }
            runtime.stop()
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `stale preparation cannot open a file after deactivation`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val adapter = object : PlatformAdapter by Fake("a", driver("old")) {
            override val media = MediaSourceResolver {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                SourceResult.Available(MediaSource(ResourceRef("old"), driver("old"),
                    SourceCapabilities(completeUnits = true, independentlyDecodable = true)))
            }
        }
        try {
            val runtime = runtime(scope, adapter)
            runtime.start()
            val id = runtime.add(adapter)
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(id))
            withTimeout(5.seconds) { entered.await() }
            runtime.requests.request<OkResponse>(DeactivateCmd(id))
            withTimeout(5.seconds) {
                while (runtime.scheduler.snapshot().single().state != SchedulerState.Disabled) delay(5)
            }
            release.complete(Unit)
            runtime.stop()
            assertTrue(files.tryReceive().isFailure)
            assertTrue(dir.listFiles().orEmpty().none { it.extension == "bin" })
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `manual break resumes at the verified successor and never repeats the previous window`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val id = PlatformId("positions")
        val timeline = TimelineKey(EpisodeKey(ChannelKey(id, "42"), "run"), "stream")
        fun position(n: Int) = MediaPosition(timeline, n.toString())
        var reads = 0
        val driver = object : SegmentedDriver {
            override val positioning = object : Positioning {
                override fun compare(a: MediaPosition, b: MediaPosition): PositionOrder {
                    if (a.timeline != b.timeline) return PositionOrder.INCOMPARABLE
                    return when (a.value.toInt().compareTo(b.value.toInt())) {
                        -1 -> PositionOrder.BEFORE
                        0 -> PositionOrder.EQUAL
                        else -> PositionOrder.AFTER
                    }
                }

                override fun align(previous: MediaPosition, next: MediaWindow) =
                    Alignment.Successor(position(previous.value.toInt() + 1))
            }
            override suspend fun readWindow(after: MediaPosition?): MediaWindow {
                val end = if (++reads < 3) 2 else 3
                return MediaWindow((1..end).map { MediaUnit(ResourceRef(it.toString()), position(it)) })
            }
            override suspend fun fetch(resource: ResourceRef) = resource.value.encodeToByteArray()
        }
        var resolves = 0
        val platform = object : PlatformAdapter by Fake("positions", driver) {
            override val media = MediaSourceResolver {
                resolves++
                val source = MediaSource(ResourceRef("entry"), driver,
                    SourceCapabilities(completeUnits = true, stablePositions = true, independentlyDecodable = true), timeline)
                SourceResult.Available(source)
            }
        }
        try {
            val runtime = runtime(scope, platform)
            runtime.start()
            val room = runtime.add(platform, RoomSettings(requirements = RecordingRequirements(requireResume = true)))
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(room))
            withTimeout(5.seconds) {
                while (dir.listFiles().orEmpty().none { it.extension == "bin" && it.length() == 2L }) delay(5)
                runtime.requests.request<OkResponse>(BreakCmd(room))
                assertEquals("12", files.receive().file.readText())
                while (dir.listFiles().orEmpty().none { it.name.contains("-init.") && it.length() == 1L }) delay(5)
                runtime.requests.request<OkResponse>(DeactivateCmd(room))
                assertEquals("3", files.receive().file.readText())
            }
            assertEquals(2, resolves)
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `continuous sources need explicit fallback and close their reader`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val closed = CompletableDeferred<Unit>()
        val platform = object : PlatformAdapter by Fake("direct", driver()) {
            override val media = MediaSourceResolver {
                val source = object : ContinuousDriver {
                    override suspend fun open() = object : StreamReader {
                        var sent = false
                        override suspend fun read(): ByteArray? {
                            if (sent) return null
                            sent = true
                            return "raw".encodeToByteArray()
                        }
                        override suspend fun close() { closed.complete(Unit) }
                    }
                }
                SourceResult.Available(MediaSource(ResourceRef("stream"), source, SourceCapabilities()))
            }
        }
        try {
            val runtime = runtime(scope, platform)
            runtime.start()
            val id = runtime.add(platform)
            runtime.requests.request<OkResponse>(ActivateRecordingCmd(id))
            withTimeout(5.seconds) {
                while (runtime.scheduler.snapshot().single().state != SchedulerState.Failed) delay(5)
                assertFalse(closed.isCompleted)
                val settings = RoomSettings(requirements = RecordingRequirements(
                    allowedCuts = setOf(CutPrecision.RECONNECT),
                    allowedOutputs = setOf(OutputMode.RAW_ARCHIVE)
                ))
                runtime.requests.request<OkResponse>(SetRoomSettings(id, settings))
                assertEquals("raw", files.receive().file.readText())
                closed.await()
            }
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }
}
