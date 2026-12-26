package github.rikacelery.v3.platforms.hls

import github.rikacelery.v3.platform.DriverError
import org.junit.jupiter.api.Test
import kotlin.test.*

class HlsEncryptionGuardTest {
    private val aesIdentity = "#EXT-X-KEY:METHOD=AES-128,URI=\"https://key.example/k\""
    private val fairplay =
        "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
    private val fairplayFormat = "com.apple.streamingkeydelivery"

    private fun playlist(vararg lines: String) = (listOf("#EXTM3U") + lines).joinToString("\n")

    private fun rejected(text: String): DriverError.PermanentUnit =
        assertFailsWith<DriverError.PermanentUnit> { HlsEncryptionGuard.rejectIfEncrypted(text) }

    @Test
    fun `plain playlist and only NONE or unobserved protected keys are not encrypted`() {
        val plain = playlist("#EXTINF:2,", "a.ts")
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(plain))
        HlsEncryptionGuard.rejectIfEncrypted(plain)

        val noneOnly = playlist("#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "a.ts")
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(noneOnly))
        HlsEncryptionGuard.rejectIfEncrypted(noneOnly)

        // NONE clears its group before any media/MAP saw the AES key: no evidence exists.
        val clearedBeforeCoverage = playlist(aesIdentity, "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "b.ts")
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(clearedBeforeCoverage))
        HlsEncryptionGuard.rejectIfEncrypted(clearedBeforeCoverage)

        val clearedDefaultGroup = playlist(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "b.ts"
        )
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(clearedDefaultGroup))

        // A protected key announced after the last segment/MAP was never observed covering anything.
        val trailingProtected = playlist("#EXTINF:2,", "a.ts", fairplay)
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(trailingProtected))
        HlsEncryptionGuard.rejectIfEncrypted(trailingProtected)

        // NONE only clears the group named by its own KEYFORMAT.
        val fairplayClearedSameGroup = playlist(
            fairplay,
            "#EXT-X-KEY:METHOD=NONE,KEYFORMAT=\"$fairplayFormat\"",
            "#EXTINF:2,",
            "a.m4s"
        )
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(fairplayClearedSameGroup))
        HlsEncryptionGuard.rejectIfEncrypted(fairplayClearedSameGroup)
    }

    @Test
    fun `AES128 evidence survives later NONE and plaintext segments`() {
        val mixed = playlist(aesIdentity, "#EXTINF:2,", "a.ts", "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "b.ts")
        assertIs<HlsEncryption.Aes128>(HlsEncryptionGuard.inspectPlaylist(mixed))
        val error = rejected(mixed)
        assertTrue(error.message!!.contains(HlsEncryptionGuard.AES128_MESSAGE))
        assertTrue(error.message!!.contains("METHOD=AES-128"))
        assertFalse(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))

        val defaultGroupMixed = playlist(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXTINF:2,", "a.ts", "#EXT-X-KEY:METHOD=NONE",
            "#EXTINF:2,", "b.ts"
        )
        assertIs<HlsEncryption.Aes128>(HlsEncryptionGuard.inspectPlaylist(defaultGroupMixed))

        val noneThenAes = playlist("#EXT-X-KEY:METHOD=NONE", aesIdentity, "#EXTINF:2,", "a.ts")
        assertIs<HlsEncryption.Aes128>(HlsEncryptionGuard.inspectPlaylist(noneThenAes))
    }

    @Test
    fun `DRM evidence survives identity NONE and takes precedence over AES regardless of order`() {
        val fairplayThenIdentityNone = playlist(fairplay, "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "a.m4s")
        val fairplayThenAes = playlist(fairplay, aesIdentity, "#EXTINF:2,", "a.m4s")
        val fairplayThenAesThenIdentityNone = playlist(
            fairplay, aesIdentity, "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "a.m4s"
        )
        val evidenceThenIdentityNone = playlist(
            fairplay, "#EXTINF:2,", "a.m4s", "#EXT-X-KEY:METHOD=NONE", "#EXTINF:2,", "b.m4s"
        )
        val aesThenDrm = playlist(aesIdentity, fairplay, "#EXTINF:2,", "a.m4s")
        val aesThenDrmWithNones = playlist(
            aesIdentity, fairplay, "#EXT-X-KEY:METHOD=NONE", fairplay, "#EXTINF:2,", "a.m4s"
        )
        for (text in listOf(
            fairplayThenIdentityNone,
            fairplayThenAes,
            fairplayThenAesThenIdentityNone,
            evidenceThenIdentityNone,
            aesThenDrm,
            aesThenDrmWithNones,
        )) {
            val inspected = HlsEncryptionGuard.inspectPlaylist(text)
            assertIs<HlsEncryption.Drm>(inspected, text)
            val error = rejected(text)
            assertTrue(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE), text)
            assertFalse(error.message!!.contains(HlsEncryptionGuard.AES128_MESSAGE), text)
        }
        val drm = assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(fairplayThenAes))
        assertTrue(drm.detail.contains("SAMPLE-AES"))
        assertFalse(drm.detail.contains(HlsEncryptionGuard.DRM_MESSAGE))
        assertTrue(drm.detail.contains("streamingkeydelivery"))
    }

    @Test
    fun `MAP coverage SESSION-KEY declarations and DISCONTINUITY follow the evidence model`() {
        assertIs<HlsEncryption.Aes128>(
            HlsEncryptionGuard.inspectPlaylist(playlist(aesIdentity, "#EXT-X-MAP:URI=\"init.mp4\""))
        )
        assertIs<HlsEncryption.Drm>(
            HlsEncryptionGuard.inspectPlaylist(playlist(fairplay, "#EXT-X-MAP:URI=\"init.mp4\""))
        )
        assertIs<HlsEncryption.Unsupported>(
            HlsEncryptionGuard.inspectPlaylist(playlist("#EXT-X-KEY:METHOD=FOO", "#EXT-X-MAP:URI=\"init.mp4\""))
        )

        val sessionDrm = playlist(
            "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"$fairplayFormat\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000",
            "variant.m3u8"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(sessionDrm))
        assertTrue(rejected(sessionDrm).message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))

        // A declaration is evidence by itself and does not install an active media key.
        val sessionDrmThenPlainSegment = playlist(
            "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"$fairplayFormat\"",
            "#EXTINF:2,",
            "plain.m4s"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(sessionDrmThenPlainSegment))

        val sessionAes = playlist(
            "#EXT-X-SESSION-KEY:METHOD=AES-128,URI=\"key\"", "#EXT-X-MAP:URI=\"init.mp4\""
        )
        assertIs<HlsEncryption.Aes128>(HlsEncryptionGuard.inspectPlaylist(sessionAes))

        val sessionNone = playlist(
            "#EXT-X-SESSION-KEY:METHOD=NONE", "#EXT-X-STREAM-INF:BANDWIDTH=1000", "variant.m3u8"
        )
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(sessionNone))

        val discontinuityBetweenKeyAndMedia = playlist(
            fairplay, "#EXT-X-MAP:URI=\"init.mp4\"", "#EXT-X-DISCONTINUITY", "#EXTINF:2,", "a.m4s"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(discontinuityBetweenKeyAndMedia))

        val discontinuityDoesNotEraseEvidence = playlist(
            fairplay, "#EXTINF:2,", "a.m4s", "#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=NONE",
            "#EXTINF:2,", "b.m4s"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(discontinuityDoesNotEraseEvidence))
    }

    @Test
    fun `unknown missing and empty methods fail closed while only literal NONE is plaintext`() {
        val unknown = playlist(
            "#EXT-X-KEY:METHOD=FOO,URI=\"https://secret.example/key?token=SECRET\"", "#EXTINF:2,", "a.ts"
        )
        val unknownClass = assertIs<HlsEncryption.Unsupported>(HlsEncryptionGuard.inspectPlaylist(unknown))
        assertTrue(unknownClass.detail.contains("METHOD=FOO"))
        val unknownError = rejected(unknown)
        assertTrue(unknownError.message!!.startsWith(HlsEncryptionGuard.UNSUPPORTED_MESSAGE))
        assertFalse(unknownError.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))
        assertFalse(unknownError.message!!.contains(HlsEncryptionGuard.AES128_MESSAGE))
        assertFalse(unknownError.message!!.contains("SECRET"))

        val missingMethod = playlist("#EXT-X-KEY:URI=\"x\"", "#EXTINF:2,", "a.ts")
        val missingClass = assertIs<HlsEncryption.Unsupported>(HlsEncryptionGuard.inspectPlaylist(missingMethod))
        assertTrue(missingClass.detail.contains("METHOD=<missing>"))
        assertTrue(rejected(missingMethod).message!!.contains(HlsEncryptionGuard.UNSUPPORTED_MESSAGE))

        val emptyMethod = playlist("#EXT-X-KEY:METHOD=\"\",URI=\"x\"", "#EXTINF:2,", "a.ts")
        val emptyClass = assertIs<HlsEncryption.Unsupported>(HlsEncryptionGuard.inspectPlaylist(emptyMethod))
        assertTrue(emptyClass.detail.contains("METHOD=<empty>"))
        assertTrue(rejected(emptyMethod).message!!.contains(HlsEncryptionGuard.UNSUPPORTED_MESSAGE))

        assertIs<HlsEncryption.Unsupported>(
            HlsEncryptionGuard.inspectPlaylist(playlist("#EXT-X-SESSION-KEY:URI=\"x\""))
        )
        assertIs<HlsEncryption.Unsupported>(
            HlsEncryptionGuard.inspectPlaylist(playlist("#EXT-X-SESSION-KEY:METHOD=FOO", "#EXTINF:2,", "a.ts"))
        )

        val missingWithWidevine = playlist(
            "#EXT-X-KEY:URI=\"https://secret.example/key?token=SECRET\",KEYFORMAT=\"com.widevine.alpha\"",
            "#EXTINF:2,",
            "a.m4s"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(missingWithWidevine))
        assertTrue(rejected(missingWithWidevine).message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))

        val emptyWithSkd = playlist(
            "#EXT-X-KEY:METHOD=\"\",URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"",
            "#EXTINF:2,",
            "a.m4s"
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(emptyWithSkd))

        val sessionMissingWithWidevine = playlist(
            "#EXT-X-SESSION-KEY:KEYFORMAT=\"com.widevine.alpha\""
        )
        assertIs<HlsEncryption.Drm>(HlsEncryptionGuard.inspectPlaylist(sessionMissingWithWidevine))
        assertTrue(rejected(sessionMissingWithWidevine).message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))

        val literalNoneWithDrmFormat = playlist(
            "#EXT-X-KEY:METHOD=NONE,KEYFORMAT=\"com.widevine.alpha\"", "#EXTINF:2,", "a.m4s"
        )
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist(literalNoneWithDrmFormat))
        HlsEncryptionGuard.rejectIfEncrypted(literalNoneWithDrmFormat)
    }

    @Test
    fun `AES128 is classified separately and rejected as unsupported`() {
        val encryption = HlsEncryptionGuard.inspectPlaylist(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://key.example/k\"\n#EXTINF:2,\na.ts"
        )
        assertIs<HlsEncryption.Aes128>(encryption)
        assertTrue(encryption.detail.contains("AES-128"))
        val error = rejected("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://key.example/k\"\n#EXTINF:2,\na.ts")
        assertTrue(error.message!!.contains(HlsEncryptionGuard.AES128_MESSAGE))
        assertFalse(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))
    }

    @Test
    fun `DRM methods key formats and skd URIs are recognized`() {
        val lines = listOf(
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"",
            "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\",KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"",
            "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.microsoft.playready\",URI=\"x\"",
            "#EXT-X-KEY:METHOD=ISO-23001-7,URI=\"x\"",
            "#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"com.widevine.alpha\",URI=\"x\"",
            "#EXT-X-KEY:METHOD=CENC,URI=\"x\"",
            "#EXT-X-KEY:METHOD=CBCS,URI=\"x\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"skd://key\""
        )
        for (tag in lines) {
            val encryption = HlsEncryptionGuard.inspectPlaylist("#EXTM3U\n$tag\n#EXTINF:2,\na.m4s\n")
            assertIs<HlsEncryption.Drm>(encryption, tag)
            assertTrue(encryption.detail.contains("METHOD="), tag)
            val error = rejected("#EXTM3U\n$tag\n#EXTINF:2,\na.m4s\n")
            assertTrue(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE), tag)
        }
    }

    @Test
    fun `diagnostics name only safe method and keyformat and never leak URI secrets`() {
        val secret = "https://key.example/path?token=TOP_SECRET&sig=SIGNATURE#FRAGMENT"
        val samples = listOf(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"$secret\"",
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"$secret\",KEYFORMAT=\"$fairplayFormat\"",
            "#EXT-X-KEY:METHOD=FOO,URI=\"$secret\"",
            "#EXT-X-KEY:URI=\"$secret\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"$secret\",KEYFORMAT=\"com.widevine.alpha?token=TOP_SECRET\"",
            "#EXT-X-SESSION-KEY:METHOD=AES-128,URI=\"$secret\""
        )
        for (tag in samples) {
            val text = playlist(tag, "#EXTINF:2,", "a.m4s")
            val inspected = HlsEncryptionGuard.inspectPlaylist(text)
            assertNotSame(HlsEncryption.None, inspected)
            val detail = when (inspected) {
                is HlsEncryption.Drm -> inspected.detail
                is HlsEncryption.Aes128 -> inspected.detail
                is HlsEncryption.Unsupported -> inspected.detail
                HlsEncryption.None -> error("unreachable")
            }
            assertTrue(detail.contains("METHOD="), tag)
            assertFalse(detail.contains("TOP_SECRET"), tag)
            assertFalse(detail.contains("SIGNATURE"), tag)
            assertFalse(detail.contains("FRAGMENT"), tag)
            assertFalse(detail.contains("https://"), tag)
            assertFalse(detail.contains("&sig="), tag)
            val message = rejected(text).message!!
            assertFalse(message.contains("TOP_SECRET"), message)
            assertFalse(message.contains("SIGNATURE"), message)
            assertFalse(message.contains("https://"), message)
        }
        val widevine = HlsEncryptionGuard.inspectPlaylist(playlist(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"$secret\",KEYFORMAT=\"com.widevine.alpha?token=TOP_SECRET\"",
            "#EXTINF:2,",
            "a.m4s"
        ))
        assertTrue((widevine as HlsEncryption.Drm).detail.contains("com.widevine.alpha"))
    }

    @Test
    fun `fMP4 init checks stsd for encv and enca sample entries`() {
        assertNull(HlsEncryptionGuard.encryptedInitReason(fmp4InitSegment("avc1", "mp4a")))
        assertNull(HlsEncryptionGuard.encryptedInitReason("not an mp4".encodeToByteArray()))
        assertNull(HlsEncryptionGuard.encryptedInitReason(ByteArray(0)))

        val videoReason = HlsEncryptionGuard.encryptedInitReason(fmp4InitSegment("encv", "mp4a"))
        assertNotNull(videoReason)
        assertTrue(videoReason.contains("encv"))
        val audioReason = HlsEncryptionGuard.encryptedInitReason(fmp4InitSegment("avc1", "enca"))
        assertNotNull(audioReason)
        assertTrue(audioReason.contains("enca"))

        val error = assertFailsWith<DriverError.PermanentUnit> {
            HlsEncryptionGuard.rejectIfEncryptedInitSegment(fmp4InitSegment("encv", "mp4a"))
        }
        assertTrue(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))
        HlsEncryptionGuard.rejectIfEncryptedInitSegment(fmp4InitSegment("avc1", "mp4a"))
    }

    @Test
    fun `initRejectionReason returns a safe DRM message only for protected sample entries`() {
        assertNull(HlsEncryptionGuard.initRejectionReason(fmp4InitSegment("avc1", "mp4a")))
        assertNull(HlsEncryptionGuard.initRejectionReason("not an mp4".encodeToByteArray()))
        assertNull(HlsEncryptionGuard.initRejectionReason(ByteArray(0)))
        assertNull(HlsEncryptionGuard.initRejectionReason(fmp4InitSegment("encv", "mp4a").copyOf(10)))
        assertNull(HlsEncryptionGuard.initRejectionReason(byteArrayOf(0x7f, 0, 0, 0, 0, 0, 0, 0)))
        assertNull(HlsEncryptionGuard.initRejectionReason(ByteArray(16).also { it[3] = 1 }))

        for (entry in listOf("encv", "enca")) {
            val encrypted = fmp4InitSegment(entry, "mp4a")
            val reason = assertNotNull(HlsEncryptionGuard.initRejectionReason(encrypted))
            assertTrue(reason.contains(HlsEncryptionGuard.DRM_MESSAGE), reason)
            assertTrue(reason.contains(entry), reason)
            val error = assertFailsWith<DriverError.PermanentUnit> {
                HlsEncryptionGuard.rejectIfEncryptedInitSegment(encrypted)
            }
            assertEquals(reason, error.message)
        }
        val audioOnly = fmp4InitSegment("avc1", "enca")
        assertNotNull(HlsEncryptionGuard.initRejectionReason(audioOnly)?.takeIf { it.contains("enca") })
    }
}

/** Minimal ISO-BMFF init fixture: ftyp + moov/trak/mdia/minf/stbl/stsd. */
internal fun fmp4InitSegment(vararg sampleEntryTypes: String): ByteArray {
    var entries = ByteArray(0)
    for (type in sampleEntryTypes) entries += mp4Box(type, ByteArray(8))
    val stsd = mp4Box("stsd", ByteArray(4) + uint32(sampleEntryTypes.size) + entries)
    val moov = mp4Box(
        "moov",
        mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd))))
    )
    return mp4Box("ftyp", "isom".toByteArray() + uint32(0) + "isom".toByteArray()) + moov
}

private fun uint32(value: Int): ByteArray = byteArrayOf(
    (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
)

private fun mp4Box(type: String, payload: ByteArray): ByteArray {
    require(type.length == 4)
    return uint32(8 + payload.size) + type.toByteArray(Charsets.ISO_8859_1) + payload
}
