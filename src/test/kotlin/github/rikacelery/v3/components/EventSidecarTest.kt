@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package github.rikacelery.v3.components

import github.rikacelery.v3.core.DataChannel
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.DownloadMeta
import github.rikacelery.v3.data.RecordingAttachment
import github.rikacelery.v3.data.StreamData
import github.rikacelery.v3.data.StreamEnd
import github.rikacelery.v3.data.StreamStart
import github.rikacelery.v3.events.EndReason
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.hooks.EventHook
import github.rikacelery.v3.postprocessors.MoveProcessor
import github.rikacelery.v3.postprocessors.ProcessorCtx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EventSidecarTest {
    private suspend fun start(data: DataChannel, roomId: Long = 1, roomName: String = "room"): CompletableDeferred<Long> {
        val ack = CompletableDeferred<Long>()
        data.send(StreamStart(roomId, roomName, Instant.parse("2026-01-01T00:00:00Z"), "480p", ack = ack))
        ack.await()
        return ack
    }

    @Test
    fun `writer persists generic attachments and moves them with the finalized recording`() = runTest {
        val tmp = Files.createTempDirectory("writer-attachment-").toFile()
        val out = Files.createTempDirectory("writer-attachment-out-").toFile()
        val data = DataChannel()
        val attachments = Channel<RecordingAttachment>(Channel.UNLIMITED)
        val bus = EventBus()
        val ready = CompletableDeferred<FileReady>()
        bus.installHook(object : EventHook {
            override suspend fun intercept(event: Any): Any {
                if (event is FileReady) ready.complete(event)
                return event
            }
        })
        val writer = WriterComponent(
            data, tmp, minOutputBytes = 0, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler), attachments = attachments
        )
        writer.start()
        try {
            start(data)
            val dataAck = CompletableDeferred<Long>()
            data.send(StreamData(1, "VIDEO".encodeToByteArray(), 0, DownloadMeta("u", 0, false, Instant.now()), ack = dataAck))
            dataAck.await()
            attachments.send(RecordingAttachment(1, "event", "line1\n".encodeToByteArray()))
            attachments.send(RecordingAttachment(1, "event", "line2\n".encodeToByteArray()))
            attachments.send(RecordingAttachment(1, "meta", "generic-sidecar".encodeToByteArray()))
            runCurrent()
            val endAck = CompletableDeferred<Long>()
            data.send(StreamEnd(1, EndReason.StreamEnd, ack = endAck))
            endAck.await()
            val readyFile = ready.await().file
            assertEquals("VIDEO", readyFile.readText())
            assertEquals("line1\nline2\n", File(readyFile.absolutePath + ".event").readText())
            assertEquals("generic-sidecar", File(readyFile.absolutePath + ".meta").readText())
            assertFalse(File(tmp, "room-init.mp4.event").exists())
            assertFalse(File(tmp, "room-init.mp4.meta").exists())

            val moved = MoveProcessor(out.absolutePath, "yyyy-MM-dd-HHmmss").process(
                readyFile, ProcessorCtx(1, "room", 0, 0, 0, "480p")
            ).single()
            assertEquals("VIDEO", moved.readText())
            assertEquals("line1\nline2\n", File(moved.absolutePath + ".event").readText())
            assertEquals("generic-sidecar", File(moved.absolutePath + ".meta").readText())
            assertFalse(readyFile.exists())
            assertFalse(File(readyFile.absolutePath + ".event").exists())
        } finally {
            attachments.close()
            writer.close()
            tmp.deleteRecursively()
            out.deleteRecursively()
        }
    }

    @Test
    fun `small discarded recording deletes attachments and late attachment is ignored`() = runTest {
        val tmp = Files.createTempDirectory("writer-attachment-small-").toFile()
        val data = DataChannel()
        val attachments = Channel<RecordingAttachment>(Channel.UNLIMITED)
        val bus = EventBus()
        val writer = WriterComponent(
            data, tmp, minOutputBytes = 1024, eventBus = bus, parentScope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler), attachments = attachments
        )
        writer.start()
        try {
            start(data)
            attachments.send(RecordingAttachment(1, "event", "before-close\n".encodeToByteArray()))
            runCurrent()
            val dataAck = CompletableDeferred<Long>()
            data.send(StreamData(1, ByteArray(100), 0, DownloadMeta("u", 0, false, Instant.now()), ack = dataAck))
            dataAck.await()
            val endAck = CompletableDeferred<Long>()
            data.send(StreamEnd(1, EndReason.StreamEnd, ack = endAck))
            endAck.await()
            attachments.send(RecordingAttachment(1, "event", "after-close\n".encodeToByteArray()))
            runCurrent()
            assertTrue(tmp.listFiles().orEmpty().isEmpty(), "small recording and its sidecars must be deleted")
        } finally {
            attachments.close()
            writer.close()
            tmp.deleteRecursively()
        }
    }
}
