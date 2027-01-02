package github.rikacelery.v3.platform

import kotlinx.serialization.Serializable

@Serializable
@JvmInline value class PlatformId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class RoomId(val value: Long)
@Serializable
data class ChannelKey(val platform: PlatformId, val nativeId: String) { init { require(nativeId.isNotBlank()) } }
@Serializable
data class ChannelRef(val key: ChannelKey, val displayName: String)
@Serializable
data class AccountRef(val platform: PlatformId, val id: String) { init { require(id.isNotBlank()) } }
data class EpisodeKey(val channel: ChannelKey, val occurrence: String)
data class TimelineKey(val episode: EpisodeKey, val continuity: String)
data class SessionKey(val room: RoomId, val generation: Long)
data class FileKey(val session: SessionKey, val ordinal: Long)
