package github.rikacelery.v3.postprocessors

import github.rikacelery.v3.utils.runProcessStreaming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class FixStampProcessor(private val destinationFolder: File) : Processor() {
    override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
        withContext(Dispatchers.IO) { destinationFolder.mkdirs() }
        val output = File(destinationFolder, input.name.replace(".mp4", ".fixed.mp4"))
        runProcessStreaming(
            { _ -> /* raw ffmpeg output may contain paths/credentials; never log per-line */ },
            "ffmpeg",
            "-hide_banner",
            "-loglevel", "error",
            "-y",
            "-i", input.absolutePath, "-c", "copy",
            output.absolutePath
        )
        withContext(Dispatchers.IO) { input.delete() }

        withContext(Dispatchers.IO) { moveAttachmentFiles(input, output) }
        return listOf(output)
    }
}
