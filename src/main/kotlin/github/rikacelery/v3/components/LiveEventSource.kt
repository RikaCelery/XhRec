package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** Each subscription is independent so changing one room leaves its peers connected. */
class LiveEventSource(
    private val registry: PlatformRegistry,
    private val scope: CoroutineScope,
    private val tuning: RuntimeTuning,
    private val events: EventBus,
    private val deliver: suspend (BroadcastObservation) -> Unit
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(LiveEventSource::class.java)
    private val subscriptions = mutableMapOf<ChannelKey, Job>()

    fun update(rooms: List<Room>) {
        val keys = rooms.map { it.channel.key }.toSet()
        for (removed in subscriptions.keys - keys) subscriptions.remove(removed)?.cancel()
        for (key in keys - subscriptions.keys) {
            val source = registry[key.platform]?.events ?: continue
            val job = scope.launch {
                var backoff = tuning.webSocketReconnectInitial
                while (isActive) {
                    var connected = false
                    var error: String? = null
                    try {
                        source.observe(setOf(key)).collect {
                            if (isActive && it.channel == key) {
                                if (!connected) events.publish(SubscriptionChanged(key, true))
                                connected = true
                                deliver(it)
                                backoff = tuning.webSocketReconnectInitial
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.javaClass.simpleName
                        logger.warn("Subscription failed for platform {}: {}", key.platform.value, error)
                        // Polling continues independently while the subscription reconnects.
                    }
                    events.publish(SubscriptionChanged(key, false, error))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(tuning.webSocketReconnectMax)
                }
            }
            subscriptions[key] = job
        }
    }
}
