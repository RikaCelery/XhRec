package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.hooks.EventHook
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class QualityChangeContinuityTest {
    @TempDir lateinit var dir: File

    private class ProbeDriver(
        private val timeline: TimelineKey,
        private val closed: MutableList<String>,
        private val label: String,
    ) : SegmentedDriver {
        private var emitted = false
        override val positioning: Positioning? = null

        override suspend fun readWindow(after: MediaPosition?): MediaWindow {
            if (!emitted && after == null) {
                emitted = true
                return MediaWindow(
                    listOf(
                        MediaUnit(
                            resource = ResourceRef("unit-$label"),
                            position = MediaPosition(timeline, "1"),
                            stableId = "1"
                        )
                    )
                )
            }
            awaitCancellation()
        }

        override suspend fun fetch(resource: ResourceRef): ByteArray = "DATA".encodeToByteArray()
        override suspend fun close() {
            closed += label
        }
    }

    @Test
    fun `target quality that resolves to the same stream keeps the active recording`() = runTest {
        val platformId = PlatformId("quality-mock")
        val key = ChannelKey(platformId, "room")
        val episode = EpisodeKey(key, "live-1")
        val observation = BroadcastObservation(key, LiveState.LIVE, Instant.now(), episode = episode, accessKind = "public")
        val bus = EventBus()
        val events = Collections.synchronizedList(mutableListOf<Any>())
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                events += event
                return event
            }
        })
        val closedDrivers = Collections.synchronizedList(mutableListOf<String>())
        var resolves = 0
        val adapter = object : PlatformAdapter {
            override val id = platformId
            override val channels = ChannelResolver { ChannelRef(ChannelKey(platformId, it), it) }
            override val media = MediaSourceResolver { request ->
                resolves++
                val effective = when (request.quality) {
                    "highest" -> "480p"
                    "480p" -> "480p"
                    "720p" -> "720p"
                    else -> request.quality
                }
                val timeline = TimelineKey(episode, effective)
                val label = "source-$effective-${resolves}"
                SourceResult.Available(
                    MediaSource(
                        resource = ResourceRef("live/$effective?token=volatile"),
                        driver = ProbeDriver(timeline, closedDrivers, label),
                        capabilities = SourceCapabilities(completeUnits = true, stablePositions = true, independentlyDecodable = true),
                        timeline = timeline,
                        extension = "ts",
                        quality = effective
                    )
                )
            }
        }
        val tuning = RuntimeTuning(
            playlistPollInterval = 10.milliseconds,
            sessionStallTimeout = 200.milliseconds,
            downloaderRetryBackoff = 1.milliseconds,
            paymentRetryInterval = 100.milliseconds,
            preconfigRetryInterval = 100.milliseconds
        )
        val channel = DataChannel()
        val writer = WriterComponent(
            channel, dir, emptyList(), minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        val sessions = SessionComponent(
            channel, DownloaderComponent(bus, tuning), bus, tuning, clock = testScheduler.timeSource
        )
        val scheduler = SchedulerComponent(PlatformRegistry(listOf(adapter)), sessions, tuning, bus, backgroundScope)
        writer.start()
        scheduler.start()
        try {
            val room = Room(1, ChannelRef(key, "room"), RoomSettings(quality = "highest"), armed = true)
            scheduler.update(room, observation)
            runCurrent()
            assertEquals(SchedulerState.Recording, scheduler.snapshot().single().state)
            assertEquals("480p", scheduler.snapshot().single().quality)
            assertEquals(1, resolves)
            assertEquals(1, events.filterIsInstance<RecordingStarted>().size)
            assertTrue(events.filterIsInstance<FileReady>().isEmpty())

            // The target changes, but both targets resolve to the actual 480p timeline.
            scheduler.update(room.copy(settings = room.settings.copy(quality = "480p")), observation)
            runCurrent()
            assertEquals(2, resolves, "the new target must be resolved to learn its actual rendition")
            assertEquals(SchedulerState.Recording, scheduler.snapshot().single().state)
            assertEquals("480p", scheduler.snapshot().single().quality)
            assertEquals(1, events.filterIsInstance<RecordingStarted>().size, "same stream must not restart recording")
            assertTrue(events.filterIsInstance<SessionExit>().isEmpty(), "same stream must not close the active session")
            assertTrue(events.filterIsInstance<FileReady>().isEmpty(), "same stream must not rotate/close the file")
            assertEquals(1, closedDrivers.size, "only the unused probe driver is closed")

            // A target that selects a different actual rendition must rotate the session as before.
            scheduler.update(room.copy(settings = room.settings.copy(quality = "720p")), observation)
            runCurrent()
            // Probe resolves the new target once; after stopping the old session the normal
            // preparation resolves it again for the replacement session.
            assertEquals(4, resolves)
            assertEquals(SchedulerState.Recording, scheduler.snapshot().single().state)
            assertEquals("720p", scheduler.snapshot().single().quality)
            val exit = events.filterIsInstance<SessionExit>().single()
            assertEquals(EndReason.NewInit, exit.reason)
            assertEquals(listOf("480p", "720p"), events.filterIsInstance<RecordingStarted>().map { it.quality })
            assertEquals(1, events.filterIsInstance<FileReady>().size)
            assertEquals(3, closedDrivers.size, "discarded probe, stopped old driver and replacement source cleanup")
        } finally {
            scheduler.close()
            writer.close()
        }
    }
}
