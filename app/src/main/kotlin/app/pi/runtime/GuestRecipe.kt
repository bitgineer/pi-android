package app.pi.runtime

import java.util.TimeZone

import java.io.File

/**
 * What the **two** container runtimes have in common: the bind table, the guest's
 * base environment, and the way a guest command is handed to `/bin/bash`.
 *
 * ## Why this is a separate object and not a copy
 *
 * `ProotCommand` and `ProrootCommand` differ in a short, exact list of flags and
 * variables. Everything the
 * two recipes *agree* on is in this file, so a change to a bind reaches both
 * runtimes or neither. A second, copy-pasted bind list is the defect this exists
 * to prevent: the two would drift silently, and the symptom would be a guest that
 * behaves differently depending on which engine the user happened to be on —
 * exactly the "A 案 vs B 案" divergence `docs/proroot-research.md` §5.P1-6 warns
 * about, but self-inflicted.
 *
 * Only `java.io.File` is imported, so `tools/run-app-pure-checks.sh` can compile
 * this file into a bare-JVM harness (see the `proroot` harness).
 */
object GuestRecipe {

    /**
     * Bind mounts every launch needs, in both runtimes.
     *
     * The pairs are the whole argument, not just the bind expression: `proot` and
     * `proroot` both spell a bind as two argv entries (`-b`, `host:guest`), and
     * keeping them paired here is what stops one builder from emitting the flag
     * without its value.
     *
     * ## The value that is shared is the *table*, not the spelling (2026-09-19)
     *
     * A bare host path (`-b /proc`) is proot's shorthand for `host == guest`, and that is
     * what this list returns. **proroot v1.2.8 rejects it**: its parser runs
     * `strchr(value, ':')` on the `-b` value and exits with
     * `[proroot] bad bind format (expected host:guest): /dev` before it forks anything.
     *
     * So `ProrootCommand` respells each entry through `ProrootCommand.bindArgument` while
     * proot takes this list verbatim. That asymmetry is deliberate and is the *only* thing
     * the two builders are allowed to disagree about beyond the documented flag table
     * — the entries, their order and which flag
     * carries them still come from here, so a bind added once still reaches both runtimes.
     * Guessing the convention at the call site instead would put the same bug back one
     * layer up.
     *
     * Every value also goes through [bindValue], so the **host** side is always spelled the
     * way the guest kernel reports it ([canonicalHost]) — the other half of this list's job,
     * and the fix for the `/data/user/0` vs `/data/data` alias.
     */
    fun binds(paths: PiPaths, storage: File?): List<List<String>> = buildList {
        add(listOf("-b", "/dev"))
        add(listOf("-b", "/dev/urandom:/dev/random"))
        add(listOf("-b", "/proc"))
        add(listOf("-b", "/sys"))
        add(listOf("-b", "/system"))
        add(listOf("-b", "/apex"))
        add(listOf("-b", "/proc/self/fd:/dev/fd"))
        if (storage != null) {
            add(listOf("-b", "${storage.path}:/sdcard"))
            add(listOf("-b", "${storage.path}:/storage/emulated/0"))
        }
        // `/dev/shm` is the **last** entry of the system table, and that position is copied
        // from the reference implementation rather than chosen here (2026-09-23): the live
        // DSHA launcher's argv is `/dev`, `/dev/urandom:/dev/random`, `/proc`, `/sys`,
        // `/system`, `/apex`, `/proc/self/fd:/dev/fd`, `/sdcard`, `/storage/emulated/0`,
        // **then** `<cache>/shm:/dev/shm` (`DSH-APP/DSHA`,
        // `runtime/ContainerRuntime.java` `baseArgv`). We previously emitted it third.
        //
        // It still has to be **after** `-b /dev`, because the later bind wins under both
        // runtimes (measured: with `/dev` first and `/dev/urandom:/dev/random` second, the
        // guest's `/dev/random` is urandom's device, major:minor 1:9), and last satisfies
        // that. Without this entry the guest's `/dev/shm` is whatever the host's `/dev`
        // happens to contain — Android ships none — and everything that uses POSIX shared
        // memory (Chromium/Playwright, some native addons) fails there.
        add(listOf("-b", "${paths.shm.path}:/dev/shm"))
    }.map { (flag, value) -> listOf(flag, bindValue(value)) }

    // `/tmp` is deliberately **not** bound any more (2026-09-23). It used to be
    // `-b <files>/pi/runtime/tmp:/tmp`; that entry is gone, and the reasoning is the fix
    // for the whole class, so it is recorded here rather than in a git log.
    //
    // A proroot bind mountpoint is where its `scandir(3)` / `mkstemp(3)` / `mkdtemp(3)`
    // return `ENOENT` for the entire subtree (`docs/proroot-scandir-defect.md`, measured
    // 12/12 on the pinned v1.2.8). Putting `/tmp` behind one therefore breaks every
    // `tmpdir()`-based temporary file at once: `gcc` segfaults inside proroot's own error
    // path, and libc's whole `__gen_tempname` family fails with the template untouched.
    //
    // The property that separates a broken bind from a working one is the bind's **host
    // source**, not the `-b` flag. `binds` below sources `/sdcard` from
    // `/storage/emulated/0` and `readdirSync` on it succeeds on the same device; the binds
    // whose host source was `<files>/…` are the ones that failed — and as of 2026-09-23
    // most of them are **gone**: `/tmp` stopped being a bind here, and pi's agent dir and
    // the workspace moved into the rootfs, where the guest reaches them through the prefix
    // and no bind exists at all.
    //
    // **But "inside the rootfs" is not "not app-private"** — the rootfs is itself
    // `<files>/pi/runtime/rootfs`, so a bind sourced from it is *still* the case that
    // failed, and two of those remain: `PiPaths.shm` (the entry below,
    // `<rootfs>/dev-shm`) and the terminal's `/workspace` (`PtyLauncher`, sourced from
    // `<rootfs>/workspace/pi/workspaces/<name>`). Neither is a mistake to fix here — the
    // source is app-private because that is where the data has to live for speed — they
    // are where the native `scandir`/`mkstemp` failure is still reachable by the measured
    // rule, covered for pi's own JS by `/opt/pi/scandir-fix.mjs` and **not** for native
    // binaries. What the workspace move bought is that the *engine* is out of that set.
    // Every other entry is a system path or shared storage.
    //
    // `TMPDIR` in [environment] is unchanged (`/tmp`): the app reaches a guest temporary
    // file by prefixing the rootfs ([app.pi.bridge.GuestPathMapping]), not through a bind.
    // [PiPaths.tmp] also survives — it is proot's **host-side** `PROOT_TMP_DIR`
    // (`PiRuntime.environment`), which has nothing to do with the guest's `/tmp`.

    /** `:` — how both runtimes spell a bind (`host:guest`), and what proroot's parser requires. */
    const val BIND_SEPARATOR: String = ":"

    /** `/proc`: synthetic and **process-relative**, so its paths must never be respelled. */
    private const val PROC: String = "/proc"

    /**
     * The other guest spellings of procfs descriptors — the same class as [PROC], and the
     * reason the exclusion is a **set** rather than one `startsWith`.
     *
     * `/dev/fd` is a procfs symlink (to `/proc/self/fd`), and `/dev/stdin` / `/dev/stdout` /
     * `/dev/stderr` are symlinks into `/proc/self/fd/{0,1,2}`. `File(…).canonicalPath`
     * resolves *those* to `/proc/<the app's pid>/fd/…`: a bind of the wrong directory, and —
     * worse — **a different string in every process**, so two launches would disagree about
     * the bind table. The shared table spells the descriptor bind as
     * `/proc/self/fd:/dev/fd` (host side under [PROC], already excluded); these four are the
     * *alias* spellings a future entry could plausibly use, and they are excluded here so the
     * rule holds for the whole class instead of for the one instance we happen to ship today.
     */
    private val PROC_ALIASED_HOST_PATHS: Set<String> =
        setOf("/dev/fd", "/dev/stdin", "/dev/stdout", "/dev/stderr")

    /**
     * The real resolver: the same resolution the kernel performs.
     *
     * Kept as a named value (rather than inlined into [canonicalHost]) so the bare-JVM harness
     * can install a *counting* delegate — `installCanonicalResolverForTest` — and assert the
     * memo's call count without re-implementing the rule.
     */
    private val defaultCanonicalResolver: (String) -> String = { path ->
        runCatching { File(path).canonicalPath }.getOrDefault(path)
    }

    @Volatile
    private var canonicalResolver: (String) -> String = defaultCanonicalResolver

    /**
     * Process-lifetime memo for [canonicalHost] — the hot-path half of this rule.
     *
     * Why it is safe to cache for the life of the process: the canonical spelling of a path
     * depends only on the symlink structure *along* that path, and every path this object is
     * asked about is either a system mount point (`/dev`, `/proc`, `/sys`, `/system`, `/apex`,
     * `/storage/emulated/0`) or a directory the app itself creates ([PiPaths.shm], the
     * terminal's workspace bind). None of those is re-linked while the app process lives;
     * shipping a different layout means an install, which replaces the process.
     *
     * Why it must exist: without it every guest spawn pays one `canonicalPath` per bind —
     * an engine turn spawns several guests, and each `canonicalPath` is a chain of `readlink`/
     * `stat` syscalls. With it, the cost is one resolution per distinct path per process and
     * **zero** on every subsequent spawn.
     */
    private val canonicalHosts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Install a counting resolver for the harness; see [defaultCanonicalResolver]. */
    internal fun installCanonicalResolverForTest(resolver: (String) -> String) {
        canonicalResolver = resolver
        canonicalHosts.clear()
    }

    /** Put the real resolver (and an empty memo) back after a harness measured the cache. */
    internal fun resetCanonicalResolverForTest() {
        canonicalResolver = defaultCanonicalResolver
        canonicalHosts.clear()
    }

    /** How many distinct hosts the memo currently holds; the harness asserts this. */
    internal fun canonicalHostCacheSizeForTest(): Int = canonicalHosts.size

    /**
     * The **host** side of a bind, respelled the way the guest kernel reports that
     * directory.
     *
     * ## Why this is not cosmetic (2026-09-20, measured on this device)
     *
     * `Context.getFilesDir()` hands out the *symlinked* spelling of the app's data
     * directory — `/data/user/0/<pkg>/files` — while the kernel's own path for the very
     * same directory is `/data/data/<pkg>/files` (`/data/user/0` is a symlink to
     * `/data/data`). Both runtimes turn host paths into guest paths by **string prefix
     * matching against the bind table**, so a bind whose host side is spelled one way
     * cannot match a path the kernel reports the other way.
     *
     * That is not hypothetical. The guest's *initial working directory* is the bound host
     * directory (proroot's `-w` resolves inside the rootfs and the child ends up on the
     * bind's host side — `ProrootCommand`'s KDoc has the measurement), so `getcwd()`
     * returns a host path spelled `/data/data/…` while the table says `/data/user/0/…`,
     * and everything resolved relative to the cwd then fails. Reproduced inside a live
     * proroot guest on this device, whose launcher argv contained
     * `-b /data/user/0/com.dsh.client/cache/shm:/dev/shm`:
     *
     * ```
     * $ cd /dev/shm && /bin/pwd
     * /data/data/com.dsh.client/cache/shm     # the host spelling: the reverse map missed
     * $ ls .
     * ls: cannot access '.': No such file or directory
     *
     * $ cd /sdcard && /bin/pwd                 # control: the table spells this one
     * /sdcard                                  # the way the kernel does
     * ```
     *
     * `canonicalPath` performs the same resolution the kernel does, so canonicalising the
     * host side makes the two spellings equal **by construction** instead of by luck. It
     * is a no-op for every path that is already canonical (`/dev`, `/proc`, `/sys`,
     * `/storage/emulated/0`, …), and it never touches the guest side.
     *
     * ## The `/proc` exception, and why it is load-bearing
     *
     * `/proc` is synthetic and **process-relative**: `/proc/self` resolves to *this*
     * process, so `canonicalPath` would turn the table's `/proc/self/fd:/dev/fd` entry
     * into `/proc/<the app's pid>/fd` — a bind of the wrong directory, and a *different*
     * string in every process. The entry must stay `/proc/self/fd` precisely so the guest
     * resolves it inside the guest's own proc. So the whole `/proc` subtree is returned as
     * written — and so are its **alias** spellings (`/dev/stdin|stdout|stderr|fd`), which
     * is the same failure one indirection away ([PROC_ALIASED_HOST_PATHS]).
     *
     * An unresolvable path also falls back to the path as written (the precedent is
     * `PiSettingsFileStore.kt:345`): a bind the caller asked for must still be emitted, and
     * that is exactly the case where the launcher's own error is the better report.
     *
     * ## The boundaries, all of them, in one place
     *
     * This is the **only** place a bind's host spelling is decided, so every case has to be
     * answered here rather than at a call site (ordering is the function body's ①②③④):
     *
     * | input | result | why |
     * |---|---|---|
     * | `""` / blank | as written | nothing to resolve; asking the filesystem would be a syscall for no answer |
     * | relative (`rel/x`) | as written | `File("rel/x").canonicalPath` resolves against the **JVM's `user.dir`**, inventing a bind source nobody asked for; the launcher's own error is better |
     * | `/proc`, `/proc/…` | as written | synthetic and process-relative |
     * | `/dev/fd`, `/dev/stdin`, `/dev/stdout`, `/dev/stderr` | as written | procfs descriptor aliases — same class |
     * | absolute, real | `canonicalPath`, **memoised** | what the kernel will report, so the runtimes' prefix map matches |
     * | absolute, missing | `canonicalPath` of what exists + the rest | `realpath` semantics; still emitted |
     * | multi-user `/data/user/<N>` | unchanged for N≠0 (no symlink), `/data/data/…` for N=0 | that is what the kernel does |
     * | `/storage/emulated/0` | unchanged | already the kernel's spelling — measured |
     *
     * The guest side is **never** touched by any of this.
     *
     * ## Cost
     *
     * One resolution per distinct host **per process** ([canonicalHosts]); every later spawn
     * is a map lookup. The bare-JVM harness pins the call count.
     */
    fun canonicalHost(host: String): String {
        // ① 空 / 空白：没有可解析的东西，返回原值（不要去问文件系统）。
        if (host.isBlank()) return host
        // ② 相对路径：`File("x").canonicalPath` 会拿 **JVM 的 user.dir** 拼出一个宿主绝对
        //    路径 —— 一个调用方从没要过的绑来源。启动器的报错比一个编出来的路径好。
        if (!host.startsWith("/")) return host
        // ③ `/proc` 子树与 procfs 的别名拼写：合成的、**相对进程**的，不能被解析
        //    （见 PROC_ALIASED_HOST_PATHS）。
        if (isProcessRelative(host)) return host
        // ④ 其余的按内核的方式解析一次，并在进程内记住（见 canonicalHosts）。
        return canonicalHosts.computeIfAbsent(host) { canonicalResolver(it) }
    }

    /** True when [host] is `/proc`, something under it, or a procfs descriptor alias. */
    private fun isProcessRelative(host: String): Boolean =
        host == PROC || host.startsWith("$PROC/") || host in PROC_ALIASED_HOST_PATHS

    /**
     * One `-b` value with its **host** side canonicalised ([canonicalHost]).
     *
     * A value **without** a colon is a bare host path — proot's shorthand for
     * `host == guest` — and is returned **unchanged**: there is no separate host side to
     * respell, and rewriting it would move the guest's mount point with it. (`ProrootCommand`,
     * which cannot use the shorthand, expands it itself as `canonicalHost(v):v`: only the
     * host side moves, so the guest mount point the shorthand named stays byte-identical.)
     *
     * This is the **only** place a bind's spelling is decided. Every bind both runtimes emit
     * goes through it — the shared table ([binds]) and the callers' extra
     * binds (`PiEngineHost`, `PtyLauncher`, `AgentLayout`, rendered by
     * `ProotCommand`/`ProrootCommand`) — which is what keeps the two runtimes' tables from
     * drifting apart, the thing this object exists for.
     */
    fun bindValue(value: String): String {
        val separator = value.indexOf(BIND_SEPARATOR)
        if (separator < 0) return value
        val host = value.substring(0, separator)
        return "${canonicalHost(host)}$BIND_SEPARATOR${value.substring(separator + 1)}"
    }

    /**
     * How a guest command is handed to the guest's shell — `/bin/bash -c <cmd>`.
     *
     * `-c`, not `-lc`. A login shell sources `/etc/profile` and every file it
     * pulls in, which measured ~1.5 s per guest start on this device — and there
     * is nothing for it to set up: [environment] already hands the guest `PATH`,
     * `HOME`, `TMPDIR`, `TERM` and `LANG` explicitly, and the pinned ubuntu-base
     * ships no `/etc/profile.d` payload this app depends on. Anything that *did*
     * need a login shell would be a dependency on a file the runtime tree can be
     * re-extracted without — exactly the kind of "works until the next wipe" that
     * `PiRuntime` avoids.
     */
    fun shellArgs(guestCommand: String): List<String> = listOf("/bin/bash", "-c", guestCommand)

    /**
     * The guest environment **both** runtimes give: shell basics, the TLS trust
     * store, and the one variable that belongs to the recipe rather than to a
     * runtime.
     *
     * The runtime-specific entries are added by the two builders on top of this
     * map — `PROOT_LOADER`/`PROOT_TMP_DIR`/`PROOT_L2S_DIR`/`LD_LIBRARY_PATH` in
     * `ProotCommand`, `PROROOT_*` in `ProrootCommand` — so no launch path can
     * inherit one runtime's variable while running the other, and a guest entry
     * added here reaches all of them.
     */
    fun environment(paths: PiPaths): Map<String, String> = buildMap {
        // ---- NARB_DISABLE_NATIVE_CACHE -------------------------------------
        // Why it is here, and why it is not conditional on the runtime:
        //
        // The guest runs Node, and Node's native-addon build cache publishes a
        // cached artefact with `link()` + `unlink()`. Under `--link2symlink` —
        // which **both** recipes must always pass, because without it every guest
        // `link()` fails with EACCES on this filesystem (`PiRuntime`'s KDoc, and
        // docs/proroot-research.md §5.P1-3, which also shows proroot granting a
        // *real* hard link where proot emulates one) — that first publication can
        // dangle. Keeping the cache off costs one rebuild per native extension and
        // removes a failure that is silent on the Node side.
        //
        // It belongs to the *recipe*, not to proot: the flag it compensates for is
        // required under both mechanisms. Setting it here rather than in the
        // guest's `/etc/profile.d` is deliberate: this map is what every
        // non-interactive path (`bash -c`) gets, and a profile script would only
        // reach the ones that source it.
        //
        // Source: docs/proroot-research.md §10.3, which records it from DSH App's
        // AGENTS.md ("其默认 link+unlink 缓存会在 --link2symlink 下首次悬空").
        // The device shell (`bridge/DeviceShell.kt`) is deliberately **not** a
        // caller: it runs `/system/bin/sh` as the app's own uid and clears its
        // environment on purpose (`DeviceShell.kt:57-63`), so no guest Node runs
        // there and the variable would be meaningless host clutter.
        put("NARB_DISABLE_NATIVE_CACHE", "1")
        put("HOME", "/root")
        put("TMPDIR", "/tmp")
        put("NODE_COMPILE_CACHE", "/tmp/pi-node-compile-cache")
        put("TERM", "xterm-256color")
        put("LANG", "C.UTF-8")
        put("PATH", "/opt/pi/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        // ---- TZ / TZDIR: one guest, two parsers, one directory that had no zone files ----
        //
        // (2026-10-04) `18817a7` wrote `TZDIR=/system/usr/share/zoneinfo`, on the belief that
        // "Android ships the zoneinfo database under `/system/usr/share/zoneinfo`". Android
        // ships **one packed file** there — `tzdata` (bionic's format, 429854 B) plus
        // `tz_version` (`007.001|2024a|001`) — and **no per-zone file**: no `Asia/`, no
        // `Asia/Shanghai`. That commit's own message says the path was never checked on a
        // device.
        //
        // The failure is silent. glibc 2.39 `time/tzfile.c` resolves a **relative** name as
        // `getenv("TZDIR") + "/" + name` and `fopen`s it — no `scandir`, and **no fallback to
        // the compiled-in `/usr/share/zoneinfo`**; when that open fails, `time/tzset.c` falls
        // through to the POSIX 1003.1 parser, where `Asia/Shanghai` reads as the name `Asia`
        // followed by `/`, which is not an offset, so the zone becomes "`Asia`, UTC+0". Every C
        // clock in the guest (`date`, `ls -l`, `git log`, python) was 8 h off while Node — pi
        // itself — was right, because ICU has its own zone database and never opens a file.
        // Both runtimes share this map and the bind table, so proot and proroot are wrong
        // together: this is not proroot's `scandir` defect.
        //
        // The value below is the **intersection of the two parsers**: glibc accepts
        // `{TZDIR}/<id>` (a readable TZif) or a POSIX spec (no file at all); ICU accepts `<id>`
        // or a POSIX spec, and **nothing that looks like a path** (measured on node v24.19.0:
        // `TZ=:/usr/share/zoneinfo/Asia/Shanghai` prints `GMT+0000`). So: the id when the guest
        // really has the file, otherwise the POSIX offset — never a naked short name, which is
        // UTC in glibc and the right hour in Node. Cost: one `stat` per guest launch.
        val zone = TimeZone.getDefault()
        val zoneId = zone.id
        put(
            "TZ",
            timezoneValue(
                zoneId = zoneId,
                zoneFileExists = guestZoneFile(paths, zoneId)?.isFile == true,
                secondsEast = zone.getOffset(System.currentTimeMillis()) / 1000,
            ),
        )
        put("TZDIR", GUEST_ZONEINFO_DIR)
        // The trust store, named explicitly because nothing else names it. The
        // pinned ubuntu-base ships no `/etc/ssl` at all; the git payload installs
        // [GUEST_CA_BUNDLE] and these two variables are what make anything read it.
        //
        // They are not redundant with each other or with the default:
        //  - `GIT_SSL_CAINFO` is git's own override, passed to libcurl as
        //    CAINFO, so git's HTTPS transport loads this one file directly;
        //  - `SSL_CERT_FILE` is the OpenSSL/GnuTLS convention, so the guest's other
        //    TLS consumers (python, wget, anything not carrying its own store) work
        //    too — Node does not need it, because Node ships its own CA store.
        //
        // The explicit path is load-bearing rather than belt-and-braces: libcurl's
        // compiled-in default here is the *directory* `/etc/ssl/certs`, which it
        // reads in `c_rehash` form (`<hash>.0` symlinks). The payload ships the
        // concatenated bundle and no hashed links, so a lookup through the
        // directory default would find nothing and every `https://` clone would
        // fail certificate verification.
        put("GIT_SSL_CAINFO", GUEST_CA_BUNDLE)
        put("SSL_CERT_FILE", GUEST_CA_BUNDLE)
    }

    /**
     * The **guest's own** zoneinfo tree — where the zone files are, and glibc's compiled-in
     * default for a relative `TZ`. **It must never be spelled under `/system`** (that was
     * `18817a7`'s defect; [environment]'s comment has the measurements, and
     * `GuestTimezoneCheck` pins the rule).
     */
    const val GUEST_ZONEINFO_DIR = "/usr/share/zoneinfo"

    /**
     * The value `TZ` carries, from the three facts that decide it: the device's zone id,
     * whether the guest has a tzfile for that id, and the offset that id means *right now*.
     *
     * Pure, and deliberately the whole decision: the harness drives every branch with no device
     * and no guest rootfs. The two branches are the intersection of the two parsers — see
     * [environment]'s comment; the floor is [offsetSpec], never a naked short name.
     */
    fun timezoneValue(zoneId: String?, zoneFileExists: Boolean, secondsEast: Int): String {
        val id = zoneId
        return if (id != null && zoneFileExists && isSafeZoneId(id)) id else offsetSpec(secondsEast)
    }

    /** `<rootfs>/usr/share/zoneinfo/<id>`, or null when [zoneId] may not be joined onto it. */
    private fun guestZoneFile(paths: PiPaths, zoneId: String?): File? =
        if (isSafeZoneId(zoneId)) File(paths.rootfs, "$GUEST_ZONEINFO_DIR/$zoneId") else null

    /**
     * Whether [zoneId] may be joined onto [GUEST_ZONEINFO_DIR]. `TimeZone.getDefault().id` is a
     * string the **device** chose, so it is untrusted input on its way into a file path (`..`,
     * a leading `/`, a backslash, a NUL); the rule also rejects the ids this device really
     * returns, such as `GMT+08:00`, which have no zone file anywhere.
     *
     * The shape is the IANA id shape: non-empty `[A-Za-z0-9_+-]` segments separated by `/`.
     * `Etc/GMT-8` passes; `Asia/Shanghai/`, `Asia//Shanghai`, `/Asia`, `../etc/passwd`, `a\b`,
     * `GMT+08:00`, `""` and `null` do not.
     */
    fun isSafeZoneId(zoneId: String?): Boolean {
        val id = zoneId ?: return false
        if (id.isEmpty() || id.length > 255) return false
        return id.split('/').all { segment ->
            segment.isNotEmpty() && segment.all { c ->
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '+' || c == '-'
            }
        }
    }

    /**
     * A POSIX `TZ` spec for [secondsEast] seconds east of UTC — the floor when the guest has no
     * zone file for the device's id. Needs no file, and both parsers understand it.
     *
     * The sign is POSIX's (`CST-8` is UTC+8: the offset is what you add to *local* time to get
     * UTC) and a name containing digits must be quoted. Both halves were measured against glibc
     * and node v24.19.0: `<+08>-8` is UTC+8, while `<08>-8` (no sign in the name) and
     * `<+05:30>-5:30` (colon inside it) are **silently read as offset 0** — so the sign is
     * always written and the colon is kept out of the name. `0` returns the word `UTC`.
     *
     * Seconds are emitted when the offset has them (historical LMT offsets; no post-1970 zone
     * does), because POSIX allows `hh[:mm[:ss]]` and rounding them away would be a silent lie.
     * DST is this branch's price: the offset in force at launch, not the transitions.
     */
    fun offsetSpec(secondsEast: Int): String {
        if (secondsEast == 0) return "UTC"
        val east = secondsEast > 0
        val abs = kotlin.math.abs(secondsEast.toLong())
        val hours = (abs / 3600).toInt()
        val minutes = (abs % 3600 / 60).toInt()
        val seconds = (abs % 60).toInt()
        val hh = hours.toString().padStart(2, '0')
        val mm = minutes.toString().padStart(2, '0')
        val ss = seconds.toString().padStart(2, '0')
        val name = buildString {
            append('<')
            append(if (east) '+' else '-')
            append(hh)
            if (minutes != 0 || seconds != 0) append(mm)
            if (seconds != 0) append(ss)
            append('>')
        }
        // POSIX's offset sign is local-minus-UTC inverted; the name's sign is the plain one.
        val posixSign = if (east) "-" else "+"
        return when {
            seconds != 0 -> "$name$posixSign$hours:$mm:$ss"
            minutes != 0 -> "$name$posixSign$hours:$mm"
            else -> "$name$posixSign$hours"
        }
    }

    /**
     * The CA bundle the git payload installs (`RuntimeProvisioner.installGit`
     * extracts it from inside `git.tgz`, generated at build time from the pinned
     * `ca-certificates` deb).
     */
    const val GUEST_CA_BUNDLE = "/etc/ssl/certs/ca-certificates.crt"
}
