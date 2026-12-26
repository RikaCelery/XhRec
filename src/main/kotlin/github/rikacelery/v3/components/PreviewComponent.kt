package github.rikacelery.v3.components

import github.rikacelery.v3.data.Room
import github.rikacelery.v3.platform.PlatformRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

class PreviewComponent(private val registry: PlatformRegistry, tmpDir: File) {
    private val root = File(tmpDir, "preview")
    private val permits = Semaphore(4)
    private val spriteLock = Mutex()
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
            .filter { it.extension == "jpg" && (it.nameWithoutExtension.toLongOrNull() ?: 0L) >= cutoff }
            .sortedBy { it.nameWithoutExtension.toLong() }.takeLast(24)
    }

    suspend fun collect(rooms: List<Room>) = supervisorScope {
        rooms.forEach { room ->
            launch {
                permits.withPermit {
                    try {
                        val dir = directory(room)
                        val now = System.currentTimeMillis()
                        val slot = now / SLOT * SLOT
                        val file = File(dir, "$slot.jpg")
                        if (file.exists()) return@withPermit
                        val data = withTimeoutOrNull(15_000) { snapshot(room) } ?: return@withPermit
                        val image = ImageIO.read(data.inputStream()) ?: return@withPermit
                        val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else {
                            BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also { target ->
                                val g = target.createGraphics()
                                try {
                                    g.drawImage(image, 0, 0, null)
                                } finally {
                                    g.dispose()
                                }
                            }
                        }
                        dir.mkdirs()
                        val temp = File(dir, "$slot.tmp")
                        try {
                            if (ImageIO.write(rgb, "jpg", temp)) temp.renameTo(file)
                        } finally {
                            temp.delete()
                        }
                        dir.listFiles().orEmpty().forEach {
                            val timestamp = it.nameWithoutExtension.toLongOrNull()
                            if (it.extension == "jpg" && timestamp != null && timestamp <= slot - 24 * SLOT) it.delete()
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

    suspend fun latest(room: Room): ByteArray? = withContext(Dispatchers.IO) {
        try {
            samples(room).lastOrNull()?.readBytes() ?: snapshot(room)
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
    }
}
