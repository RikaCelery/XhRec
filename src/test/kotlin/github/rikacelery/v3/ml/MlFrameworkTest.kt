package github.rikacelery.v3.ml

import github.rikacelery.v3.utils.ModelSchedule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end tests for the pure-JVM GBDT ML stack:
 *
 * Data dir is always the process working directory in production
 * (Docker WORKDIR=/config). Tests inject a temp dir via configure().
 */
class MlFrameworkTest {
    private lateinit var dir: File
    private val zone = ZoneId.systemDefault()

    /** Monday [hour]:00 local — stable temporal anchor. */
    private fun ts(hour: Int = 20, dowShiftDays: Long = 0): Long {
        val base = ZonedDateTime.of(2024, 1, 15, hour, 0, 0, 0, zone) // Monday
        return base.plusDays(dowShiftDays).toInstant().toEpochMilli()
    }

    @BeforeEach
    fun setUp() {
        dir = createTempDirectory("ml-fw").toFile()
        PredictionSampleStore.configure(dir)
        PredictionEngine.resetModels()
        ModelSchedule.reset()
    }

    @AfterEach
    fun tearDown() {
        PredictionEngine.resetModels()
        PredictionSampleStore.clear(deleteFiles = true)
        ModelSchedule.reset()
        dir.deleteRecursively()
    }

    // ── GBDT core ───────────────────────────────────────────────────────────

    @Test
    fun gbdt_regression_learns_linear_hour_signal() {
        val n = 240
        val x = Array(n) { i ->
            val h = (i % 24).toDouble()
            doubleArrayOf(h, (i % 7).toDouble())
        }
        val y = DoubleArray(n) { i -> 50.0 + (i % 24) * 8.0 }
        val model = Gbdt(task = Gbdt.Task.REGRESSION, nTrees = 40, maxDepth = 3, minLeaf = 4)
            .train(x, y, listOf("hour", "dow"))
        val gbdt = Gbdt(task = Gbdt.Task.REGRESSION)
        val predLow = gbdt.predict(model, doubleArrayOf(2.0, 1.0))
        val predHigh = gbdt.predict(model, doubleArrayOf(22.0, 1.0))
        assertTrue(predHigh > predLow + 20, "high hour should predict longer duration: low=$predLow high=$predHigh")

        val f = File(dir, "reg.json")
        Gbdt.save(model, f)
        val loaded = assertNotNull(Gbdt.load(f))
        assertEquals(model.trees.size, loaded.trees.size)
        assertTrue(abs(gbdt.predict(loaded, doubleArrayOf(22.0, 1.0)) - predHigh) < 1e-6)
    }

    @Test
    fun gbdt_binary_learns_evening_live_window() {
        val n = 200
        val x = Array(n) { i ->
            val h = (i % 24).toDouble()
            doubleArrayOf(h, if (h in 19.0..22.0) 0.8 else 0.05)
        }
        val y = DoubleArray(n) { i -> if ((i % 24) in 19..22) 1.0 else 0.0 }
        val model = Gbdt(task = Gbdt.Task.BINARY, nTrees = 35, maxDepth = 3, minLeaf = 4).train(x, y)
        val g = Gbdt(task = Gbdt.Task.BINARY)
        assertTrue(g.predict(model, doubleArrayOf(20.0, 0.8)) > 0.55)
        assertTrue(g.predict(model, doubleArrayOf(8.0, 0.05)) < 0.45)
    }

    // ── Sample store ────────────────────────────────────────────────────────

    @Test
    fun sample_store_roundtrip_schedule() {
        PredictionSampleStore.recordSchedule(
            PredictionSampleStore.ScheduleSample(
                ts = 2, roomId = 42, hour = 20, dow = 0, isWeekend = 0,
                hourHist = 0.4, weekdayHist = 0.3, weekendHist = 0.1,
                hoursSinceLast = 24.0, totalCount = 5, wentLive = 1
            )
        )
        PredictionSampleStore.flush()

        assertTrue(File(dir, "ml-schedule-samples.jsonl").exists())

        PredictionSampleStore.clear()
        PredictionSampleStore.configure(dir)
        assertEquals(1, PredictionSampleStore.scheduleCount())
        assertEquals(42L, PredictionSampleStore.scheduleSnapshot().first().roomId)
    }

    @Test
    fun schedule_engine_trains_and_peaks_at_live_hour() {
        val roomId = 999001L
        val liveHour = 21
        repeat(15) { day ->
            ModelSchedule.record(roomId, ts(liveHour, day.toLong()))
        }

        var t = 0L
        repeat(40) { day ->
            PredictionSampleStore.recordSchedule(
                PredictionSampleStore.ScheduleSample(
                    ts = ++t, roomId = roomId, hour = liveHour, dow = day % 7,
                    isWeekend = if (day % 7 >= 5) 1 else 0,
                    hourHist = 0.5, weekdayHist = 0.4, weekendHist = 0.3,
                    hoursSinceLast = 24.0, totalCount = 15, wentLive = 1
                )
            )
            for (neg in listOf(9, 14)) {
                PredictionSampleStore.recordSchedule(
                    PredictionSampleStore.ScheduleSample(
                        ts = ++t, roomId = roomId, hour = neg, dow = day % 7,
                        isWeekend = if (day % 7 >= 5) 1 else 0,
                        hourHist = 0.05, weekdayHist = 0.05, weekendHist = 0.05,
                        hoursSinceLast = 24.0, totalCount = 15, wentLive = 0
                    )
                )
            }
        }
        assertTrue(PredictionSampleStore.scheduleCount() >= 30)

        PredictionEngine.trainSchedule()
        assertTrue(PredictionEngine.status().scheduleModelReady)
        assertTrue(File(dir, "ml-schedule-model.json").exists())

        val now = ts(18)
        val pLive = assertNotNull(PredictionEngine.predictLiveProbability(roomId, liveHour, now))
        val pDead = assertNotNull(PredictionEngine.predictLiveProbability(roomId, 10, now))
        assertTrue(pLive > pDead, "live hour p=$pLive should exceed off-hour p=$pDead")

        val next = assertNotNull(PredictionEngine.nextPredictedHourMl(roomId, now))
        assertTrue(next in 18..23 || next == liveHour, "next=$next")

        val soon = assertNotNull(ModelSchedule.predictLiveSoon(roomId, lookaheadHours = 6))
        assertTrue(soon in 0.0..1.0)
    }

    @Test
    fun trainAll_writes_schedule_model_when_data_sufficient() {
        val now = ts(20)
        repeat(40) { i ->
            PredictionSampleStore.recordSchedule(
                PredictionSampleStore.ScheduleSample(
                    ts = now + i, roomId = 1L + (i % 3), hour = if (i % 3 == 0) 20 else 8,
                    dow = i % 7, isWeekend = 0,
                    hourHist = 0.3, weekdayHist = 0.2, weekendHist = 0.1,
                    hoursSinceLast = 20.0, totalCount = 10,
                    wentLive = if (i % 3 == 0) 1 else 0
                )
            )
        }
        repeat(15) { i ->
            PredictionSampleStore.recordSchedule(
                PredictionSampleStore.ScheduleSample(
                    ts = now + 1000 + i, roomId = 7L, hour = 21, dow = 1, isWeekend = 0,
                    hourHist = 0.5, weekdayHist = 0.4, weekendHist = 0.2,
                    hoursSinceLast = 24.0, totalCount = 20, wentLive = 1
                )
            )
        }

        PredictionEngine.trainAll()
        val s = PredictionEngine.status()
        assertTrue(s.scheduleModelReady)
        assertTrue(s.scheduleSamples >= 30)
        assertTrue(File(dir, "ml-schedule-model.json").exists())
    }

    @Test
    fun onRoomWentLive_records_positive_and_negatives() {
        val roomId = 55L
        val before = PredictionSampleStore.scheduleCount()
        ModelSchedule.record(roomId, ts(20))
        val after = PredictionSampleStore.scheduleCount()
        assertEquals(before + 3, after)
        val snaps = PredictionSampleStore.scheduleSnapshot().takeLast(3)
        assertTrue(snaps.any { it.wentLive == 1 && it.hour == 20 })
        assertTrue(snaps.any { it.wentLive == 0 })
    }

    @Test
    fun future_hours_use_saturday_and_elapsed_time_after_friday_midnight() {
        val friday = ts(23, 4)
        ModelSchedule.record(42, ts(22, 4))
        // Score high only on weekends at least 1.5 hours after the last broadcast.
        val tree = Gbdt.Tree(listOf(
            Gbdt.Node(feature = 2, threshold = 0.5, left = 2, right = 1, isLeaf = false),
            Gbdt.Node(feature = 7, threshold = 1.5, left = 2, right = 3, isLeaf = false),
            Gbdt.Node(value = -5.0),
            Gbdt.Node(value = 5.0)
        ))
        val model = Gbdt.Model("BINARY", 0.0, 1.0, listOf(tree))
        Gbdt.save(model, File(dir, "ml-schedule-model.json"))
        PredictionEngine.loadModels()

        assertTrue(assertNotNull(PredictionEngine.predictLiveProbability(42, 0, friday)) < 0.01)
        assertTrue(assertNotNull(PredictionEngine.predictLiveSoonMl(42, 2, friday)) > 0.99)
        assertEquals(0, PredictionEngine.nextPredictedHourMl(42, friday))
    }

    @Test
    fun switching_to_empty_directory_discards_previous_samples() {
        ModelSchedule.record(42, ts())
        assertEquals(3, PredictionSampleStore.scheduleCount())
        PredictionSampleStore.configure(File(dir, "empty"))
        assertEquals(0, PredictionSampleStore.scheduleCount())
        PredictionSampleStore.clear(deleteFiles = true)
        ModelSchedule.record(42, ts())
        assertEquals(0, PredictionSampleStore.scheduleCount())
    }

    @Test
    fun training_features_use_only_previous_broadcasts() {
        ModelSchedule.record(42, ts(20))
        ModelSchedule.record(42, ts(21, 1))
        val samples = PredictionSampleStore.scheduleSnapshot()
        assertTrue(samples.take(3).all { it.totalCount == 0 && it.hourHist == 0.0 })
        assertTrue(samples.takeLast(3).all { it.totalCount == 1 && it.hoursSinceLast == 25.0 })
        assertEquals(0.0, samples[3].hourHist)
    }
}
