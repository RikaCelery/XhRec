package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
class PreviewComponent(private val registry: PlatformRegistry) {
    suspend fun snapshot(room: Room): ByteArray? =
        registry[room.channel.key.platform]?.previews?.snapshot(room.channel.key)
}
