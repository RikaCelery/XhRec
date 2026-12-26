package github.rikacelery.v3.utils

import github.rikacelery.v3.core.PipelineMetrics
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Optional adapter capability for pool-scoped persistence and metrics. */
interface CdnSelectorProvider {
    val cdnSelector: CdnSelector
}

/** Ranks only the candidates for the current resource. A lease includes the full body transfer. */
class CdnSelector(
    val pool: String,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Kind { MASTER, PLAYLIST, SEGMENT }

    private class Stat {
        var estimate: Double? = null
        var inFlight = 0
        var cooldownUntil = 0L
        var lastPicked = 0L
        var totalSuccesses = 0L
        var totalErrors = 0L
        var consecutiveFailures = 0
        var legacyPrior = false
        var segmentDuration: PipelineMetrics.DurationHistogram? = null
    }

    private val stats = Kind.entries.associateWith { mutableMapOf<String, Stat>() }
    private val sequences = LongArray(Kind.entries.size)

    @Synchronized
    fun acquire(kind: Kind, candidates: List<String>): Lease {
        val hosts = candidates.filter { it.isNotBlank() }.distinct()
        require(hosts.isNotEmpty()) { "No CDN candidates for $pool" }
        val now = nowMillis()
        val entries = stats.getValue(kind)
        val available = hosts.filter { entries[it]?.cooldownUntil?.let { until -> until > now } != true }
        val eligible = available.ifEmpty {
            val earliest = hosts.minOf { entries.getValue(it).cooldownUntil }
            hosts.filter { entries.getValue(it).cooldownUntil == earliest }
        }
        val choices = eligible.associateWith { entries.getOrPut(it) { Stat() } }
        val idle = choices.filterValues { it.inFlight == 0 }
        val cold = idle.filterValues { it.estimate == null && it.totalSuccesses == 0L }
        val baseline = choices.values.mapNotNull { it.estimate }.minOrNull() ?: 1.0
        val sequence = ++sequences[kind.ordinal]
        val explore = cold.isEmpty() && sequence % 20L == 0L && idle.isNotEmpty() && choices.size > 1
        val host = when {
            cold.isNotEmpty() -> cold.minBy { it.value.lastPicked }.key
            // Periodically retry an idle host so an old slow sample can recover.
            explore -> idle.minBy { it.value.lastPicked }.key
            else -> choices.minWith(compareBy<Map.Entry<String, Stat>> {
                (it.value.estimate ?: baseline) * (it.value.inFlight + 1)
            }.thenBy { it.value.lastPicked }).key
        }
        val stat = choices.getValue(host)
        stat.lastPicked = sequence
        stat.inFlight++
        return Lease(host, kind, nanoTime(), explore)
    }

    inner class Lease internal constructor(
        val host: String,
        private val kind: Kind,
        private val start: Long,
        private val exploration: Boolean,
    ) : AutoCloseable {
        private var finished = false

        fun success(bytes: Long) = finish(bytes, false)
        fun failure() = finish(null, true)
        override fun close() = finish(null, false)

        private fun finish(bytes: Long?, failed: Boolean) {
            synchronized(this@CdnSelector) {
                if (finished) return
                finished = true
                val stat = stats.getValue(kind).getValue(host)
                stat.inFlight--
                if (failed) {
                    recordFailure(host, kind)
                } else if (bytes != null && bytes > 0) {
                    val millis = (nanoTime() - start).coerceAtLeast(1) / 1_000_000.0
                    // Small segment transfers mostly measure RTT (including fMP4 init headers).
                    if (kind != Kind.SEGMENT || bytes >= MIN_THROUGHPUT_BYTES) {
                        val sample = if (kind == Kind.SEGMENT) millis * 1_048_576 / bytes else millis
                        val previous = stat.estimate
                        stat.estimate = if (previous == null) sample else {
                            val weight = when {
                                stat.legacyPrior -> 0.75
                                sample > previous -> 0.65
                                exploration -> 0.5
                                else -> 0.25
                            }
                            previous + weight * (sample - previous)
                        }
                        stat.legacyPrior = false
                    }
                    stat.totalSuccesses++
                    stat.consecutiveFailures = 0
                    stat.cooldownUntil = 0
                    if (kind == Kind.SEGMENT) {
                        val histogram = stat.segmentDuration ?: PipelineMetrics.DurationHistogram(
                            PipelineMetrics.SEGMENT_BUCKETS
                        ).also { stat.segmentDuration = it }
                        histogram.observe(millis / 1000.0)
                    }
                }
            }
        }
    }

    @Synchronized
    fun recordFailure(host: String, kind: Kind) {
        val stat = stats.getValue(kind).getOrPut(host) { Stat() }
        stat.cooldownUntil = nowMillis() + COOLDOWNS_MS[stat.consecutiveFailures.coerceAtMost(COOLDOWNS_MS.lastIndex)]
        stat.totalErrors++
        if (stat.consecutiveFailures < Int.MAX_VALUE) stat.consecutiveFailures++
    }

    @Synchronized
    fun clearCooldown(host: String) {
        for (entries in stats.values) {
            for ((name, stat) in entries) {
                if (host.isEmpty() || name == host) {
                    stat.cooldownUntil = 0
                    stat.consecutiveFailures = 0
                }
            }
        }
    }

    data class HostSnapshot(
        val host: String,
        val kind: Kind,
        val estimatedMs: Double?,
        val inFlight: Int,
        val cooling: Boolean,
        val totalSuccesses: Long,
        val totalErrors: Long,
        val consecutiveFailures: Int,
        val segmentDuration: PipelineMetrics.DurationHistogram?,
    )

    @Synchronized
    fun snapshot(): List<HostSnapshot> {
        val now = nowMillis()
        return stats.flatMap { (kind, entries) ->
            entries.map { (host, stat) ->
                HostSnapshot(host, kind, stat.estimate, stat.inFlight, stat.cooldownUntil > now,
                    stat.totalSuccesses, stat.totalErrors, stat.consecutiveFailures, stat.segmentDuration)
            }
        }
    }

    @Synchronized
    fun exportState(): String = buildJsonObject {
        val now = nowMillis()
        put("pool", pool)
        for ((kind, entries) in stats) {
            put(kind.name, buildJsonObject {
                for ((host, stat) in entries) {
                    if (stat.estimate == null && stat.consecutiveFailures == 0 && stat.cooldownUntil <= now) continue
                    put(host, buildJsonObject {
                        stat.estimate?.let { put("estimate", it) }
                        if (stat.legacyPrior) put("legacyPrior", true)
                        if (stat.consecutiveFailures > 0) put("consecutiveFailures", stat.consecutiveFailures)
                        if (stat.cooldownUntil > now) put("cooldownUntil", stat.cooldownUntil)
                    })
                }
            })
        }
    }.toString()

    @Synchronized
    fun importState(json: String) {
        val root = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (_: IllegalArgumentException) {
            return
        } ?: return
        val legacy = "pool" !in root
        if (!legacy && root["pool"] != JsonPrimitive(pool)) return
        val now = nowMillis()
        for ((kind, entries) in stats) {
            if (legacy && kind != Kind.PLAYLIST) continue
            val hosts = root[if (legacy) "stats" else kind.name] as? JsonObject ?: continue
            for ((host, value) in hosts) {
                if (host.isBlank() || value !is JsonObject) continue
                // Legacy globalEwma mixed request types and lacked segment byte counts.
                val estimateKey = if (legacy) "probeDurationMs" else "estimate"
                val estimate = (value[estimateKey] as? JsonPrimitive)
                    ?.content?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
                val key = if (legacy) "playlistCooldownUntil" else "cooldownUntil"
                val until = (value[key] as? JsonPrimitive)?.content?.toLongOrNull()
                    ?.takeIf { it > now }?.coerceAtMost(now + COOLDOWNS_MS.last())
                val failures = (value[if (legacy) "playlistFailures" else "consecutiveFailures"] as? JsonPrimitive)
                    ?.content?.toIntOrNull()?.coerceAtLeast(0) ?: if (until != null) 1 else 0
                if (estimate == null && until == null && failures == 0) continue
                val stat = entries.getOrPut(host) { Stat() }
                if (stat.estimate == null && estimate != null) {
                    stat.estimate = estimate
                    stat.legacyPrior = legacy || value["legacyPrior"] == JsonPrimitive(true)
                }
                stat.consecutiveFailures = maxOf(stat.consecutiveFailures, failures)
                if (until != null) stat.cooldownUntil = maxOf(stat.cooldownUntil, until)
            }
        }
    }

    private companion object {
        const val MIN_THROUGHPUT_BYTES = 32 * 1024L
        val COOLDOWNS_MS = longArrayOf(5_000, 15_000, 30_000, 60_000)
    }
}
