package github.rikacelery.v3.components

import github.rikacelery.v3.data.DataChannelMsg
import github.rikacelery.v3.data.StreamData
import github.rikacelery.v3.data.StreamEnd
import github.rikacelery.v3.data.StreamStart
import github.rikacelery.v3.hooks.DataHook
import kotlinx.coroutines.channels.Channel
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Retain live-preview state for at most this many rooms; the least recently active unwatched rooms are dropped. */
private const val MAX_RETAINED_ROOMS = 64
/** A slow preview client keeps at most this many frame references; recent segments replace older ones. */
private const val SSE_CHANNEL_CAPACITY = 4
/** Init segments are tiny metadata, but still have an explicit per-room/total byte budget. */
private const val MAX_RETAINED_INIT_BYTES_PER_ROOM = 1024 * 1024
private const val MAX_RETAINED_INIT_BYTES = 8 * 1024 * 1024

/**
 * Side-channel live preview store. Recording never reads from here: dropping preview frames is
 * always safe for the Writer and must never block the data hook.
 *
 * Only rooms with an active `/mse/live` subscriber retain a media segment. Room metadata and a
 * small bounded init segment are kept for catch-up while the room is recording; StreamEnd and the
 * room-count cap release both. This is the memory-ownership boundary: zero viewers means zero
 * retained media bytes, regardless of how many rooms are recording.
 */
class MseStore : DataHook {

    data class SegmentEntry(
        val idx: Int,
        val data: ByteArray,
        val generation: Int
    )

    sealed class SseChunk {
        data class Meta(val mime: String) : SseChunk()
        data class Init(val data: ByteArray) : SseChunk()
        data class Seg(val data: ByteArray) : SseChunk()
    }

    private data class RoomState(
        @Volatile var latestSegment: SegmentEntry? = null,
        @Volatile var generation: Int = 0,
        @Volatile var init: ByteArray = ByteArray(0),
        @Volatile var mime: String = "",
        @Volatile var lastAccess: Long = System.currentTimeMillis(),
        val segCounter: AtomicInteger = AtomicInteger(0),
        @Volatile var latestIdx: Int = -1,
        val sseChannels: MutableList<Channel<SseChunk>> = Collections.synchronizedList(mutableListOf())
    )

    private val rooms = ConcurrentHashMap<Long, RoomState>()

    // ── DataHook ────────────────────────────────────────────────────
    override suspend fun intercept(msg: DataChannelMsg): DataChannelMsg {
        // Exhaustive on purpose: the sealed hierarchy is small, and adding a variant should
        // force a decision here rather than fall into a silent catch-all.
        when (msg) {
            is StreamStart -> onStreamStart(msg.roomId)
            is StreamData -> onStreamData(msg)
            is StreamEnd -> onStreamEnd(msg.roomId)
        }
        return msg
    }

    private fun onStreamStart(roomId: Long) {
        val now = System.currentTimeMillis()
        val state = rooms.computeIfAbsent(roomId) { RoomState() }
        state.generation++
        state.latestSegment = null
        state.segCounter.set(0)
        state.latestIdx = -1
        state.lastAccess = now
        evictStale()
        // If all slots are held by watched rooms this new unwatched state can be dropped; the
        // next data frame will recreate it and still no media is retained without subscribers.
        if (rooms[roomId] !== state) return
    }

    /**
     * Enforce the room cap on both start and data paths. The old implementation only evicted in
     * onStreamStart, and onStreamData immediately re-created every evicted active room.
     * Unwatched rooms are metadata-only, so evicting one loses only its tiny init cache.
     */
    private fun evictStale() {
        val excess = rooms.size - MAX_RETAINED_ROOMS
        if (excess <= 0) return
        rooms.entries
            .sortedBy { it.value.lastAccess }
            .take(excess)
            .forEach { (id, state) ->
                // Never evict a room someone is currently watching; cap may be exceeded only
                // by rooms with live subscribers, whose retained bytes stay bounded per viewer.
                if (state.sseChannels.isEmpty()) rooms.remove(id, state)
            }
        trimInitBudget()
    }

    private fun onStreamData(msg: StreamData) {
        val now = System.currentTimeMillis()
        val state = rooms.computeIfAbsent(msg.roomId) { RoomState() }
        state.lastAccess = now
        evictStale()
        if (rooms[msg.roomId] !== state) return

        if (msg.initialization) {
            val mime = extractMime(msg.data)
            val retained = retainInit(state, msg.data)
            var watchers: List<Channel<SseChunk>>
            synchronized(state.sseChannels) {
                state.init = retained
                state.mime = mime
                state.segCounter.set(0)
                state.latestIdx = -1
                state.latestSegment = null
                watchers = state.sseChannels.toList()
            }
            // Existing subscribers always receive the current init even if it exceeded the
            // catch-up retention budget. Control frames reset a slow subscriber's queued media.
            broadcastInit(watchers, mime, msg.data)
        } else {
            val idx = state.segCounter.incrementAndGet()
            val entry = SegmentEntry(idx, msg.data, state.generation)
            val watchers: List<Channel<SseChunk>>
            synchronized(state.sseChannels) {
                state.latestIdx = idx
                if (state.sseChannels.isEmpty()) {
                    state.latestSegment = null
                    watchers = emptyList()
                } else {
                    state.latestSegment = entry
                    watchers = state.sseChannels.toList()
                }
            }
            for (ch in watchers) offerMedia(ch, SseChunk.Seg(entry.data))
        }
    }

    private fun retainInit(state: RoomState, data: ByteArray): ByteArray {
        state.init = ByteArray(0)
        if (data.size > MAX_RETAINED_INIT_BYTES_PER_ROOM) return ByteArray(0)
        var used = rooms.values.sumOf { it.init.size.toLong() }
        if (used + data.size <= MAX_RETAINED_INIT_BYTES) return data
        rooms.values
            .filter { it !== state && it.init.isNotEmpty() && it.sseChannels.isEmpty() }
            .sortedBy { it.lastAccess }
            .forEach { candidate ->
                if (used + data.size > MAX_RETAINED_INIT_BYTES) {
                    used -= candidate.init.size
                    candidate.init = ByteArray(0)
                }
            }
        return if (used + data.size <= MAX_RETAINED_INIT_BYTES) data else ByteArray(0)
    }

    private fun trimInitBudget() {
        var used = rooms.values.sumOf { it.init.size.toLong() }
        if (used <= MAX_RETAINED_INIT_BYTES) return
        rooms.values
            .filter { it.init.isNotEmpty() && it.sseChannels.isEmpty() }
            .sortedBy { it.lastAccess }
            .forEach { candidate ->
                if (used > MAX_RETAINED_INIT_BYTES) {
                    used -= candidate.init.size
                    candidate.init = ByteArray(0)
                }
            }
    }

    private fun broadcastInit(watchers: List<Channel<SseChunk>>, mime: String, init: ByteArray) {
        for (ch in watchers) {
            drain(ch)
            ch.trySend(SseChunk.Meta(mime))
            ch.trySend(SseChunk.Init(init))
        }
    }

    private fun drain(ch: Channel<SseChunk>) {
        var next = ch.tryReceive()
        while (next.isSuccess) next = ch.tryReceive()
    }

    /**
     * Real-time preview may skip media for a slow client. When its small queue is full the newest
     * frame is dropped instead of evicting queued control/init bytes or blocking the data hook;
     * once the client catches up the next frame is accepted in order. A new StreamStart/init
     * resets the queue through [broadcastInit].
     */
    private fun offerMedia(ch: Channel<SseChunk>, chunk: SseChunk.Seg) {
        if (ch.trySend(chunk).isFailure) return
    }

    private fun onStreamEnd(roomId: Long) {
        // Release both the latest media and init as soon as the recording ends. Existing
        // subscribers are terminated so their HTTP connections close instead of lingering.
        val state = rooms.remove(roomId) ?: return
        state.generation++
        state.latestSegment = null
        state.init = ByteArray(0)
        val watchers = synchronized(state.sseChannels) {
            state.sseChannels.toList().also { state.sseChannels.clear() }
        }
        watchers.forEach { ch ->
            drain(ch)
            ch.close()
        }
    }

    // ── SSE streaming ───────────────────────────────────────────────
    fun subscribe(roomId: Long): Channel<SseChunk> {
        val ch = Channel<SseChunk>(capacity = SSE_CHANNEL_CAPACITY)
        val state = rooms.computeIfAbsent(roomId) { RoomState() }
        state.lastAccess = System.currentTimeMillis()
        val catchUp = synchronized(state.sseChannels) {
            state.sseChannels.add(ch)
            Triple(state.mime, state.init, state.latestSegment)
        }
        // Catch-up: replay meta + init + latest segment if one is currently retained. A room
        // with no viewers may have no media segment; the next live frame starts the preview.
        val (mime, init, latest) = catchUp
        if (init.isNotEmpty()) {
            ch.trySend(SseChunk.Meta(mime))
            ch.trySend(SseChunk.Init(init))
            latest?.let { ch.trySend(SseChunk.Seg(it.data)) }
        }
        return ch
    }

    fun unsubscribe(roomId: Long, ch: Channel<SseChunk>) {
        val state = rooms[roomId] ?: return
        synchronized(state.sseChannels) {
            state.sseChannels.remove(ch)
            if (state.sseChannels.isEmpty()) {
                // No watcher can request a replay; drop the media byte array immediately.
                state.latestSegment = null
                state.lastAccess = System.currentTimeMillis()
            }
        }
    }

    // ── Internal observability (tests/diagnostics; never drives recording) ──
    internal fun retainedRoomCount(): Int = rooms.size
    internal fun retainedMediaBytes(): Long = rooms.values.sumOf { it.latestSegment?.data?.size?.toLong() ?: 0L }
    internal fun retainedInitBytes(): Long = rooms.values.sumOf { it.init.size.toLong() }
    internal fun subscriberCount(roomId: Long): Int = rooms[roomId]?.let { state -> synchronized(state.sseChannels) { state.sseChannels.size } } ?: 0

    private fun extractMime(init: ByteArray): String {
        var i = 0
        while (i + 12 <= init.size) {
            val sz = ((init[i].toInt() and 0xFF) shl 24) or
                ((init[i + 1].toInt() and 0xFF) shl 16) or
                ((init[i + 2].toInt() and 0xFF) shl 8) or
                (init[i + 3].toInt() and 0xFF)
            val tp = String(init, i + 4, 4)
            if (tp == "avcC") {
                return "avc1.%02X%02X%02X".format(
                    init[i + 9].toInt() and 0xFF,
                    init[i + 10].toInt() and 0xFF,
                    init[i + 11].toInt() and 0xFF
                )
            }
            if (tp == "hvcC" && i + 18 <= init.size) {
                return "hvc1.%X.%X.%X".format(
                    init[i + 13].toInt() and 0xFF,
                    init[i + 15].toInt() and 0xFF,
                    init[i + 17].toInt() and 0xFF
                )
            }
            i += if (sz > 0) sz else init.size - i
        }
        return "avc1.64001F"
    }
}
