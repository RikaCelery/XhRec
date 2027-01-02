package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.AccountRef
import github.rikacelery.v3.platform.PlatformId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val XHAMSTERLIVE_PLATFORM_ID = PlatformId("xhamsterlive")
private val xHamsterLiveAccountsJson = Json { prettyPrint = true }

/**
 * Updates only account `coins` in a live XHammerLive config file. Other fields, account order,
 * cookies and unknown keys are preserved; the replacement is atomic and keeps POSIX permissions.
 */
internal fun persistXHamsterLiveAccountCoins(path: String, coinsById: Map<String, Long>): Boolean {
    if (coinsById.isEmpty()) return false
    val file = File(path)
    if (!file.isFile) return false
    val root = Json.parseToJsonElement(file.readText()).jsonObject
    val accounts = root["accounts"] as? JsonArray ?: return false
    var changed = false
    val updated = JsonArray(accounts.map { element ->
        val account = element as? JsonObject ?: return@map element
        val id = (account["id"] as? JsonPrimitive)?.contentOrNull ?: return@map element
        val tokens = coinsById[id] ?: return@map element
        if ((account["coins"] as? JsonPrimitive)?.longOrNull == tokens) return@map element
        changed = true
        JsonObject(account + ("coins" to JsonPrimitive(tokens)))
    })
    if (!changed) return false
    val parent = file.absoluteFile.parentFile.toPath()
    val permissions = try {
        PosixFilePermissions.asFileAttribute(Files.getPosixFilePermissions(file.toPath()))
    } catch (_: Exception) {
        null
    }
    val temp = if (permissions != null) {
        Files.createTempFile(parent, ".${file.name}.", ".tmp", permissions)
    } else {
        Files.createTempFile(parent, ".${file.name}.", ".tmp")
    }
    try {
        val content = xHamsterLiveAccountsJson.encodeToString(
            JsonObject.serializer(),
            JsonObject(root + ("accounts" to updated))
        ) + "\n"
        Files.writeString(temp, content, StandardCharsets.UTF_8)
        try {
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return true
    } finally {
        Files.deleteIfExists(temp)
    }
}

@kotlinx.serialization.Serializable
data class XHamsterLiveHosts(
    val platformHosts: List<String> = DEFAULT_PLATFORM_HOSTS,
    val webSocketHosts: List<String> = DEFAULT_WS_HOSTS,
    val hlsMasterHost: String = DEFAULT_HLS_MASTER_HOST,
    val hlsHosts: List<String> = DEFAULT_HLS_HOSTS,
    val thumbHost: String = DEFAULT_THUMB_HOST,
    val webHost: String = "xhamsterlive.com",
    val previewHost: String = "zh.xhamsterlive.com"
) {
    init {
        require(platformHosts.isNotEmpty()) { "platformHosts must not be empty" }
        require(webSocketHosts.isNotEmpty()) { "webSocketHosts must not be empty" }
        require(hlsMasterHost.isNotBlank()) { "hlsMasterHost must not be blank" }
        require(hlsHosts.isNotEmpty()) { "hlsHosts must not be empty" }
        require(thumbHost.isNotBlank()) { "thumbHost must not be blank" }
    }

    companion object {
        val DEFAULT_PLATFORM_HOSTS = listOf("xhamsterlive.com", "stripchat.com")
        val DEFAULT_WS_HOSTS = listOf("websocket-v6.xhamsterlive.com")
        const val DEFAULT_HLS_MASTER_HOST = "edge-hls.doppiocdn.org"
        val DEFAULT_HLS_HOSTS = listOf("media-hls.doppiocdn.org", "media-hls.doppiocdn.net")
        const val DEFAULT_THUMB_HOST = "img.doppiocdn.org"

        val DEFAULT = XHamsterLiveHosts()

        private fun sanitizeList(values: List<String>?): List<String> =
            values.orEmpty().mapNotNull { it.trim().trimEnd('/').takeIf(String::isNotEmpty) }.distinct()

        fun sanitize(raw: XHamsterLiveHosts): XHamsterLiveHosts = XHamsterLiveHosts(
            platformHosts = sanitizeList(raw.platformHosts).ifEmpty { DEFAULT_PLATFORM_HOSTS },
            webSocketHosts = sanitizeList(raw.webSocketHosts).ifEmpty { DEFAULT_WS_HOSTS },
            hlsMasterHost = raw.hlsMasterHost.trim().trimEnd('/').ifEmpty { DEFAULT_HLS_MASTER_HOST },
            hlsHosts = sanitizeList(raw.hlsHosts).ifEmpty { DEFAULT_HLS_HOSTS },
            webHost = raw.webHost, previewHost = raw.previewHost,
            thumbHost = raw.thumbHost.trim().trimEnd('/').ifEmpty { DEFAULT_THUMB_HOST }
        )

        fun fromJson(json: JsonObject): XHamsterLiveHosts {
            fun strList(key: String): List<String>? =
                (json[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            return sanitize(
                XHamsterLiveHosts(
                    platformHosts = strList("platformHosts") ?: DEFAULT_PLATFORM_HOSTS,
                    webSocketHosts = strList("webSocketHosts") ?: DEFAULT_WS_HOSTS,
                    hlsMasterHost = (json["hlsMasterHost"] as? JsonPrimitive)?.contentOrNull ?: DEFAULT_HLS_MASTER_HOST,
                    hlsHosts = strList("hlsHosts") ?: DEFAULT_HLS_HOSTS,
                    webHost = json["webHost"]?.jsonPrimitive?.contentOrNull ?: DEFAULT.webHost,
                    previewHost = json["previewHost"]?.jsonPrimitive?.contentOrNull ?: DEFAULT.previewHost,
                    thumbHost = (json["thumbHost"] as? JsonPrimitive)?.contentOrNull ?: DEFAULT_THUMB_HOST
                )
            )
        }
    }
}

data class XHamsterLiveAccount(
    val id: String,
    val userId: Long,
    val username: String,
    val cookie: String,
    val coins: Long = 0,
    val default: Boolean = false
) {
    init {
        require(id.isNotBlank()) { "account id must not be blank" }
    }

    fun ref(): AccountRef = AccountRef(XHAMSTERLIVE_PLATFORM_ID, id)

    override fun toString(): String = "XHamsterLiveAccount(id=$id, userId=$userId, username=$username)"
}

data class XHamsterLiveAccessPolicy(
    val recordPublic: Boolean = true,
    val recordFreeSpy: Boolean = true,
    val autoPayTicket: Boolean = false,
    val autoPaySpy: Boolean = false,
    val autoPayGroup: Boolean = false,
    val maxTicketRate: Long = 0,
    val maxGroupRate: Long = 0
) {
    companion object {
        private val BOOL_KEYS = setOf("recordPublic", "recordFreeSpy", "autoPayTicket", "autoPaySpy", "autoPayGroup")
        private val LONG_KEYS = setOf("maxTicketRate", "maxGroupRate")
        private val ALLOWED_KEYS = BOOL_KEYS + LONG_KEYS

        fun validate(policy: JsonObject) {
            for ((key, value) in policy) {
                require(key in ALLOWED_KEYS) { "Unsupported xhamsterlive access policy key: $key" }
                val primitive = value as? JsonPrimitive
                require(primitive != null && !primitive.isString) {
                    "xhamsterlive access policy '$key' has an invalid type"
                }
                if (key in BOOL_KEYS) {
                    require(primitive.booleanOrNull != null) {
                        "xhamsterlive access policy '$key' must be a boolean"
                    }
                } else {
                    val n = primitive.longOrNull
                    require(n != null && n >= 0) {
                        "xhamsterlive access policy '$key' must be a non-negative Long"
                    }
                }
            }
        }

        fun fromJson(policy: JsonObject): XHamsterLiveAccessPolicy {
            validate(policy)
            fun bool(key: String, default: Boolean): Boolean =
                (policy[key] as? JsonPrimitive)?.booleanOrNull ?: default
            fun long(key: String): Long = (policy[key] as? JsonPrimitive)?.longOrNull ?: 0L
            return XHamsterLiveAccessPolicy(
                recordPublic = bool("recordPublic", true),
                recordFreeSpy = bool("recordFreeSpy", true),
                autoPayTicket = bool("autoPayTicket", false),
                autoPaySpy = bool("autoPaySpy", false),
                autoPayGroup = bool("autoPayGroup", false),
                maxTicketRate = long("maxTicketRate"),
                maxGroupRate = long("maxGroupRate")
            )
        }
    }
}

data class XHamsterLiveConfig(
    @Volatile var hosts: XHamsterLiveHosts = XHamsterLiveHosts.DEFAULT,
    val streamAuthKey: String = DEFAULT_PKEY,
    val decryptKeys: Map<String, String> = DEFAULT_DECRYPT_KEYS,
    val accounts: List<XHamsterLiveAccount> = emptyList(),
    val spyTokenPollDelay: Duration = 500.milliseconds,
    val spyTokenPollRetryDelay: Duration = 2.seconds,
    val spyTokenPollAttempts: Int = 4,
    /** Source file for persisted account display snapshots; null when built in memory. */
    val configPath: String? = null
) {
    companion object {
        private val logger = LoggerFactory.getLogger(XHamsterLiveConfig::class.java)
        const val DEFAULT_PKEY = "Fq6m2TO2ZeBkRPm9"
        const val DEFAULT_DECRYPT_KEY = "YzWScuyQRGAGcxx1KIJmiQ7BY9Vi35ftwLqUOVO8uoo="
        val DEFAULT_DECRYPT_KEYS: Map<String, String> = mapOf(DEFAULT_PKEY to DEFAULT_DECRYPT_KEY)

        fun fromJson(json: JsonObject, configPath: String? = null): XHamsterLiveConfig {
            val hosts = XHamsterLiveHosts.fromJson(json)
            val pkey = (json["streamAuthKey"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank) ?: DEFAULT_PKEY
            val keys = LinkedHashMap<String, String>(DEFAULT_DECRYPT_KEYS)
            (json["decryptKeys"] as? JsonObject)?.forEach { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let { keys[k] = it }
            }
            val accounts = (json["accounts"] as? JsonArray)?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val userId = (obj["userId"] as? JsonPrimitive)?.longOrNull ?: 0L
                val username = (obj["username"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val cookie = (obj["cookie"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                XHamsterLiveAccount(
                    id, userId, username, cookie,
                    obj["coins"]?.jsonPrimitive?.longOrNull ?: 0,
                    obj["default"]?.jsonPrimitive?.booleanOrNull ?: false
                )
            }.orEmpty()
            return XHamsterLiveConfig(
                hosts = hosts,
                streamAuthKey = pkey,
                decryptKeys = keys,
                accounts = accounts,
                configPath = configPath
            )
        }

        fun defaultAccountRefs(accounts: List<XHamsterLiveAccount>): Set<AccountRef> {
            val flagged = accounts.filter { it.default }
            val chosen = if (flagged.isNotEmpty()) flagged else if (accounts.size == 1) accounts else emptyList()
            return chosen.map { it.ref() }.toSet()
        }

        fun fromEnvOrFile(
            path: String = System.getenv("XHREC_XHLIVE_CONFIG")?.takeIf(String::isNotBlank) ?: "xhamsterlive.json"
        ): XHamsterLiveConfig {
            val file = File(path)
            val absolutePath = file.absolutePath
            if (!file.exists()) return XHamsterLiveConfig(configPath = absolutePath)
            return try {
                fromJson(Json.parseToJsonElement(file.readText()).jsonObject, configPath = absolutePath)
            } catch (e: Exception) {
                logger.warn("Failed to load xhamsterlive config from {}: {}", path, e.javaClass.simpleName, e)
                XHamsterLiveConfig(configPath = absolutePath)
            }
        }
    }
}
