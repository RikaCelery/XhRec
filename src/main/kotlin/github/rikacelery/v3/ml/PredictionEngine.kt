package github.rikacelery.v3.ml

import github.rikacelery.v3.utils.ModelSchedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

/**
 * In-process LightGBM-style prediction engine for:
 *  - Model go-live binary classification (per hour slot)
 *
 * Samples + models are written relative to the process working directory
 * (Docker WORKDIR is /config, so files land on the config mount automatically).
 * Cold-start: returns null so callers keep histogram heuristics.
 */
object PredictionEngine {
    private val logger = LoggerFactory.getLogger(PredictionEngine::class.java)

    private const val MIN_SCHEDULE_SAMPLES = 30

    private val scheduleModel = AtomicReference<Gbdt.Model?>(null)

    @Volatile private var trainJob: Job? = null
    @Volatile private var dataDir: File = File("/config")

    private val scheduleFeatureNames = listOf(
        "hour", "dow", "is_weekend", "room_hash",
        "hour_hist", "weekday_hist", "weekend_hist",
        "hours_since_last", "total_count_log"
    )

    fun start(scope: CoroutineScope, dir: File = File("."), trainIntervalMs: Long = 30 * 60_000L) {
        dataDir = dir
        dataDir.mkdirs()
        PredictionSampleStore.configure(dataDir)
        loadModels()
        trainJob?.cancel()
        trainJob = scope.launch {
            // initial train shortly after boot if enough samples
            delay(15_000)
            while (isActive) {
                try {
                    withContext(Dispatchers.IO) { trainAll() }
                } catch (e: Exception) {
                    logger.warn("ML train failed: {}", e.message, e)
                }
                delay(trainIntervalMs)
            }
        }
        logger.info("PredictionEngine started (dataDir={}, trainEvery={}ms)", dataDir.absolutePath, trainIntervalMs)
    }

    suspend fun stop() {
        trainJob?.cancelAndJoin()
        trainJob = null
        PredictionSampleStore.flush()
        // models already on disk after train; flush samples
    }

    /** Always cwd (Docker WORKDIR=/config). Kept for callers. */
    fun resolveDataDir(): File = File(".")

    /** Test / manual reset of in-memory models (does not delete sample files). */
    fun resetModels() {
        scheduleModel.set(null)
    }

    // ── Sample collection ───────────────────────────────────────────────────

    internal fun onRoomWentLive(roomId: Long, startTime: Long, history: ModelSchedule.History) {
        val zdt = Instant.ofEpochMilli(startTime).atZone(ZoneId.systemDefault())
        val hour = zdt.hour
        val dow = zdt.dayOfWeek.value - 1
        val isWeekend = if (zdt.dayOfWeek.value >= 6) 1 else 0
        val raw = history.raw
        val hourHist = history.all?.getOrNull(hour) ?: 0.0
        val weekdayHist = history.weekday?.getOrNull(hour) ?: 0.0
        val weekendHist = history.weekend?.getOrNull(hour) ?: 0.0
        val hoursSince = if (raw != null && raw.lastStartTime > 0) {
            ((startTime - raw.lastStartTime).toDouble() / 3_600_000.0).coerceIn(0.0, 720.0)
        } else 48.0
        val total = raw?.totalCount?.toInt() ?: 0

        // Positive at live hour
        PredictionSampleStore.recordSchedule(
            PredictionSampleStore.ScheduleSample(
                ts = startTime, roomId = roomId, hour = hour, dow = dow, isWeekend = isWeekend,
                hourHist = hourHist, weekdayHist = weekdayHist, weekendHist = weekendHist,
                hoursSinceLast = hoursSince, totalCount = total, wentLive = 1
            )
        )
        // Weak negatives: two other hours same day (helps binary model)
        val negHours = listOf((hour + 6) % 24, (hour + 12) % 24)
        for (nh in negHours) {
            PredictionSampleStore.recordSchedule(
                PredictionSampleStore.ScheduleSample(
                    ts = startTime, roomId = roomId, hour = nh, dow = dow, isWeekend = isWeekend,
                    hourHist = history.all?.getOrNull(nh) ?: 0.0,
                    weekdayHist = history.weekday?.getOrNull(nh) ?: 0.0,
                    weekendHist = history.weekend?.getOrNull(nh) ?: 0.0,
                    hoursSinceLast = hoursSince, totalCount = total, wentLive = 0
                )
            )
        }
    }

    // ── Inference ───────────────────────────────────────────────────────────

    /**
     * Probability that [roomId] goes live at [hour] (0-23). Null if model not ready.
     */
    fun predictLiveProbability(roomId: Long, hour: Int, now: Long = System.currentTimeMillis()): Double? {
        val model = scheduleModel.get() ?: return null
        return predict(model, ModelSchedule.history(roomId), roomId, hour, now)
    }

    private val classifier = Gbdt(task = Gbdt.Task.BINARY)

    private fun predict(model: Gbdt.Model, history: ModelSchedule.History, roomId: Long, hour: Int, now: Long): Double {
        val vec = scheduleFeatureVector(history, roomId, hour, now)
        return classifier.predict(model, vec).coerceIn(0.0, 1.0)
    }

    fun predictLiveSoonMl(roomId: Long, lookaheadHours: Int = 2, now: Long = System.currentTimeMillis()): Double? {
        val model = scheduleModel.get() ?: return null
        val history = ModelSchedule.history(roomId)
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        var p = 0.0
        var any = false
        for (i in 0 until minOf(24, lookaheadHours)) {
            // Advance by elapsed hours so DST gaps are skipped and repeated hours are distinct.
            val candidate = zdt.plusHours(i.toLong())
            val ph = predict(model, history, roomId, candidate.hour, candidate.toInstant().toEpochMilli())
            p += ph
            any = true
        }
        return if (any) p.coerceAtMost(1.0) else null
    }

    fun nextPredictedHourMl(roomId: Long, now: Long = System.currentTimeMillis()): Int? {
        val model = scheduleModel.get() ?: return null
        val history = ModelSchedule.history(roomId)
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        var bestHour: Int? = null
        var best = 0.0
        for (offset in 0 until 24) {
            val candidate = zdt.plusHours(offset.toLong())
            val h = candidate.hour
            val p = predict(model, history, roomId, h, candidate.toInstant().toEpochMilli())
            if (p > best) {
                best = p
                bestHour = h
            }
        }
        return if (best > 0.08) bestHour else null
    }

    data class Status(
        val dataDir: String,
        val scheduleSamples: Int,
        val scheduleModelReady: Boolean,
        val scheduleTrees: Int
    )

    fun status(): Status = Status(
        dataDir = PredictionSampleStore.dataDir.absolutePath,
        scheduleSamples = PredictionSampleStore.scheduleCount(),
        scheduleModelReady = scheduleModel.get() != null,
        scheduleTrees = scheduleModel.get()?.trees?.size ?: 0
    )

    // ── Training ────────────────────────────────────────────────────────────

    @Synchronized
    fun trainAll() {
        trainSchedule()
        PredictionSampleStore.flush()
    }

    fun trainSchedule() {
        val samples = PredictionSampleStore.scheduleSnapshot()
        if (samples.size < MIN_SCHEDULE_SAMPLES) {
            logger.debug("Schedule train skip: {} < {} samples", samples.size, MIN_SCHEDULE_SAMPLES)
            return
        }
        val pos = samples.count { it.wentLive == 1 }
        if (pos < 10) {
            logger.debug("Schedule train skip: only {} positives", pos)
            return
        }
        val x = Array(samples.size) { i ->
            val s = samples[i]
            doubleArrayOf(
                s.hour.toDouble(),
                s.dow.toDouble(),
                s.isWeekend.toDouble(),
                roomHash(s.roomId),
                s.hourHist,
                s.weekdayHist,
                s.weekendHist,
                s.hoursSinceLast,
                kotlin.math.ln((s.totalCount + 1).toDouble())
            )
        }
        val y = DoubleArray(samples.size) { samples[it].wentLive.toDouble() }
        val model = Gbdt(
            task = Gbdt.Task.BINARY,
            nTrees = 40,
            maxDepth = 4,
            learningRate = 0.08,
            minLeaf = 6
        ).train(x, y, scheduleFeatureNames)
        scheduleModel.set(model)
        Gbdt.save(model, File(PredictionSampleStore.dataDir, "ml-schedule-model.json"))
        logger.info("Schedule GBDT trained: samples={}, pos={}, trees={}", samples.size, pos, model.trees.size)
    }

    internal fun loadModels() {
        val model = Gbdt.load(File(PredictionSampleStore.dataDir, "ml-schedule-model.json"))
        scheduleModel.set(model)
        model?.let {
            logger.info("Loaded schedule model ({} trees)", it.trees.size)
        }
    }

    // ── Feature helpers ─────────────────────────────────────────────────────
    private fun scheduleFeatureVector(history: ModelSchedule.History, roomId: Long, hour: Int, now: Long): DoubleArray {
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        val raw = history.raw
        val hourHist = history.all?.getOrNull(hour) ?: 0.0
        val weekdayHist = history.weekday?.getOrNull(hour) ?: 0.0
        val weekendHist = history.weekend?.getOrNull(hour) ?: 0.0
        val hoursSince = if (raw != null && raw.lastStartTime > 0) {
            ((now - raw.lastStartTime).toDouble() / 3_600_000.0).coerceIn(0.0, 720.0)
        } else 48.0
        val totalCount = raw?.totalCount ?: 0L
        return doubleArrayOf(
            hour.toDouble(),
            (zdt.dayOfWeek.value - 1).toDouble(),
            if (zdt.dayOfWeek.value >= 6) 1.0 else 0.0,
            roomHash(roomId),
            hourHist,
            weekdayHist,
            weekendHist,
            hoursSince,
            kotlin.math.ln((totalCount + 1).toDouble())
        )
    }

    private fun roomHash(roomId: Long): Double =
        (roomId and 0x7fffffffL).toDouble() % 10007
}
