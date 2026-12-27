package github.rikacelery.v3.components

import github.rikacelery.v3.data.Room
import github.rikacelery.v3.platform.PlatformRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

class PreviewComponent(private val registry: PlatformRegistry, tmpDir: File) {
    private val root = File(tmpDir, "preview")
    private val permits = Semaphore(4)
    private val spriteLock = Mutex()
    private val avatarLock = Mutex()
    private val sprites = object : LinkedHashMap<File, Pair<List<File>, ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Pair<List<File>, ByteArray>>) = size > 16
    }

    suspend fun snapshot(room: Room): ByteArray? =
        registry[room.channel.key.platform]?.previews?.snapshot(room.channel.key)

    private fun directory(room: Room): File {
        val key = room.channel.key
        val digest = MessageDigest.getInstance("SHA-256")
        val platform = key.platform.value
        val identity = "${platform.length}:$platform${key.nativeId}"
        val hash = HexFormat.of().formatHex(digest.digest(identity.toByteArray()))
        return File(root, "${room.id}-$hash")
    }

    private fun samples(room: Room): List<File> {
        val cutoff = System.currentTimeMillis() - 24 * SLOT
        return directory(room).listFiles().orEmpty()
            .filter { it.extension.lowercase() in SAMPLE_EXTENSIONS && (it.nameWithoutExtension.toLongOrNull() ?: 0L) >= cutoff }
            .sortedBy { it.nameWithoutExtension.toLong() }.takeLast(24)
    }

    private fun sampleSlot(dir: File, slot: Long): File? =
        dir.listFiles().orEmpty().firstOrNull {
            it.extension.lowercase() in SAMPLE_EXTENSIONS && it.nameWithoutExtension.toLongOrNull() == slot
        }

    private fun imageExtension(data: ByteArray): String? = when {
        data.size >= 12 &&
            data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
            data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte() -> "webp"
        data.size >= 4 &&
            data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
            data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() -> "png"
        data.size >= 3 &&
            data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte() -> "jpg"
        else -> null
    }

    suspend fun collect(rooms: List<Room>) = supervisorScope {
        rooms.forEach { room ->
            launch {
                permits.withPermit {
                    try {
                        val dir = directory(room)
                        val now = System.currentTimeMillis()
                        val slot = now / SLOT * SLOT
                        if (sampleSlot(dir, slot) != null) return@withPermit
                        val data = withTimeoutOrNull(15_000) { snapshot(room) } ?: return@withPermit
                        // Decode with ImageIO/TwelveMonkeys to reject non-images, but keep the
                        // original WebP/PNG/JPEG bytes and serve each sample in its native format.
                        val image = try {
                            ImageIO.read(ByteArrayInputStream(data))
                        } catch (_: Exception) {
                            null
                        } ?: return@withPermit
                        val extension = imageExtension(data) ?: return@withPermit
                        if (image.width <= 0 || image.height <= 0) return@withPermit
                        dir.mkdirs()
                        val file = File(dir, "$slot.$extension")
                        val temp = File(dir, "$slot.$extension.tmp")
                        try {
                            temp.writeBytes(data)
                            if (!temp.renameTo(file)) {
                                file.writeBytes(data)
                                temp.delete()
                            }
                        } finally {
                            temp.delete()
                        }
                        dir.listFiles().orEmpty().forEach {
                            val timestamp = it.nameWithoutExtension.toLongOrNull()
                            if (it.extension.lowercase() in SAMPLE_EXTENSIONS &&
                                timestamp != null && timestamp <= slot - 24 * SLOT) it.delete()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Retry this room on the next sampling interval.
                    }
                }
            }
        }
    }

    private fun avatarFile(room: Room) = File(directory(room), AVATAR_FILE)

    private suspend fun freshAvatar(room: Room): ByteArray? {
        val file = avatarFile(room)
        val fresh = file.isFile && file.length() > 0 &&
            System.currentTimeMillis() - file.lastModified() <= AVATAR_TTL_MS
        return if (fresh) runCatching { file.readBytes() }.getOrNull() else null
    }

    /**
     * Fetches and caches an avatar for rooms with no live snapshot. The original bytes (usually
     * WebP) are kept so /preview/latest can return the platform image without lossy conversion.
     */
    suspend fun ensureAvatar(room: Room): ByteArray? = withContext(Dispatchers.IO) {
        freshAvatar(room)?.let { return@withContext it }
        avatarLock.withLock {
            freshAvatar(room)?.let { return@withLock it }
            val file = avatarFile(room)
            val provider = registry[room.channel.key.platform]?.avatars
            val data = if (provider != null) {
                try {
                    withTimeoutOrNull(15_000) { provider.avatar(room.channel.key) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } else null
            if (data != null && data.isNotEmpty()) {
                val dir = directory(room)
                dir.mkdirs()
                val temp = File(dir, "avatar.tmp")
                try {
                    temp.writeBytes(data)
                    if (!temp.renameTo(file)) {
                        file.writeBytes(data)
                        temp.delete()
                    }
                } finally {
                    temp.delete()
                }
                return@withLock data
            }
            if (file.isFile && file.length() > 0) file.readBytes() else null
        }
    }

    internal suspend fun avatarAt(room: Room): Long? =
        if (ensureAvatar(room) != null) avatarFile(room).lastModified().takeIf { it > 0 } else null

    suspend fun latest(
        room: Room,
        preferAvatar: Boolean = false,
        allowAvatarFallback: Boolean = true
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            if (preferAvatar) {
                freshAvatar(room) ?: ensureAvatar(room) ?: samples(room).lastOrNull()?.readBytes() ?: snapshot(room)
            } else {
                samples(room).lastOrNull()?.readBytes()
                    ?: snapshot(room)
                    ?: if (allowAvatarFallback) freshAvatar(room) ?: ensureAvatar(room) else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun index(room: Room) = withContext(Dispatchers.IO) {
        samples(room).map { it.nameWithoutExtension.toLong() }
    }

    internal suspend fun sprite(room: Room): ByteArray? = withContext(Dispatchers.IO) {
        spriteLock.withLock {
            val dir = directory(room)
            val files = samples(room)
            if (files.isEmpty()) {
                sprites.remove(dir)
                return@withLock null
            }
            sprites[dir]?.takeIf { it.first == files }?.second ?: render(files)?.also {
                sprites[dir] = files to it
            }
        }
    }

    private fun render(files: List<File>): ByteArray? {
        val canvas = BufferedImage(6 * 320, 4 * 180, BufferedImage.TYPE_INT_RGB)
        val graphics = canvas.createGraphics()
        var rendered = false
        try {
            for ((index, file) in files.withIndex()) {
                val image = try {
                    ImageIO.read(file)
                } catch (_: java.io.IOException) {
                    null
                } ?: continue
                graphics.drawImage(image, index % 6 * 320, index / 6 * 180, 320, 180, null)
                rendered = true
            }
        } finally {
            graphics.dispose()
        }
        if (!rendered) return null
        val output = ByteArrayOutputStream()
        ImageIO.write(canvas, "jpg", output)
        return output.toByteArray()
    }

    private companion object {
        const val SLOT = 5 * 60 * 1000L
        const val AVATAR_TTL_MS = 24 * 60 * 60 * 1000L
        const val AVATAR_FILE = "avatar.img"
        val SAMPLE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    }
}
