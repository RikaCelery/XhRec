package github.rikacelery.v3.platform

import kotlinx.serialization.json.JsonObject

interface PlatformTools {
    fun hosts(): JsonObject
    fun validateHosts(value: JsonObject)
    fun updateHosts(value: JsonObject)
    fun users(): List<PublicAccount>
    /** Whether [refreshUsers] should also run on the runtime's periodic account refresh task. */
    val backgroundAccountRefresh: Boolean get() = false
    /** Refreshes display account snapshots when supported; defaults to the static view. */
    suspend fun refreshUsers(): List<PublicAccount> = users()
    suspend fun favoriteIds(users: List<Long>): List<Long>
    suspend fun favoriteName(id: Long): String?
}

data class PublicAccount(val id: String, val userId: Long, val username: String, val coins: Long, val default: Boolean = false)
