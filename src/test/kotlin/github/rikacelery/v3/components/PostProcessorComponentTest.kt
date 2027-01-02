@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package github.rikacelery.v3.components

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.events.EndReason
import github.rikacelery.v3.events.FileReady
import github.rikacelery.v3.postprocessors.Processor
import github.rikacelery.v3.postprocessors.ProcessorCtx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostProcessorComponentTest {

    private class RecordingProcessor(
        val processed: MutableList<String> = mutableListOf()
    ) : Processor() {
        var delayMs: Long = 0

        override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
            if (delayMs > 0) delay(delayMs)
            processed.add("${ctx.roomName}:${input.name}")
            return listOf(input)
        }
    }

    private fun fileReady(roomId: Long, roomName: String, fileName: String) =
        FileReady(roomId, File("/tmp/$fileName"), EndReason.TimeLimit, roomName, 0, 0, 1000, "highest")

    @Test
    fun `single room single FileReady routes to processFile`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope)
        val processor = RecordingProcessor()
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "a.mp4"))
        files.close()
        comp.close()

        assertEquals(listOf("roomA:a.mp4"), processor.processed)
    }

    @Test
    fun `single room multiple FileReady processed in arrival order`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope)
        val processor = RecordingProcessor()
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "1.mp4"))
        files.send(fileReady(1, "roomA", "2.mp4"))
        files.send(fileReady(1, "roomA", "3.mp4"))
        files.close()
        comp.close()

        assertEquals(
            listOf("roomA:1.mp4", "roomA:2.mp4", "roomA:3.mp4"),
            processor.processed
        )
    }

    @Test
    fun `room A slow processing does not block room B dispatch`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope, maxConcurrency = 2)
        val aStarted = CompletableDeferred<Unit>()
        val aCanFinish = CompletableDeferred<Unit>()
        val bProcessed = CompletableDeferred<String>()

        val processor = object : Processor() {
            override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
                if (ctx.roomId == 1L) {
                    aStarted.complete(Unit)
                    aCanFinish.await()
                } else {
                    bProcessed.complete(input.name)
                }
                return listOf(input)
            }
        }
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "a.mp4"))
        files.send(fileReady(2, "roomB", "b.mp4"))

        // room B should have been dispatched and processed even though room A is blocked
        assertEquals("b.mp4", bProcessed.await())
        aCanFinish.complete(Unit)
        files.close()
        comp.close()
    }

    @Test
    fun `room A FileReady queued while room A still processing`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope)
        val started = CompletableDeferred<Unit>()
        val canFinish = CompletableDeferred<Unit>()
        val processed = mutableListOf<String>()

        val processor = object : Processor() {
            override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
                if (input.name == "first.mp4") {
                    started.complete(Unit)
                    canFinish.await()
                }
                processed.add("${ctx.roomName}:${input.name}")
                return listOf(input)
            }
        }
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "first.mp4"))
        files.send(fileReady(1, "roomA", "second.mp4"))
        files.send(fileReady(2, "roomB", "other.mp4"))

        canFinish.complete(Unit)
        files.close()
        comp.close()

        assertEquals(
            listOf("roomB:other.mp4", "roomA:first.mp4", "roomA:second.mp4"),
            processed
        )
    }

    @Test
    fun `idle room queue cleans up automatically and later FileReady recreates it`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope)
        val processor = RecordingProcessor()
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "first.mp4"))
        advanceUntilIdle()
        assertTrue(comp.jobs.isEmpty(), "jobs should be empty after completion")

        files.send(fileReady(1, "roomA", "second.mp4"))
        files.close()
        comp.close()

        assertEquals(
            listOf("roomA:first.mp4", "roomA:second.mp4"),
            processor.processed
        )
    }

    @Test
    fun `close waits for all in-flight files after input channel closes`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val files = Channel<FileReady>(Channel.UNLIMITED)
        val comp = PostProcessorComponent(files, bus, backgroundScope, maxConcurrency = 1)
        val aStarted = CompletableDeferred<Unit>()
        val aCanFinish = CompletableDeferred<Unit>()
        val processed = mutableListOf<String>()

        val processor = object : Processor() {
            override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
                if (input.name == "a.mp4") {
                    aStarted.complete(Unit)
                    aCanFinish.await()
                }
                processed.add(input.name)
                return listOf(input)
            }
        }
        comp.setProcessors(listOf(processor))
        comp.start()

        files.send(fileReady(1, "roomA", "a.mp4"))
        aStarted.await()
        files.send(fileReady(2, "roomB", "b.mp4"))
        files.close()

        val closing = launch { comp.close() }
        advanceUntilIdle()
        assertFalse(closing.isCompleted)

        aCanFinish.complete(Unit)
        closing.join()
        assertEquals(listOf("a.mp4", "b.mp4"), processed)
    }
}
