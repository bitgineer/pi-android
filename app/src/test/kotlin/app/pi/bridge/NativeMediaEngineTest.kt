package app.pi.bridge

import app.pi.service.PiEngineLifecyclePolicy
import app.pi.service.PiEngineService
import app.pi.ui.blocks.extractToolOutputMediaFile
import app.pi.ui.blocks.isAudioOnlyMediaPath
import app.pi.ui.blocks.isPlayableMediaPath
import app.pi.ui.screens.WorkspaceEntryKind
import app.pi.ui.screens.WorkspaceFiles
import app.pi.ui.screens.WorkspaceOpen
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeMediaEngineTest {

    @After
    fun tearDown() {
        MediaJobManager.clearForTests()
    }

    @Test
    fun `MediaPathResolver allowlists only MediaStore and Documents content authorities`() {
        assertTrue(MediaPathResolver.isAllowedContentAuthority("media"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.media"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.media.documents"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.downloads.documents"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.externalstorage.documents"))

        assertFalse(MediaPathResolver.isAllowedContentAuthority(null))
        assertFalse(MediaPathResolver.isAllowedContentAuthority(""))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("app.pi.fileprovider"))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("com.android.contacts"))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("settings"))
    }

    @Test
    fun `MediaPathResolver blocks sensitive agent credentials and bridge token paths`() {
        val blocked = listOf(
            "/data/user/0/app.pi/files/agent",
            "/data/user/0/app.pi/files/rootfs/root/.pi/device-bridge.json",
            "/data/user/0/app.pi/files/home/device-bridge-audit.log",
        )
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/agent/auth.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/agent/mcp-auth.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/.pi/device-bridge.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/home/device-bridge-audit.log", blocked))

        assertFalse(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/workspace/clip.mp4", blocked))
        assertFalse(MediaPathResolver.isPathBlocked("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", blocked))
    }

    @Test
    fun `MediaPathResolver sanitizeFileToken removes traversal and separators`() {
        assertEquals("safe_id-1.2", MediaPathResolver.sanitizeFileToken("safe_id-1.2"))
        assertEquals("etc_passwd", MediaPathResolver.sanitizeFileToken("../../etc/passwd"))
        assertEquals("fallback", MediaPathResolver.sanitizeFileToken("///...///", fallback = "fallback"))
    }

    @Test
    fun `MediaJobManager emits ActiveJobSnapshot updates and cancels all active jobs cleanly`() {
        val snapshots = mutableListOf<MediaJobManager.ActiveJobSnapshot?>()
        MediaJobManager.setObserver { snapshots.add(it) }

        val j1 = MediaJobManager.create("studio_render")
        val j2 = MediaJobManager.create("studio_preview")
        assertEquals(2, MediaJobManager.activeSnapshot()?.activeCount)
        assertEquals(j1.id, MediaJobManager.activeSnapshot()?.primaryJobId)

        j1.updateProgress(45, "encoding")
        assertEquals(45, MediaJobManager.activeSnapshot()?.progress)
        assertEquals("encoding", MediaJobManager.activeSnapshot()?.stage)

        j1.complete(JSONObject())
        assertEquals(1, MediaJobManager.activeSnapshot()?.activeCount)
        assertEquals(j2.id, MediaJobManager.activeSnapshot()?.primaryJobId)

        val cancelled = MediaJobManager.cancelAllActive()
        assertEquals(1, cancelled)
        assertNull(MediaJobManager.activeSnapshot())
        assertTrue(snapshots.last() == null)
    }

    @Test
    fun `PiEngineLifecyclePolicy keeps foreground service and wake lock alive for active media jobs`() {
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.CancelMediaJobs,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_CANCEL_MEDIA_JOBS, systemRestart = false),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.MediaJobUpdate,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_MEDIA_JOB_UPDATE, systemRestart = false),
        )
        assertTrue(PiEngineLifecyclePolicy.shouldHoldWakeLock(booting = false, turnRunning = false, mediaJobsActive = true))
        assertFalse(PiEngineLifecyclePolicy.shouldHoldWakeLock(booting = false, turnRunning = false, mediaJobsActive = false))
        assertTrue(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = false,
                engineAttached = false,
                bootInProgress = false,
                turnRunning = false,
                mediaJobsActive = true,
            ),
        )
    }

    @Test
    fun `HeadlessBrowserEngine shouldBlockRequest blocks media extensions and URL patterns`() {
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://cdn.site/banner.webp?w=800", blockMedia = true, blockUrls = emptyList()))
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://cdn.site/font.woff2", blockMedia = true, blockUrls = emptyList()))
        assertFalse(HeadlessBrowserEngine.shouldBlockRequest("https://api.site/v1/posts.json", blockMedia = true, blockUrls = emptyList()))
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://analytics.tracker.io/collect", blockMedia = false, blockUrls = listOf("tracker.io")))
    }

    @Test
    fun `WorkspaceFiles classifies audio and video as Media and PiMediaPlayer extracts output files`() {
        val dir = Files.createTempDirectory("pi-media-ws-").toFile()
        try {
            val mp4 = File(dir, "render.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)) }
            val mp3 = File(dir, "voice.mp3").apply { writeBytes(byteArrayOf(73, 68, 51, 3, 0, 0)) }
            assertEquals(WorkspaceEntryKind.Media, WorkspaceFiles.kindOf(mp4))
            assertEquals(WorkspaceEntryKind.Media, WorkspaceFiles.kindOf(mp3))
            assertFalse(WorkspaceFiles.isAudioOnly(mp4))
            assertTrue(WorkspaceFiles.isAudioOnly(mp3))
            assertEquals(WorkspaceOpen.Media, WorkspaceFiles.open(mp4, WorkspaceEntryKind.Media))

            assertTrue(isPlayableMediaPath(mp4.absolutePath))
            assertTrue(isAudioOnlyMediaPath(mp3.absolutePath))
            assertFalse(isAudioOnlyMediaPath(mp4.absolutePath))

            val escapedMp4 = mp4.absolutePath.replace("\\", "\\\\")
            val details = """{"hostPath":"$escapedMp4","path":"/workspace/render.mp4"}"""
            assertEquals(mp4.absolutePath, extractToolOutputMediaFile(details)?.absolutePath)

            val escapedPng = File(dir, "out.png").absolutePath.replace("\\", "\\\\")
            val nonMedia = """{"hostPath":"$escapedPng"}"""
            assertNull(extractToolOutputMediaFile(nonMedia))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `PiEngineService formats studio_render, studio_preview and stage labels cleanly`() {
        assertEquals("视频渲染", PiEngineService.formatMediaKindTitle("studio_render", isZh = true))
        assertEquals("Studio Render", PiEngineService.formatMediaKindTitle("studio_render", isZh = false))
        assertEquals("预览渲染", PiEngineService.formatMediaKindTitle("studio_preview", isZh = true))
        assertEquals("Studio Preview", PiEngineService.formatMediaKindTitle("studio_preview", isZh = false))
        assertEquals("并行硬编 ×2", PiEngineService.formatMediaStageLabel("parallel_encode_x2", "studio_render", isZh = true))
        assertEquals("Parallel ×2", PiEngineService.formatMediaStageLabel("parallel_encode_x2", "studio_render", isZh = false))
        assertEquals("渲染第 178/576 帧", PiEngineService.formatMediaStageLabel("rendering_frame_178/576", "studio_render", isZh = true))
        assertEquals("Frame 178/576", PiEngineService.formatMediaStageLabel("rendering_frame_178/576", "studio_render", isZh = false))
        assertEquals("编码中", PiEngineService.formatMediaStageLabel("encoding", "studio_render", isZh = true))
    }

    @Test
    fun `HeadlessBrowserEngine shouldBlockNavigationUrl blocks external app deep links while allowing web and local schemes`() {
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("https://www.baidu.com/s?wd=pi"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("http://127.0.0.1:8080/index.html"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("about:blank"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("data:text/html,<h1>Hi</h1>"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("blob:https://example.com/1234"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("file:///root/test.html", allowLocalSchemes = true))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("file:///root/test.html", allowLocalSchemes = false))

        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("baiduboxapp://v1/easybrowse/open?url=https%3A%2F%2Fbaidu.com"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("market://details?id=com.example"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("tel:10086"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("weixin://dl/business/?t=abc"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("content://media/external/images/media/1"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("javascript:alert(1)"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl(""))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl(null))
    }

    @Test
    fun `HeadlessBrowserEngine resolves Desktop Chrome UA by default and supports mobile opt-in`() {
        val stockAndroidUa = "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/133.0.6943.49 Mobile Safari/537.36"
        val desktop = HeadlessBrowserEngine.resolveUserAgent(null, stockAndroidUa)
        assertNotNull(desktop)
        assertTrue(desktop!!.contains("X11; Linux x86_64"))
        assertTrue(desktop.contains("Chrome/133.0.6943.49"))
        assertFalse(desktop.contains("Mobile"))
        assertFalse(desktop.contains("Android"))
        assertFalse(desktop.contains("; wv"))

        assertEquals(desktop, HeadlessBrowserEngine.resolveUserAgent("desktop", stockAndroidUa))
        val mobile = HeadlessBrowserEngine.resolveUserAgent("mobile", stockAndroidUa)
        assertNotNull(mobile)
        assertFalse(mobile!!.contains("; wv"))
        assertTrue(mobile.contains("Chrome/133.0.6943.49 Mobile Safari/537.36"))
        assertNull(HeadlessBrowserEngine.resolveUserAgent("default", stockAndroidUa))
        assertEquals("CustomAgent/1.0", HeadlessBrowserEngine.resolveUserAgent("CustomAgent/1.0", stockAndroidUa))
    }

    @Test
    fun `DeviceBridgeRouter resolveMediaSource unifies source, path, and uri aliases`() {
        assertEquals("/workspace/a.mp4", DeviceBridgeRouter.resolveMediaSource("/workspace/a.mp4", "/workspace/b.mp4", null))
        assertEquals("/workspace/b.mp4", DeviceBridgeRouter.resolveMediaSource("  ", "/workspace/b.mp4", "content://media/1"))
        assertEquals("content://media/1", DeviceBridgeRouter.resolveMediaSource(null, "", "content://media/1"))
        assertEquals("", DeviceBridgeRouter.resolveMediaSource(null, "", "   "))
    }

    @Test
    fun `WebViewLocalMediaResponder parseByteRange conforms to RFC 9110 for video seeking`() {
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange(null, 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("items=0-10", 1000L))

        val open = WebViewLocalMediaResponder.parseByteRange("bytes=0-", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(0L, open.start)
        assertEquals(999L, open.endInclusive)
        assertEquals(1000L, open.contentLength)

        val mid = WebViewLocalMediaResponder.parseByteRange("bytes=100-199", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(100L, mid.start)
        assertEquals(199L, mid.endInclusive)
        assertEquals(100L, mid.contentLength)

        val clamped = WebViewLocalMediaResponder.parseByteRange("bytes=500-9999", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(500L, clamped.start)
        assertEquals(999L, clamped.endInclusive)
        assertEquals(500L, clamped.contentLength)

        val suffix = WebViewLocalMediaResponder.parseByteRange("bytes=-128", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(872L, suffix.start)
        assertEquals(999L, suffix.endInclusive)
        assertEquals(128L, suffix.contentLength)

        val oversizedSuffix = WebViewLocalMediaResponder.parseByteRange("bytes=-5000", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(0L, oversizedSuffix.start)
        assertEquals(999L, oversizedSuffix.endInclusive)

        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=1000-1005", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=1000-", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=-0", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(0L), WebViewLocalMediaResponder.parseByteRange("bytes=0-", 0L))

        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=500-400", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=0-10, 20-30", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=abc-def", 1000L))
    }

    @Test
    fun `WebViewLocalMediaResponder routes workspace, phone storage, MediaStore URIs, and MIME types cleanly`() {
        assertEquals(WebViewLocalMediaResponder.LocalRoute.Favicon, WebViewLocalMediaResponder.classifyLocalPath("/favicon.ico", null))
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.RelativeAsset("clips/demo.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/local/clips/demo.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("/sdcard/DCIM/Camera/测试视频 1.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/sdcard/DCIM/Camera/测试视频 1.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("/root/work/scene.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/root/work/scene.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("content://media/external/video/media/42"),
            WebViewLocalMediaResponder.classifyLocalPath("/media", "content://media/external/video/media/42"),
        )
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/media", ""))
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/", null))

        assertEquals("video/mp4", WebViewLocalMediaResponder.mimeTypeForFileName("clip.MP4"))
        assertEquals("video/webm", WebViewLocalMediaResponder.mimeTypeForFileName("overlay.webm"))
        assertEquals("audio/mp4", WebViewLocalMediaResponder.mimeTypeForFileName("bgm.m4a"))
        assertEquals("application/javascript", WebViewLocalMediaResponder.mimeTypeForFileName("app.mjs"))
        assertEquals("application/wasm", WebViewLocalMediaResponder.mimeTypeForFileName("core.wasm"))
        assertNull(WebViewLocalMediaResponder.encodingForMime("video/mp4"))
        assertNull(WebViewLocalMediaResponder.encodingForMime("image/png"))
        assertEquals("UTF-8", WebViewLocalMediaResponder.encodingForMime("text/html"))
        assertEquals("UTF-8", WebViewLocalMediaResponder.encodingForMime("application/javascript"))
        assertEquals("bytes=0-1023", WebViewLocalMediaResponder.extractRangeHeader(mapOf("range" to "bytes=0-1023")))
    }

    @Test
    fun `WebViewLocalMediaResponder BoundedFileInputStream slices unsigned bytes accurately and closes idempotently`() {
        val temp = kotlin.io.path.createTempFile("pi-range-test-", ".bin").toFile()
        try {
            val payload = ByteArray(256) { it.toByte() }
            temp.writeBytes(payload)

            WebViewLocalMediaResponder.BoundedFileInputStream(temp, startOffset = 200L, length = 30L).use { stream ->
                assertEquals(30, stream.available())
                assertEquals(0, stream.read(ByteArray(4), 0, 0))
                assertEquals(200, stream.read())
                assertEquals(201, stream.read())
                assertEquals(8L, stream.skip(8L))
                val buf = ByteArray(32)
                val n = stream.read(buf, 0, buf.size)
                assertEquals(20, n)
                for (i in 0 until 20) {
                    assertEquals((210 + i).toByte(), buf[i])
                }
                assertEquals(-1, stream.read())
                assertEquals(-1, stream.read(buf, 0, 4))
                assertEquals(0, stream.available())
                stream.close()
                stream.close()
            }
        } finally {
            temp.delete()
        }
    }
}
