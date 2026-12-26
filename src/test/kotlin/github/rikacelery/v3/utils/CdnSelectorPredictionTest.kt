package github.rikacelery.v3.utils

import github.rikacelery.v3.utils.CdnSelector.Kind.*
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertEquals(900.0, stats.estimatedMs)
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
