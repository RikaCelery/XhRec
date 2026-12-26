package github.rikacelery.v3.platform

import kotlinx.serialization.json.JsonObject

interface PlatformTools {
    fun hosts(): JsonObject
    fun validateHosts(value: JsonObject)
    fun updateHosts(value: JsonObject)
    fun users(): List<PublicAccount>
    suspend fun favoriteIds(users: List<Long>): List<Long>
    suspend fun favoriteName(id: Long): String?
}

data class PublicAccount(val userId: Long, val username: String, val coins: Long)
