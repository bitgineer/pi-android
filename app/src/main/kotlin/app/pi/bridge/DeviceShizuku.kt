package app.pi.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import app.pi.BuildConfig
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-engine Shizuku bridge implementing the full official `RikkaApps/Shizuku-API` surface:
 *
 *  1. **Primary Engine — Official `Shizuku.bindUserService` + AIDL ([IShizukuExecService])**:
 *     Runs isolated in Shizuku's process (uid=2000 ADB or uid=0 root) with streaming OS
 *     [ParcelFileDescriptor] pipes, `setsid` process-group reaping, `stdin`, custom `env`,
 *     and structured queries.
 *  2. **Automatic Instant Failover — Direct `IShizukuService.newProcess` (`IRemoteProcess`)**:
 *     On OEM ROMs (such as Xiaomi HyperOS Android 15/16) where vendor-patched
 *     `LoadedApk.makeApplicationInner()` crashes `ServiceStarter` before `onServiceConnected`
 *     can fire, automatically fails over to direct `IShizukuService.newProcess` inside
 *     `shizuku_server` and remembers the failover for a cooldown window so subsequent commands
 *     execute in <50ms with zero 5-second timeout stalls.
 *  3. **Direct Official Shizuku Server & System Service Binder IPC**:
 *     Uses `IShizukuService.getSystemProperty/setSystemProperty`, `Shizuku.getSELinuxContext()`,
 *     `Shizuku.checkRemotePermission()`, `Shizuku.shouldShowRequestPermissionRationale()`,
 *     `Shizuku.getLatestServiceVersion()`, `Shizuku.getServerPatchVersion()`, and
 *     `ShizukuBinderWrapper(SystemServiceHelper.getSystemService(...))`.
 */
object DeviceShizuku {

    /** Modern official Shizuku app package id (v4+). */
    const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"

    /** Modern + legacy Shizuku manager package ids checked in preference order. */
    val MANAGER_PACKAGES: List<String> = listOf(
        MANAGER_PACKAGE,
        "moe.shizuku.manager",
    )

    private const val PERMISSION_REQUEST_CODE = 0x7069
    private const val PROCESS_NAME_SUFFIX = "shizuku_exec"
    private const val USER_SERVICE_TAG = "pi_shizuku_exec"
    private const val DEFAULT_BIND_TIMEOUT_MS = 3_500L

    private const val MIN_TIMEOUT_MS = 500
    private const val DEFAULT_SYNC_TIMEOUT_MS = 30_000
    private const val MAX_SYNC_TIMEOUT_MS = 60_000
    private const val DEFAULT_ASYNC_TIMEOUT_MS = 300_000
    private const val MAX_ASYNC_TIMEOUT_MS = 3_600_000
    private const val MIN_OUTPUT_BYTES = 1024
    private const val DEFAULT_MAX_OUTPUT_BYTES = 512 * 1024
    private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
    private const val PIPE_BUFFER_BYTES = 16 * 1024

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val listenersRegistered = AtomicBoolean(false)
    private val permissionListeners = Collections.synchronizedList(mutableListOf<(Boolean) -> Unit>())
    private val fallback = DeviceShizukuPolicy.FallbackCoordinator()
    private val activeRemoteProcesses = ConcurrentHashMap<String, IRemoteProcess>()

    private val execPool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pi-shizuku-exec").apply { isDaemon = true }
    }

    private val bindLock = Any()

    @Volatile
    private var lastGrantResult: Int? = null

    @Volatile
    private var boundService: IShizukuExecService? = null

    @Volatile
    private var boundConnection: ServiceConnection? = null

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var pendingLatch: CountDownLatch? = null

    /** Whether `Shizuku.pingBinder()` is true right now. Never throws. */
    fun binderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** The installed Shizuku manager package id, or null if none is installed. */
    fun installedManagerPackage(context: Context): String? = MANAGER_PACKAGES.firstOrNull { pkg ->
        runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    /** Whether the Shizuku manager app is installed. */
    fun isInstalled(context: Context): Boolean = installedManagerPackage(context) != null

    /** Launch intent for the installed Shizuku manager app, if launchable. */
    fun launchManagerIntent(context: Context): Intent? {
        val pkg = installedManagerPackage(context) ?: return null
        return context.packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Shizuku server version, or -1 when the binder is not alive. */
    fun version(): Int = if (!binderAlive()) -1 else runCatching { Shizuku.getVersion() }.getOrDefault(-1)

    /** Latest Shizuku service version supported by this client SDK. */
    fun latestServiceVersion(): Int = runCatching { Shizuku.getLatestServiceVersion() }.getOrDefault(-1)

    /** Shizuku server patch version, or -1 when unavailable. */
    fun serverPatchVersion(): Int = if (!binderAlive()) -1 else runCatching { Shizuku.getServerPatchVersion() }.getOrDefault(-1)

    /** SELinux context of the running Shizuku server (`u:r:shell:s0`, `u:r:su:s0`, etc.). */
    fun seLinuxContext(): String? = if (!binderAlive()) null else runCatching { Shizuku.getSELinuxContext() }.getOrNull()

    /** Whether the user previously denied Shizuku permission with rationale hint. */
    fun shouldShowRationale(): Boolean = if (!binderAlive()) false else runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)

    /** Checks whether the Shizuku server process itself holds an Android system permission. */
    fun checkRemotePermission(permission: String): Boolean {
        if (!binderAlive() || !DeviceShizukuPolicy.isValidPermissionName(permission)) return false
        return runCatching { Shizuku.checkRemotePermission(permission) == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)
    }

    /** True for pre-v11 Shizuku servers that the modern API does not support. */
    fun preV11(): Boolean = if (!binderAlive()) false else runCatching { Shizuku.isPreV11() }.getOrDefault(false)

    /** Shizuku server UID: 2000 for ADB, 0 for root, or -1 when unavailable. */
    fun uid(): Int {
        val service = liveUserService()
        if (service != null) {
            val remoteUid = runCatching { service.uid }.getOrNull()
            if (remoteUid != null && remoteUid >= 0) return remoteUid
        }
        return if (!binderAlive()) -1 else runCatching { Shizuku.getUid() }.getOrDefault(-1)
    }

    /** True when this app already holds Shizuku's permission. */
    fun permissionGranted(): Boolean {
        if (!binderAlive()) return false
        return runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)
    }

    /** Everything required to run privileged commands: binder alive, v11+, and granted. */
    fun isReady(): Boolean = binderAlive() && !preV11() && permissionGranted()

    /** True when the remote [DeviceShizukuUserService] binder is currently bound and alive. */
    fun isUserServiceBound(): Boolean = liveUserService() != null

    /** Current active or preferred execution backend wire name. */
    fun executionBackend(): String = when {
        !isReady() -> DeviceShizukuPolicy.ExecutionBackend.NONE.wireName
        isUserServiceBound() -> DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE.wireName
        fallback.shouldPreferRemoteProcess(SystemClock.elapsedRealtime()) ->
            DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS.wireName
        fallback.lastActiveBackend() != DeviceShizukuPolicy.ExecutionBackend.NONE ->
            fallback.lastActiveBackend().wireName
        else -> DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE.wireName
    }

    /** Last permission grant result received from Shizuku, if any. */
    fun lastPermissionResult(): Int? = lastGrantResult

    /** Requests Shizuku permission via Shizuku's own confirmation dialog. */
    fun requestPermission(): Boolean {
        if (!binderAlive()) return false
        registerListeners()
        return runCatching {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    /** Registers a callback invoked whenever Shizuku delivers a permission result. */
    fun addPermissionResultListener(listener: (Boolean) -> Unit) {
        registerListeners()
        permissionListeners.add(listener)
    }

    /** Removes a previously registered permission callback (prevents Composable leaks). */
    fun removePermissionResultListener(listener: (Boolean) -> Unit) {
        permissionListeners.remove(listener)
    }

    /** Returns a rich JSON status snapshot for health checks, tools, and settings UI. */
    fun status(context: Context): JSONObject {
        registerListeners()
        val alive = binderAlive()
        val pre11 = preV11()
        val granted = permissionGranted()
        val bound = isUserServiceBound()
        val id = if (alive) uid() else -1
        val installedPkg = installedManagerPackage(context)
        val installed = installedPkg != null
        val ready = alive && !pre11 && granted
        val nowMs = SystemClock.elapsedRealtime()
        val fallbackActive = ready && !bound && fallback.shouldPreferRemoteProcess(nowMs)
        val backend = executionBackend()
        val seLinux = if (ready) seLinuxContext() else null
        val bindErr = fallback.lastBindError()

        return JSONObject().apply {
            put("installed", installed)
            put("binderAlive", alive)
            put("preV11", pre11)
            put("permissionGranted", granted)
            put("shouldShowRationale", if (alive) shouldShowRationale() else false)
            put("userServiceBound", bound)
            put("executionBackend", backend)
            put("fallbackActive", fallbackActive)
            if (bindErr != null) put("lastBindError", bindErr)
            put("ready", ready)
            put("uid", id)
            put("version", version())
            put("latestServiceVersion", latestServiceVersion())
            put("serverPatchVersion", serverPatchVersion())
            if (seLinux != null) put("seLinuxContext", seLinux)
            put("managerPackage", installedPkg ?: MANAGER_PACKAGE)
            put("userServiceVersion", BuildConfig.VERSION_CODE)
            put(
                "note",
                when {
                    !alive && !installed ->
                        "没有安装 Shizuku。装好并启动它（Android 11+ 可以用系统「无线调试」在手机上直接启动），" +
                            "再回到这里授权，Shell 就会以 ADB 身份（uid=2000）运行。"

                    !alive ->
                        "Shizuku 已安装但没有在运行。非 root 设备每次重启后都要重新启动 Shizuku" +
                            "（Android 11+ 用系统「无线调试」即可，不需要电脑）。"

                    pre11 -> "Shizuku 是 v11 之前的版本，API 不支持。"

                    !granted -> "Shizuku 在运行，但本应用还没有获得它的授权。点「请求 Shizuku 授权」即可授权。"

                    fallbackActive ->
                        "Shizuku 已就绪（uid=$id · 直连进程通道运行中）：已自动绕过系统 ROM 的 UserService 限制。"

                    id == 0 -> "Shizuku 已就绪，且是以 root（uid=0）启动的：设备 Shell 拥有完整 root 权限，请谨慎使用。"

                    else -> "Shizuku 已就绪：设备 Shell 以 ADB 身份（uid=$id）运行。"
                },
            )
        }
    }

    /**
     * Synchronously executes [command] via Shizuku UserService streaming pipes, automatically
     * failing over to direct `IShizukuService.newProcess` if UserService cannot bind on this ROM.
     */
    fun execSync(
        context: Context,
        command: String,
        cwd: String? = null,
        stdin: String? = null,
        env: JSONObject? = null,
        timeoutMs: Int = DEFAULT_SYNC_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    ): JSONObject {
        if (command.isBlank()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "command 不能为空。"))
        }
        requireReady()
        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_SYNC_TIMEOUT_MS)
        val effectiveMaxBytes = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)
        val execId = "sync_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val service = acquireUserServiceOrNull(context.applicationContext)
        return if (service != null) {
            invokeExecStream(
                service = service,
                execId = execId,
                command = command,
                cwd = cwd,
                stdin = stdin,
                env = env,
                timeoutMs = effectiveTimeoutMs,
                maxOutputBytes = effectiveMaxBytes,
                onBytesStreamed = null,
            )
        } else {
            execViaRemoteProcess(
                execId = execId,
                command = command,
                cwd = cwd,
                stdin = stdin,
                env = env,
                timeoutMs = effectiveTimeoutMs,
                maxOutputBytes = effectiveMaxBytes,
                onBytesStreamed = null,
            )
        }
    }

    /**
     * Starts an asynchronous Shizuku command execution tracked by [MediaJobManager]
     * (`kind = "shizuku_exec"`), streaming output over OS pipes with live progress and
     * full cancellation across both UserService and direct remote-process backends.
     */
    fun startExecJob(
        context: Context,
        command: String,
        cwd: String? = null,
        stdin: String? = null,
        env: JSONObject? = null,
        timeoutMs: Int = DEFAULT_ASYNC_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    ): JSONObject {
        if (command.isBlank()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "command 不能为空。"))
        }
        requireReady()

        val appContext = context.applicationContext
        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_ASYNC_TIMEOUT_MS)
        val effectiveMaxBytes = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)

        val job = MediaJobManager.create("shizuku_exec")
        val execId = job.id
        job.updateProgress(0, "binding")
        job.setCancelHook {
            execPool.execute { cancelRemote(execId) }
        }

        execPool.execute {
            if (job.isCancelled) return@execute
            try {
                val service = acquireUserServiceOrNull(appContext)
                if (job.isCancelled) {
                    cancelRemote(execId)
                    return@execute
                }
                job.updateProgress(0, "running")
                val result = if (service != null) {
                    invokeExecStream(
                        service = service,
                        execId = execId,
                        command = command,
                        cwd = cwd,
                        stdin = stdin,
                        env = env,
                        timeoutMs = effectiveTimeoutMs,
                        maxOutputBytes = effectiveMaxBytes,
                        onBytesStreamed = { _ -> job.updateProgress(0, "running") },
                    )
                } else {
                    execViaRemoteProcess(
                        execId = execId,
                        command = command,
                        cwd = cwd,
                        stdin = stdin,
                        env = env,
                        timeoutMs = effectiveTimeoutMs,
                        maxOutputBytes = effectiveMaxBytes,
                        onBytesStreamed = { _ -> job.updateProgress(0, "running") },
                    )
                }
                if (job.isCancelled || result.optBoolean("cancelled", false)) {
                    job.cancel()
                } else {
                    job.complete(result)
                }
            } catch (error: DeviceActionException) {
                if (!job.isCancelled) {
                    job.fail(error.denial.toMessage())
                }
            } catch (error: Throwable) {
                if (!job.isCancelled) {
                    job.fail("Shizuku 命令执行失败：${error.message ?: error::class.java.simpleName}")
                }
            }
        }

        return job.toJson()
    }

    /** Queries installed packages via UserService or seamless `remote_process` fallback. */
    fun queryPackages(
        context: Context,
        filter: String? = null,
        includeSystem: Boolean = false,
        limit: Int = 100,
    ): JSONObject {
        requireReady()
        val cap = limit.coerceIn(1, 500)
        val service = acquireUserServiceOrNull(context.applicationContext)
        if (service != null) {
            val raw = runCatching {
                service.queryPackages(filter ?: "", includeSystem, cap)
            }.getOrNull()
            if (raw != null) {
                return JSONObject(raw).put("backend", DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE.wireName)
            }
            synchronized(bindLock) { clearBindingStateLocked() }
        }
        val cmd = DeviceShizukuPolicy.buildPackagesCommand(includeSystem)
        val exec = execViaRemoteProcess(
            execId = "pkg_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            command = cmd,
            cwd = null,
            stdin = null,
            env = null,
            timeoutMs = 15_000,
            maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES,
            onBytesStreamed = null,
        )
        val packages = DeviceShizukuPolicy.parsePackagesListOutput(exec.optString("stdout"), filter, cap)
        return JSONObject().apply {
            put("packages", packages)
            put("count", packages.length())
            put("includeSystem", includeSystem)
            put("backend", DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS.wireName)
            if (exec.optInt("exitCode", -1) != 0) {
                put("stderr", exec.optString("stderr"))
            }
        }
    }

    /**
     * Reads (or sets when [value] != null) an Android system property.
     *
     * Uses `IShizukuService.getSystemProperty` / `setSystemProperty` directly inside
     * `shizuku_server` (<1ms, zero subprocess) and falls back to `getprop`/`setprop` if needed.
     */
    fun systemProp(context: Context, key: String, value: String? = null): JSONObject {
        val trimmed = key.trim()
        if (trimmed.isEmpty() || !DeviceShizukuPolicy.isValidPropKey(trimmed)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的系统属性 key：$key"),
            )
        }
        requireReady()

        if (value != null) {
            val directSet = runCatching {
                requireShizukuService().setSystemProperty(trimmed, value)
                true
            }.getOrDefault(false)
            if (directSet) {
                val verified = runCatching {
                    requireShizukuService().getSystemProperty(trimmed, "")
                }.getOrDefault(value)
                return JSONObject().apply {
                    put("key", trimmed)
                    put("value", verified ?: "")
                    put("updated", true)
                    put("backend", "shizuku_server")
                }
            }
            val exec = execSync(
                context = context,
                command = "setprop ${DeviceShizukuPolicy.shellQuote(trimmed)} ${DeviceShizukuPolicy.shellQuote(value)}",
                timeoutMs = 10_000,
            )
            return JSONObject().apply {
                put("key", trimmed)
                put("value", value)
                put("updated", exec.optInt("exitCode", -1) == 0)
                put("exitCode", exec.optInt("exitCode", -1))
                if (exec.optString("stderr").isNotBlank()) put("stderr", exec.optString("stderr"))
                put("backend", exec.optString("backend"))
            }
        }

        val directValue = runCatching {
            requireShizukuService().getSystemProperty(trimmed, "")
        }.getOrNull()
        if (directValue != null) {
            return JSONObject().apply {
                put("key", trimmed)
                put("value", directValue)
                put("backend", "shizuku_server")
            }
        }

        val service = acquireUserServiceOrNull(context.applicationContext)
        if (service != null) {
            val raw = runCatching { service.getSystemProp(trimmed) }.getOrNull()
            if (raw != null) {
                return JSONObject(raw).put("backend", DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE.wireName)
            }
            synchronized(bindLock) { clearBindingStateLocked() }
        }
        val exec = execViaRemoteProcess(
            execId = "prop_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            command = "getprop ${DeviceShizukuPolicy.shellQuote(trimmed)}",
            cwd = null,
            stdin = null,
            env = null,
            timeoutMs = 8_000,
            maxOutputBytes = 64 * 1024,
            onBytesStreamed = null,
        )
        return JSONObject().apply {
            put("key", trimmed)
            put("value", exec.optString("stdout").trim())
            put("backend", DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS.wireName)
        }
    }

    /** Backwards-compatible alias for reading a system property. */
    fun getSystemProp(context: Context, key: String): JSONObject = systemProp(context, key, null)

    /** Structured Android `settings` (`system` / `secure` / `global`: `get` / `put` / `delete` / `list`). */
    fun settings(
        context: Context,
        op: String?,
        namespace: String?,
        key: String?,
        value: String?,
        filter: String? = null,
        limit: Int = 100,
    ): JSONObject {
        val normOp = DeviceShizukuPolicy.normalizeSettingsOp(op)
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "settings op 必须是 get / put / delete / list"))
        val normNs = DeviceShizukuPolicy.normalizeSettingsNamespace(namespace)
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "settings namespace 必须是 system / secure / global"))
        val normKey = key?.trim().orEmpty()
        if (normOp != "list" && (normKey.isEmpty() || !DeviceShizukuPolicy.isValidSettingsKey(normKey))) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 settings key：$key"))
        }
        if (normOp == "put" && value == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "settings put 缺少 value 参数"))
        }

        val cmd = DeviceShizukuPolicy.buildSettingsCommand(normOp, normNs, normKey, value)
        val exec = execSync(context, cmd, timeoutMs = 10_000)
        val ok = exec.optInt("exitCode", -1) == 0
        return JSONObject().apply {
            put("ok", ok)
            put("op", normOp)
            put("namespace", normNs)
            if (normKey.isNotEmpty()) put("key", normKey)
            when (normOp) {
                "list" -> {
                    val entries = DeviceShizukuPolicy.parseSettingsListOutput(exec.optString("stdout"), filter, limit)
                    put("entries", entries)
                    put("count", entries.length())
                }
                "get" -> put("value", exec.optString("stdout").trim())
                "put" -> put("value", value)
                "delete" -> put("deleted", ok)
            }
            put("exitCode", exec.optInt("exitCode", -1))
            if (exec.optString("stderr").isNotBlank()) put("stderr", exec.optString("stderr"))
            put("backend", exec.optString("backend"))
        }
    }

    /** Structured Android `cmd appops` (`get` / `set` / `reset`). */
    fun appOps(
        context: Context,
        op: String?,
        packageName: String?,
        appOp: String?,
        mode: String?,
    ): JSONObject {
        val normOp = DeviceShizukuPolicy.normalizeAppOpsOp(op)
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "appops op 必须是 get / set / reset"))
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || !DeviceShizukuPolicy.isValidPackageName(pkg)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 packageName：$packageName"))
        }
        val cleanAppOp = appOp?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAppOp != null && !DeviceShizukuPolicy.isValidAppOp(cleanAppOp)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 appOp：$appOp"))
        }
        val normMode = if (normOp == "set") {
            if (cleanAppOp == null) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "appops set 缺少 appOp 参数"))
            }
            DeviceShizukuPolicy.normalizeAppOpsMode(mode)
                ?: throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "appops mode 必须是 allow / ignore / deny / default / foreground"),
                )
        } else {
            null
        }

        val cmd = DeviceShizukuPolicy.buildAppOpsCommand(normOp, pkg, cleanAppOp, normMode)
        val exec = execSync(context, cmd, timeoutMs = 10_000)
        return JSONObject().apply {
            put("ok", exec.optInt("exitCode", -1) == 0)
            put("op", normOp)
            put("packageName", pkg)
            if (cleanAppOp != null) put("appOp", cleanAppOp)
            if (normMode != null) put("mode", normMode)
            put("stdout", exec.optString("stdout").trim())
            if (exec.optString("stderr").isNotBlank()) put("stderr", exec.optString("stderr"))
            put("exitCode", exec.optInt("exitCode", -1))
            put("backend", exec.optString("backend"))
        }
    }

    /**
     * Structured runtime permission management (`grant` / `revoke` / `check`).
     *
     * When `op == "check"` and `packageName` is omitted, checks whether the Shizuku server
     * itself holds [permissionName] using official `Shizuku.checkRemotePermission()`.
     */
    fun permission(
        context: Context,
        op: String?,
        packageName: String?,
        permissionName: String?,
    ): JSONObject {
        val normOp = DeviceShizukuPolicy.normalizePermissionOp(op)
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "permission op 必须是 grant / revoke / check"))
        val perm = permissionName?.trim().orEmpty()
        if (perm.isEmpty() || !DeviceShizukuPolicy.isValidPermissionName(perm)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 permission：$permissionName"))
        }
        val pkg = packageName?.trim().orEmpty()
        if (normOp == "check" && pkg.isEmpty()) {
            requireReady()
            val granted = checkRemotePermission(perm)
            return JSONObject().apply {
                put("ok", true)
                put("op", "check")
                put("scope", "shizuku_server")
                put("permission", perm)
                put("granted", granted)
                put("uid", uid())
                put("backend", "shizuku_server")
            }
        }
        if (pkg.isEmpty() || !DeviceShizukuPolicy.isValidPackageName(pkg)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 packageName：$packageName"))
        }
        val cmd = DeviceShizukuPolicy.buildPermissionCommand(normOp, pkg, perm)
        val exec = execSync(context, cmd, timeoutMs = 10_000)
        val stdout = exec.optString("stdout").trim()
        return JSONObject().apply {
            put("ok", exec.optInt("exitCode", -1) == 0)
            put("op", normOp)
            put("packageName", pkg)
            put("permission", perm)
            if (normOp == "check") {
                put("granted", stdout.contains("granted=true"))
                put("details", stdout)
            }
            put("exitCode", exec.optInt("exitCode", -1))
            if (exec.optString("stderr").isNotBlank()) put("stderr", exec.optString("stderr"))
            put("backend", exec.optString("backend"))
        }
    }

    /**
     * Inspects a specific Android System Service via official `SystemServiceHelper` +
     * `ShizukuBinderWrapper` (zero subprocess!), or lists registered services when
     * [serviceName] is null/blank.
     */
    fun systemServices(
        context: Context,
        serviceName: String? = null,
        filter: String? = null,
        limit: Int = 100,
    ): JSONObject {
        requireReady()
        val target = serviceName?.trim().orEmpty()
        if (target.isNotEmpty()) {
            if (!DeviceShizukuPolicy.isValidServiceName(target)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的系统服务名：$serviceName"))
            }
            val rawBinder = runCatching { SystemServiceHelper.getSystemService(target) }.getOrNull()
            if (rawBinder == null) {
                return JSONObject().apply {
                    put("service", target)
                    put("found", false)
                    put("binderAlive", false)
                    put("backend", "shizuku_binder")
                }
            }
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val alive = runCatching { wrapped.pingBinder() }.getOrDefault(false)
            val descriptor = runCatching { wrapped.interfaceDescriptor }.getOrNull()
            return JSONObject().apply {
                put("service", target)
                put("found", true)
                put("binderAlive", alive)
                if (descriptor != null) put("interface", descriptor)
                put("wrappedViaShizuku", true)
                put("backend", "shizuku_binder")
            }
        }

        val exec = execSync(context, "service list", timeoutMs = 10_000)
        val services = DeviceShizukuPolicy.parseServiceListOutput(exec.optString("stdout"), filter, limit)
        return JSONObject().apply {
            put("services", services)
            put("count", services.length())
            put("backend", exec.optString("backend"))
        }
    }

    /** Sends a cancel request for [execId] to either the bound UserService or an active remote process. */
    fun cancelRemote(execId: String): Boolean {
        val remoteProc = activeRemoteProcesses.remove(execId)
        if (remoteProc != null) {
            runCatching { remoteProc.destroy() }
            return true
        }
        val service = liveUserService() ?: return false
        return runCatching { service.cancel(execId) }.getOrDefault(false)
    }

    /** Clears fallback cooldown, unbinds any stale UserService, attempts a fresh bind, and returns status. */
    fun rebind(context: Context): JSONObject {
        val appContext = context.applicationContext
        unbindIfBound(appContext)
        fallback.reset()
        if (isReady()) {
            acquireUserServiceOrNull(appContext)
        }
        return status(appContext)
    }

    /** Unbinds and tears down the Shizuku UserService if currently bound, and resets failover cooldown. */
    fun unbindIfBound(context: Context) {
        val argsToUnbind: Shizuku.UserServiceArgs?
        val connToUnbind: ServiceConnection?
        synchronized(bindLock) {
            argsToUnbind = boundArgs ?: createUserServiceArgs(context.applicationContext)
            connToUnbind = boundConnection
            clearBindingStateLocked()
        }
        fallback.reset()
        if (connToUnbind != null && argsToUnbind != null) {
            runCatching {
                Shizuku.unbindUserService(argsToUnbind, connToUnbind, true)
            }
        }
    }

    /**
     * Attempts to obtain a healthy [IShizukuExecService] UserService binder.
     * Returns `null` (triggering seamless `remote_process` fallback) if UserService is in
     * cooldown or fails/times out during bind (e.g. HyperOS `LoadedApk.makeApplicationInner()` NPE).
     */
    private fun acquireUserServiceOrNull(context: Context): IShizukuExecService? {
        val existing = liveUserService()
        if (existing != null) {
            val alive = runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)
            if (alive) return existing
            synchronized(bindLock) {
                if (boundService === existing) clearBindingStateLocked()
            }
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (fallback.shouldPreferRemoteProcess(nowMs)) {
            return null
        }
        return try {
            val svc = ensureUserService(context)
            fallback.recordUserServiceSuccess()
            svc
        } catch (error: Throwable) {
            val reason = (error as? DeviceActionException)?.denial?.reason
                ?: error.message
                ?: error::class.java.simpleName
            fallback.recordUserServiceFailure(reason, SystemClock.elapsedRealtime())
            null
        }
    }

    private fun requireShizukuService(): IShizukuService {
        val binder = Shizuku.getBinder()
            ?: throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "无法获取 Shizuku Binder 连接。",
                    hint = "确认 Shizuku 正在运行后重试。",
                    retryable = true,
                ),
            )
        return IShizukuService.Stub.asInterface(binder)
            ?: throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku Binder 接口无效。",
                    hint = "重启 Shizuku 后重试。",
                    retryable = true,
                ),
            )
    }

    private fun execViaRemoteProcess(
        execId: String,
        command: String,
        cwd: String?,
        stdin: String?,
        env: JSONObject?,
        timeoutMs: Int,
        maxOutputBytes: Int,
        onBytesStreamed: ((Int) -> Unit)?,
    ): JSONObject {
        val startedAt = SystemClock.elapsedRealtime()
        val shizukuService = requireShizukuService()
        val envMap = parseEnvMap(env)
        val effectiveCommand = DeviceShizukuPolicy.buildCommandWithEnvPrefix(command, envMap)
        val workingDir = cwd?.trim()?.takeIf { it.isNotEmpty() }

        val remoteProc: IRemoteProcess = try {
            shizukuService.newProcess(arrayOf("sh", "-c", effectiveCommand), null, workingDir)
                ?: throw IllegalStateException("IShizukuService.newProcess returned null")
        } catch (error: Throwable) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku 直连进程启动失败：${error.message ?: error::class.java.simpleName}",
                    hint = "确认 Shizuku 服务正常响应并已授权后重试。",
                    retryable = true,
                ),
            )
        }

        activeRemoteProcesses[execId] = remoteProc
        val outAccumulator = PipeAccumulator(maxOutputBytes)
        val errAccumulator = PipeAccumulator(maxOutputBytes)

        val outPfd = runCatching { remoteProc.inputStream }.getOrNull()
        val errPfd = runCatching { remoteProc.errorStream }.getOrNull()
        val inPfd = runCatching { remoteProc.outputStream }.getOrNull()

        val outReader = Thread({
            if (outPfd != null) {
                readPipeInto(ParcelFileDescriptor.AutoCloseInputStream(outPfd), outAccumulator, onBytesStreamed)
            }
        }, "shizuku-rproc-out-$execId").apply {
            isDaemon = true
            start()
        }
        val errReader = Thread({
            if (errPfd != null) {
                readPipeInto(ParcelFileDescriptor.AutoCloseInputStream(errPfd), errAccumulator, onBytesStreamed)
            }
        }, "shizuku-rproc-err-$execId").apply {
            isDaemon = true
            start()
        }
        val inWriter = Thread({
            if (inPfd != null) {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(inPfd).use { out ->
                        if (!stdin.isNullOrEmpty()) {
                            out.write(stdin.toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    }
                }
            }
        }, "shizuku-rproc-in-$execId").apply {
            isDaemon = true
            start()
        }

        var timedOut = false
        var cancelled = false
        var exitCode = -1
        var metaError = ""
        try {
            val finished = remoteProc.waitForTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS.name)
            if (!finished) {
                timedOut = true
                runCatching { remoteProc.destroy() }
            }
            exitCode = runCatching {
                if (finished) remoteProc.exitValue() else -1
            }.getOrDefault(-1)
            if (activeRemoteProcesses.remove(execId) == null && !finished) {
                cancelled = true
            }
        } catch (error: RemoteException) {
            metaError = "Shizuku 直连进程通信中断：${error.message ?: "RemoteException"}"
            runCatching { remoteProc.destroy() }
        } catch (error: Throwable) {
            metaError = error.message ?: error::class.java.simpleName
            runCatching { remoteProc.destroy() }
        } finally {
            activeRemoteProcesses.remove(execId)
            inWriter.join(1_500L)
            outReader.join(5_000L)
            errReader.join(5_000L)
            runCatching { outPfd?.close() }
            runCatching { errPfd?.close() }
            runCatching { inPfd?.close() }
        }

        fallback.recordRemoteProcessSuccess()
        val outCapture = outAccumulator.snapshot()
        val errCapture = errAccumulator.snapshot()
        val stdout = decodeUtf8Safely(outCapture.bytes, outCapture.truncated)
        val stderrFromPipe = decodeUtf8Safely(errCapture.bytes, errCapture.truncated)
        val stderr = when {
            stderrFromPipe.isNotEmpty() && metaError.isNotEmpty() -> "$stderrFromPipe\n$metaError"
            stderrFromPipe.isNotEmpty() -> stderrFromPipe
            else -> metaError
        }
        val durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        return JSONObject().apply {
            put("execId", execId)
            put("exitCode", exitCode)
            put("timedOut", timedOut)
            put("cancelled", cancelled)
            put("stdout", stdout)
            put("stderr", stderr)
            put("truncated", outCapture.truncated || errCapture.truncated)
            put("durationMs", durationMs)
            put("uid", uid())
            put("backend", DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS.wireName)
        }
    }

    private fun parseEnvMap(env: JSONObject?): Map<String, String> {
        if (env == null || env.length() == 0) return emptyMap()
        val map = LinkedHashMap<String, String>(env.length())
        val keys = env.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (DeviceShizukuPolicy.isValidEnvKey(k) && !env.isNull(k)) {
                map[k] = env.optString(k, "")
            }
        }
        return map
    }

    private fun invokeExecStream(
        service: IShizukuExecService,
        execId: String,
        command: String,
        cwd: String?,
        stdin: String?,
        env: JSONObject?,
        timeoutMs: Int,
        maxOutputBytes: Int,
        onBytesStreamed: ((Int) -> Unit)?,
    ): JSONObject {
        val stdoutPair = ParcelFileDescriptor.createPipe()
        val stderrPair = ParcelFileDescriptor.createPipe()
        val stdoutRead = stdoutPair[0]
        val stdoutWrite = stdoutPair[1]
        val stderrRead = stderrPair[0]
        val stderrWrite = stderrPair[1]

        val outAccumulator = PipeAccumulator(maxOutputBytes)
        val errAccumulator = PipeAccumulator(maxOutputBytes)

        val outReader = Thread({
            readPipeInto(ParcelFileDescriptor.AutoCloseInputStream(stdoutRead), outAccumulator, onBytesStreamed)
        }, "shizuku-client-out-$execId").apply {
            isDaemon = true
            start()
        }
        val errReader = Thread({
            readPipeInto(ParcelFileDescriptor.AutoCloseInputStream(stderrRead), errAccumulator, onBytesStreamed)
        }, "shizuku-client-err-$execId").apply {
            isDaemon = true
            start()
        }

        val rawMeta = try {
            service.execStream(
                execId,
                command,
                cwd ?: "",
                stdin ?: "",
                env?.toString() ?: "",
                timeoutMs,
                stdoutWrite,
                stderrWrite,
            )
        } catch (error: DeadObjectException) {
            // Do NOT blindly re-execute a potentially non-idempotent command after mid-flight binder death.
            synchronized(bindLock) { clearBindingStateLocked() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku UserService 在命令执行期间断开连接（为避免非幂等命令重复执行未自动重试）。",
                    hint = "请确认 Shizuku 仍在运行、检查前一次命令是否已生效后再决定是否重试。",
                    retryable = true,
                ),
            )
        } catch (error: RemoteException) {
            synchronized(bindLock) { clearBindingStateLocked() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku UserService 调用失败：${error.message ?: "RemoteException"}",
                    hint = "确认 Shizuku 仍在运行后重试。",
                    retryable = true,
                ),
            )
        } finally {
            runCatching { stdoutWrite.close() }
            runCatching { stderrWrite.close() }
            outReader.join(5_000L)
            errReader.join(5_000L)
            runCatching { stdoutRead.close() }
            runCatching { stderrRead.close() }
        }

        val meta = try {
            JSONObject(rawMeta)
        } catch (error: Throwable) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.ERROR,
                    reason = "解析 Shizuku UserService 返回结果失败：${error.message}",
                ),
            )
        }

        val outCapture = outAccumulator.snapshot()
        val errCapture = errAccumulator.snapshot()
        val stdout = decodeUtf8Safely(outCapture.bytes, outCapture.truncated)
        val stderrFromPipe = decodeUtf8Safely(errCapture.bytes, errCapture.truncated)
        val metaError = meta.optString("error", "")
        val stderr = when {
            stderrFromPipe.isNotEmpty() && metaError.isNotEmpty() -> "$stderrFromPipe\n$metaError"
            stderrFromPipe.isNotEmpty() -> stderrFromPipe
            else -> metaError
        }
        return JSONObject().apply {
            put("execId", execId)
            put("exitCode", meta.optInt("exitCode", -1))
            put("timedOut", meta.optBoolean("timedOut", false))
            put("cancelled", meta.optBoolean("cancelled", false))
            put("stdout", stdout)
            put("stderr", stderr)
            put("truncated", outCapture.truncated || errCapture.truncated)
            put("durationMs", meta.optLong("durationMs", 0L))
            put("uid", meta.optInt("uid", -1))
            put("backend", DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE.wireName)
        }
    }

    private class PipeCapture(
        val bytes: ByteArray,
        val truncated: Boolean,
    )

    private class PipeAccumulator(private val maxBytes: Int) {
        private val output = ByteArrayOutputStream(minOf(maxBytes, PIPE_BUFFER_BYTES))
        private var written = 0
        private var truncated = false

        @Synchronized
        fun append(buffer: ByteArray, count: Int) {
            val remaining = maxBytes - written
            if (remaining > 0) {
                val toWrite = minOf(count, remaining)
                output.write(buffer, 0, toWrite)
                written += toWrite
                if (count > remaining) truncated = true
            } else {
                truncated = true
            }
        }

        @Synchronized
        fun snapshot(): PipeCapture = PipeCapture(output.toByteArray(), truncated)
    }

    private fun readPipeInto(
        input: InputStream,
        accumulator: PipeAccumulator,
        onBytesStreamed: ((Int) -> Unit)?,
    ) {
        val buffer = ByteArray(PIPE_BUFFER_BYTES)
        try {
            input.use { src ->
                while (true) {
                    val count = src.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    onBytesStreamed?.invoke(count)
                    accumulator.append(buffer, count)
                }
            }
        } catch (_: Throwable) {
            // Pipe closed.
        }
    }

    private fun decodeUtf8Safely(bytes: ByteArray, truncated: Boolean): String {
        if (bytes.isEmpty()) return ""
        val end = if (truncated) trimIncompleteUtf8Tail(bytes) else bytes.size
        if (end <= 0) return ""
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun trimIncompleteUtf8Tail(bytes: ByteArray): Int {
        val len = bytes.size
        var i = len - 1
        var continuations = 0
        while (i >= 0 && continuations < 3 && (bytes[i].toInt() and 0xC0) == 0x80) {
            i--
            continuations++
        }
        if (i < 0) return len
        val lead = bytes[i].toInt() and 0xFF
        val expectedLen = when {
            (lead and 0x80) == 0 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> return len
        }
        return if (len - i < expectedLen) i else len
    }

    private fun requireReady() {
        if (!isReady()) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Shizuku 不可用（未安装/未运行/未授权）。",
                    hint = "请先启动 Shizuku 并为本应用授权。",
                ),
            )
        }
    }

    private fun liveUserService(): IShizukuExecService? {
        val service = boundService ?: return null
        val alive = runCatching { service.asBinder().isBinderAlive }.getOrDefault(false)
        if (!alive) {
            synchronized(bindLock) {
                if (boundService === service) {
                    clearBindingStateLocked()
                }
            }
            return null
        }
        return service
    }

    private fun createUserServiceArgs(appContext: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, DeviceShizukuUserService::class.java.name),
        )
            .daemon(false)
            .tag(USER_SERVICE_TAG)
            .processNameSuffix(PROCESS_NAME_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    private fun ensureUserService(
        context: Context,
        timeoutMs: Long = DEFAULT_BIND_TIMEOUT_MS,
    ): IShizukuExecService {
        requireReady()
        registerListeners()

        liveUserService()?.let { return it }

        val appContext = context.applicationContext
        val latch: CountDownLatch
        var shouldBind = false
        var argsToBind: Shizuku.UserServiceArgs? = null
        var connToBind: ServiceConnection? = null

        synchronized(bindLock) {
            liveUserService()?.let { return it }
            val existingLatch = pendingLatch
            if (existingLatch != null) {
                latch = existingLatch
            } else {
                val newLatch = CountDownLatch(1)
                val args = createUserServiceArgs(appContext)
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val iface = if (binder != null && binder.pingBinder()) {
                            IShizukuExecService.Stub.asInterface(binder)
                        } else {
                            null
                        }
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                boundService = iface
                                pendingLatch?.countDown()
                                pendingLatch = null
                            }
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                clearBindingStateLocked()
                            }
                        }
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                clearBindingStateLocked()
                            }
                        }
                    }
                }
                boundArgs = args
                boundConnection = conn
                pendingLatch = newLatch
                latch = newLatch
                argsToBind = args
                connToBind = conn
                shouldBind = true
            }
        }

        if (shouldBind && argsToBind != null && connToBind != null) {
            try {
                Shizuku.bindUserService(argsToBind, connToBind)
            } catch (error: Throwable) {
                synchronized(bindLock) {
                    if (boundConnection === connToBind) {
                        clearBindingStateLocked()
                    }
                }
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BRIDGE_DOWN,
                        reason = "绑定 Shizuku UserService 失败：${error.message ?: error::class.java.simpleName}",
                        hint = "确认 Shizuku 正常运行并已授权后重试。",
                        retryable = true,
                    ),
                )
            }
        }

        val completed = try {
            latch.await(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        liveUserService()?.let { return it }

        if (!completed) {
            val timedOutArgs: Shizuku.UserServiceArgs?
            val timedOutConn: ServiceConnection?
            synchronized(bindLock) {
                timedOutArgs = boundArgs
                timedOutConn = boundConnection
                if (pendingLatch === latch) {
                    clearBindingStateLocked()
                }
            }
            if (timedOutArgs != null && timedOutConn != null) {
                runCatching { Shizuku.unbindUserService(timedOutArgs, timedOutConn, true) }
            }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "等待 Shizuku UserService 绑定超时（${timeoutMs}ms）。",
                    hint = "部分 OEM 系统（如 HyperOS）会拦截 UserService 启动，已自动切换至 Shizuku 直连通道。",
                    retryable = true,
                ),
            )
        }

        throw DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.BRIDGE_DOWN,
                reason = "Shizuku UserService 未返回有效 Binder。",
                hint = "重启 Shizuku 后重试。",
                retryable = true,
            ),
        )
    }

    private fun clearBindingStateLocked() {
        boundService = null
        boundConnection = null
        boundArgs = null
        pendingLatch?.countDown()
        pendingLatch = null
    }

    private fun registerListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                fallback.reset()
                if (liveUserService() == null) {
                    synchronized(bindLock) { clearBindingStateLocked() }
                }
            }
        }
        runCatching {
            Shizuku.addBinderDeadListener {
                fallback.reset()
                synchronized(bindLock) { clearBindingStateLocked() }
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener({ _, grantResult ->
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                lastGrantResult = grantResult
                val snapshot = synchronized(permissionListeners) { permissionListeners.toList() }
                for (listener in snapshot) {
                    runCatching { listener(granted) }
                }
            }, mainHandler)
        }
    }
}
