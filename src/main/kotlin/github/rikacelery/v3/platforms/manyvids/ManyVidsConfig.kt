package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.platform.PlatformId
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI

val MANYVIDS_PLATFORM_ID = PlatformId("manyvids")

/**
 * XhRec-side settings only. The Agora SDK, native libraries, ffmpeg, listen address
 * and encoder options belong to the separately deployed manyvids-proxy daemon.
 */
data class ManyVidsConfig(
    val platformHosts: List<String> = DEFAULT_PLATFORM_HOSTS,
    val proxyBaseUrl: String = DEFAULT_PROXY_BASE_URL,
    val apiToken: String? = DEFAULT_API_TOKEN,
    val connectTimeoutSeconds: Int = 5,
    val requestTimeoutSeconds: Int = 30,
    val cacheTtlMs: Long = 10_000L,
    val streamBufferBytes: Int = 64 * 1024
) {
    init {
        require(platformHosts.isNotEmpty() && platformHosts.all { it.isNotBlank() && "://" !in it }) {
            "platformHosts must contain non-empty host names without a scheme"
        }
        val uri = runCatching { URI(proxyBaseUrl.trim()) }.getOrNull()
        require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            "proxyBaseUrl must be an http(s) URL with a host"
        }
        require(connectTimeoutSeconds in 1..120) { "connectTimeoutSeconds must be between 1 and 120" }
        require(requestTimeoutSeconds in 1..300) { "requestTimeoutSeconds must be between 1 and 300" }
        require(cacheTtlMs >= 0) { "cacheTtlMs must not be negative" }
        require(streamBufferBytes in 1024..(4 * 1024 * 1024)) {
            "streamBufferBytes must be between 1024 and 4194304"
        }
    }

    companion object {
        val DEFAULT_PLATFORM_HOSTS = listOf("www.manyvids.com")
        val DEFAULT_PROXY_BASE_URL: String =
            System.getenv("XHREC_MANYVIDS_PROXY_URL")?.takeIf(String::isNotBlank)
                ?: "http://127.0.0.1:8091"
        val DEFAULT_API_TOKEN: String? =
            System.getenv("XHREC_MANYVIDS_PROXY_TOKEN")?.takeIf(String::isNotBlank)

        private val logger = LoggerFactory.getLogger(ManyVidsConfig::class.java)

        fun fromJson(json: JsonObject): ManyVidsConfig {
            fun string(key: String, default: String): String =
                (json[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: default
            fun int(key: String, default: Int): Int =
                (json[key] as? JsonPrimitive)?.intOrNull ?: default
            fun long(key: String, default: Long): Long =
                (json[key] as? JsonPrimitive)?.longOrNull ?: default
            val hosts = (json["platformHosts"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.trimEnd('/') }
                ?.filter { it.isNotEmpty() && "://" !in it }
                ?.distinct()
                ?.ifEmpty { null }
                ?: DEFAULT_PLATFORM_HOSTS
            val defaults = ManyVidsConfig()
            val token = (json["apiToken"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank)
                ?: defaults.apiToken
            return ManyVidsConfig(
                platformHosts = hosts,
                proxyBaseUrl = string("proxyBaseUrl", defaults.proxyBaseUrl),
                apiToken = token,
                connectTimeoutSeconds = int("connectTimeoutSeconds", defaults.connectTimeoutSeconds),
                requestTimeoutSeconds = int("requestTimeoutSeconds", defaults.requestTimeoutSeconds),
                cacheTtlMs = long("cacheTtlMs", defaults.cacheTtlMs),
                streamBufferBytes = int("streamBufferBytes", defaults.streamBufferBytes)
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
                logger.warn("Failed to load manyvids config from {}: {}", path, e.javaClass.simpleName, e)
                ManyVidsConfig()
            }
        }
    }
}
