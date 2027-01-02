package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.LogSafe
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * Shares one platform subscription among a bounded batch of rooms.
 *
 * A room is one WebSocket subscription only on small deployments. XHamsterLive publishes six
 * status topics per room and rejects connections that try to hold an unbounded number of them;
 * one connection per room also exhausted the HTTP dispatcher on a 239-room server (64 sockets
 * connected, the rest never subscribed). Chunking keeps each connection's subscription budget
 * bounded while limiting reconnect fan-out to the affected batch.
 */
class LiveEventSource(
    private val registry: PlatformRegistry,
    private val scope: CoroutineScope,
    private val tuning: RuntimeTuning,
    private val events: EventBus,
    /** Maximum rooms multiplexed into one platform subscription; XHLive sends six topics per room. */
    private val channelsPerSubscription: Int = 24,
    /** Full recording-event subscriptions are much heavier (32 topics per recording room). */
    private val channelsPerEventSubscription: Int = 6,
    private val deliver: suspend (BroadcastObservation) -> Unit
) : RecordingAttachmentGenerator {
    init { require(channelsPerSubscription > 0) { "channelsPerSubscription must be positive" } }

    private val logger = org.slf4j.LoggerFactory.getLogger(LiveEventSource::class.java)
    private val subscriptions = mutableMapOf<List<ChannelKey>, Job>()
    @Volatile
    private var roomsById: Map<Long, Room> = emptyMap()

    fun update(rooms: List<Room>) {
        roomsById = rooms.associateBy { it.id }
        val keys = rooms.map { it.channel.key }.toSet()
        // Stable ordering keeps existing chunks intact when a room is added at the end or removed.
        val wanted = keys.groupBy { it.platform.value }.toSortedMap().values.flatMap { platformKeys ->
            platformKeys.sortedBy { it.nativeId }.chunked(channelsPerSubscription)
        }
        for (removed in subscriptions.keys - wanted.toSet()) subscriptions.remove(removed)?.cancel()
        for (group in wanted) {
            if (group in subscriptions) continue
            val source = registry[group.first().platform]?.events ?: continue
            val job = scope.launch {
                val platform = group.first().platform.value
                var backoff = tuning.webSocketReconnectInitial
                var consecutiveFailures = 0
                var reportedFailure = false
                var announced = false
                while (isActive) {
                    var connected = false
                    var error: String? = null
                    try {
                        source.observe(group.toSet()).collect {
                            if (isActive && it.channel in group) {
                                if (!connected) {
                                    if (reportedFailure) {
                                        logger.info("platform={} scope=liveEvents event=subscription_recovered rooms={} attempts={}", platform, group.size, consecutiveFailures)
                                    } else if (!announced) {
                                        logger.info("platform={} scope=liveEvents event=subscription_connected rooms={}", platform, group.size)
                                    }
                                    announced = true
                                    reportedFailure = false
                                    for (key in group) events.publish(SubscriptionChanged(key, true))
                                }
                                connected = true
                                deliver(it)
                                backoff = tuning.webSocketReconnectInitial
                            }
                        }
                        announced = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.javaClass.simpleName
                        consecutiveFailures++
                        if (!reportedFailure) {
                            logger.warn("platform={} scope=liveEvents event=subscription_failed rooms={} attempt={} errorClass={}", platform, group.size, consecutiveFailures, error)
                            reportedFailure = true
                        } else {
                            logger.debug("platform={} scope=liveEvents event=subscription_failed rooms={} attempt={} errorClass={} backoffMs={}", platform, group.size, consecutiveFailures, error, backoff.inWholeMilliseconds)
                        }
                        // Polling continues independently while the subscription reconnects.
                    }
                    if (!connected) consecutiveFailures++
                    for (key in group) events.publish(SubscriptionChanged(key, false, error))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(tuning.webSocketReconnectMax)
                }
            }
            subscriptions[group] = job
        }
    }

    override suspend fun generate(
        output: SendChannel<RecordingAttachment>,
        recordingRoomIds: () -> Set<Long>,
    ) = supervisorScope {
        val jobs = mutableMapOf<List<ChannelKey>, Job>()
        try {
            while (isActive) {
                val activeIds = recordingRoomIds()
                val keys = roomsById.values
                    .filter { it.id in activeIds }
                    .map { it.channel.key }
                    .filter { registry[it.platform]?.events != null }
                    .toSet()
                val wanted = keys.groupBy { it.platform.value }.toSortedMap().values.flatMap { platformKeys ->
                    platformKeys.sortedBy { it.nativeId }.chunked(channelsPerEventSubscription)
                }
                for (removed in jobs.keys - wanted.toSet()) jobs.remove(removed)?.cancel()
                for (group in wanted) {
                    if (group in jobs) continue
                    val source = registry[group.first().platform]?.events ?: continue
                    jobs[group] = launch {
                        val platform = group.first().platform.value
                        var backoff = tuning.webSocketReconnectInitial
                        var consecutiveFailures = 0
                        var reportedFailure = false
                        var announced = false
                        while (isActive) {
                            var connected = false
                            try {
                                source.observeMessages(group.toSet()).collect { msg ->
                                    if (!connected) {
                                        if (reportedFailure) {
                                            logger.info("platform={} scope=liveEvents event=attachment_recovered rooms={} attempts={}", platform, group.size, consecutiveFailures)
                                        } else if (!announced) {
                                            logger.info("platform={} scope=liveEvents event=attachment_connected rooms={}", platform, group.size)
                                        }
                                        announced = true
                                        reportedFailure = false
                                    }
                                    connected = true
                                    val roomId = roomsById.values.firstOrNull { it.channel.key == msg.channel }?.id
                                        ?: return@collect
                                    val line = buildJsonObject {
                                        put("type", msg.type)
                                        put("recordedAt", Instant.now().toString())
                                        put("data", msg.data)
                                    }.toString() + "\n"
                                    output.send(
                                        RecordingAttachment(roomId, extension = "event", bytes = line.encodeToByteArray())
                                    )
                                }
                                announced = false
                                backoff = tuning.webSocketReconnectInitial
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                connected = false
                                consecutiveFailures++
                                if (!reportedFailure) {
                                    logger.warn("platform={} scope=liveEvents event=attachment_failed rooms={} attempt={} errorClass={}", platform, group.size, consecutiveFailures, LogSafe.errorClass(e), e)
                                    reportedFailure = true
                                } else {
                                    logger.debug("platform={} scope=liveEvents event=attachment_failed rooms={} attempt={} errorClass={} backoffMs={}", platform, group.size, consecutiveFailures, LogSafe.errorClass(e), backoff.inWholeMilliseconds)
                                }
                            }
                            if (!connected) consecutiveFailures++
                            delay(backoff)
                            backoff = (backoff * 2).coerceAtMost(tuning.webSocketReconnectMax)
                        }
                    }
                }
                delay(500)
            }
        } finally {
            jobs.values.forEach { it.cancel() }
        }
    }
}
