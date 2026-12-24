package app.pi.runtime

import app.pi.engine.EngineCrashRecovery
import app.pi.runtime.termux.GuestSystem
import app.pi.ui.chat.PiFileMentions
import app.pi.ui.settings.RuntimeFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DualSystemHardeningTest {

    @Test
    fun `ActiveSystemLayout cleanly isolates Ubuntu and Termux paths, fd binary, and bind rules`() {
        val dir = Files.createTempDirectory("pi-dual-layout-test").toFile()
        try {
            val nativeLib = File(dir, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = dir, nativeLibDir = nativeLib)
            paths.rootfs.mkdirs()
            paths.termux.prepareSkeleton()

            val ubuntu = paths.layoutFor(GuestSystem.Ubuntu)
            val termux = paths.layoutFor(GuestSystem.Termux)

            // Distinct fd binaries & file browser roots
            assertEquals("/usr/local/bin/fd", ubuntu.guestFd)
            assertTrue(termux.guestFd.endsWith("/tmx/usr/bin/fd"))
            assertEquals(paths.rootfs, ubuntu.fileBrowserRoot)
            assertEquals(paths.termux.root, termux.fileBrowserRoot)

            // Termux NEVER needs container bind mounts for external workspaces -> instant workspace switch!
            val externalDir = File("/storage/emulated/0/Download/myproj")
            assertFalse(termux.needsBindForWorkspace(externalDir, externalDir.path))
            val outsideUbuntuDir = File(dir, "custom-outside-workspace").apply { mkdirs() }
            assertTrue(
                ubuntu.needsBindForWorkspace(
                    outsideUbuntuDir,
                    ubuntu.hostToGuest(outsideUbuntuDir),
                ),
            )

            // guestToHost maps system-relative and tilde paths accurately for each system
            assertEquals(File(paths.rootfs, "root/.pi/agent/themes/custom.json"), ubuntu.guestToHost("~/.pi/agent/themes/custom.json"))
            assertEquals(File(paths.termux.home, ".pi/agent/themes/custom.json"), termux.guestToHost("~/.pi/agent/themes/custom.json"))
            assertEquals(File(paths.rootfs, "opt/pi/themes/a.json"), ubuntu.guestToHost("/opt/pi/themes/a.json"))
            assertEquals(File("/data/data/app.pi/files/tmx/usr/share/t.json"), termux.guestToHost("/data/data/app.pi/files/tmx/usr/share/t.json"))

            // Quick jump locations are distinct per system
            val ubuntuJumps = ubuntu.quickJumpLocations().map { it.browserPath }
            val termuxJumps = termux.quickJumpLocations().map { it.browserPath }
            assertTrue("/root" in ubuntuJumps)
            assertTrue("/home" in termuxJumps)
            assertFalse("/root" in termuxJumps)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `PiFileMentions honors custom fdBinary for Termux and builds items via host fallback`() {
        val termuxFd = "/data/data/app.pi/files/tmx/usr/bin/fd"
        val plan = PiFileMentions.plan(
            prefix = "@Main",
            workspace = "/data/data/app.pi/files/tmx/home/projects/demo",
            home = "/data/data/app.pi/files/tmx/home",
            fdBinary = termuxFd,
        )
        assertTrue("Expected Termux fd path in shell: ${plan.shell}", plan.shell.contains(termuxFd))

        // Host fallback converts entries into mention items accurately
        val entries = listOf(
            PiFileMentions.Entry("src/main.kt", isDirectory = false),
            PiFileMentions.Entry("src/", isDirectory = true),
            PiFileMentions.Entry("README.md", isDirectory = false),
        )
        val allPlan = PiFileMentions.plan(
            prefix = "@",
            workspace = "/data/data/app.pi/files/tmx/home/projects/demo",
            home = "/data/data/app.pi/files/tmx/home",
            fdBinary = termuxFd,
        )
        val items = PiFileMentions.itemsFromEntries(entries, allPlan.scoped, "@")
        assertEquals(3, items.size)
        assertTrue(items.any { it.value == "src/" && it.label == "src/" && it.trigger == "@" })
        assertTrue(items.any { it.value == "README.md" && it.trigger == "@" })
        assertTrue(items.any { it.value == "src/main.kt" && it.trigger == "@" })

        // Filtered query matches cleanly (Pi 1.11.0 #12758: plain paths without leading @)
        val subItems = PiFileMentions.itemsFromEntries(entries, plan.scoped, "@Main")
        assertEquals(listOf("src/main.kt"), subItems.map { it.value })

        // Applying a file drops @ and appends space; applying a directory keeps @ so drill-down stays open
        val dirItem = items.first { it.label == "src/" }
        val fileItem = subItems.first()
        assertEquals("check @src/", PiFileMentions.apply("check @", "@", dirItem))
        assertEquals("check src/main.kt ", PiFileMentions.apply("check @Main", "@Main", fileItem))

        // Upstream #12758 guardrails: `!` prefix becomes `./!…` and single-segment `/name` is quoted
        assertEquals("./!date", PiFileMentions.buildCompletionValue("!date", quoted = false))
        assertEquals("\"/export\"", PiFileMentions.buildCompletionValue("/export", quoted = false))
        assertEquals("/usr/bin/env", PiFileMentions.buildCompletionValue("/usr/bin/env", quoted = false))
        assertEquals("\"my file.txt\"", PiFileMentions.buildCompletionValue("my file.txt", quoted = false))
    }

    @Test
    fun `attachment MIME fallback and multi-file prompt composition handle edge cases cleanly`() {
        // Explicit image MIME passes through normalized
        assertEquals("image/jpeg", app.pi.ui.chat.inferImageMime("image/jpeg; charset=binary", "photo.bin"))
        // Unknown/octet-stream MIME falls back to file extension (e.g. WeChat/QQ/file manager picks)
        assertEquals("image/png", app.pi.ui.chat.inferImageMime("application/octet-stream", "screenshot.PNG"))
        assertEquals("image/webp", app.pi.ui.chat.inferImageMime(null, "sticker.webp"))
        assertEquals("image/heic", app.pi.ui.chat.inferImageMime("", "IMG_001.HEIC"))
        // Non-image files stay null (routed to workspace attachments/)
        assertNull(app.pi.ui.chat.inferImageMime("application/pdf", "report.pdf"))
        assertNull(app.pi.ui.chat.inferImageMime("video/mp4", "clip.mp4"))
        assertNull(app.pi.ui.chat.inferImageMime("application/octet-stream", "archive.tar.gz"))

        // Prompt composition preserves spaces unambiguously on separate lines and deduplicates
        assertEquals(
            "attachments/My Report (1).pdf",
            app.pi.ui.chat.composePromptWithFiles("", listOf("attachments/My Report (1).pdf")),
        )
        assertEquals(
            "帮我分析这两份文件\n\nattachments/My Report.pdf\nattachments/clip 2026.mp4",
            app.pi.ui.chat.composePromptWithFiles(
                "帮我分析这两份文件",
                listOf("attachments/My Report.pdf", "attachments/clip 2026.mp4", "attachments/My Report.pdf"),
            ),
        )
        assertEquals(
            "请看 attachments/a.pdf",
            app.pi.ui.chat.composePromptWithFiles("请看 attachments/a.pdf", listOf("attachments/a.pdf")),
        )
    }

    @Test
    fun `EnvironmentCheck parses multi-tool tab output accurately for both pass and partial failure`() {
        val sampleStdout = """
            some noisy warning line
            __PI_ENV_CHECK__	node	1	1	v22.14.0	/data/data/app.pi/files/tmx/usr/bin/node
            __PI_ENV_CHECK__	git	1	1	git version 2.48.1	/data/data/app.pi/files/tmx/usr/bin/git
            __PI_ENV_CHECK__	rg	1	0	ripgrep 14.1.1	/data/data/app.pi/files/tmx/usr/bin/rg
            __PI_ENV_CHECK__	fd	0	0		
            __PI_ENV_CHECK__	pi	1	1	ready	/data/data/app.pi/files/tmx/usr/bin/pi
        """.trimIndent()

        val items = EnvironmentCheck.parseOutput(sampleStdout)
        assertEquals(5, items.size)
        assertEquals("node", items[0].name)
        assertTrue(items[0].ok)
        assertEquals("v22.14.0", items[0].version)
        assertEquals("fd", items[3].name)
        assertFalse(items[3].ok)
        assertFalse(items[3].required)

        // Optional tool missing still yields overall ok=true when required tools (node, git, pi) pass
        val report = EnvironmentCheck.Report(
            system = GuestSystem.Termux,
            engineLabel = "Termux Native",
            items = items,
            durationMs = 210L,
        )
        assertTrue(report.ok)
        assertEquals(5, report.describe().size)

        // Required tool failing yields overall ok=false
        val brokenItems = items.map { if (it.name == "node") it.copy(ok = false, version = "exit 127") else it }
        val brokenReport = report.copy(items = brokenItems)
        assertFalse(brokenReport.ok)
    }

    @Test
    fun `EngineCrashRecovery enforces single silent recovery max and gives up on fatal codes`() {
        assertEquals(1, EngineCrashRecovery.MAX_AUTO_RESTARTS)
        assertEquals(
            EngineCrashRecovery.Decision.RestartNow,
            EngineCrashRecovery.decide(attempts = 0, exitCode = 137, stderr = "Killed"),
        )
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(attempts = 1, exitCode = 137, stderr = "Killed"),
        )
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(attempts = 0, exitCode = 127, stderr = "not found"),
        )
    }

    @Test
    fun `RuntimeFacts parses Termux dpkg nodejs version and separates dual-system storage & safe cache cleanup`() {
        val dpkgStatus = """
            Package: bash
            Status: install ok installed
            Version: 5.2.37-1

            Package: nodejs-lts
            Status: install ok installed
            Architecture: aarch64
            Version: 1:22.14.0-2

            Package: git
            Status: install ok installed
            Version: 2.48.1
        """.trimIndent()

        assertEquals("v22.14.0", RuntimeFacts.parseDpkgPackageVersion(dpkgStatus, setOf("nodejs-lts", "nodejs")))
        assertNull(RuntimeFacts.parseDpkgPackageVersion(dpkgStatus, setOf("python")))

        // Dual-system storage scan + safe cache cleanup
        val root = Files.createTempDirectory("pi-dual-storage-test").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val nativeLib = File(root, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = filesDir, nativeLibDir = nativeLib)

            // Seed Ubuntu system, Ubuntu user data, Ubuntu cache
            File(paths.rootfs, "usr/bin/bash").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }
            File(paths.rootfs, "root/.pi/agent/settings.json").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1024)) }
            val ubuntuCacheFile = File(paths.rootfs, "${RuntimeFacts.COMPILE_CACHE_REL}/c1").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(2048)) }

            // Seed Termux system, Termux user data, Termux cache (both under tmx/ and cache/tmx/)
            paths.termux.prepareSkeleton()
            File(paths.termux.bin, "node").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(8192)) }
            File(paths.termux.agentDir, "auth.json").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(512)) }
            val termuxDeb = File(paths.termux.aptArchivesDir, "nodejs_22.deb").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3072)) }
            val termuxCompile = File(paths.termux.tmp, "pi-node-compile-cache/c2").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1024)) }

            val fakeStat: (String) -> RuntimeUsage.Stat? = { path ->
                val f = File(path)
                if (!f.exists()) null else RuntimeUsage.Stat(
                    allocatedBytes = if (f.isDirectory) 0L else f.length(),
                    isDirectory = f.isDirectory,
                    isRegularFile = f.isFile,
                    isSymlink = false,
                    device = 1L,
                    inode = path.hashCode().toLong(),
                    linkCount = 1L,
                )
            }

            val facts = RuntimeFacts(paths)
            val before = facts.measureStorage(appCacheDir = cacheDir, stat = fakeStat)

            assertEquals(4096L, before.ubuntuSystemBytes)
            assertEquals(8192L, before.termuxSystemBytes)
            assertEquals(1024L + 512L, before.userDataBytes)
            assertEquals(2048L + 1024L, before.compileCacheBytes)
            assertEquals(3072L, before.pkgCacheBytes)
            // Default cleanable bytes exclude warm V8/jiti compile caches so cleanup never regresses startup speed.
            assertEquals(3072L, before.cleanableCacheBytes)
            assertEquals(4096L + 1024L + 2048L, before.ubuntuTotalBytes)
            assertEquals(8192L + 512L + 1024L + 3072L, before.termuxTotalBytes)

            // Default safe cache cleanup clears pkg/scratch caches while PRESERVING warm V8 compile caches, user data & binaries.
            val cleaned = facts.clearSafeCaches(appCacheDir = cacheDir, stat = fakeStat)
            assertEquals(3072L, cleaned.freedBytes)
            assertFalse(termuxDeb.exists())
            assertTrue("default cleanup must preserve Ubuntu V8 compile cache", ubuntuCacheFile.isFile)
            assertTrue("default cleanup must preserve Termux V8 compile cache", termuxCompile.isFile)
            assertTrue(File(paths.rootfs, "root/.pi/agent/settings.json").isFile)
            assertTrue(File(paths.termux.agentDir, "auth.json").isFile)
            assertTrue(File(paths.termux.bin, "node").isFile)

            // Opt-in includeCompileCaches=true clears compile caches cleanly while still protecting user data & binaries.
            val deepCleaned = facts.clearSafeCaches(
                appCacheDir = cacheDir,
                includeCompileCaches = true,
                stat = fakeStat,
            )
            assertEquals(2048L + 1024L, deepCleaned.freedBytes)
            assertFalse(ubuntuCacheFile.exists())
            assertFalse(termuxCompile.exists())
            assertTrue(File(paths.rootfs, "root/.pi/agent/settings.json").isFile)
            assertTrue(File(paths.termux.agentDir, "auth.json").isFile)
            assertTrue(File(paths.termux.bin, "node").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `RuntimeFacts reads node VERSION file with header fallback and accurately reports ubuntuUnpacked after uninstall`() {
        val root = Files.createTempDirectory("pi-runtime-facts-test").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val nativeLib = File(root, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = filesDir, nativeLibDir = nativeLib)
            val facts = RuntimeFacts(paths)

            // After uninstalling Ubuntu, preserved ~/.pi/agent & ~/projects remain inside rootfs/,
            // so rootfs.isDirectory is true, yet ubuntuUnpacked MUST report false.
            File(paths.rootfs, "root/.pi/agent/settings.json").apply { parentFile!!.mkdirs(); writeText("{}") }
            File(paths.rootfs, "root/projects/demo/a.txt").apply { parentFile!!.mkdirs(); writeText("ok") }
            assertFalse(
                "preserved durable user data alone must not count as Ubuntu unpacked",
                facts.readFast(GuestSystem.Ubuntu).ubuntuUnpacked,
            )

            // Once /opt/node/VERSION is present (trimmed node.tgz without include/), nodeVersion reads it directly
            // and ubuntuUnpacked flips to true.
            val versionFile = File(paths.rootfs, "opt/node/VERSION").apply {
                parentFile!!.mkdirs()
                writeText("v24.22.1\n")
            }
            val snapFromVersion = facts.readFast(GuestSystem.Ubuntu)
            assertTrue(snapFromVersion.ubuntuUnpacked)
            assertEquals("v24.22.1", snapFromVersion.nodeVersion)

            // Fallback to include/node/node_version.h still works on legacy unpacked rootfs without VERSION.
            versionFile.delete()
            File(paths.rootfs, "opt/node/include/node/node_version.h").apply {
                parentFile!!.mkdirs()
                writeText(
                    """
                    #define NODE_MAJOR_VERSION 24
                    #define NODE_MINOR_VERSION 12
                    #define NODE_PATCH_VERSION 0
                    """.trimIndent(),
                )
            }
            assertEquals("v24.12.0", facts.readFast(GuestSystem.Ubuntu).nodeVersion)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `Ubuntu and Termux tuning wires NODE_COMPILE_CACHE and container-standard dpkg and apt configs`() {
        val root = Files.createTempDirectory("pi-tuning-test").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val nativeLib = File(root, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = filesDir, nativeLibDir = nativeLib)

            // Ubuntu GuestRecipe enables V8 compile cache matching RuntimeFacts.COMPILE_CACHE_REL
            val env = GuestRecipe.environment(paths)
            assertEquals("/tmp/pi-node-compile-cache", env["NODE_COMPILE_CACHE"])

            // Ubuntu guest config targets include idempotent dpkg & apt flash tuning files
            val targets = paths.guestConfigTargets()
            assertTrue(
                "missing dpkg flash config target: $targets",
                targets.any { it.relative == "etc/dpkg/dpkg.cfg.d/01-pi-android" && !it.directory },
            )
            assertTrue(
                "missing apt tuning target: $targets",
                targets.any { it.relative == "etc/apt/apt.conf.d/99-pi-android" && !it.directory },
            )

            // Termux writeAptConf writes GzipIndexes, --force-unsafe-io, and dpkg.cfg.d/01-pi-android
            app.pi.runtime.termux.TermuxRelocation.writeAptConf(paths.termux)
            val aptConf = paths.termux.aptConfFile.readText()
            assertTrue("missing Acquire::GzipIndexes in Termux apt.conf", aptConf.contains("""Acquire::GzipIndexes "true";"""))
            assertTrue("missing --force-unsafe-io in Termux apt.conf", aptConf.contains("--force-unsafe-io"))
            val termuxDpkgCfg = File(paths.termux.prefix, "etc/dpkg/dpkg.cfg.d/01-pi-android")
            assertTrue("missing Termux dpkg.cfg.d/01-pi-android", termuxDpkgCfg.isFile)
            assertTrue(termuxDpkgCfg.readText().contains("force-unsafe-io"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `EnvironmentCheck buildCheckScript preserves non-zero tool exit codes in POSIX sh`() {
        val root = Files.createTempDirectory("pi-env-check-test").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val nativeLib = File(root, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = filesDir, nativeLibDir = nativeLib)
            paths.termux.prepareSkeleton()

            // Failing node binary (exits 42 with stderr error text) must NEVER report ok = true
            val fakeNode = File(paths.termux.bin, "node").apply {
                parentFile!!.mkdirs()
                writeText("#!/bin/sh\necho 'CANNOT LINK EXECUTABLE: missing lib.so' >&2\nexit 42\n")
                setExecutable(true)
            }
            // Healthy fd binary (exits 0 with version string) must report ok = true
            val fakeFd = File(paths.termux.bin, "fd").apply {
                parentFile!!.mkdirs()
                writeText("#!/bin/sh\necho 'fd 10.2.0'\nexit 0\n")
                setExecutable(true)
            }
            assertTrue(fakeNode.canExecute())
            assertTrue(fakeFd.canExecute())

            val layout = paths.layoutFor(GuestSystem.Termux)
            val script = EnvironmentCheck.buildCheckScript(layout)
            val proc = ProcessBuilder("/bin/sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, proc.waitFor())

            val items = EnvironmentCheck.parseOutput(stdout).associateBy { it.name }
            val nodeItem = items["node"]
            assertNotNull(nodeItem)
            assertFalse("broken node binary must report ok = false", nodeItem!!.ok)
            assertTrue("expected exit 42 in node version detail, got: ${nodeItem.version}", nodeItem.version?.contains("exit 42") == true)

            val fdItem = items["fd"]
            assertNotNull(fdItem)
            assertTrue("healthy fd binary must report ok = true", fdItem!!.ok)
            assertEquals("fd 10.2.0", fdItem.version)
        } finally {
            root.deleteRecursively()
        }
    }
}
