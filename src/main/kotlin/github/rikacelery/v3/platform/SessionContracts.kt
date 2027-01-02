package github.rikacelery.v3.platform

/** Confine these mutable contracts to the room's serial decision path. */
class GenerationGuard(private val room: RoomId) {
    private var generation = 0L
    private var current: SessionKey? = null
    fun start(): SessionKey {
        check(generation < Long.MAX_VALUE)
        return SessionKey(room, ++generation).also { current = it }
    }
    fun accepts(session: SessionKey): Boolean = current == session
    fun invalidate(session: SessionKey) { if (current == session) current = null }
}
data class MediaGap(val sequence: Long, val reason: String)
data class WriteCheckpoint(val file: FileKey, val bytes: Long, val position: MediaPosition?, val gaps: List<MediaGap> = emptyList())
data class CutPoint(val file: FileKey, val cutId: Long, val lastSequenceInclusive: Long?, val reason: String)
data class CutReceipt(val cut: CutPoint, val checkpoint: WriteCheckpoint?, val gaps: List<MediaGap>)
sealed interface UnitResult {
    data class Written(val bytes: Long, val position: MediaPosition?) : UnitResult { init { require(bytes >= 0) } }
    data class Failed(val reason: String) : UnitResult
}
/** Tracks accepted order and writer acknowledgements. It does not perform I/O or own writer access. */
class SegmentLedger(val file: FileKey, start: Long = 0L) {
    private var nextAccepted = start
    private var nextWritten = start
    // Downloads may finish in any order. Only the next slot may be handed to the writer.
    private val ready = mutableMapOf<Long, github.rikacelery.v3.data.DownloadResult>()
    internal fun stage(sequence: Long, result: github.rikacelery.v3.data.DownloadResult) {
        check(sequence in nextWritten until nextAccepted && ready.put(sequence, result) == null)
    }
    internal fun nextReady() = ready[nextWritten]
    internal val nextSequence get() = nextWritten

    // A file cut transfers all uncommitted slots, including already downloaded bytes.
    internal fun rotate(next: FileKey): SegmentLedger {
        check(cut == null && next.session == file.session && pending.isEmpty())
        val successor = SegmentLedger(next, nextWritten)
        successor.nextAccepted = nextAccepted
        successor.ready.putAll(ready)
        ready.clear()
        nextAccepted = nextWritten
        return successor
    }

    internal fun addInitialization(count: Long) {
        check(cut == null)
        bytes += count
    }

    internal fun abandonPending(reason: String) {
        ready.clear()
        while (nextWritten < nextAccepted) complete(file.session, nextWritten, UnitResult.Failed(reason))
    }

    internal fun truncateUncommitted() {
        ready.clear()
        nextAccepted = nextWritten
    }
    private var bytes = 0L
    private var position: MediaPosition? = null
    private val gaps = mutableListOf<MediaGap>()
    private val pending = mutableMapOf<Long, UnitResult>()
    private var cut: CutPoint? = null
    private var receipt: CutReceipt? = null
    fun accept(): Long { check(cut == null); return nextAccepted++ }
    fun freeze(cutId: Long, reason: String): CutPoint = cut ?: CutPoint(file, cutId, (nextAccepted - 1).takeIf { it >= 0 }, reason).also { cut = it }
    fun complete(session: SessionKey, sequence: Long, result: UnitResult): Boolean {
        if (session != file.session || sequence < nextWritten || sequence >= nextAccepted || sequence in pending || receipt != null) return false
        ready.remove(sequence)
        pending[sequence] = result
        while (true) {
            when (val item = pending.remove(nextWritten) ?: break) {
                is UnitResult.Written -> { bytes += item.bytes; if (item.position != null) position = item.position }
                is UnitResult.Failed -> gaps.add(MediaGap(nextWritten, item.reason))
            }
            nextWritten++
        }
        return true
    }
    /** Called only after the actual writer has closed and acknowledged the file. */
    fun acknowledgeClose(session: SessionKey): CutReceipt? {
        if (session != file.session) return null
        receipt?.let { return it }
        val boundary = cut ?: return null
        if (nextWritten != nextAccepted) return null
        return CutReceipt(boundary, WriteCheckpoint(file, bytes, position, gaps.toList()), gaps.toList()).also { receipt = it }
    }
}
