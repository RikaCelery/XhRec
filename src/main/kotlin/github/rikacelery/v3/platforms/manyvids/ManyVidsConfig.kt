package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.platform.PlatformId
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File

val MANYVIDS_PLATFORM_ID = PlatformId("manyvids")

data class ManyVidsConfig(
    val platformHosts: List<String> = DEFAULT_PLATFORM_HOSTS,
    val proxyPath: String = DEFAULT_PROXY_PATH,
    val ffmpegPath: String = DEFAULT_FFMPEG_PATH,
    val preset: String = "veryfast",
    val videoBitrate: Int = 4_000_000,
    val audioBitrate: Int = 128_000,
    val startTimeoutSeconds: Int = 45,
    val idleTimeoutSeconds: Int = 30,
    val cacheTtlMs: Long = 10_000L,
    val streamBufferBytes: Int = 64 * 1024,
    val verboseProxy: Boolean = false
) {
    init {
        require(platformHosts.isNotEmpty() && platformHosts.all { it.isNotBlank() && "://" !in it }) {
            "platformHosts must contain non-empty host names without a scheme"
        }
        require(proxyPath.isNotBlank()) { "proxyPath must not be blank" }
        require(ffmpegPath.isNotBlank()) { "ffmpegPath must not be blank" }
        require(preset.isNotBlank()) { "preset must not be blank" }
        require(videoBitrate > 0) { "videoBitrate must be positive" }
        require(audioBitrate > 0) { "audioBitrate must be positive" }
        require(startTimeoutSeconds in 1..600) { "startTimeoutSeconds must be between 1 and 600" }
        require(idleTimeoutSeconds in 0..3600) { "idleTimeoutSeconds must be between 0 and 3600" }
        require(cacheTtlMs >= 0) { "cacheTtlMs must not be negative" }
        require(streamBufferBytes in 1024..(4 * 1024 * 1024)) {
            "streamBufferBytes must be between 1024 and 4194304"
        }
    }

    companion object {
        val DEFAULT_PLATFORM_HOSTS = listOf("www.manyvids.com")
        val DEFAULT_PROXY_PATH: String =
            System.getenv("XHREC_MANYVIDS_PROXY")?.takeIf(String::isNotBlank)
                ?: "tools/manyvids-proxy/bin/manyvids-proxy"
        val DEFAULT_FFMPEG_PATH: String =
            System.getenv("FFMPEG_PATH")?.takeIf(String::isNotBlank) ?: "ffmpeg"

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
            val defaults = ManyVidsConfig()
            val proxyPath = (json["proxyPath"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank)
                ?: defaults.proxyPath
            val ffmpegPath = (json["ffmpegPath"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank)
                ?: defaults.ffmpegPath
            return ManyVidsConfig(
                platformHosts = hosts,
                proxyPath = proxyPath,
                ffmpegPath = ffmpegPath,
                preset = string("preset", defaults.preset),
                videoBitrate = int("videoBitrate", defaults.videoBitrate),
                audioBitrate = int("audioBitrate", defaults.audioBitrate),
                startTimeoutSeconds = int("startTimeoutSeconds", defaults.startTimeoutSeconds),
                idleTimeoutSeconds = int("idleTimeoutSeconds", defaults.idleTimeoutSeconds),
                cacheTtlMs = long("cacheTtlMs", defaults.cacheTtlMs),
                streamBufferBytes = int("streamBufferBytes", defaults.streamBufferBytes),
                verboseProxy = bool("verboseProxy", defaults.verboseProxy)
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
