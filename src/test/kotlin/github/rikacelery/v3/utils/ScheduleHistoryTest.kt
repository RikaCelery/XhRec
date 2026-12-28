package github.rikacelery.v3.utils

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScheduleHistoryTest {
    @Test
    fun `exclusive private p2p statuses are recorded as open p2p not closed`() {
        val history = ScheduleHistory()
        for (status in listOf("p2p", "p2pVoice")) {
            val code = history.code(status)
            assertEquals(ScheduleHistory.CODE_P2P, code, status)
            assertTrue(history.isOpen(code), status)
        }
    }

    @Test
    fun occupancySurvivesRestartAndExcludesUnknownSlots(@TempDir dir: File) = runTest {
        val path = File(dir, "predictions.json").path
        val store = PredictionStore(path, this)
        val now = System.currentTimeMillis()
        val statuses = mapOf(1L to "LIVE", 2L to "OFFLINE", 3L to "UNKNOWN")
        assertTrue(store.history.sample(statuses, now))
        store.save()

        val restored = PredictionStore(path, this).history
        val slot = restored.slotOf(now)
        assertEquals('1', restored.history(1, now = now).single().slots[slot])
        assertEquals('0', restored.history(2, now = now).single().slots[slot])
        assertTrue(restored.history(3, now = now).isEmpty())
        assertTrue(restored.forecast(1, now = now).all { day -> day.slots.all { it == 1.0 } })
        assertTrue(restored.forecast(2, now = now).all { day -> day.slots.all { it == 0.0 } })
    }
}
