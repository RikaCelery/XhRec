package github.rikacelery.v3.data

/**
 * Supplementary data associated with the room's currently open recording file.
 *
 * Writer appends the bytes to `<recording>.<extension>` and moves that sidecar together with
 * the video when the file is finalized. Possible extensions include "event" (platform events),
 * or future formats such as subtitles or chat transcripts.
 */
data class RecordingAttachment(
    val roomId: Long,
    val extension: String,
    val bytes: ByteArray,
) {
    init {
        require(extension.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,31}"))) {
            "invalid recording attachment extension"
        }
    }
}
