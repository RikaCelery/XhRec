package github.rikacelery.v3.postprocessors

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class ShellProcessor(
    private val command: List<String>,
    datePattern: String,
    private val noreturn: Boolean = true,
    private val removeInput: Boolean = false
) : Processor() {
    private val fmt = DateTimeFormatter.ofPattern(datePattern).withZone(ZoneId.systemDefault())

    override suspend fun process(input: File, ctx: ProcessorCtx): List<File> {
        val cmd = command.map { substitute(it, ctx, input) }
        val program = cmd.firstOrNull()?.substringAfterLast('/') ?: "-"
        // Never log the substituted command, arguments, stdin or stdout/stderr: custom processors
        // may pass tokens/URLs and tools may echo credentials. Only counts and exit code are safe.
        logger.debug("scope=postprocessor scope=shell event=start program={} argCount={}", program, (cmd.size - 1).coerceAtLeast(0))
        val p = withContext(Dispatchers.IO) { ProcessBuilder(cmd).start() }

        val (exitCode, lastLine, outputLines) = coroutineScope {
            var outputLine: String? = null
            var stdoutLines = 0
            var stderrLines = 0
            val stdoutJob = async(Dispatchers.IO) {
                p.inputStream.bufferedReader().use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        stdoutLines++
                        outputLine = line
                    }
                }
            }
            val stderrJob = async(Dispatchers.IO) {
                p.errorStream.bufferedReader().use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        stderrLines++
                    }
                }
            }
            val exitJob = async(Dispatchers.IO) { p.waitFor() }
            stdoutJob.await()
            stderrJob.await()
            Triple(exitJob.await(), outputLine, stdoutLines to stderrLines)
        }
        logger.debug("scope=postprocessor scope=shell event=exit program={} exitCode={} stdoutLines={} stderrLines={}", program, exitCode, outputLines.first, outputLines.second)

        if (exitCode == 0) {
            if (noreturn) return listOf(input)
            val outputLine = lastLine ?: throw IllegalStateException("No output from shell command")
            val outputFile = File(outputLine)
            if (!outputFile.exists()) throw IllegalStateException("Output file not found")
            if (removeInput) withContext(Dispatchers.IO) { input.delete() }
            return listOf(outputFile)
        } else {
            if (noreturn) {
                logger.warn("scope=postprocessor scope=shell event=failed program={} exitCode={} fileKept=true", program, exitCode)
                return listOf(input)
            }
            throw RuntimeException("Shell command failed: program=$program exitCode=$exitCode")
        }
    }

    private suspend fun substitute(template: String, ctx: ProcessorCtx, file: File): String {
        var s = template
            .replace("{{ROOM_NAME}}", ctx.roomName)
            .replace("{{ROOM_ID}}", ctx.roomId.toString())
            .replace("{{RECORD_START}}", fmt.format(Instant.ofEpochMilli(ctx.startTime)))
            .replace("{{RECORD_END}}", fmt.format(Instant.ofEpochMilli(ctx.endTime)))
            .replace("{{RECORD_DURATION}}", (ctx.durationMs / 1000).toString())
            .replace("{{RECORD_DURATION_STR}}", formatDuration(ctx.durationMs))
            .replace("{{RECORD_QUALITY}}", ctx.quality)
            .replace("{{INPUT_ABS}}", file.absolutePath)
            .replace("{{INPUT_DIR}}", file.absoluteFile.parent)
            .replace("{{INPUT_NAME}}", file.name)
            .replace("{{INPUT_NAME_NOEXT}}", file.nameWithoutExtension)
        if ("{{TOTAL_FRAMES}}" in s) s = s.replace("{{TOTAL_FRAMES}}", totalFrames(file))
        if ("{{TOTAL_FRAMES_GUESS}}" in s) s = s.replace("{{TOTAL_FRAMES_GUESS}}", totalFramesGuess(file, ctx.durationMs))
        return s
    }

    private fun formatDuration(ms: Long): String {
        val seconds = ms / 1000
        val minutes = seconds / 60
        val hours = minutes / 60
        val days = hours / 24
        return if (days > 0) "%02dd%02dh%02dm%02ds".format(days, hours % 24, minutes % 60, seconds % 60)
        else "%02dh%02dm%02ds".format(hours % 24, minutes % 60, seconds % 60)
    }

    private suspend fun totalFrames(input: File): String = withContext(Dispatchers.IO) {
        runCatching {
            ProcessBuilder(
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-count_frames", "-show_entries", "stream=nb_frames",
                "-of", "default=noprint_wrappers=1:nokey=1", input.absolutePath
            ).start().inputStream.bufferedReader().readText().trim()
        }.getOrElse { "" }
    }

    private suspend fun totalFramesGuess(input: File, durationMs: Long): String = withContext(Dispatchers.IO) {
        runCatching {
            val fpsStr = ProcessBuilder(
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=r_frame_rate",
                "-of", "default=noprint_wrappers=1:nokey=1", input.absolutePath
            ).start().inputStream.bufferedReader().readText().trim()
            val fps = fpsStr.split("/").mapNotNull { it.toLongOrNull() }
                .takeIf { it.size == 2 }?.let { it[0].toDouble() / it[1] } ?: return@withContext ""
            (fps * durationMs / 1000).toLong().toString()
        }.getOrElse { "" }
    }
}
