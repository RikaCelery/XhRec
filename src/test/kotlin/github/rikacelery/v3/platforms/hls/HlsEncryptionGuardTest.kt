package github.rikacelery.v3.platforms.hls

import github.rikacelery.v3.platform.DriverError
import org.junit.jupiter.api.Test
import kotlin.test.*

class HlsEncryptionGuardTest {
    @Test
    fun `plain playlist and trailing METHOD NONE are not encrypted`() {
        assertSame(HlsEncryption.None, HlsEncryptionGuard.inspectPlaylist("#EXTM3U\n#EXTINF:2,\na.ts\n"))
        assertSame(
            HlsEncryption.None,
            HlsEncryptionGuard.inspectPlaylist(
                "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:1,\na.ts\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nb.ts"
            )
        )
        HlsEncryptionGuard.rejectIfEncrypted("#EXTM3U\n#EXTINF:2,\na.ts")
    }

    @Test
    fun `AES128 is classified separately and rejected as unsupported`() {
        val encryption = HlsEncryptionGuard.inspectPlaylist(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://key.example/k\"\n#EXTINF:2,\na.ts"
        )
        assertIs<HlsEncryption.Aes128>(encryption)
        assertTrue(encryption.detail.contains("AES-128"))
        val error = assertFailsWith<DriverError.PermanentUnit> {
            HlsEncryptionGuard.rejectIfEncrypted("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://key.example/k\"")
        }
        assertTrue(error.message!!.contains("AES-128"))
        assertFalse(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE))
    }

    @Test
    fun `DRM methods key formats and skd URIs are recognized`() {
        val lines = listOf(
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\",KEYFORMATVERSIONS=\"1\"",
            "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\",KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"",
            "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.microsoft.playready\",URI=\"x\"",
            "#EXT-X-KEY:METHOD=ISO-23001-7,URI=\"x\"",
            "#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"com.widevine.alpha\",URI=\"x\""
        )
        for (tag in lines) {
            val encryption = HlsEncryptionGuard.inspectPlaylist("#EXTM3U\n$tag\n#EXTINF:2,\na.m4s\n")
            assertIs<HlsEncryption.Drm>(encryption, tag)
            assertTrue(encryption.detail.contains("METHOD="), tag)
            val error = assertFailsWith<DriverError.PermanentUnit> {
                HlsEncryptionGuard.rejectIfEncrypted("#EXTM3U\n$tag")
            }
            assertTrue(error.message!!.contains(HlsEncryptionGuard.DRM_MESSAGE), tag)
        }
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
