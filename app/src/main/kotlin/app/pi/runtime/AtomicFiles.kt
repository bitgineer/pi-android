package app.pi.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide atomic filesystem primitives for files and immutable directory swaps.
 *
 * Pure JVM (zero Android imports) and API-26 safe so bare-JVM unit tests exercise the
 * exact same durability and rollback code paths that run on device.
 *
 * ## Guarantees
 * - **Files**: writes into a unique sibling temp file (`.<name>.tmp-<nano>-<seq>`),
 *   optionally `fsync`s, sets permissions before publish, and atomically replaces the
 *   target via `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` (falling back to
 *   `REPLACE_EXISTING` only if the underlying filesystem rejects `ATOMIC_MOVE`). Temp
 *   files are always cleaned up in `finally`.
 * - **Symlink safety**: if the target path is a pre-existing symlink (for example a stale
 *   symlink left by an older layout), it is unlinked before publishing so the move never
 *   follows or corrupts an unrelated file.
 * - **Directories**: swaps a fully staged sibling directory into `targetDir` using plain
 *   same-volume `rename(2)` — zero symlinks required (compatible with HarmonyOS / Android
 *   10 devices that forbid `symlink(2)` in app-private storage). If moving the new tree
 *   into place fails, the previous tree is restored immediately.
 */
object AtomicFiles {
    private val seq = AtomicLong(0L)

    fun nextToken(): String = "${System.nanoTime()}-${seq.incrementAndGet()}"

    /**
     * Atomically write [bytes] to [target].
     *
     * @throws IOException if the temp file cannot be written or renamed into place.
     */
    fun writeBytes(
        target: File,
        bytes: ByteArray,
        fsync: Boolean = false,
        executable: Boolean = false,
        worldReadable: Boolean = false,
        mode600: Boolean = false,
    ) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create parent directory: ${parent.path}")
        }
        val temp = File(parent, ".${target.name}.tmp-${nextToken()}")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                if (fsync) {
                    runCatching { out.fd.sync() }
                }
            }
            applyPermissions(
                file = temp,
                executable = executable,
                worldReadable = worldReadable,
                mode600 = mode600,
            )
            // Never follow a pre-existing symlink at target; replace the entry itself.
            if (runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(false)) {
                runCatching { Files.deleteIfExists(target.toPath()) }
            }
            moveAtomically(temp, target)
            // Re-assert mode after move for filesystems that adjust umask on rename.
            applyPermissions(
                file = target,
                executable = executable,
                worldReadable = worldReadable,
                mode600 = mode600,
            )
        } finally {
            if (temp.exists()) {
                runCatching { temp.delete() }
            }
        }
    }

    /** Atomically write UTF-8 [text] to [target]. */
    fun writeText(
        target: File,
        text: String,
        fsync: Boolean = false,
        executable: Boolean = false,
        worldReadable: Boolean = false,
        mode600: Boolean = false,
    ) {
        writeBytes(
            target = target,
            bytes = text.toByteArray(Charsets.UTF_8),
            fsync = fsync,
            executable = executable,
            worldReadable = worldReadable,
            mode600 = mode600,
        )
    }

    /**
     * Write [bytes] to [target] only when [target] is missing, is a symlink, lacks requested
     * execute permission, or differs in byte content. Returns `true` if a write occurred.
     */
    fun writeBytesIfChanged(
        target: File,
        bytes: ByteArray,
        fsync: Boolean = false,
        executable: Boolean = false,
        worldReadable: Boolean = false,
        mode600: Boolean = false,
    ): Boolean {
        val isSymlink = runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(false)
        val matches = !isSymlink &&
            target.isFile &&
            (!executable || target.canExecute()) &&
            target.length() == bytes.size.toLong() &&
            runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)
        if (matches) return false
        writeBytes(
            target = target,
            bytes = bytes,
            fsync = fsync,
            executable = executable,
            worldReadable = worldReadable,
            mode600 = mode600,
        )
        return true
    }

    /** UTF-8 variant of [writeBytesIfChanged]. Returns `true` if a write occurred. */
    fun writeTextIfChanged(
        target: File,
        text: String,
        fsync: Boolean = false,
        executable: Boolean = false,
        worldReadable: Boolean = false,
        mode600: Boolean = false,
    ): Boolean = writeBytesIfChanged(
        target = target,
        bytes = text.toByteArray(Charsets.UTF_8),
        fsync = fsync,
        executable = executable,
        worldReadable = worldReadable,
        mode600 = mode600,
    )

    /**
     * Atomically swap [stagingDir] into [targetDir] using plain same-volume `rename(2)`
     * (zero symlinks).
     *
     * If [targetDir] already exists, it is first renamed to a sibling backup directory
     * (`.<name>.prev-<token>`), [stagingDir] is renamed into [targetDir], and the backup
     * directory is returned so the caller can delete it asynchronously. If the second rename
     * fails, the backup is moved back into [targetDir] before rethrowing.
     */
    fun swapDirectory(stagingDir: File, targetDir: File): File? {
        if (!stagingDir.isDirectory) {
            throw IOException("Staging directory does not exist: ${stagingDir.path}")
        }
        val parent = targetDir.parentFile
            ?: throw IOException("Target directory has no parent: ${targetDir.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create parent directory: ${parent.path}")
        }

        val targetExists = targetDir.exists() ||
            runCatching { Files.isSymbolicLink(targetDir.toPath()) }.getOrDefault(false)
        val backupDir = if (targetExists) {
            File(parent, ".${targetDir.name}.prev-${nextToken()}")
        } else {
            null
        }

        if (backupDir != null) {
            moveDirectory(targetDir, backupDir)
        }
        return try {
            moveDirectory(stagingDir, targetDir)
            backupDir
        } catch (err: Throwable) {
            if (backupDir != null && backupDir.exists() && !targetDir.exists()) {
                runCatching { moveDirectory(backupDir, targetDir) }
            }
            throw err
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun moveDirectory(src: File, dst: File) {
        if (src.renameTo(dst)) return
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath())
        }
    }

    private fun applyPermissions(
        file: File,
        executable: Boolean,
        worldReadable: Boolean,
        mode600: Boolean,
    ) {
        if (mode600) {
            runCatching {
                file.setReadable(false, false)
                file.setWritable(false, false)
                file.setExecutable(false, false)
                file.setReadable(true, true)
                file.setWritable(true, true)
            }
            return
        }
        if (worldReadable) {
            runCatching { file.setReadable(true, false) }
        }
        if (executable) {
            runCatching { file.setExecutable(true, false) }
        }
    }
}
