package github.rikacelery.v3.bootstrap

import github.rikacelery.v3.postprocessors.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File

class Bootstrap {
    private val logger = LoggerFactory.getLogger("v3.Bootstrap")

    fun processors(file: File): List<Processor> =
        if (file.exists()) parseProcessorConfig(file.readText()) else emptyList()

    private fun parseProcessorConfig(jsonStr: String): List<Processor> {
        val processors = mutableListOf<Processor>()
        val arr = Json.parseToJsonElement(jsonStr).jsonObject["default"]?.jsonArray
        requireNotNull(arr)
        for (elem in arr) {
            val obj = elem.jsonObject
            val type = obj["type"]?.jsonPrimitive?.content ?: continue
            processors.add(when (type) {
                "fix_stamp" -> FixStampProcessor(requireOutput(obj))
                "move" -> MoveProcessor(
                    requireOutput(obj).path,
                    obj["date_pattern"]?.jsonPrimitive?.content ?: "yyyy-MM-dd-HHmmss"
                )
                "shell" -> ShellProcessor(
                    requireCmd(obj),
                    obj["date_pattern"]?.jsonPrimitive?.content ?: "yyyy-MM-dd-HHmmss",
                    obj["noreturn"]?.jsonPrimitive?.boolean ?: true,
                    obj["remove_input"]?.jsonPrimitive?.boolean ?: false
                )
                "slice" -> SliceProcessor(
                    java.time.Duration.ofSeconds(
                        requireNotNull(obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()) { "slice: duration is required" }
                    ),
                    requireOutput(obj)
                )
                else -> { logger.warn("Unknown processor: $type"); continue }
            })
        }
        return processors
    }

    private fun requireOutput(obj: JsonObject): File {
        val output = obj["output"]?.jsonPrimitive?.content
        require(!output.isNullOrBlank()) { "${obj["type"]?.jsonPrimitive?.content ?: "?"}: output is required" }
        return File(output)
    }

    private fun requireCmd(obj: JsonObject): List<String> {
        val cmd = obj["cmd"]?.jsonArray?.map { it.jsonPrimitive.content }
        require(!cmd.isNullOrEmpty()) { "shell: cmd is required" }
        return cmd
    }

}
