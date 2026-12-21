package app.pi.bridge

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure, Android-free policy, validation, shell-quoting, output parsing, and dual-engine
 * failover coordinator for [DeviceShizuku] (unit-tested on bare JVM).
 */
object DeviceShizukuPolicy {

    const val DEFAULT_FALLBACK_COOLDOWN_MS = 120_000L

    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val PROP_KEY_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val SETTINGS_KEY_REGEX = Regex("^[A-Za-z0-9_.:/-]+$")
    private val APP_OP_REGEX = Regex("^[A-Za-z0-9_.:-]+$")
    private val PERMISSION_REGEX = Regex("^[A-Za-z0-9._]+$")
    private val SERVICE_NAME_REGEX = Regex("^[A-Za-z0-9_.:/-]+$")
    private val SERVICE_LIST_LINE_REGEX = Regex("^(\\d+)\\s+([^:\\s]+):\\s*\\[(.*)]\\s*$")

    private val VALID_SETTINGS_NAMESPACES = setOf("system", "secure", "global")
    private val VALID_SETTINGS_OPS = setOf("get", "put", "delete", "list")
    private val VALID_APPOPS_OPS = setOf("get", "set", "reset")
    private val VALID_APPOPS_MODES = setOf("allow", "ignore", "deny", "default", "foreground")
    private val VALID_PERMISSION_OPS = setOf("grant", "revoke", "check")

    enum class ExecutionBackend(val wireName: String) {
        USER_SERVICE("user_service"),
        REMOTE_PROCESS("remote_process"),
        NONE("none"),
    }

    /**
     * Thread-safe cooldown coordinator for automatic failover from Shizuku `UserService`
     * to direct `IShizukuService.newProcess` (`ShizukuRemoteProcess`).
     *
     * On OEM ROMs where `UserService` bootstrap crashes inside `LoadedApk.makeApplicationInner()`
     * (e.g. Xiaomi HyperOS Android 15/16), the first call fails over after bind timeout and
     * subsequent calls execute immediately (<50ms) via `remote_process` during [cooldownMs]
     * instead of stalling every command for seconds.
     */
    class FallbackCoordinator(
        private val cooldownMs: Long = DEFAULT_FALLBACK_COOLDOWN_MS,
    ) {
        private val lock = Any()
        private var unavailableUntilMs: Long = 0L
        private var lastError: String? = null
        private var activeBackend: ExecutionBackend = ExecutionBackend.NONE

        fun shouldPreferRemoteProcess(nowMs: Long): Boolean = synchronized(lock) {
            nowMs < unavailableUntilMs
        }

        fun recordUserServiceFailure(reason: String, nowMs: Long) = synchronized(lock) {
            lastError = reason.take(400)
            unavailableUntilMs = nowMs + cooldownMs
        }

        fun recordUserServiceSuccess() = synchronized(lock) {
            lastError = null
            unavailableUntilMs = 0L
            activeBackend = ExecutionBackend.USER_SERVICE
        }

        fun recordRemoteProcessSuccess() = synchronized(lock) {
            activeBackend = ExecutionBackend.REMOTE_PROCESS
        }

        fun reset() = synchronized(lock) {
            lastError = null
            unavailableUntilMs = 0L
            activeBackend = ExecutionBackend.NONE
        }

        fun lastBindError(): String? = synchronized(lock) { lastError }

        fun lastActiveBackend(): ExecutionBackend = synchronized(lock) { activeBackend }
    }

    /** Escapes an arbitrary string into a single POSIX-safe single-quoted shell literal. */
    fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    fun isValidEnvKey(key: String): Boolean = ENV_KEY_REGEX.matches(key)

    fun isValidPackageName(pkg: String): Boolean = PACKAGE_NAME_REGEX.matches(pkg)

    fun isValidPropKey(key: String): Boolean = PROP_KEY_REGEX.matches(key)

    fun isValidSettingsKey(key: String): Boolean = SETTINGS_KEY_REGEX.matches(key)

    fun isValidAppOp(op: String): Boolean = APP_OP_REGEX.matches(op)

    fun isValidPermissionName(perm: String): Boolean = PERMISSION_REGEX.matches(perm)

    fun isValidServiceName(name: String): Boolean = SERVICE_NAME_REGEX.matches(name)

    fun normalizeSettingsNamespace(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty()
        return if (v in VALID_SETTINGS_NAMESPACES) v else null
    }

    fun normalizeSettingsOp(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty().ifEmpty { "get" }
        return if (v in VALID_SETTINGS_OPS) v else null
    }

    fun normalizeAppOpsOp(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty().ifEmpty { "get" }
        return if (v in VALID_APPOPS_OPS) v else null
    }

    fun normalizeAppOpsMode(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty()
        return if (v in VALID_APPOPS_MODES) v else null
    }

    fun normalizePermissionOp(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty().ifEmpty { "check" }
        return if (v in VALID_PERMISSION_OPS) v else null
    }

    /**
     * Prepends POSIX `export KEY='VALUE';` statements for validated extra env vars so
     * `IShizukuService.newProcess(cmd, null, dir)` inherits `shizuku_server`'s intact
     * `PATH`/`ANDROID_ROOT`/`ANDROID_DATA` instead of clobbering the environment.
     */
    fun buildCommandWithEnvPrefix(command: String, env: Map<String, String>): String {
        if (env.isEmpty()) return command
        val exports = StringBuilder()
        for ((k, v) in env) {
            if (!isValidEnvKey(k)) continue
            exports.append("export ").append(k).append('=').append(shellQuote(v)).append("; ")
        }
        return if (exports.isEmpty()) command else exports.append(command).toString()
    }

    fun buildPackagesCommand(includeSystem: Boolean): String =
        if (includeSystem) "pm list packages -f" else "pm list packages -f -3"

    fun buildSettingsCommand(
        op: String,
        namespace: String,
        key: String?,
        value: String?,
    ): String = when (op) {
        "list" -> "settings list ${shellQuote(namespace)}"
        "get" -> "settings get ${shellQuote(namespace)} ${shellQuote(key.orEmpty())}"
        "delete" -> "settings delete ${shellQuote(namespace)} ${shellQuote(key.orEmpty())}"
        "put" -> "settings put ${shellQuote(namespace)} ${shellQuote(key.orEmpty())} ${shellQuote(value.orEmpty())}"
        else -> throw IllegalArgumentException("Unsupported settings op: $op")
    }

    fun buildAppOpsCommand(
        op: String,
        packageName: String,
        appOp: String?,
        mode: String?,
    ): String = when (op) {
        "get" -> if (appOp.isNullOrBlank()) {
            "cmd appops get ${shellQuote(packageName)}"
        } else {
            "cmd appops get ${shellQuote(packageName)} ${shellQuote(appOp)}"
        }
        "set" -> "cmd appops set ${shellQuote(packageName)} ${shellQuote(appOp.orEmpty())} ${shellQuote(mode.orEmpty())}"
        "reset" -> "cmd appops reset ${shellQuote(packageName)}"
        else -> throw IllegalArgumentException("Unsupported appops op: $op")
    }

    fun buildPermissionCommand(
        op: String,
        packageName: String,
        permissionName: String,
    ): String = when (op) {
        "grant" -> "pm grant ${shellQuote(packageName)} ${shellQuote(permissionName)}"
        "revoke" -> "pm revoke ${shellQuote(packageName)} ${shellQuote(permissionName)}"
        "check" -> "dumpsys package ${shellQuote(packageName)} | grep -F ${shellQuote(permissionName)} | head -n 5"
        else -> throw IllegalArgumentException("Unsupported permission op: $op")
    }

    /** Parses `pm list packages -f` output into structured package entries. */
    fun parsePackagesListOutput(
        stdout: String,
        filter: String?,
        limit: Int,
    ): JSONArray {
        val needle = filter?.trim()?.lowercase().orEmpty()
        val cap = limit.coerceIn(1, 500)
        val out = JSONArray()
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("package:")) continue
            val rest = line.removePrefix("package:")
            val eqIdx = rest.lastIndexOf('=')
            val pkg = if (eqIdx >= 0) rest.substring(eqIdx + 1).trim() else rest.trim()
            val apkPath = if (eqIdx > 0) rest.substring(0, eqIdx).trim() else ""
            if (pkg.isEmpty()) continue
            if (needle.isNotEmpty() && !pkg.lowercase().contains(needle)) continue
            out.put(
                JSONObject().apply {
                    put("packageName", pkg)
                    if (apkPath.isNotEmpty()) put("apkPath", apkPath)
                },
            )
            if (out.length() >= cap) break
        }
        return out
    }

    /** Parses `service list` output (`0\tpackage: [android.content.pm.IPackageManager]`) into JSON entries. */
    fun parseServiceListOutput(
        stdout: String,
        filter: String?,
        limit: Int,
    ): JSONArray {
        val needle = filter?.trim()?.lowercase().orEmpty()
        val cap = limit.coerceIn(1, 500)
        val out = JSONArray()
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            val match = SERVICE_LIST_LINE_REGEX.matchEntire(line) ?: continue
            val name = match.groupValues[2]
            val iface = match.groupValues[3]
            if (needle.isNotEmpty() &&
                !name.lowercase().contains(needle) &&
                !iface.lowercase().contains(needle)
            ) {
                continue
            }
            out.put(
                JSONObject().apply {
                    put("name", name)
                    put("interface", iface)
                },
            )
            if (out.length() >= cap) break
        }
        return out
    }

    /** Parses `settings list <namespace>` (`key=value`) into a filtered JSON list. */
    fun parseSettingsListOutput(
        stdout: String,
        filter: String?,
        limit: Int,
    ): JSONArray {
        val needle = filter?.trim()?.lowercase().orEmpty()
        val cap = limit.coerceIn(1, 500)
        val out = JSONArray()
        for (rawLine in stdout.lineSequence()) {
            val eq = rawLine.indexOf('=')
            if (eq <= 0) continue
            val k = rawLine.substring(0, eq)
            val v = rawLine.substring(eq + 1)
            if (needle.isNotEmpty() && !k.lowercase().contains(needle)) continue
            out.put(
                JSONObject().apply {
                    put("key", k)
                    put("value", v)
                },
            )
            if (out.length() >= cap) break
        }
        return out
    }

    /** Formats a user-facing diagnostic message when privileged hardening fails. */
    fun formatHardeningFailureDetail(
        exitCode: Int?,
        stderr: String?,
        errorMessage: String?,
    ): String {
        val cleanErr = errorMessage?.trim().orEmpty()
        if (cleanErr.isNotEmpty()) return cleanErr
        val cleanStderr = stderr?.trim()?.lines()?.firstOrNull { it.isNotBlank() }.orEmpty()
        if (cleanStderr.isNotEmpty()) {
            return "Shizuku 执行失败（退出码 ${exitCode ?: -1}）：$cleanStderr"
        }
        return "Shizuku 执行返回退出码 ${exitCode ?: -1}，请确认 Shizuku 正在运行且已授权。"
    }
}
