package github.rikacelery.v3.ml

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Ring-buffer sample store for ML training.
 * Persisted under the process working directory (Docker WORKDIR=/config).
 *
 * Files:
 *   - ml-schedule-samples.jsonl
 */
object PredictionSampleStore {
    private val logger = LoggerFactory.getLogger(PredictionSampleStore::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    var dataDir: File = File(".")
        private set

    private const val MAX_SCHEDULE = 8000

    private val scheduleSamples = ArrayDeque<ScheduleSample>()
    private var scheduleDirty = 0

    @Serializable
    data class ScheduleSample(
        val ts: Long,
        val roomId: Long,
        val hour: Int,
        val dow: Int,
        val isWeekend: Int,
        val hourHist: Double,
        val weekdayHist: Double,
        val weekendHist: Double,
        val hoursSinceLast: Double,
        val totalCount: Int,
        /** 1 if room went live in this hour slot (positive example). */
        val wentLive: Int
    )

    @Volatile internal var configured = false
        private set

    @Synchronized
    fun configure(dir: File) {
        configured = false
        dataDir = dir
        dir.mkdirs()
        loadAll()
        configured = true
    }

    /** Clear in-memory samples (tests). Does not delete files unless [deleteFiles]. */
    @Synchronized
    fun clear(deleteFiles: Boolean = false) {
        scheduleSamples.clear()
        scheduleDirty = 0
        if (deleteFiles && configured) {
            scheduleFile().delete()
            configured = false
        }
    }

    @Synchronized
    fun loadAll() {
        loadSchedule()
    }

    @Synchronized
    fun recordSchedule(sample: ScheduleSample) {
        if (!configured) return
        scheduleSamples.add(sample)
        while (scheduleSamples.size > MAX_SCHEDULE) scheduleSamples.removeFirst()
        if (++scheduleDirty >= 20) {
            scheduleDirty = 0
            persistSchedule()
        }
    }

    @Synchronized
    fun scheduleSnapshot(): List<ScheduleSample> = scheduleSamples.toList()

    @Synchronized
    fun scheduleCount(): Int = scheduleSamples.size

    @Synchronized
    fun flush() {
        if (!configured) return
        persistSchedule()
    }

    private fun scheduleFile() = File(dataDir, "ml-schedule-samples.jsonl")

    private fun loadSchedule() {
        scheduleSamples.clear()
        scheduleDirty = 0
        val f = scheduleFile()
        if (!f.exists()) return
        try {
            val lines = f.readLines().filter { it.isNotBlank() }
            val take = lines.takeLast(MAX_SCHEDULE)
            take.forEach { line ->
                try {
                    scheduleSamples.add(json.decodeFromString(ScheduleSample.serializer(), line))
                } catch (_: Exception) { }
            }
            logger.info("Loaded {} schedule ML samples from {}", scheduleSamples.size, f.absolutePath)
        } catch (e: Exception) {
            logger.warn("Failed to load schedule samples: {}", e.message, e)
        }
    }

    @Synchronized
    private fun persistSchedule() {
        try {
            dataDir.mkdirs()
            val f = scheduleFile()
            val tmp = File(dataDir, "ml-schedule-samples.jsonl.tmp")
            tmp.writeText(scheduleSamples.joinToString("\n") { json.encodeToString(ScheduleSample.serializer(), it) } +
                if (scheduleSamples.isNotEmpty()) "\n" else "")
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            logger.warn("Failed to persist schedule samples: {}", e.message, e)
        }
    }
}
