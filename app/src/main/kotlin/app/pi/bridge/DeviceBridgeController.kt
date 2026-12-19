package app.pi.bridge

import android.content.Context
import android.util.Base64
import app.pi.bridge.studio.PiStudioEngine
import app.pi.runtime.ActiveSystemLayout
import app.pi.runtime.PiPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * Lifecycle owner of the device bridge.
 *
 * **The single call the app has to make is [start].** Everything else — minting the
 * token, publishing it where the guest can read it (for both Ubuntu PRoot and native
 * Termux layouts), syncing the immutable system-layer [BuiltinMediaStore], and
 * binding the loopback socket — hangs off that.
 */
object DeviceBridgeController {

    /** JSON published for the guest extension. */
    private const val TOKEN_FILE_NAME = "device-bridge.json"

    /** Guest-visible location inside the rootfs. */
    const val GUEST_TOKEN_FILE = "/root/.pi/device-bridge.json"

    private val CORE_MEDIA_SKILLS: List<String> = listOf(
        "android-media",
        "hyperframes",
        "hyperframes-registry",
        "media-audio-sfx",
        "reverse-any-video",
    )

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

        // Sync the content-addressed system-layer media store (/opt/pi/media & $PREFIX/opt/pi/media).
        // Steady-state cold launches hit the O(1) stamp check (<0.2ms, 0 APK reads).
        runCatching { BuiltinMediaStore.ensureStaged(appContext, paths) }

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
                // Re-sync the immutable media store for newly provisioned or switched guest systems
                // (e.g., booting Ubuntu first and later installing/switching to Termux).
                // Steady-state hits the in-process memo in <0.05ms.
                val paths = PiPaths(
                    filesDir = appContext.filesDir,
                    nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
                )
                runCatching { BuiltinMediaStore.ensureStaged(appContext, paths) }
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
        guestMediaDir: String,
    ): String {
        val store = DeviceCapabilityStore.get(context)
        val extensionEnabled = store.isExtensionEnabled()
        val effectiveCaps = if (extensionEnabled) usableCaps else emptyList()
        val skillsRoot = "$guestMediaDir/skills"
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
        fun writeIfExists(target: File, guestMediaDir: String) {
            if (!writtenPaths.add(target.absolutePath)) return
            if (!target.isFile) return
            val payload = buildTokenPayload(context, token = "", usableCaps = emptyList(), guestMediaDir = guestMediaDir)
            app.pi.packages.PiConfigFiles.write(target, payload, mode600 = true)
        }
        for (sysLayout in paths.allLayouts()) {
            for (candidate in sysLayout.bridgeTokenFiles()) {
                writeIfExists(candidate, sysLayout.guestMediaDir)
            }
        }
        val activeLayout = paths.layout()
        writeIfExists(File(paths.agentDir, TOKEN_FILE_NAME), activeLayout.guestMediaDir)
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

        for (sysLayout in paths.allLayouts()) {
            val payload = buildTokenPayload(context, token, usableCaps, sysLayout.guestMediaDir)
            for (candidate in sysLayout.bridgeTokenFiles()) {
                writeTarget(candidate, payload)
            }
        }
        val activeLayout = paths.layout()
        writeTarget(
            File(paths.agentDir, TOKEN_FILE_NAME),
            buildTokenPayload(context, token, usableCaps, activeLayout.guestMediaDir),
        )

        if (written.isEmpty()) {
            lastReport = "无法写入 token 文件（运行时尚未解包）"
        }
        return if (written.isEmpty()) "未写入" else written.joinToString(", ")
    }

    internal fun buildPimediaWrapperScript(layout: ActiveSystemLayout): String {
        val target = BuiltinMediaStore.targetFor(layout)
        return BuiltinMediaStore.buildPimediaWrapperScript(
            shellPath = target.shellPath,
            guestNode = target.guestNode,
            guestScriptPath = target.guestPimediaScript,
        )
    }

    internal fun buildPimediaWrapperScript(
        shellPath: String,
        guestNode: String,
        guestScriptPath: String,
    ): String = BuiltinMediaStore.buildPimediaWrapperScript(
        shellPath = shellPath,
        guestNode = guestNode,
        guestScriptPath = guestScriptPath,
    )

    internal fun buildVanillaCliPiScript(guestCli: String): String =
        "#!/bin/bash\nexec /opt/node/bin/node $guestCli \"\$@\"\n"
}
