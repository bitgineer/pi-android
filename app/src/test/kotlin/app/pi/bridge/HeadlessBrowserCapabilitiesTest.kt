package app.pi.bridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class HeadlessBrowserCapabilitiesTest {

    @Test
    fun isAllowedDownloadScheme_acceptsSafeSchemesAndRejectsDangerousOnes() {
        assertTrue(isAllowedDownloadScheme("https://example.com/report.pdf"))
        assertTrue(isAllowedDownloadScheme("http://127.0.0.1:8080/file.zip"))
        assertTrue(isAllowedDownloadScheme("  HTTPS://CDN.EXAMPLE.ORG/a.png "))
        assertTrue(isAllowedDownloadScheme("data:text/plain;base64,SGVsbG8="))
        assertTrue(isAllowedDownloadScheme("blob:https://example.com/1234-5678"))

        assertFalse(isAllowedDownloadScheme(null))
        assertFalse(isAllowedDownloadScheme(""))
        assertFalse(isAllowedDownloadScheme("   "))
        assertFalse(isAllowedDownloadScheme("file:///etc/passwd"))
        assertFalse(isAllowedDownloadScheme("javascript:alert(1)"))
        assertFalse(isAllowedDownloadScheme("intent://scan/#Intent;end"))
        assertFalse(isAllowedDownloadScheme("tel:+1234567890"))
        assertFalse(isAllowedDownloadScheme("content://com.example/secret"))
        assertFalse(isAllowedDownloadScheme("relative/path.pdf"))
    }

    @Test
    fun shouldSaveDownloadToPublicDir_enforcesUnifiedAiFirstPolicy() {
        // Unified AI-first policy: primary copy always goes to workspace/downloads unless explicitly requested
        assertFalse(shouldSaveDownloadToPublicDir(explicitSaveToPublic = null, explicitOutputPath = null))
        assertFalse(shouldSaveDownloadToPublicDir(explicitSaveToPublic = false, explicitOutputPath = null))
        assertFalse(shouldSaveDownloadToPublicDir(explicitSaveToPublic = null, explicitOutputPath = "/tmp/out.pdf"))
        // Explicit saveToPublicDownload=true mirrors to public Download
        assertTrue(shouldSaveDownloadToPublicDir(explicitSaveToPublic = true, explicitOutputPath = null))
        assertTrue(shouldSaveDownloadToPublicDir(explicitSaveToPublic = true, explicitOutputPath = "/tmp/out.pdf"))
    }

    @Test
    fun computeSafeMaxDownloadBytesFromAvailable_scalesWithFreeSpaceWithinBounds() {
        val mib = 1024L * 1024L
        val gib = 1024L * mib
        // Low free space floors at 100 MiB minimum
        assertEquals(100L * mib, computeSafeMaxDownloadBytesFromAvailable(200L * mib))
        // Normal space reserves 256 MiB headroom
        assertEquals(768L * mib, computeSafeMaxDownloadBytesFromAvailable(1024L * mib))
        // Very large storage caps at 4 GiB
        assertEquals(4L * gib, computeSafeMaxDownloadBytesFromAvailable(20L * gib))
    }

    @Test
    fun inferDownloadFilename_handlesRfc5987HeadersUrlPathsTraversalAndMimeFallback() {
        // RFC 5987 UTF-8 filename* takes precedence over ASCII fallback filename=
        assertEquals(
            "季度报告 2026.pdf",
            inferDownloadFilename(
                url = "https://example.com/dl?id=42",
                contentDisposition = "attachment; filename=\"fallback.pdf\"; filename*=UTF-8''%E5%AD%A3%E5%BA%A6%E6%8A%A5%E5%91%8A%202026.pdf",
                mimeType = "application/pdf",
            ),
        )

        // Standard quoted filename
        assertEquals(
            "invoice_2026.csv",
            inferDownloadFilename(
                url = "https://example.com/export",
                contentDisposition = "attachment; filename=\"invoice_2026.csv\"",
                mimeType = "text/csv",
            ),
        )

        // Bare unquoted filename
        assertEquals(
            "archive.zip",
            inferDownloadFilename(
                url = "https://example.com/get",
                contentDisposition = "attachment; filename=archive.zip; size=123",
                mimeType = "application/zip",
            ),
        )

        // Path traversal attempt in Content-Disposition must be stripped to final safe segment
        val traversal = inferDownloadFilename(
            url = "https://example.com/dl",
            contentDisposition = "attachment; filename=\"../../etc/passwd\"",
            mimeType = "text/plain",
        )
        assertFalse(traversal.contains('/'))
        assertFalse(traversal.contains('\\'))
        assertFalse(traversal.contains(".."))
        assertEquals("passwd.txt", traversal)

        // URL path decoding when Content-Disposition is missing
        assertEquals(
            "photo 01.png",
            inferDownloadFilename(
                url = "https://cdn.example.com/files/photo%2001.png?token=abc",
                contentDisposition = null,
                mimeType = "image/png",
            ),
        )

        // Missing extension appends MIME-derived extension
        assertEquals(
            "export.json",
            inferDownloadFilename(
                url = "https://api.example.com/v1/export",
                contentDisposition = null,
                mimeType = "application/json; charset=utf-8",
            ),
        )

        // data: URI falls back to timestamped prefix + MIME extension
        val dataName = inferDownloadFilename(
            url = "data:image/webp;base64,AAAA",
            contentDisposition = null,
            mimeType = "image/webp",
            fallbackPrefix = "asset",
        )
        assertTrue(dataName.startsWith("asset_"))
        assertTrue(dataName.endsWith(".webp"))
    }

    @Test
    fun sanitizeDownloadFilenameSegment_stripsUnsafeCharsAndPreservesExtensionOnLongNames() {
        assertEquals("a_b_c_d.pdf", sanitizeDownloadFilenameSegment("a:b*c?d.pdf"))
        assertEquals("hidden.txt", sanitizeDownloadFilenameSegment("...hidden.txt"))
        assertEquals("leaf.bin", sanitizeDownloadFilenameSegment("..\\..\\dir\\leaf.bin"))

        val longStem = "x".repeat(160)
        val truncated = sanitizeDownloadFilenameSegment("$longStem.tar.gz")
        assertTrue(truncated.length <= 120)
        assertTrue(truncated.endsWith(".gz"))
    }

    @Test
    fun parseDataUriPayload_parsesBase64PlainAndEnforcesSizeLimit() {
        val raw = "Hello Pi Browser 世界".toByteArray(Charsets.UTF_8)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val parsedB64 = parseDataUriPayload("data:text/plain;charset=utf-8;base64,$b64")
        assertNotNull(parsedB64)
        assertEquals("text/plain", parsedB64!!.mimeType)
        assertArrayEquals(raw, parsedB64.bytes)

        val parsedPlain = parseDataUriPayload("data:text/csv,a%2Cb%0A1%2C2")
        assertNotNull(parsedPlain)
        assertEquals("text/csv", parsedPlain!!.mimeType)
        assertEquals("a,b\n1,2", parsedPlain.bytes.toString(Charsets.UTF_8))

        // Exceeding maxBytes returns null
        assertNull(parseDataUriPayload("data:text/plain;base64,$b64", maxBytes = 4))
        // Non-data URI or malformed returns null
        assertNull(parseDataUriPayload("https://example.com/a.txt"))
        assertNull(parseDataUriPayload("data:text/plain"))
    }

    @Test
    fun resolveUniqueDownloadFile_avoidsCollisionsWithNumericSuffix() {
        val tempDir = Files.createTempDirectory("pi-browser-dl-test").toFile()
        try {
            val first = resolveUniqueDownloadFile(tempDir, "report.pdf")
            assertEquals("report.pdf", first.name)
            first.writeText("v0")

            val second = resolveUniqueDownloadFile(tempDir, "report.pdf")
            assertEquals("report_1.pdf", second.name)
            second.writeText("v1")

            val third = resolveUniqueDownloadFile(tempDir, "report.pdf")
            assertEquals("report_2.pdf", third.name)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun parseBrowserKeyCombo_parsesModifiersChordsAndNamedKeys() {
        val ctrlA = parseBrowserKeyCombo("Control+a")
        assertEquals("a", ctrlA.key)
        assertEquals("KeyA", ctrlA.code)
        assertEquals('A'.code, ctrlA.keyCode)
        assertTrue(ctrlA.ctrlKey)
        assertFalse(ctrlA.shiftKey)
        assertFalse(ctrlA.altKey)
        assertFalse(ctrlA.metaKey)

        val ctrlShiftZ = parseBrowserKeyCombo("Ctrl+Shift+z")
        assertEquals("Z", ctrlShiftZ.key)
        assertEquals("KeyZ", ctrlShiftZ.code)
        assertTrue(ctrlShiftZ.ctrlKey)
        assertTrue(ctrlShiftZ.shiftKey)

        val metaK = parseBrowserKeyCombo("Meta+k")
        assertEquals("k", metaK.key)
        assertEquals("KeyK", metaK.code)
        assertTrue(metaK.metaKey)

        val shiftEnter = parseBrowserKeyCombo("Shift+Enter")
        assertEquals("Enter", shiftEnter.key)
        assertEquals("Enter", shiftEnter.code)
        assertEquals(13, shiftEnter.keyCode)
        assertTrue(shiftEnter.shiftKey)

        val altLeft = parseBrowserKeyCombo("Alt+ArrowLeft")
        assertEquals("ArrowLeft", altLeft.key)
        assertEquals(37, altLeft.keyCode)
        assertTrue(altLeft.altKey)

        val plus = parseBrowserKeyCombo("+")
        assertEquals("+", plus.key)
        assertTrue(plus.shiftKey)

        val f5 = parseBrowserKeyCombo("F5")
        assertEquals("F5", f5.key)
        assertEquals(116, f5.keyCode)
    }

    @Test
    fun isLocalDevHttpsHost_allowsOnlyLoopbackAndPrivateLanHosts() {
        assertTrue(isLocalDevHttpsHost("localhost"))
        assertTrue(isLocalDevHttpsHost("LOCALHOST"))
        assertTrue(isLocalDevHttpsHost("app.localhost"))
        assertTrue(isLocalDevHttpsHost("127.0.0.1"))
        assertTrue(isLocalDevHttpsHost("127.0.0.42"))
        assertTrue(isLocalDevHttpsHost("::1"))
        assertTrue(isLocalDevHttpsHost("[::1]"))
        assertTrue(isLocalDevHttpsHost("192.168.1.50"))
        assertTrue(isLocalDevHttpsHost("10.0.0.8"))
        assertTrue(isLocalDevHttpsHost("172.16.0.1"))
        assertTrue(isLocalDevHttpsHost("172.31.255.254"))
        assertTrue(isLocalDevHttpsHost("devbox.local"))

        assertFalse(isLocalDevHttpsHost(null))
        assertFalse(isLocalDevHttpsHost(""))
        assertFalse(isLocalDevHttpsHost("example.com"))
        assertFalse(isLocalDevHttpsHost("evil-localhost.com"))
        assertFalse(isLocalDevHttpsHost("172.32.0.1"))
        assertFalse(isLocalDevHttpsHost("172.15.255.255"))
        assertFalse(isLocalDevHttpsHost("8.8.8.8"))
        assertFalse(isLocalDevHttpsHost("1.1.1.1"))
    }

    @Test
    fun matchBrowserRouteRule_supportsGlobRegexSubstringAndMethodFilter() {
        val globRule = BrowserRouteRule(
            id = "r1",
            pattern = "*://api.example.com/v1/*",
            method = "GET",
            abort = false,
        )
        assertTrue(matchBrowserRouteRule("https://api.example.com/v1/users?page=1", "GET", globRule))
        assertFalse(matchBrowserRouteRule("https://api.example.com/v1/users", "POST", globRule))
        assertFalse(matchBrowserRouteRule("https://api.example.com/v2/users", "GET", globRule))

        val regexRule = BrowserRouteRule(
            id = "r2",
            pattern = "re:/orders/\\d+\\.json$",
            abort = true,
        )
        assertTrue(matchBrowserRouteRule("https://shop.test/orders/42.json", "POST", regexRule))
        assertFalse(matchBrowserRouteRule("https://shop.test/orders/abc.json", "POST", regexRule))

        val substrRule = BrowserRouteRule(
            id = "r3",
            pattern = "analytics.js",
            abort = true,
        )
        assertTrue(matchBrowserRouteRule("https://cdn.site.com/js/analytics.js?v=2", "GET", substrRule))
        assertFalse(matchBrowserRouteRule("https://cdn.site.com/js/app.js", "GET", substrRule))
    }

    @Test
    fun normalizeDialogPolicyAction_defaultsToAcceptAndRecognizesDismissAliases() {
        assertEquals("accept", normalizeDialogPolicyAction(null))
        assertEquals("accept", normalizeDialogPolicyAction(""))
        assertEquals("accept", normalizeDialogPolicyAction("accept"))
        assertEquals("accept", normalizeDialogPolicyAction("ok"))
        assertEquals("dismiss", normalizeDialogPolicyAction("dismiss"))
        assertEquals("dismiss", normalizeDialogPolicyAction("CANCEL"))
        assertEquals("dismiss", normalizeDialogPolicyAction("false"))
        assertEquals("dismiss", normalizeDialogPolicyAction("no"))
    }

    @Test
    fun mapBrowserKeyToAndroidKeyCode_andBuildAndroidMetaState_mapStandardKeysAndModifiers() {
        assertEquals(android.view.KeyEvent.KEYCODE_ENTER, mapBrowserKeyToAndroidKeyCode("Enter"))
        assertEquals(android.view.KeyEvent.KEYCODE_ESCAPE, mapBrowserKeyToAndroidKeyCode("Escape"))
        assertEquals(android.view.KeyEvent.KEYCODE_TAB, mapBrowserKeyToAndroidKeyCode("Tab"))
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_DOWN, mapBrowserKeyToAndroidKeyCode("ArrowDown"))
        assertEquals(android.view.KeyEvent.KEYCODE_A, mapBrowserKeyToAndroidKeyCode("a"))
        assertEquals(android.view.KeyEvent.KEYCODE_Z, mapBrowserKeyToAndroidKeyCode("Z"))
        assertEquals(android.view.KeyEvent.KEYCODE_5, mapBrowserKeyToAndroidKeyCode("5"))
        assertEquals(android.view.KeyEvent.KEYCODE_SLASH, mapBrowserKeyToAndroidKeyCode("/"))
        assertNull(mapBrowserKeyToAndroidKeyCode("NonExistentKey"))

        val combo = parseBrowserKeyCombo("Control+Shift+k")
        val meta = buildAndroidMetaState(combo)
        assertTrue((meta and android.view.KeyEvent.META_CTRL_ON) != 0)
        assertTrue((meta and android.view.KeyEvent.META_SHIFT_ON) != 0)
        assertTrue((meta and android.view.KeyEvent.META_ALT_ON) == 0)
        assertTrue((meta and android.view.KeyEvent.META_META_ON) == 0)
    }

    @Test
    fun buildBrowserRuntimeInitScript_wiresZeroLeakStealthAndFallbackHooks() {
        // Isolated-world mode: zero window.__pi* globals, native masking, stealth enabled
        val isolatedStealth = buildBrowserRuntimeInitScript(
            bridgeName = "__piBridge",
            secret = "sec-123",
            stealth = true,
            desktop = true,
            eventChannel = "pi_ev_sec",
            binary = true,
        )
        assertTrue(isolatedStealth.contains("\"sec-123\""))
        assertTrue(isolatedStealth.contains("\"pi_ev_sec\""))
        assertTrue(isolatedStealth.contains("maskNative"))
        assertTrue(isolatedStealth.contains("PluginArray.prototype"))
        assertTrue(isolatedStealth.contains("'webdriver'"))
        assertTrue(isolatedStealth.contains("Linux x86_64"))
        assertTrue(isolatedStealth.contains("net_resp"))
        assertTrue(isolatedStealth.contains("http_download_intent"))
        assertTrue(isolatedStealth.contains("data_download"))
        assertTrue(isolatedStealth.contains("HTMLAnchorElement.prototype.click"))
        // Zero legacy window.__pi* leaks and independent guardKey (never derived from eventChannel)!
        assertFalse(isolatedStealth.contains("window.__piRuntimeInstalled"))
        assertFalse(isolatedStealth.contains("window.__piFetchBlobDownload"))
        assertFalse(isolatedStealth.contains("__g_pi_ev_sec"))
        assertTrue(isolatedStealth.contains("\"guardKey\""))
        assertTrue(isolatedStealth.contains("Navigator.prototype"))
        assertTrue(isolatedStealth.contains("Symbol.iterator"))

        val mobileStealth = buildBrowserRuntimeInitScript(
            bridgeName = "__piBridge",
            secret = "sec-mob",
            stealth = true,
            desktop = false,
            eventChannel = "pi_ev_mob",
        )
        assertTrue(mobileStealth.contains("Linux armv8l"))

        // Stealth disabled must strip the entire stealth block completely
        val plainScript = buildBrowserRuntimeInitScript(
            bridgeName = "__piBridge",
            secret = "sec-456",
            stealth = false,
            eventChannel = null,
        )
        assertFalse(plainScript.contains("'webdriver'"))
        assertFalse(plainScript.contains("PluginArray.prototype"))
        assertTrue(plainScript.contains("net_resp"))
        assertTrue(plainScript.contains("PIBC"))
    }

    @Test
    fun buildBrowserIsolatedWorldInitScript_embedsAgentWorldAndConfig() {
        val script = buildBrowserIsolatedWorldInitScript(
            bridgeName = "__piWorld",
            secret = "world-sec-99",
            eventChannel = "pi_ev_99",
            binary = true,
        )
        assertTrue(script.contains("__PI_AGENT_CFG"))
        assertTrue(script.contains("\"world-sec-99\""))
        assertTrue(script.contains("\"pi_ev_99\""))
        assertTrue(script.contains("world_ready"))
        assertTrue(script.contains("checkVisibility"))
        assertTrue(script.contains("fillForm"))
        assertTrue(script.contains("smartSettle"))
        assertTrue(script.contains("webMcpTools"))
        assertTrue(script.contains("execAsyncSlot"))
        assertTrue(script.contains("pollAsyncSlot"))
        assertTrue(script.contains("PIBC"))
    }

    @Test
    fun parseBinaryBlobChunkFrame_parsesValidPibcFrameAndRejectsInvalidOnes() {
        val secret = "sec-bin-42".toByteArray(Charsets.UTF_8)
        val tid = "dl_abc123".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(1, 2, 3, 4, 5, 42, -1, 127)
        val headerLen = 10 + secret.size + tid.size
        val raw = ByteArray(headerLen + payload.size)
        raw[0] = 0x50; raw[1] = 0x49; raw[2] = 0x42; raw[3] = 0x43 // "PIBC"
        raw[4] = 0; raw[5] = 0; raw[6] = 0; raw[7] = 7 // seq = 7 (BE uint32)
        raw[8] = secret.size.toByte()
        System.arraycopy(secret, 0, raw, 9, secret.size)
        raw[9 + secret.size] = tid.size.toByte()
        System.arraycopy(tid, 0, raw, 10 + secret.size, tid.size)
        System.arraycopy(payload, 0, raw, headerLen, payload.size)

        val parsed = parseBinaryBlobChunkFrame(raw, "sec-bin-42")
        assertNotNull(parsed)
        assertEquals("dl_abc123", parsed!!.transferId)
        assertEquals(7, parsed.seq)
        assertEquals(headerLen, parsed.payloadOffset)
        assertEquals(payload.size, parsed.payloadLength)
        assertArrayEquals(
            payload,
            raw.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength),
        )

        // Wrong secret rejected
        assertNull(parseBinaryBlobChunkFrame(raw, "wrong-secret"))

        // Wrong magic rejected
        val badMagic = raw.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull(parseBinaryBlobChunkFrame(badMagic, "sec-bin-42"))

        // Truncated frame rejected
        assertNull(parseBinaryBlobChunkFrame(raw.copyOf(8), "sec-bin-42"))
    }
}

