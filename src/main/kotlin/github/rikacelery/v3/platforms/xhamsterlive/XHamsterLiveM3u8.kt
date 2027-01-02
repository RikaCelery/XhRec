package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import java.net.URI
import java.util.Base64
import kotlin.math.abs

object MouflonDecrypter {
    private fun decodeBase64Lenient(value: String): ByteArray {
        // The live service started emitting reversed tokens without trailing '=' padding
        // (e.g. 22 chars instead of 24). Java's basic decoder rejects those outright.
        val normalized = value.replace('-', '+').replace('_', '/')
        val padding = (4 - normalized.length % 4) % 4
        return Base64.getDecoder().decode(normalized + "=".repeat(padding))
    }

    fun decode(encryptedB64: String, keyB64: String): String {
        val keyBytes = Base64.getDecoder().decode(keyB64)
        require(keyBytes.isNotEmpty()) { "decrypt key must not be empty" }
        val encrypted = decodeBase64Lenient(encryptedB64)
        val decrypted = ByteArray(encrypted.size)
        for (i in encrypted.indices) {
            decrypted[i] = (encrypted[i].toInt() xor (keyBytes[i % keyBytes.size].toInt() and 0xFF)).toByte()
        }
        return String(decrypted, Charsets.UTF_8)
    }

    fun encode(plain: String, keyB64: String): String {
        val keyBytes = Base64.getDecoder().decode(keyB64)
        require(keyBytes.isNotEmpty()) { "decrypt key must not be empty" }
        val input = plain.toByteArray(Charsets.UTF_8)
        val encrypted = ByteArray(input.size)
        for (i in input.indices) {
            encrypted[i] = (input[i].toInt() xor (keyBytes[i % keyBytes.size].toInt() and 0xFF)).toByte()
        }
        return Base64.getEncoder().encodeToString(encrypted)
    }
}

data class ParsedSegment(val url: String, val id: Long?)

data class ParsedMediaPlaylist(
    val initUrl: String?,
    val segments: List<ParsedSegment>,
    val ended: Boolean
)

data class VariantStream(
    val name: String,
    val resolution: String,
    val bandwidth: Long,
    val url: String
)

data class MasterPlaylist(
    val variants: List<VariantStream>,
    val pschKeys: List<String>
)

object XHamsterLiveM3u8 {
    private val segmentIdRegex = Regex("_(\\d+)_[a-zA-Z0-9]{16}_\\d{10}")
    private val partSuffixRegex = Regex("(_part\\d)?\\.mp4$")
    private val attrRegex = Regex("""([A-Z-]+)=("[^"]*"|[^,]+)""")
    private val mapUriRegex = Regex("""#EXT-X-MAP:URI="([^"]+)"""")

    fun segmentIdFromUrl(url: String): Long? =
        segmentIdRegex.find(url)?.groupValues?.get(1)?.toLongOrNull()

    fun parseMedia(m3u8Text: String, decryptKey: String, baseUrl: String? = null): ParsedMediaPlaylist {
        HlsEncryptionGuard.rejectIfEncrypted(m3u8Text)
        val lines = m3u8Text.lines()
        val initRaw = lines.firstNotNullOfOrNull { line ->
            mapUriRegex.find(line.trim())?.groupValues?.get(1)
        } ?: throw IllegalArgumentException("Missing #EXT-X-MAP tag in playlist")
        val initUrl = resolveUri(baseUrl, initRaw)

        val mouflonSegments = mutableListOf<ParsedSegment>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXT-X-MOUFLON:URI:")) continue
            val mouflon = line.substringAfterLast("#EXT-X-MOUFLON:URI:")
            val encrypted = mouflon.replace(partSuffixRegex, "")
                .substringBeforeLast("_")
                .substringAfterLast("_")
            val decrypted = MouflonDecrypter.decode(encrypted.reversed(), decryptKey)
            val resolved = resolveUri(baseUrl, mouflon.replace(encrypted, decrypted))
            mouflonSegments.add(ParsedSegment(resolved, segmentIdFromUrl(resolved)))
        }

        val segments = if (mouflonSegments.isNotEmpty()) {
            mouflonSegments
        } else {
            lines.map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { uri ->
                    val resolved = resolveUri(baseUrl, uri)
                    ParsedSegment(resolved, segmentIdFromUrl(resolved))
                }
        }
        val ended = lines.any { it.trim() == "#EXT-X-ENDLIST" }
        return ParsedMediaPlaylist(initUrl, segments, ended)
    }

    fun parseMaster(m3u8Text: String): MasterPlaylist {
        HlsEncryptionGuard.rejectIfEncrypted(m3u8Text)
        val lines = m3u8Text.lines()
        val pschKeys = mutableListOf<String>()
        val variants = mutableListOf<VariantStream>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            when {
                line.startsWith("#EXT-X-MOUFLON:PSCH:") -> {
                    pschKeys.add(line.substringAfter("PSCH:"))
                }
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = parseAttributes(line.substringAfter("#EXT-X-STREAM-INF:"))
                    i++
                    while (i < lines.size && (lines[i].isBlank() || lines[i].trimStart().startsWith("#"))) {
                        i++
                    }
                    val url = if (i < lines.size) lines[i].trim() else ""
                    if (url.isNotEmpty()) {
                        val resolution = attrs["RESOLUTION"].orEmpty()
                        val fps = attrs["FRAME-RATE"].orEmpty()
                        variants.add(
                            VariantStream(
                                name = buildQualityName(resolution, fps),
                                resolution = resolution,
                                bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                                url = url
                            )
                        )
                    }
                }
            }
            i++
        }
        return MasterPlaylist(variants, pschKeys)
    }

    fun selectVariant(master: MasterPlaylist, requested: String): VariantStream? {
        if (master.variants.isEmpty()) return null
        val clean = master.variants.filterNot { it.name.contains("blurred") }
            .ifEmpty { master.variants }
        if (requested == "highest") return clean.maxByOrNull { it.bandwidth }
        clean.find { it.name == requested }?.let { return it }

        val reqParts = requested.split("p").filter(String::isNotEmpty)
        val reqHeight = reqParts.getOrNull(0)?.toIntOrNull()
            ?: return clean.maxByOrNull { it.bandwidth }
        val reqFps = reqParts.getOrNull(1)?.toIntOrNull()
        return clean.minByOrNull { variant ->
            val qParts = variant.name.split("p").filter(String::isNotEmpty)
            val height = qParts.getOrNull(0)?.toIntOrNull() ?: 0
            val fps = qParts.getOrNull(1)?.toIntOrNull() ?: 30
            if (reqFps != null) abs(height - reqHeight) + abs(fps - reqFps)
            else abs(height - reqHeight)
        }
    }

    internal fun resolveUri(baseUrl: String?, uri: String): String {
        if (baseUrl.isNullOrBlank()) return uri
        return try {
            val parsed = URI(uri)
            if (parsed.isAbsolute) uri else URI(baseUrl).resolve(uri).toString()
        } catch (_: Exception) {
            uri
        }
    }

    private fun parseAttributes(attrStr: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        attrRegex.findAll(attrStr).forEach { match ->
            result[match.groupValues[1]] = match.groupValues[2].removeSurrounding("\"")
        }
        return result
    }

    private fun buildQualityName(resolution: String, frameRate: String): String {
        val height = resolution.split("x").lastOrNull()?.toIntOrNull() ?: return ""
        val fps = frameRate.split(".").firstOrNull()?.toIntOrNull() ?: 30
        return if (fps != 30) "${height}p$fps" else "${height}p"
    }
}
