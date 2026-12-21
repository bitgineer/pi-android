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
    fun shouldSaveDownloadToPublicDir_enforcesDualDirectoryRoutingPolicy() {
        // Manual user in headed mode -> public Download/ by default
        assertTrue(shouldSaveDownloadToPublicDir(fromUser = true, explicitSaveToPublic = null, explicitOutputPath = null))
        // AI-triggered download -> workspace/downloads/ by default
        assertFalse(shouldSaveDownloadToPublicDir(fromUser = false, explicitSaveToPublic = null, explicitOutputPath = null))
        // Explicit outputPath overrides default to workspace path unless explicitSaveToPublic is set
        assertFalse(shouldSaveDownloadToPublicDir(fromUser = true, explicitSaveToPublic = null, explicitOutputPath = "/tmp/out.pdf"))
        assertFalse(shouldSaveDownloadToPublicDir(fromUser = false, explicitSaveToPublic = null, explicitOutputPath = "/tmp/out.pdf"))
        // Explicit saveToPublicDownload flag always takes precedence
        assertTrue(shouldSaveDownloadToPublicDir(fromUser = false, explicitSaveToPublic = true, explicitOutputPath = "/tmp/out.pdf"))
        assertFalse(shouldSaveDownloadToPublicDir(fromUser = true, explicitSaveToPublic = false, explicitOutputPath = null))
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
            action = "fulfill",
            method = "GET",
        )
        assertTrue(matchBrowserRouteRule("https://api.example.com/v1/users?page=1", "GET", globRule))
        assertFalse(matchBrowserRouteRule("https://api.example.com/v1/users", "POST", globRule))
        assertFalse(matchBrowserRouteRule("https://api.example.com/v2/users", "GET", globRule))

        val regexRule = BrowserRouteRule(
            id = "r2",
            pattern = "re:/orders/\\d+\\.json$",
            action = "abort",
        )
        assertTrue(matchBrowserRouteRule("https://shop.test/orders/42.json", "POST", regexRule))
        assertFalse(matchBrowserRouteRule("https://shop.test/orders/abc.json", "POST", regexRule))

        val substrRule = BrowserRouteRule(
            id = "r3",
            pattern = "analytics.js",
            action = "abort",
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
    fun buildBrowserRuntimeInitScript_wiresBridgeSecretStealthAndTelemetryHooks() {
        val stealthScript = buildBrowserRuntimeInitScript(
            bridgeName = "__piBridge",
            secret = "sec-123",
            stealth = true,
        )
        assertTrue(stealthScript.contains("window.__piRuntimeInstalled"))
        assertTrue(stealthScript.contains("\"sec-123\""))
        assertTrue(stealthScript.contains("window.__piBridge"))
        assertTrue(stealthScript.contains("navigator, 'webdriver'"))
        assertTrue(stealthScript.contains("window.__piFetchBlobDownload"))
        assertTrue(stealthScript.contains("net_resp"))
        assertTrue(stealthScript.contains("blob_download"))

        val plainScript = buildBrowserRuntimeInitScript(
            bridgeName = "__piBridge",
            secret = "sec-456",
            stealth = false,
        )
        assertFalse(plainScript.contains("navigator, 'webdriver'"))
        assertTrue(plainScript.contains("window.__piFetchBlobDownload"))
        assertTrue(plainScript.contains("net_resp"))
    }
}
