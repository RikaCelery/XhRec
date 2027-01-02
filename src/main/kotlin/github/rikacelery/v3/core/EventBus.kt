package github.rikacelery.v3.core

import github.rikacelery.v3.hooks.EventHook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass

class EventBus {
    private val logger = LoggerFactory.getLogger("v3.EventBus")

    private val _events = MutableSharedFlow<Any>(
        replay = 0,
        extraBufferCapacity = 1024,
        onBufferOverflow = BufferOverflow.SUSPEND
    )
    val events: SharedFlow<Any> = _events.asSharedFlow()

    private val hooks = mutableListOf<EventHook>()

    // backlog tracking
    private val backlogLock = Any()
    private var backlogStartTime: Long = 0
    private var backlogTotal: Long = 0
    private val backlogByType = mutableMapOf<String, Long>()
    private var lastBacklogReportTime: Long = 0

    fun installHook(hook: EventHook) { hooks.add(hook) }

    suspend fun publish(event: Any) {
        var e: Any? = event
        for (hook in hooks) {
            e = hook.intercept(e ?: return)
        }
        if (e == null) return
        val published = e
        PipelineMetrics.recordEventPublished(published::class.simpleName ?: "unknown")

        if (BusMonitor.wants(BusMonitor.EVENT)) {
            BusMonitor.record(BusMonitor.EVENT, buildJsonObject {
                put("event", published::class.simpleName ?: "")
                put("detail", BusMonitor.shorten(published, 200))
            })
        }

        if (_events.tryEmit(published)) {
            checkBacklogCleared()
        } else {
            // Bus is saturated: log and drop the message. Subscribers are designed
            // to be fast; a saturated buffer indicates a stalled/blocked subscriber.
            recordBacklog(published)
        }
    }

    private fun recordBacklog(event: Any) {
        val now = System.currentTimeMillis()
        val typeName = event::class.simpleName ?: "unknown"
        PipelineMetrics.recordEventDropped(typeName)
        synchronized(backlogLock) {
            if (backlogStartTime == 0L) {
                backlogStartTime = now
                lastBacklogReportTime = now
                logger.warn(
                    "EventBus buffer full, starting to back up. first event: {}",
                    typeName
                )
            }
            backlogTotal++
            backlogByType.merge(typeName, 1L, Long::plus)

            val elapsed = now - lastBacklogReportTime
            if (elapsed >= 30_000 || backlogTotal % 1000L == 0L) {
                val topTypes = backlogByType.entries
                    .sortedByDescending { it.value }
                    .take(5)
                    .joinToString(", ") { "${it.key}=${it.value}" }
                logger.debug(
                    "EventBus backlog: {} events over {}s. top types: [{}]",
                    backlogTotal, (now - backlogStartTime) / 1000, topTypes
                )
                lastBacklogReportTime = now
            }
        }
    }

    private fun checkBacklogCleared() {
        synchronized(backlogLock) {
            if (backlogStartTime != 0L) {
                val duration = System.currentTimeMillis() - backlogStartTime
                logger.info(
                    "EventBus backlog cleared. total events: {}, duration: {}ms, top backlog type: {}",
                    backlogTotal, duration,
                    backlogByType.maxByOrNull { it.value }?.key ?: "none"
                )
                backlogStartTime = 0
                backlogTotal = 0
                backlogByType.clear()
                lastBacklogReportTime = 0
            }
        }
    }

    /**
     * Collects [eventType] on [scope] and feeds every value to [handler].
     *
     * The collector attaches to the shared flow asynchronously, and the flow does not replay, so
     * anything published before the attach is missed by this subscriber. [onAttached] fires once
     * the subscription is live, which lets a caller wait for it (see `Actor.awaitSubscribed`).
     */
    fun <E : Any> subscribe(
        scope: CoroutineScope,
        eventType: KClass<E>,
        onAttached: (() -> Unit)? = null,
        handler: suspend (E) -> Unit
    ) {
        scope.launch {
            // onSubscription fires once the subscription is registered on the shared flow, which is
            // the moment from which this collector can no longer miss an emission.
            events.onSubscription { onAttached?.invoke() }
                .filterIsInstance(eventType)
                .collect { handler(it) }
        }
    }
}
