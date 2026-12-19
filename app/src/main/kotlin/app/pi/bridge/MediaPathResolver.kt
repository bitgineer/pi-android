package app.pi.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.os.Build
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.PiPaths
import java.io.File

/**
 * Resolves paths supplied by the Linux guest agent (guest absolute paths, workspace-relative
 * paths, `/sdcard/...`, or `content://` URIs) into host [File]s or [Uri]s, and maps host
 * output paths back to guest-visible paths.
 */
object MediaPathResolver {

    private const val FALLBACK_OUT_SUBDIR = "pi-media-out"

    /** Request-scoped host working directory propagated from the guest tool's `ctx.cwd`. */
    private val requestCwdHost = ThreadLocal<String?>()

    private fun piPaths(context: Context): PiPaths = PiPaths(
        filesDir = context.filesDir,
        nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
    )

    private fun activeWorkspaceHost(context: Context): String? =
        requestCwdHost.get()?.takeIf { it.isNotBlank() }
            ?: runCatching { DeviceWorkspace.resolveHostPath(context) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: DeviceWorkspace.shellPath()

    private fun defaultOutputBase(context: Context): File =
        activeWorkspaceHost(context)?.let { File(it) }
            ?: File(context.cacheDir, FALLBACK_OUT_SUBDIR)

    private fun roots(context: Context, fallbackWorkspaceHost: String? = null): GuestPathRoots {
        val paths = piPaths(context)
        val activeLayout = paths.layout()
        return GuestPathRoots(
            rootfs = paths.rootfs.absolutePath,
            agentDir = activeLayout.hostAgentDir.absolutePath,
            workspaceHost = activeWorkspaceHost(context) ?: fallbackWorkspaceHost,
            storage = "/storage/emulated/0",
            homeHost = activeLayout.hostHome.absolutePath,
            ubuntuAgentDir = paths.ubuntuAgentDir.absolutePath,
            termuxTmp = if (paths.activeSystem == app.pi.runtime.termux.GuestSystem.Termux) {
                paths.termux.tmp.absolutePath
            } else {
                null
            },
        )
    }

    /** Returns the currently active request-scoped host cwd (if inside [withRequestCwd]), or null. */
    fun currentRequestCwd(): String? = requestCwdHost.get()

    /**
     * Resolves an optional directory path (guest, workspace-relative, or host) into an existing
     * allowed host [File] directory, or returns null when invalid or outside allowed roots.
     */
    internal fun resolveExistingDirectory(context: Context, rawPath: String): File? {
        val cleaned = normalizeRaw(rawPath)
        if (cleaned.isEmpty()) return null
        return resolveOptionalCwdHostDir(context, cleaned)?.let { File(it) }
    }

    /**
     * Executes [block] with an optional request-scoped working directory [rawCwd] (supplied by the
     * guest Pi tool's `ctx.cwd`) so relative paths like `music/Cattails.mp3` resolve accurately even
     * if the agent `cd`'d into a subdirectory or switched workspaces without restarting the bridge.
     */
    fun <T> withRequestCwd(context: Context, rawCwd: String?, block: () -> T): T {
        val cleaned = rawCwd?.let { normalizeRaw(it) }.orEmpty()
        if (cleaned.isEmpty()) return block()
        val resolvedDir = resolveOptionalCwdHostDir(context, cleaned)
        if (resolvedDir == null) return block()
        val prev = requestCwdHost.get()
        requestCwdHost.set(resolvedDir)
        return try {
            block()
        } finally {
            if (prev == null) requestCwdHost.remove() else requestCwdHost.set(prev)
        }
    }

    private fun resolveOptionalCwdHostDir(context: Context, cleaned: String): String? {
        val allowed = allowedRoots(context)
        val blocked = blockedSensitivePaths(context)
        val direct = File(cleaned)
        if (direct.isAbsolute && direct.isDirectory) {
            val canonical = canonicalOf(direct)
            if (isAllowedTarget(canonical.path, allowed, blocked)) return canonical.path
        }
        val baseRoots = roots(context, fallbackWorkspaceHost = null)
        for (cand in GuestPathMapping.candidates(listOf(cleaned), baseRoots)) {
            val dir = File(cand)
            if (!dir.isDirectory) continue
            val canonical = canonicalOf(dir)
            if (isAllowedTarget(canonical.path, allowed, blocked)) return canonical.path
        }
        return null
    }

    /** Strips surrounding whitespace and an optional leading `@` prefix (used by LLM tool calls). */
    private fun normalizeRaw(raw: String): String =
        raw.trim().removePrefix("@").trim()

    private fun canonicalOf(file: File): File =
        runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }

    /**
     * Expands Android's `/data/data/<pkg>` <-> `/data/user/0/<pkg>` bind-mount aliases symmetrically.
     * MUST be applied identically to BOTH [allowedRoots] AND [blockedSensitivePaths] so credential
     * denials can never be bypassed via an alternate mount spelling.
     */
    internal fun expandAppDataAliases(rawPath: String): List<String> {
        val clean = rawPath.trimEnd('/')
        if (clean.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>(3)
        out.add(clean)
        if (clean.startsWith("/data/user/0/")) {
            out.add("/data/data/" + clean.removePrefix("/data/user/0/"))
        } else if (clean.startsWith("/data/data/")) {
            out.add("/data/user/0/" + clean.removePrefix("/data/data/"))
        }
        return out.toList()
    }

    private fun addExpandedPath(target: LinkedHashSet<String>, file: File) {
        for (alias in expandAppDataAliases(canonicalOf(file).path)) {
            target.add(alias)
        }
        for (alias in expandAppDataAliases(file.absolutePath)) {
            target.add(alias)
        }
    }

    private fun allowedRoots(context: Context): List<String> {
        val paths = piPaths(context)
        val candidates = ArrayList<File>(20).apply {
            activeWorkspaceHost(context)?.let { add(File(it)) }
            runCatching { DeviceWorkspace.resolveHostDir(context) }.getOrNull()?.let { add(it) }
            runCatching { app.pi.runtime.WorkspaceStore.externals(context) }
                .getOrDefault(emptyList())
                .forEach { add(File(it)) }
            add(paths.rootfs)
            add(paths.projectsRoot)
            add(paths.tmp)
            add(paths.termux.root)
            add(paths.termux.home)
            add(paths.termux.prefix)
            add(paths.termux.tmp)
            add(paths.termux.projectsRoot)
            add(paths.termux.cacheRoot)
            add(File(context.cacheDir, FALLBACK_OUT_SUBDIR))
            add(File(context.cacheDir, app.pi.bridge.studio.PiStudioEngine.STUDIO_CACHE_DIR))
            add(File(context.cacheDir, "studio_verify"))
            add(File(context.filesDir, FALLBACK_OUT_SUBDIR))
            context.externalCacheDir?.let { add(it) }
            context.getExternalFilesDir(null)?.let { add(it) }
            add(File("/storage/emulated/0"))
            add(File("/sdcard"))
            add(File("/storage/self/primary"))
        }
        val out = LinkedHashSet<String>()
        for (dir in candidates) {
            addExpandedPath(out, dir)
        }
        return out.toList()
    }

    /** Read-only system font directories allowed for reading custom subtitle/overlay `fontPath`s. */
    private fun readOnlyFontRoots(): List<String> {
        val out = LinkedHashSet<String>()
        for (path in listOf("/system/fonts", "/product/fonts", "/system_ext/fonts")) {
            val f = File(path)
            out.add(path)
            val canon = canonicalOf(f).path.trimEnd('/')
            if (canon.isNotEmpty()) out.add(canon)
        }
        return out.toList()
    }

    /**
     * Read-only bundled media asset roots (`opt/pi/media/skills` under Ubuntu rootfs and Termux
     * `$PREFIX`) so `pimedia sfx path <name>`, bundled CSS themes, and frame presets can be read
     * by `studio`, `media_library`, and WebView while `~/.pi/agent` remains 100% blocked with
     * zero exception holes and writes into `opt/pi/media` remain strictly forbidden.
     */
    private fun readOnlyBuiltinSkillRoots(context: Context): List<String> {
        val paths = piPaths(context)
        val out = LinkedHashSet<String>()
        for (dir in listOf(
            File(paths.rootfs, "opt/pi/media/skills"),
            File(paths.termux.prefix, "opt/pi/media/skills"),
        )) {
            addExpandedPath(out, dir)
        }
        return out.toList()
    }

    internal fun isWithinAllowedRoots(canonicalPath: String, allowed: List<String>): Boolean {
        val aliases = expandAppDataAliases(canonicalPath)
        if (aliases.isEmpty()) return false
        return aliases.any { clean ->
            allowed.any { root ->
                clean == root || clean.startsWith("$root/")
            }
        }
    }

    private val allowedContentAuthorities = setOf(
        "media",
        "com.android.providers.media",
        "com.android.providers.media.documents",
        "com.android.providers.downloads.documents",
        "com.android.externalstorage.documents",
    )

    internal fun isAllowedContentAuthority(authority: String?): Boolean {
        if (authority.isNullOrBlank()) return false
        return authority.lowercase() in allowedContentAuthorities
    }

    /** Strips anything unsafe for a single filename/id segment (no slashes, `..`, or control chars). */
    fun sanitizeFileToken(raw: String, fallback: String = "item", maxLen: Int = 48): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_')
        return cleaned.take(maxLen).ifEmpty { fallback }
    }

    private fun blockedSensitivePaths(context: Context): List<String> {
        val paths = piPaths(context)
        val candidates = listOf(
            paths.agentDir,
            paths.ubuntuAgentDir,
            paths.termux.agentDir,
            File(paths.rootfs, "root/.pi/agent/auth.json"),
            File(paths.rootfs, "root/.pi/agent/mcp-auth.json"),
            File(paths.rootfs, "root/.pi/agent/device-bridge.json"),
            File(paths.rootfs, "root/.pi/device-bridge.json"),
            File(paths.termux.agentDir, "auth.json"),
            File(paths.termux.agentDir, "mcp-auth.json"),
            File(paths.termux.agentDir, "device-bridge.json"),
            paths.termux.bridgeFile,
            File(paths.home, "device-bridge-audit.log"),
            // Immutable App-managed media store: readable via readOnlyBuiltinSkillRoots, never writable.
            File(paths.rootfs, "opt/pi/media"),
            File(paths.termux.prefix, "opt/pi/media"),
        )
        val out = LinkedHashSet<String>()
        for (item in candidates) {
            addExpandedPath(out, item)
        }
        return out.toList()
    }

    internal fun isPathBlocked(canonicalPath: String, blockedPaths: List<String>): Boolean {
        val aliases = expandAppDataAliases(canonicalPath)
        if (aliases.isEmpty()) return true
        return aliases.any { clean ->
            blockedPaths.any { blocked ->
                clean == blocked || clean.startsWith("$blocked/")
            }
        }
    }

    /**
     * Pure helper for read-only path policy: allows [canonicalPath] when it is within [allowed]
     * and either not in [blocked] OR explicitly inside a read-only exception root such as
     * `opt/pi/media/skills` (never matching `agentDir` or credential files).
     */
    internal fun isAllowedReadTarget(
        canonicalPath: String,
        allowed: List<String>,
        blocked: List<String>,
        readOnlyExceptions: List<String>,
    ): Boolean {
        if (readOnlyExceptions.isNotEmpty() && isWithinAllowedRoots(canonicalPath, readOnlyExceptions)) {
            return true
        }
        return isWithinAllowedRoots(canonicalPath, allowed) && !isPathBlocked(canonicalPath, blocked)
    }

    /** True when [file] resolves inside any protected agent/bridge credential or immutable media store path (excluding read-only `opt/pi/media/skills`). */
    internal fun isSensitiveFile(context: Context, file: File): Boolean {
        val canonical = canonicalOf(file).path
        if (isWithinAllowedRoots(canonical, readOnlyBuiltinSkillRoots(context))) return false
        return isPathBlocked(canonical, blockedSensitivePaths(context))
    }

    private fun isAllowedTarget(
        canonicalPath: String,
        allowed: List<String>,
        blocked: List<String>,
    ): Boolean = isWithinAllowedRoots(canonicalPath, allowed) && !isPathBlocked(canonicalPath, blocked)

    private fun requireAllowedFile(context: Context, file: File, rawLabel: String): File {
        val canonical = canonicalOf(file)
        val allowed = allowedRoots(context)
        val blocked = blockedSensitivePaths(context)
        if (!isAllowedTarget(canonical.path, allowed, blocked)) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BLOCKED_BY_POLICY,
                    reason = "路径超出允许的媒体读写目录或命中受保护凭据文件：$rawLabel",
                    hint = "仅允许访问工作区、普通 guest 文件、外部存储（/sdcard）或应用媒体输出子目录，禁止读写桥接令牌与认证目录。",
                ),
            )
        }
        return canonical
    }

    /** True when [raw] is a `content://` URI string. */
    fun isContentUri(raw: String): Boolean =
        normalizeRaw(raw).startsWith("content://", ignoreCase = true)

    /** Resolves an existing input source to a [Uri] (either allowlisted `content://` or `file://`). */
    fun resolveInputUri(context: Context, raw: String): Uri {
        val cleaned = normalizeRaw(raw)
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少输入路径或 URI。"))
        }
        if (cleaned.startsWith("content://", ignoreCase = true)) {
            val parsed = Uri.parse(cleaned)
            if (!isAllowedContentAuthority(parsed.authority)) {
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BLOCKED_BY_POLICY,
                        reason = "拒绝访问非媒体库的 content:// URI：${parsed.authority ?: "(empty)"}",
                        hint = "仅允许访问系统 MediaStore / Documents 媒体 URI，禁止读取其他应用的 ContentProvider。",
                    ),
                )
            }
            return parsed
        }
        if (cleaned.startsWith("file://", ignoreCase = true)) {
            val parsedPath = Uri.parse(cleaned).path.orEmpty()
            if (parsedPath.isEmpty()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 file:// URI：$cleaned"))
            }
            val file = resolveExistingFile(context, parsedPath)
            return Uri.fromFile(file)
        }
        val file = resolveExistingFile(context, cleaned)
        return Uri.fromFile(file)
    }

    /** Resolves an existing input file on the Android host filesystem within allowed boundaries. */
    fun resolveExistingFile(context: Context, raw: String): File {
        val cleaned = normalizeRaw(raw)
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "文件路径不能为空。"))
        }
        val readAllowed = allowedRoots(context) + readOnlyFontRoots()
        val readExceptions = readOnlyBuiltinSkillRoots(context)
        val blocked = blockedSensitivePaths(context)
        var blockedMatch = false

        val direct = File(cleaned)
        if (direct.isAbsolute && direct.isFile) {
            val canonical = canonicalOf(direct)
            if (isAllowedReadTarget(canonical.path, readAllowed, blocked, readExceptions)) return canonical
            blockedMatch = true
        }

        val candidates = GuestPathMapping.candidates(
            listOf(cleaned),
            roots(context, fallbackWorkspaceHost = File(context.cacheDir, FALLBACK_OUT_SUBDIR).absolutePath),
        )
        for (candidate in candidates) {
            val f = File(candidate)
            if (!f.isFile) continue
            val canonical = canonicalOf(f)
            if (isAllowedReadTarget(canonical.path, readAllowed, blocked, readExceptions)) return canonical
            blockedMatch = true
        }

        if (blockedMatch) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BLOCKED_BY_POLICY,
                    reason = "拒绝访问受保护路径：$cleaned",
                    hint = "禁止读取应用私有目录、桥接令牌、认证凭据或越界路径。",
                ),
            )
        }
        throw DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.NOT_FOUND,
                reason = "找不到文件：$cleaned",
                hint = "请传入工作区内的相对路径、guest 绝对路径或 MediaStore content:// URI。",
            ),
        )
    }

    /**
     * Resolves an output file path (creating parent directories if needed).
     * Relative paths resolve inside the active workspace (or `cacheDir/pi-media-out` when
     * no workspace is active); guest paths map to host paths and are validated against
     * allowed directory boundaries.
     */
    fun resolveOutputFile(context: Context, raw: String?, defaultName: String): File {
        val cleaned = raw?.let { normalizeRaw(it) }.orEmpty()
        val fallbackBase = defaultOutputBase(context)
        val rawTarget = if (cleaned.isEmpty()) {
            File(fallbackBase, defaultName)
        } else {
            val r = roots(context, fallbackWorkspaceHost = fallbackBase.absolutePath)
            val mapped = GuestPathMapping.candidates(listOf(cleaned), r).firstOrNull()
            when {
                mapped != null -> {
                    val f = File(mapped)
                    if (f.isAbsolute) f else File(fallbackBase, mapped)
                }
                cleaned.startsWith("/") -> File(cleaned)
                else -> File(fallbackBase, cleaned)
            }
        }
        val target = requireAllowedFile(context, rawTarget, cleaned.ifEmpty { defaultName })
        if (target.exists() && target.isDirectory) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "目标输出路径是一个目录，请提供具体文件名：${target.absolutePath}"),
            )
        }
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "无法创建输出目录：${parent.absolutePath}"),
            )
        }
        return target
    }

    /** Resolves an output directory (creating it if needed) within allowed boundaries. */
    fun resolveOutputDir(context: Context, raw: String?, defaultSubdir: String): File {
        val cleaned = raw?.let { normalizeRaw(it) }.orEmpty()
        val fallbackBase = defaultOutputBase(context)
        val rawDir = if (cleaned.isEmpty()) {
            File(fallbackBase, defaultSubdir)
        } else {
            val r = roots(context, fallbackWorkspaceHost = fallbackBase.absolutePath)
            val mapped = GuestPathMapping.candidates(listOf(cleaned), r).firstOrNull()
            when {
                mapped != null -> {
                    val f = File(mapped)
                    if (f.isAbsolute) f else File(fallbackBase, mapped)
                }
                cleaned.startsWith("/") -> File(cleaned)
                else -> File(fallbackBase, cleaned)
            }
        }
        val dir = requireAllowedFile(context, rawDir, cleaned.ifEmpty { defaultSubdir })
        if (dir.exists() && !dir.isDirectory) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "目标路径已存在且不是目录：${dir.absolutePath}"),
            )
        }
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "无法创建输出目录：${dir.absolutePath}"),
            )
        }
        return dir
    }

    /** Maps a host [File] back to the active guest system path so the agent can read/inspect it directly. */
    fun toGuestPath(context: Context, hostFile: File): String {
        val paths = piPaths(context)
        return paths.hostToGuest(hostFile)
    }

    /**
     * Decodes a workspace file path or MediaStore `content://` URI into a [Bitmap] using
     * Android 9+ [ImageDecoder] (auto-EXIF orientation, native HEIF/WebP/HDR support, single-pass
     * target scaling) with a bounded [BitmapFactory] + [ExifInterface] fallback for API 26–27.
     */
    fun decodeBitmap(
        context: Context,
        rawSource: String,
        maxSide: Int = 4096,
        allowHardware: Boolean = false,
    ): Bitmap {
        val uri = resolveInputUri(context, rawSource)
        val limit = maxSide.coerceIn(64, 8192)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = if (uri.scheme == "file") {
                    ImageDecoder.createSource(File(requireNotNull(uri.path)))
                } else {
                    ImageDecoder.createSource(context.contentResolver, uri)
                }
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = if (allowHardware) {
                        ImageDecoder.ALLOCATOR_HARDWARE
                    } else {
                        ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val longest = maxOf(srcW, srcH)
                    if (longest > limit && srcW > 0 && srcH > 0) {
                        val scale = limit.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            (srcW * scale).toInt().coerceAtLeast(1),
                            (srcH * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            } else {
                decodeBitmapLegacy(context, uri, rawSource, limit)
            }
        } catch (e: DeviceActionException) {
            throw e
        } catch (e: Exception) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BAD_REQUEST,
                    reason = "无法解码图片：$rawSource（${e.message ?: e::class.java.simpleName}）",
                ),
            )
        }
    }

    private fun decodeBitmapLegacy(
        context: Context,
        uri: Uri,
        rawSource: String,
        limit: Int,
    ): Bitmap {
        fun open() = if (uri.scheme == "file") {
            File(requireNotNull(uri.path)).inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法打开图片：$rawSource"))
        }

        val orientation = runCatching {
            open().use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest > 0 && longest / sample > limit) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = open().use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码图片：$rawSource"))

        return applyExifOrientation(decoded, orientation)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) {
            bitmap.recycle()
        }
        return transformed
    }
}
