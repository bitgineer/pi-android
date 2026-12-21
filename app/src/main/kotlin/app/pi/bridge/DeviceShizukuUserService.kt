package app.pi.bridge

import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService implementation running in an isolated Shizuku-spawned
 * process (uid=2000 ADB or uid=0 root).
 *
 * Key guarantees:
 * - Exposes only a clean zero-arg constructor so `UserService.create()` avoids unnecessary
 *   `Context`-constructor instantiation paths.
 * - Spawns child shells in a dedicated session / process group (`setsid` when present)
 *   and terminates the entire process group + descendant tree on timeout/cancel so no
 *   orphan background processes (`logcat`, `screenrecord`, `sleep`, etc.) ever leak.
 * - Streams stdout/stderr over caller-supplied [ParcelFileDescriptor] pipes in [execStream]
 *   so outputs can exceed Binder's 1 MiB transaction limit cleanly.
 * - Legacy [exec] caps combined stdout + stderr safely below Binder's UTF-16 limit.
 */
@Keep
class DeviceShizukuUserService : IShizukuExecService.Stub {

    @Keep
    constructor() : super()

    private class TrackedProcess(
        val process: Process,
        val pid: Int,
        val hasOwnPgid: Boolean,
    )

    private val activeProcesses = ConcurrentHashMap<String, TrackedProcess>()
    private val cancelledIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun destroy() {
        val snapshot = activeProcesses.values.toList()
        activeProcesses.clear()
        cancelledIds.clear()
        for (tracked in snapshot) {
            terminateProcessTree(tracked)
        }
        exitProcess(0)
    }

    override fun getUid(): Int = AndroidProcess.myUid()

    override fun cancel(execId: String?): Boolean {
        if (execId.isNullOrBlank()) return false
        if (cancelledIds.size > MAX_CANCELLED_IDS) {
            cancelledIds.clear()
        }
        cancelledIds.add(execId)
        val tracked = activeProcesses.remove(execId) ?: return false
        terminateProcessTree(tracked)
        return true
    }

    override fun exec(
        execId: String?,
        command: String?,
        cwd: String?,
        timeoutMs: Int,
        maxOutputBytes: Int,
    ): String {
        val startedAt = SystemClock.elapsedRealtime()
        val uid = AndroidProcess.myUid()
        val id = execId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val cmd = command ?: ""

        if (cmd.isBlank()) {
            return buildResultJson(
                exitCode = -1,
                timedOut = false,
                cancelled = false,
                stdout = "",
                stderr = "command 不能为空。",
                truncated = false,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
            )
        }

        val effectiveTimeoutMs = normalizeTimeout(timeoutMs)
        // Bound per-stream and combined UTF-8 bytes so Binder's UTF-16 IPC transaction stays < 512 KiB.
        val perStreamCap = if (maxOutputBytes <= 0) {
            LEGACY_DEFAULT_OUTPUT_BYTES
        } else {
            maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, LEGACY_MAX_STREAM_BYTES)
        }

        if (cancelledIds.remove(id)) {
            return buildResultJson(-1, false, true, "", "", false, SystemClock.elapsedRealtime() - startedAt, uid)
        }

        val spawned = try {
            spawnShell(cmd, cwd, envJson = null)
        } catch (error: Throwable) {
            return buildResultJson(
                exitCode = -1,
                timedOut = false,
                cancelled = false,
                stdout = "",
                stderr = error.message ?: "启动 shell 进程失败",
                truncated = false,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
            )
        }

        val process = spawned.process
        activeProcesses[id] = spawned
        if (cancelledIds.contains(id)) {
            terminateProcessTree(spawned)
        }

        var outCapture = StreamCapture(ByteArray(0), false)
        var errCapture = StreamCapture(ByteArray(0), false)
        var timedOut = false
        var cancelled = false
        var exitCode = -1

        try {
            runCatching { process.outputStream.close() }

            val outThread = Thread(
                { outCapture = readCappedBytes(process.inputStream, perStreamCap) },
                "shizuku-stdout-$id",
            ).apply { isDaemon = true }
            val errThread = Thread(
                { errCapture = readCappedBytes(process.errorStream, perStreamCap) },
                "shizuku-stderr-$id",
            ).apply { isDaemon = true }

            outThread.start()
            errThread.start()

            val finished = awaitProcess(process, effectiveTimeoutMs)
            cancelled = cancelledIds.contains(id)
            if (!finished) {
                if (!cancelled) timedOut = true
                terminateProcessTree(spawned)
                runCatching { process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) }
            }
            if (cancelledIds.contains(id)) cancelled = true

            outThread.join(STREAM_JOIN_MS)
            errThread.join(STREAM_JOIN_MS)

            exitCode = if (timedOut || cancelled) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
        } finally {
            activeProcesses.remove(id, spawned)
            cancelledIds.remove(id)
            if (runCatching { process.isAlive }.getOrDefault(false)) {
                terminateProcessTree(spawned)
            }
        }

        // Enforce combined payload cap across stdout + stderr.
        var outBytes = outCapture.bytes
        var errBytes = errCapture.bytes
        var outTrunc = outCapture.truncated
        var errTrunc = errCapture.truncated
        if (outBytes.size + errBytes.size > LEGACY_MAX_COMBINED_BYTES) {
            val outBudget = minOf(outBytes.size, LEGACY_MAX_COMBINED_BYTES * 3 / 4)
            if (outBytes.size > outBudget) {
                outBytes = outBytes.copyOf(outBudget)
                outTrunc = true
            }
            val errBudget = (LEGACY_MAX_COMBINED_BYTES - outBytes.size).coerceAtLeast(0)
            if (errBytes.size > errBudget) {
                errBytes = errBytes.copyOf(errBudget)
                errTrunc = true
            }
        }

        return buildResultJson(
            exitCode = exitCode,
            timedOut = timedOut,
            cancelled = cancelled,
            stdout = decodeUtf8Safely(outBytes, outTrunc),
            stderr = decodeUtf8Safely(errBytes, errTrunc),
            truncated = outTrunc || errTrunc,
            durationMs = SystemClock.elapsedRealtime() - startedAt,
            uid = uid,
        )
    }

    override fun execStream(
        execId: String?,
        command: String?,
        cwd: String?,
        stdinText: String?,
        envJson: String?,
        timeoutMs: Int,
        stdoutPipe: ParcelFileDescriptor?,
        stderrPipe: ParcelFileDescriptor?,
    ): String {
        val startedAt = SystemClock.elapsedRealtime()
        val uid = AndroidProcess.myUid()
        val id = execId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val cmd = command ?: ""

        try {
            if (cmd.isBlank()) {
                return buildStreamMetaJson(
                    exitCode = -1,
                    timedOut = false,
                    cancelled = false,
                    durationMs = SystemClock.elapsedRealtime() - startedAt,
                    uid = uid,
                    error = "command 不能为空。",
                )
            }
            val effectiveTimeoutMs = normalizeTimeout(timeoutMs)
            if (cancelledIds.remove(id)) {
                return buildStreamMetaJson(-1, false, true, SystemClock.elapsedRealtime() - startedAt, uid, null)
            }

            val spawned = try {
                spawnShell(cmd, cwd, envJson)
            } catch (error: Throwable) {
                return buildStreamMetaJson(
                    exitCode = -1,
                    timedOut = false,
                    cancelled = false,
                    durationMs = SystemClock.elapsedRealtime() - startedAt,
                    uid = uid,
                    error = error.message ?: "启动 shell 进程失败",
                )
            }

            val process = spawned.process
            activeProcesses[id] = spawned
            if (cancelledIds.contains(id)) {
                terminateProcessTree(spawned)
            }

            var timedOut = false
            var cancelled = false
            var exitCode = -1

            val outStream: OutputStream? = stdoutPipe?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
            val errStream: OutputStream? = stderrPipe?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }

            try {
                // Feed optional stdin on a daemon thread so large inputs never deadlock stdout/stderr.
                val stdinThread = if (!stdinText.isNullOrEmpty()) {
                    Thread({
                        runCatching {
                            process.outputStream.use { os ->
                                os.write(stdinText.toByteArray(Charsets.UTF_8))
                                os.flush()
                            }
                        }
                    }, "shizuku-stdin-$id").apply {
                        isDaemon = true
                        start()
                    }
                } else {
                    runCatching { process.outputStream.close() }
                    null
                }

                val outThread = Thread(
                    { pumpStream(process.inputStream, outStream) },
                    "shizuku-pipe-out-$id",
                ).apply { isDaemon = true }
                val errThread = Thread(
                    { pumpStream(process.errorStream, errStream) },
                    "shizuku-pipe-err-$id",
                ).apply { isDaemon = true }

                outThread.start()
                errThread.start()

                val finished = awaitProcess(process, effectiveTimeoutMs)
                cancelled = cancelledIds.contains(id)
                if (!finished) {
                    if (!cancelled) timedOut = true
                    terminateProcessTree(spawned)
                    runCatching { process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) }
                }
                if (cancelledIds.contains(id)) cancelled = true

                stdinThread?.join(STREAM_JOIN_MS)
                outThread.join(STREAM_JOIN_MS)
                errThread.join(STREAM_JOIN_MS)

                exitCode = if (timedOut || cancelled) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
            } finally {
                activeProcesses.remove(id, spawned)
                cancelledIds.remove(id)
                if (runCatching { process.isAlive }.getOrDefault(false)) {
                    terminateProcessTree(spawned)
                }
                runCatching { outStream?.close() }
                runCatching { errStream?.close() }
            }

            return buildStreamMetaJson(
                exitCode = exitCode,
                timedOut = timedOut,
                cancelled = cancelled,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
                error = null,
            )
        } finally {
            runCatching { stdoutPipe?.close() }
            runCatching { stderrPipe?.close() }
        }
    }

    override fun queryPackages(filter: String?, includeSystem: Boolean, limit: Int): String {
        val effectiveLimit = limit.coerceIn(1, 500)
        val needle = filter?.trim()?.lowercase().orEmpty()
        val args = mutableListOf("/system/bin/pm", "list", "packages", "-f")
        if (!includeSystem) args.add("-3")
        val arr = JSONArray()
        var totalMatched = 0
        try {
            val proc = ProcessBuilder(args).redirectErrorStream(false).start()
            runCatching { proc.outputStream.close() }
            val lines = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            proc.waitFor(10_000L, TimeUnit.MILLISECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            for (line in lines) {
                if (!line.startsWith("package:")) continue
                val body = line.removePrefix("package:")
                val eq = body.lastIndexOf('=')
                val apkPath = if (eq > 0) body.substring(0, eq) else ""
                val pkg = if (eq > 0) body.substring(eq + 1).trim() else body.trim()
                if (pkg.isEmpty()) continue
                if (needle.isNotEmpty() && !pkg.lowercase().contains(needle)) continue
                totalMatched++
                if (arr.length() < effectiveLimit) {
                    val isSystem = apkPath.startsWith("/system") ||
                        apkPath.startsWith("/product") ||
                        apkPath.startsWith("/vendor") ||
                        apkPath.startsWith("/system_ext") ||
                        apkPath.startsWith("/apex")
                    arr.put(
                        JSONObject()
                            .put("packageName", pkg)
                            .put("apkPath", apkPath)
                            .put("system", isSystem),
                    )
                }
            }
        } catch (error: Throwable) {
            return JSONObject()
                .put("ok", false)
                .put("error", error.message ?: error::class.java.simpleName)
                .toString()
        }
        return JSONObject()
            .put("ok", true)
            .put("uid", AndroidProcess.myUid())
            .put("totalMatched", totalMatched)
            .put("returned", arr.length())
            .put("packages", arr)
            .toString()
    }

    override fun getSystemProp(key: String?): String {
        val cleanKey = key?.trim().orEmpty()
        val uid = AndroidProcess.myUid()
        if (cleanKey.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("uid", uid)
                .put("error", "key 不能为空。")
                .toString()
        }
        // Validate property key characters strictly.
        if (!cleanKey.matches(Regex("^[A-Za-z0-9._-]+$"))) {
            return JSONObject()
                .put("ok", false)
                .put("uid", uid)
                .put("error", "非法属性名：$cleanKey")
                .toString()
        }
        val value = try {
            val proc = ProcessBuilder("/system/bin/getprop", cleanKey).start()
            runCatching { proc.outputStream.close() }
            val text = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trimEnd('\n', '\r')
            proc.waitFor(3_000L, TimeUnit.MILLISECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            text
        } catch (error: Throwable) {
            return JSONObject()
                .put("ok", false)
                .put("uid", uid)
                .put("error", error.message ?: error::class.java.simpleName)
                .toString()
        }
        return JSONObject()
            .put("ok", true)
            .put("uid", uid)
            .put("key", cleanKey)
            .put("value", value)
            .toString()
    }

    // ------------------------------------------------------------- internals ----

    private fun normalizeTimeout(timeoutMs: Int): Int =
        if (timeoutMs <= 0) DEFAULT_TIMEOUT_MS else timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    private fun spawnShell(cmd: String, cwd: String?, envJson: String?): TrackedProcess {
        val hasSetsid = File("/system/bin/setsid").canExecute()
        val argv = if (hasSetsid) {
            listOf("/system/bin/setsid", "/system/bin/sh", "-c", cmd)
        } else {
            listOf("/system/bin/sh", "-c", cmd)
        }
        val builder = ProcessBuilder(argv)
        if (!cwd.isNullOrBlank()) {
            val dir = File(cwd)
            if (!dir.exists() || !dir.isDirectory) {
                throw IllegalArgumentException("工作目录不存在或不是目录：$cwd")
            }
            builder.directory(dir)
        }
        if (!envJson.isNullOrBlank()) {
            val envObj = runCatching { JSONObject(envJson) }.getOrNull()
            if (envObj != null) {
                val envMap = builder.environment()
                val keys = envObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.isNotBlank() && !k.contains('=')) {
                        envMap[k] = envObj.optString(k, "")
                    }
                }
            }
        }
        val process = builder.start()
        val pid = extractPid(process)
        return TrackedProcess(process = process, pid = pid, hasOwnPgid = hasSetsid && pid > 1)
    }

    private fun extractPid(process: Process): Int {
        // Prefer reflection on UNIXProcess.pid (works on Android 8–16 without requiring API 35).
        return runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        }.getOrElse { -1 }
    }

    /**
     * Kills the entire process group (when spawned via `setsid`) AND any surviving descendant
     * processes found in `/proc` so child commands (`logcat`, `screenrecord`, `sleep`) never
     * outlive a cancelled or timed-out shell invocation.
     */
    private fun terminateProcessTree(tracked: TrackedProcess) {
        val pid = tracked.pid
        if (tracked.hasOwnPgid && pid > 1) {
            runCatching { Os.kill(-pid, OsConstants.SIGTERM) }
        }
        if (pid > 1) {
            killDescendants(pid, OsConstants.SIGTERM)
        }
        runCatching { tracked.process.destroy() }
        if (tracked.hasOwnPgid && pid > 1) {
            runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
        }
        if (pid > 1) {
            killDescendants(pid, OsConstants.SIGKILL)
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        runCatching { tracked.process.destroyForcibly() }
    }

    private fun killDescendants(rootPid: Int, signal: Int) {
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        val childrenByParent = HashMap<Int, MutableList<Int>>()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val rparen = stat.lastIndexOf(')')
            if (rparen <= 0 || rparen + 2 >= stat.length) continue
            val rest = stat.substring(rparen + 2).split(' ')
            // rest[0] = state, rest[1] = ppid
            val ppid = rest.getOrNull(1)?.toIntOrNull() ?: continue
            childrenByParent.getOrPut(ppid) { ArrayList() }.add(pid)
        }
        val queue = ArrayDeque<Int>()
        val targets = ArrayList<Int>()
        queue.add(rootPid)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (child in childrenByParent[cur].orEmpty()) {
                targets.add(child)
                queue.add(child)
            }
        }
        // Kill deepest descendants first.
        for (childPid in targets.asReversed()) {
            runCatching { Os.kill(childPid, signal) }
        }
    }

    private fun awaitProcess(process: Process, timeoutMs: Int): Boolean = try {
        process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun pumpStream(input: InputStream, output: OutputStream?) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var pipeBroken = output == null
        try {
            input.use { src ->
                while (true) {
                    val count = src.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (!pipeBroken && output != null) {
                        try {
                            output.write(buffer, 0, count)
                            output.flush()
                        } catch (_: Throwable) {
                            // Caller closed pipe early (e.g. hit cap or cancelled); drain remaining so child doesn't block.
                            pipeBroken = true
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Stream closed when child exits or is terminated.
        } finally {
            runCatching { output?.flush() }
            runCatching { output?.close() }
        }
    }

    private class StreamCapture(
        val bytes: ByteArray,
        val truncated: Boolean,
    )

    private fun readCappedBytes(stream: InputStream, maxBytes: Int): StreamCapture {
        val output = ByteArrayOutputStream(minOf(maxBytes, READ_BUFFER_BYTES))
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var written = 0
        var truncated = false
        try {
            stream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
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
            }
        } catch (_: Throwable) {
            // Child closed stream.
        }
        return StreamCapture(output.toByteArray(), truncated)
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

    private fun buildResultJson(
        exitCode: Int,
        timedOut: Boolean,
        cancelled: Boolean,
        stdout: String,
        stderr: String,
        truncated: Boolean,
        durationMs: Long,
        uid: Int,
    ): String = JSONObject().apply {
        put("exitCode", exitCode)
        put("timedOut", timedOut)
        put("cancelled", cancelled)
        put("stdout", stdout)
        put("stderr", stderr)
        put("truncated", truncated)
        put("durationMs", durationMs)
        put("uid", uid)
    }.toString()

    private fun buildStreamMetaJson(
        exitCode: Int,
        timedOut: Boolean,
        cancelled: Boolean,
        durationMs: Long,
        uid: Int,
        error: String?,
    ): String = JSONObject().apply {
        put("exitCode", exitCode)
        put("timedOut", timedOut)
        put("cancelled", cancelled)
        put("durationMs", durationMs)
        put("uid", uid)
        if (!error.isNullOrBlank()) put("error", error)
    }.toString()

    companion object {
        private const val READ_BUFFER_BYTES = 16 * 1024
        private const val MIN_TIMEOUT_MS = 500
        private const val DEFAULT_TIMEOUT_MS = 30_000
        private const val MAX_TIMEOUT_MS = 3_600_000
        private const val MIN_OUTPUT_BYTES = 1024
        private const val LEGACY_DEFAULT_OUTPUT_BYTES = 96 * 1024
        private const val LEGACY_MAX_STREAM_BYTES = 128 * 1024
        private const val LEGACY_MAX_COMBINED_BYTES = 160 * 1024
        private const val MAX_CANCELLED_IDS = 256
        private const val DESTROY_GRACE_MS = 1_500L
        private const val STREAM_JOIN_MS = 1_500L
    }
}
