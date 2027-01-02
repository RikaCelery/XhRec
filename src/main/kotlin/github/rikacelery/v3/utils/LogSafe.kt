package github.rikacelery.v3.utils

import java.util.concurrent.ConcurrentHashMap

/**
 * Safe primitives for diagnostic logs. Error text and third-party messages may carry signed
 * URLs, headers or credentials, so new log statements use these helpers instead of interpolating
 * raw exception messages or command output.
 */
object LogSafe {
    fun errorClass(t: Throwable?): String = t?.javaClass?.simpleName ?: "-"

    /** Redacted, bounded one-line reason for structured logs. Never returns a raw URL. */
    fun reason(raw: String?): String {
        if (raw.isNullOrBlank()) return "-"
        val withoutUrls = Regex("""https?://\S+""").replace(raw, "<url>")
        val redacted = MaskingMessageConverter.redactAlways(withoutUrls)
        return redacted.replace(Regex("""\s+"""), " ").trim().take(160).ifBlank { "-" }
    }

    fun reason(t: Throwable?): String = reason(t?.message ?: errorClass(t))

    /** Only the host name, never path/query/userinfo. Used for safe CDN/host diagnostics. */
    fun host(url: String?): String? = runCatching {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return@runCatching null
        java.net.URI(raw).host?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

sealed interface LogChange {
    data object None : LogChange
    data class First(val transition: String) : LogChange
    data class Repeat(val transition: String, val count: Int) : LogChange
}

/**
 * Per-entity state/observation deduplicator for INFO logs. A repeated identical tuple is silent;
 * the first occurrence of a transition is INFO/WARN-worthy; cycling back through the same
 * transition (retry/flap) returns [LogChange.Repeat] so the caller logs only DEBUG with a count.
 */
class StateChangeTracker(private val maxEntities: Int = 4096) {
    private val lastTuple = ConcurrentHashMap<String, String>()
    private val transitionCounts = ConcurrentHashMap<String, Int>()

    fun next(entity: String, tuple: String, transition: String): LogChange {
        val previous = if (lastTuple.containsKey(entity)) lastTuple.put(entity, tuple) else {
            if (lastTuple.size >= maxEntities) lastTuple.clear()
            lastTuple.put(entity, tuple)
            null
        }
        if (previous == tuple) return LogChange.None
        val count = transitionCounts.merge("$entity|$transition", 1, Int::plus) ?: 1
        // Keep the cardinality bounded on long-running arbitrary reason strings.
        if (transitionCounts.size > maxEntities * 8) transitionCounts.clear()
        return if (count == 1) LogChange.First(transition) else LogChange.Repeat(transition, count)
    }

    fun clear(entity: String) {
        lastTuple.remove(entity)
        transitionCounts.keys.removeIf { it.startsWith("$entity|") }
    }
}
