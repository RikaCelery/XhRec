package github.rikacelery.v3.utils

import org.junit.jupiter.api.BeforeEach
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.ZonedDateTime
import java.time.ZoneId
import kotlin.test.*

class PersistenceTest {

    private val systemZone = ZoneId.systemDefault()
    private val room1 = 1001L
    private val now = ZonedDateTime.of(2024, 1, 15, 10, 30, 0, 0, systemZone)
        .toInstant().toEpochMilli()

    @BeforeEach
    fun setUp() {
        ModelSchedule.reset()
    }

    @TempDir
    lateinit var directory: File

    @Test
    fun predictionStore_restores_each_pool_and_preserves_inactive_pools() = runTest {
        val path = File(directory, "xhrec-predictions.json").path
        val first = CdnSelector("first")
        val second = CdnSelector("second")
        val store = PredictionStore(path, this, selectors = listOf(first, second))
        first.acquire(CdnSelector.Kind.SEGMENT, listOf("shared.host")).success(1_048_576)
        second.recordFailure("shared.host", CdnSelector.Kind.PLAYLIST)
        store.stop()

        val restored = CdnSelector("first")
        PredictionStore(path, this, selectors = listOf(restored)).stop()
        assertEquals(CdnSelector.Kind.SEGMENT, restored.snapshot().single().kind)
        assertTrue(restored.snapshot().single().estimatedMs!! > 0)

        val reactivated = CdnSelector("second")
        PredictionStore(path, this, selectors = listOf(reactivated))
        val host = reactivated.snapshot().single()
        assertEquals(CdnSelector.Kind.PLAYLIST, host.kind)
        assertTrue(host.cooling)
    }

    @Test
    fun modelSchedule_export_import_roundtrip() {
        // Record schedule data
        repeat(3) { ModelSchedule.record(room1, now) }
        val later = ZonedDateTime.of(2024, 1, 15, 14, 0, 0, 0, systemZone).toInstant().toEpochMilli()
        ModelSchedule.record(room1, later)

        // Export
        val json = ModelSchedule.exportState()
        assertTrue(json.isNotBlank(), "Export should not be blank")

        // Reset and import
        ModelSchedule.reset()
        ModelSchedule.importState(json)

        // Verify
        val snapshot = ModelSchedule.snapshot(room1)
        assertNotNull(snapshot, "Room should be restored")
        assertEquals(4, snapshot.totalCount, "Total count should be restored")
        assertEquals(10, snapshot.topHours[0].first, "Top hour should be restored")
    }

    @Test
    fun modelSchedule_keeps_hour_distribution() {
        // Record mostly at hour 10, some at hour 14
        repeat(3) { ModelSchedule.record(room1, now) } // 10:30
        val later = ZonedDateTime.of(2024, 1, 15, 14, 0, 0, 0, systemZone).toInstant().toEpochMilli()
        ModelSchedule.record(room1, later) // 14:00

        val json = ModelSchedule.exportState()
        ModelSchedule.reset()
        ModelSchedule.importState(json)

        val dist = ModelSchedule.getDistribution(room1)!!
        assertEquals(3.0 / 4.0, dist[10], 0.01, "Hour 10 should have 75%")
        assertEquals(1.0 / 4.0, dist[14], 0.01, "Hour 14 should have 25%")
    }
}
