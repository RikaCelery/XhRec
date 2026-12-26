package github.rikacelery.v3.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class PredictionStore(
    private val filePath: String = "xhrec-predictions.json",
    private val appScope: CoroutineScope,
    private val saveIntervalMs: Long = 60_000,
    private val selectors: List<CdnSelector> = emptyList(),
    val history: ScheduleHistory = ScheduleHistory()
) {
    private val logger = LoggerFactory.getLogger("PredictionStore")
    private val file = File(filePath).absoluteFile
    private val saveMutex = Mutex()
    private var saveJob: Job? = null
    private var inactivePools = emptyMap<String, JsonElement>()

    init {
        require(selectors.distinctBy { it.pool }.size == selectors.size) { "Duplicate CDN pool name" }
        load()
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            val pools = root["cdnPools"] as? JsonObject ?: JsonObject(emptyMap())
            val savedPools = pools.toMutableMap()
            // The single-pool format predates platform adapters and belongs to xhamsterlive.
            (root["cdn"] as? JsonObject)?.let { savedPools.putIfAbsent("xhamsterlive", it) }
            for (selector in selectors) {
                (savedPools.remove(selector.pool) as? JsonObject)?.let { selector.importState(it.toString()) }
            }
            inactivePools = savedPools
            (root["scheduleHistory"] as? JsonObject)?.let { history.importState(it.toString()) }
            (root["modelSchedule"] as? JsonObject)?.let { ModelSchedule.importState(it.toString()) }
        } catch (e: Exception) {
            logger.warn("Failed to load prediction data from {}", file, e)
        }
    }

    suspend fun save() = saveMutex.withLock {
        try {
            withContext(Dispatchers.IO) {
                history.cleanup()
                ModelSchedule.cleanup()
                val payload = buildJsonObject {
                    put("cdnPools", buildJsonObject {
                        inactivePools.forEach { (name, state) -> put(name, state) }
                        selectors.forEach { put(it.pool, Json.parseToJsonElement(it.exportState())) }
                    })
                    put("scheduleHistory", Json.parseToJsonElement(history.exportState()))
                    put("modelSchedule", Json.parseToJsonElement(ModelSchedule.exportState()))
                }
                val dir = file.parentFile.toPath()
                Files.createDirectories(dir)
                val tmp = Files.createTempFile(dir, "xhrec-predictions-", ".tmp")
                try {
                    Files.writeString(tmp, payload.toString())
                    try {
                        Files.move(tmp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(tmp, file.toPath(), REPLACE_EXISTING)
                    }
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to save prediction data to {}", file, e)
        }
    }

    fun start() {
        if (saveJob != null) return
        saveJob = appScope.launch {
            while (true) {
                delay(saveIntervalMs)
                save()
            }
        }
    }

    suspend fun stop() {
        saveJob?.cancelAndJoin()
        saveJob = null
        save()
    }
}
