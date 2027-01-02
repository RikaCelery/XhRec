package github.rikacelery.v3.components

import github.rikacelery.v3.data.RecordingAttachment
import kotlinx.coroutines.channels.SendChannel

/**
 * A producer of supplementary data for recordings (for example the platform `.event` sidecar).
 *
 * Generators run for the lifetime of their component, write records to [output], and use
 * [recordingRoomIds] to restrict subscriptions to rooms that currently have an open recording.
 * Writer owns all file I/O; a record arriving after the room's file is closed is ignored.
 */
fun interface RecordingAttachmentGenerator {
    suspend fun generate(
        output: SendChannel<RecordingAttachment>,
        recordingRoomIds: () -> Set<Long>,
    )
}
