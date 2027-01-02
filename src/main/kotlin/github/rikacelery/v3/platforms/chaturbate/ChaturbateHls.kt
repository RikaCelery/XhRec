package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import java.net.URI
import kotlin.math.abs

data class ChaturbateVariant(
    val name: String,
    val resolution: String,
    val bandwidth: Long,
    val url: String
)

data class ChaturbateMasterPlaylist(val variants: List<ChaturbateVariant>)

data class ChaturbateSegment(
    val url: String,
    val sequence: Long,
    val initUrl: String?,
    val discontinuitySeq: Long
)

data class ChaturbateMediaPlaylist(
    val segments: List<ChaturbateSegment>,
    val mediaSequence: Long,
    val discontinuitySequence: Long,
    val ended: Boolean,
    val containerExtension: String
)

object ChaturbateHls {
    private val attrRegex = Regex("""([A-Z-]+)=("[^"]*"|[^,]+)""")
    private val mapUriRegex = Regex("""#EXT-X-MAP:URI="([^"]+)"""")
    private val cmafPathRegex = Regex("""live-.+amlst""")

    fun isMasterPlaylist(m3u8Text: String): Boolean =
        m3u8Text.lineSequence().any { it.trim().startsWith("#EXT-X-STREAM-INF:") }

    fun parseMaster(m3u8Text: String, baseUrl: String? = null): ChaturbateMasterPlaylist {
        HlsEncryptionGuard.rejectIfEncrypted(m3u8Text)
        val lines = m3u8Text.lines()
        val variants = mutableListOf<ChaturbateVariant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = parseAttributes(line.substringAfter("#EXT-X-STREAM-INF:"))
                i++
                while (i < lines.size && (lines[i].isBlank() || lines[i].trimStart().startsWith("#"))) {
                    i++
                }
                val rawUrl = if (i < lines.size) lines[i].trim() else ""
                if (rawUrl.isNotEmpty()) {
                    val resolution = attrs["RESOLUTION"].orEmpty()
                    val fps = attrs["FRAME-RATE"].orEmpty()
                    variants.add(
                        ChaturbateVariant(
                            name = buildQualityName(resolution, fps),
                            resolution = resolution,
                            bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                            url = resolveUri(baseUrl, rawUrl)
                        )
                    )
                }
            }
            i++
        }
        return ChaturbateMasterPlaylist(variants)
    }

    fun selectVariant(master: ChaturbateMasterPlaylist, requested: String): ChaturbateVariant? {
        if (master.variants.isEmpty()) return null
        if (requested == "highest") return master.variants.maxByOrNull { it.bandwidth }
        master.variants.find { it.name == requested }?.let { return it }

        val reqParts = requested.split("p").filter(String::isNotEmpty)
        val reqHeight = reqParts.getOrNull(0)?.toIntOrNull()
            ?: return master.variants.maxByOrNull { it.bandwidth }
        val reqFps = reqParts.getOrNull(1)?.toIntOrNull()
        return master.variants.minByOrNull { variant ->
            val qParts = variant.name.split("p").filter(String::isNotEmpty)
            val height = qParts.getOrNull(0)?.toIntOrNull() ?: 0
            val fps = qParts.getOrNull(1)?.toIntOrNull() ?: 30
            if (reqFps != null) abs(height - reqHeight) + abs(fps - reqFps)
            else abs(height - reqHeight)
        }
    }

    fun parseMedia(m3u8Text: String, baseUrl: String? = null): ChaturbateMediaPlaylist {
        HlsEncryptionGuard.rejectIfEncrypted(m3u8Text)
        val lines = m3u8Text.lines()
        var mediaSequence = 0L
        var baseDiscontinuity = 0L
        var currentDiscontinuity = 0L
        var currentInitUrl: String? = null
        var sawMap = false
        var ended = false
        val segments = mutableListOf<ChaturbateSegment>()

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = line.substringAfter("#EXT-X-MEDIA-SEQUENCE:").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> {
                    baseDiscontinuity = line.substringAfter("#EXT-X-DISCONTINUITY-SEQUENCE:").trim().toLongOrNull() ?: 0L
                    currentDiscontinuity = baseDiscontinuity
                }
                line == "#EXT-X-DISCONTINUITY" -> {
                    currentDiscontinuity++
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = mapUriRegex.find(line)?.groupValues?.get(1)
                    if (uri != null) {
                        sawMap = true
                        currentInitUrl = resolveUri(baseUrl, uri)
                    }
                }
                line == "#EXT-X-ENDLIST" -> {
                    ended = true
                }
                line.startsWith("#") -> {
                    // Ignore #EXTINF, #EXT-X-PART (avoid duplicating LL-HLS parts with full segments), etc.
                }
                else -> {
                    val resolved = resolveUri(baseUrl, line)
                    segments.add(
                        ChaturbateSegment(
                            url = resolved,
                            sequence = mediaSequence + segments.size,
                            initUrl = currentInitUrl,
                            discontinuitySeq = currentDiscontinuity
                        )
                    )
                }
            }
        }

        val isFmp4 = sawMap || segments.any { seg ->
            val path = seg.url.substringBefore("?").lowercase()
            path.endsWith(".m4s") || path.endsWith(".mp4")
        }
        return ChaturbateMediaPlaylist(
            segments = segments,
            mediaSequence = mediaSequence,
            discontinuitySequence = baseDiscontinuity,
            ended = ended,
            containerExtension = if (isFmp4) "mp4" else "ts"
        )
    }

    fun isLlHlsUrl(url: String): Boolean =
        url.contains("/llhls.m3u8") || url.contains("/v1/edge/streams/")

    fun cmafFallbackUrl(url: String): String? {
        if (isLlHlsUrl(url)) return null
        var updated = url.replace("playlist.m3u8", "playlist_sfm4s.m3u8")
        updated = cmafPathRegex.replace(updated, "live-c-fhls/amlst")
        return updated.takeIf { it != url }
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
