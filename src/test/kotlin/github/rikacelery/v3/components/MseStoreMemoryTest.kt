package github.rikacelery.v3.components

import github.rikacelery.v3.data.DownloadMeta
import github.rikacelery.v3.data.StreamData
import github.rikacelery.v3.data.StreamEnd
import github.rikacelery.v3.data.StreamStart
import github.rikacelery.v3.events.EndReason
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.*

class MseStoreMemoryTest {
    private val meta = DownloadMeta("synthetic://memory-test", 0, false, Instant.EPOCH)
    private val init = ByteArray(4096) { i -> ((i * 31 + 17) and 0xff).toByte() }

    private suspend fun MseStore.start(room: Long) =
        intercept(StreamStart(room, "room-$room", Instant.EPOCH, "highest"))

    private suspend fun MseStore.data(room: Long, bytes: ByteArray, initSegment: Boolean = false, index: Int = 0) =
        intercept(StreamData(room, bytes, index, meta, initialization = initSegment))

    private suspend fun MseStore.end(room: Long) =
        intercept(StreamEnd(room, EndReason.StreamEnd))

    private fun ByteArray.nonZero() = ByteArray(size) { i -> (this[i].toInt() xor (i and 0xff)).toByte() }

    private fun <T> kotlinx.coroutines.channels.Channel<T>.drain(): List<T> = buildList {
        while (true) add(tryReceive().getOrNull() ?: break)
    }

    @Test
    fun `zero viewers retain no media bytes and room state stays bounded across 128 recording rooms`() = runTest {
        val store = MseStore()
        val segment = ByteArray(256 * 1024) { i -> ((i * 13 + 7) and 0xff).toByte() }
        val first = ByteArray(segment.size) { i -> (segment[i].toInt() xor 1).toByte() }
        for (room in 1L..128L) {
            store.start(room)
            store.data(room, init, initSegment = true)
            // distinct array per room so retaining even one would be visible in the store accounting
            store.data(room, if (room == 1L) first else segment.copyOf(), index = room.toInt())
        }
        assertTrue(store.retainedRoomCount() <= 64, "room cap must hold even while all 128 rooms keep producing data")
        assertEquals(0L, store.retainedMediaBytes(), "no watchers means no media byte array may remain reachable")
        assertTrue(store.retainedInitBytes() <= 64L * init.size, "init catch-up cache is bounded by room cap")
        for (room in 1L..128L) assertEquals(0, store.subscriberCount(room))

        // End releases room metadata/init too.
        for (room in 1L..128L) store.end(room)
        assertEquals(0, store.retainedRoomCount())
        assertEquals(0L, store.retainedInitBytes())
        assertEquals(0L, store.retainedMediaBytes())
    }

    @Test
    fun `watched room keeps only latest segment and unsubscribe releases it immediately`() = runTest {
        val store = MseStore()
        val room = 7L
        store.start(room)
        val ch = store.subscribe(room)
        assertEquals(1, store.subscriberCount(room), "an empty viewer can wait for the first live frame")
        store.data(room, init, initSegment = true)
        val first = ByteArray(64 * 1024) { 1 }
        val second = ByteArray(64 * 1024) { 2 }
        store.data(room, first, index = 1)
        store.data(room, second, index = 2)
        assertEquals(second.size.toLong(), store.retainedMediaBytes(), "only the latest segment is retained, not the whole stream")

        // A second viewer catches up with meta+init+the latest segment, not stale earlier segments.
        val late = store.subscribe(room)
        val snapshot = late.drain()
        assertIs<MseStore.SseChunk.Meta>(snapshot[0])
        assertContentEquals(init, assertIs<MseStore.SseChunk.Init>(snapshot[1]).data)
        assertContentEquals(second, assertIs<MseStore.SseChunk.Seg>(snapshot[2]).data)
        assertEquals(3, snapshot.size)
        store.unsubscribe(room, late)
        assertEquals(1, store.subscriberCount(room))
        assertEquals(second.size.toLong(), store.retainedMediaBytes(), "another viewer still watching keeps latest available")

        store.unsubscribe(room, ch)
        assertEquals(0, store.subscriberCount(room))
        assertEquals(0L, store.retainedMediaBytes(), "last unsubscribe must drop media immediately")
        assertTrue(store.retainedInitBytes() > 0, "small init remains for the next preview reconnect")

        // A reconnect after no viewers gets init but no stale media; the next frame starts live delivery.
        val reconnected = store.subscribe(room)
        val base = reconnected.drain()
        assertEquals(2, base.size, "catch-up sends meta+init when no media segment is retained")
        assertIs<MseStore.SseChunk.Meta>(base[0])
        assertContentEquals(init, assertIs<MseStore.SseChunk.Init>(base[1]).data)
        val next = ByteArray(64 * 1024) { 3 }
        store.data(room, next, index = 3)
        assertContentEquals(next, assertIs<MseStore.SseChunk.Seg>(reconnected.drain().single()).data)
        store.unsubscribe(room, reconnected)
        store.end(room)
        assertEquals(0, store.retainedRoomCount())
    }

    @Test
    fun `slow viewer queue is bounded keeps init and resumes after draining`() = runTest {
        val store = MseStore()
        val room = 9L
        store.start(room)
        store.data(room, init, initSegment = true)
        val slow = store.subscribe(room)
        for (i in 1..32) store.data(room, ByteArray(1024) { i.toByte() }, index = i)
        // TrySend drops the newest frames when the small queue is full; it must never block the
        // DataHook or grow an unbounded per-viewer backlog. The init stays at the front in order.
        val queued = slow.drain()
        assertTrue(queued.size <= 4, "per-viewer queue is capped at 4 frames/chunks, got ${queued.size}")
        assertIs<MseStore.SseChunk.Meta>(queued.first())
        assertContentEquals(init, assertIs<MseStore.SseChunk.Init>(queued[1]).data)
        assertEquals(queued.size - 2, queued.drop(2).filterIsInstance<MseStore.SseChunk.Seg>().size)
        assertTrue(queued.drop(2).all { it is MseStore.SseChunk.Seg })

        // Once the client catches up, subsequent live frames are accepted again.
        val resumed = ByteArray(2048) { 99 }
        store.data(room, resumed, index = 33)
        assertContentEquals(resumed, assertIs<MseStore.SseChunk.Seg>(slow.drain().single()).data)
        store.unsubscribe(room, slow)
        assertEquals(0L, store.retainedMediaBytes())
        store.end(room)
    }

    @Test
    fun `new init resets queued old-generation media and stream end closes subscribers without backlog`() = runTest {
        val store = MseStore()
        val room = 11L
        store.start(room)
        val ch = store.subscribe(room)
        store.data(room, init, initSegment = true)
        val oldSeg = ByteArray(32 * 1024) { 5 }
        store.data(room, oldSeg, index = 1)
        val newInit = ByteArray(2048) { 6 }
        store.data(room, newInit, initSegment = true)
        val newSeg = ByteArray(16 * 1024) { 7 }
        store.data(room, newSeg, index = 1)
        val frames = ch.drain()
        assertEquals(3, frames.size, "new init drains queued old-generation control/media before the new meta/init")
        assertIs<MseStore.SseChunk.Meta>(frames[0])
        assertContentEquals(newInit, assertIs<MseStore.SseChunk.Init>(frames[1]).data)
        assertContentEquals(newSeg, assertIs<MseStore.SseChunk.Seg>(frames[2]).data)
        assertEquals(newSeg.size.toLong(), store.retainedMediaBytes())

        store.end(room)
        assertEquals(0, store.subscriberCount(room))
        assertEquals(0, store.retainedRoomCount())
        assertEquals(0L, store.retainedMediaBytes())
        assertEquals(0L, store.retainedInitBytes())
        assertTrue(ch.drain().isEmpty(), "closed stream must not leave buffered frame references")
        assertFailsWith<kotlinx.coroutines.channels.ClosedReceiveChannelException> { ch.receive() }
    }
}
