package github.rikacelery.v3.utils

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExportVerifyTest {
    @Test
    fun legacy_state_is_only_applied_to_the_original_platform(@TempDir directory: File) = runTest {
        val file = File(directory, "xhrec-predictions.json")
        file.writeText("""{"cdn":{"stats":{"a":{"globalEwma":-1.0,"probeDurationMs":-1.0},"b":{"probeDurationMs":50.0}}}}""")
        val xh = CdnSelector("xhamsterlive")
        val other = CdnSelector("other")
        PredictionStore(file.path, this, selectors = listOf(other, xh)).save()
        assertTrue(other.snapshot().isEmpty())
        assertEquals(50.0, xh.snapshot().single { it.host == "b" }.estimatedMs)
        assertTrue(xh.snapshot().none { it.estimatedMs == -1.0 })
    }
}
