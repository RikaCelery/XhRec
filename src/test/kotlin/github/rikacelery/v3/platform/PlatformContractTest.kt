package github.rikacelery.v3.platform

import kotlinx.coroutines.test.runTest
import kotlin.test.*
import org.junit.jupiter.api.Test

class PlatformContractTest {
    private val platform = PlatformId("mock")
    private val channel = ChannelKey(platform, "42")
    private val episode = EpisodeKey(channel, "live-1")
    private val timeline = TimelineKey(episode, "one")
    private fun pos(n: Int) = MediaPosition(timeline, n.toString())

    private val positioning = object : Positioning {
        override fun compare(a: MediaPosition, b: MediaPosition): PositionOrder {
            if (a.timeline != b.timeline) return PositionOrder.INCOMPARABLE
            return when { a.value.toInt() < b.value.toInt() -> PositionOrder.BEFORE; a.value == b.value -> PositionOrder.EQUAL; else -> PositionOrder.AFTER }
        }
        override fun align(previous: MediaPosition, next: MediaWindow): Alignment =
            next.units.firstOrNull { it.position?.value?.toInt() == previous.value.toInt() + 1 }?.position?.let { Alignment.Successor(it) } ?: Alignment.Unknown
    }
    private val segmented = object : SegmentedDriver {
        override val positioning = this@PlatformContractTest.positioning
        override suspend fun fetch(resource: ResourceRef) = resource.value.encodeToByteArray()
        override suspend fun readWindow(after: MediaPosition?) = MediaWindow((1..3).map { MediaUnit(ResourceRef("secret-$it"), pos(it), "$it") })
    }
    private val continuous = object : ContinuousDriver {
        override suspend fun open(): StreamReader = object : StreamReader {
            var read = false
            override suspend fun read(): ByteArray? = if (read) null else "live".toByteArray().also { read = true }
            override suspend fun close() {}
        }
    }
    private fun adapter(driver: MediaDriver, capabilities: SourceCapabilities) = object : PlatformAdapter {
        override val id = platform
        override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), "name") }
        override val media = MediaSourceResolver { SourceResult.Available(MediaSource(ResourceRef("secret"), driver, capabilities, if (driver is SegmentedDriver) timeline else null)) }
    }

    @Test fun `identity and registry isolate platforms`() {
        assertNotEquals(channel, ChannelKey(PlatformId("other"), "42"))
        assertEquals(ChannelRef(channel, "old").key, ChannelRef(channel, "new").key)
        val a = adapter(continuous, SourceCapabilities())
        assertSame(a, PlatformRegistry(listOf(a)).require(platform))
        assertFailsWith<IllegalArgumentException> { PlatformRegistry(listOf(a, a)) }
        assertFailsWith<IllegalArgumentException> { AccessRequest(channel, episode, setOf(AccountRef(PlatformId("other"), "42")), 1, 1) }
        assertEquals("ResourceRef(<redacted>)", ResourceRef("private").toString())
    }

    @Test fun `segmented mock workflow drains in order and resumes only with proof`() = runTest {
        val a = adapter(segmented, SourceCapabilities(completeUnits = true, stablePositions = true, independentlyDecodable = true))
        val ref = a.channels.resolve("42")
        val source = (a.media.resolve(SourceRequest(ref.key, "best")) as SourceResult.Available).source
        assertIs<NegotiationResult.Accepted>(CapabilityNegotiator.negotiate(source, WriterCapabilities(unitCut = true, independentFiles = true), RecordingRequirements(requireResume = true)))
        val guard = GenerationGuard(RoomId(1))
        val session = guard.start()
        val ledger = SegmentLedger(FileKey(session, 0))
        val window = segmented.readWindow(null)
        val seq = window.units.map { ledger.accept() }
        val cut = ledger.freeze(7, "status")
        assertEquals(2L, cut.lastSequenceInclusive)
        assertTrue(ledger.complete(session, seq[2], UnitResult.Written(3, pos(3))))
        assertTrue(ledger.complete(session, seq[0], UnitResult.Written(1, pos(1))))
        assertNull(ledger.acknowledgeClose(session))
        assertTrue(ledger.complete(session, seq[1], UnitResult.Failed("missing")))
        val receipt = assertNotNull(ledger.acknowledgeClose(session))
        val checkpoint = assertNotNull(receipt.checkpoint)
        assertEquals(4L, checkpoint.bytes)
        assertEquals(listOf(MediaGap(1, "missing")), receipt.gaps)
        assertEquals(pos(3), checkpoint.position)
        val next = MediaWindow(listOf(MediaUnit(ResourceRef("next"), pos(4))))
        assertEquals(ResumeDecision.ResumeAt(pos(4)), ResumePlanner.plan(source, receipt.checkpoint, next))
        assertIs<ResumeDecision.Restart>(ResumePlanner.plan(source.copy(timeline = timeline.copy(continuity = "new")), receipt.checkpoint, next))
        val newer = guard.start()
        assertFalse(guard.accepts(session))
        assertTrue(guard.accepts(newer))
        assertFalse(ledger.complete(newer, 0, UnitResult.Written(1, pos(1))))
    }

    @Test fun `fixed address workflow requires explicit fallback`() = runTest {
        val a = adapter(continuous, SourceCapabilities())
        assertNull(a.broadcasts)
        val ref = a.channels.resolve("42")
        val source = (a.media.resolve(SourceRequest(ref.key, "source")) as SourceResult.Available).source
        val writer = WriterCapabilities(rawArchive = true)
        assertIs<NegotiationResult.Rejected>(CapabilityNegotiator.negotiate(source, writer, RecordingRequirements()))
        val result = CapabilityNegotiator.negotiate(source, writer, RecordingRequirements(allowedCuts = setOf(CutPrecision.RECONNECT), allowedOutputs = setOf(OutputMode.RAW_ARCHIVE)))
        val caps = assertIs<NegotiationResult.Accepted>(result).capabilities
        assertEquals(CutPrecision.RECONNECT, caps.cut)
        assertFalse(caps.exactResume)
        val reader = (source.driver as ContinuousDriver).open()
        assertEquals("live", reader.read()!!.decodeToString())
        assertNull(reader.read())
        reader.close()
        assertIs<ResumeDecision.Restart>(ResumePlanner.plan(source, null, MediaWindow(emptyList())))
    }

    @Test fun `media windows compare by value without exposing resources`() {
        val a = MediaWindow(listOf(MediaUnit(ResourceRef("secret"))))
        val b = MediaWindow(listOf(MediaUnit(ResourceRef("secret"))))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a.toString().contains("secret"))
        assertEquals(setOf(CutPrecision.COMPLETE_UNIT, CutPrecision.RECONNECT), CutPrecision.entries.toSet())
    }
}
