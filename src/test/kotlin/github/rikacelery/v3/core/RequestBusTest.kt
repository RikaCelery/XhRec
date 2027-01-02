@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package github.rikacelery.v3.core

import github.rikacelery.v3.events.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.*

class RequestBusTest {

    private fun EventBus.installEchoResponder(scope: CoroutineScope) {
        subscribe(scope, CommandEnvelope::class) { env ->
            val response = when (env.command) {
                is GetRoomName -> ConfigResponse("room-${env.command.roomId}")
                is GetMaskStatus -> ConfigResponse(true)
                else -> ErrorResponse("unknown: ${env.command::class.simpleName}")
            }
            publish(CommandAck(env.id, response))
        }
    }

    @Test
    fun `request-response round-trip with CommandAck`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        bus.installEchoResponder(backgroundScope)
        val rb = RequestBus(bus, backgroundScope)

        val result = rb.request<ConfigResponse>(GetRoomName(42))
        assertEquals("room-42", result.value)
    }

    @Test
    fun `timeout throws RequestTimeoutException`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        val rb = RequestBus(bus, backgroundScope, defaultTimeoutMs = 1)

        assertFailsWith<RequestTimeoutException> {
            rb.request<OkResponse>(GetRoomName(99))
        }
    }

    @Test
    fun `ErrorResponse throws RequestErrorException`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        bus.installEchoResponder(backgroundScope)
        val rb = RequestBus(bus, backgroundScope)

        assertFailsWith<RequestErrorException> {
            rb.request<OkResponse>(GetRoomConfig(100))
        }
    }

    @Test
    fun `concurrent 100 requests each gets correct independent response`() = runTest(UnconfinedTestDispatcher()) {
        val bus = EventBus()
        bus.installEchoResponder(backgroundScope)
        val rb = RequestBus(bus, backgroundScope)

        val results = (1..100).map { i ->
            async {
                rb.request<ConfigResponse>(GetRoomName(i.toLong()))
            }
        }.awaitAll()

        assertEquals(100, results.size)
        results.forEachIndexed { i, r ->
            assertEquals("room-${i + 1}", r.value)
        }
    }

}
