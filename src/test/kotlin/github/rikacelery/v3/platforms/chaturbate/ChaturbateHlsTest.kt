package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class ChaturbateHlsTest {
    @Test
    fun `parseMaster parses relative and absolute variants and selectVariant picks expected quality`() {
        val masterText = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480,FRAME-RATE=30.000
            chunklist_w1_480p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080,FRAME-RATE=60.000
            https://edge.example/1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,FRAME-RATE=30.000
            chunklist_w1_720p.m3u8
        """.trimIndent()
        assertTrue(ChaturbateHls.isMasterPlaylist(masterText))
        val master = ChaturbateHls.parseMaster(masterText, "https://edge.example/live/playlist.m3u8")
        assertEquals(3, master.variants.size)
        assertEquals("https://edge.example/live/chunklist_w1_480p.m3u8", master.variants[0].url)
        assertEquals("1080p60", ChaturbateHls.selectVariant(master, "highest")?.name)
        assertEquals("720p", ChaturbateHls.selectVariant(master, "720p")?.name)
        assertEquals("480p", ChaturbateHls.selectVariant(master, "540p")?.name)
        assertEquals("1080p60", ChaturbateHls.selectVariant(master, "1080p59")?.name)
    }

    @Test
    fun `selectVariant resolves 360p 540p and 960p presets exactly`() {
        val masterText = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360,FRAME-RATE=30.000
            https://edge.example/live/360p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1100000,RESOLUTION=960x540,FRAME-RATE=30.000
            https://edge.example/live/540p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x960,FRAME-RATE=30.000
            https://edge.example/live/960p.m3u8
        """.trimIndent()
        val master = ChaturbateHls.parseMaster(masterText, "https://edge.example/live/playlist.m3u8")
        assertEquals("360p", ChaturbateHls.selectVariant(master, "360p")?.name)
        assertEquals("540p", ChaturbateHls.selectVariant(master, "540p")?.name)
        assertEquals("960p", ChaturbateHls.selectVariant(master, "960p")?.name)
        assertEquals("https://edge.example/live/540p.m3u8", ChaturbateHls.selectVariant(master, "540p")?.url)
    }

    @Test
    fun `parseMedia parses fMP4 CMAF playlist ignores LL-HLS parts and tracks mid-playlist init`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-DISCONTINUITY-SEQUENCE:2
            #EXT-X-MAP:URI="init_a.m4s"
            #EXT-X-PART:DURATION=0.5,URI="seg_100_p0.m4s"
            #EXTINF:4.0,
            seg_100.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="init_b.m4s"
            #EXTINF:4.0,
            seg_101.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        assertFalse(ChaturbateHls.isMasterPlaylist(playlist))
        val parsed = ChaturbateHls.parseMedia(playlist, "https://edge.example/live/playlist_sfm4s.m3u8")
        assertEquals("mp4", parsed.containerExtension)
        assertEquals(100L, parsed.mediaSequence)
        assertEquals(2L, parsed.discontinuitySequence)
        assertTrue(parsed.ended)
        assertEquals(2, parsed.segments.size)
        assertEquals(100L, parsed.segments[0].sequence)
        assertEquals("https://edge.example/live/init_a.m4s", parsed.segments[0].initUrl)
        assertEquals(2L, parsed.segments[0].discontinuitySeq)
        assertEquals(101L, parsed.segments[1].sequence)
        assertEquals("https://edge.example/live/init_b.m4s", parsed.segments[1].initUrl)
        assertEquals(3L, parsed.segments[1].discontinuitySeq)
    }

    @Test
    fun `parseMedia detects MPEG-TS container when no map or m4s is present`() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:50
            #EXTINF:4.0,
            media_50.ts
            #EXTINF:4.0,
            media_51.ts
        """.trimIndent()
        val parsed = ChaturbateHls.parseMedia(playlist, "https://edge.example/live/playlist.m3u8")
        assertEquals("ts", parsed.containerExtension)
        assertFalse(parsed.ended)
        assertNull(parsed.segments[0].initUrl)
        assertEquals(listOf(50L, 51L), parsed.segments.map { it.sequence })
    }

    @Test
    fun `isLlHlsUrl detects LL-HLS paths and skips CMAF rewrite`() {
        val edgeLlHls = "https://edge1.live.mmcdn.com/v1/edge/streams/origin.someone.abc/llhls.m3u8?token=x"
        val directLlHls = "https://edge.example/live/llhls.m3u8"
        val standard = "https://edge1.live.mmcdn.com/live-hls/amlst:a/playlist.m3u8"

        assertTrue(ChaturbateHls.isLlHlsUrl(edgeLlHls))
        assertTrue(ChaturbateHls.isLlHlsUrl(directLlHls))
        assertFalse(ChaturbateHls.isLlHlsUrl(standard))

        assertNull(ChaturbateHls.cmafFallbackUrl(edgeLlHls))
        assertNull(ChaturbateHls.cmafFallbackUrl(directLlHls))
    }

    @Test
    fun `parseMaster and parseMedia reject protected HLS as non retryable`() {
        val drm = "METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
        val masterError = assertFailsWith<DriverError.PermanentUnit> {
            ChaturbateHls.parseMaster("#EXTM3U\n#EXT-X-SESSION-KEY:$drm\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvariant.m3u8")
        }
        assertTrue(masterError.message!!.contains("DRM-protected stream"))
        val mediaError = assertFailsWith<DriverError.PermanentUnit> {
            ChaturbateHls.parseMedia("#EXTM3U\n#EXT-X-KEY:$drm\n#EXTINF:2,\nsegment.m4s")
        }
        assertTrue(mediaError.message!!.contains("SAMPLE-AES"))
        val aesError = assertFailsWith<DriverError.PermanentUnit> {
            ChaturbateHls.parseMedia("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:2,\nsegment.ts")
        }
        assertTrue(aesError.message!!.contains("AES-128"))
    }

    @Test
    fun `parseMaster and parseMedia reject mixed protected keys and missing methods while plaintext NONE passes`() {
        val fairplay = "METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
        val identityNone = "METHOD=NONE,URI=\"https://none.example/key?token=TOP_SECRET\""
        val aes = "METHOD=AES-128,URI=\"https://key.example/k\""
        val rejected = listOf(
            "#EXTM3U\n#EXT-X-KEY:$fairplay\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\na.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-KEY:$fairplay\n#EXTINF:2,\na.m4s\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\nb.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-KEY:$aes\n#EXTINF:2,\na.ts\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\nb.ts" to "AES-128 encrypted HLS",
            "#EXTM3U\n#EXT-X-KEY:METHOD=FOO,URI=\"https://key.example/?token=TOP_SECRET\"\n#EXTINF:2,\na.ts" to "Unsupported HLS encryption",
            "#EXTM3U\n#EXT-X-KEY:URI=\"https://key.example/?token=TOP_SECRET\"\n#EXTINF:2,\na.ts" to "Unsupported HLS encryption",
            "#EXTM3U\n#EXT-X-KEY:METHOD=\"\",KEYFORMAT=\"com.widevine.alpha\",URI=\"x\"\n#EXTINF:2,\na.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-SESSION-KEY:$fairplay\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvariant.m3u8" to "DRM-protected stream"
        )
        for ((text, expected) in rejected) {
            val masterError = assertFailsWith<DriverError.PermanentUnit> { ChaturbateHls.parseMaster(text) }
            assertTrue(masterError.message!!.contains(expected), masterError.message)
            assertFalse(masterError.message!!.contains("TOP_SECRET"))
            val mediaError = assertFailsWith<DriverError.PermanentUnit> { ChaturbateHls.parseMedia(text) }
            assertTrue(mediaError.message!!.contains(expected), mediaError.message)
            assertFalse(mediaError.message!!.contains("TOP_SECRET"))
        }

        val plain = "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\na.ts"
        assertTrue(ChaturbateHls.parseMaster(plain).variants.isEmpty())
        assertEquals(1, ChaturbateHls.parseMedia(plain).segments.size)

        val clearedBeforeCoverage =
            "#EXTM3U\n#EXT-X-KEY:$aes\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\na.ts"
        assertTrue(ChaturbateHls.parseMaster(clearedBeforeCoverage).variants.isEmpty())
        assertEquals(1, ChaturbateHls.parseMedia(clearedBeforeCoverage).segments.size)
    }

    @Test
    fun `cmafFallbackUrl transforms legacy live paths to live-c-fhls`() {
        val legacy = "https://edge-hls.doppiocdn.com/live-hls/amlst:alice/playlist.m3u8"
        assertEquals(
            "https://edge-hls.doppiocdn.com/live-c-fhls/amlst:alice/playlist_sfm4s.m3u8",
            ChaturbateHls.cmafFallbackUrl(legacy)
        )
        assertEquals(
            "https://edge.example/live-c-fhls/amlst:alice/playlist_sfm4s.m3u8",
            ChaturbateHls.cmafFallbackUrl("https://edge.example/live-edge/amlst:alice/playlist.m3u8")
        )
        assertEquals(
            "https://edge.example/live-c-fhls/amlst:alice/playlist_sfm4s.m3u8",
            ChaturbateHls.cmafFallbackUrl("https://edge.example/live-fhls/amlst:alice/playlist.m3u8")
        )
        assertNull(ChaturbateHls.cmafFallbackUrl("https://edge.example/other/playlist_sfm4s.m3u8"))
    }

    @Test
    fun `positioning compares sequences and aligns successor gap and unknown`() {
        val ch = ChannelKey(CHATURBATE_PLATFORM_ID, "alice")
        val t1 = TimelineKey(EpisodeKey(ch, "public-1"), "720p:0")
        val t2 = TimelineKey(EpisodeKey(ch, "public-2"), "720p:0")
        fun unit(n: Int, t: TimelineKey = t1) = MediaUnit(ResourceRef("s$n"), MediaPosition(t, n.toString()))

        assertEquals(PositionOrder.BEFORE, ChaturbatePositioning.compare(MediaPosition(t1, "9"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.EQUAL, ChaturbatePositioning.compare(MediaPosition(t1, "10"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.AFTER, ChaturbatePositioning.compare(MediaPosition(t1, "11"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.INCOMPARABLE, ChaturbatePositioning.compare(MediaPosition(t1, "10"), MediaPosition(t2, "10")))

        assertEquals(
            Alignment.Successor(MediaPosition(t1, "10")),
            ChaturbatePositioning.align(MediaPosition(t1, "9"), MediaWindow(listOf(unit(9), unit(10))))
        )
        assertIs<Alignment.Gap>(
            ChaturbatePositioning.align(MediaPosition(t1, "9"), MediaWindow(listOf(unit(9), unit(11))))
        )
        assertEquals(
            Alignment.Unknown,
            ChaturbatePositioning.align(MediaPosition(t1, "10"), MediaWindow(listOf(unit(9), unit(10))))
        )
    }
}
