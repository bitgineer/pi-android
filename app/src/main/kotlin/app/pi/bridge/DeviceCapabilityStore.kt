package app.pi.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.util.Collections

/**
 * A refusal with a machine-readable code and a concise human-readable reason.
 */
data class DeviceDenial(
    val code: String,
    val reason: String,
    val hint: String? = null,
    val retryable: Boolean = false,
    val stage: String? = null,
    val details: org.json.JSONObject? = null,
) {
    companion object {
        const val DISABLED = "DISABLED"
        const val NO_PERMISSION = "NO_PERMISSION"
        const val UNSUPPORTED = "UNSUPPORTED"
        const val BAD_REQUEST = "BAD_REQUEST"
        const val NOT_FOUND = "NOT_FOUND"
        const val UNAUTHORIZED = "UNAUTHORIZED"
        const val ERROR = "ERROR"
        const val BLOCKED_BY_POLICY = "BLOCKED_BY_POLICY"
        const val BUSY = "BUSY"
        const val BRIDGE_DOWN = "BRIDGE_DOWN"
    }

    fun toMessage(): String = buildString {
        append('[').append(code)
        if (!stage.isNullOrBlank()) append('/').append(stage)
        append("] ").append(reason)
        if (hint != null) append("\n提示：").append(hint)
    }
}

/**
 * Persisted opt-in state and per-session temporary pause switches for the native
 * media & GPU capability groups.
 */
class DeviceCapabilityStore private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val sessionDisabled: MutableSet<String> = Collections.synchronizedSet(mutableSetOf<String>())
    private val _version = kotlinx.coroutines.flow.MutableStateFlow(0)
    val version: kotlinx.coroutines.flow.StateFlow<Int> = _version

    /**
     * Master switch for the built-in `pi-android-bridge` extension.
     *
     * Default is `false` so fresh installs incur 0 startup, HTTP, tool, or skill overhead.
     * One-time upgrade compatibility: if the key has never been written yet, inherit `true`
     * only if the user had already explicitly enabled at least one capability group.
     */
    fun isExtensionEnabled(): Boolean {
        if (prefs.contains(PREF_EXTENSION_ENABLED)) {
            return prefs.getBoolean(PREF_EXTENSION_ENABLED, false)
        }
        return DeviceCapability.entries.any { prefs.getBoolean(prefKey(it), it.defaultEnabled) }
    }

    fun setExtensionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_EXTENSION_ENABLED, enabled).apply()
        if (!enabled) {
            sessionDisabled.clear()
            runCatching { HeadlessBrowserEngine.closeAllSessions() }
        }
        _version.value = _version.value + 1
    }

    /** Turn on the built-in extension and all 4 tool capability groups in one tap. */
    fun enableAll() {
        val editor = prefs.edit()
            .putBoolean(PREF_EXTENSION_ENABLED, true)
        for (cap in DeviceCapability.entries) {
            editor.putBoolean(prefKey(cap), true)
        }
        editor.apply()
        sessionDisabled.clear()
        _version.value = _version.value + 1
    }

    /** Turn off the built-in extension and all 4 tool capability groups in one tap. */
    fun disableAll() {
        val editor = prefs.edit()
            .putBoolean(PREF_EXTENSION_ENABLED, false)
        for (cap in DeviceCapability.entries) {
            editor.putBoolean(prefKey(cap), false)
        }
        editor.apply()
        sessionDisabled.clear()
        runCatching { HeadlessBrowserEngine.closeAllSessions() }
        _version.value = _version.value + 1
    }

    fun isPersistentlyEnabled(capability: DeviceCapability): Boolean =
        prefs.getBoolean(prefKey(capability), capability.defaultEnabled)

    fun isSessionDisabled(capability: DeviceCapability): Boolean =
        sessionDisabled.contains(capability.id)

    fun isEnabled(capability: DeviceCapability): Boolean =
        isExtensionEnabled() && isPersistentlyEnabled(capability) && !isSessionDisabled(capability)

    fun setEnabled(capability: DeviceCapability, enabled: Boolean) {
        val editor = prefs.edit().putBoolean(prefKey(capability), enabled)
        if (enabled && !isExtensionEnabled()) {
            editor.putBoolean(PREF_EXTENSION_ENABLED, true)
        }
        editor.apply()
        if (!enabled) {
            sessionDisabled.remove(capability.id)
            if (capability == DeviceCapability.GpuRenderer) {
                runCatching { HeadlessBrowserEngine.closeAllSessions() }
            }
        }
        _version.value = _version.value + 1
    }

    fun setSessionDisabled(capability: DeviceCapability, disabled: Boolean) {
        if (disabled) {
            sessionDisabled.add(capability.id)
            if (capability == DeviceCapability.GpuRenderer) {
                runCatching { HeadlessBrowserEngine.closeAllSessions() }
            }
        } else {
            sessionDisabled.remove(capability.id)
        }
        _version.value = _version.value + 1
    }

    /**
     * Controls how the built-in browser presents itself during AI tool runs
     * (`Background` / `Floating`), cleanly migrating legacy `browser.default_headed` & `auto`/`always_show`.
     */
    fun getBrowserDisplayMode(): BrowserDisplayMode {
        val raw = prefs.getString(PREF_BROWSER_DISPLAY_MODE, null)
        val legacyHeaded = prefs.getBoolean(PREF_BROWSER_DEFAULT_HEADED, false)
        return BrowserDisplayMode.fromId(raw, legacyDefaultHeaded = legacyHeaded)
    }

    fun setBrowserDisplayMode(mode: BrowserDisplayMode) {
        prefs.edit()
            .putString(PREF_BROWSER_DISPLAY_MODE, mode.id)
            .putBoolean(PREF_BROWSER_DEFAULT_HEADED, mode == BrowserDisplayMode.Floating)
            .apply()
        _version.value = _version.value + 1
    }

    /** Backwards-compatible alias for whether `web_browser(action="open")` defaults to floating live mode. */
    fun isBrowserDefaultHeaded(): Boolean =
        getBrowserDisplayMode() == BrowserDisplayMode.Floating

    fun setBrowserDefaultHeaded(headed: Boolean) {
        setBrowserDisplayMode(if (headed) BrowserDisplayMode.Floating else BrowserDisplayMode.Background)
    }

    fun getBrowserSearchEngine(): BrowserSearchEngine =
        BrowserSearchEngine.fromId(prefs.getString(PREF_BROWSER_SEARCH_ENGINE, null))

    fun setBrowserSearchEngine(engine: BrowserSearchEngine) {
        prefs.edit().putString(PREF_BROWSER_SEARCH_ENGINE, engine.id).apply()
        _version.value = _version.value + 1
    }

    fun isBrowserTouchToTakeoverEnabled(): Boolean =
        prefs.getBoolean(PREF_BROWSER_TOUCH_TO_TAKEOVER, true)

    fun setBrowserTouchToTakeoverEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_BROWSER_TOUCH_TO_TAKEOVER, enabled).apply()
        _version.value = _version.value + 1
    }

    fun state(capability: DeviceCapability): DeviceCapabilityState {
        val extOn = isExtensionEnabled()
        val persisted = isPersistentlyEnabled(capability)
        val sessionOff = isSessionDisabled(capability)
        val denial = androidPrecondition(capability)
        val usable = extOn && persisted && !sessionOff && denial == null
        val reason = when {
            !extOn ->
                "内置设备扩展（pi-android-bridge）已关闭。请让用户在 pi-android 的「设置 → 设备能力」中打开内置设备扩展后重试。"
            !persisted ->
                "设备能力「${capability.title}」已关闭。请让用户在 pi-android 的「设置 → 设备能力」中打开「${capability.title}」后重试。"
            sessionOff ->
                "设备能力「${capability.title}」在本会话中被用户暂时禁用。请让用户在本会话内重新打开它，或开启新会话。"
            denial != null -> denial.reason
            else -> null
        }
        return DeviceCapabilityState(
            capability = capability,
            enabled = extOn && persisted,
            enabledForSession = !sessionOff,
            usable = usable,
            reason = reason,
        )
    }

    fun states(): List<DeviceCapabilityState> = DeviceCapability.entries.map { state(it) }

    fun check(capability: DeviceCapability): DeviceDenial? {
        val state = state(capability)
        if (state.usable) return null
        val denial = androidPrecondition(capability)
        val code = if (!state.enabled || !state.enabledForSession) {
            DeviceDenial.DISABLED
        } else {
            denial?.code ?: DeviceDenial.NO_PERMISSION
        }
        return DeviceDenial(
            code = code,
            reason = state.reason ?: "设备能力不可用。",
            hint = denial?.hint,
            retryable = denial?.retryable == true,
        )
    }

    private fun androidPrecondition(capability: DeviceCapability): DeviceDenial? = when (capability) {
        DeviceCapability.MediaLibrary ->
            if (hasMediaReadPermission()) {
                null
            } else {
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "缺少系统相册/媒体读取权限。",
                    hint = "请让用户在「设置 → 设备能力 → 相册与素材库」点「授予媒体读取权限」。",
                )
            }

        // VideoEngine and GpuRenderer operate on workspace files and Android hardware
        // codecs/GPU directly; no extra runtime permission is required to start.
        DeviceCapability.VideoEngine -> null
        DeviceCapability.GpuRenderer -> null

        DeviceCapability.ShizukuShell ->
            if (DeviceShizuku.isReady()) {
                null
            } else {
                val note = DeviceShizuku.status(appContext).optString("note", "Shizuku 不可用。")
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = note,
                    hint = "请在「设置 → 设备能力 → Shizuku 设备 Shell」安装、启动并授权 Shizuku。",
                )
            }
    }

    /**
     * True when the app holds permission to query system MediaStore images/video/audio.
     * On API 30+, MANAGE_EXTERNAL_STORAGE also covers reading shared media files.
     */
    fun hasMediaReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val images = granted(Manifest.permission.READ_MEDIA_IMAGES)
            val video = granted(Manifest.permission.READ_MEDIA_VIDEO)
            val audio = granted(Manifest.permission.READ_MEDIA_AUDIO)
            val partial = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            images || video || audio || partial
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /** True when every granular media permission (images, video, audio) or full storage access is granted. */
    fun hasFullMediaReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            granted(Manifest.permission.READ_MEDIA_IMAGES) &&
                granted(Manifest.permission.READ_MEDIA_VIDEO) &&
                granted(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /**
     * Subset of core media read permissions not yet granted by the user.
     * When any core media permission is still missing on API 29+, piggybacks `ACCESS_MEDIA_LOCATION`
     * into the same OS dialog (zero extra popups) without nagging users who already granted gallery read.
     */
    fun missingMediaPermissions(): List<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return emptyList()
        }
        val core = coreMediaPermissionsToRequest()
        val missingCore = core.filterNot { granted(it) }
        if (missingCore.isEmpty()) return emptyList()
        return buildList {
            addAll(missingCore)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
                add(Manifest.permission.ACCESS_MEDIA_LOCATION)
            }
        }
    }

    private fun coreMediaPermissionsToRequest(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    /** Permissions to request when the user taps「授予媒体读取权限」. */
    fun mediaPermissionsToRequest(): List<String> = buildList {
        addAll(coreMediaPermissionsToRequest())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
    }

    /** True on Android 13+ (API 33+) where AGSL RuntimeShader is natively available. */
    fun supportsAgsl(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val PREFS_NAME = "pi-device-capabilities"
        private const val PREF_EXTENSION_ENABLED = "enabled.extension"
        private const val PREF_BROWSER_DEFAULT_HEADED = "browser.default_headed"
        private const val PREF_BROWSER_DISPLAY_MODE = "browser.display_mode"
        private const val PREF_BROWSER_SEARCH_ENGINE = "browser.search_engine"
        private const val PREF_BROWSER_TOUCH_TO_TAKEOVER = "browser.touch_to_takeover"

        @Volatile
        private var instance: DeviceCapabilityStore? = null

        fun get(context: Context): DeviceCapabilityStore {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: DeviceCapabilityStore(context).also { instance = it }
            }
        }

        private fun prefKey(capability: DeviceCapability): String = "enabled." + capability.id
    }
}
