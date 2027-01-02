package github.rikacelery.v3.components

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebUiThemeRegressionTest {
    private val html = requireNotNull(javaClass.classLoader.getResource("vue.html")).readText()

    @Test
    fun `dark filter bar uses a solid surface covered by the manual dark theme`() {
        assertFalse(
            "bg-slate-50/60 dark:bg-slate-800/40" in html,
            "the manual html.dark overrides do not cover these translucent classes"
        )
        assertTrue("border-b border-slate-200 flex flex-wrap items-center gap-2 text-xs bg-slate-50" in html)
        assertTrue("html.dark .bg-slate-50 { background: #1e293b; }" in html)
    }

    @Test
    fun `header action toolbar can shrink and wrap instead of overflowing`() {
        assertTrue("bg-white rounded-xl shadow-sm border border-slate-200 p-5 flex flex-col md:flex-row justify-between items-center gap-4 min-w-0" in html)
        assertTrue("flex flex-wrap items-center justify-center md:justify-end gap-2 bg-slate-50 p-2 rounded-lg border border-slate-200 w-full md:w-auto md:flex-1 md:min-w-0 max-w-full" in html)
    }
}
