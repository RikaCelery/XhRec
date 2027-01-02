package github.rikacelery.v3.data

import github.rikacelery.v3.platform.AccountRef
import github.rikacelery.v3.platform.RecordingRequirements
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

@Serializable
data class RoomSettings(
    val quality: String = "highest",
    @Serializable(with = DurationMillisSerializer::class)
    val timeLimit: Duration = Duration.INFINITE,
    val sizeLimitBytes: Long = 0,
    val requirements: RecordingRequirements = RecordingRequirements(),
    val accounts: Set<AccountRef> = emptySet(),
    // Interpreted and validated by the selected adapter. Credentials stay in the adapter.
    val accessPolicy: JsonObject = JsonObject(emptyMap()),
    val sourceOptions: JsonObject = JsonObject(emptyMap())
) {
    init {
        require(quality.isNotBlank() && timeLimit > Duration.ZERO && sizeLimitBytes >= 0)
    }
}
