package app.pi.bridge

import android.content.Context
import android.util.Base64
import app.pi.bridge.studio.PiStudioEngine
import app.pi.runtime.ActiveSystemLayout
import app.pi.runtime.PiPaths
import app.pi.runtime.termux.GuestSystem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Lifecycle owner of the device bridge.
 *
 * **The single call the app has to make is [start].** Everything else — minting the
 * token, publishing it where the guest can read it (for both Ubuntu PRoot and native
 * Termux layouts), staging the native `pimedia` CLI + builtin media skills, and
 * binding the loopback socket — hangs off that.
 */
object DeviceBridgeController {

    /** JSON published for the guest extension. */
    private const val TOKEN_FILE_NAME = "device-bridge.json"

    /** Guest-visible location inside the rootfs. */
    const val GUEST_TOKEN_FILE = "/root/.pi/device-bridge.json"

    private const val MEDIA_ASSETS_ROOT = "pi-media-v2"
    private const val MEDIA_V4_STAMP_NAME = ".pi-media-v4.stamp"
    private const val MEDIA_V4_STAMP_VALUE = "v4.5.0"

    private val CORE_MEDIA_SKILLS: List<String> = listOf(
        "android-media",
        "hyperframes",
        "hyperframes-registry",
        "media-audio-sfx",
        "reverse-any-video",
    )

    private val RETIRED_MEDIA_SKILLS: List<String> = listOf(
        "slideshow",
        "style-sampling",
    )

    private val stageExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(
            {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                r.run()
            },
            "PiMediaAssetsStage",
        ).apply { isDaemon = true }
    }

    @Volatile
    private var server: DeviceBridgeHttpServer? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var token: String? = null

    @Volatile
    private var auditLog: DeviceAuditLog? = null

    @Volatile
    private var lastReport = "未启动"

    @Volatile
    private var lastUnpaired: String? = null

    fun lastUnpairedReport(): String? = lastUnpaired

    fun store(context: Context): DeviceCapabilityStore = DeviceCapabilityStore.get(context)

    fun isRunning(): Boolean = server?.isRunning() == true

    fun currentToken(): String? = token

    fun auditLogPath(): String? = auditLog?.path

    /** Raw JSON lines, for `/app/audit` and the model. */
    fun auditTail(lines: Int): List<String> = auditLog?.tail(lines) ?: emptyList()

    /** One-line-per-request rendering for the diagnostics card. */
    fun auditPrettyTail(lines: Int): List<String> = auditLog?.prettyTail(lines) ?: emptyList()

    @Synchronized
    fun start(context: Context): String {
        val appContext = context.applicationContext
        appContextRef = appContext
        stop()

        val paths = PiPaths(
            filesDir = appContext.filesDir,
            nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
        )
        val log = DeviceAuditLog(File(paths.home, "device-bridge-audit.log"))
        auditLog = log
        lastUnpaired = log.lastUnpaired()

        DeviceWorkspace.refresh(appContext)

        val minted = mintToken()
        token = minted

        // Stage pimedia CLI + 7 SKILL.md entry files synchronously (<5ms) for all ready layouts,
        // then unpack heavy presets/registry/SFX asynchronously so cold-start stays instant.
        runCatching { stageMediaCliAndSkills(appContext, paths) }

        publishTokenFile(appContext, paths, minted)

        val router = DeviceBridgeRouter(
            context = appContext,
            port = DeviceBridgeRouter.DEFAULT_PORT,
            tokenFileLabelProvider = { paths.layout().guestBridgeFile },
            auditLog = log,
        )
        val http = DeviceBridgeHttpServer(
            port = DeviceBridgeRouter.DEFAULT_PORT,
            token = minted,
            handler = { request -> router.route(request) },
            audit = { event -> log.record(event) },
        )
        return try {
            http.start()
            server = http
            lastReport = "已监听 127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT}"
            lastReport
        } catch (error: Exception) {
            lastReport = "启动失败：${error::class.java.simpleName}: ${error.message}"
            lastReport
        }
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        runCatching { MediaJobManager.cancelAllActive() }
        runCatching { HeadlessBrowserEngine.closeAllSessions() }
        appContextRef?.let { ctx ->
            runCatching { PiStudioEngine.trimMemory(ctx, aggressive = true) }
        }
        lastReport = "已停止"
    }

    fun statusReport(): String = lastReport

    /** A snapshot for the diagnostics card: no token, only facts. */
    fun diagnostics(context: Context): JSONObject {
        val store = DeviceCapabilityStore.get(context)
        val activeTokenFile = PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        ).layout().guestBridgeFile
        return JSONObject().apply {
            put("running", isRunning())
            put("port", DeviceBridgeRouter.DEFAULT_PORT)
            put("status", lastReport)
            put("tokenFile", activeTokenFile)
            put("tokenPresent", token != null)
            put("auditLogPath", auditLog?.path ?: "")
            put("agslSupported", store.supportsAgsl())
            put("mediaReadGranted", store.hasMediaReadPermission())
            val usableCapIds = store.states().filter { it.usable }.map { it.capability.id }
            val activeSkills = resolveSkillNamesForCapabilities(store.isExtensionEnabled(), usableCapIds)
            put("extensionEnabled", store.isExtensionEnabled())
            put("activeSkills", JSONArray(activeSkills))
            val caps = JSONArray()
            for (state in store.states()) {
                caps.put(
                    JSONObject()
                        .put("id", state.capability.id)
                        .put("enabled", state.enabled)
                        .put("sessionDisabled", !state.enabledForSession)
                        .put("usable", state.usable)
                        .put("reason", state.reason ?: JSONObject.NULL),
                )
            }
            put("capabilities", caps)
        }
    }

    /**
     * Start the bridge when the built-in extension master switch is ON, or stop it completely
     * (0 sockets, 0 background staging, 0 token exposure) when the master switch is OFF.
     */
    @Synchronized
    fun syncLifecycle(context: Context) {
        val appContext = context.applicationContext
        val store = DeviceCapabilityStore.get(appContext)
        if (store.isExtensionEnabled()) {
            if (!isRunning()) {
                start(appContext)
            } else {
                // Re-stage CLI & skills for newly provisioned or switched guest systems
                // (e.g., booting Ubuntu first and later installing/switching to Termux).
                // Fast-paths in <2ms when stamp and wrapper already match.
                val paths = PiPaths(
                    filesDir = appContext.filesDir,
                    nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
                )
                runCatching { stageMediaCliAndSkills(appContext, paths) }
                refreshTokenSnapshot(appContext)
            }
        } else {
            val hadServer = isRunning() || token != null
            stop()
            token = null
            lastReport = "未启动（内置设备扩展已关闭）"
            if (hadServer) {
                // Overwrite any previously published token snapshot with disabled state so any
                // still-running guest session immediately sees 0 usable capabilities & 0 skills.
                val paths = PiPaths(
                    filesDir = appContext.filesDir,
                    nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
                )
                runCatching { publishDisabledTokenFile(appContext, paths) }
            }
        }
    }

    /**
     * Re-publish `device-bridge.json` with the latest `usableCapabilities` snapshot while keeping
     * the active bearer token unchanged. Keeps `/reload` and new sessions in sync with UI toggles
     * at 0 HTTP cost without restarting the HTTP bridge.
     */
    @Synchronized
    fun refreshTokenSnapshot(context: Context) {
        val appContext = context.applicationContext
        val store = DeviceCapabilityStore.get(appContext)
        if (!store.isExtensionEnabled()) {
            if (isRunning() || token != null) {
                syncLifecycle(appContext)
            }
            return
        }
        val currentToken = token ?: return
        val paths = PiPaths(
            filesDir = appContext.filesDir,
            nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
        )
        runCatching { publishTokenFile(appContext, paths, currentToken) }
    }

    // ------------------------------------------------------------- internals ----

    private fun mintToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /**
     * Pure capability-to-skill binding (single source of truth):
     * - `video_engine` usable -> all 5 bundled media/HyperFrames skills
     * - `media_library` usable alone -> `android-media` only (1 skill)
     * - `shizuku_shell` / `gpu_renderer` alone or extension off -> 0 skills (0 prompt tokens)
     */
    internal fun resolveSkillNamesForCapabilities(
        extensionEnabled: Boolean,
        usableCaps: Collection<String>,
    ): List<String> {
        if (!extensionEnabled) return emptyList()
        return when {
            DeviceCapability.VideoEngine.id in usableCaps -> CORE_MEDIA_SKILLS
            DeviceCapability.MediaLibrary.id in usableCaps -> listOf("android-media")
            else -> emptyList()
        }
    }

    private fun buildTokenPayload(
        context: Context,
        token: String,
        usableCaps: List<String>,
        guestAgentDir: String,
    ): String {
        val store = DeviceCapabilityStore.get(context)
        val extensionEnabled = store.isExtensionEnabled()
        val effectiveCaps = if (extensionEnabled) usableCaps else emptyList()
        val skillsRoot = "$guestAgentDir/.builtin-skills"
        val explicitSkillPaths = resolveSkillNamesForCapabilities(extensionEnabled, effectiveCaps)
            .map { "$skillsRoot/$it/SKILL.md" }
        return JSONObject().apply {
            put("service", "pi-android-device-bridge")
            put("version", DeviceBridgeRouter.BRIDGE_VERSION)
            put("port", DeviceBridgeRouter.DEFAULT_PORT)
            put("token", token)
            put("packageName", context.packageName)
            put("createdAt", System.currentTimeMillis())
            put("extensionEnabled", extensionEnabled)
            put("usableCapabilities", JSONArray(effectiveCaps))
            put("skillsDir", skillsRoot)
            put("skillPaths", JSONArray(explicitSkillPaths))
            put("endpoints", JSONArray(DeviceBridgeRouter.ENDPOINTS))
        }.toString(2)
    }

    private fun publishDisabledTokenFile(context: Context, paths: PiPaths) {
        val writtenPaths = LinkedHashSet<String>()
        fun writeIfExists(target: File, guestAgentDir: String) {
            if (!writtenPaths.add(target.absolutePath)) return
            if (!target.isFile) return
            val payload = buildTokenPayload(context, token = "", usableCaps = emptyList(), guestAgentDir = guestAgentDir)
            app.pi.packages.PiConfigFiles.write(target, payload, mode600 = true)
        }
        val activeLayout = paths.layout()
        writeIfExists(File(paths.agentDir, TOKEN_FILE_NAME), activeLayout.guestAgentDir)
        for (sysLayout in paths.allLayouts()) {
            for (candidate in sysLayout.bridgeTokenFiles()) {
                writeIfExists(candidate, sysLayout.guestAgentDir)
            }
        }
    }

    /**
     * Publish the token JSON to every place the guest might look, tailored per layout so both
     * Ubuntu PRoot and native Termux discover their own exact `skillPaths`.
     */
    private fun publishTokenFile(context: Context, paths: PiPaths, token: String): String {
        val usableCaps = runCatching {
            DeviceCapabilityStore.get(context).states().filter { it.usable }.map { it.capability.id }
        }.getOrDefault(emptyList())

        val written = mutableListOf<String>()
        val writtenPaths = LinkedHashSet<String>()

        fun writeTarget(target: File, payload: String) {
            if (!writtenPaths.add(target.absolutePath)) return
            if (app.pi.packages.PiConfigFiles.write(target, payload, mode600 = true)) {
                written.add(target.absolutePath)
            }
        }

        val activeLayout = paths.layout()
        writeTarget(
            File(paths.agentDir, TOKEN_FILE_NAME),
            buildTokenPayload(context, token, usableCaps, activeLayout.guestAgentDir),
        )
        for (sysLayout in paths.allLayouts()) {
            val payload = buildTokenPayload(context, token, usableCaps, sysLayout.guestAgentDir)
            for (candidate in sysLayout.bridgeTokenFiles()) {
                writeTarget(candidate, payload)
            }
        }

        if (written.isEmpty()) {
            lastReport = "无法写入 token 文件（运行时尚未解包）"
        }
        return if (written.isEmpty()) "未写入" else written.joinToString(", ")
    }

    private fun stageMediaCliAndSkills(appContext: Context, paths: PiPaths) {
        val assets = appContext.assets
        val layoutsToStage = paths.allLayouts().filter { layout ->
            layout.isRuntimeReady() || layout.hostAgentDir.isDirectory || layout.hostAgentDir.parentFile?.isDirectory == true
        }
        if (layoutsToStage.isEmpty()) return

        val pendingHeavyLayouts = ArrayList<ActiveSystemLayout>()
        for (layout in layoutsToStage) {
            val skillsRoot = File(layout.hostAgentDir, ".builtin-skills")
            val stampFile = File(skillsRoot, MEDIA_V4_STAMP_NAME)
            val stampMatches = stampFile.isFile && runCatching { stampFile.readText().trim() == MEDIA_V4_STAMP_VALUE }.getOrDefault(false)

            // 1. Synchronously ensure pimedia.mjs + fixed-interpreter native CLI wrapper (<2ms).
            // Always content-verify pimedia.mjs (45 KB, <1ms) so upgrades never leave a stale CLI
            // behind even if the skills stamp matches.
            val bridgeDir = File(layout.hostAgentDir, ".bridge")
            val scriptHostFile = File(bridgeDir, "pimedia.mjs")
            syncAssetFileIfChanged(assets, "$MEDIA_ASSETS_ROOT/pimedia.mjs", scriptHostFile)
            if (scriptHostFile.isFile) {
                runCatching { scriptHostFile.setReadable(true, false) }
            }
            val binDir = layout.hostFdFile.parentFile
            var canonicalWrapper: File? = null
            if (binDir != null && (binDir.isDirectory || binDir.mkdirs())) {
                val wrapperFile = File(binDir, "pimedia")
                canonicalWrapper = wrapperFile
                val wrapperBody = buildPimediaWrapperScript(layout)
                val isSymlink = runCatching {
                    Files.isSymbolicLink(wrapperFile.toPath()) ||
                        wrapperFile.canonicalFile != File(binDir.canonicalFile, wrapperFile.name)
                }.getOrDefault(false)
                val needsWrite = isSymlink ||
                    !wrapperFile.isFile ||
                    !wrapperFile.canExecute() ||
                    runCatching { wrapperFile.readText() != wrapperBody }.getOrDefault(true)
                if (needsWrite) {
                    // Unlink first so stale/dangling symlinks from older releases are replaced instead of followed.
                    runCatching { wrapperFile.delete() }
                    wrapperFile.writeText(wrapperBody, Charsets.UTF_8)
                    wrapperFile.setReadable(true, false)
                    wrapperFile.setExecutable(true, false)
                }
            }
            cleanupLegacyPimediaShadows(layout, canonicalWrapper)

            // 2. Synchronously stage the 5 SKILL.md entry files (<3ms) so discovery never misses them
            for (skill in CORE_MEDIA_SKILLS) {
                val dst = File(skillsRoot, "$skill/SKILL.md")
                if (!stampMatches || !dst.isFile) {
                    copyAssetFile(assets, "$MEDIA_ASSETS_ROOT/skills/$skill/SKILL.md", dst)
                }
            }

            if (!stampMatches) {
                pendingHeavyLayouts.add(layout)
            }
        }

        if (pendingHeavyLayouts.isNotEmpty()) {
            stageExecutor.submit {
                for (layout in pendingHeavyLayouts) {
                    runCatching {
                        val skillsRoot = File(layout.hostAgentDir, ".builtin-skills")
                        for (retired in RETIRED_MEDIA_SKILLS) {
                            File(skillsRoot, retired).deleteRecursively()
                        }
                        copyAssetTree(assets, "$MEDIA_ASSETS_ROOT/skills", skillsRoot)
                        File(skillsRoot, MEDIA_V4_STAMP_NAME).writeText(MEDIA_V4_STAMP_VALUE, Charsets.UTF_8)
                    }
                }
            }
        }
    }

    private fun syncAssetFileIfChanged(
        assets: android.content.res.AssetManager,
        assetPath: String,
        destFile: File,
    ) {
        runCatching {
            val expected = assets.open(assetPath).use { it.readBytes() }
            syncBytesIfChanged(expected, destFile)
        }
    }

    internal fun syncBytesIfChanged(expected: ByteArray, destFile: File): Boolean {
        val matches = destFile.isFile &&
            destFile.length() == expected.size.toLong() &&
            runCatching { destFile.readBytes().contentEquals(expected) }.getOrDefault(false)
        if (matches) return false
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, ".${destFile.name}.tmp")
        FileOutputStream(tmp).use { output ->
            output.write(expected)
        }
        if (!tmp.renameTo(destFile)) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
        runCatching { destFile.setReadable(true, false) }
        return true
    }

    /**
     * Removes any stale `pimedia` shadow script/symlink left in legacy directories
     * (e.g. `~/.pi/agent/bin/pimedia`, `~/.local/bin/pimedia`) that could shadow the
     * canonical wrapper on `PATH` and expose an outdated CLI or `#!/usr/bin/env node` shebang.
     */
    internal fun cleanupLegacyPimediaShadows(layout: ActiveSystemLayout, canonicalWrapper: File?) {
        val canonicalPath = runCatching { canonicalWrapper?.canonicalPath }.getOrNull()
        val candidates = listOf(
            File(layout.hostAgentDir, "bin/pimedia"),
            File(layout.hostHome, ".local/bin/pimedia"),
            File(layout.hostHome, "bin/pimedia"),
        )
        for (candidate in candidates) {
            runCatching {
                val isSymlink = Files.isSymbolicLink(candidate.toPath())
                if (!candidate.exists() && !isSymlink) return@runCatching
                val candCanon = runCatching { candidate.canonicalPath }.getOrNull()
                if (canonicalPath != null && candCanon == canonicalPath) return@runCatching
                val isLegacyPiScript = if (isSymlink && !candidate.exists()) {
                    true
                } else {
                    val head = candidate.takeIf { it.isFile }?.let { f ->
                        runCatching {
                            f.inputStream().use { ins ->
                                val buf = ByteArray(2048)
                                val n = ins.read(buf)
                                if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                            }
                        }.getOrNull()
                    }.orEmpty()
                    head.contains("pimedia.mjs") || head.contains("device-bridge.json") || head.contains("Pi Android")
                }
                if (isLegacyPiScript) {
                    candidate.delete()
                }
            }
        }
    }

    private fun copyAssetFile(assets: android.content.res.AssetManager, assetPath: String, destFile: File) {
        runCatching {
            destFile.parentFile?.mkdirs()
            val tmp = File(destFile.parentFile, ".${destFile.name}.tmp")
            assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, 16 * 1024)
                }
            }
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun copyAssetTree(assets: android.content.res.AssetManager, assetDir: String, destDir: File) {
        val entries = runCatching { assets.list(assetDir) }.getOrNull() ?: return
        if (entries.isEmpty()) {
            copyAssetFile(assets, assetDir, destDir)
            return
        }
        destDir.mkdirs()
        for (child in entries) {
            val childAsset = "$assetDir/$child"
            val childDest = File(destDir, child)
            val grandChildren = runCatching { assets.list(childAsset) }.getOrNull()
            if (grandChildren != null && grandChildren.isNotEmpty()) {
                copyAssetTree(assets, childAsset, childDest)
            } else {
                copyAssetFile(assets, childAsset, childDest)
            }
        }
    }

    internal fun buildPimediaWrapperScript(layout: ActiveSystemLayout): String {
        val shellPath = when (layout.system) {
            GuestSystem.Ubuntu -> "/bin/sh"
            GuestSystem.Termux -> {
                val prefix = layout.guestNode.substringBeforeLast("/bin/", missingDelimiterValue = "")
                val hostBinDir = layout.hostFdFile.parentFile
                val hasHostSh = hostBinDir != null && File(hostBinDir, "sh").exists()
                val termuxSh = if (prefix.isNotEmpty()) "$prefix/bin/sh" else ""
                if (termuxSh.isNotEmpty() && (hasHostSh || File(termuxSh).exists())) termuxSh else "/system/bin/sh"
            }
        }
        return buildPimediaWrapperScript(
            shellPath = shellPath,
            guestNode = layout.guestNode,
            guestScriptPath = "${layout.guestAgentDir}/.bridge/pimedia.mjs",
        )
    }

    internal fun buildPimediaWrapperScript(
        shellPath: String,
        guestNode: String,
        guestScriptPath: String,
    ): String = "#!$shellPath\nexec \"$guestNode\" \"$guestScriptPath\" \"\$@\"\n"

    internal fun buildVanillaCliPiScript(guestCli: String): String =
        "#!/bin/bash\nexec /opt/node/bin/node $guestCli \"\$@\"\n"
}
