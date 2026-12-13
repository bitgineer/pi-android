package app.pi.runtime.termux

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Pure installer, verifier, and uninstaller for the built-in Termux Second System.
 *
 * Installs official Termux `bootstrap-aarch64.zip` into `<files>/tmx/usr`, applies dual
 * 16-byte in-place relocation (`com.termux/files` -> `app.pi/files/tmx` AND
 * `com.termux/cache` -> `app.pi/cache/tmx`), writes an explicit `$PREFIX/etc/apt/apt.conf`
 * + `DPkg::Pre-Install-Pkgs` auto-relocation hook, and records `.termux-bootstrap-stamp`.
 */
object TermuxBootstrapInstaller {

    /** Official Termux bootstrap release URL (arm64-v8a). */
    const val DEFAULT_BOOTSTRAP_URL: String =
        "https://github.com/termux/termux-packages/releases/latest/download/bootstrap-aarch64.zip"

    const val VERIFY_MARKER: String = "pi-termux-ok"

    /** Directory prefixes inside `$PREFIX` whose regular files must be marked executable (`0755`). */
    private val EXECUTABLE_PREFIXES: List<String> = listOf(
        "bin/",
        "libexec/",
        "lib/apt/methods/",
        "lib/bash/",
        "lib/git-core/",
        "lib/gnupg/",
    )

    data class Progress(
        val phase: Phase,
        val fraction: Float,
        val detail: String,
    )

    enum class Phase {
        Extracting,
        Linking,
        Relocating,
        ConfiguringApt,
        Verifying,
        Done,
    }

    data class InstallResult(
        val filesExtracted: Int,
        val symlinksCreated: Int,
        val relocation: TermuxRelocation.Report,
        val sha256: String,
    )

    data class VerifyResult(
        val ok: Boolean,
        val detail: String,
        val exitCode: Int? = null,
    )

    /** True if the Termux second system has a valid installation stamp and shell binary. */
    fun isInstalled(paths: TermuxPaths): Boolean =
        paths.stampFile.isFile &&
            (File(paths.bin, "bash").exists() || File(paths.bin, "sh").exists())

    /**
     * Install the Termux second system from an official `bootstrap-aarch64.zip` [zipStream].
     *
     * Does NOT touch `<files>/pi/` (Ubuntu rootfs or user workspaces). If [expectedSha256] is
     * provided and mismatches the stream digest, throws [IOException] and cleans up `<files>/tmx/usr`.
     */
    fun installFromZipStream(
        paths: TermuxPaths,
        zipStream: InputStream,
        expectedSha256: String? = null,
        onProgress: (Progress) -> Unit = {},
    ): InstallResult {
        paths.verifyRelocationInvariant()

        // Wipe only the volatile Termux prefix before fresh install; preserve Termux $HOME if present.
        if (paths.prefix.exists() && !paths.prefix.deleteRecursively()) {
            val stubborn = findFirstRemainingPath(paths.prefix)
            throw IOException(
                "无法清理旧的 Termux 前缀目录" +
                    (stubborn?.let { "（残留文件：$it，可能被外部 root 进程修改了属主或权限）" } ?: ""),
            )
        }
        paths.stampFile.delete()
        paths.toolchainStampFile.delete()
        paths.readyStampFile.delete()
        paths.prepareSkeleton()

        val canonicalPrefix = paths.prefix.canonicalFile
        val digest = MessageDigest.getInstance("SHA-256")
        val hashingStream = object : InputStream() {
            override fun read(): Int {
                val b = zipStream.read()
                if (b >= 0) digest.update(b.toByte())
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = zipStream.read(b, off, len)
                if (n > 0) digest.update(b, off, n)
                return n
            }

            override fun close() = zipStream.close()
        }

        val pendingSymlinks = mutableListOf<Pair<String, String>>()
        var filesExtracted = 0
        val buffer = ByteArray(32 * 1024)

        onProgress(Progress(Phase.Extracting, 0.1f, "Extracting Termux bootstrap…"))
        ZipInputStream(hashingStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.trimStart('/')
                if (name.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                if (name == "SYMLINKS.txt") {
                    val text = zis.readBytes().toString(Charsets.UTF_8)
                    for (line in text.lineSequence()) {
                        if (line.isBlank()) continue
                        val parts = line.split("←")
                        if (parts.size == 2) {
                            pendingSymlinks += parts[0] to parts[1]
                        }
                    }
                    zis.closeEntry()
                    continue
                }

                val outFile = File(canonicalPrefix, name)
                val outCanonical = outFile.canonicalFile
                // Zip-Slip guard: refuse any path escaping `<files>/tmx/usr`.
                if (outCanonical != canonicalPrefix &&
                    !outCanonical.path.startsWith(canonicalPrefix.path + File.separator)
                ) {
                    throw IOException("Refused zip entry escaping Termux prefix: $name")
                }

                if (entry.isDirectory) {
                    outCanonical.mkdirs()
                    TermuxRelocation.setPosixMode(outCanonical, "rwxr-xr-x", executable = true)
                } else {
                    outCanonical.parentFile?.mkdirs()
                    FileOutputStream(outCanonical).use { fos ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            fos.write(buffer, 0, read)
                        }
                    }
                    if (shouldMarkExecutable(name)) {
                        TermuxRelocation.setPosixMode(outCanonical, "rwxr-xr-x", executable = true)
                    } else {
                        TermuxRelocation.setPosixMode(outCanonical, "rw-r--r--", executable = false)
                    }
                    filesExtracted++
                }
                zis.closeEntry()
            }
        }

        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!expectedSha256.isNullOrBlank() && !actualSha256.equals(expectedSha256.trim(), ignoreCase = true)) {
            paths.prefix.deleteRecursively()
            throw IOException("Termux bootstrap SHA-256 mismatch: expected $expectedSha256, got $actualSha256")
        }

        onProgress(Progress(Phase.Linking, 0.55f, "Creating Termux symlinks…"))
        val targetMarker = paths.targetMarker()
        val targetCacheMarker = paths.targetCacheMarker()
        var symlinksCreated = 0
        for ((rawTarget, rawLink) in pendingSymlinks) {
            val cleanLink = rawLink.trimStart('/').removePrefix("./")
            if (cleanLink.isEmpty() || cleanLink.contains("..")) continue
            val linkFile = File(canonicalPrefix, cleanLink)
            val linkParent = linkFile.parentFile?.canonicalFile ?: continue
            if (linkParent != canonicalPrefix &&
                !linkParent.path.startsWith(canonicalPrefix.path + File.separator)
            ) {
                throw IOException("Refused symlink escaping Termux prefix: $rawLink")
            }
            linkParent.mkdirs()
            val linkPath = linkFile.toPath()
            if (Files.exists(linkPath) || Files.isSymbolicLink(linkPath)) {
                Files.delete(linkPath)
            }
            val relocatedTarget = rawTarget
                .replace(TermuxPaths.ORIGINAL_MARKER, targetMarker)
                .replace(TermuxPaths.ORIGINAL_CACHE_MARKER, targetCacheMarker)
            Files.createSymbolicLink(linkPath, Paths.get(relocatedTarget))
            symlinksCreated++
        }

        onProgress(Progress(Phase.Relocating, 0.72f, "Relocating Termux ELF prefixes & cache paths…"))
        val relocation = TermuxRelocation.relocateTree(
            rootDir = paths.prefix,
            pairs = TermuxRelocation.pairsFor(paths),
        )

        onProgress(Progress(Phase.ConfiguringApt, 0.90f, "Writing apt.conf & auto-relocation hook…"))
        TermuxRelocation.installAptRelocationHook(paths)
        TermuxRelocation.normalizePrefixPermissions(paths.prefix)

        paths.prepareSkeleton()
        val stampContent = "v2:$actualSha256:$targetMarker:$targetCacheMarker\n"
        val tmpStamp = File(paths.root, ".termux-bootstrap-stamp.tmp")
        tmpStamp.writeText(stampContent)
        if (!tmpStamp.renameTo(paths.stampFile)) {
            paths.stampFile.writeText(stampContent)
            tmpStamp.delete()
        }

        onProgress(Progress(Phase.Done, 1.0f, "Termux bootstrap ready"))
        return InstallResult(
            filesExtracted = filesExtracted,
            symlinksCreated = symlinksCreated,
            relocation = relocation,
            sha256 = actualSha256,
        )
    }

    /**
     * Run a real end-to-end execution check inside the installed Termux system.
     */
    fun verify(paths: TermuxPaths, timeoutMs: Long = 10_000L): VerifyResult {
        if (!isInstalled(paths)) {
            return VerifyResult(ok = false, detail = "内置 Termux 尚未安装")
        }
        return runCatching {
            val argv = TermuxEnvironment.buildShellCommand(paths, "echo $VERIFY_MARKER")
            val builder = TermuxEnvironment.configureProcessBuilder(
                ProcessBuilder(argv).redirectErrorStream(true),
                paths,
            )
            val proc = builder.start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.outputStream.close() }
                return VerifyResult(ok = false, detail = "Termux 自检超时（${timeoutMs / 1000} 秒）")
            }
            val code = proc.exitValue()
            val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            runCatching { proc.outputStream.close() }
            if (code == 0 && VERIFY_MARKER in out) {
                VerifyResult(ok = true, detail = "Termux 第二系统可用（原生执行通过）", exitCode = code)
            } else {
                VerifyResult(
                    ok = false,
                    detail = "Termux 自检未通过（exit $code）：${out.take(200)}",
                    exitCode = code,
                )
            }
        }.getOrElse { error ->
            VerifyResult(
                ok = false,
                detail = "无法启动 Termux Shell：${error::class.java.simpleName}: ${error.message}",
            )
        }
    }

    /**
     * Uninstall ONLY the Termux second system (`<files>/tmx` and `<cache>/tmx`).
     * Never touches Ubuntu `<files>/pi/` rootfs, sessions, or workspaces.
     */
    fun uninstall(paths: TermuxPaths, keepHome: Boolean = false): Boolean {
        runCatching { if (paths.cacheRoot.exists()) paths.cacheRoot.deleteRecursively() }
        return if (keepHome) {
            paths.stampFile.delete()
            paths.toolchainStampFile.delete()
            paths.engineStampFile.delete()
            paths.readyStampFile.delete()
            if (paths.prefix.exists()) paths.prefix.deleteRecursively() else true
        } else {
            if (paths.root.exists()) paths.root.deleteRecursively() else true
        }
    }

    private fun shouldMarkExecutable(entryName: String): Boolean =
        EXECUTABLE_PREFIXES.any { entryName.startsWith(it) } || entryName.endsWith(".sh")

    private fun findFirstRemainingPath(dir: File): String? {
        if (!dir.exists()) return null
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles()
            if (children.isNullOrEmpty()) {
                return cur.path
            }
            children.forEach { stack.addLast(it) }
        }
        return dir.path
    }
}
