package app.pi.runtime

import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxPaths
import java.io.File

/**
 * Filesystem layout of the runtime.
 *
 * ## Where user data lives (2026-09-23)
 *
 * pi's agent dir and the workspace root both live **inside the rootfs**:
 * `<rootfs>/root/.pi/agent` and `<rootfs>/workspace/pi/workspaces`. Those two *are* the
 * guest paths pi already used (`/root/.pi/agent`, `/workspace/pi/workspaces` — see
 * [workspaceBase] for why that spelling had to stay), so nothing in the guest changes.
 * They used to live under `<files>/pi` and be **bound** into the guest. They are not any
 * more, because proroot's `scandir`/`mkstemp`/`mkdtemp` return `ENOENT` inside a bind whose
 * host source is an app-private directory — which made
 * `git`, `gcc` and `sed -i` unusable there. A rootfs path is an ordinary path.
 *
 * So the split is no longer "durable vs volatile", it is "protected vs unprotected", and
 * the protection is [DurablePreserve]: `wipe()` — the only whole-tree delete, reachable
 * only from the explicit repair path — **moves the durable directories out of the tree
 * first** and back afterwards, refusing to delete if it cannot. [DurableLayout.violations]
 * is what keeps that honest: a durable directory may live inside the rootfs, never
 * elsewhere in the volatile tree.
 *
 * [persist] stays outside: it is this app's own boot audit, which the guest never sees.
 */
class PiPaths(
    private val filesDir: File,
    private val nativeLibDir: File,
    private val systemOverride: GuestSystem? = null,
) {

    /** Isolated built-in Termux Second System layout (`<files>/tmx/`). */
    val termux: TermuxPaths = TermuxPaths(filesDir)

    /** Currently active top-level system: Ubuntu 24.04 container or native Termux. */
    val activeSystem: GuestSystem
        get() = systemOverride ?: RuntimePreferences.shared()?.selectedSystem ?: GuestSystem.Ubuntu

    /** `<files>/pi` — this app's own side of the durable area. */
    val home: File = File(filesDir, "pi")

    /** Ubuntu-specific `PI_CODING_AGENT_DIR`: `<rootfs>/root/.pi/agent`. */
    val ubuntuAgentDir: File get() = File(rootfs, DurableLayout.AGENT_IN_ROOTFS)

    /** Ubuntu-specific sandbox projects root: `<rootfs>/root/projects`. */
    val ubuntuProjectsRoot: File get() = File(rootfs, DurableLayout.PROJECTS_IN_ROOTFS)

    /**
     * Active system's `PI_CODING_AGENT_DIR`:
     *  - Ubuntu: `<rootfs>/root/.pi/agent` (guest `/root/.pi/agent`, zero-bind)
     *  - Termux: `<files>/tmx/home/.pi/agent` (native `$HOME/.pi/agent`, fully isolated)
     */
    /** Single factory returning the polymorphic [ActiveSystemLayout] for [activeSystem]. */
    fun layout(): ActiveSystemLayout = layoutFor(activeSystem)

    /** Return the polymorphic [ActiveSystemLayout] for an explicit [system] (used by atomic switching). */
    fun layoutFor(system: GuestSystem): ActiveSystemLayout = when (system) {
        GuestSystem.Ubuntu -> UbuntuSystemLayout(this)
        GuestSystem.Termux -> TermuxSystemLayout(this)
    }

    /** Both system layouts (used when syncing shared host resources like bridge tokens). */
    fun allLayouts(): List<ActiveSystemLayout> = listOf(
        UbuntuSystemLayout(this),
        TermuxSystemLayout(this),
    )

    val agentDir: File get() = layout().hostAgentDir

    /**
     * Active system's sandbox projects root:
     *  - Ubuntu: `<rootfs>/root/projects` (guest `/root/projects`)
     *  - Termux: `<files>/tmx/home/projects` (native `$HOME/projects`, fully isolated)
     */
    val projectsRoot: File get() = layout().hostProjectsRoot

    fun guestHome(): String = layout().guestHome
    fun guestAgentDir(): String = layout().guestAgentDir
    fun guestProjectsRoot(): String = layout().guestProjectsRoot
    fun guestBridgeFile(): String = layout().guestBridgeFile
    fun hostBridgeFile(): File = layout().hostBridgeFile
    fun hostToGuest(host: File): String = layout().hostToGuest(host)

    /**
     * This app's own durable directory: `<files>/pi/persist`.
     *
     * Durable means "must outlive an update", which is why the boot audit lives here
     * ([BootAudit]) — a file whose whole purpose is to compare a boot before an update
     * with the boot after it cannot live in a tree that a repair may rebuild. It is the
     * **only** durable directory left outside the rootfs: pi's agent dir and the workspace
     * root are inside it now (see the class KDoc), protected by [DurablePreserve] rather
     * than by their location. This one is the app's own bookkeeping, the guest never looks
     * at it, and keeping it out of the rootfs is free.
     */
    val persist: File get() = File(home, DurableLayout.PERSIST_RELATIVE)

    /**
     * Where a guest-resolvable tool binary has to live.
     *
     * The guest spelling `/usr/local/bin/<tool>` is a symlink to
     * `/root/.pi/agent/bin/<tool>`, and `/root/.pi/agent` **is** [agentDir] — the same
     * directory from both sides, now that the agent dir lives in the rootfs. So there is
     * exactly one copy to install, and [rootfsAgentBinDir] is that same directory; the
     * second accessor survives only so the callers that spell it out keep reading as
     * "the rootfs copy of what I install".
     *
     * ## The history, because the shape only makes sense with it
     *
     * Those two used to be genuinely different directories: the durable
     * `<files>/pi/.pi/agent`, bound over the guest's `/root/.pi/agent` on every launch
     * path, and the rootfs copy, which answered only in the window between a tree
     * deletion and the next provision. `PtyLauncher` was the one path that did *not*
     * bind, so the terminal's `pi` ran against a second, volatile agent dir with
     * different sessions, settings and credentials — survivable while the terminal only
     * showed pi's own TUI, not survivable once it became "a shell where the user types
     * `pi`".
     *
     * Binding fixed that. Moving the directory into the rootfs fixes it differently and
     * better: one directory, addressed by the app and the guest alike, protected by
     * [DurablePreserve] instead of by being outside the tree.
     */
    fun agentBinDir(): File = File(agentDir, "bin")

    /** [agentBinDir] under the name it had while the two copies were different directories. */
    fun rootfsAgentBinDir(): File = agentBinDir()

    /** Volatile: the tree a payload change may rewrite, and only the repair path deletes. */
    val runtime: File = File(home, "runtime")

    /**
     * Where this class refuses to be built: a durable directory inside [runtime] but
     * **outside** the rootfs.
     *
     * A durable directory *inside* the rootfs is fine — [DurablePreserve] moves it out of
     * the tree before `wipe()` deletes and moves it back afterwards. What has no protection
     * at all is a durable directory spelled anywhere else under [runtime]: `wipe()` deletes
     * the whole tree and its move list only covers the rootfs layer. So the invariant is
     * asserted where the paths are built, not left to a comment: with the layout above it
     * can never fire, and if a later change spells one of them under `runtime/` the app
     * fails loudly with the path and the relative offset instead of deleting the user's
     * files on the next repair. The same sentence also appears in the diagnostic report's
     * path section, so a build that somehow shipped without this assertion still tells the
     * user.
     */
    init {
        val violations = DurableLayout.violations(home, runtime)
        if (violations.isNotEmpty()) {
            throw IllegalStateException(
                "耐久目录落在易失树内、rootfs 之外，升级会删掉用户数据：\n" +
                    violations.joinToString("\n"),
            )
        }
    }

    /**
     * The one place per-payload state lives: `<files>/pi/runtime/.payloads`.
     *
     * Inside the volatile tree on purpose. Each payload gets a `<name>.digest` (the
     * digest of the bytes it was extracted from) and a `<name>.list` (every path it owns,
     * relative to [runtime] — **files, symlinks and directories**, which is what makes the
     * ownership rule reach directories too) beside it, so the next provision can tell
     * "this payload did not change, touch nothing" from "this payload changed, extract it
     * over the tree and prune only what the old list owned". Deleting the whole tree —
     * the explicit repair path — takes this state with it, which is exactly right: a
     * rebuilt tree has no previous owner to prune against.
     */
    fun payloadStateDir(): File = File(runtime, ".payloads")

    /**
     * 客体**必要配置**的一个落点：相对 [rootfs] 的一条路径，以及它应该是文件还是目录。
     *
     * 抽成值而不是两处字面量，是因为它同时被两个地方读，而两处一旦漂移，失败是**静默**的：
     * `RuntimeProvisioner.configureGuestFiles()` 按它写，`missingGuestConfig()` 按它判
     * "这次启动要不要补"。少写一个判定项 = 那个文件缺了也没人补，而补它的机会
     * （`provision` 的收尾）在载荷全部记账之后下一次就再也不会来（`plan` 为空 → 走
     * `finishCurrent`，历史 bug：`/etc/resolv.conf` 永久缺失而启动显示成功）。
     */
    data class GuestConfigTarget(
        /** 相对 [rootfs] 的拼写。 */
        val relative: String,
        /** true = 必须是一个目录；false = 必须是一个**非空**文件。 */
        val directory: Boolean,
    ) {
        /** 这个落点在 [rootfs] 下是否已经就位。只做一次存在性判断，不读内容。 */
        fun presentUnder(rootfs: File): Boolean {
            val file = File(rootfs, relative)
            return if (directory) file.isDirectory else file.isFile && file.length() > 0L
        }
    }

    /**
     * 客体必要配置的**全部**落点：glibc 读的两个文件 + pi 与 App 都要的两个目录。
     *
     * 顺序固定，便于报告逐行打印；内容与写入逻辑在
     * `RuntimeProvisioner.configureGuestFiles()`，这里只有落点。
     */
    fun guestConfigTargets(): List<GuestConfigTarget> = listOf(
        GuestConfigTarget("etc/resolv.conf", directory = false),
        GuestConfigTarget("etc/hosts", directory = false),
        GuestConfigTarget("etc/dpkg/dpkg.cfg.d/01-pi-android", directory = false),
        GuestConfigTarget("etc/apt/apt.conf.d/99-pi-android", directory = false),
        GuestConfigTarget(DurableLayout.AGENT_IN_ROOTFS, directory = true),
        GuestConfigTarget(DurableLayout.PROJECTS_IN_ROOTFS, directory = true),
    )

    /**
     * 缺失（不存在 / 零字节 / 该是目录的却是文件）的那几项；**空 = 一个字节都不用写**。
     *
     * 这就是"快路径不许变慢"那条约束下的合法代价：四个存在性判断，成功后不产生任何写入，
     * 也不读文件内容。内容对不对**不在这里判** —— 两个 DNS 文件的内容是常量，改内容的
     * 构建要按 revision 换代（见 `RuntimeProvisioner.ensureGuestConfig` 的 KDoc）。
     */
    fun missingGuestConfig(): List<GuestConfigTarget> =
        guestConfigTargets().filterNot { it.presentUnder(rootfs) }

    /**
     * The Ubuntu userland (glibc).
     *
     * It also holds the two durable directories that used to be bound in from
     * `<files>/pi` — [agentDir] and [workspaces] — which is what
     * [DurableLayout.violations] and [DurablePreserve] exist to keep safe.
     */
    val rootfs: File get() = File(runtime, DurableLayout.ROOTFS_RELATIVE)

    /** proot's scratch: loader spills, link2symlink targets. */
    val tmp: File get() = File(runtime, "tmp").also { it.mkdirs() }

    /**
     * The guest's `/dev/shm`, as a host directory this app owns.
     *
     * It exists because the shared bind table has to name a **host** directory that is
     * writable: Android's own `/dev` ships no `shm`, and `-b /dev` (which both runtimes
     * apply) would otherwise leave the guest without one — POSIX shared memory
     * (`shm_open`) then fails for whatever needs it (Chromium/Playwright, some native
     * addons).
     *
     * **Inside the rootfs** (`<rootfs>/dev-shm`), not under `<files>/pi/runtime` as it was
     * until 2026-09-23. An app-private bind source is exactly what proroot's
     * `scandir`/`mkstemp`/`mkdtemp` fail on; nothing
     * needs those calls here today, but leaving one app-private bind in the table would
     * make "this app binds no app-private directory" false for every reader of
     * [GuestRecipe.binds] and every future probe. It is scratch either way: `wipe()`
     * deletes it with the tree and this getter recreates it on the next launch, so no
     * stale segment outlives a rebuild.
     *
     * Created by the getter, like [tmp]: [GuestRecipe.binds] reads it on every launch and
     * neither runtime binds a host path that does not exist.
     */
    val shm: File get() = File(rootfs, "dev-shm").also { it.mkdirs() }

    /**
     * The store proot's `--link2symlink` keeps its intermediates in, and it **must
     * exist before proot starts**.
     *
     * This is not decoration. `link2symlink.c`'s `move_and_symlink_path` — the
     * handler that turns a guest `link()` into a symlink — opens this directory and
     * returns its failure as the guest's error:
     *
     *     status = open_l2s_directory();
     *     if (status < 0)
     *         return status;          // -ENOENT when the directory is not there
     *
     * `open_l2s_directory` is a plain `open(.., O_DIRECTORY | O_NOFOLLOW)`; proot
     * never creates the directory itself. So a `PROOT_L2S_DIR` that does not exist
     * makes **every** hard link inside the guest fail with `ENOENT`, which reads as
     * "No such file or directory" about two files that are both demonstrably there.
     *
     * On this app that is not a corner case: it is why `apt-get install` cannot
     * upgrade a package. dpkg makes a backup link next to every file it replaces
     * (`./usr/lib/.../afalg.so` in the report that found this), and with hard links
     * broken the run dies at the first already-installed file — `libssl3t64` in that
     * report — even though the download and the permissions were fine.
     *
     * It lives **inside the rootfs** because [build] binds it into the guest at its
     * own absolute path: the intermediates are absolute host paths recorded in
     * symlink targets, so the guest has to be able to resolve them. It is recreated
     * by this getter, so a revision bump that wipes the rootfs cannot leave the next
     * launch without it.
     */
    val l2s: File get() = File(rootfs, ".l2s").also { it.mkdirs() }

    /** Holds the `libtalloc.so.2` alias the dynamic linker insists on. */
    val lib: File get() = File(runtime, "lib").also { it.mkdirs() }

    /** Where the app unpacks its own copy of the engine. */
    val engines: File get() = File(home, "engines")

    /**
     * The `scandir(3)` fallback module, at the **guest** path `NODE_OPTIONS` names.
     *
     * ## The defect it repairs
     *
     * proroot's `scandir(3)` hook returns `ENOENT` for the paths it rewrites — the bind
     * mountpoints — while `opendir(3)`+`readdir(3)` work there (measured on device by
     * comparing guest and rootfs inodes: the paths whose inodes differ are exactly the ones
     * that fail). Node's `fs.readdirSync`/`fs.readdir` are implemented through
     * `scandir(3)` (libuv `uv_fs_scandir`), so every directory listing inside the pi
     * process fails on those paths — the `ls` tool, the extension loader, skills, themes,
     * prompts and the session list — while `bash`'s `ls`, `find` and `grep` keep working
     * because they use `opendir`+`readdir`. That split is the whole symptom.
     *
     * `app/src/main/assets/guest/scandir-fix.mjs` wraps `fs.readdir*` and takes over **only**
     * when the original threw `ENOENT` for a directory `stat` says exists, so on proot
     * (where `scandir` works) the code path and the results are unchanged.
     *
     * ## Why it lives here and not in the agent dir
     *
     * `<rootfs>/opt/pi/scandir-fix.mjs` is **inside the rootfs**, next to the engine, and
     * deliberately not in a bind-mounted directory: a bound path is precisely the thing that
     * is broken, and the repair must not depend on what it repairs. It is inside the
     * volatile tree, so the explicit repair path deletes it — `PiEngineHost` writes it back
     * from the asset on every boot, which is also what keeps it current.
     */
    fun scandirFix(): File = File(rootfs, "opt/pi/scandir-fix.mjs")

    val nativeLib: File get() = nativeLibDir

    /** The one location Android lets us execute from. */
    fun prootBinary(): File = File(nativeLibDir, "libproot.so")

    fun prootLoader(): File = File(nativeLibDir, "libprootloader.so")

    // ------------------------------------------------------------------ proroot
    // The five proroot binaries, spelled exactly as `tools/fetch-runtime.mjs`
    // installs them and `runtime.lock.json` pins them. The names are upstream's and
    // are load-bearing in two independent ways:
    // Android's native-library extractor only unpacks `lib*.so`, and proroot's own
    // component discovery looks for these names in the directory of
    // `/proc/self/exe`. `ProrootCommand` also passes them explicitly, so a rename
    // would be caught here rather than silently disabling a component.
    //
    // None of these is a reason to touch `fetch-runtime.mjs` or the lock file: they
    // are the *reader* of that contract, and `RuntimeChoice.REQUIRED_FILES` is the
    // same list in the same order the gate checks it.

    /** The proroot launcher — the one file Android `execve()`s. */
    fun prorootLauncher(): File = File(nativeLibDir, "libproroot.so")

    /** The in-process hook (path translation, fake id0, `/proc` synthesis). */
    fun prorootRuntimeHook(): File = File(nativeLibDir, "libproroot-runtime.so")

    /** The clean-room ELF interpreter guest binaries are linked against. */
    fun prorootLinker(): File = File(nativeLibDir, "libproroot-linker.so")

    /** The entry trampoline a guest child re-enters through. */
    fun prorootBridge(): File = File(nativeLibDir, "libproroot-bridge.so")

    /** Static/static-pie and `execve` routing — what keeps `rg`/`fd` translated. */
    fun prorootStubLoader(): File = File(nativeLibDir, "libproroot-stub-loader.so")

    /** The five above, in the order [RuntimeChoice.REQUIRED_FILES] names them. */
    fun prorootComponents(): List<File> = listOf(
        prorootLauncher(),
        prorootRuntimeHook(),
        prorootLinker(),
        prorootBridge(),
        prorootStubLoader(),
    )

    /**
     * The proroot components missing from `nativeLibraryDir`, by file name.
     *
     * "The files exist" is not the same question as "proroot works" — that is what
     * the probe gate answers — but it is the cheapest of the three conditions and the
     * only one that is a property of the APK, so it is answered separately
     * (`RuntimeChoice` fallback ①).
     *
     * **Answered at most once per process.** The five files live in
     * `nativeLibraryDir`, which is extracted from the *installed* APK: within one
     * process those bytes cannot appear or disappear, and shipping a different set
     * means an update, which kills the process. So this is a property of the running
     * install rather than of a launch, and re-`stat`ing five paths on every guest
     * start — the engine, the terminal, every command pi runs — buys nothing. Keyed by
     * the directory path so two installs (or a test fixture) cannot share an entry,
     * exactly as [ProrootProbe.digestOf] is.
     *
     * Callers that must not touch proroot at all while the switch is off (`plan` /
     * `status`) do not call this at all; this cache is what stops the *enabled* path
     * from paying for it per launch.
     */
    fun missingProrootComponents(): List<String> {
        val key = nativeLibDir.path
        missingComponentsCache?.let { if (it.first == key) return it.second }
        val components = prorootComponents()
        val missing = RuntimeChoice.REQUIRED_FILES.filterIndexed { index, _ -> !components[index].isFile }
        missingComponentsCache = key to missing
        return missing
    }

    /**
     * proroot's scratch: the `PROROOT_TMP_DIR` the launcher writes its
     * `.proroot-config-<pid>` tables into.
     *
     * Volatile, like [tmp]: those config files are meaningless after a wipe, and
     * `RuntimeProvisioner.wipe()` deleting the whole tree is the one cleanup that
     * cannot leave a stale one behind. It is a **host** path — the launcher is a
     * host-side process before proroot's hook is installed, so a guest spelling here
     * fails with `[proroot] open config file: No such file or directory`
     *.
     */
    fun prorootTmpDir(): File = File(runtime, "proroot-tmp")

    /**
     * The same directory, created on demand.
     *
     * The pair exists because the two uses differ: proroot's launcher needs the
     * directory to exist ([prorootTmp], handed to it as `PROROOT_TMP_DIR`), while the
     * sweep that cleans up after it must be able to **look** without creating anything
     * ([prorootTmpDir]) — otherwise every proot-only user would grow an empty
     * `proroot-tmp` on their first guest launch.
     */
    val prorootTmp: File get() = prorootTmpDir().also { it.mkdirs() }

    // ------------------------------------------------------------------ tawcroot
    // 一个静态二进制，以 `libtawcroot.so` 放进 `nativeLibraryDir`（jniLib 提取器只认 `lib*.so`，
    // 不校验 ELF 类型；它是静态非 PIE 的 `ET_EXEC`，直接被内核加载，不经 bionic linker）。
    // 由 `tools/build-tawcroot.sh` 按钉死的提交从源码构建，不是下载来的。

    /** tawcroot 的可执行文件——Android `execve()` 的就是它。 */
    fun tawcrootBinary(): File = File(nativeLibDir, "libtawcroot.so")

    /** 缺的 tawcroot 组件（按文件名）；全在则空。每次现查——只有一个文件，`stat` 一次。 */
    fun missingTawcrootComponents(): List<String> =
        RuntimeChoice.TAWCROOT_REQUIRED_FILES.filter { !File(nativeLibDir, it).isFile }

    /** Remove any leftover legacy probe cache files from older versions during safe cache cleanup. */
    fun clearLegacyProbeCaches() {
        listOf(".proroot-probe", ".tawcroot-probe", ".chroot-probe", ".proroot-engine-forensics").forEach { name ->
            runCatching { File(runtime, name).delete() }
        }
    }

    /**
     * proot links against `libtalloc.so.2`, but jniLibs only lets files named
     * `lib*.so` through. The real file ships as `libtalloc.so`; this alias is
     * what satisfies the SONAME.
     */
    fun prepareLibraryAliases() {
        val real = File(nativeLibDir, "libtalloc.so")
        if (!real.exists()) return
        val alias = File(lib, "libtalloc.so.2")
        val aliasPath = alias.toPath()
        val realPath = real.toPath()
        val existing = runCatching {
            if (java.nio.file.Files.isSymbolicLink(aliasPath)) {
                java.nio.file.Files.readSymbolicLink(aliasPath)
            } else {
                null
            }
        }.getOrNull()
        if (existing == realPath) return
        if (java.nio.file.Files.isSymbolicLink(aliasPath) || alias.exists()) alias.delete()
        runCatching {
            java.nio.file.Files.createSymbolicLink(aliasPath, realPath)
        }
    }

    /** Durable Android uncaught-exception log (outside volatile `runtime/`). */
    fun crashLogFile(): File = File(persist, "android-crashes.log")

    /** Durable snapshot of the last unexpected engine exit (outside volatile `runtime/`). */
    fun lastEngineExitFile(): File = File(persist, "last-engine-exit.txt")

    /**
     * Sweep stale `proot-*` scratch entries left inside `PROOT_TMP_DIR` (`paths.tmp`) by dead proot
     * processes. Live PIDs (present in `/proc/<pid>`) and recently touched entries (<60 s) are left alone.
     */
    fun sweepStaleProotTmp(): Int {
        val dir = File(runtime, "tmp")
        if (!dir.isDirectory) return 0
        val entries = runCatching { dir.listFiles() }.getOrNull() ?: return 0
        val now = System.currentTimeMillis()
        var removed = 0
        for (entry in entries) {
            val name = entry.name
            if (!name.startsWith("proot-")) continue
            val pid = name.removePrefix("proot-").substringBefore('-').toIntOrNull()
            if (pid != null && File("/proc/$pid").exists()) continue
            if (now - entry.lastModified() < 60_000L) continue
            if (runCatching { entry.deleteRecursively() }.getOrDefault(false)) removed++
        }
        return removed
    }

    /** Marker recording which packaged runtime revision is unpacked. */
    fun stampFile(): File = File(runtime, ".stamp")

    /**
     * `.stamp` 的**版本**部分 —— 第一行；第二行（`audited`）是"这棵树已经被
     * `RuntimeTreeAudit` 验过"的标记。
     *
     * 为什么要有第二行：启动快路径要靠"戳记相符"决定不解包，可戳记本身证明不了树是完整的
     * （真机报告：戳记在、`/bin/bash` 不在）。以前每次启动都查 4 条关键路径，等于让**所有**
     * 正常的手机为极少数残树付代价；现在验过一次就把 `audited` 写进戳记，之后不再探测。
     * 老版本写的戳记只有第一行，所以升级后的**第一次**启动会验一次 —— 那是唯一会付代价的
     * 时刻，也正是最需要验的那一次。
     *
     * 所有读戳记的地方都必须走这一个函数：`readText().trim()` 式的比较在写入第二行之后会
     * 永远不相等（自检、proroot 探针缓存、重启判定都会因此每次都重做）。
     */
    fun stampRevision(): String? {
        val file = stampFile()
        if (!file.isFile) return null
        return runCatching { file.readLines().firstOrNull()?.trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * Marker recording which unpacked revision passed [RuntimeSelfCheck].
     *
     * A separate file from [stampFile], on purpose: that one means "this revision
     * is unpacked" and is written by the provisioner, this one means "a guest
     * binary has actually been executed at this revision" and is written by the
     * check. Sharing one file would make either statement imply the other. It lives
     * inside the runtime tree, so `RuntimeProvisioner.wipe()` deletes it together
     * with what it describes.
     */
    fun selfCheckStamp(): File = File(runtime, ".selfcheck")

    companion object {
        /**
         * [missingProrootComponents]'s answer, per `nativeLibraryDir`.
         *
         * Process-wide rather than per-instance because `PiPaths` is built fresh in a
         * dozen places (`PiEngineHost`, `PtyLauncher`, the settings stack, the bridge,
         * …) and a per-instance memo would never hit. The value is a property of the
         * installed APK, so there is nothing to invalidate: see the function's KDoc.
         * `@Volatile` because the engine, the terminal and the package commands can
         * ask from different threads; a lost race recomputes the same answer.
         */
        @Volatile
        private var missingComponentsCache: Pair<String, List<String>>? = null
    }
}

/**
 * Builds proot's command line and environment: the **fallback** runtime, and the
 * only runtime the install/maintenance paths ever use.
 *
 * The argument set is **our own pinned Termux proot recipe**, documented in
 * `docs/pi-android-app-design.md` §2.3. It is not "what a shipping app does
 * today": it was first read back from DSH App's process while that app still ran
 * Termux proot, and DSH App runs proroot now — its environment has no `PROOT_*`
 * variable left. So this file, not that process, is the definition. The opt-in
 * second runtime lives in [ProrootCommand], and §2.3.1 is the item-by-item table
 * between the two; what they share is [GuestRecipe]. Each flag earns its place:
 *
 *  - `--link2symlink`    the rootfs is on a filesystem where the hardlinks a
 *                        Linux userland normally relies on cannot be created,
 *                        so proot emulates them with symlinks — **and the store
 *                        it keeps those in has to exist**, or the emulation
 *                        reports ENOENT instead of working: [PiPaths.l2s]
 *  - `-0`                present as uid 0 inside; note this is a *fiction* —
 *                        `chown` appears to succeed and does nothing
 *  - `-b /proc -b /sys -b /dev`  things glibc and Node probe at startup (shared)
 *  - `-b /system -b /apex`       Android's own runtime bits, read-only (shared)
 *  - `/proc/self/fd:/dev/fd`     `/dev/fd` is a procfs symlink that does not
 *                                resolve across the proot boundary (shared)
 *  - `--kill-on-exit`    otherwise a killed app leaks a whole process tree. This
 *                        one is **proot-only**; proroot rejects it, and on proroot
 *                        the tree is reaped by [GuestTreeReaper] instead.
 *
 * The four `-b` pairs and the shell tail come from [GuestRecipe] rather than being
 * spelled here, so `ProrootCommand` cannot drift away from this list.
 */
object ProotCommand {

    /**
     * @param guestCommand passed to `bash -c` **inside** the rootfs, so it may
     *        use guest paths (`/opt/pi/node`, `/workspace`, …).
     */
    fun build(
        paths: PiPaths,
        guestCommand: String,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val argv = mutableListOf<String>()
        argv += paths.prootBinary().absolutePath
        argv += "--link2symlink"
        // Bound at its own absolute path, and the source is the same `l2s` getter
        // that creates it: the intermediates are host paths recorded in symlink
        // targets, so the guest must be able to resolve them there. See [PiPaths.l2s]
        // for what happens when this directory is missing - every hard link in the
        // guest fails, and dpkg stops being able to upgrade anything.
        //
        // proroot needs none of this: it anchors its own link handling at
        // `<rootfs>/.l2s` and is not told about it (`docs/proroot-research.md`
        // §4.3). That is why this pair is not in [GuestRecipe].
        //
        // **Deliberately not run through [GuestRecipe.bindValue].** Both sides of this pair
        // are the *same* string on purpose — it is the one bind that is addressed by its host
        // spelling from inside the guest, and `PROOT_L2S_DIR` below names that same spelling —
        // so canonicalising one side would split the pair rather than fix it. It is also not
        // an app-data path in the sense the alias bug is about: the guest reaches it through
        // the rootfs prefix, which the runtime strips structurally (measured: a cwd under the
        // rootfs translates correctly even when `-r` is spelled `/data/user/0/...`).
        argv += listOf("-b", "${paths.l2s.path}:${paths.l2s.path}")
        // `-L` keeps the guest's own absolute symlinks meaningful. Also proot-only:
        // proroot resolves them itself (§7.3).
        argv += listOf("-L", "--kill-on-exit", "-0")
        argv += "--rootfs=${paths.rootfs.path}"
        argv += "--cwd=$cwd"
        GuestRecipe.binds(paths, storage).forEach { argv += it }
        // The caller's binds (the workspace, the agent dir) carry the app's data-directory
        // path, which `Context.getFilesDir()` spells `/data/user/0/...` while the guest
        // kernel spells it `/data/data/...`. proot's reverse mapping is the same string
        // prefix match proroot's is, so both runtimes get the host side respelled by the one
        // shared rule rather than only the runtime whose failure happened to be measured
        // (`GuestRecipe.canonicalHost` has the measurement and the `/proc` exception).
        extraBinds.forEach { (host, guest) -> argv += listOf("-b", GuestRecipe.bindValue("$host:$guest")) }
        argv += GuestRecipe.shellArgs(guestCommand)
        return argv
    }

    /**
     * Direct exec variant without `/bin/bash -c`: hands [guestArgv] directly to proot
     * after `--cwd`, eliminating an extra bash dynamic-link & exec cycle under ptrace.
     */
    fun buildDirect(
        paths: PiPaths,
        guestArgv: List<String>,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val argv = mutableListOf<String>()
        argv += paths.prootBinary().absolutePath
        argv += "--link2symlink"
        argv += listOf("-b", "${paths.l2s.path}:${paths.l2s.path}")
        argv += listOf("-L", "--kill-on-exit", "-0")
        argv += "--rootfs=${paths.rootfs.path}"
        argv += "--cwd=$cwd"
        GuestRecipe.binds(paths, storage).forEach { argv += it }
        extraBinds.forEach { (host, guest) -> argv += listOf("-b", GuestRecipe.bindValue("$host:$guest")) }
        argv += guestArgv
        return argv
    }

    /**
     * The guest process's environment. This is the **only** place a proot guest env
     * is built: every launch path goes through it, which is what keeps the engine,
     * the terminal, the package commands and the self-check from handing the
     * guest four different environments (`PtyLauncher`'s KDoc records what
     * happened the one time a path filtered part of this map out).
     *
     * The runtime-independent half (`HOME`, `PATH`, the CA bundle,
     * `NARB_DISABLE_NATIVE_CACHE`) comes from [GuestRecipe.environment]. The
     * load-bearing proot-specific entries are:
     *
     *  - `PROOT_LOADER` — without it proot writes its loader into a temp dir it
     *    can no longer execute from (Android 10+ W^X). Pointing at the
     *    nativeLibraryDir copy is what makes this work on modern Android.
     *  - `PROOT_TMP_DIR` — where `--link2symlink` puts its shims.
     *  - `PROOT_L2S_DIR` — link2symlink state, kept inside the rootfs.
     *  - `LD_LIBRARY_PATH` — so `libtalloc.so.2` resolves to the alias. Deliberately
     *    absent from [ProrootCommand]: proroot does not link against talloc, and
     *    keeping it there would inject host paths into a guest with no use for them.
     */
    fun environment(paths: PiPaths, extra: Map<String, String> = emptyMap()): Map<String, String> = buildMap {
        put("PROOT_LOADER", paths.prootLoader().absolutePath)
        put("PROOT_TMP_DIR", paths.tmp.path)
        put("PROOT_L2S_DIR", paths.l2s.path)
        put("LD_LIBRARY_PATH", "${paths.lib.path}:${paths.nativeLib.path}")
        putAll(GuestRecipe.environment(paths))
        putAll(extra)
    }

    /**
     * The CA bundle the git payload installs and [environment] points at
     * (`RuntimeProvisioner.installGit` extracts it from inside `git.tgz`, generated
     * at build time from the pinned `ca-certificates` deb).
     *
     * Forwarded from [GuestRecipe.GUEST_CA_BUNDLE], which is the single definition
     * both runtimes read; this alias stays because callers and harnesses already
     * spell it here, and a second literal is exactly what would drift.
     */
    const val GUEST_CA_BUNDLE = GuestRecipe.GUEST_CA_BUNDLE
}

/**
 * Replace a small text file's contents atomically, for the runtime's stamp files.
 *
 * The files this is used for ([PiPaths.stampFile], [PiPaths.selfCheckStamp], and the
 * per-payload `.digest`/`.list` files under `PiPaths.payloadStateDir`) are all read back
 * and compared, and all were written with `writeText`, which truncates first. A process
 * killed between the truncate and the write therefore leaves a **short** value, and a
 * short stamp is read as "this revision is not unpacked": the next boot re-reads and
 * re-compares every payload's state (and, for a short *payload* digest, re-extracts a
 * payload that was fine — or, for a short list, makes the next prune miss entries), and
 * `PiEngineHost.restart` refuses to restart at all. The same pattern is already the
 * house rule for `settings.json` and `auth.json` (`PiConfigFiles.write`,
 * `PiSettingsFileStore.writeDocument`); this is the runtime's copy of it, kept here
 * because the writers live in this package and a third spelling of it is exactly
 * what would drift.
 *
 * `Files.move` with `REPLACE_EXISTING` is an atomic rename within the same
 * directory, which is the same volume by construction (the temp file is created
 * beside the target). No `fsync`: these stamps describe work that has already been
 * flushed to the same filesystem, and the failure this prevents is a *truncated*
 * stamp, not a lost one.
 *
 * @return true when the target now holds [text].
 */
internal fun writeStampAtomically(target: File, text: String): Boolean = runCatching {
    AtomicFiles.writeText(target, text, fsync = true)
    true
}.getOrDefault(false)
