package github.rikacelery.v3.core

import github.rikacelery.v3.data.DataChannelMsg
import github.rikacelery.v3.hooks.DataHook
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

class DataChannel(capacity: Int = 256) {
    private val logger = LoggerFactory.getLogger("v3.DataChannel")
    private val channel = Channel<DataChannelMsg>(capacity)
    private val hooks = mutableListOf<DataHook>()

    fun installHook(hook: DataHook) { hooks.add(hook) }

    /** Acknowledged commands use backpressure. A dropped command must never look like a write. */
    suspend fun send(msg: DataChannelMsg) {
        var m: DataChannelMsg? = msg
        for (hook in hooks) {
            m = hook.intercept(m ?: return)
            if (msg.ack != null) check(m?.ack === msg.ack && m?.fileKey == msg.fileKey)
        }
        val msg = m ?: return
        if (BusMonitor.wants(BusMonitor.DATA)) {
            BusMonitor.record(BusMonitor.DATA, buildJsonObject {
                put("msg", msg::class.simpleName ?: "")
                roomOf(msg)?.let { put("room", it) }
                if (msg is github.rikacelery.v3.data.StreamData) put("bytes", msg.data.size)
            })
        }
        val type = msg::class.simpleName ?: "unknown"
        if (msg.ack != null) {
            PipelineMetrics.channelPending.incrementAndGet()
            try {
                channel.send(msg)
            } catch (e: Throwable) {
                PipelineMetrics.channelPending.decrementAndGet()
                throw e
            }
            PipelineMetrics.recordChannelSent(type, if (msg is github.rikacelery.v3.data.StreamData) msg.data.size else 0)
            return
        }
        val result = channel.trySend(msg)
        if (result.isFailure) {
            // Dropping media here means the finished file is missing data, so it is counted as
            // well as logged — a log line nobody greps is not an alert.
            PipelineMetrics.recordChannelDropped(type)
            logger.warn("DataChannel full, dropping {} (roomId={})", type, roomOf(msg))
        } else {
            PipelineMetrics.channelPending.incrementAndGet()
            PipelineMetrics.recordChannelSent(
                type,
                if (msg is github.rikacelery.v3.data.StreamData) msg.data.size else 0
            )
        }
    }

    private fun roomOf(msg: DataChannelMsg): Long? = when (msg) {
        is github.rikacelery.v3.data.StreamStart -> msg.roomId
        is github.rikacelery.v3.data.StreamData -> msg.roomId
        is github.rikacelery.v3.data.StreamEnd -> msg.roomId
    }

    suspend fun receive(): DataChannelMsg {
        val msg = channel.receive()
        // Counted after the receive so a cancelled or closed receive does not decrement a message
        // that was never taken out of the channel.
        PipelineMetrics.channelPending.decrementAndGet()
        return msg
    }

    suspend fun receiveCatching(): ChannelResult<DataChannelMsg> {
        val result = channel.receiveCatching()
        if (result.isSuccess) PipelineMetrics.channelPending.decrementAndGet()
        return result
    }

    fun close() = channel.close()
}
