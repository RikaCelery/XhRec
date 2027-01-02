package github.rikacelery.v3.components

import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.data.RecordingAttachment
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RuntimeTuning
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveEventSourceAttachmentTest {
    @Test
    fun `generator only subscribes recording rooms and forwards event attachments`() = runTest(UnconfinedTestDispatcher()) {
        val id = PlatformId("attach-mock")
        val key1 = ChannelKey(id, "1")
        val key2 = ChannelKey(id, "2")
        val requested = mutableListOf<Set<ChannelKey>>()
        val source = object : PlatformEventSource {
            override fun observe(channels: Set<ChannelKey>): Flow<BroadcastObservation> = flow { awaitCancellation() }
            override fun observeMessages(channels: Set<ChannelKey>): Flow<PlatformLiveMessage> = flow {
                requested += channels
                val key = channels.single()
                emit(
                    PlatformLiveMessage(
                        key, "newChatMessage",
                        buildJsonObject {
                            put("message", buildJsonObject {
                                put("type", "text")
                                put("details", buildJsonObject { put("body", "hello") })
                            })
                        }
                    )
                )
                awaitCancellation()
            }
        }
        val adapter = object : PlatformAdapter {
            override val id = id
            override val channels = ChannelResolver { ChannelRef(ChannelKey(id, it), it) }
            override val media = MediaSourceResolver { SourceResult.Unavailable("unused") }
            override val events = source
        }
        val room1 = Room(1, ChannelRef(key1, "one"), armed = true)
        val room2 = Room(2, ChannelRef(key2, "two"), armed = true)
        val live = LiveEventSource(
            PlatformRegistry(listOf(adapter)), backgroundScope, RuntimeTuning(), EventBus(),
            channelsPerSubscription = 24, channelsPerEventSubscription = 6
        ) {}
        live.update(listOf(room1, room2))
        val output = Channel<RecordingAttachment>(Channel.UNLIMITED)
        val job = backgroundScope.launch {
            live.generate(output) { setOf(room1.id) }
        }
        runCurrent()
        val attachment = withTimeout(2_000) { output.receive() }
        assertEquals(1L, attachment.roomId)
        assertEquals("event", attachment.extension)
        val line = Json.parseToJsonElement(attachment.bytes.decodeToString().trim()).jsonObject
        assertEquals("newChatMessage", line["type"]?.jsonPrimitive?.content)
        assertEquals("hello", line["data"]!!.jsonObject["message"]!!.jsonObject["details"]!!.jsonObject["body"]?.jsonPrimitive?.content)
        assertTrue(line["recordedAt"]?.jsonPrimitive?.content?.isNotBlank() == true)
        assertEquals(listOf(setOf(key1)), requested, "only the recording room gets full event subscriptions")
        job.cancel()
    }
}
