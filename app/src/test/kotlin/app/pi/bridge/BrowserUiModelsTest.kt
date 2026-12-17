package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUiModelsTest {

    @Test
    fun normalizeUserBrowserInput_handlesSchemesDomainsLocalAndSearch() {
        assertEquals("", normalizeUserBrowserInput("   "))
        assertEquals("https://github.com/heikeyangle-code", normalizeUserBrowserInput("https://github.com/heikeyangle-code"))
        assertEquals("http://example.com/a?b=1", normalizeUserBrowserInput("http://example.com/a?b=1"))
        assertEquals("about:blank", normalizeUserBrowserInput("about:blank"))
        assertEquals("https://github.com", normalizeUserBrowserInput("github.com"))
        assertEquals("https://docs.pi.dev/guide/extensions", normalizeUserBrowserInput("docs.pi.dev/guide/extensions"))
        assertEquals("http://localhost:3000", normalizeUserBrowserInput("localhost:3000"))
        assertEquals("http://127.0.0.1:8080/health", normalizeUserBrowserInput("127.0.0.1:8080/health"))
        assertEquals("http://192.168.1.10", normalizeUserBrowserInput("192.168.1.10"))
        assertEquals(
            "https://www.bing.com/search?q=pi+android+browser",
            normalizeUserBrowserInput("pi android browser"),
        )
        assertEquals(
            "https://www.bing.com/search?q=weather",
            normalizeUserBrowserInput("weather"),
        )
    }

    @Test
    fun extractBrowserDisplayHost_formatsHostsCleanly() {
        assertEquals("", extractBrowserDisplayHost(null))
        assertEquals("", extractBrowserDisplayHost(""))
        assertEquals("", extractBrowserDisplayHost("about:blank"))
        assertEquals("github.com", extractBrowserDisplayHost("https://www.github.com/org/repo"))
        assertEquals("docs.pi.dev", extractBrowserDisplayHost("https://docs.pi.dev/index.html"))
        assertEquals(
            "local",
            extractBrowserDisplayHost("https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}/local/demo.html"),
        )
    }

    @Test
    fun browserUiState_resolvesActiveTabAndBlankTab() {
        val empty = BrowserUiState()
        assertFalse(empty.hasActiveSessions)
        assertNull(empty.activeTab)

        val t1 = BrowserTabSummary(id = "br_1", url = "https://a.com", title = "A")
        val t2 = BrowserTabSummary(id = "br_2", url = "https://b.com", title = "B")
        val withTabs = BrowserUiState(
            sessions = listOf(t1, t2),
            activeSessionId = "br_1",
            blankTabActive = false,
        )
        assertTrue(withTabs.hasActiveSessions)
        assertEquals("br_1", withTabs.activeTab?.id)

        val fallback = withTabs.copy(activeSessionId = "missing")
        assertEquals("br_2", fallback.activeTab?.id)

        val blank = withTabs.copy(blankTabActive = true)
        assertNull(blank.activeTab)
    }
}
