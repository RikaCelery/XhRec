@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.postprocessors.Processor
import github.rikacelery.v3.postprocessors.ProcessorCtx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PostProcessRecoveryTest {
    @TempDir lateinit var dir: File

    private fun startMs(hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(2026, 12, 30, hour, minute, second)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun sample(file: File, bytes: Int = 4096) {
        file.writeBytes(ByteArray(bytes) { 1 })
    }

    @Test
    fun `recovers finalized v1 and v2 files and seals interrupted init files`() = runTest {
        val v2Start = startMs(6, 49, 51)
        val v2Final = File(dir, "Alice-2026-12-30-064951-42-1-0-11111111-2222-3333-4444-555555555555-1h2m3s.mp4").also { sample(it) }
        val v1Start = startMs(6, 15)
        val v1Final = File(dir, "Legacy_room-2026-12-30-061500-35m10s.ts").also { sample(it) }
        val initStart = startMs(7, 0)
        val init = File(dir, "Bob-2026-12-30-070000-43-2-1-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee-init.mp4").also { sample(it) }
        val initEvent = File(dir, init.name + ".event").apply { writeText("{\"type\":\"newChatMessage\"}\n") }
        val initEnd = initStart + 45_123L
        assertTrue(init.setLastModified(initEnd))

        // These files must not become recovery candidates.
        val tiny = File(dir, "Tiny-2026-12-30-071000-44-1-0-bbbbbbbb-cccc-dddd-eeee-ffffffffffff-init.mp4").also { sample(it, 5) }
        val unrelated = File(dir, "unrelated.mp4").also { sample(it) }
        val fixed = File(dir, "Alice-2026-12-30-064951-42-1-0-11111111-2222-3333-4444-555555555555-1h2m3s.fixed.mp4").also { sample(it) }
        val event = File(dir, "Alice-2026-12-30-064951-42-1-0-11111111-2222-3333-4444-555555555555-1h2m3s.mp4.event").also { sample(it) }
        val hidden = File(dir, ".Alice-2026-12-30-064951-42-1-0-11111111-2222-3333-4444-555555555555-1h2m3s.mp4").also { sample(it) }

        val recovered = recoverPendingPostprocessing(dir, minBytes = 1024)

        assertEquals(listOf("Legacy_room", "Alice", "Bob"), recovered.map { it.parsedRoomName })
        val legacy = recovered[0]
        assertEquals(null, legacy.roomId)
        assertEquals(v1Start, legacy.startTimeMs)
        assertEquals(2_110_000L, legacy.durationMs)
        val alice = recovered[1]
        assertEquals(42L, alice.roomId)
        assertEquals(v2Start, alice.startTimeMs)
        assertEquals(3_723_000L, alice.durationMs)
        assertEquals(v2Final, alice.file)

        val bob = recovered[2]
        assertEquals(43L, bob.roomId)
        assertEquals(initStart, bob.startTimeMs)
        assertEquals(initEnd - initStart, bob.durationMs)
        assertFalse(init.exists())
        assertEquals("Bob-2026-12-30-070000-43-2-1-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee-45s.mp4", bob.file.name)
        assertTrue(bob.file.exists())
        assertEquals("{\"type\":\"newChatMessage\"}\n", File(bob.file.absolutePath + ".event").readText())
        assertFalse(initEvent.exists())
        assertTrue(tiny.exists() && unrelated.exists() && fixed.exists() && event.exists() && hidden.exists())
    }

    @Test
    fun `recovered file ready uses current room metadata when available`() {
        val channel = ChannelRef(ChannelKey(PlatformId("xhamsterlive"), "42"), "Alice")
        val room = github.rikacelery.v3.data.Room(7, channel, RoomSettings(quality = "720p"))
        val recording = RecoveredRecording(File(dir, "rec.mp4"), 42, "Alice", 1_000, 5_000, 4_000)
        val ready = recording.toFileReady(listOf(room))
        assertEquals(7L, ready.roomId)
        assertEquals("Alice", ready.roomName)
        assertEquals("720p", ready.quality)
        assertEquals(4_000L, ready.durationMs)

        val legacy = RecoveredRecording(File(dir, "legacy.mp4"), null, "Legacy_room", 1_000, 3_000, 2_000).toFileReady(emptyList())
        assertEquals(0L, legacy.roomId)
        assertEquals("Legacy_room", legacy.roomName)
        assertEquals("", legacy.quality)
    }

    @Test
    fun `recovered recordings flow through postprocessor on runtime startup`() = runBlocking {
        val tmp = File(dir, "tmp").also { it.mkdirs() }
        val stale = File(tmp, "Alice-2026-12-30-064951-42-1-0-11111111-2222-3333-4444-555555555555-22s.mp4").also { sample(it) }
        val processed = CompletableDeferred<Pair<String, ProcessorCtx>>()
        val processor = object : Processor() {
            override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
                processed.complete(input.name to ctx)
                return listOf(input)
            }
        }
        val adapter = object : PlatformAdapter {
            override val id = PlatformId("xhamsterlive")
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { error("unused") }
        }
        val config = SystemConfig(File(dir, "out"), tmp, 0, false, File(dir, "rooms.json").path, "test")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope, minOutputBytes = 1024)
        runtime.processors.setProcessors(listOf(processor))
        runtime.start()
        try {
            val (name, ctx) = withTimeout(10_000) { processed.await() }
            assertEquals(stale.name, name)
            assertEquals(42L, ctx.roomId)
            assertEquals("Alice", ctx.roomName)
            assertEquals(22_000L, ctx.durationMs)
        } finally {
            runtime.stop()
            scope.cancel()
        }
    }
}
