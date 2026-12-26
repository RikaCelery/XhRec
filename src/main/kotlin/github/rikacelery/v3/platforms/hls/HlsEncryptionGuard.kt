package github.rikacelery.v3.platforms.hls

import github.rikacelery.v3.platform.DriverError

/**
 * What an HLS playlist says about content encryption.
 *
 * This is deliberately only a classification of plaintext vs protected media.
 * The recorders do not implement a CDM, license acquisition or decryption.
 */
sealed interface HlsEncryption {
    data object None : HlsEncryption
    data class Aes128(val detail: String) : HlsEncryption
    data class Drm(val detail: String) : HlsEncryption
}

/**
 * Detects the HLS/fMP4 protection markers used by Widevine, FairPlay, PlayReady
 * and common-encryption streams. Detected encryption is rejected as a permanent
 * driver error so the scheduler does not retry a protected room forever.
 */
object HlsEncryptionGuard {
    const val DRM_MESSAGE = "DRM-protected stream, cannot record"
    const val AES128_MESSAGE = "AES-128 encrypted HLS is not supported"

    private val drmKeyFormats = listOf(
        "widevine",
        "playready",
        "streamingkeydelivery",
        "urn:uuid:",
        "fairplay"
    )

    fun inspectPlaylist(text: String): HlsEncryption {
        var found: HlsEncryption = HlsEncryption.None
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-KEY:") && !line.startsWith("#EXT-X-SESSION-KEY:")) continue
            val attributes = parseAttributes(line)
            val method = attributes["METHOD"].orEmpty().trim().uppercase()
            val keyFormat = attributes["KEYFORMAT"].orEmpty().trim().lowercase()
            val uri = attributes["URI"].orEmpty().trim().lowercase()
            val detail = buildString {
                append("METHOD=").append(method)
                if (keyFormat.isNotEmpty()) append(", KEYFORMAT=").append(keyFormat)
            }
            val drmSystem = drmKeyFormats.any(keyFormat::contains) || uri.startsWith("skd://")
            found = when {
                method == "NONE" || method.isEmpty() -> HlsEncryption.None
                method.startsWith("SAMPLE-AES") ||
                    method.contains("23001-7") ||
                    method.contains("CENC") ||
                    method.contains("CBCS") ||
                    drmSystem -> HlsEncryption.Drm(detail)
                else -> HlsEncryption.Aes128(detail)
            }
        }
        return found
    }

    /**
     * Rejects playlist-level DRM and legacy AES-128. AES-128 is not DRM and is
     * reported separately; the feeder still cannot decrypt it.
     */
    fun rejectIfEncrypted(text: String) {
        when (val encryption = inspectPlaylist(text)) {
            HlsEncryption.None -> Unit
            is HlsEncryption.Drm -> throw DriverError.PermanentUnit(
                "$DRM_MESSAGE (${encryption.detail})"
            )
            is HlsEncryption.Aes128 -> throw DriverError.PermanentUnit(
                "$AES128_MESSAGE (${encryption.detail})"
            )
        }
    }

    /**
     * Checks an fMP4 initialization segment for protected sample entries
     * (`encv` video / `enca` audio). Returns a readable reason, or null when
     * no protected sample entry can be found. Non-fMP4 bytes are harmless here.
     */
    fun encryptedInitReason(init: ByteArray): String? {
        val moov = childBoxes(init, 0, init.size).firstOrNull { it.type == "moov" } ?: return null
        val traks = childBoxes(init, moov.start, moov.end).filter { it.type == "trak" }
        for (trak in traks) {
            val mdia = child(init, trak, "mdia") ?: continue
            val minf = child(init, mdia, "minf") ?: continue
            val stbl = child(init, minf, "stbl") ?: continue
            val stsd = child(init, stbl, "stsd") ?: continue
            // stsd is a FullBox: 4 bytes version/flags, then a 4-byte entry count.
            if (stsd.start + 8 > stsd.end) continue
            val entries = childBoxes(init, stsd.start + 8, stsd.end)
            val protectedEntry = entries.firstOrNull { it.type == "encv" || it.type == "enca" }
            if (protectedEntry != null) {
                return "encrypted sample entry '${protectedEntry.type}' in the init segment"
            }
        }
        return null
    }

    fun rejectIfEncryptedInitSegment(init: ByteArray) {
        val reason = encryptedInitReason(init) ?: return
        throw DriverError.PermanentUnit("$DRM_MESSAGE ($reason)")
    }

    private data class Box(val type: String, val start: Int, val end: Int)

    private fun child(data: ByteArray, parent: Box, type: String): Box? =
        childBoxes(data, parent.start, parent.end).firstOrNull { it.type == type }

    private fun childBoxes(data: ByteArray, start: Int, end: Int): List<Box> {
        if (start < 0 || end > data.size || start >= end) return emptyList()
        val result = mutableListOf<Box>()
        var position = start
        while (position + 8 <= end) {
            val shortSize = readUInt32(data, position)
            var headerSize = 8
            var size = shortSize
            if (shortSize == 1L) {
                if (position + 16 > end) break
                size = readUInt64Positive(data, position + 8)
                headerSize = 16
            } else if (shortSize == 0L) {
                size = (end - position).toLong()
            }
            if (size < headerSize || size > Int.MAX_VALUE || position.toLong() + size > end) break
            val boxEnd = position + size.toInt()
            if (boxEnd > data.size) break
            val type = String(data, position + 4, 4, Charsets.ISO_8859_1)
            result.add(Box(type, position + headerSize, boxEnd))
            position = boxEnd
        }
        return result
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun readUInt64Positive(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            val byte = data[offset + i].toLong() and 0xFF
            if (value > (Long.MAX_VALUE shr 8)) return Long.MAX_VALUE
            value = (value shl 8) or byte
        }
        return value
    }

    private fun parseAttributes(line: String): Map<String, String> {
        val attributes = line.substringAfter(':', missingDelimiterValue = "")
        val result = mutableMapOf<String, String>()
        var position = 0
        while (position < attributes.length) {
            while (position < attributes.length && (attributes[position] == ',' || attributes[position] == ' ')) {
                position++
            }
            if (position >= attributes.length) break
            val equals = attributes.indexOf('=', startIndex = position)
            if (equals < 0) break
            val name = attributes.substring(position, equals).trim().uppercase()
            val valueStart = equals + 1
            if (valueStart >= attributes.length) {
                result[name] = ""
                break
            }
            val value: String
            if (attributes[valueStart] == '"') {
                val quoteEnd = attributes.indexOf('"', startIndex = valueStart + 1)
                if (quoteEnd < 0) {
                    value = attributes.substring(valueStart + 1)
                    position = attributes.length
                } else {
                    value = attributes.substring(valueStart + 1, quoteEnd)
                    position = quoteEnd + 1
                }
            } else {
                var comma = attributes.indexOf(',', startIndex = valueStart)
                if (comma < 0) comma = attributes.length
                value = attributes.substring(valueStart, comma).trim()
                position = comma
            }
            result[name] = value
        }
        return result
    }
}
