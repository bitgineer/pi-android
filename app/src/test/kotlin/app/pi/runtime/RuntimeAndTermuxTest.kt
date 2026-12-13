package app.pi.runtime

import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxBootstrapInstaller
import app.pi.runtime.termux.TermuxCapability
import app.pi.runtime.termux.TermuxEnvironment
import app.pi.runtime.termux.TermuxPaths
import app.pi.bridge.GuestPathMapping
import app.pi.bridge.GuestPathRoots
import app.pi.engine.SdkHostLaunch
import app.pi.engine.EngineFailure
import app.pi.engine.EngineFailureClassify
import app.pi.engine.EngineFailureKind
import app.pi.engine.RetryMode
import app.pi.runtime.termux.TermuxProvisioner
import app.pi.runtime.termux.TermuxRelocation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RuntimeAndTermuxTest {

    @Test
    fun `default engine is Tawcroot and probe-free decideFor handles all four engines including Chroot`() {
        assertEquals(GuestEngine.Tawcroot, RuntimeChoice.DEFAULT_ENGINE)
        assertEquals(4, GuestEngine.entries.size)

        // Tawcroot passes when binaries are available (zero pre-launch probe)
        assertEquals(
            EngineDecision(GuestEngine.Tawcroot, EngineFallback.None),
            RuntimeChoice.decideFor(GuestEngine.Tawcroot, available = true),
        )

        // Chroot passes when root+chroot are available
        assertEquals(
            EngineDecision(GuestEngine.Chroot, EngineFallback.None),
            RuntimeChoice.decideFor(GuestEngine.Chroot, available = true),
        )

        // Chroot without root produces RootUnavailable (not BinariesMissing)
        assertEquals(
            EngineDecision(GuestEngine.Proot, EngineFallback.RootUnavailable),
            RuntimeChoice.decideFor(GuestEngine.Chroot, available = false),
        )

        // Tawcroot/Proroot without binaries produce BinariesMissing
        assertEquals(
            EngineDecision(GuestEngine.Proot, EngineFallback.BinariesMissing),
            RuntimeChoice.decideFor(GuestEngine.Tawcroot, available = false),
        )
        assertEquals(
            EngineDecision(GuestEngine.Proot, EngineFallback.BinariesMissing),
            RuntimeChoice.decideFor(GuestEngine.Proroot, available = false),
        )

        // Proot always selects Proot directly
        assertEquals(
            EngineDecision(GuestEngine.Proot, EngineFallback.SelectedProot),
            RuntimeChoice.decideFor(GuestEngine.Proot, available = true),
        )

        // Every EngineFallback and GuestEngine produces a non-blank display name / description
        for (fb in EngineFallback.entries) {
            for (eng in GuestEngine.entries) {
                assertTrue(RuntimeChoice.displayName(eng).isNotBlank())
                assertTrue(RuntimeChoice.describeFallback(fb, eng).isNotBlank())
            }
        }
    }

    @Test
    fun `ChrootCommand builds clean direct-exec script with unshare mount isolation and safe quoting`() {
        val dir = Files.createTempDirectory("pi-chroot-cmd-test").toFile()
        try {
            val nativeLib = File(dir, "lib").apply { mkdirs() }
            val paths = PiPaths(filesDir = dir, nativeLibDir = nativeLib)
            paths.rootfs.mkdirs()

            val argv = GuestCommandLine.buildDirect(
                paths = paths,
                engine = GuestEngine.Chroot,
                guestArgv = listOf("/opt/node/bin/node", "/opt/pi/sdk-host/host.bundle.mjs", "--flag", "a 'quoted' arg"),
                cwd = "/root/projects/default",
                storage = File("/storage/emulated/0"),
                extraEnv = mapOf("PI_CUSTOM_TOKEN" to "tok-123"),
            )
            assertEquals("su", argv[0])
            assertEquals("-c", argv[1])
            val script = argv[2]
            assertTrue("Must prefer private mount namespace unshare -m", script.contains("unshare -m"))
            assertTrue("Must clear host env with /usr/bin/env -i", script.contains("/usr/bin/env -i -C"))
            assertTrue("Must pass custom env inside script so su cannot strip it", script.contains("PI_CUSTOM_TOKEN=tok-123"))
            assertTrue("Must exec node directly", script.contains("/opt/node/bin/node"))
            assertFalse("Direct exec must not spawn /bin/bash", script.contains("/bin/bash"))
            assertTrue("Must safely quote single quotes", script.contains("'\"'\"'quoted'\"'\"'"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ChrootCommand parses active mounts deepest-first and ignores sibling prefixes`() {
        val root = "/data/user/0/app.pi/files/pi/runtime/rootfs"
        val mounts = listOf(
            "proc $root/proc proc rw,relatime 0 0",
            "tmpfs $root/dev tmpfs rw,nosuid 0 0",
            "devpts $root/dev/pts devpts rw,nosuid 0 0",
            "fuse $root/sdcard fuse rw 0 0",
            "tmpfs $root/my\\040space tmpfs rw 0 0",
            "tmpfs ${root}2/proc proc rw 0 0",
            "/dev/block/dm-0 /data ext4 rw 0 0",
        )
        val active = ChrootCommand.parseActiveMounts(mounts, root)
        assertEquals(5, active.size)
        // Deepest child `/dev/pts` must appear before its parent `/dev`
        assertTrue(active.indexOf("$root/dev/pts") < active.indexOf("$root/dev"))
        // Octal space unescaped properly
        assertTrue(active.contains("$root/my space"))
        // Sibling rootfs2 is NOT matched
        assertFalse(active.any { it.contains("rootfs2") })
    }

    @Test
    fun `TermuxPaths enforces exact 16-byte relocation invariant and normalizes Android data path`() {
        assertEquals(16, TermuxPaths.ORIGINAL_MARKER.length)
        assertEquals(16, TermuxPaths.targetMarkerFor("app.pi").length)
        assertEquals("app.pi/files/tmx", TermuxPaths.targetMarkerFor("app.pi"))

        val paths = TermuxPaths(File("/data/user/0/app.pi/files"))
        paths.verifyRelocationInvariant()
        assertEquals("/data/data/app.pi/files/tmx/usr", paths.canonicalPrefixPath())
        assertEquals("/data/data/app.pi/files/tmx/home", paths.canonicalHomePath())
        assertEquals("/data/data/com.termux/files/usr".length, paths.canonicalPrefixPath().length)
        assertEquals("/data/data/com.termux/files/home".length, paths.canonicalHomePath().length)

        // Wrong-length package must fail invariant loudly
        var threw = false
        try {
            TermuxPaths(File("/tmp/test"), packageName = "com.example.toolong").verifyRelocationInvariant()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Mismatched marker length must throw IllegalArgumentException", threw)
    }

    @Test
    fun `TermuxCapability enforces targetSdk 28 W^X limit and arm64 ABI`() {
        assertTrue(TermuxCapability.check(28, arrayOf("arm64-v8a", "armeabi-v7a")).supported)
        val modern = TermuxCapability.check(36, arrayOf("arm64-v8a"))
        assertFalse(modern.supported)
        assertTrue(modern.reason!!.contains("sideload28"))

        val x86Only = TermuxCapability.check(28, arrayOf("x86_64"))
        assertFalse(x86Only.supported)
        assertTrue(x86Only.reason!!.contains("arm64-v8a"))
    }

    @Test
    fun `TermuxRelocation patches ELF bytes in-place, preserves suffixes, skips zips, and rewrites symlinks`() {
        val sample = (
            "\u007fELF\u0000/data/data/com.termux/files/usr/lib\u0000" +
                "/data/data/com.termux/files/usr/bin/sh\u0000" +
                "com.termux/files.termuxam\u0000"
            ).toByteArray(Charsets.ISO_8859_1)
        val originalLen = sample.size
        val patched = sample.copyOf()
        val count = TermuxRelocation.patchBytesInPlace(patched)

        assertEquals(2, count)
        assertEquals(originalLen, patched.size)
        val text = String(patched, Charsets.ISO_8859_1)
        assertTrue(text.contains("/data/data/app.pi/files/tmx/usr/lib"))
        assertTrue(text.contains("/data/data/app.pi/files/tmx/usr/bin/sh"))
        assertTrue("Must preserve .termuxam identifier", text.contains("com.termux/files.termuxam"))

        // Tree test: regular file patched, zip skipped, symlink rewritten
        val dir = Files.createTempDirectory("pi-tmx-reloc-test").toFile()
        try {
            val elf = File(dir, "bin/bash").apply {
                parentFile.mkdirs()
                writeBytes(sample)
            }
            val zip = File(dir, "lib/archive.zip").apply {
                parentFile.mkdirs()
                writeBytes("/data/data/com.termux/files/usr".toByteArray(Charsets.US_ASCII))
            }
            val zipBefore = zip.readBytes()
            val linkPath = Paths.get(dir.path, "bin/sh")
            Files.createSymbolicLink(linkPath, Paths.get("/data/data/com.termux/files/usr/bin/bash"))

            val report = TermuxRelocation.relocateTree(dir)
            assertEquals(1, report.filesScanned)
            assertEquals(1, report.filesPatched)
            assertEquals(1, report.symlinksRewritten)
            assertArrayEquals("Zip archive must remain byte-identical", zipBefore, zip.readBytes())
            assertEquals(
                "/data/data/app.pi/files/tmx/usr/bin/bash",
                Files.readSymbolicLink(linkPath).toString(),
            )
            assertEquals(originalLen.toLong(), elf.length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `TermuxEnvironment isolates environment and strips Ubuntu and proot keys`() {
        val paths = TermuxPaths(File("/data/data/app.pi/files"))
        val env = TermuxEnvironment.environment(
            paths = paths,
            extra = mapOf(
                "PROOT_TMP_DIR" to "/bad/proot",
                "TZDIR" to "/usr/share/zoneinfo",
                "NODE_OPTIONS" to "--import=/opt/pi/scandir-fix.mjs",
                "USER_SAFE_VAR" to "kept",
            ),
        )
        assertEquals("/data/data/app.pi/files/tmx/usr", env["PREFIX"])
        assertEquals("/data/data/app.pi/files/tmx/home", env["HOME"])
        assertEquals("termux", env["PI_GUEST_SYSTEM"])
        assertEquals("kept", env["USER_SAFE_VAR"])
        assertFalse(env.containsKey("PROOT_TMP_DIR"))
        assertFalse(env.containsKey("TZDIR"))
        assertFalse(env.containsKey("NODE_OPTIONS"))
        assertEquals(GuestSystem.Ubuntu, GuestSystem.entries.first())
        assertEquals(GuestSystem.Ubuntu, GuestSystem.fromStoredName("Linux"))
        assertEquals(GuestSystem.Termux, GuestSystem.fromStoredName("Termux"))
    }

    @Test
    fun `TermuxBootstrapInstaller installs, relocates, blocks zip-slip, and uninstalls without touching Ubuntu`() {
        val filesDir = Files.createTempDirectory("pi-tmx-install-test").toFile()
        try {
            // Create a sibling Ubuntu marker file to prove uninstall never touches `<files>/pi/`
            val ubuntuMarker = File(filesDir, "pi/runtime/rootfs/etc/os-release").apply {
                parentFile.mkdirs()
                writeText("Ubuntu")
            }

            val zipBytes = buildZip(
                mapOf(
                    "bin/bash" to "#!/data/data/com.termux/files/usr/bin/sh\necho hi\n".toByteArray(),
                    "lib/libtest.so" to "\u007fELF\u0000/data/data/com.termux/files/usr/lib\u0000".toByteArray(),
                    "SYMLINKS.txt" to "/data/data/com.termux/files/usr/bin/bash←bin/sh\n".toByteArray(),
                ),
            )

            val paths = TermuxPaths(filesDir)
            val result = TermuxBootstrapInstaller.installFromZipStream(paths, ByteArrayInputStream(zipBytes))

            assertTrue(TermuxBootstrapInstaller.isInstalled(paths))
            assertEquals(2, result.filesExtracted)
            assertEquals(1, result.symlinksCreated)
            assertEquals(2, result.relocation.filesPatched)
            assertTrue(File(paths.bin, "bash").canExecute())
            assertTrue(File(paths.bin, "bash").readText().contains("/data/data/app.pi/files/tmx/usr/bin/sh"))
            assertEquals(
                "/data/data/app.pi/files/tmx/usr/bin/bash",
                Files.readSymbolicLink(File(paths.bin, "sh").toPath()).toString(),
            )
            assertTrue(paths.aptHookConf.isFile)
            assertTrue(paths.debRelocateHelper.canExecute())

            // Zip-Slip archive must be refused
            val evilZip = buildZip(mapOf("../escaped.txt" to "pwn".toByteArray()))
            var slipBlocked = false
            try {
                TermuxBootstrapInstaller.installFromZipStream(paths, ByteArrayInputStream(evilZip))
            } catch (_: IOException) {
                slipBlocked = true
            }
            assertTrue("Zip-Slip must throw IOException", slipBlocked)
            assertFalse(File(filesDir, "tmx/escaped.txt").exists())

            // Uninstall deletes `<files>/tmx` cleanly and leaves Ubuntu intact
            assertTrue(TermuxBootstrapInstaller.uninstall(paths))
            assertFalse(paths.root.exists())
            assertTrue("Ubuntu rootfs must remain untouched", ubuntuMarker.isFile)
            assertEquals("Ubuntu", ubuntuMarker.readText())
        } finally {
            filesDir.deleteRecursively()
        }
    }


    @Test
    fun `TermuxRelocation relocateDebTree moves data tree and patches ELFs in-place`() {
        val unpacked = Files.createTempDirectory("pi-deb-reloc-test").toFile()
        try {
            val origBin = File(unpacked, "data/data/com.termux/files/usr/bin/node").apply {
                parentFile.mkdirs()
                writeBytes("ELF /data/data/com.termux/files/usr/lib ".toByteArray(Charsets.US_ASCII))
            }
            val origLen = origBin.length()
            val control = File(unpacked, "DEBIAN/postinst").apply {
                parentFile.mkdirs()
                writeText("#!/data/data/com.termux/files/usr/bin/sh\necho ok\n")
            }

            val report = TermuxRelocation.relocateDebTree(unpacked)

            assertFalse(File(unpacked, "data/data/com.termux/files").exists())
            val movedBin = File(unpacked, "data/data/app.pi/files/tmx/usr/bin/node")
            assertTrue("Moved binary must exist under app.pi/files/tmx", movedBin.isFile)
            assertEquals("ELF length must remain invariant", origLen, movedBin.length())
            assertTrue(
                String(movedBin.readBytes(), Charsets.US_ASCII).contains("/data/data/app.pi/files/tmx/usr/lib"),
            )
            assertTrue(control.readText().contains("/data/data/app.pi/files/tmx/usr/bin/sh"))
            assertTrue(report.filesPatched >= 2)
        } finally {
            unpacked.deleteRecursively()
        }
    }

    @Test
    fun `PiPaths dual-system isolation, GuestPathMapping, WorkspaceChoice, and SdkHostLaunch work for Termux`() {
        val filesDir = File("/data/data/app.pi/files")
        val libDir = File("/data/app/app.pi/lib/arm64")

        val ubuntu = PiPaths(filesDir, libDir, systemOverride = GuestSystem.Ubuntu)
        val termux = PiPaths(filesDir, libDir, systemOverride = GuestSystem.Termux)

        assertEquals(File(ubuntu.rootfs, "root/.pi/agent"), ubuntu.agentDir)
        assertEquals(File(filesDir, "tmx/home/.pi/agent"), termux.agentDir)
        assertNotEquals(ubuntu.agentDir, termux.agentDir)
        assertNotEquals(ubuntu.projectsRoot, termux.projectsRoot)

        assertEquals("/root", ubuntu.guestHome())
        assertEquals("/data/data/app.pi/files/tmx/home", termux.guestHome())
        assertEquals("/root/.pi/agent", ubuntu.guestAgentDir())
        assertEquals("/data/data/app.pi/files/tmx/home/.pi/agent", termux.guestAgentDir())
        assertEquals("/root/.pi/device-bridge.json", ubuntu.guestBridgeFile())
        assertEquals("/data/data/app.pi/files/tmx/home/.pi/device-bridge.json", termux.guestBridgeFile())

        val roots = GuestPathRoots(
            rootfs = ubuntu.rootfs.path,
            agentDir = termux.agentDir.path,
            workspaceHost = File(termux.projectsRoot, "default").path,
            storage = "/storage/emulated/0",
        )
        val tmxImage = "/data/data/app.pi/files/tmx/home/projects/default/out.png"
        val mapped = GuestPathMapping.candidates(listOf(tmxImage), roots)
        assertEquals(listOf(tmxImage), mapped)

        assertEquals(
            "demo-app",
            WorkspaceChoice.nameForGuestCwd("/data/data/app.pi/files/tmx/home/projects/demo-app"),
        )
        assertEquals(
            "default",
            WorkspaceChoice.nameForGuestCwd("/data/user/0/app.pi/files/tmx/home/projects/default"),
        )

        val argv = SdkHostLaunch.argv(
            cwd = "/data/data/app.pi/files/tmx/home/projects/default",
            agentDir = termux.termux.canonicalAgentDirPath(),
            piDir = termux.termux.canonicalPiDirPath(),
            entry = termux.termux.canonicalSdkHostEntryPath(),
            node = termux.termux.canonicalNodePath(),
        )
        assertEquals("/data/data/app.pi/files/tmx/usr/bin/node", argv.first())
        assertTrue(argv.contains("--android-extensions"))
        assertTrue(TermuxProvisioner.BOOTSTRAP_MIRRORS_CN.size >= 4)
        assertTrue(TermuxProvisioner.APT_MIRRORS_CN.size >= 4)
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `ActiveSystemLayout polymorphically resolves Ubuntu vs Termux without caller branches`() {
        val filesDir = File("/data/data/app.pi/files")
        val libDir = File("/data/app/app.pi/lib/arm64")

        val ubuntuLayout = PiPaths(filesDir, libDir, systemOverride = GuestSystem.Ubuntu).layout()
        val termuxLayout = PiPaths(filesDir, libDir, systemOverride = GuestSystem.Termux).layout()

        assertTrue(ubuntuLayout is UbuntuSystemLayout)
        assertTrue(termuxLayout is TermuxSystemLayout)
        assertEquals("/root", ubuntuLayout.guestHome)
        assertEquals("/data/data/app.pi/files/tmx/home", termuxLayout.guestHome)
        assertEquals("/opt/node/bin/node", ubuntuLayout.guestNode)
        assertEquals("/data/data/app.pi/files/tmx/usr/bin/node", termuxLayout.guestNode)
        assertEquals(null, ubuntuLayout.nativeCommandPlan("echo hi", "/root", emptyMap()))
        assertNotEquals(null, termuxLayout.nativeCommandPlan("echo hi", termuxLayout.guestHome, emptyMap()))
    }

    @Test
    fun `GuestPathMapping expands tilde per active system and isolates ubuntuAgentDir from Termux`() {
        val termuxRoots = GuestPathRoots(
            rootfs = "/data/data/app.pi/files/pi/runtime/rootfs",
            agentDir = "/data/data/app.pi/files/tmx/home/.pi/agent",
            workspaceHost = "/data/data/app.pi/files/tmx/home/projects/demo",
            storage = "/storage/emulated/0",
            homeHost = "/data/data/app.pi/files/tmx/home",
            ubuntuAgentDir = "/data/data/app.pi/files/pi/runtime/rootfs/root/.pi/agent",
        )
        val tildeCandidates = GuestPathMapping.candidates(listOf("~/clip.mp4"), termuxRoots)
        assertEquals("/data/data/app.pi/files/tmx/home/clip.mp4", tildeCandidates.first())

        val ubuntuAgentCandidates = GuestPathMapping.candidates(listOf("/root/.pi/agent/settings.json"), termuxRoots)
        assertEquals("/data/data/app.pi/files/pi/runtime/rootfs/root/.pi/agent/settings.json", ubuntuAgentCandidates.first())
        assertFalse(ubuntuAgentCandidates.any { "/tmx/" in it })

        val endpoints = app.pi.bridge.DeviceBridgeRouter.ENDPOINTS
        assertTrue("/app/media/analyze_audio" in endpoints)
        assertTrue("/app/media/contact_sheet" in endpoints)
        assertTrue("/app/media/scene_cuts" in endpoints)
    }

    @Test
    fun `TermuxPaths and TermuxRelocation relocate BOTH files and cache 16-byte markers and write apt conf`() {
        assertEquals(16, TermuxPaths.ORIGINAL_CACHE_MARKER.length)
        assertEquals(16, TermuxPaths.targetCacheMarkerFor("app.pi").length)
        assertEquals("app.pi/cache/tmx", TermuxPaths.targetCacheMarkerFor("app.pi"))

        val base = Files.createTempDirectory("pi-tmx-dual-marker").toFile()
        try {
            val filesDir = File(base, "files").apply { mkdirs() }
            val cacheDir = File(base, "cache").apply { mkdirs() }
            val paths = TermuxPaths(filesDir = filesDir, cacheDir = cacheDir)
            paths.verifyRelocationInvariant()
            paths.prepareSkeleton()

            assertTrue("apt archives partial dir must exist", paths.aptArchivesPartialDir.isDirectory)
            assertTrue("apt lists partial dir must exist", paths.aptListsPartialDir.isDirectory)
            assertTrue("dpkg updates dir must exist", paths.dpkgUpdatesDir.isDirectory)
            assertEquals(File(cacheDir, "tmx/apt/archives"), paths.aptArchivesDir)

            // Dual-marker ELF byte patching (files + cache in the same binary, zero length drift)
            val aptBinary = (
                "ELF /data/data/com.termux/files/usr/etc/apt " +
                    "/data/data/com.termux/cache/apt/archives/partial " +
                    "com.termux/files.termuxam "
                ).toByteArray(Charsets.ISO_8859_1)
            val originalLen = aptBinary.size
            val patched = aptBinary.copyOf()
            val count = TermuxRelocation.patchBytesInPlace(patched)
            assertEquals(2, count)
            assertEquals(originalLen, patched.size)
            val patchedStr = String(patched, Charsets.ISO_8859_1)
            assertTrue(patchedStr.contains("/data/data/app.pi/files/tmx/usr/etc/apt"))
            assertTrue(patchedStr.contains("/data/data/app.pi/cache/tmx/apt/archives/partial"))
            assertFalse(patchedStr.contains("com.termux/cache"))
            assertTrue(patchedStr.contains("com.termux/files.termuxam"))

            // writeAptConf & installAptRelocationHook
            TermuxRelocation.installAptRelocationHook(paths)
            assertTrue("apt.conf must be created", paths.aptConfFile.isFile)
            val aptConf = paths.aptConfFile.readText()
            assertTrue(aptConf.contains("Dir::Cache \"${paths.canonicalCacheRootPath()}/apt\";"))
            assertTrue(aptConf.contains("Dir::Cache::archives \"archives\";"))
            assertFalse("apt.conf must not reference com.termux", aptConf.contains("com.termux/"))

            val helper = paths.debRelocateHelper.readText()
            assertTrue("Hook script must relocate com.termux/cache too", helper.contains("com.termux/cache"))
            assertTrue("Hook script must relocate to app.pi/cache/tmx", helper.contains("app.pi/cache/tmx"))

            // relocateDebTree moves both data/data/com.termux/files and data/data/com.termux/cache
            val debDir = File(base, "unpacked-deb")
            val debFile = File(debDir, "data/data/com.termux/files/usr/bin/demo").apply {
                parentFile.mkdirs()
                writeText("#!/data/data/com.termux/files/usr/bin/sh\nCACHE=/data/data/com.termux/cache/apt\n")
            }
            val debCacheFile = File(debDir, "data/data/com.termux/cache/apt/keep").apply {
                parentFile.mkdirs()
                writeText("ok")
            }
            TermuxRelocation.relocateDebTree(debDir)
            assertFalse(debFile.exists())
            assertFalse(debCacheFile.exists())
            val movedBin = File(debDir, "data/data/app.pi/files/tmx/usr/bin/demo")
            val movedCache = File(debDir, "data/data/app.pi/cache/tmx/apt/keep")
            assertTrue(movedBin.isFile)
            assertTrue(movedCache.isFile)
            assertTrue(movedBin.readText().contains("/data/data/app.pi/cache/tmx/apt"))
            assertFalse(movedBin.readText().contains("com.termux"))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `DualSystemSwitchState keeps committed system intact until target reaches Ready`() {
        val initial = DualSystemSwitchState(committedSystem = GuestSystem.Ubuntu)
        assertEquals(GuestSystem.Ubuntu, initial.targetSystem)
        assertFalse(initial.isSwitching)

        // Switching Ubuntu -> Termux leaves committedSystem = Ubuntu untouched!
        val switching = initial.beginSwitch(GuestSystem.Termux)
        assertEquals(GuestSystem.Ubuntu, switching.committedSystem)
        assertEquals(GuestSystem.Termux, switching.pendingSystem)
        assertEquals(GuestSystem.Termux, switching.targetSystem)
        assertTrue(switching.isSwitching)

        // Failure on Termux offers instant return to Ubuntu (isReturnFromSwitch = true)
        val fallback = switching.fallbackCandidate(
            failedSystem = GuestSystem.Termux,
            ubuntuReady = true,
            termuxReady = false,
            termuxSupported = true,
        )
        assertNotEquals(null, fallback)
        assertEquals(GuestSystem.Ubuntu, fallback!!.system)
        assertTrue(fallback.isReturnFromSwitch)
        assertTrue(fallback.isAlreadyReady)

        // Falling back clears pendingSystem without bricking
        val rolledBack = switching.fallbackTo(GuestSystem.Ubuntu)
        assertEquals(GuestSystem.Ubuntu, rolledBack.committedSystem)
        assertEquals(null, rolledBack.pendingSystem)
        assertFalse(rolledBack.isSwitching)

        // Only commitReady() promotes Termux to committedSystem
        val committed = switching.commitReady()
        assertEquals(GuestSystem.Termux, committed.committedSystem)
        assertEquals(null, committed.pendingSystem)
        assertFalse(committed.isSwitching)

        // First-install Termux failure still offers Ubuntu offline fallback
        val firstInstall = DualSystemSwitchState(
            committedSystem = GuestSystem.Ubuntu,
            pendingSystem = GuestSystem.Termux,
            hasCommittedInitialChoice = false,
        )
        val firstFallback = firstInstall.fallbackCandidate(
            failedSystem = GuestSystem.Termux,
            ubuntuReady = false,
            termuxReady = false,
            termuxSupported = true,
        )
        assertEquals(GuestSystem.Ubuntu, firstFallback?.system)
    }

    @Test
    fun `EngineFailureClassify produces clean dual-system copy without raw markdown or cross-system jargon`() {
        val tmxNet = EngineFailureClassify.provisioning(
            system = GuestSystem.Termux,
            message = "Termux 环境准备失败",
            detail = "所有 Termux 软件源镜像同步失败",
            cause = TermuxProvisioner.TermuxProvisionException(
                stage = TermuxProvisioner.ProvisionStage.Toolchain,
                reason = TermuxProvisioner.FailureReason.NetworkMirror,
                message = "mirror timeout",
            ),
        )
        assertEquals(EngineFailureKind.NetworkMirror, tmxNet.kind)
        assertEquals(GuestSystem.Termux, tmxNet.system)
        assertEquals(RetryMode.Plain, tmxNet.retryMode(repairAttempted = false))

        val tmxToolchain = EngineFailureClassify.provisioning(
            system = GuestSystem.Termux,
            message = "Termux 环境准备失败",
            detail = "dpkg-deb failed",
            cause = TermuxProvisioner.TermuxProvisionException(
                stage = TermuxProvisioner.ProvisionStage.Toolchain,
                reason = TermuxProvisioner.FailureReason.ToolchainRelocation,
                message = "dpkg-deb failed",
            ),
        )
        assertEquals(EngineFailureKind.TermuxToolchain, tmxToolchain.kind)

        val tmxStorage = EngineFailureClassify.provisioning(
            system = GuestSystem.Termux,
            message = "存储空间不足",
            detail = "ENOSPC",
            cause = TermuxProvisioner.TermuxProvisionException(
                stage = TermuxProvisioner.ProvisionStage.Preflight,
                reason = TermuxProvisioner.FailureReason.InsufficientStorage,
                message = "not enough space",
            ),
        )
        assertEquals(EngineFailureKind.InsufficientStorage, tmxStorage.kind)
        assertEquals(null, tmxStorage.secondaryAction)
        assertFalse(tmxStorage.rebuildOffered)

        val ubuntuRuntime = EngineFailureClassify.provisioning(
            system = GuestSystem.Ubuntu,
            message = "Ubuntu 运行时解包失败",
            detail = "tree audit failed",
            cause = RuntimeProvisioner.ProvisioningException(
                message = "missing /bin/bash",
                failureKind = RuntimeProvisioner.FailureKind.TreeAuditFailed,
            ),
        )
        assertEquals(EngineFailureKind.UbuntuRuntime, ubuntuRuntime.kind)
        assertEquals(RetryMode.Repair, ubuntuRuntime.retryMode(repairAttempted = false))
        assertEquals(RetryMode.Plain, ubuntuRuntime.retryMode(repairAttempted = true))
        assertTrue(ubuntuRuntime.rebuildOffered)

        val oom = EngineFailureClassify.exit(
            exitCode = 134,
            stderr = "FATAL ERROR: JavaScript heap out of memory",
            detail = "exit 134",
            system = GuestSystem.Termux,
        )
        assertEquals(EngineFailureKind.OutOfMemory, oom.kind)
        assertEquals(GuestSystem.Termux, oom.system)
        assertEquals(null, oom.secondaryAction)

        // Invariant: ZERO raw Markdown `**` in any rendered failure text, and Termux never mentions 容器 / 易失树
        val allFailures = listOf(tmxNet, tmxToolchain, tmxStorage, ubuntuRuntime, oom)
        for (f in allFailures) {
            val allText = listOfNotNull(f.title, f.explanation, f.footnote, f.primaryActionLabel, f.secondaryAction?.label).joinToString(" ")
            assertFalse("Raw Markdown ** must not appear in UI copy: $allText", allText.contains("**"))
            if (f.system == GuestSystem.Termux) {
                assertFalse("Termux failure must not mention 容器: $allText", allText.contains("容器"))
                assertFalse("Termux failure must not mention 易失树: $allText", allText.contains("易失树"))
            }
        }
    }

    @Test
    fun `relocateDebTree normalizes DEBIAN directory and maintainer script permissions for dpkg-deb`() {
        val unpacked = Files.createTempDirectory("pi-deb-perm-test").toFile()
        try {
            val debianDir = File(unpacked, "DEBIAN").apply { mkdirs() }
            val preinst = File(debianDir, "preinst").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/sh\nexit 0\n")
            }
            val postinst = File(debianDir, "postinst").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/sh\nexit 0\n")
            }
            val control = File(debianDir, "control").apply {
                writeText("Package: nodejs-lts\nVersion: 24.23.0\n")
            }
            // Simulate upstream 0644 maintainer script + Android 0077 umask on DEBIAN/
            Files.setPosixFilePermissions(debianDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(preinst.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            Files.setPosixFilePermissions(postinst.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(control.toPath(), PosixFilePermissions.fromString("rw-------"))

            TermuxRelocation.relocateDebTree(unpacked)

            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(debianDir.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(preinst.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(postinst.toPath())))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(control.toPath())))
            assertTrue(preinst.readText().contains("/data/data/app.pi/files/tmx/usr/bin/sh"))
        } finally {
            unpacked.deleteRecursively()
        }
    }

    @Test
    fun `TermuxProvisioner installs relocated debs via dpkg rather than apt-get --no-download`() {
        val cmd = TermuxProvisioner.buildOfflineDebInstallCommand(
            listOf(
                File("/data/user/0/app.pi/cache/tmx/apt/archives/nodejs-lts_24.23.0_aarch64.deb"),
                File("/data/user/0/app.pi/cache/tmx/apt/archives/git_2.49.0_aarch64.deb"),
            ),
        )
        assertFalse("Must not use apt-get --no-download on repacked debs", cmd.contains("apt-get"))
        assertTrue(cmd.contains("dpkg --force-confdef --force-confnew -i "))
        assertTrue(cmd.contains("/data/data/app.pi/cache/tmx/apt/archives/nodejs-lts_24.23.0_aarch64.deb"))
        assertTrue(cmd.contains("/data/data/app.pi/cache/tmx/apt/archives/git_2.49.0_aarch64.deb"))
        assertTrue(cmd.endsWith("dpkg --configure -a"))
    }

    @Test
    fun `normalizePrefixPermissions repairs 0600 binaries, 0711 bash, shared libs, and bin symlink targets`() {
        val prefix = Files.createTempDirectory("pi-tmx-perm-heal").toFile()
        try {
            val binDir = File(prefix, "bin").apply { mkdirs() }
            val libDir = File(prefix, "lib").apply { mkdirs() }
            val npmBinDir = File(prefix, "lib/node_modules/npm/bin").apply { mkdirs() }

            val bash = File(binDir, "bash").apply { writeText("#!/bin/sh\n") }
            val node = File(binDir, "node").apply { writeText("#!/bin/sh\n") }
            val git = File(binDir, "git").apply { writeText("#!/bin/sh\n") }
            val libicu = File(libDir, "libicudata.so.79.1").apply { writeText("ELF") }
            val npmCli = File(npmBinDir, "npm-cli.js").apply { writeText("#!/usr/bin/env node\n") }
            val npmLink = File(binDir, "npm")
            Files.createSymbolicLink(npmLink.toPath(), java.nio.file.Paths.get("../lib/node_modules/npm/bin/npm-cli.js"))

            // Simulate the exact broken state from legacy prebuilt unpack + Android 0077 umask:
            // dirs=0700, bash=0711, node/git/libicu/npm-cli.js=0600.
            Files.setPosixFilePermissions(binDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(bash.toPath(), PosixFilePermissions.fromString("rwx--x--x"))
            Files.setPosixFilePermissions(node.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(git.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(libicu.toPath(), PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(npmCli.toPath(), PosixFilePermissions.fromString("rw-------"))

            val count = TermuxRelocation.normalizePrefixPermissions(prefix)
            assertTrue(count >= 7)

            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(binDir.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(bash.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(node.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(git.toPath())))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(npmCli.toPath())))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(libicu.toPath())))
            assertTrue(Files.isSymbolicLink(npmLink.toPath()))
        } finally {
            prefix.deleteRecursively()
        }
    }
}
