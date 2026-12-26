package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.GetSessions
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LargeCatalogRegressionTest {
    @TempDir lateinit var dir: File

    @Test
    fun `live event subscriptions batch large catalogs within the connection budget`() = runTest {
        val platform = PlatformId("mock")
        val opened = mutableListOf<Set<ChannelKey>>()
        val adapter = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(ChannelKey(platform, it), it) }
            override val media = MediaSourceResolver { error("unused in event batching test") }
            override val events = PlatformEventSource { keys ->
                opened.add(keys)
                flow {
                    emit(BroadcastObservation(keys.first(), LiveState.OFFLINE, Instant.now()))
                    awaitCancellation()
                }
            }
        }
        val live = LiveEventSource(PlatformRegistry(listOf(adapter)), backgroundScope, RuntimeTuning(), EventBus()) {}
        val rooms = (1..60).map {
            Room(it.toLong(), ChannelRef(ChannelKey(platform, it.toString()), "room-$it"))
        }

        live.update(rooms)
        runCurrent()

        assertEquals(3, opened.size)
        assertEquals(listOf(24, 24, 12), opened.map { it.size }.sortedDescending())
        assertEquals(rooms.map { it.channel.key }.toSet(), opened.flatten().toSet())

        live.update(emptyList())
        runCurrent()
        assertEquals(3, opened.size)
    }

    @Test
    fun `status polling limits concurrency and timed-out rooms do not occupy the gate`() = runBlocking {
        val platform = PlatformId("mock")
        val active = AtomicInteger(0)
        val max = AtomicInteger(0)
        val adapter = object : PlatformAdapter {
            override val id = platform
            override val channels = ChannelResolver { ChannelRef(ChannelKey(platform, it), it) }
            override val media = MediaSourceResolver { error("unused in polling test") }
            override val broadcasts = BroadcastMonitor { channel ->
                val now = active.incrementAndGet()
                max.updateAndGet { previous -> maxOf(previous, now) }
                try {
                    delay(20)
                    BroadcastObservation(channel, LiveState.OFFLINE, Instant.now())
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val rooms = (1..12).map { i ->
            Room(i.toLong(), ChannelRef(ChannelKey(platform, i.toString()), "poll-$i"))
        }
        val configFile = File(dir, "rooms.json")
        ConfigComponent(configFile).save(RoomCatalog(version = 2, nextId = 13, rooms = rooms))
        val tuning = RuntimeTuning(
            roomPollInterval = 1.days,
            roomStatusPollConcurrency = 2,
            playlistFetchTimeout = 500.milliseconds
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(
            PlatformRegistry(listOf(adapter)),
            SystemConfig(outputDir = dir, tmpDir = dir, port = 0, tls = false, configPath = configFile.path),
            scope,
            tuning,
            minOutputBytes = 0
        )
        try {
            runtime.start()
            withTimeout(3.seconds) {
                while (true) {
                    val sessions = runtime.requests.request<List<RoomSession>>(GetSessions)
                    if (sessions.size == rooms.size && sessions.all { it.status != LiveState.UNKNOWN }) break
                    delay(10)
                }
            }
            assertTrue(max.get() <= 2, "poll concurrency exceeded the configured gate: ${max.get()}")
            assertEquals(rooms.size, runtime.requests.request<List<RoomSession>>(GetSessions).size)
            runtime.stop()
        } finally {
            scope.cancel()
        }
    }
}
