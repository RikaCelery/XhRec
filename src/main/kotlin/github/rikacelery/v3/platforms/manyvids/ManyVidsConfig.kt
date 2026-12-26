package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.platform.PlatformId
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File

val MANYVIDS_PLATFORM_ID = PlatformId("manyvids")

data class ManyVidsConfig(
    val platformHosts: List<String> = DEFAULT_PLATFORM_HOSTS,
    val nodePath: String = DEFAULT_NODE_PATH,
    val helperPath: String = DEFAULT_HELPER_PATH,
    val chromePath: String? = DEFAULT_CHROME_PATH,
    val headed: Boolean = false,
    val chromeSandbox: Boolean = false,
    val videoBitrate: Int = 4_000_000,
    val audioBitrate: Int = 128_000,
    val chunkMs: Int = 1000,
    val audioGraceMs: Int = 2000,
    val startTimeoutSeconds: Int = 45,
    val cacheTtlMs: Long = 10_000L,
    val streamBufferBytes: Int = 64 * 1024,
    val verboseHelper: Boolean = false
) {
    init {
        require(platformHosts.isNotEmpty() && platformHosts.all { it.isNotBlank() && "://" !in it }) {
            "platformHosts must contain non-empty host names without a scheme"
        }
        require(nodePath.isNotBlank()) { "nodePath must not be blank" }
        require(helperPath.isNotBlank()) { "helperPath must not be blank" }
        require(videoBitrate > 0) { "videoBitrate must be positive" }
        require(audioBitrate > 0) { "audioBitrate must be positive" }
        require(chunkMs in 100..60_000) { "chunkMs must be between 100 and 60000" }
        require(audioGraceMs in 0..60_000) { "audioGraceMs must be between 0 and 60000" }
        require(startTimeoutSeconds in 1..600) { "startTimeoutSeconds must be between 1 and 600" }
        require(cacheTtlMs >= 0) { "cacheTtlMs must not be negative" }
        require(streamBufferBytes in 1024..(4 * 1024 * 1024)) {
            "streamBufferBytes must be between 1024 and 4194304"
        }
    }

    companion object {
        val DEFAULT_PLATFORM_HOSTS = listOf("www.manyvids.com")
        const val DEFAULT_HELPER_PATH = "tools/manyvids-rtc/record-stream.mjs"
        val DEFAULT_NODE_PATH: String =
            System.getenv("XHREC_NODE_PATH")?.takeIf(String::isNotBlank) ?: "node"
        val DEFAULT_CHROME_PATH: String? =
            System.getenv("CHROME_PATH")?.takeIf(String::isNotBlank) ?: System.getenv("CHROME_BIN")

        private val logger = LoggerFactory.getLogger(ManyVidsConfig::class.java)

        fun fromJson(json: JsonObject): ManyVidsConfig {
            fun string(key: String, default: String): String =
                (json[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: default
            fun int(key: String, default: Int): Int =
                (json[key] as? JsonPrimitive)?.intOrNull ?: default
            fun long(key: String, default: Long): Long =
                (json[key] as? JsonPrimitive)?.longOrNull ?: default
            fun bool(key: String, default: Boolean): Boolean =
                (json[key] as? JsonPrimitive)?.booleanOrNull ?: default
            val hosts = (json["platformHosts"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.trimEnd('/') }
                ?.filter { it.isNotEmpty() && "://" !in it }
                ?.distinct()
                ?.ifEmpty { null }
                ?: DEFAULT_PLATFORM_HOSTS
            val chrome = (json["chromePath"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank)
                ?: DEFAULT_CHROME_PATH
            val defaults = ManyVidsConfig()
            return ManyVidsConfig(
                platformHosts = hosts,
                nodePath = string("nodePath", defaults.nodePath),
                helperPath = string("helperPath", defaults.helperPath),
                chromePath = chrome,
                headed = bool("headed", defaults.headed),
                chromeSandbox = bool("chromeSandbox", defaults.chromeSandbox),
                videoBitrate = int("videoBitrate", defaults.videoBitrate),
                audioBitrate = int("audioBitrate", defaults.audioBitrate),
                chunkMs = int("chunkMs", defaults.chunkMs),
                audioGraceMs = int("audioGraceMs", defaults.audioGraceMs),
                startTimeoutSeconds = int("startTimeoutSeconds", defaults.startTimeoutSeconds),
                cacheTtlMs = long("cacheTtlMs", defaults.cacheTtlMs),
                streamBufferBytes = int("streamBufferBytes", defaults.streamBufferBytes),
                verboseHelper = bool("verboseHelper", defaults.verboseHelper)
            )
        }

        fun fromEnvOrFile(
            path: String = System.getenv("XHREC_MANYVIDS_CONFIG")?.takeIf(String::isNotBlank) ?: "manyvids.json"
        ): ManyVidsConfig {
            val file = File(path)
            if (!file.exists()) return ManyVidsConfig()
            return try {
                fromJson(Json.parseToJsonElement(file.readText()).jsonObject)
            } catch (e: Exception) {
                logger.warn("Failed to load manyvids config from {}: {}", path, e.javaClass.simpleName)
                ManyVidsConfig()
            }
        }
    }
}
