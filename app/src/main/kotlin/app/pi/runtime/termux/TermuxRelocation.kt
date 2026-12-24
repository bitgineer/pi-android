package app.pi.runtime.termux

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/**
 * Pure, binary-safe in-place 16-byte prefix relocator for the built-in Termux Second System.
 *
 * Replaces BOTH hardcoded 16-byte Termux markers across ELF binaries (`DT_RUNPATH`, `.rodata`),
 * shared libraries, scripts, config files, and symlinks without shifting a single byte offset:
 *  1. `com.termux/files` (16B) -> `app.pi/files/tmx` (16B)
 *  2. `com.termux/cache` (16B) -> `app.pi/cache/tmx` (16B)
 *
 * Preserves:
 *  - POSIX file permissions / executable bits (modifies files in-place via [RandomAccessFile]).
 *  - Compressed archive extensions (`.zip`, `.jar`, `.apk`, `.gz`, `.xz`, `.zst`, etc.).
 *  - Non-filesystem Termux identifiers (`.termuxam`, `.x11.`).
 */
object TermuxRelocation {

    /** Compressed / binary container extensions where raw string patching could corrupt checksums. */
    private val SKIP_EXTENSIONS: Set<String> = setOf(
        "apk", "jar", "zip", "aar", "whl", "dex", "jmod",
        "png", "jpg", "jpeg", "webp", "gif",
        "gz", "xz", "bz2", "zst", "lz4",
    )

    /** Trailing byte sequences immediately after the marker that belong to IPC / package IDs, not paths. */
    private val PRESERVED_SUFFIXES: List<ByteArray> = listOf(
        ".termuxam".toByteArray(Charsets.US_ASCII),
        ".x11.".toByteArray(Charsets.US_ASCII),
    )

    /** Equal-length ASCII replacement pair for zero-offset ELF/script patching. */
    data class ReplacementPair(
        val original: String,
        val target: String,
    ) {
        val originalBytes: ByteArray = original.toByteArray(Charsets.US_ASCII)
        val targetBytes: ByteArray = target.toByteArray(Charsets.US_ASCII)

        init {
            require(originalBytes.isNotEmpty() && originalBytes.size == targetBytes.size) {
                "Relocation markers must be non-empty and identical in byte length: " +
                    "'$original' (${originalBytes.size}) vs '$target' (${targetBytes.size})"
            }
        }
    }

    data class Report(
        val filesScanned: Int,
        val filesPatched: Int,
        val symlinksRewritten: Int,
        val occurrencesReplaced: Int,
    )

    /** Default dual 16-byte replacement pairs (`files` + `cache`) for [packageName]. */
    fun defaultPairs(packageName: String = TermuxPaths.DEFAULT_PACKAGE_NAME): List<ReplacementPair> = listOf(
        ReplacementPair(TermuxPaths.ORIGINAL_MARKER, TermuxPaths.targetMarkerFor(packageName)),
        ReplacementPair(TermuxPaths.ORIGINAL_CACHE_MARKER, TermuxPaths.targetCacheMarkerFor(packageName)),
    )

    /** Dual 16-byte replacement pairs derived from [paths]. */
    fun pairsFor(paths: TermuxPaths): List<ReplacementPair> = listOf(
        ReplacementPair(TermuxPaths.ORIGINAL_MARKER, paths.targetMarker()),
        ReplacementPair(TermuxPaths.ORIGINAL_CACHE_MARKER, paths.targetCacheMarker()),
    )

    /**
     * Derive the effective replacement pairs for callers that pass a single `files` marker
     * (keeps existing call sites & tests automatically relocating `com.termux/cache` too).
     */
    private fun pairsForSingleMarker(originalMarker: String, targetMarker: String): List<ReplacementPair> {
        val primary = ReplacementPair(originalMarker, targetMarker)
        if (originalMarker == TermuxPaths.ORIGINAL_MARKER && targetMarker.contains("/files/")) {
            val cacheTarget = targetMarker.replaceFirst("/files/", "/cache/")
            if (cacheTarget.toByteArray(Charsets.US_ASCII).size == TermuxPaths.ORIGINAL_CACHE_MARKER_BYTES.size) {
                return listOf(
                    primary,
                    ReplacementPair(TermuxPaths.ORIGINAL_CACHE_MARKER, cacheTarget),
                )
            }
        }
        return listOf(primary)
    }

    /**
     * Walk [rootDir] without following symlinks, rewriting every symlink target and patching
     * every eligible regular file using all [pairs].
     */
    fun relocateTree(
        rootDir: File,
        pairs: List<ReplacementPair>,
    ): Report {
        require(pairs.isNotEmpty()) { "At least one relocation pair is required" }
        if (!rootDir.exists()) {
            return Report(0, 0, 0, 0)
        }

        var filesScanned = 0
        var filesPatched = 0
        var symlinksRewritten = 0
        var occurrencesReplaced = 0

        val stack = ArrayDeque<File>()
        stack.addLast(rootDir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val path = current.toPath()
            if (Files.isSymbolicLink(path)) {
                if (rewriteSymlinkIfNeeded(path, pairs)) {
                    symlinksRewritten++
                    occurrencesReplaced++
                }
                continue
            }
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                val children = current.listFiles() ?: continue
                for (child in children) {
                    stack.addLast(child)
                }
                continue
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
            if (shouldSkipFile(current)) continue
            filesScanned++
            val replaced = patchFileInPlace(current, pairs)
            if (replaced > 0) {
                filesPatched++
                occurrencesReplaced += replaced
            }
        }

        return Report(
            filesScanned = filesScanned,
            filesPatched = filesPatched,
            symlinksRewritten = symlinksRewritten,
            occurrencesReplaced = occurrencesReplaced,
        )
    }

    /**
     * Convenience overload preserving existing callers while automatically applying BOTH
     * `com.termux/files` and `com.termux/cache` 16-byte replacements.
     */
    fun relocateTree(
        rootDir: File,
        targetMarker: String = TermuxPaths.targetMarkerFor(),
        originalMarker: String = TermuxPaths.ORIGINAL_MARKER,
    ): Report = relocateTree(
        rootDir = rootDir,
        pairs = pairsForSingleMarker(originalMarker, targetMarker),
    )

    /** Pure in-memory multi-pair byte-array patcher (relocates both `files` and `cache` by default). */
    fun patchBytesInPlace(
        buffer: ByteArray,
        pairs: List<ReplacementPair> = defaultPairs(),
    ): Int {
        var total = 0
        for (pair in pairs) {
            total += patchBytesSinglePair(buffer, pair.originalBytes, pair.targetBytes)
        }
        return total
    }

    /** Backwards-compatible single-pair in-memory byte-array patcher. */
    fun patchBytesInPlace(
        buffer: ByteArray,
        original: ByteArray,
        target: ByteArray,
    ): Int = patchBytesSinglePair(buffer, original, target)

    private fun patchBytesSinglePair(
        buffer: ByteArray,
        original: ByteArray,
        target: ByteArray,
    ): Int {
        require(original.size == target.size && original.isNotEmpty()) {
            "Original and target markers must have equal non-zero byte length"
        }
        val needleLen = original.size
        if (buffer.size < needleLen) return 0

        var replaced = 0
        var i = 0
        val limit = buffer.size - needleLen
        while (i <= limit) {
            if (matchesAt(buffer, i, original) && !hasPreservedSuffix(buffer, i + needleLen)) {
                System.arraycopy(target, 0, buffer, i, needleLen)
                replaced++
                i += needleLen
            } else {
                i++
            }
        }
        return replaced
    }

    /**
     * Patch [file] in-place using [RandomAccessFile] so file inode, owner, and POSIX mode bits
     * (`0755`, etc.) are preserved identically without creating extra copies.
     */
    fun patchFileInPlace(
        file: File,
        pairs: List<ReplacementPair> = defaultPairs(),
    ): Int {
        val minNeedle = pairs.minOfOrNull { it.originalBytes.size } ?: return 0
        val maxNeedle = pairs.maxOfOrNull { it.originalBytes.size } ?: return 0
        val fileLen = file.length()
        if (fileLen < minNeedle.toLong()) return 0

        // Files up to 32 MiB are read once and written back only if at least one match is found.
        if (fileLen <= 32L * 1024L * 1024L) {
            val bytes = file.readBytes()
            val count = patchBytesInPlace(bytes, pairs)
            if (count > 0) {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0L)
                    raf.write(bytes)
                }
            }
            return count
        }

        // Chunked overlapping scan for very large shared libraries / binaries (>32 MiB).
        val chunkSize = 4 * 1024 * 1024
        val overlap = maxNeedle + 16
        val buf = ByteArray(chunkSize + overlap)
        var totalReplaced = 0
        RandomAccessFile(file, "rw").use { raf ->
            var offset = 0L
            while (offset < fileLen) {
                raf.seek(offset)
                val toRead = minOf(buf.size.toLong(), fileLen - offset).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read < minNeedle) break
                val slice = if (read == buf.size) buf else buf.copyOf(read)
                val count = patchBytesInPlace(slice, pairs)
                if (count > 0) {
                    raf.seek(offset)
                    raf.write(slice, 0, read)
                    totalReplaced += count
                }
                if (offset + read >= fileLen) break
                offset += (read - overlap).coerceAtLeast(1)
            }
        }
        return totalReplaced
    }

    /** Backwards-compatible single-pair in-place file patcher. */
    fun patchFileInPlace(
        file: File,
        original: ByteArray,
        target: ByteArray,
    ): Int = patchFileInPlace(
        file = file,
        pairs = listOf(ReplacementPair(String(original, Charsets.US_ASCII), String(target, Charsets.US_ASCII))),
    )

    /**
     * Relocate an unpacked Termux `.deb` tree (`dpkg-deb -R <deb> <unpackedDir>`):
     *  1. Moves `<unpackedDir>/data/data/com.termux/files` -> `<unpackedDir>/data/data/<targetMarker>`
     *     and `<unpackedDir>/data/data/com.termux/cache` -> `<unpackedDir>/data/data/<cacheTarget>`
     *     so `dpkg` unpacks payload files into our isolated Termux prefix & cache.
     *  2. Runs binary-safe dual-marker [relocateTree] across the entire unpacked `.deb` (including
     *     `DEBIAN/` maintainer scripts, ELF binaries, shared libraries, and symlinks).
     */
    fun relocateDebTree(
        unpackedDir: File,
        pairs: List<ReplacementPair>,
    ): Report {
        for (pair in pairs) {
            val origTree = File(unpackedDir, "data/data/${pair.original}")
            val targetTree = File(unpackedDir, "data/data/${pair.target}")
            if (origTree.exists()) {
                targetTree.parentFile?.mkdirs()
                if (!origTree.renameTo(targetTree)) {
                    Files.move(origTree.toPath(), targetTree.toPath())
                }
            }
        }
        val origTermuxRoot = File(unpackedDir, "data/data/com.termux")
        if (origTermuxRoot.isDirectory && origTermuxRoot.listFiles().isNullOrEmpty()) {
            origTermuxRoot.delete()
        }
        val report = relocateTree(
            rootDir = unpackedDir,
            pairs = pairs,
        )
        normalizeDebControlPermissions(unpackedDir)
        return report
    }

    /**
     * Normalize `DEBIAN/` control directory and maintainer script permissions before `dpkg-deb -b`.
     *
     * Upstream Termux packages (e.g. `nodejs-lts`) and Android's default `0077` process umask can
     * leave `DEBIAN/` at `0700` or maintainer scripts (`preinst`, `postinst`, `prerm`, `postrm`,
     * `config`) at `0644`, causing `dpkg-deb -b` to abort with:
     * `maintainer script 'preinst' has bad permissions 644 (must be >=0555 and <=0775)`.
     */
    fun normalizeDebControlPermissions(unpackedDir: File) {
        val debianDir = File(unpackedDir, "DEBIAN")
        if (!debianDir.isDirectory) return
        setPosixMode(debianDir, "rwxr-xr-x", executable = true)
        val children = debianDir.listFiles() ?: return
        for (entry in children) {
            val path = entry.toPath()
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                continue
            }
            if (entry.name in DEB_MAINTAINER_SCRIPTS || startsWithShebang(entry)) {
                setPosixMode(entry, "rwxr-xr-x", executable = true)
            } else {
                setPosixMode(entry, "rw-r--r--", executable = false)
            }
        }
    }

    private val DEB_MAINTAINER_SCRIPTS: Set<String> = setOf(
        "preinst",
        "postinst",
        "prerm",
        "postrm",
        "config",
    )

    private fun startsWithShebang(file: File): Boolean = runCatching {
        if (file.length() < 2L) return false
        RandomAccessFile(file, "r").use { raf ->
            raf.read() == '#'.code && raf.read() == '!'.code
        }
    }.getOrDefault(false)

    /**
     * Normalize POSIX permissions across an installed Termux `$PREFIX` tree without following
     * symlinks out of [prefixDir].
     *
     * Repairs environments damaged by Android's `0077` umask, legacy `0711`/`0600` unpacks, or
     * upstream Termux `.deb` files packed as `0700`/`0600`:
     *  - Directories -> `0755` (`rwxr-xr-x`)
     *  - Regular files under executable directories (`bin/`, `libexec/`, `lib/apt/methods/`,
     *    `lib/bash/`, `lib/git-core/`, `lib/gnupg/`, `lib/node_modules/.bin/`), `*.sh`, or files
     *    already carrying any execute bit -> `0755` (`rwxr-xr-x`)
     *  - Regular-file targets of symlinks inside `bin/`, `libexec/`, or `lib/node_modules/.bin/`
     *    (e.g. `bin/npm -> ../lib/node_modules/npm/bin/npm-cli.js`, `bin/corepack -> ...`) -> `0755`
     *  - All other regular files (shared libraries `*.so*`, headers, configs, etc.) -> `0644`
     *
     * Returns the number of filesystem nodes normalized.
     */
    fun normalizePrefixPermissions(prefixDir: File): Int {
        if (!prefixDir.isDirectory) return 0
        val canonicalPrefix = runCatching { prefixDir.canonicalFile }.getOrDefault(prefixDir)
        val prefixSlash = canonicalPrefix.path.trimEnd(File.separatorChar) + File.separatorChar
        var normalized = 0
        val symlinkExecTargets = mutableListOf<File>()

        setPosixMode(canonicalPrefix, "rwxr-xr-x", executable = true)
        normalized++

        val stack = ArrayDeque<File>()
        stack.addLast(canonicalPrefix)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                val path = child.toPath()
                val rel = child.path.removePrefix(prefixSlash).replace(File.separatorChar, '/')
                if (Files.isSymbolicLink(path)) {
                    if (isExecutablePrefixPath(rel)) {
                        resolveSymlinkTargetInside(child, canonicalPrefix)?.let { target ->
                            symlinkExecTargets += target
                        }
                    }
                    continue
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    setPosixMode(child, "rwxr-xr-x", executable = true)
                    normalized++
                    stack.addLast(child)
                    continue
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
                val shouldBeExec = isExecutablePrefixPath(rel) ||
                    rel.endsWith(".sh") ||
                    hasAnyExecuteBit(child)
                if (shouldBeExec) {
                    setPosixMode(child, "rwxr-xr-x", executable = true)
                } else {
                    setPosixMode(child, "rw-r--r--", executable = false)
                }
                normalized++
            }
        }

        for (target in symlinkExecTargets) {
            val targetPath = target.toPath()
            if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                setPosixMode(target, "rwxr-xr-x", executable = true)
                normalized++
            }
        }
        return normalized
    }

    private val PREFIX_EXECUTABLE_DIRS: List<String> = listOf(
        "bin/",
        "libexec/",
        "lib/apt/methods/",
        "lib/bash/",
        "lib/git-core/",
        "lib/gnupg/",
        "lib/node_modules/.bin/",
    )

    private fun isExecutablePrefixPath(relativePath: String): Boolean =
        PREFIX_EXECUTABLE_DIRS.any { relativePath.startsWith(it) }

    private fun hasAnyExecuteBit(file: File): Boolean = runCatching {
        val perms = Files.getPosixFilePermissions(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        perms.any {
            it == java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE ||
                it == java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE ||
                it == java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE
        }
    }.getOrElse { file.canExecute() }

    private fun resolveSymlinkTargetInside(link: File, canonicalPrefix: File): File? {
        val basePath = canonicalPrefix.path.trimEnd(File.separatorChar) + File.separatorChar
        var current = link
        repeat(8) {
            val path = current.toPath()
            if (!Files.isSymbolicLink(path)) {
                val resolved = runCatching { current.canonicalFile }.getOrNull() ?: return null
                return if (resolved.path.startsWith(basePath)) resolved else null
            }
            val rawTarget = runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() ?: return null
            val next = if (rawTarget.startsWith("/")) {
                File(rawTarget)
            } else {
                File(current.parentFile ?: canonicalPrefix, rawTarget)
            }
            current = next
        }
        return null
    }

    internal fun setPosixMode(file: File, perms: String, executable: Boolean) {
        val applied = runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(perms))
            true
        }.getOrDefault(false)
        if (!applied) {
            file.setReadable(true, false)
            file.setWritable(true, true)
            file.setExecutable(executable, false)
        }
    }

    /** Convenience overload relocating both `files` and `cache` trees inside an unpacked `.deb`. */
    fun relocateDebTree(
        unpackedDir: File,
        targetMarker: String = TermuxPaths.targetMarkerFor(),
        originalMarker: String = TermuxPaths.ORIGINAL_MARKER,
    ): Report = relocateDebTree(
        unpackedDir = unpackedDir,
        pairs = pairsForSingleMarker(originalMarker, targetMarker),
    )

    /**
     * Write a complete, explicit `$PREFIX/etc/apt/apt.conf` pointing `Dir::Cache`, `Dir::State`,
     * `Dir::Etc`, and `Dir::Log` strictly inside `app.pi`'s owned directories.
     *
     * Eliminates BOTH:
     *  - `W: Unable to read /data/data/app.pi/files/tmx/usr/etc/apt/apt.conf`
     *  - `E: Archives directory /data/data/com.termux/cache/apt/archives/partial is missing. - Acquire (13: Permission denied)`
     */
    fun writeAptConf(paths: TermuxPaths) {
        paths.prepareSkeleton()
        val prefix = paths.canonicalPrefixPath()
        val cacheRoot = paths.canonicalCacheRootPath()
        val content = """
            // Generated by Pi Android Termux Second System — do not point at com.termux.
            Dir "$prefix/";
            Dir::Etc "$prefix/etc/apt";
            Dir::Etc::sourcelist "sources.list";
            Dir::Etc::sourceparts "sources.list.d";
            Dir::Etc::main "apt.conf";
            Dir::Etc::parts "apt.conf.d";
            Dir::State "$prefix/var/lib/apt";
            Dir::State::lists "lists";
            Dir::State::status "$prefix/var/lib/dpkg/status";
            Dir::Cache "$cacheRoot/apt";
            Dir::Cache::archives "archives";
            Dir::Log "$prefix/var/log/apt";
            Acquire::Retries "3";
            Acquire::http::Timeout "25";
            Acquire::https::Timeout "25";
            Acquire::Languages "none";
            Acquire::GzipIndexes "true";
            DPkg::Options { "--force-confdef"; "--force-confold"; "--force-unsafe-io"; };
        """.trimIndent() + "\n"
        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = paths.aptConfFile,
            text = content,
            worldReadable = true,
        )
        val dpkgCfgDir = File(paths.prefix, "etc/dpkg/dpkg.cfg.d").also { it.mkdirs() }
        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = File(dpkgCfgDir, "01-pi-android"),
            text = "# Container-standard dpkg setting for flash storage (no per-file fsync).\nforce-unsafe-io\n",
            worldReadable = true,
        )
    }

    /**
     * Write `$PREFIX/etc/apt/apt.conf` AND install `DPkg::Pre-Install-Pkgs` hook into
     * `$PREFIX/etc/apt/apt.conf.d/99-pi-relocate`.
     *
     * Uses `$PREFIX/bin/node` (with `python3` fallback) as a fast, 100% binary-safe relocator
     * handling BOTH `com.termux/files` -> `app.pi/files/tmx` AND `com.termux/cache` -> `app.pi/cache/tmx`
     * on every future `pkg install` / `apt install` `.deb` before `dpkg` unpacks it.
     */
    fun installAptRelocationHook(paths: TermuxPaths) {
        paths.verifyRelocationInvariant()
        writeAptConf(paths)

        val prefix = paths.canonicalPrefixPath()
        val targetFilesMarker = paths.targetMarker()
        val targetCacheMarker = paths.targetCacheMarker()

        paths.aptConfDir.mkdirs()
        paths.bin.mkdirs()

        val helperScript = """
            #!$prefix/bin/sh
            # Auto-relocate upstream Termux .deb packages (files + cache 16B markers)
            # Installed by Pi Android Termux Second System.
            set -e
            umask 0022
            ORIG_FILES="${TermuxPaths.ORIGINAL_MARKER}"
            TARG_FILES="$targetFilesMarker"
            ORIG_CACHE="${TermuxPaths.ORIGINAL_CACHE_MARKER}"
            TARG_CACHE="$targetCacheMarker"
            while IFS= read -r deb; do
              [ -f "${'$'}deb" ] || continue
              work="${'$'}(mktemp -d "${'$'}{TMPDIR:-$prefix/tmp}/pi-reloc.XXXXXX")"
              cleanup() { rm -rf "${'$'}work"; }
              trap cleanup EXIT
              dpkg-deb -R "${'$'}deb" "${'$'}work/pkg"
              # 1. Move com.termux/{files,cache} -> app.pi/{files,cache}/tmx so dpkg installs into our prefix
              if [ -d "${'$'}work/pkg/data/data/${'$'}ORIG_FILES" ]; then
                mkdir -p "${'$'}(dirname "${'$'}work/pkg/data/data/${'$'}TARG_FILES")"
                mv "${'$'}work/pkg/data/data/${'$'}ORIG_FILES" "${'$'}work/pkg/data/data/${'$'}TARG_FILES"
              fi
              if [ -d "${'$'}work/pkg/data/data/${'$'}ORIG_CACHE" ]; then
                mkdir -p "${'$'}(dirname "${'$'}work/pkg/data/data/${'$'}TARG_CACHE")"
                mv "${'$'}work/pkg/data/data/${'$'}ORIG_CACHE" "${'$'}work/pkg/data/data/${'$'}TARG_CACHE"
              fi
              rmdir "${'$'}work/pkg/data/data/com.termux" 2>/dev/null || true
              # 2. Binary-safe in-place dual-marker relocation using Node.js (or python3 fallback)
              if [ -x "$prefix/bin/node" ]; then
                "$prefix/bin/node" - "${'$'}work/pkg" "${'$'}ORIG_FILES" "${'$'}TARG_FILES" "${'$'}ORIG_CACHE" "${'$'}TARG_CACHE" <<'NODE'
            const fs = require("fs");
            const path = require("path");
            const [root, origFilesStr, targFilesStr, origCacheStr, targCacheStr] = process.argv.slice(2);
            const pairs = [
              { origStr: origFilesStr, targStr: targFilesStr, orig: Buffer.from(origFilesStr, "ascii"), targ: Buffer.from(targFilesStr, "ascii") },
              { origStr: origCacheStr, targStr: targCacheStr, orig: Buffer.from(origCacheStr, "ascii"), targ: Buffer.from(targCacheStr, "ascii") },
            ];
            const skip = new Set([".apk",".jar",".zip",".aar",".whl",".dex",".jmod",".png",".jpg",".jpeg",".webp",".gif",".gz",".xz",".bz2",".zst",".lz4"]);
            const keepSuffixes = [Buffer.from(".termuxam", "ascii"), Buffer.from(".x11.", "ascii")];
            function hasKeepSuffix(buf, after) {
              for (const suf of keepSuffixes) {
                if (after + suf.length <= buf.length && buf.subarray(after, after + suf.length).equals(suf)) return true;
              }
              return false;
            }
            function walk(dir) {
              for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
                const full = path.join(dir, ent.name);
                if (ent.isSymbolicLink()) {
                  let target = fs.readlinkSync(full);
                  let updated = target;
                  for (const p of pairs) {
                    if (updated.includes(p.origStr)) updated = updated.split(p.origStr).join(p.targStr);
                  }
                  if (updated !== target) {
                    fs.unlinkSync(full);
                    fs.symlinkSync(updated, full);
                  }
                } else if (ent.isDirectory()) {
                  walk(full);
                } else if (ent.isFile()) {
                  const ext = path.extname(ent.name).toLowerCase();
                  if (skip.has(ext)) continue;
                  const buf = fs.readFileSync(full);
                  let changed = false;
                  for (const p of pairs) {
                    let idx = buf.indexOf(p.orig);
                    while (idx >= 0) {
                      if (!hasKeepSuffix(buf, idx + p.orig.length)) {
                        p.targ.copy(buf, idx);
                        changed = true;
                        idx = buf.indexOf(p.orig, idx + p.orig.length);
                      } else {
                        idx = buf.indexOf(p.orig, idx + 1);
                      }
                    }
                  }
                  if (changed) fs.writeFileSync(full, buf);
                }
              }
            }
            walk(root);
            NODE
              elif command -v python3 >/dev/null 2>&1; then
                python3 - "${'$'}work/pkg" "${'$'}ORIG_FILES" "${'$'}TARG_FILES" "${'$'}ORIG_CACHE" "${'$'}TARG_CACHE" <<'PY'
            import os, sys
            root = sys.argv[1]
            pairs = [
                (sys.argv[2], sys.argv[3], sys.argv[2].encode(), sys.argv[3].encode()),
                (sys.argv[4], sys.argv[5], sys.argv[4].encode(), sys.argv[5].encode()),
            ]
            skip = {'.apk','.jar','.zip','.aar','.whl','.dex','.jmod','.png','.jpg','.jpeg','.webp','.gif','.gz','.xz','.bz2','.zst','.lz4'}
            for dirpath, dirnames, filenames in os.walk(root):
                for name in list(dirnames) + list(filenames):
                    p = os.path.join(dirpath, name)
                    if os.path.islink(p):
                        t = os.readlink(p)
                        u = t
                        for os_s, ts_s, _, _ in pairs:
                            if os_s in u:
                                u = u.replace(os_s, ts_s)
                        if u != t:
                            os.unlink(p)
                            os.symlink(u, p)
                    elif os.path.isfile(p):
                        _, ext = os.path.splitext(name.lower())
                        if ext in skip:
                            continue
                        with open(p, 'rb') as f:
                            data = f.read()
                        out = data
                        for _, _, orig_b, targ_b in pairs:
                            if orig_b in out:
                                out = out.replace(orig_b, targ_b)
                        if out != data:
                            with open(p, 'wb') as f:
                                f.write(out)
            PY
              fi
              if [ -d "${'$'}work/pkg/DEBIAN" ]; then
                chmod 0755 "${'$'}work/pkg/DEBIAN"
                for script in preinst postinst prerm postrm config; do
                  [ -f "${'$'}work/pkg/DEBIAN/${'$'}script" ] && chmod 0755 "${'$'}work/pkg/DEBIAN/${'$'}script"
                done
                for meta in control conffiles md5sums shlibs symbols triggers templates; do
                  [ -f "${'$'}work/pkg/DEBIAN/${'$'}meta" ] && chmod 0644 "${'$'}work/pkg/DEBIAN/${'$'}meta"
                done
              fi
              dpkg-deb -Znone -b "${'$'}work/pkg" "${'$'}work/out.deb" >/dev/null
              mv -f "${'$'}work/out.deb" "${'$'}deb"
              rm -rf "${'$'}work"
              trap - EXIT
            done
        """.trimIndent() + "\n"

        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = paths.debRelocateHelper,
            text = helperScript,
            executable = true,
            worldReadable = true,
        )

        val aptConf = """
            // Auto-relocate upstream Termux .deb packages (files + cache) before dpkg unpacks.
            DPkg::Pre-Install-Pkgs { "$prefix/bin/pi-relocate-deb"; };
        """.trimIndent() + "\n"
        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = paths.aptHookConf,
            text = aptConf,
            worldReadable = true,
        )
    }

    private fun rewriteSymlinkIfNeeded(
        linkPath: Path,
        pairs: List<ReplacementPair>,
    ): Boolean {
        val currentTarget = Files.readSymbolicLink(linkPath).toString()
        var updatedTarget = currentTarget
        for (pair in pairs) {
            if (pair.original in updatedTarget) {
                updatedTarget = updatedTarget.replace(pair.original, pair.target)
            }
        }
        if (updatedTarget == currentTarget) return false
        Files.delete(linkPath)
        Files.createSymbolicLink(linkPath, Paths.get(updatedTarget))
        return true
    }

    private fun shouldSkipFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext.isNotEmpty() && ext in SKIP_EXTENSIONS
    }

    private fun matchesAt(buf: ByteArray, offset: Int, needle: ByteArray): Boolean {
        for (j in needle.indices) {
            if (buf[offset + j] != needle[j]) return false
        }
        return true
    }

    private fun hasPreservedSuffix(buf: ByteArray, afterOffset: Int): Boolean {
        for (suffix in PRESERVED_SUFFIXES) {
            if (afterOffset + suffix.size <= buf.size && matchesAt(buf, afterOffset, suffix)) {
                return true
            }
        }
        return false
    }
}
