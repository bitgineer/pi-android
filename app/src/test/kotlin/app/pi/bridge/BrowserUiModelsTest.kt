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

    @Test
    fun browserUserAgentAndViewModeUrlNormalization_workCleanly() {
        val stockWebViewUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"

        val mobileUa = buildMobileBrowserUserAgent(stockWebViewUa)!!
        assertFalse(mobileUa.contains("; wv"))
        assertFalse(mobileUa.contains("Version/4.0"))
        assertTrue(mobileUa.contains("Chrome/131.0.6778.135 Mobile Safari/537.36"))

        val desktopUa = buildDesktopBrowserUserAgent(stockWebViewUa)
        assertTrue(desktopUa.contains("X11; Linux x86_64"))
        assertTrue(desktopUa.contains("Chrome/131.0.6778.135"))
        assertFalse(desktopUa.contains("Mobile"))

        assertEquals(mobileUa, resolveBrowserUserAgent("mobile", stockWebViewUa))
        assertEquals(desktopUa, resolveBrowserUserAgent("desktop", stockWebViewUa))
        assertNull(resolveBrowserUserAgent("default", stockWebViewUa))

        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = true),
        )
        assertEquals(
            "https://zh.wikipedia.org/wiki/Android",
            normalizeBrowserUrlForViewMode("https://zh.m.wikipedia.org/wiki/Android", toDesktop = true),
        )
        assertEquals(
            "https://m.bilibili.com/video/BV1xx411c7mD",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD", toDesktop = false),
        )
        assertEquals(
            "https://m.unknown-custom.example/path",
            normalizeBrowserUrlForViewMode("https://m.unknown-custom.example/path", toDesktop = true),
        )
    }

    @Test
    fun browserDisplayModeFromId_handlesExplicitAndLegacyValues() {
        assertEquals(BrowserDisplayMode.Auto, BrowserDisplayMode.fromId("auto"))
        assertEquals(BrowserDisplayMode.AlwaysShow, BrowserDisplayMode.fromId("always_show"))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("background"))
        assertEquals(BrowserDisplayMode.AlwaysShow, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = true))
        assertEquals(BrowserDisplayMode.Auto, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = false))
        assertEquals(BrowserDisplayMode.Auto, BrowserDisplayMode.fromId("unknown_value", legacyDefaultHeaded = false))
    }

    @Test
    fun shouldAutoOpenBrowserOverlay_enforcesChatForegroundAndDisplayModes() {
        // Never auto-open when user is outside Chat screen (Settings / Workbench / Terminal / Sessions)
        for (mode in BrowserDisplayMode.values()) {
            assertFalse(shouldAutoOpenBrowserOverlay(mode, requestedHeaded = true, isUserRequest = true, isChatForeground = false))
            assertFalse(shouldAutoOpenBrowserOverlay(mode, requestedHeaded = true, isUserRequest = false, isChatForeground = false))
            assertFalse(shouldAutoOpenBrowserOverlay(mode, requestedHeaded = false, isUserRequest = true, isChatForeground = false))
        }

        // Background mode never auto-opens even on Chat
        assertFalse(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Background, requestedHeaded = true, isUserRequest = true, isChatForeground = true))
        assertFalse(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Background, requestedHeaded = true, isUserRequest = false, isChatForeground = true))

        // Auto mode: background browsing stays silent; explicit headed or request_user opens on Chat
        assertFalse(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Auto, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertFalse(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Auto, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertTrue(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Auto, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertTrue(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.Auto, requestedHeaded = null, isUserRequest = true, isChatForeground = true))

        // AlwaysShow mode: opens on Chat unless explicitly opted out via headed=false
        assertTrue(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.AlwaysShow, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertTrue(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.AlwaysShow, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertFalse(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.AlwaysShow, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertTrue(shouldAutoOpenBrowserOverlay(BrowserDisplayMode.AlwaysShow, requestedHeaded = false, isUserRequest = true, isChatForeground = true))
    }

    @Test
    fun normalizeBrowserRef_acceptsStandardShorthandFormats() {
        assertEquals("e1", normalizeBrowserRef("e1"))
        assertEquals("e42", normalizeBrowserRef("@e42"))
        assertEquals("e7", normalizeBrowserRef("[e7]"))
        assertEquals("e12", normalizeBrowserRef("  E12  "))
        assertEquals("e9", normalizeBrowserRef("[@e9]"))
        assertNull(normalizeBrowserRef(null))
        assertNull(normalizeBrowserRef(""))
        assertNull(normalizeBrowserRef("e0"))
        assertNull(normalizeBrowserRef("button#submit"))
        assertNull(normalizeBrowserRef("e12x"))
    }
}

