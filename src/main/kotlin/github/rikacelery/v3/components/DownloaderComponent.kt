package github.rikacelery.v3.components

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.hooks.DownloaderHook
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.LogSafe
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

/** The driver owns transport, authentication and retry policy. The engine bounds concurrent work. */
class DownloaderComponent(
    private val events: EventBus,
    private val tuning: RuntimeTuning,
    concurrency: Int = 64,
    private val hooks: List<DownloaderHook> = emptyList()
) {
    private val permits = Semaphore(concurrency)
    private val logger = LoggerFactory.getLogger(DownloaderComponent::class.java)
    private val lastWarnAt = ConcurrentHashMap<String, Long>()

    private suspend fun read(driver: SegmentedDriver, resource: ResourceRef, session: SessionKey, index: Int, detail: String?): ByteArray {
        val target = hooks.fold(resource) { ref, hook -> ResourceRef(hook.beforeDownload(ref.value)) }
        for (attempt in 1..2) {
            try {
                return permits.withPermit { driver.fetch(target) }
            } catch (e: DriverError.Temporary) {
                logger.debug(
                    "roomId={} scope=downloader event=retry generation={} index={} attempt={} errorClass={} backoffMs={} detail={}",
                    session.room.value, session.generation, index, attempt, LogSafe.errorClass(e),
                    tuning.downloaderRetryBackoff.inWholeMilliseconds, detail?.take(40) ?: "-"
                )
                delay(tuning.downloaderRetryBackoff)
            }
        }
        return permits.withPermit { driver.fetch(target) }
    }

    suspend fun fetch(
        session: SessionKey,
        index: Int,
        driver: SegmentedDriver,
        resource: ResourceRef,
        detail: String? = null
    ): DownloadResult {
        val id = session.room.value
        val taskLabel = "task=${session.generation}/$index"
        val label = detail?.takeIf(String::isNotBlank)?.let { "$taskLabel [$it]" } ?: taskLabel
        val start = Instant.now()
        events.publish(DownloadStarted(id, index, label, start.toEpochMilli()))
        val result: DownloadResult = try {
            val bytes = withTimeout(tuning.downloaderDeadline) { read(driver, resource, session, index, detail) }
            val elapsed = java.time.Duration.between(start, Instant.now()).toMillis()
            require(bytes.isNotEmpty()) { "Empty media unit" }
            DownloadResult.Success(bytes, DownloadMeta(label, elapsed, false, start))
        } catch (e: Exception) {
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            if (e is DriverError.Expired) {
                logger.warn(
                    "roomId={} scope=downloader event=expired generation={} index={} errorClass={} action=refresh_source detail={}",
                    id, session.generation, index, LogSafe.errorClass(e), detail?.take(40) ?: "-", e
                )
                events.publish(DownloadError(id, index, label, e.message.orEmpty()))
                throw e
            }
            val now = System.currentTimeMillis()
            val throttleKey = "$id:${e.javaClass.simpleName}:${detail?.take(24) ?: "-"}"
            val previous = lastWarnAt[throttleKey]
            val warn = previous == null || now - previous >= 60_000
            if (warn) {
                lastWarnAt[throttleKey] = now
                logger.warn(
                    "roomId={} scope=downloader event=fetch_failed retriesExhausted=true generation={} index={} errorClass={} detail={} reason={}",
                    id, session.generation, index, LogSafe.errorClass(e), detail?.take(40) ?: "-", LogSafe.reason(e), e
                )
            } else {
                logger.debug(
                    "roomId={} scope=downloader event=fetch_failed generation={} index={} errorClass={} throttled=true detail={}",
                    id, session.generation, index, LogSafe.errorClass(e), detail?.take(40) ?: "-"
                )
            }
            DownloadResult.Failed(index, label, e.message ?: e.javaClass.simpleName)
        }
        val filtered = hooks.fold(result) { value, hook -> hook.onDownloadResult(id, value) }
        when (filtered) {
            is DownloadResult.Success -> events.publish(SegmentDownloaded(
                id, index, label, filtered.meta.fetchDurationMs, false, filtered.data.size, session.generation
            ))
            is DownloadResult.Failed -> events.publish(DownloadError(id, index, label, filtered.reason))
            is DownloadResult.CutPoint -> error("Download hooks cannot create a cut")
        }
        return filtered
    }
}
