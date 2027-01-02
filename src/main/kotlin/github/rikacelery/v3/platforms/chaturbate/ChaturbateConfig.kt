package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.AccountRef
import github.rikacelery.v3.platform.PlatformId
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.File

val CHATURBATE_PLATFORM_ID = PlatformId("chaturbate")

internal const val CHATURBATE_ANONYMOUS_COOKIE_JAR = "chaturbate:anonymous"

/** Cookies belong to one site user or one logged-in account, never to the whole process. */
internal fun chaturbateCookieJarKey(account: AccountRef?): String =
    if (account == null) CHATURBATE_ANONYMOUS_COOKIE_JAR else "chaturbate:account:${account.id}"

data class ChaturbateHosts(
    val platformHosts: List<String> = DEFAULT_PLATFORM_HOSTS,
    val thumbHost: String = DEFAULT_THUMB_HOST
) {
    init {
        require(platformHosts.isNotEmpty()) { "platformHosts must not be empty" }
        require(thumbHost.isNotBlank()) { "thumbHost must not be blank" }
    }

    companion object {
        val DEFAULT_PLATFORM_HOSTS = listOf("chaturbate.com", "en.chaturbate.com")
        const val DEFAULT_THUMB_HOST = "thumb.live.mmcdn.com"

        val DEFAULT = ChaturbateHosts()

        private fun sanitizeList(values: List<String>?): List<String> =
            values.orEmpty().mapNotNull { it.trim().trimEnd('/').takeIf(String::isNotEmpty) }.distinct()

        fun sanitize(raw: ChaturbateHosts): ChaturbateHosts = ChaturbateHosts(
            platformHosts = sanitizeList(raw.platformHosts).ifEmpty { DEFAULT_PLATFORM_HOSTS },
            thumbHost = raw.thumbHost.trim().trimEnd('/').ifEmpty { DEFAULT_THUMB_HOST }
        )

        fun fromJson(json: JsonObject): ChaturbateHosts {
            val hosts = (json["platformHosts"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: DEFAULT_PLATFORM_HOSTS
            val thumb = (json["thumbHost"] as? JsonPrimitive)?.contentOrNull ?: DEFAULT_THUMB_HOST
            return sanitize(ChaturbateHosts(platformHosts = hosts, thumbHost = thumb))
        }
    }
}

data class ChaturbateAccount(
    val id: String,
    val username: String,
    val cookie: String,
    val default: Boolean = false
) {
    init {
        require(id.isNotBlank()) { "account id must not be blank" }
    }

    fun ref(): AccountRef = AccountRef(CHATURBATE_PLATFORM_ID, id)

    override fun toString(): String = "ChaturbateAccount(id=$id, username=$username)"
}

data class ChaturbateAccessPolicy(
    val recordPublic: Boolean = true,
    val recordPrivate: Boolean = false,
    val recordGroup: Boolean = false
) {
    companion object {
        private val ALLOWED_KEYS = setOf("recordPublic", "recordPrivate", "recordGroup")

        fun validate(policy: JsonObject) {
            for ((key, value) in policy) {
                require(key in ALLOWED_KEYS) { "Unsupported chaturbate access policy key: $key" }
                val primitive = value as? JsonPrimitive
                require(primitive != null && !primitive.isString && primitive.booleanOrNull != null) {
                    "chaturbate access policy '$key' must be a boolean"
                }
            }
        }

        fun fromJson(policy: JsonObject): ChaturbateAccessPolicy {
            validate(policy)
            fun bool(key: String, default: Boolean): Boolean =
                (policy[key] as? JsonPrimitive)?.booleanOrNull ?: default
            return ChaturbateAccessPolicy(
                recordPublic = bool("recordPublic", true),
                recordPrivate = bool("recordPrivate", false),
                recordGroup = bool("recordGroup", false)
            )
        }
    }
}

data class ChaturbateConfig(
    val hosts: ChaturbateHosts = ChaturbateHosts.DEFAULT,
    val accounts: List<ChaturbateAccount> = emptyList(),
    val bulkUpdate: Boolean = true,
    val bulkCacheTtlMs: Long = 20_000L,
    val rateLimitCooldownMs: Long = 180_000L,
    val affiliateWm: String = "DkfRj"
) {
    companion object {
        private val logger = LoggerFactory.getLogger(ChaturbateConfig::class.java)

        fun fromJson(json: JsonObject): ChaturbateConfig {
            val hosts = ChaturbateHosts.fromJson(json)
            val accounts = (json["accounts"] as? JsonArray)?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val username = (obj["username"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val cookie = (obj["cookie"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                ChaturbateAccount(id, username, cookie, obj["default"]?.jsonPrimitive?.booleanOrNull ?: false)
            }.orEmpty()
            val bulkUpdate = (json["bulkUpdate"] as? JsonPrimitive)?.booleanOrNull ?: true
            val bulkCacheTtlMs = ((json["bulkCacheTtlMs"] as? JsonPrimitive)?.longOrNull ?: 20_000L).coerceAtLeast(0L)
            val rateLimitCooldownMs =
                ((json["rateLimitCooldownMs"] as? JsonPrimitive)?.longOrNull ?: 180_000L).coerceAtLeast(0L)
            val affiliateWm = (json["affiliateWm"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank) ?: "DkfRj"
            return ChaturbateConfig(
                hosts = hosts,
                accounts = accounts,
                bulkUpdate = bulkUpdate,
                bulkCacheTtlMs = bulkCacheTtlMs,
                rateLimitCooldownMs = rateLimitCooldownMs,
                affiliateWm = affiliateWm
            )
        }

        fun defaultAccountRefs(accounts: List<ChaturbateAccount>): Set<AccountRef> {
            val flagged = accounts.filter { it.default }
            val chosen = if (flagged.isNotEmpty()) flagged else if (accounts.size == 1) accounts else emptyList()
            return chosen.map { it.ref() }.toSet()
        }

        fun fromEnvOrFile(
            path: String = System.getenv("XHREC_CB_CONFIG")?.takeIf(String::isNotBlank) ?: "chaturbate.json"
        ): ChaturbateConfig {
            val file = File(path)
            if (!file.exists()) return ChaturbateConfig()
            return try {
                fromJson(Json.parseToJsonElement(file.readText()).jsonObject)
            } catch (e: Exception) {
                logger.warn("Failed to load chaturbate config from {}: {}", path, e.javaClass.simpleName, e)
                ChaturbateConfig()
            }
        }
    }
}
