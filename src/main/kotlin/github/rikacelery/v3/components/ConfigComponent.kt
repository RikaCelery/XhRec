package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class RoomCatalog(val version: Int = 2, val nextId: Long = 1, val rooms: List<Room> = emptyList(),
    val mask: Boolean? = null,
    val logLevel: String? = null,
    val hosts: Map<String, kotlinx.serialization.json.JsonObject> = emptyMap()
)

/** A single owner commits the room list and allocator together, including after removals. */
open class ConfigComponent(private val file: File) {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun exists(): Boolean = file.exists()

    suspend fun delete() = withContext(Dispatchers.IO) {
        Files.deleteIfExists(file.absoluteFile.toPath())
    }

    suspend fun load(): RoomCatalog = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext RoomCatalog()
        val catalog = json.decodeFromString<RoomCatalog>(file.readText())
        require(catalog.version == 2 && catalog.nextId > 0)
        require(catalog.rooms.all { it.id in 1 until catalog.nextId })
        require(catalog.rooms.distinctBy { it.id }.size == catalog.rooms.size)
        require(catalog.rooms.distinctBy { it.channel.key }.size == catalog.rooms.size)
        catalog
    }

    open suspend fun save(catalog: RoomCatalog): Unit = withContext(Dispatchers.IO) {
        val target = file.absoluteFile.toPath()
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, ".rooms-", ".json")
        try {
            Files.writeString(temp, json.encodeToString(catalog))
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
