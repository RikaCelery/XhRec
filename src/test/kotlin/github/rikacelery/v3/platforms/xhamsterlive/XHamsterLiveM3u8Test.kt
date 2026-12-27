package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class XHamsterLiveM3u8Test {
    private val key = XHamsterLiveConfig.DEFAULT_DECRYPT_KEY

    @Test
    fun `mouflon decrypter round-trips plain text and utf8`() {
        for (plain in listOf("abc123XYZ", "QdsH2dA1G46tXepO", "short", "longer-token-0123456789-abcdef")) {
            val encoded = MouflonDecrypter.encode(plain, key)
            assertEquals(plain, MouflonDecrypter.decode(encoded, key))
        }
    }

    @Test
    fun `mouflon decrypter accepts an unpadded reversed token from the live service`() {
        // The live service emits 22-char reversed tokens (16-byte plaintext encoded without '=').
        // Encoding plaintext then stripping the two '=' yields exactly that 22-char shape.
        for (plain in listOf("QdsH2dA1G46tXepO", "iRAiezcS7w4MfUvZ")) {
            val unpaddedEncoded = MouflonDecrypter.encode(plain, key).trimEnd('=')
            assertEquals(22, unpaddedEncoded.length)
            assertEquals(plain, MouflonDecrypter.decode(unpaddedEncoded, key))
        }
        val plain = "QdsH2dA1G46tXepO"
        val token = MouflonDecrypter.encode(plain, key).trimEnd('=').reversed()
        val playlist = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-MOUFLON:URI:https://cdn.example/hls/42/seg_101_${token}_1779960801.mp4
        """.trimIndent()
        val parsed = XHamsterLiveM3u8.parseMedia(playlist, key)
        assertEquals(
            listOf("https://cdn.example/hls/42/seg_101_${plain}_1779960801.mp4"),
            parsed.segments.map { it.url }
        )
    }

    @Test
    fun `parseMaster extracts psch keys and selectVariant respects quality rules`() {
        val masterText = """
            #EXTM3U
            #EXT-X-MOUFLON:PSCH:v2:${XHamsterLiveConfig.DEFAULT_PKEY}
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480,FRAME-RATE=30.000
            https://cdn.example/480p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,FRAME-RATE=60.000
            https://cdn.example/1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,FRAME-RATE=30.000
            https://cdn.example/720p.m3u8
        """.trimIndent()
        val master = XHamsterLiveM3u8.parseMaster(masterText)
        assertEquals(listOf("v2:${XHamsterLiveConfig.DEFAULT_PKEY}"), master.pschKeys)
        assertEquals(3, master.variants.size)
        assertEquals("1080p60", XHamsterLiveM3u8.selectVariant(master, "highest")?.name)
        assertEquals("720p", XHamsterLiveM3u8.selectVariant(master, "720p")?.name)
        assertEquals("480p", XHamsterLiveM3u8.selectVariant(master, "540p")?.name)
        assertEquals("1080p60", XHamsterLiveM3u8.selectVariant(master, "1080p59")?.name)
    }

    @Test
    fun `selectVariant resolves 360p 540p and 960p presets exactly`() {
        val masterText = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360,FRAME-RATE=30.000
            https://cdn.example/360p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1100000,RESOLUTION=960x540,FRAME-RATE=30.000
            https://cdn.example/540p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x960,FRAME-RATE=30.000
            https://cdn.example/960p.m3u8
        """.trimIndent()
        val master = XHamsterLiveM3u8.parseMaster(masterText)
        assertEquals("360p", XHamsterLiveM3u8.selectVariant(master, "360p")?.name)
        assertEquals("540p", XHamsterLiveM3u8.selectVariant(master, "540p")?.name)
        assertEquals("960p", XHamsterLiveM3u8.selectVariant(master, "960p")?.name)
        assertEquals("https://cdn.example/540p.m3u8", XHamsterLiveM3u8.selectVariant(master, "540p")?.url)
    }

    @Test
    fun `parseMedia decrypts mouflon uris resolves relative paths and reads endlist`() {
        val plain1 = "QdsH2dA1G46tXepO"
        val enc1 = MouflonDecrypter.encode(plain1, key).reversed()
        val plain2 = "iRAiezcS7w4MfUvZ"
        val enc2 = MouflonDecrypter.encode(plain2, key).reversed()
        val playlist = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-MOUFLON:URI:seg_101_${enc1}_1779960801.mp4
            seg_101_placeholder_1779960801.mp4
            #EXT-X-MOUFLON:URI:seg_102_${enc2}_1779960802_part0.mp4
            seg_102_placeholder_1779960802_part0.mp4
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = XHamsterLiveM3u8.parseMedia(playlist, key, "https://cdn.example/hls/42/720p.m3u8")
        assertEquals("https://cdn.example/hls/42/init.mp4", parsed.initUrl)
        assertTrue(parsed.ended)
        assertEquals(
            listOf(
                ParsedSegment("https://cdn.example/hls/42/seg_101_${plain1}_1779960801.mp4", 101L),
                ParsedSegment("https://cdn.example/hls/42/seg_102_${plain2}_1779960802_part0.mp4", 102L)
            ),
            parsed.segments
        )
    }

    @Test
    fun `parseMedia falls back to plain segment uris when mouflon tags absent`() {
        val playlist = """
            #EXTM3U
            #EXT-X-MAP:URI="https://cdn.example/init.mp4"
            https://cdn.example/42_200_QdsH2dA1G46tXepO_1779960890.mp4
        """.trimIndent()
        val parsed = XHamsterLiveM3u8.parseMedia(playlist, key)
        assertFalse(parsed.ended)
        assertEquals("https://cdn.example/init.mp4", parsed.initUrl)
        assertEquals(listOf(200L), parsed.segments.map { it.id })
    }

    @Test
    fun `parseMaster and parseMedia reject DRM before parsing segments`() {
        val drm = "METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
        val masterError = assertFailsWith<DriverError.PermanentUnit> {
            XHamsterLiveM3u8.parseMaster("#EXTM3U\n#EXT-X-SESSION-KEY:$drm\n#EXT-X-STREAM-INF:BANDWIDTH=1000\n720p.m3u8")
        }
        assertTrue(masterError.message!!.contains("DRM-protected stream"))
        val mediaError = assertFailsWith<DriverError.PermanentUnit> {
            XHamsterLiveM3u8.parseMedia("#EXTM3U\n#EXT-X-KEY:$drm\n#EXT-X-MAP:URI=\"init.mp4\"\nsegment.mp4", key)
        }
        assertTrue(mediaError.message!!.contains("SAMPLE-AES"))
    }

    @Test
    fun `parseMaster and parseMedia reject mixed protected keys and missing methods while plaintext NONE passes`() {
        val fairplay = "METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
        val identityNone = "METHOD=NONE,URI=\"https://none.example/key?token=TOP_SECRET\""
        val aes = "METHOD=AES-128,URI=\"https://key.example/k\""
        val map = "#EXT-X-MAP:URI=\"init.mp4\""
        val rejected = listOf(
            "#EXTM3U\n#EXT-X-KEY:$fairplay\n#EXT-X-KEY:$identityNone\n$map\n#EXTINF:2,\na.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-KEY:$fairplay\n$map\n#EXTINF:2,\na.m4s\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\nb.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-KEY:$aes\n$map\n#EXTINF:2,\na.m4s\n#EXT-X-KEY:$identityNone\n#EXTINF:2,\nb.m4s" to "AES-128 encrypted HLS",
            "#EXTM3U\n#EXT-X-KEY:METHOD=FOO,URI=\"https://key.example/?token=TOP_SECRET\"\n$map\n#EXTINF:2,\na.m4s" to "Unsupported HLS encryption",
            "#EXTM3U\n#EXT-X-KEY:URI=\"https://key.example/?token=TOP_SECRET\"\n$map\n#EXTINF:2,\na.m4s" to "Unsupported HLS encryption",
            "#EXTM3U\n#EXT-X-KEY:METHOD=\"\",KEYFORMAT=\"com.widevine.alpha\",URI=\"x\"\n$map\n#EXTINF:2,\na.m4s" to "DRM-protected stream",
            "#EXTM3U\n#EXT-X-SESSION-KEY:$fairplay\n$map\n#EXTINF:2,\na.m4s" to "DRM-protected stream"
        )
        for ((text, expected) in rejected) {
            val masterError = assertFailsWith<DriverError.PermanentUnit> { XHamsterLiveM3u8.parseMaster(text) }
            assertTrue(masterError.message!!.contains(expected), masterError.message)
            assertFalse(masterError.message!!.contains("TOP_SECRET"))
            val mediaError = assertFailsWith<DriverError.PermanentUnit> { XHamsterLiveM3u8.parseMedia(text, key) }
            assertTrue(mediaError.message!!.contains(expected), mediaError.message)
            assertFalse(mediaError.message!!.contains("TOP_SECRET"))
        }

        val plain = "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n$map\n#EXTINF:2,\na.m4s"
        assertTrue(XHamsterLiveM3u8.parseMaster(plain).variants.isEmpty())
        val plainParsed = XHamsterLiveM3u8.parseMedia(plain, key)
        assertEquals("init.mp4", plainParsed.initUrl)
        assertEquals(1, plainParsed.segments.size)

        val clearedBeforeCoverage = "#EXTM3U\n#EXT-X-KEY:$aes\n#EXT-X-KEY:$identityNone\n$map\n#EXTINF:2,\na.m4s"
        assertTrue(XHamsterLiveM3u8.parseMaster(clearedBeforeCoverage).variants.isEmpty())
        assertEquals(1, XHamsterLiveM3u8.parseMedia(clearedBeforeCoverage, key).segments.size)
    }

    @Test
    fun `positioning compares numeric ids and aligns successor gap and unknown`() {
        val channel = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
        val t1 = TimelineKey(EpisodeKey(channel, "public-1"), "720p")
        val t2 = TimelineKey(EpisodeKey(channel, "public-2"), "720p")
        fun unit(n: Int, t: TimelineKey = t1) = MediaUnit(ResourceRef("u$n"), MediaPosition(t, n.toString()))

        assertEquals(PositionOrder.BEFORE, XHamsterLivePositioning.compare(MediaPosition(t1, "9"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.EQUAL, XHamsterLivePositioning.compare(MediaPosition(t1, "10"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.AFTER, XHamsterLivePositioning.compare(MediaPosition(t1, "11"), MediaPosition(t1, "10")))
        assertEquals(PositionOrder.INCOMPARABLE, XHamsterLivePositioning.compare(MediaPosition(t1, "10"), MediaPosition(t2, "10")))

        assertEquals(
            Alignment.Successor(MediaPosition(t1, "10")),
            XHamsterLivePositioning.align(MediaPosition(t1, "9"), MediaWindow(listOf(unit(9), unit(10))))
        )
        assertIs<Alignment.Gap>(
            XHamsterLivePositioning.align(MediaPosition(t1, "9"), MediaWindow(listOf(unit(9), unit(11))))
        )
        assertEquals(
            Alignment.Unknown,
            XHamsterLivePositioning.align(MediaPosition(t1, "10"), MediaWindow(listOf(unit(9), unit(10))))
        )
    }
}
