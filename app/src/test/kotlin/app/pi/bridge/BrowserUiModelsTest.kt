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
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("background"))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("auto"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("floating"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("always_show"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("headed"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = true))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = false))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("unknown_value", legacyDefaultHeaded = false))
    }

    @Test
    fun resolveAutoBrowserOverlayMode_enforcesChatForegroundAndUnifiedFloatingWindow() {
        // Never auto-open when user is outside Chat screen (Settings / Workbench / Terminal / Sessions)
        for (mode in BrowserDisplayMode.values()) {
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = true, isUserRequest = true, isChatForeground = false))
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = true, isUserRequest = false, isChatForeground = false))
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = false, isUserRequest = true, isChatForeground = false))
        }

        // Background mode: quiet by default; explicit headed or request_user opens Floating (never forced FullScreen)
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = null, isUserRequest = true, isChatForeground = true))

        // Floating mode: opens Floating on Chat unless explicitly opted out via headed=false; request_user also opens Floating
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = false, isUserRequest = true, isChatForeground = true))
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

    @Test
    fun mapBrowserClickCoords_scalesImageSpaceToViewportAccurately() {
        // Default viewport mode leaves coordinates unchanged
        val (vx, vy) = mapBrowserClickCoords(
            x = 640.0,
            y = 400.0,
            coordSpace = null,
            lastImageWidth = 1080,
            lastImageHeight = 1920,
            viewportWidth = 1280,
            viewportHeight = 2275,
        )
        assertEquals(640.0, vx, 0.01)
        assertEquals(400.0, vy, 0.01)

        // Image mode scales screenshot pixels (e.g. 1080px headed phone) to 1280px CSS viewport (~1.185x)
        val (ix, iy) = mapBrowserClickCoords(
            x = 540.0,
            y = 960.0,
            coordSpace = "image",
            lastImageWidth = 1080,
            lastImageHeight = 1920,
            viewportWidth = 1280,
            viewportHeight = 2280,
        )
        assertEquals(640.0, ix, 0.01)
        assertEquals(1140.0, iy, 0.01)

        // Missing last-screenshot dimensions safely falls back to identity
        val (fx, fy) = mapBrowserClickCoords(
            x = 300.0,
            y = 200.0,
            coordSpace = "image",
            lastImageWidth = 0,
            lastImageHeight = 0,
            viewportWidth = 1280,
            viewportHeight = 800,
        )
        assertEquals(300.0, fx, 0.01)
        assertEquals(200.0, fy, 0.01)
    }

    @Test
    fun normalizeSnapshotScope_mapsAliasesAndViewportOverride() {
        assertEquals("auto", normalizeSnapshotScope(null, viewportOnly = false))
        assertEquals("auto", normalizeSnapshotScope("", viewportOnly = false))
        assertEquals("auto", normalizeSnapshotScope("auto", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("all", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("FULL", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("page", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("viewport", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("visible", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("all", viewportOnly = true))
    }

    @Test
    fun shouldUseOffscreenFullViewportCapture_normalizesFloatingWithoutDisturbingUser() {
        // Floating window while AI drives -> ALWAYS capture at full session viewport via VirtualDisplay
        assertTrue(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.Floating,
                currentViewWidth = 420,
                currentViewHeight = 520,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )

        // Never detach while user is actively interacting (takeover or request_user) so IME/focus stays intact
        assertFalse(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = true,
                userTakeover = true,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.Floating,
                currentViewWidth = 420,
                currentViewHeight = 520,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )
        assertFalse(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = true,
                overlayMode = BrowserOverlayMode.Floating,
                currentViewWidth = 420,
                currentViewHeight = 520,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )

        // Headless or missing VirtualDisplay -> false (standard path handles it)
        assertFalse(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = false,
                hasVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.Hidden,
                currentViewWidth = 1280,
                currentViewHeight = 800,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )
        assertFalse(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = false,
                userTakeover = false,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.Floating,
                currentViewWidth = 420,
                currentViewHeight = 520,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )

        // FullScreen with matching dimensions stays on PixelCopy; mismatched dimensions normalizes offscreen
        assertFalse(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.FullScreen,
                currentViewWidth = 1280,
                currentViewHeight = 800,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )
        assertTrue(
            shouldUseOffscreenFullViewportCapture(
                isHeaded = true,
                hasVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                overlayMode = BrowserOverlayMode.FullScreen,
                currentViewWidth = 1080,
                currentViewHeight = 2160,
                targetWidth = 1280,
                targetHeight = 800,
            ),
        )
    }

    @Test
    fun computeBrowserSnapshotDiff_handlesInitialUnchangedRefShiftAndStateChange() {
        val baseTree = """
            # Dashboard
            e1 textbox "Search" ph="Type here"
            e2 button "Submit"
            e3 checkbox "Remember me" [unchecked]
        """.trimIndent()

        // First snapshot (no baseline)
        val initial = computeBrowserSnapshotDiff(null, baseTree)
        assertTrue(initial.changed)
        assertEquals(4, initial.addedCount)
        assertEquals(0, initial.removedCount)
        assertTrue(initial.diffText.contains("+ e2 button \"Submit\""))

        // Identical snapshot
        val same = computeBrowserSnapshotDiff(baseTree, baseTree)
        assertFalse(same.changed)
        assertEquals(0, same.addedCount)
        assertEquals(0, same.removedCount)
        assertEquals("(no interactive changes)", same.diffText)

        // Inserting one new button at top shifts e1..e3 -> e2..e4; unchanged items must not cause churn
        val shiftedTree = """
            # Dashboard
            e1 button "Accept Cookies"
            e2 textbox "Search" ph="Type here"
            e3 button "Submit"
            e4 checkbox "Remember me" [checked]
        """.trimIndent()
        val delta = computeBrowserSnapshotDiff(baseTree, shiftedTree)
        assertTrue(delta.changed)
        assertEquals(2, delta.addedCount)
        assertEquals(1, delta.removedCount)
        assertTrue(delta.diffText.contains("+ e1 button \"Accept Cookies\""))
        assertTrue(delta.diffText.contains("- e3 checkbox \"Remember me\" [unchecked]"))
        assertTrue(delta.diffText.contains("+ e4 checkbox \"Remember me\" [checked]"))
        assertFalse(delta.diffText.contains("Submit"))
    }

    @Test
    fun browserDownloadRecord_computesProgressPercentAndUiNoticeFields() {
        val unknownTotal = BrowserDownloadRecord(
            id = "dl_1",
            sessionId = "br_1",
            url = "https://example.com/a.zip",
            filename = "a.zip",
            mimeType = "application/zip",
            bytes = 512L,
            totalBytes = -1L,
            status = "downloading",
        )
        assertEquals(-1, unknownTotal.progressPercent())

        val halfDone = unknownTotal.copy(bytes = 500L, totalBytes = 1000L, speedBytesPerSec = 250_000L)
        assertEquals(50, halfDone.progressPercent())
        val notice = halfDone.toUiNotice()
        assertEquals(50, notice.progressPercent)
        assertEquals(1000L, notice.totalBytes)
        assertEquals(250_000L, notice.speedBytesPerSec)
        assertFalse(notice.exportedToPublic)

        val finished = halfDone.copy(status = "completed", publicDownloadUri = "content://downloads/1")
        assertEquals(100, finished.progressPercent())
        assertTrue(finished.toUiNotice().exportedToPublic)
    }

    @Test
    fun parseBrowserRef_supportsEpochPrefixAndScrollContainers() {
        val bare = parseBrowserRef("e5")
        assertEquals(ParsedBrowserRef("e5", null), bare)
        assertFalse(bare!!.isScrollContainer)

        assertEquals(ParsedBrowserRef("e12", 3L), parseBrowserRef("s3:e12"))
        assertEquals(ParsedBrowserRef("e7", 42L), parseBrowserRef("@s42:e7"))
        assertEquals(ParsedBrowserRef("e9", 1L), parseBrowserRef("[S1:E9]"))

        val sc = parseBrowserRef("s4:sc2")
        assertEquals(ParsedBrowserRef("sc2", 4L), sc)
        assertTrue(sc!!.isScrollContainer)
        assertEquals("sc1", normalizeBrowserRef("sc1"))

        assertNull(parseBrowserRef("s0:e1"))
        assertNull(parseBrowserRef("sc0"))
        assertNull(parseBrowserRef("s2:e0"))
        assertNull(parseBrowserRef("button.submit"))
    }

    @Test
    fun computeBrowserSnapshotDiff_preservesDuplicateControlsAcrossRowsWithParentContext() {
        val before = """
            [row "Order A"]
              e1 button "Delete"
            [row "Order B"]
              e2 button "Delete"
              e3 button "Pay"
        """.trimIndent()
        val after = """
            [row "Order A"]
              e1 button "Delete"
            [row "Order B"]
              e2 button "Delete"
              e3 button "Paid" [disabled]
        """.trimIndent()

        val diff = computeBrowserSnapshotDiff(before, after)
        assertTrue(diff.changed)
        assertEquals(1, diff.removedCount)
        assertEquals(1, diff.addedCount)
        assertTrue(diff.diffText.contains("  [row \"Order B\"]"))
        assertTrue(diff.diffText.contains("-   e3 button \"Pay\""))
        assertTrue(diff.diffText.contains("+   e3 button \"Paid\" [disabled]"))
        assertFalse(diff.diffText.contains("Order A"))
    }

    @Test
    fun normalizeUserBrowserInput_supportsAllSearchEngines() {
        assertEquals(
            "https://www.google.com/search?q=android+webkit",
            normalizeUserBrowserInput("android webkit", BrowserSearchEngine.Google),
        )
        assertEquals(
            "https://www.baidu.com/s?wd=pi+android",
            normalizeUserBrowserInput("pi android", BrowserSearchEngine.Baidu),
        )
        assertEquals(
            "https://duckduckgo.com/?q=kotlin+coroutines",
            normalizeUserBrowserInput("kotlin coroutines", BrowserSearchEngine.DuckDuckGo),
        )
        assertEquals(BrowserSearchEngine.Google, BrowserSearchEngine.fromId("google"))
        assertEquals(BrowserSearchEngine.Bing, BrowserSearchEngine.fromId("unknown"))
    }

    @Test
    fun extractChromeVersions_parsesMajorAndFullVersions() {
        val ua = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134.0.6998.135 Mobile Safari/537.36"
        assertEquals("134", extractChromeMajorVersion(ua))
        assertEquals("134.0.6998.135", extractChromeFullVersion(ua))
        assertEquals("136", extractChromeMajorVersion(null))
        assertEquals("136.0.0.0", extractChromeFullVersion("Mozilla/5.0"))
    }

    @Test
    fun computeBrowserSnapshotDiff_handlesEmptyTreesAndResetsContextAfterTopLevelItem() {
        // Whitespace-only difference between two empty trees must never crash Myers diff (maxD == 0).
        val emptyDiff = computeBrowserSnapshotDiff("   \n\n  ", "")
        assertFalse(emptyDiff.changed)
        assertEquals(0, emptyDiff.addedCount)
        assertEquals(0, emptyDiff.removedCount)

        // Crossing an unchanged top-level item after a group must reset group context.
        val before = """
            [row "Row 1"]
              e1 button "Edit"
            e2 button "Global Save"
            [row "Row 1"]
              e3 button "Old"
        """.trimIndent()
        val after = """
            [row "Row 1"]
              e1 button "Edit Updated"
            e2 button "Global Save"
            [row "Row 1"]
              e3 button "New"
        """.trimIndent()
        val diff = computeBrowserSnapshotDiff(before, after)
        assertTrue(diff.changed)
        assertEquals(2, diff.removedCount)
        assertEquals(2, diff.addedCount)
        // Context header must be re-emitted for the second [row "Row 1"] block after passing top-level e2.
        val headerMatches = Regex("""  \[row "Row 1"]""").findAll(diff.diffText).count()
        assertEquals(2, headerMatches)
    }
}



