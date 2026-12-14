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
import app.pi.BuildConfig
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client-side Shizuku manager & UserService bridge.
 *
 * Uses Shizuku's officially recommended [Shizuku.bindUserService] + AIDL
 * ([IShizukuExecService]) with OS [ParcelFileDescriptor] streaming pipes so
 * command outputs bypass Binder's 1 MiB transaction ceiling cleanly, supports
 * `stdin`, custom `env`, live streaming job progress, and structured queries
 * (`packages`, `prop`), while strictly preventing duplicate execution of
 * non-idempotent commands on mid-flight binder death.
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
    private const val DEFAULT_BIND_TIMEOUT_MS = 5_000L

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

    /** Everything required to bind and run commands: binder alive, v11+, and granted. */
    fun isReady(): Boolean = binderAlive() && !preV11() && permissionGranted()

    /** True when the remote [DeviceShizukuUserService] binder is currently bound and alive. */
    fun isUserServiceBound(): Boolean = liveUserService() != null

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

    /** Returns a JSON status snapshot for health checks and settings UI. */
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

        return JSONObject().apply {
            put("installed", installed)
            put("binderAlive", alive)
            put("preV11", pre11)
            put("permissionGranted", granted)
            put("userServiceBound", bound)
            put("ready", ready)
            put("uid", id)
            put("version", version())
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

                    !granted -> "Shizuku 在运行，但本应用还没有获得它的授权。点「Shizuku 提权」即可请求授权。"

                    id == 0 -> "Shizuku 已就绪，且是以 root（uid=0）启动的：设备 Shell 拥有完整 root 权限，请谨慎使用。"

                    else -> "Shizuku 已就绪：设备 Shell 以 ADB 身份（uid=$id）运行。"
                },
            )
        }
    }

    /**
     * Synchronously executes [command] via Shizuku UserService streaming pipes
     * (default 30s timeout, up to 4 MiB output).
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
        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_SYNC_TIMEOUT_MS)
        val effectiveMaxBytes = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)
        val execId = "sync_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val service = ensureFreshUserService(context.applicationContext)
        return invokeExecStream(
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
    }

    /**
     * Starts an asynchronous Shizuku command execution tracked by [MediaJobManager]
     * (`kind = "shizuku_exec"`), streaming output over OS pipes with live progress and
     * full process-group cancellation.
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
                val service = ensureFreshUserService(appContext)
                if (job.isCancelled) {
                    cancelRemote(execId)
                    return@execute
                }
                job.updateProgress(0, "running")
                val result = invokeExecStream(
                    service = service,
                    execId = execId,
                    command = command,
                    cwd = cwd,
                    stdin = stdin,
                    env = env,
                    timeoutMs = effectiveTimeoutMs,
                    maxOutputBytes = effectiveMaxBytes,
                    onBytesStreamed = { _ ->
                        // Keep job.updatedAtMs fresh as a stall-detector heartbeat without emitting fake percentage progress.
                        job.updateProgress(0, "running")
                    },
                )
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

    /** Queries installed packages via privileged Shizuku UserService. */
    fun queryPackages(
        context: Context,
        filter: String? = null,
        includeSystem: Boolean = false,
        limit: Int = 100,
    ): JSONObject {
        val service = ensureFreshUserService(context.applicationContext)
        val raw = try {
            service.queryPackages(filter ?: "", includeSystem, limit.coerceIn(1, 500))
        } catch (error: RemoteException) {
            synchronized(bindLock) { clearBindingStateLocked() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku 查询软件包失败：${error.message ?: "RemoteException"}",
                    hint = "确认 Shizuku 正常运行后重试。",
                    retryable = true,
                ),
            )
        }
        return JSONObject(raw)
    }

    /** Reads a system property via privileged Shizuku UserService. */
    fun getSystemProp(context: Context, key: String): JSONObject {
        if (key.isBlank()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "key 不能为空。"))
        }
        val service = ensureFreshUserService(context.applicationContext)
        val raw = try {
            service.getSystemProp(key.trim())
        } catch (error: RemoteException) {
            synchronized(bindLock) { clearBindingStateLocked() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku 读取系统属性失败：${error.message ?: "RemoteException"}",
                    hint = "确认 Shizuku 正常运行后重试。",
                    retryable = true,
                ),
            )
        }
        return JSONObject(raw)
    }

    /** Sends a cancel request for [execId] to the currently bound UserService, if alive. */
    fun cancelRemote(execId: String): Boolean {
        val service = liveUserService() ?: return false
        return runCatching { service.cancel(execId) }.getOrDefault(false)
    }

    /** Unbinds and tears down the Shizuku UserService if currently bound. */
    fun unbindIfBound(context: Context) {
        val argsToUnbind: Shizuku.UserServiceArgs?
        val connToUnbind: ServiceConnection?
        synchronized(bindLock) {
            argsToUnbind = boundArgs ?: createUserServiceArgs(context.applicationContext)
            connToUnbind = boundConnection
            clearBindingStateLocked()
        }
        if (connToUnbind != null && argsToUnbind != null) {
            runCatching {
                Shizuku.unbindUserService(argsToUnbind, connToUnbind, true)
            }
        }
    }

    /**
     * Ensures a bound UserService whose remote binder actively responds to `pingBinder()`.
     * If a stale cached binder fails `pingBinder()` BEFORE sending any command, cleanly
     * rebinds once. Mid-flight `DeadObjectException` is NEVER silently retried because
     * shell commands may be non-idempotent!
     */
    private fun ensureFreshUserService(context: Context): IShizukuExecService {
        val existing = liveUserService()
        if (existing != null) {
            val alive = runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)
            if (alive) return existing
            synchronized(bindLock) {
                if (boundService === existing) clearBindingStateLocked()
            }
        }
        return ensureUserService(context)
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
            // Binder duplicates the write FDs into the remote process; once execStream starts
            // we must close our local copies of the write ends in finally so readers see EOF.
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
        }
    }

    private class PipeCapture(
        val bytes: ByteArray,
        val truncated: Boolean,
    )

    /**
     * Thread-safe bounded byte accumulator so even if a background child keeps the remote pipe
     * open past `join(5_000L)`, the caller safely reads all already-streamed bytes without a
     * Java Memory Model visibility race.
     */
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
            synchronized(bindLock) {
                if (pendingLatch === latch) {
                    clearBindingStateLocked()
                }
            }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "等待 Shizuku UserService 绑定超时（${timeoutMs}ms）。",
                    hint = "确认 Shizuku 服务正常响应后重试。",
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
                if (liveUserService() == null) {
                    synchronized(bindLock) { clearBindingStateLocked() }
                }
            }
        }
        runCatching {
            Shizuku.addBinderDeadListener {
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
