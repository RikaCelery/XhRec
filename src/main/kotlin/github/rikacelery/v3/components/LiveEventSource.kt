package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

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
    private val deliver: suspend (BroadcastObservation) -> Unit
) {
    init { require(channelsPerSubscription > 0) { "channelsPerSubscription must be positive" } }

    private val logger = org.slf4j.LoggerFactory.getLogger(LiveEventSource::class.java)
    private val subscriptions = mutableMapOf<List<ChannelKey>, Job>()

    fun update(rooms: List<Room>) {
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
                var backoff = tuning.webSocketReconnectInitial
                while (isActive) {
                    var connected = false
                    var error: String? = null
                    try {
                        source.observe(group.toSet()).collect {
                            if (isActive && it.channel in group) {
                                if (!connected) {
                                    for (key in group) events.publish(SubscriptionChanged(key, true))
                                }
                                connected = true
                                deliver(it)
                                backoff = tuning.webSocketReconnectInitial
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.javaClass.simpleName
                        logger.warn("Subscription failed for platform {}: {}", group.first().platform.value, error)
                        // Polling continues independently while the subscription reconnects.
                    }
                    for (key in group) events.publish(SubscriptionChanged(key, false, error))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(tuning.webSocketReconnectMax)
                }
            }
            subscriptions[group] = job
        }
    }
}
