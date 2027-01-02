package github.rikacelery.v3.utils

import github.rikacelery.v3.utils.CdnSelector.Kind.*
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CdnSelectorPredictionTest {
    private var now = 0L
    private val selector = CdnSelector("pool", { now }, { now * 1_000_000 })
    private val hosts = listOf("a", "b")

    private fun sample(kind: CdnSelector.Kind, host: String, millis: Long, bytes: Long = 1_048_576) {
        selector.acquire(kind, listOf(host)).use {
            now += millis
            it.success(bytes)
        }
    }

    @Test
    fun segmentScoresNormalizeBytesAndKeepLatencySeparate() {
        sample(SEGMENT, "a", 100, 262_144)
        sample(SEGMENT, "b", 200)
        sample(PLAYLIST, "a", 10)
        sample(PLAYLIST, "b", 50)
        sample(MASTER, "a", 100)
        sample(MASTER, "b", 50)
        selector.acquire(SEGMENT, hosts).use { assertEquals("b", it.host) }
        selector.acquire(PLAYLIST, hosts).use { assertEquals("a", it.host) }
        selector.acquire(MASTER, hosts).use { assertEquals("b", it.host) }
        sample(SEGMENT, "a", 200)
        assertEquals(350.0, selector.snapshot().first { it.kind == SEGMENT && it.host == "a" }.estimatedMs)
    }

    @Test
    fun inFlightRequestsDivertTrafficBeforeTheFastHostTimesOut() {
        sample(SEGMENT, "a", 90)
        sample(SEGMENT, "b", 150)
        selector.acquire(SEGMENT, hosts).use { outstanding ->
            assertEquals("a", outstanding.host)
            selector.acquire(SEGMENT, hosts).use { assertEquals("b", it.host) }
        }
        selector.acquire(SEGMENT, hosts).use { assertEquals("a", it.host) }
    }

    @Test
    fun sustainedSlowdownUpdatesEstimateWithoutEnteringCooldown() {
        sample(SEGMENT, "a", 100)
        repeat(5) { sample(SEGMENT, "a", 900) }
        val stats = selector.snapshot().single()
        assertFalse(stats.cooling)
        assertEquals(0L, stats.totalErrors)
        assertTrue(assertNotNull(stats.estimatedMs) in 890.0..900.0)
    }

    @Test
    fun smallSegmentSuccessUpdatesHealthAndLatencyButPreservesThroughput() {
        sample(SEGMENT, "a", 200)
        selector.recordFailure("a", SEGMENT)
        sample(SEGMENT, "a", 40, 800)
        sample(SEGMENT, "a", 40, 32_767)
        val stat = selector.snapshot().single()
        assertEquals(200.0, stat.estimatedMs)
        assertFalse(stat.cooling)
        assertEquals(0, stat.consecutiveFailures)
        assertEquals(3L, stat.totalSuccesses)
        assertEquals(0, stat.inFlight)
        val histogram = StringBuilder()
        assertNotNull(stat.segmentDuration).appendSeries(histogram, "fetch", "host=\"a\"")
        assertTrue("fetch_count{host=\"a\"} 3" in histogram.toString())

        sample(SEGMENT, "b", 40, 800)
        assertNull(selector.snapshot().single { it.host == "b" }.estimatedMs)
        // A host which has served only tiny files cannot monopolize cold-start exploration.
        val picks = List(4) { selector.acquire(SEGMENT, hosts).use { it.host } }
        assertEquals(hosts.toSet(), picks.toSet())
        sample(SEGMENT, "b", 8, 32_768)
        assertEquals(256.0, selector.snapshot().single { it.host == "b" }.estimatedMs)
    }

    @Test
    fun transientSpikeIsSmoothedAndSuccessfulExplorationAcceleratesRecovery() {
        sample(SEGMENT, "a", 150)
        sample(SEGMENT, "b", 200)
        sample(SEGMENT, "a", 3000)
        val peak = assertNotNull(selector.snapshot().single { it.host == "a" }.estimatedMs)
        assertTrue(peak in 1860.0..2288.0)
        repeat(16) { selector.acquire(SEGMENT, hosts).use { assertEquals("b", it.host) } }
        selector.acquire(SEGMENT, hosts).use {
            assertEquals("a", it.host)
            now += 150
            it.success(1_048_576)
        }
        assertEquals((peak + 150) / 2, selector.snapshot().single { it.host == "a" }.estimatedMs)
    }

    @Test
    fun consecutiveFailuresBackOffAcrossRestartAndSuccessResetsDelay() {
        var pool = selector
        fun failAndCheck(delay: Long) {
            pool.recordFailure("a", SEGMENT)
            now += delay - 1
            assertTrue(pool.snapshot().single().cooling)
            now++
            assertFalse(pool.snapshot().single().cooling)
        }
        failAndCheck(5_000)
        failAndCheck(15_000)
        pool.recordFailure("a", SEGMENT)
        val saved = pool.exportState()
        pool = CdnSelector("pool", { now }, { now * 1_000_000 })
        pool.importState(saved)
        now += 29_999
        assertTrue(pool.snapshot().single().cooling)
        now++
        assertFalse(pool.snapshot().single().cooling)
        failAndCheck(60_000)
        failAndCheck(60_000)
        pool.acquire(SEGMENT, listOf("a")).success(800)
        failAndCheck(5_000)
    }

    @Test
    fun coldStartSpreadsConcurrentRequestsAndCompletesOnce() {
        selector.acquire(SEGMENT, hosts).use { first ->
            selector.acquire(SEGMENT, hosts).use { second ->
                assertEquals("a", first.host)
                assertEquals("b", second.host)
                second.close()
                second.failure()
                first.success(1024)
                first.failure()
            }
        }
        val snapshots = selector.snapshot()
        assertTrue(snapshots.all { it.inFlight == 0 && it.totalErrors == 0L })
        assertEquals(1L, snapshots.sumOf { it.totalSuccesses })
    }

    @Test
    fun cooldownIsScopedAndAllCoolingHostsRemainUsable() {
        selector.recordFailure("a", PLAYLIST)
        sample(SEGMENT, "a", 100)
        selector.acquire(PLAYLIST, hosts).use { assertEquals("b", it.host) }
        now++
        selector.recordFailure("b", PLAYLIST)
        selector.acquire(PLAYLIST, hosts).use { assertEquals("a", it.host) }
        now += 30_000
        assertFalse(selector.snapshot().any { it.cooling })
        // Both cold hosts are available again. The least recently tried goes first.
        selector.acquire(PLAYLIST, hosts).use { assertEquals("b", it.host) }
    }

    @Test
    fun slowHostsGetAnotherChance() {
        sample(SEGMENT, "a", 1000)
        sample(SEGMENT, "b", 100)
        repeat(17) { selector.acquire(SEGMENT, hosts).use { assertEquals("b", it.host) } }
        selector.acquire(SEGMENT, hosts).use { assertEquals("a", it.host) }
    }

    @Test
    fun persistenceIsScopedAndOmitsOutstandingRequests() {
        sample(SEGMENT, "a", 100)
        selector.recordFailure("a", PLAYLIST)
        selector.acquire(SEGMENT, hosts).use {
            val json = selector.exportState()
            val restored = CdnSelector("pool", { now })
            restored.importState(json)
            assertEquals(json, restored.exportState())
            assertTrue(restored.snapshot().all { it.inFlight == 0 })
            assertTrue(CdnSelector("other").apply { importState(json) }.snapshot().isEmpty())
        }
    }

    @Test
    fun legacyStateIgnoresInvalidEstimatesAndMixedDurations() {
        selector.importState("""{"stats":{
            "a":{"globalEwma":10,"probeDurationMs":-1},
            "b":{"probeDurationMs":"NaN"},
            "c":{"probeDurationMs":"Infinity"},
            "d":{"probeDurationMs":200,"playlistCooldownUntil":500}
        }}""")
        val restored = selector.snapshot().single()
        assertEquals(PLAYLIST, restored.kind)
        assertTrue(restored.cooling)
        sample(PLAYLIST, "d", 100)
        assertEquals(125.0, selector.snapshot().single().estimatedMs)
    }
}
