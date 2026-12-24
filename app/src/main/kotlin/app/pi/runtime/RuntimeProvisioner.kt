package app.pi.runtime

import android.content.res.AssetManager
import android.util.Log
import app.pi.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Unpacks the bundled runtime on first launch, and keeps it in step with the
 * packaged payloads afterwards **without deleting anything the user owns**.
 *
 * Two trees, deliberately separated:
 *  - `<files>/pi` holds user data — sessions, settings, extensions, credentials,
 *    workspaces — and must survive an app update untouched.
 *  - `<files>/pi/runtime` is volatile: it is what a payload change may rewrite.
 *
 * ## Why provisioning is per payload and not one global stamp
 *
 * It used to compare one SHA-256 over every payload with `<files>/pi/runtime/.stamp`
 * and, on any difference, `deleteRecursively()` the whole volatile tree and re-extract
 * all six archives. So *any* single payload change — a pi version bump, a Node bump, a
 * new library in the git closure, a proroot `.so` — destroyed the guest environment
 * the user had built inside that tree: apt/pip packages, `npm -g`, `/usr/local/bin`,
 * edits to `/etc`, and all of `/root` except the bind-mounted `.pi/agent`. The user's
 * words are 「我为什么每次升级完软件？很多东西，很多文件都会没有。哪他妈有这样的软件」.
 *
 * So each payload now carries its own state under the volatile tree,
 * `<files>/pi/runtime/.payloads/<name>.digest` and `<name>.list` ([PiPaths.payloadStateDir]):
 *
 *  - `<name>.digest` — the digest of the bytes this payload was last extracted from;
 *  - `<name>.list` — every path that payload owns, relative to `paths.runtime`, sorted, one
 *    per line: **files, symlinks *and* directories**. Directories belong in it because
 *    ownership has to hold for them too: a directory is not tracked, the files inside it are
 *    pruned away on the next upgrade while the directory itself stays behind, forever — and an
 *    empty `node_modules` directory is not a harmless few bytes, it is what makes Node's
 *    resolution fail in place instead of looking one level up. See [PayloadPrune]'s "目录也在
 *    清单里" for the whole argument and why the existing depth-ordered single-node delete
 *    needs no new mechanism to honour it.
 *
 * The decision, and its cost. A matching `.stamp` reaches none of this (see the fast path
 * below); these are the cases once it does not match:
 *
 *  - **digest unchanged** — the payload is not touched at all. The whole decision is one
 *    16-byte asset read and one string comparison per payload.
 *  - **digest changed** — the payload is extracted **over** the existing tree (no
 *    `deleteRecursively` of anything the payload does not own), and then only
 *    `old.list − new.list` is deleted ([PayloadPrune.victims]), which is what keeps
 *    upstream-removed files from lingering while leaving every file the user created —
 *    those are in neither list — untouchable. Directories are in the same set difference and
 *    in the same pass: deepest-first ordering deletes a file before its parent directory, and
 *    a non-empty directory simply refuses to be deleted, which is exactly the rule "never
 *    take anything the user put in there".
 *  - **no per-payload state at all** (every install that predates this change) — every
 *    payload is re-extracted over the tree with **no** whole-tree wipe and **no** prune:
 *    there is no old list to prune against, so this transition cannot delete anything.
 *
 * The payload lists measured **21,259 paths / 2.0 MiB** of text (files and symlinks only —
 * the directory rows are a later addition, see [PayloadPrune]), from the pinned archives
 * (`ubuntu-base` 2,758, `node` 4,714, `pi-engine` 13,531, `git` 252, `ripgrep` 2, `fd` 2),
 * against the 121,072,689 bytes (115.5 MiB) of payload archives these binaries ship. On device
 * each is read once per attempt (only on the slow path), parsed once into a `Set`, and used for
 * one set difference — never re-read or re-parsed per payload.
 *
 * ## Why this is faster than what it replaced, not only safer
 *
 *  - a cold start that changes nothing does exactly what it always did: one 16-character
 *    asset read and one `.stamp` comparison, then the same two idempotent repairs. No
 *    digest, no list, no traversal;
 *  - a revision that moved while no *runtime* payload did (a proroot `.so` change, say)
 *    reads twelve small digest files — a few hundred bytes — and extracts nothing;
 *  - a payload that really changed is the only one extracted, over the tree: the archive
 *    is the only thing written. `pi-engine.tgz` is 22,944,170 bytes compressed (measured
 *    on this checkout), where the old path deleted the guest environment and re-wrote
 *    >438 MB of tree ([RuntimeSpaceBudget]'s measurements for the three large payloads
 *    alone).
 *
 * ## The one path that may still delete the tree
 *
 * [ensureReady]'s `rebuild` parameter is the explicit repair decision — a genuinely
 * broken or incomplete tree (a failed boot-time self-check, a missing rootfs, the user
 * asking for a repair) — and it is the **only** caller of [wipe]. It is never derived
 * from "the digest changed": a payload change is a re-extraction over the tree, never a
 * deletion of it. [deleteTreeInsideVolatile] is the structural half of that promise:
 * every recursive delete in this class is checked against [VolatileTree] first, and
 * [PiPaths] asserts at construction that the workspace root, the agent dir and
 * `persist/` are outside the volatile tree.
 *
 * The work is a sequence of named steps so the first launch can show honest
 * progress instead of a spinner: unpacking a rootfs takes tens of seconds on a
 * phone and an unexplained wait reads as a hang. The steps name **only** the work
 * this attempt actually does, and a boot that finds every payload current says so
 * instead of showing extraction steps that never ran.
 */
class RuntimeProvisioner(
    private val paths: PiPaths,
    private val assets: AssetManager,
) {

    enum class InstallMode {
        FirstInstall,
        Update,
        Repair,
        Rebuild,
    }

    data class Step(
        val label: String,
        val index: Int,
        val total: Int,
        val detail: String? = null,
        val subProgress: Float? = null,
        val mode: InstallMode = InstallMode.FirstInstall,
        val phaseKey: String? = null,
    ) {
        val fraction: Float
            get() {
                if (total <= 0) return 0f
                val sub = (subProgress ?: 0f).coerceIn(0f, 0.99f)
                return ((index.toFloat() + sub) / total.toFloat()).coerceIn(0f, 1f)
            }
    }

    enum class FailureKind {
        InsufficientStorage,
        CorruptPayload,
        ExtractionFailed,
        TreeAuditFailed,
        MountsActive,
        DurableRestoreFailed,
        RuntimePayload,
    }

    open class ProvisioningException(
        message: String,
        cause: Throwable? = null,
        val failureKind: FailureKind = FailureKind.RuntimePayload,
    ) : IOException(message, cause)

    /** One payload archive the assembler is expected to place in `assets/runtime/`. */
    private data class Payload(val name: String, val required: Boolean)

    /**
     * What the pre-flight audit found for one payload.
     *
     * Internal rather than private so the diagnostic report can print the same six
     * lines the boot screen shows: the report has to answer "does this APK carry
     * every payload, and how big is each one", and re-deriving that from
     * `AssetManager` in a second place would be a second answer to the same
     * question (see [payloadInventory]).
     */
    internal data class PayloadInfo(
        val asset: String,
        val required: Boolean,
        val bytes: Long,
        val via: String?,
        val error: String?,
    ) {
        val ok: Boolean get() = error == null && bytes > 0L
    }

    /**
     * The pre-flight audit's result as rendered for the screen, one payload per
     * line. Written by [auditPayloads]; read by [payloadReportBlock] when a later
     * step fails, so a failure after the audit still carries the audit with it.
     */
    private var payloadReport: String = ""

    /**
     * What this attempt could not finish *after* a payload was extracted: the old-payload
     * paths [prunePayload] could not delete, and any per-payload state [recordPayloadState]
     * could not write. One entry per problem, `"<path 或载荷>（<原因>）"`.
     *
     * A field for the same reason [payloadReport] is one: it is a per-attempt diagnostic that
     * one step produces and a later step renders, and the alternative — returning it — would
     * change the call while the call *shape* is what the harness pins as the fix for the
     * original ordering bug (`extract → prune → record`,
     * `app/src/test/kotlin/app/pi/runtime/RuntimePayloadStateCheck.kt`, P17). Cleared at the
     * start of every slow-path attempt and never read on the fast path, so a stale value
     * cannot outlive the attempt that wrote it.
     *
     * Why a failed prune is *reported* rather than retried: it keeps the payload's new digest
     * recorded, so the payload is not re-extracted next boot and the delete is not attempted
     * again. The alternative — not recording the digest — would re-extract the whole payload
     * on every single boot until the undeletable node went away, i.e. minutes per launch
     * forever. So the honest fix is to say it out loud; the fresh-list-not-recorded variant is
     * written up in the report instead.
     */
    private val payloadWarnings = mutableListOf<String>()

    /**
     * 这台设备上"符号链接建不出来、改用壳脚本"的入口（`/usr/local/bin/node` 等）。
     *
     * 只在拒绝 `symlink(2)` 的设备上非空；`provision` 结束时把它变成启动页的一行提示 ——
     * 用户需要知道为什么这里的 `node` 是个脚本，而不是链接。
     */
    private val substitutedLinks = mutableListOf<String>()

    /**
     * Directories this attempt **kept** because they were not empty.
     *
     * The counterpart of [payloadWarnings], and deliberately not part of it: a directory that
     * still holds something the lists do not own refusing to be deleted is the *designed*
     * outcome of the safety rule (see [prunePayload]), not a problem to put on the boot page.
     * It is reported to `logcat` by [reportKeptDirectories] instead. Cleared per attempt, like
     * [payloadWarnings].
     */
    private val keptDirectories = mutableListOf<String>()

    /**
     * What one provisioning attempt actually did.
     *
     * Returned rather than kept in a field because two callers need the same answer
     * about *this* attempt: the boot screen's last step and the boot audit
     * ([BootAudit]), which records on upgrade whether anything was re-extracted. A
     * field would be shared state between concurrent attempts; the return value cannot
     * be.
     */
    data class ProvisionOutcome(
        /** Payload archives re-extracted this attempt, in the order they were unpacked. */
        val reextracted: List<String>,
        /**
         * True when the device had no per-payload state at all, so every payload was
         * extracted over the tree. See the class KDoc: this is the transition that must
         * be impossible to lose anything in, and it prunes nothing.
         */
        val migrated: Boolean,
        /** True when the explicit repair path ran and [wipe] deleted the tree first. */
        val rebuilt: Boolean,
        /** Mode of this provisioning pass for contextual UI progress. */
        val mode: InstallMode = InstallMode.Update,
        /** Total step count emitted on this slow path (including any host trailing steps). */
        val totalSteps: Int = 0,
    )

    /**
     * Bring the packed runtime up to date.
     *
     * The decision is per payload and never deletes the tree: for each payload, compare
     * its packaged digest with the one recorded in `.payloads/<name>.digest`; extract
     * over the tree only the ones that differ; prune only the paths the old list owned
     * and the new one does not. See the class KDoc for the full account and for why a
     * payload that did not change costs one small read.
     *
     * @param revision the digest of the per-payload digests, written to the stamp file at
     *        the end. It decides nothing about extraction — that is each payload's own
     *        digest — it records which revision of the payload set this tree holds.
     * @param rebuild the **explicit repair decision**: delete the volatile tree and
     *        extract every payload again. The only caller that may pass true is a caller
     *        that has decided the tree is genuinely broken or incomplete (a failed
     *        boot-time self-check, a missing rootfs, a user asking for a repair). It is
     *        never derived from a digest comparison, and this is the only path that may
     *        delete anything the user could have touched inside the guest.
     * @param trailingSteps optional post-provisioning steps owned by the caller (e.g.
     *        container self-check + engine startup) so progress stays honest up to Ready.
     * @param onStep progress, one call per named step. The list names only the work this
     *        attempt actually does; when every payload is current it says exactly that.
     */
    suspend fun ensureReady(
        revision: String,
        rebuild: Boolean = false,
        /**
         * **不删数据的修复**：跳过"戳记相符就什么都不做"的快路径，把每个 payload 重新解包
         * 一遍（覆盖写），再重写戳记。
         *
         * 为什么需要它：快路径只比 `<runtime>/.stamp` 与 payload 的摘要 —— 它证明的是
         * "这个 APK 的运行时被解包过"，**不是**"现在这棵树还完整"。文件被删、被写坏、
         * 被半途中断的解包留下空洞时，戳记仍然相符，于是「重试」永远返回成功、引擎永远
         * 起不来，用户只剩「重建运行时」一条路 —— 而那条路会删掉他在 guest 里装的一切。
         * 这一档填的就是中间那条：重新解包（不 wipe），把缺的/坏的补回来。
         *
         * 与 [rebuild] 的区别只有一处：**不调用 `wipe()`**。所以 `/usr/local`、`/root`、
         * apt/pip/npm 装的东西都还在；代价是要重新解出全部 payload（首次安装那个量级），
         * 因此它只该在"启动失败之后的那一次重试"上被触发，不在每次冷启动。
         */
        repair: Boolean = false,
        trailingSteps: Int = 0,
        onStep: (Step) -> Unit = {},
    ): Result<ProvisionOutcome> = withContext(Dispatchers.IO) {
        runCatching { provision(revision, rebuild, repair, trailingSteps.coerceAtLeast(0), onStep) }
    }

    private fun provision(
        revision: String,
        rebuild: Boolean,
        repair: Boolean,
        trailingSteps: Int,
        onStep: (Step) -> Unit,
    ): ProvisionOutcome {
        // ---------------------------------------------------------------- fast path
        // Byte-for-byte the boot this app has always had: read the 16-character
        // revision from the APK and compare it with `<files>/pi/runtime/.stamp`. Equal
        // means "this revision is unpacked" and the answer is the same as it was before
        // per-payload state existed — no digest read, no list read, no traversal, no
        // count, not even a `mkdirs` the old early return did not perform. A cold start
        // that changes nothing must not become more expensive because updates got safer.
        //
        // `rebuild` deliberately bypasses it: a caller that decided the tree is broken
        // must be able to rebuild a tree whose stamp happens to match.
        //
        // ...and a current stamp is not proof that the tree is *complete*. A device report
        // (2026-11-03) had a finished unpack, a current stamp, and a rootfs without
        // `/bin/bash`: proot then fails at `which()` with "not found", every later boot
        // takes this early return, and only 「重建运行时」 — which deletes everything the user
        // installed inside the guest — could get past it. So this path asks
        // [RuntimeTreeAudit.criticalProblems] first (four probes on paths the guest cannot
        // run without, a few microseconds against a boot) and treats a tree that lacks any
        // of them as "not provisioned": `treeIncomplete` below plans every payload, which
        // extracts **over** the tree and deletes nothing.
        if (!rebuild && !repair && paths.rootfs.isDirectory) {
            val stamp = stampState()
            // Once a tree has been verified, the verdict is recorded in the stamp's second
            // line. Probing four paths on **every** launch would make every healthy phone
            // pay for a defect that happens once per install — and a tree this version
            // wrote was already gated at unpack time. So: probe only for a stamp that does
            // not carry the marker (one written by an older version, or one whose marker
            // never landed), and write it as soon as the tree answers.
            if (stamp.revision == revision) {
                if (stamp.audited || RuntimeTreeAudit.criticalProblems(paths.rootfs).isEmpty()) {
                    if (!stamp.audited) writeStamp(revision)
                    return finishCurrent(revision, migration = false, onStep)
                }
            }
        }

        // `<files>/pi` may not exist yet on a first boot, and `usableSpace` on a path
        // that does not exist answers 0 - which [RuntimeSpaceBudget.shortfall] reads as
        // "cannot tell" and would silently skip the check exactly when a fresh install
        // on a full phone is the case worth catching. Creating it here costs nothing:
        // this path is already doing real work.
        paths.home.mkdirs()

        // ---------------------------------------------------------------- slow path
        // Reached only when the stamp differs (a new APK, a repaired stamp, a first
        // install) or when the caller asked for a rebuild. The per-payload digests and
        // lists are read **here**, once, and never on the fast path.
        //
        // Captured before anything creates it: "this device has never had per-payload
        // state" is the migration condition, and reading it after the first payload was
        // recorded would answer false. `stateDir.exists()` is not the same question as
        // "every digest is present" - a crash between two payloads leaves a directory
        // with one digest in it, and that case must re-extract only the rest.
        val migration = !paths.payloadStateDir().exists()
        // A tree without a rootfs is incomplete rather than merely out of date. Treating
        // it as "every payload changed" re-extracts over what is there (nothing is
        // deleted), which repairs it without needing the explicit rebuild.
        val rootfsMissing = !paths.rootfs.isDirectory
        // 有根目录、却缺了 guest 起不来必须要的那几个文件 —— 上面快路径的判据，这里再算一次
        // （快路径只在戳记相符时才会走到；走到这里说明戳记不符、或者戳记相符但树是残的）。
        // 与 `rootfsMissing` 同一个处置：全部载荷覆盖解压一遍，不删任何东西。
        val treeIncomplete = !rootfsMissing && RuntimeTreeAudit.criticalProblems(paths.rootfs).isNotEmpty()

        // A warning accumulator, cleared per attempt: same shape and same reason as
        // [payloadReport] (written on this path, read on this path only).
        payloadWarnings.clear()
        keptDirectories.clear()
        // Per attempt like the warnings: this list is what the boot screen reports as
        // "N 个入口用壳脚本代替", and leaving it to accumulate would report the count of every
        // repair this process ever did.
        substitutedLinks.clear()

        // P1b: a `wipe()` killed between its move-out and its move-back leaves the user's
        // sessions/workspaces parked in `<files>/pi/.preserve`, and nothing else in this app
        // ever looks at that directory. Recovery runs **here**, before any payload is
        // extracted, so the directories are back where they belong before anything writes
        // near them; `finishCurrent` calls the same function for the plan-is-empty case (and
        // for the stamp-hit boot), where it is one `isDirectory` probe because the directory
        // is normally absent.
        val recoveryWarning = recoverStrandedDurableDirs()

        // The three directories [wipe] used to be the only creator of. Creating them on
        // this path (and not on the fast one) keeps the fast path's fixed cost exactly
        // where it was.
        prepareVolatileDirs()

        // Every payload's state and packaged digest is read **once** on this path and the
        // answers are reused: a comparison for the plan, and then — for the payloads that
        // are extracted — the same digest and the packaged list for the prune and for the
        // state write. Nothing is read or parsed twice, and none of it happens at all on
        // the fast path above.
        val stateDigests = PAYLOADS.associateWith { readStateDigest(it) }
        val packagedDigests = PAYLOADS.associateWith { packagedDigest(it) }
        val plan: List<Payload> = when {
            rebuild -> PAYLOADS
            // 不删数据的修复：每个 payload 都重解一遍（覆盖写），把缺失/损坏的文件补回来。
            repair -> PAYLOADS
            rootfsMissing -> PAYLOADS
            // 残树（戳记在、文件缺）：同样全部重解一遍。`migration` 之前，因为它说的是
            // "这棵树现在不能用"，而迁移只是"这是第一次用新格式"。
            treeIncomplete -> PAYLOADS
            migration -> PAYLOADS
            else -> PAYLOADS.filter { payload ->
                // An APK that carries no engine asset (the assembler always writes one,
                // but a hand-assembled package need not) has nothing to extract for it and
                // can never record a digest, so without this it would re-run this whole
                // slow path on every boot. [extractEngine] already treats a missing engine
                // asset as provisionable. On a first install the branches above still
                // include it, which is what creates `<rootfs>/opt/pi`.
                if (payload.name == ENGINE_ARCHIVE && !assetExists("runtime/$ENGINE_ARCHIVE")) {
                    return@filter false
                }
                stateDigests[payload] != packagedDigests[payload]
            }
        }

        // A revision can move without any *runtime* payload moving: the five proroot
        // `.so` files are payloads too, and Android's native-library extractor installs
        // them outside this tree. That case must say "already current" and record the new
        // revision — not re-extract 110 MiB because a number moved.
        if (plan.isEmpty()) {
            return finishCurrent(revision, migration = false, onStep)
        }

        val installMode = when {
            rebuild -> InstallMode.Rebuild
            repair -> InstallMode.Repair
            rootfsMissing -> InstallMode.FirstInstall
            else -> InstallMode.Update
        }

        data class PlannedStep(val label: String, val phaseKey: String, val detail: String? = null)

        // The step list is the plan, **in the order the work runs**: a payload that did
        // not change contributes no step, so the progress bar's total is the work that is
        // really about to happen (plus any caller-owned trailing steps like self-check & launch).
        val steps = buildList {
            add(PlannedStep(tr("校验内置运行包", "Verifying runtime packages"), "audit"))
            if (migration && !rebuild && !rootfsMissing) {
                add(
                    PlannedStep(
                        tr("迁移至增量更新格式", "Migrating to incremental format"),
                        "migrate",
                        tr("仅覆盖内置组件，完整保留用户数据", "Preserving all user data and packages"),
                    ),
                )
            }
            add(PlannedStep(tr("检查存储空间", "Checking available storage"), "prepare"))
            if (rebuild) {
                add(
                    PlannedStep(
                        tr("清理易失运行环境", "Clearing ephemeral runtime"),
                        "rebuild",
                        tr("工作区、会话与配置均完整保留", "Workspaces, sessions & settings are preserved"),
                    ),
                )
            }
            plan.forEach { payload -> add(PlannedStep(stepLabel(payload), payloadPhaseKey(payload))) }
            add(
                PlannedStep(
                    tr("写入网络与容器配置", "Configuring container & DNS"),
                    "configure",
                    tr("配置 DNS 解析与本地环境目录", "Setting up DNS and guest directories"),
                ),
            )
            add(
                PlannedStep(
                    if (trailingSteps > 0) {
                        tr("校验运行环境完整性", "Finalizing runtime layout")
                    } else {
                        tr("准备完成", "Ready")
                    },
                    "finalize",
                ),
            )
        }
        val totalSteps = steps.size + trailingSteps
        var index = 0
        fun emit(
            label: String = steps[index].label,
            detail: String? = steps[index].detail,
            subProgress: Float? = null,
            phaseKey: String = steps[index].phaseKey,
        ) {
            onStep(
                Step(
                    label = label,
                    index = index,
                    total = totalSteps,
                    detail = detail,
                    subProgress = subProgress,
                    mode = installMode,
                    phaseKey = phaseKey,
                ),
            )
        }

        // Pre-flight, and deliberately *before* anything destructive: the audit is the
        // step that can prove the APK's payload is unusable, and a package that cannot be
        // read must not destroy a runtime that works. `auditPayloads` throws only for the
        // payloads the unpack needs; see its KDoc for why the engine is reported but not
        // required.
        emit()
        val payloads = auditPayloads()
        emit(detail = auditSummaryDetail(payloads), subProgress = 0.85f)
        index++

        // The migration gets its own named step rather than a silent plan of six
        // payloads: it is the one transition whose whole point is that it deletes
        // nothing, and the user should be able to read that on the boot screen.
        if (migration && !rebuild && !rootfsMissing) {
            emit(subProgress = 0.5f)
            index++
        }

        // Pre-flight too, and it has to be *here*: after the audit (so the real payload
        // sizes are known) and before the first extraction. Without it, a phone that is
        // out of space loses the runtime that worked, fails half way through the new
        // one, and - because the per-payload digests below are only written after a
        // payload is complete - repeats the whole thing on the next launch. The measured
        // requirement and the sentence the user gets are in [RuntimeSpaceBudget].
        //
        // Only the planned payloads are counted: a payload that will not be extracted
        // does not need room.
        //
        // `usableSpace` on an unreadable path answers 0, and
        // [RuntimeSpaceBudget.shortfall] treats that as "cannot tell" rather than "out
        // of space", so this can never refuse a boot because of a number it could not
        // read.
        val plannedAssets = plan.mapTo(HashSet()) { "runtime/${it.name}" }
        val payloadBytes = payloads.filter { it.ok && it.asset in plannedAssets }.sumOf { it.bytes }
        // Reclaim any orphaned staging directories from an interrupted previous unpack
        // (e.g. node-stage can hold ~200 MB) and stale proot scratch dirs BEFORE checking
        // free space so a killed first-install does not trigger a false out-of-space error.
        reclaimStaleStagingDirs()
        runCatching { paths.sweepStaleProotTmp() }
        val fullUnpack = rebuild || rootfsMissing || migration || plan.size == PAYLOADS.size
        val available = paths.home.usableSpace
        val required = RuntimeSpaceBudget.requiredBytes(payloadBytes, fullUnpack)
        emit(
            detail = if (available > 0L) {
                tr(
                    "预计需 ${formatBytes(required)} · 设备可用 ${formatBytes(available)}",
                    "~${formatBytes(required)} needed · ${formatBytes(available)} free",
                )
            } else {
                null
            },
            subProgress = 0.5f,
        )
        RuntimeSpaceBudget.shortfall(available, payloadBytes, fullUnpack)?.let { missing ->
            throw ProvisioningException(
                message = RuntimeSpaceBudget.message(available, payloadBytes, fullUnpack) +
                    "\n（本次预检：可用 $available 字节，本次要解的载荷 $payloadBytes 字节，" +
                    "预计至少需要 $required 字节，" +
                    "还差 $missing 字节）",
                failureKind = FailureKind.InsufficientStorage,
            )
        }
        index++

        // The explicit repair path: the only place in this class that deletes the tree,
        // and it is reachable only when the caller passed `rebuild = true`.
        if (rebuild) {
            emit(subProgress = 0.25f)
            wipe()
            emit(subProgress = 0.95f)
            index++
        }

        for (payload in plan) {
            val cur = steps[index]
            emit()
            // 清单在这里读一次：解压进度要它的行数做分母，下面的 prune 与状态记录复用同一份。
            val newList = packagedList(payload)
            entryProgress = progressFor(
                label = cur.label,
                index = index,
                total = totalSteps,
                entries = newList?.size,
                mode = installMode,
                phaseKey = cur.phaseKey,
                onStep = onStep,
            )
            try {
                extractPayloadOver(payload)
            } finally {
                entryProgress = null
            }
            // ---------------------------------------------- the gate, per payload
            // **Before** the digest is recorded, and that order is the whole point. The
            // extractor now throws on a link it could not create, but "no exception" is
            // not yet "the payload's files are usable": a short write, a copy that landed
            // as an empty directory, an exec bit the filesystem refused, or a guest-absolute
            // symlink pointing at something the payload never wrote all reach this line
            // silently. So each payload is asked about *its own* files
            // ([RuntimeTreeAudit.requirementsFor]), and a payload that cannot answer is a
            // failure of this boot — its digest is never written, so the next launch
            // re-extracts exactly it (nothing is deleted, no rebuild needed).
            //
            // The engine payload is exempt only when the APK carries no engine asset:
            // `extractEngine` treats that as provisionable (a hand-assembled package), and
            // the host's own "引擎未安装" check is the card for it.
            val meta = payloadMetaName(payload)
            val gated = !(payload.name == ENGINE_ARCHIVE && !assetExists("runtime/$ENGINE_ARCHIVE"))
            if (gated) {
                val problems = RuntimeTreeAudit.failures(paths.rootfs, RuntimeTreeAudit.requirementsFor(meta))
                if (problems.isNotEmpty()) {
                    throw ProvisioningException(RuntimeTreeAudit.payloadFailure(meta, paths.rootfs, problems), failureKind = FailureKind.TreeAuditFailed)
                }
            }
            // Order matters: extract over first (the new bytes are in place), then delete
            // only what the old list owned and the new one does not, then record the new
            // state. Recording before pruning would lose the old list.
            //
            // The packaged list is read once here and handed to both steps; the digest was
            // already read for the plan. One asset read per payload per attempt, never two.
            prunePayload(payload, newList)
            val recordWarning = recordPayloadState(payload, packagedDigests[payload], newList)
            if (recordWarning != null) payloadWarnings += recordWarning
            index++
        }
        // One line for the directories this pass deliberately left alone (user content inside
        // them). Here rather than at the end so a later failure cannot swallow it.
        reportKeptDirectories()

        // ------------------------------------------------ the tree, verified, not assumed
        // Everything above can report success while the tree is still unusable: the
        // archives are read, the prunes run, the digests land — and the guest's own
        // `/bin/bash` is missing, which is what a device reported (2026-11-03) with a
        // complete-looking unpack and a `not found` from proot's `which()`.
        //
        // So the *slow* path — the one that just wrote several hundred megabytes — ends by
        // asking the tree, not the bookkeeping: repair the four usrmerge links whose target
        // is present but whose link is missing or dangling ([RuntimeTreeAudit.repairUsrMergeLinks];
        // the one failure mode that is about the link and not the bytes), then re-check the
        // critical paths. Whatever is still missing at that point is not something another
        // retry fixes by itself, so it fails **here**, before the config write and before the
        // stamp: the boot card then says which path, what `/bin` actually is, and what the
        // rootfs contains, instead of proot's two-line "not found" three steps later.
        if (substitutedLinks.isNotEmpty()) {
            payloadWarnings +=
                "这台设备的应用数据目录不支持符号链接：已用壳脚本代替 " +
                    substitutedLinks.size + " 个入口（" +
                    substitutedLinks.take(5).joinToString("、") + "）"
        }
        val linkRepair = RuntimeTreeAudit.repairUsrMergeLinks(paths.rootfs)
        if (linkRepair.repaired.isNotEmpty()) {
            payloadWarnings += "补回了 usrmerge 链接：" + linkRepair.repaired.joinToString("、") { "/$it" }
        }
        val problems = RuntimeTreeAudit.criticalProblems(paths.rootfs)
        if (problems.isNotEmpty()) {
            throw ProvisioningException(
                RuntimeTreeAudit.failure(paths.rootfs, problems, linkRepair),
                failureKind = FailureKind.TreeAuditFailed,
            )
        }

        // The guest's required configuration (`/etc/resolv.conf`, `/etc/hosts`, the two
        // directories) and the `/etc/group` repair, through the same idempotent function the
        // fast path uses: a launch that finds all of it already in place writes nothing, so
        // this step costs four existence probes on an update. See [ensureGuestConfig] for why
        // the write and the check must be one function.
        emit(subProgress = 0.4f)
        val configWarning = ensureGuestConfig()
        index++

        paths.prepareLibraryAliases()
        // A stamp that could not be written is shown where the user is already looking
        // (the boot screen's step detail) instead of failing a boot whose runtime is
        // complete. See [writeStamp].
        val stampWarning = writeStamp(revision)
        // Every warning this attempt produced, joined rather than picked: they are all true
        // statements about the same boot, and the ones that used to be silent (a prune that
        // could not delete, a payload state that could not be written, a durable directory
        // left stranded by an interrupted repair) are exactly the ones a user needs to be
        // able to read. One warning behaves exactly as before.
        val warning = listOfNotNull(
            recoveryWarning,
            payloadWarning(),
            configWarning,
            stampWarning,
        ).joinToString("\n").takeIf { it.isNotEmpty() }
        emit(detail = warning, subProgress = 0.9f)

        return ProvisionOutcome(
            reextracted = plan.map { it.name },
            migrated = migration && !rebuild && !rootfsMissing,
            rebuilt = rebuild,
            mode = installMode,
            totalSteps = totalSteps,
        )
    }

    /**
     * The boot where nothing needs re-extracting.
     *
     * **This is the fast path, and its fixed cost is the one this app always had**: the
     * revision comparison that got us here ([provision]'s first branch reads `.stamp`),
     * the idempotent repairs that used to ride the early return, and — only when the
     * stamp is not already current — one stamp write. It reads no payload digest, no
     * payload list, and walks no directory; the per-payload state is not touched at all
     * unless the stamp differed.
     *
     * It is also the *only* path that can repair three things [provision] did not touch —
     * the agent-dir copy of `rg`/`fd`, the guest's required configuration
     * (`/etc/resolv.conf`, `/etc/hosts`, the two directories) and the guest's `/etc/group` —
     * so all of them run here; see [ensureToolsVisible] and [ensureGuestConfig].
     * `prepareLibraryAliases` creates `paths.lib` through its own getter, exactly as the
     * early return always did; `paths.tmp` is likewise created by its getter wherever it is
     * used, so neither needs a step of its own here (and adding one would be a new syscall on
     * every cold start).
     *
     * ## Why the required configuration is here too (the P0 defect)
     *
     * [provision]'s slow path records each payload's state as soon as that payload is
     * extracted, and it writes the stamp only after `ensureGuestConfig()`. So if the
     * configuration write itself fails (the realistic case: the extraction just filled the
     * disk, and `writeText` answers `ENOSPC`), every payload is recorded, the stamp is not,
     * and the *next* launch finds `plan` empty and comes here. This function used to skip the
     * configuration entirely, so it wrote the stamp and reported a successful boot **with
     * `/etc/resolv.conf` missing forever** — inside the guest every name lookup then fails
     * while the app looks healthy. Calling the same idempotent function from both paths is
     * what closes that: the file is missing ⇒ it is written here; everything is in place ⇒
     * four existence probes and no write.
     *
     * The stamp is rewritten when it does not match, and that is not bookkeeping
     * pedantry: the revision also covers payloads that never enter this tree (the five
     * proroot `.so`, installed by Android's native-library extractor). When one of those
     * changes, no runtime payload did — the honest thing is to say so and to record the
     * new revision, not to re-extract 110 MiB because a number moved.
     *
     * **This path reports a step only when it has something to say.** It used to emit two
     * unconditionally — 「运行时已是最新，无需重解」 followed by the final one — so the boot
     * surface could say what had happened. But that surface is drawn only for
     * `Boot.Working` (`ChatScreen`), so a launch with nothing to unpack put a **full-screen
     * page on top of a chat page that was already usable**, held it for as long as the
     * handful of probes below take, and then took it away: the 「一闪而过的启动动画」 the user
     * asked to be rid of. The chat page is drawn from the first frame and a failure still
     * reaches `Boot.Failed` through the exception, so the only thing left that is worth a
     * screen here is one of the two repair warnings below.
     */
    private fun finishCurrent(revision: String, migration: Boolean, onStep: (Step) -> Unit): ProvisionOutcome {
        paths.prepareLibraryAliases()
        // The two tools live in *two* directories, and one of them is outside the
        // stamped tree ([PiPaths.agentBinDir]). A boot that does not re-extract is
        // therefore still the only thing that can repair a tool the agent-dir migration
        // moved out of the rootfs — see [ensureToolsVisible]. Cheap: two file-existence
        // probes.
        ensureToolsVisible()
        // A durable directory left stranded by an interrupted 「重建运行时」 is recovered on
        // every boot, from here as well as from [provision]: one `isDirectory` probe on an
        // ordinary launch (the directory is not there), and the boot that actually finds a
        // stash is one whose stamp `wipe()` deleted — i.e. a boot that came through
        // [provision] anyway. Keeping it in both places is what makes it hold for the
        // plan-is-empty and the stamp-matches shapes too, at a fixed cost of one stat.
        val recoveryWarning = recoverStrandedDurableDirs()
        // The guest's required configuration. Idempotent: when everything is in place this is
        // four existence probes and no write; when something is missing — including the case
        // a previous boot failed after recording every payload — it is repaired here. It also
        // carries the `/etc/group` repair, which therefore still runs on every boot.
        val configWarning = ensureGuestConfig()
        val stampWarning = if (isStampCurrent(revision)) null else writeStamp(revision)
        // A step *is* a full-screen page, so the only thing worth emitting here is a warning
        // the user has to see. The ordinary launch has none and therefore shows no surface at
        // all — which is the whole point of this branch's shape. Every warning this attempt
        // produced goes into the one label (`joinToString`), and the `firstOrNull()` on a
        // one-element list is what keeps "nothing to say ⇒ no step at all".
        val warnings = listOfNotNull(recoveryWarning, configWarning, stampWarning)
            .joinToString("\n")
            .takeIf { it.isNotEmpty() }
        listOfNotNull(warnings).firstOrNull()?.let { onStep(Step(it, 0, 1)) }
        return ProvisionOutcome(reextracted = emptyList(), migrated = migration, rebuilt = false)
    }

    // ------------------------------------------------------------------- steps

    /**
     * Create the three directories the volatile tree must have.
     *
     * This used to be a side effect of [wipe], which meant the paths below only existed
     * on a boot that had deleted the tree. `paths.tmp` is proot's `PROOT_TMP_DIR` and
     * `paths.lib` holds the `libtalloc.so.2` alias; both must exist before proot runs,
     * and a boot that re-extracts one payload is exactly the boot that changes what is
     * in them. Calling this on both provisioning paths is what keeps that true now that
     * most boots do not wipe anything.
     */
    private fun prepareVolatileDirs() {
        paths.runtime.mkdirs()
        paths.tmp.mkdirs()
        paths.lib.mkdirs()
    }

    /**
     * Clean up leftover `*-stage` directories inside `<files>/pi/runtime` from an interrupted
     * prior extraction, routing exclusively through [deleteTreeInsideVolatile].
     */
    private fun reclaimStaleStagingDirs() {
        if (!paths.runtime.isDirectory) return
        val stale = paths.runtime.listFiles { f -> f.isDirectory && f.name.endsWith("-stage") } ?: return
        for (dir in stale) {
            runCatching { deleteTreeInsideVolatile(dir, "清理上次中断残留的暂存目录 ${dir.name}") }
        }
    }

    /**
     * The explicit, whole-tree repair.
     *
     * **Reachable only from `ensureReady(rebuild = true)`** — see the class KDoc. This is
     * the old behaviour, kept because a genuinely broken tree has to be recoverable, and
     * it is honest about its cost: everything the user installed inside the guest goes
     * with it. It deletes nothing outside `paths.runtime`.
     *
     * ## The one way it could take user data, and what closes it
     *
     * Everything above holds for today's layout because all three durable directories live
     * *outside* `paths.runtime` ([DurableLayout]). The moment one of them moves **inside**
     * the rootfs — which is what removing the last proroot bind would require — this
     * method becomes a data-loss path.
     *
     * [DurablePreserve] closes it: the durable directories that are inside the rootfs are
     * **moved out** to `<files>/pi/.preserve` first, and moved back afterwards. For today's
     * layout that list is empty ([DurableLayout.durableInsideRootfs]), so this method does
     * exactly what it did before — one recursive delete, then the skeleton — and the
     * harness pins that emptiness.
     *
     * If the data cannot be moved out, this **refuses to delete** and the rebuild fails
     * loudly. That direction is deliberate: a failed repair is recoverable, a silent
     * delete is not.
     */
    /**
     * Uninstall the Ubuntu 24.04 volatile runtime tree (`<files>/pi/runtime`) to reclaim disk space
     * while strictly preserving durable user data (`~/.pi/agent` and `~/projects`) and refusing to
     * delete if any Chroot bind mount is still active. Switching back to Ubuntu later re-extracts
     * 100% offline from the APK payloads.
     */
    fun uninstallUbuntu() {
        wipe(recreateVolatileSkeleton = false)
    }

    private fun wipe(recreateVolatileSkeleton: Boolean = true) {
        // Safety guard for Chroot: NEVER delete `<files>/pi/runtime/rootfs` while any
        // live mountpoint (`/dev`, `/proc`, `/sys`, `/sdcard`) is attached underneath it.
        if (ChrootCommand.hasActiveMounts(paths)) {
            val cleaned = ChrootCommand.unmountAll(paths)
            if (!cleaned) {
                val active = ChrootCommand.activeMountsUnder(paths.rootfs).joinToString("、")
                throw ProvisioningException(
                    "拒绝清理运行时：rootfs 下仍有活跃的 chroot 挂载点（$active）。" +
                        "为防止误删挂载目录（如 /sdcard），已中止清理；请先退出终端或卸载后再试。",
                    failureKind = FailureKind.MountsActive,
                )
            }
        }
        // Only the volatile tree, never `paths.home`. [deleteTreeInsideVolatile] is the
        // structural half of that sentence: it refuses any target outside `paths.runtime`,
        // so a future edit that repoints this call fails loudly instead of deleting a
        // workspace.
        val preserve = File(paths.home, DurablePreserve.PRESERVE_DIR)
        val stash = try {
            DurablePreserve.moveOut(
                DurableLayout.durableInsideRootfs(DurableLayout.durableDirs(paths.home, paths.runtime), paths.rootfs),
                preserve,
            )
        } catch (refused: java.io.IOException) {
            throw ProvisioningException("拒绝清理运行时：${refused.message}", refused)
        }
        var deleted = false
        var stranded: List<File> = emptyList()
        try {
            val why = if (recreateVolatileSkeleton) "重建运行时（显式修复）" else "卸载 Ubuntu 运行时"
            deleteTreeInsideVolatile(paths.runtime, why)
            app.pi.bridge.BuiltinMediaStore.invalidate(app.pi.runtime.termux.GuestSystem.Ubuntu)
            deleted = true
        } finally {
            // Same order as before this object existed: the skeleton is recreated only
            // after a *successful* delete (and skipped on uninstall so no empty dirs linger).
            if (deleted && recreateVolatileSkeleton) prepareVolatileDirs()
            stranded = DurablePreserve.restore(stash)
            // Anything that could not be put back stays in `.preserve` — that copy is the
            // only place the data still exists, so it is not cleaned up in that case.
            // `delete()`, never `deleteRecursively()`: [DurablePreserve.restore] emptied it,
            // and this file's one recursive delete stays the one in
            // [deleteTreeInsideVolatile] (the harness pins that count).
            if (stranded.isEmpty()) runCatching { preserve.delete() }
        }
        // P1b: a rebuild/uninstall that could not put the user's directories back must not report
        // success. The data is intact in `.preserve`, and failing here is what keeps the
        // stamp unwritten — so the next boot takes the slow path and
        // [recoverStrandedDurableDirs] tries again, instead of a `stamp`-current device never
        // looking at that directory again.
        if (stranded.isNotEmpty()) {
            throw ProvisioningException(
                "清理运行时没能把耐久目录搬回原位：" + stranded.joinToString { it.path } +
                    "。数据仍完整保存在 ${preserve.path}（既没有删除、也没有覆盖任何内容）；" +
                    "本次操作按失败处理，下次启动会先尝试自动归位。",
            )
        }
    }

    /**
     * Recursively delete [target], but only if it is inside the volatile tree.
     *
     * Every recursive delete in this class goes through here. The check is
     * [VolatileTree.offending] — a pure function a bare-JVM harness pins — and it is the
     * reason "wipe() 之外一个节点都不许删" is a property of the code rather than a
     * comment: the only targets this class ever passes are the volatile root and scratch
     * directories it creates under it, and a target that is not under it throws instead
     * of being deleted.
     */
    private fun deleteTreeInsideVolatile(target: File, why: String) {
        val offenders = VolatileTree.offending(paths.runtime, listOf(target))
        if (offenders.isNotEmpty()) {
            throw ProvisioningException(
                "拒绝删除易失树之外的路径：${offenders.joinToString { it.path }}（$why）。" +
                    "易失树是 ${paths.runtime.path}；耐久目录（工作区、agentDir、persist）" +
                    "永远不在它下面，也永远不在这里被删。",
            )
        }
        // A symlink is refused outright, because `deleteRecursively` follows one while it
        // walks: a link where a directory is expected would delete the *target's* contents,
        // which is the one way a lexical containment check cannot see the escape. Nothing
        // in this app ever replaces one of these directories with a link, so this can only
        // fire on a state somebody else created — and then refusing is the right answer.
        if (runCatching { java.nio.file.Files.isSymbolicLink(target.toPath()) }.getOrDefault(false)) {
            throw ProvisioningException(
                "拒绝删除符号链接指向的目录：${target.path}（$why）：递归删除会跟随链接，" +
                    "删掉链接目标里的内容。",
            )
        }
        // Strict no-follow post-order walk: unlike `File.deleteRecursively()`, `Files.walkFileTree`
        // (with default empty FileVisitOption) NEVER follows nested symlinks — a symlink inside
        // rootfs pointing to `/sdcard` or `persist` is unlinked directly without touching its target.
        if (target.exists()) {
            deleteTreeNoFollow(target.toPath())
        }
        // P1a: a recursive delete that could not finish must never be reported as a rebuild.
        // The call above returns `false` for a tree it could not take apart (a directory whose
        // parent is not writable, a mode the filesystem refuses) and that result used to be
        // dropped, so 「重建运行时」 said success, the extraction that followed failed on the very
        // node the delete was supposed to remove, and the failure card came back with the same
        // text on every tap — a button that could not do anything. Naming what is left is the
        // actionable half: which path, and why it is usually there (guest-side `chmod`).
        if (target.exists()) {
            val left = runCatching {
                target.walkTopDown().take(5).joinToString("、") { it.path }
            }.getOrNull().orEmpty()
            throw ProvisioningException(
                "没能删净 ${target.path}（$why）：还有节点删不掉" +
                    (if (left.isNotEmpty()) "，例如 $left" else "") +
                    "。常见原因是这些节点的父目录不可写（guest 里 chmod 过）或文件系统拒绝删除。" +
                    "运行时没有被重建，本次按失败处理，不会假装成功。",
            )
        }
    }

    /** Delete a directory tree bottom-up without ever following nested symlinks. */
    private fun deleteTreeNoFollow(root: java.nio.file.Path) {
        runCatching {
            java.nio.file.Files.walkFileTree(
                root,
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes,
                    ): java.nio.file.FileVisitResult {
                        runCatching { java.nio.file.Files.deleteIfExists(file) }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: java.nio.file.Path,
                        exc: java.io.IOException?,
                    ): java.nio.file.FileVisitResult {
                        runCatching { java.nio.file.Files.deleteIfExists(file) }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: java.nio.file.Path,
                        exc: java.io.IOException?,
                    ): java.nio.file.FileVisitResult {
                        runCatching { java.nio.file.Files.deleteIfExists(dir) }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }

    // ------------------------------------------------------------ payload state

    /**
     * One payload's extraction, by name.
     *
     * The `when` is exhaustive on purpose and throws on an unknown name: the payload set
     * and the extraction code have to agree, and a seventh payload added to [PAYLOADS]
     * without an arm here is a build-time list that silently does nothing on device.
     */
    /**
     * 解压中的细粒度进度：`(已解条目数)`→ 屏上的步骤文字。只在 [provision] 的解压循环里设置。
     *
     * 为什么要有：ubuntu 的解压在手机上要几十秒，而进度条是按 payload 分段的（`StepBar`），
     * 整段时间纹丝不动，读起来就是卡死。分母取 payload 清单（`<name>.list`）的行数——它列的
     * 正好是这个 payload 拥有的全部文件、软链和目录，与 tar 的条目数同量级，不需要为此多读一遍
     * 压缩包。节流到每 ~150ms 一次，不把主线程刷爆。
     */
    private var entryProgress: ((Int) -> Unit)? = null

    private fun progressFor(
        label: String,
        index: Int,
        total: Int,
        entries: Int?,
        mode: InstallMode,
        phaseKey: String,
        onStep: (Step) -> Unit,
    ): ((Int) -> Unit)? {
        if (entries == null || entries <= 0) return null
        var last = 0L
        return { seen ->
            val now = System.nanoTime()
            if (now - last >= 100_000_000L) {
                last = now
                val clamped = seen.coerceIn(0, entries)
                val sub = (clamped.toFloat() / entries.toFloat()).coerceIn(0f, 0.99f)
                onStep(
                    Step(
                        label = label,
                        index = index,
                        total = total,
                        detail = tr(
                            "已处理 %,d / %,d 项".format(clamped, entries),
                            "%,d / %,d items".format(clamped, entries),
                        ),
                        subProgress = sub,
                        mode = mode,
                        phaseKey = phaseKey,
                    ),
                )
            }
        }
    }

    private fun extractPayloadOver(payload: Payload) {
        when (payload.name) {
            UBUNTU_BASE -> extractAsset(UBUNTU_BASE, paths.rootfs)
            NODE_ARCHIVE -> extractNode()
            RIPGREP_ARCHIVE -> installTool(RIPGREP_ARCHIVE, "rg")
            FD_ARCHIVE -> installTool(FD_ARCHIVE, "fd")
            GIT_ARCHIVE -> installGit()
            ENGINE_ARCHIVE -> extractEngine()
            else -> throw ProvisioningException("unknown payload ${payload.name}")
        }
    }

    /** The screen's name for each payload's work; only planned payloads get one. */
    private fun stepLabel(payload: Payload): String = when (payload.name) {
        UBUNTU_BASE -> tr("解压 Ubuntu 基础环境", "Unpacking Ubuntu base")
        NODE_ARCHIVE -> tr("解压 Node.js 运行时", "Unpacking Node.js runtime")
        RIPGREP_ARCHIVE -> tr("安装 ripgrep 搜索工具", "Installing ripgrep")
        FD_ARCHIVE -> tr("安装 fd 文件查找工具", "Installing fd")
        GIT_ARCHIVE -> tr("安装 Git 版本控制", "Installing Git")
        ENGINE_ARCHIVE -> tr("部署官方 Pi SDK 引擎", "Deploying Pi SDK engine")
        else -> tr("解压 ${payload.name}", "Unpacking ${payload.name}")
    }

    private fun payloadPhaseKey(payload: Payload): String = when (payload.name) {
        UBUNTU_BASE -> "ubuntu"
        NODE_ARCHIVE -> "node"
        RIPGREP_ARCHIVE -> "rg"
        FD_ARCHIVE -> "fd"
        GIT_ARCHIVE -> "git"
        ENGINE_ARCHIVE -> "engine"
        else -> "runtime"
    }

    /** `<name>.tgz` -> `<name>`, the spelling of the payload-state files in `assets/`. */
    private fun payloadMetaName(payload: Payload): String = payload.name.removeSuffix(PAYLOAD_SUFFIX)

    private fun digestFile(payload: Payload): File =
        File(paths.payloadStateDir(), "${payloadMetaName(payload)}.digest")

    private fun listFile(payload: Payload): File =
        File(paths.payloadStateDir(), "${payloadMetaName(payload)}.list")

    /**
     * The digest of this payload's bytes as this APK carries it, from
     * `assets/runtime-payloads/<name>.digest` (written by `tools/fetch-runtime.mjs`).
     *
     * Null means "this APK does not say" — an asset that is missing, empty or not a
     * 16-hex digest. Null is deliberately *not* an error: the payload is then treated as
     * changed and extracted over the tree, which is always safe (it deletes nothing).
     * That is also what a bare `assembleRelease` without the assembler produces, and
     * there the payload audit fails first, exactly as before.
     */
    private fun packagedDigest(payload: Payload): String? =
        readAssetText("$PAYLOAD_META_DIR/${payloadMetaName(payload)}.digest")
            ?.takeIf { it.length == DIGEST_LENGTH && it.all { ch -> ch.isDigit() || ch in 'a'..'f' } }

    /**
     * The paths this payload owns in this APK, from
     * `assets/runtime-payloads/<name>.list`: relative to `paths.runtime`, sorted, one per
     * line, no leading `./`.
     *
     * Null means "this APK does not say", and the two callers treat that differently and
     * conservatively:
     *
     *  - [prunePayload] deletes **nothing** — with no new list there is no way to tell a
     *    stale file from a file the user made;
     *  - [recordPayloadState] writes no list, so the next attempt prunes nothing either.
     *
     * Both are the safe side of "never delete something outside the lists".
     */
    private fun packagedList(payload: Payload): List<String>? =
        readAssetText("$PAYLOAD_META_DIR/${payloadMetaName(payload)}.list")
            ?.let { PayloadPrune.parseList(it) }

    private fun readAssetText(name: String): String? = runCatching {
        assets.open(name, AssetManager.ACCESS_BUFFER).use { it.readBytes().decodeToString() }
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun readStateDigest(payload: Payload): String? = digestFile(payload)
        .takeIf { it.isFile }
        ?.let { runCatching { it.readText().trim() }.getOrNull() }
        ?.takeIf { it.isNotEmpty() }

    private fun readStateList(payload: Payload): List<String>? = listFile(payload)
        .takeIf { it.isFile }
        ?.let { runCatching { PayloadPrune.parseList(it.readText()) }.getOrNull() }

    /**
     * Delete exactly the paths the previous version of this payload owned and this one
     * does not. Nothing else, ever.
     *
     * Every step of the reasoning is in [PayloadPrune]: the delete set is
     * `old ∩ present − new`, so a file in neither list (the user's own) cannot be in it,
     * a path in both is kept, and only an old-only path is removed. The `present` set is
     * built here, with a check that does **not** follow symlinks, because a dangling
     * `/usr/local/bin/<tool>` is exactly the kind of stale entry this has to clean up and
     * `File.exists()` reports it as absent.
     *
     * `File.delete()`, never `deleteRecursively()`: the lists contain no directories
     * (the build emits files and symlinks only), so a delete can never take a subtree
     * with it. A no-op for any payload with no recorded state — which is why the
     * migration to this format deletes nothing at all.
     *
     * ## The second gate: the path has to *still* be inside the tree
     *
     * A list entry is a legal relative path, but that says nothing about where it points
     * *now*. The tree is writable by the guest (as the app's uid), so any parent directory
     * on the way to an entry can have been replaced with a symlink since the payload was
     * extracted — and `File(runtime, "rootfs/a/b").delete()` would then delete through it,
     * up to `<files>/pi/.pi/agent/b` if that is where the link points. So every victim's
     * **canonical** path (symlinks resolved) is checked with [PayloadPrune.within] before
     * anything is deleted, and a path that now resolves outside the volatile tree is
     * refused. This is the same rule [TarExtractor.resolveSafely] enforces in the other
     * direction (nothing may be *written* outside the destination).
     *
     * ## What happens when a delete fails
     *
     * Every way this can fail now lands in [payloadWarnings] instead of being dropped on the
     * floor: a victim whose canonical path cannot be resolved, one that now resolves outside
     * the volatile tree (the gate above), and a `delete()` that returns false while the node
     * is demonstrably still there. Recording the payload's new state right afterwards means
     * the next boot will not re-extract it and therefore will not retry the delete — so if
     * this were silent, the stale file would be invisible forever.
     *
     * @param newList this APK's list for the payload, already read and parsed by the caller.
     */
    private fun prunePayload(payload: Payload, newList: List<String>?) {
        val old = readStateList(payload) ?: return
        val new = newList ?: return
        // An empty *present* list means this APK listed the payload as owning nothing.
        // There is no such payload in [PAYLOADS]; treating it as "prune everything the
        // old list owned" would turn a build-side mistake into deleted files, so an
        // empty list is read as "cannot tell" and nothing is pruned.
        if (new.isEmpty()) return
        // `present` is built from the **old list**, so only a path the payload used to own can
        // ever be a victim; the probe does not follow symlinks, so a dangling link counts as
        // present. It deliberately includes **directories**: they are in the lists now, and
        // `it in present` is the step that would otherwise filter them all out and turn
        // "directory ownership" back into a comment (`PayloadPrune.victims`' KDoc).
        // `isSafePath` is asked **first**, before the filesystem is: an entry the list format
        // forbids (`..`, an absolute path) is rejected by [PayloadPrune.victims] further down,
        // so it can never be a victim — but this probe would still have joined it onto
        // `paths.runtime` and `stat`ed outside the volatile tree (`File(runtime, "../../x")`
        // really does resolve out of it). The victim set is unchanged, because the delete loop
        // refuses exactly those entries anyway.
        val present = old.asSequence()
            .filter { PayloadPrune.isSafePath(it) }
            .filterTo(HashSet()) { relative -> existsWithoutFollowing(File(paths.runtime, relative)) }
        val root = runCatching { paths.runtime.canonicalPath }.getOrNull() ?: return
        PayloadPrune.victims(old, new, present).forEach { relative ->
            val target = File(paths.runtime, relative)
            // Canonicalize only the parent directory, keeping the leaf literal:
            // deleting a symlink removes the link itself, never its target, whereas
            // `target.canonicalPath` dereferences guest-absolute symlinks (like `/usr/local/bin/foo -> /opt/...`)
            // outside `paths.runtime` and would falsely refuse to prune them.
            val parent = target.parentFile ?: run {
                payloadWarnings += "$relative（缺少父目录，未删除）"
                return@forEach
            }
            val canonicalParent = runCatching { parent.canonicalPath }.getOrNull() ?: run {
                payloadWarnings += "$relative（父目录规范路径读不出来，未删除）"
                return@forEach
            }
            val canonicalLeaf = "$canonicalParent${File.separator}${target.name}"
            if (!PayloadPrune.within(root, canonicalLeaf)) {
                payloadWarnings += "$relative（已指向易失树之外，按规则拒绝删除）"
                return@forEach
            }
            // Single node, never `deleteRecursively()`: a directory that still holds anything
            // the lists do not own (the user's `npm -g`, apt, a hand-made file) simply refuses
            // to be deleted, and that refusal is the safety rule — not a failure. Catching it
            // here is what keeps it from being reported as one.
            val deleted = runCatching { target.delete() }.getOrDefault(false)
            if (deleted || !existsWithoutFollowing(target)) return@forEach
            if (isKeptNonEmptyDirectory(target)) {
                keptDirectories += relative
                return@forEach
            }
            payloadWarnings += "$relative（删除失败）"
        }
    }

    /**
     * True when [target] is a directory that `File.delete()` refused because it is **not
     * empty** — i.e. the case the whole rule is built around: it is kept, on purpose, because
     * something in it is not the payload's to delete.
     *
     * A symlink is excluded explicitly: `isDirectory` follows it, and a link whose *target* is
     * a directory must not be mistaken for a directory that was left alone (deleting a link
     * removes the link, never its target, so a failure there is a real failure).
     */
    private fun isKeptNonEmptyDirectory(target: File): Boolean =
        !runCatching { java.nio.file.Files.isSymbolicLink(target.toPath()) }.getOrDefault(false) &&
            target.isDirectory

    /**
     * Say out loud which directories this attempt kept because they were not empty.
     *
     * Kept out of `payloadWarnings` on purpose: this is the designed outcome, not a failure, and
     * sending it through the boot page would put a full-screen warning on a *successful* upgrade
     * every time the user has ever dropped a file into a directory the payload stopped
     * shipping. It is still not silent — one `logcat` line, capped, with the count and the
     * paths — which is this repository's established channel for "a device with no UI access
     * still has a log" (`PiEngineHost.lastBridgeError` reasons the same way).
     */
    private fun reportKeptDirectories() {
        if (keptDirectories.isEmpty()) return
        val shown = keptDirectories.take(KEPT_DIRECTORY_LOG_LIMIT).joinToString("、")
        Log.i(
            TAG,
            "本次升级保留了 ${keptDirectories.size} 个非空目录（里面有清单之外的条目，按规则不删）：$shown" +
                (if (keptDirectories.size > KEPT_DIRECTORY_LOG_LIMIT) "…" else ""),
        )
    }

    /** Existence without following a symlink, so a dangling link still counts as present. */
    private fun existsWithoutFollowing(file: File): Boolean =
        file.exists() || runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /**
     * Record what this payload now is and what it owns, so the next attempt can tell
     * "unchanged" from "changed" and can prune the right set.
     *
     * Written through [writeStampAtomically] for the reason the stamp is: both files are
     * read back and compared, and a process killed mid-write would otherwise leave a
     * short digest that reads as "changed" and re-extracts a payload that was fine — or a
     * short list that makes the *next* prune miss entries. Written **after** the payload
     * is fully extracted: a digest written before the bytes would claim a tree that is
     * not there.
     *
     * @param digest this APK's digest for the payload, already read by the caller (null =
     *        this APK does not say; then no state is written and the next attempt reads it
     *        as changed, which is the safe direction).
     * @param list the packaged list, already read and parsed.
     * @return null when both files now hold what they should, otherwise one entry for
     *   [payloadWarnings]. The two failures are not the same size and the sentence says so:
     *   a **digest** that did not land means the payload is re-extracted on the next boot
     *   (safe, and self-healing — the digest is what says "this payload is done"); a **list**
     *   that did not land leaves the previous list in place, so the next prune compares
     *   against a stale but still payload-owned set (safe by the same arithmetic, and the
     *   reason it is only a warning rather than a failure).
     */
    private fun recordPayloadState(payload: Payload, digest: String?, list: List<String>?): String? {
        if (digest == null) return null
        val dir = paths.payloadStateDir().also { it.mkdirs() }
        val name = payloadMetaName(payload)
        // Write `.list` BEFORE `.digest`: `.digest` is the commit marker that says "this payload
        // is done". Writing `.list` first guarantees a crash between the two triggers a safe
        // re-extract on next launch rather than leaving a stale `.list` paired with a current digest.
        val listWritten = list?.let {
            writeStampAtomically(File(dir, "$name.list"), PayloadPrune.encodeList(it))
        } ?: true
        val digestWritten = writeStampAtomically(File(dir, "$name.digest"), digest + "\n")
        if (digestWritten && listWritten) return null
        return "$name（" +
            buildList {
                if (!digestWritten) add("digest 没写成，下次启动会重新解包这个载荷")
                if (!listWritten) add("list 没写成，下次 prune 只能用旧清单")
            }.joinToString("；") +
            "）"
    }

    private fun extractAsset(assetName: String, into: File) {
        val archive = "runtime/$assetName"
        // `AssetManager.open` throws a bare-path `FileNotFoundException` when the
        // asset is not in the APK — but an unpack that dies half way (disk full, a
        // truncated archive, a rejected symlink) can carry a bare path in its
        // message too, and the old single catch turned both into
        // "failed to unpack ubuntu-base.tgz: runtime/ubuntu-base.tgz". That
        // ambiguity is indistinguishable from a device failure and cost a round
        // trip; [openPayload] now names the access layer that failed and the
        // pre-flight audit is appended here, so even a half-way failure arrives
        // with the contents of the package attached.
        val stream = openPayload(archive)
        try {
            stream.use { input ->
                // Same two-tier creation as `guestSymlink`: HarmonyOS's `java.nio` symlink
                // support is incomplete while the syscall works, and the extractor's
                // copy fallback is the expensive last resort, not the first answer.
                var seen = 0
                val result = TarExtractor(
                    into,
                    onEntry = entryProgress?.let { report -> { _: String -> report(++seen) } },
                    symlink = { link, target -> createLink(link.toFile(), target.toString())?.let { message ->
                        throw IOException(message)
                    } },
                ).extractGzip(input)
                // The fallback in `TarExtractor` is what makes a device that refuses
                // `symlink(2)` still boot (links become copies). It is not silent: the
                // user sees one line on the boot screen, because it costs disk and it is
                // the answer to "why is my runtime bigger here".
                if (result.degraded > 0L) {
                    payloadWarnings +=
                        "$assetName：这台设备的应用数据目录不支持符号链接，" +
                            "已用复制代替 ${result.degraded} 条（运行时可用，代价是磁盘）"
                }
            }
        } catch (e: IOException) {
            throw unpackFailure(assetName, e)
        } catch (e: IllegalStateException) {
            // [TarExtractor] reports the *entry* shapes it cannot finish as
            // `IllegalStateException` — "truncated tar entry at …" and "truncated tar
            // metadata" — which is the common half of the failures this method exists to
            // explain (a half-written archive, a block-boundary cut). They used to bypass
            // this wrap and reach the boot card as a bare `truncated tar entry at …`, with
            // no asset name and none of the payload audit that is attached below.
            throw unpackFailure(assetName, e)
        }
    }

    /** One unpack failure's message, in the one spelling both catch clauses use. */
    private fun unpackFailure(assetName: String, e: Exception): ProvisioningException {
        val msg = e.message.orEmpty()
        val kind = if (msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true) ||
            msg.contains("not enough space", ignoreCase = true)
        ) {
            FailureKind.InsufficientStorage
        } else {
            FailureKind.ExtractionFailed
        }
        return ProvisioningException(
            message = "failed to unpack $assetName: ${e.message}${payloadReportBlock()}",
            cause = e,
            failureKind = kind,
        )
    }

    /**
     * Open a payload archive from the APK, and if that fails, say what the APK
     * actually contains and which access layer failed.
     *
     * A device reported `failed to unpack ubuntu-base.tgz: runtime/ubuntu-base.tgz`
     * — this class's own message, naming the asset it could not open — on an APK
     * that is 127,195,427 bytes, while the payload archives alone account for
     * ~115 MB of it, so the payload was demonstrably in the package. Two things were
     * wrong with the old code as a diagnostic: it used one access mode, and when that
     * mode failed it said nothing about the state of the APK, so a missing asset, a
     * differently-placed asset and a broken install were indistinguishable.
     *
     * There was in fact a third thing wrong, and it was the cause: the asset was
     * there under a *different name*, because AAPT2 gunzips and renames any asset
     * whose name ends in `.gz`. That is why this method lists the directory it was
     * told to read — the listing is what named the real problem. See
     * [PAYLOAD_SUFFIX].
     *
     * Three layers now, tried in order, each failure recorded separately:
     *
     *  1. `open(ACCESS_STREAMING)` — the normal path; inflates the entry itself.
     *  2. `open(ACCESS_BUFFER)` — some install paths have been observed to serve
     *     one mode and not the other.
     *  3. `openFd()` + `AssetFileDescriptor.createInputStream()` — the classic way
     *     to read an asset, and for a *stored* entry it is a plain file read with
     *     no inflate step. It only works on stored entries (a compressed one
     *     throws "can not be opened as a file descriptor; it is probably
     *     compressed"), which is exactly what `noCompress += "gz"`
     *     in app/build.gradle.kts now guarantees for these suffixes: layer 3 and
     *     that build setting are one fix, not two.
     *
     * If all three fail, the message names each layer's failure (exception class
     * and message, so `FileNotFoundException` and a truncated-entry `IOException`
     * are not the same text) and lists `assets/runtime/` and the asset root as the
     * APK actually serves them.
     */
    private fun openPayload(archive: String): InputStream {
        val failures = mutableListOf<String>()
        var last: IOException? = null

        try {
            return assets.open(archive, AssetManager.ACCESS_STREAMING)
        } catch (e: IOException) {
            last = e
            failures += "1 open(ACCESS_STREAMING) failed: ${describe(e)}"
        }

        try {
            return assets.open(archive, AssetManager.ACCESS_BUFFER)
        } catch (e: IOException) {
            last = e
            failures += "2 open(ACCESS_BUFFER) failed: ${describe(e)}"
        }

        try {
            val fd = assets.openFd(archive)
            // `createInputStream()` hands back a stream over the descriptor. The
            // wrapper closes the AssetFileDescriptor as well as the stream, and
            // makes closing twice (or close-after-close) harmless: a leaked
            // descriptor would be one more way to make a *later* payload fail.
            return object : FilterInputStream(fd.createInputStream()) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                    } finally {
                        runCatching { fd.close() }
                    }
                }
            }
        } catch (e: IOException) {
            last = e
            failures += "3 openFd() failed: ${describe(e)}"
        }

        throw ProvisioningException(
            buildString {
                append("packaged asset unreadable: $archive could not be opened from this APK.\n")
                failures.forEach { append("  ").append(it).append("\n") }
                append("assets/runtime/ contains: ").append(listAssets("runtime")).append("\n")
                append("assets/ root contains: ").append(listAssets("")).append("\n")
                append(payloadReportBlock())
                append(PAYLOAD_HINT)
            },
            last,
            FailureKind.CorruptPayload,
        )
    }

    // ------------------------------------------------------------- payload audit

    /**
     * Confirm, before anything is unpacked, that each payload archive is present
     * in the APK *and readable*, and record its size.
     *
     * This is the screen-visible half of the fix for the device report above.
     * Waiting for the unpack to fail tells the user almost nothing: the wipe has
     * already run, and only one asset is named. Auditing all five first turns the
     * next device attempt into a list of what the APK actually contains — file
     * names and sizes, in the step label, and again in any later failure message
     * through [payloadReportBlock].
     *
     * The audit runs before [wipe] on purpose: a package that cannot be read must
     * not destroy a runtime that already works.
     *
     * A missing or unreadable *required* payload throws here (the unpack would fail
     * on it a moment later, after the wipe). `pi-engine.tgz` is reported but not
     * required, mirroring [extractEngine], which treats a package without the
     * engine as provisionable and leaves installing it for later.
     */
    private fun auditPayloads(): List<PayloadInfo> {
        val audited = PAYLOADS.map { inspectPayload(it) }
        payloadReport = audited.joinToString("\n") { it.line() }

        val missing = audited.filter { it.required && !it.ok }
        if (missing.isNotEmpty()) {
            throw ProvisioningException(
                buildString {
                    append("bundled runtime payload unusable: ")
                    append(missing.joinToString(", ") { it.asset })
                    append("\n")
                    append(payloadReport).append("\n")
                    missing.forEach { info ->
                        append("\nreading ").append(info.asset).append(" failed:\n")
                        append(info.error ?: "(no detail)").append("\n")
                    }
                    append("\nassets/runtime/ contains: ").append(listAssets("runtime"))
                    append("\nassets/ root contains: ").append(listAssets(""))
                    append("\n").append(PAYLOAD_HINT)
                },
            )
        }
        return audited
    }

    private fun inspectPayload(payload: Payload): PayloadInfo {
        val asset = "runtime/${payload.name}"
        return try {
            val (bytes, via) = payloadSize(asset)
            PayloadInfo(asset, payload.required, bytes, via, null)
        } catch (e: IOException) {
            PayloadInfo(asset, payload.required, 0L, null, describe(e))
        }
    }

    /**
     * The same six payloads [auditPayloads] checks, measured, **without throwing**
     * and without touching `payloadReport`.
     *
     * The diagnostic report needs this as a fact, not as a gate: the audit's job is
     * to refuse to start when a required payload is unreadable (and to write the
     * failure into `payloadReport` for a later unpack error to carry), while the
     * report's job is to say what is there even when the answer is "not everything".
     * The two share [inspectPayload] and [PAYLOADS] so a seventh payload cannot be
     * added to one and forgotten by the other.
     *
     * Blocking IO: `AssetManager.openFd` or a full stream count per payload. Callers
     * run it off the main thread.
     */
    internal fun payloadInventory(): List<PayloadInfo> = PAYLOADS.map { payload ->
        runCatching { inspectPayload(payload) }.getOrElse { error ->
            PayloadInfo("runtime/${payload.name}", payload.required, 0L, null, describe(error))
        }
    }

    /**
     * Size of one payload in bytes, plus which access path produced the number.
     *
     * `AssetManager.openFd` is tried first: for a *stored* (uncompressed) ZIP
     * entry the length comes straight out of the APK directory without moving a
     * byte, and the `androidResources { noCompress += ... }` block in
     * app/build.gradle.kts is what stores these suffixes. On an APK where AAPT2
     * deflated them, `openFd` throws its "probably compressed"
     * `FileNotFoundException` and the length is counted off the stream instead —
     * through [openPayload], the same chain the unpacker uses, so an unreadable
     * payload is reported with the same per-layer detail and the same directory
     * listings.
     */
    private fun payloadSize(asset: String): Pair<Long, String> {
        val viaFd = runCatching { assets.openFd(asset).use { it.length } }.getOrNull()
        if (viaFd != null && viaFd > 0L) return viaFd to "openFd"
        val counted = openPayload(asset).use { countBytes(it) }
        return counted to "stream"
    }

    private fun countBytes(stream: InputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) return total
            total += read.toLong()
        }
    }

    /** One line per payload for the step label and for [payloadReport]. */
    private fun PayloadInfo.line(): String = buildString {
        append(asset).append("  ")
        if (ok) {
            append(formatBytes(bytes))
            if (via != null) append(" via ").append(via)
        } else {
            append("UNREADABLE")
            if (error != null) append(" (").append(error.lineSequence().first()).append(")")
        }
        if (!required) append(" [optional]")
    }

    /** Compact, readable summary for the boot screen caption (full per-file report stays in [payloadReport]). */
    private fun auditSummaryDetail(audited: List<PayloadInfo>): String {
        val okPayloads = audited.filter { it.ok }
        val totalBytes = okPayloads.sumOf { it.bytes }
        return tr(
            "${okPayloads.size} 个运行组件 · 共 ${formatBytes(totalBytes)}",
            "${okPayloads.size} runtime packages · ${formatBytes(totalBytes)} total",
        )
    }

    /**
     * The audit, for a failure that happens *after* it — an unpack that dies
     * half way, or an `open()` that fails during extraction rather than during the
     * audit. Empty when no audit ran in this provisioning attempt.
     */
    private fun payloadReportBlock(): String =
        if (payloadReport.isBlank()) "" else "\npayload audit:\n$payloadReport\n"

    private fun listAssets(dir: String): String =
        runCatching { assets.list(dir)?.sorted()?.joinToString(", ") }
            .getOrNull()
            ?.ifBlank { "(empty)" }
            ?: "(unlistable)"

    private fun describe(e: Throwable): String =
        "${e::class.java.simpleName}: ${e.message ?: "(no message)"}"

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> {
            val tenths = (bytes / 1048576.0 * 10).roundToInt()
            "${tenths / 10}.${tenths % 10} MiB"
        }
        bytes >= 1024L -> "${bytes / 1024L} KiB"
        else -> "$bytes B"
    }

    /**
     * Node ships as `.tar.xz` upstream and Java cannot decode xz, so
     * `tools/fetch-runtime.mjs` re-packs it as gzip at build time. The archive
     * contains a single top-level `node-vX-linux-arm64/` directory, and the guest
     * expects it at `/opt/node`.
     *
     * ## Why this merges instead of replacing
     *
     * It used to `deleteRecursively()` `<rootfs>/opt/node` and move the new tree into
     * place. That directory is where `npm -g` installs its packages, so a Node bump —
     * which has nothing to do with what the user installed — deleted every globally
     * installed package. Now the new tree is **merged over** the old one: same-named
     * files are overwritten, files that only the user has are left alone, and the stale
     * ones the payload used to ship are removed afterwards by [prunePayload] (from the
     * old `node.list`), which is the only code allowed to delete anything here.
     *
     * [mergeTreeOver] copies rather than renames, so the executable bit has to be
     * re-applied from the source: `File.copyTo` does not carry POSIX permissions, and a
     * `/opt/node/bin/node` without `+x` is a guest whose `node` does not run.
     */
    private fun extractNode() {
        val staging = File(paths.runtime, "node-stage")
        // Scratch, under the volatile tree, created by this method; see
        // [deleteTreeInsideVolatile] for the check that keeps that true.
        deleteTreeInsideVolatile(staging, "node 暂存目录")
        val notMerged = try {
            extractAsset(NODE_ARCHIVE, staging)
            val top = staging.listFiles()?.firstOrNull { it.isDirectory }
                ?: throw ProvisioningException("node archive had no top-level directory")
            val target = File(paths.rootfs, "opt/node")
            target.parentFile?.mkdirs()
            val renamed = !existsWithoutFollowing(target) && top.renameTo(target)
            if (renamed) emptyList() else mergeTreeOver(top, target)
        } finally {
            runCatching { deleteTreeInsideVolatile(staging, "node 暂存目录") }
        }
        // 失败 ⇒ 不许记账。 `mergeTreeOver` used to swallow a copy or symlink it could not
        // perform (`runCatching { … }` with no result check), and `provision` then recorded
        // node's digest right afterwards — so the tree kept whatever the blocked node was, the
        // payload was never planned again, and nothing on screen ever said so. Throwing here
        // means the digest is *not* written, so the next boot re-extracts node and tries again
        // (and prune gets another chance at the node that is in the way).
        if (notMerged.isNotEmpty()) {
            throw ProvisioningException(
                "node 载荷有 ${notMerged.size} 个文件没能覆盖写入（例如 " +
                    notMerged.take(3).joinToString("、") +
                    "）。这些路径上多半有删不掉的节点（非空目录、只读父目录）。" +
                    "本次没有记录 node 的载荷状态，所以下次启动会重试，" +
                    "而不是把半份树当成最新。",
            )
        }
        // Expose it on PATH the way the guest expects.
        guestSymlink("/usr/local/bin/node", "/opt/node/bin/node")
        guestSymlink("/usr/local/bin/npm", "/opt/node/bin/npm")
        guestSymlink("/usr/local/bin/npx", "/opt/node/bin/npx")
    }

    /**
     * Merge the tree at [from] into [to]: same-named files are overwritten, missing ones
     * are added, and **nothing under [to] is deleted**.
     *
     * The "nothing is deleted" half is the point. Callers are payload extractions whose
     * destination is a directory the guest also writes to (`/opt/node` is the clearest
     * case: `npm -g`), and the old code's `deleteRecursively()` there is what an update
     * used to cost the user. Removal of payload-owned stale files is [prunePayload]'s
     * job, driven by the payload's own list.
     *
     * Symlinks are recreated as symlinks (a dereferenced `npm -> ../lib/...` copy is a
     * different, larger tree), and the executable bit is re-applied because
     * `File.copyTo` does not carry permissions.
     *
     * ## Why failures are returned rather than swallowed
     *
     * Every operation here can fail for a reason that is not the archive's fault: a
     * **non-empty directory** where the payload wants a file (`copyTo` answers
     * `FileAlreadyExistsException`/`EISDIR`), a directory whose parent cannot be created, a
     * directory listing that cannot be read, a symlink that cannot be recreated because
     * something undeletable is in the way. The caller is the node payload, whose destination
     * (`/opt/node`) is the one the guest itself writes into — so those shapes are reachable
     * with `npm -g` and a stray `mkdir`. Swallowing them and then recording the payload's
     * digest is the one combination that hides a broken tree permanently: no exception, no
     * retry, no page. So each failure is collected and named, and `extractNode` turns a
     * non-empty list into a `ProvisioningException` **before** the payload state is written.
     *
     * The `setExecutable` result is deliberately *not* part of the verdict: it returns false
     * on a filesystem that refuses `chmod` without throwing, and aborting the whole payload
     * for that would re-extract Node (57 MiB compressed, a few hundred MB written) on every
     * boot forever. The copy having succeeded is the criterion; the exec bit is best effort,
     * exactly as before.
     *
     * @return the source paths that could not be merged into [to]; empty when the whole tree
     *   was merged.
     */
    private fun mergeTreeOver(from: File, to: File): List<String> {
        val failed = mutableListOf<String>()
        val stack = ArrayDeque<Pair<File, File>>()
        stack.addLast(from to to)
        while (stack.isNotEmpty()) {
            val (source, destination) = stack.removeLast()
            destination.mkdirs()
            // `listFiles()` answers null for an unreadable directory, and `continue` used to
            // read that as "this subtree is empty" — an unreadable directory is not an empty
            // one, so it is named instead.
            val children = source.listFiles()
            if (children == null) {
                failed += source.path
                continue
            }
            for (child in children) {
                val target = File(destination, child.name)
                val path = child.toPath()
                if (java.nio.file.Files.isSymbolicLink(path)) {
                    val link = runCatching { java.nio.file.Files.readSymbolicLink(path) }.getOrNull()
                    if (link == null) {
                        failed += child.path
                        continue
                    }
                    val linked = runCatching {
                        if (java.nio.file.Files.isSymbolicLink(target.toPath()) || target.exists()) {
                            // A non-empty directory here is NOT deleteRecursively'd: whatever is
                            // inside it is the user's, and the failure is named instead.
                            if (!target.delete()) return@runCatching false
                        }
                        createLink(target, link.toString()) == null
                    }.getOrDefault(false)
                    if (!linked) failed += child.path
                    continue
                }
                if (child.isDirectory) {
                    stack.addLast(child to target)
                    continue
                }
                if (!child.isFile) continue
                val movedOrCopied = runCatching {
                    // Prefer O(1) same-filesystem rename (preserves permissions & avoids rewriting ~195 MB).
                    // Never overwrite a directory via rename/copy.
                    if (target.isDirectory && !java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        return@runCatching false
                    }
                    if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        java.nio.file.Files.deleteIfExists(target.toPath())
                    }
                    if (child.renameTo(target)) {
                        true
                    } else {
                        val exec = child.canExecute()
                        child.copyTo(target, overwrite = true)
                        if (exec) target.setExecutable(true, false)
                        true
                    }
                }.getOrDefault(false)
                if (!movedOrCopied) failed += child.path
            }
        }
        return failed
    }

    /**
     * ripgrep and fd are hard dependencies of pi's `grep` and `find` tools.
     *
     * pi will try to download them itself, but it **refuses** when
     * `process.platform === "android"` (`utils/tools-manager.ts`). Inside proot
     * the platform is `linux`, so pi would happily fetch them — but the first
     * launch may not have a network, and a tool that silently fails on a plane
     * is worse than one that ships. Both binaries are static musl builds, so
     * they run in the guest regardless of libc.
     *
     * ## git: installed, and exactly how far it reaches
     *
     * pi's package manager supports four source kinds — npm, git, an explicit URL
     * and a path — and the git one shells out to a bare `git`:
     * `installGit` runs `git clone <repo> <targetDir>` then `git checkout <ref>`
     * (`packages/coding-agent/src/core/package-manager.ts:1850`, `:1852`), and
     * `updateGit` uses `git fetch` / `rev-parse` / `reset --hard`
     * (`:1932-1956`). Each call is spawned with the process environment
     * (`:2604-2611`), so git has to be on the guest's PATH. [installGit] puts it
     * there, which is also what lets the model itself run `git status`, `git diff`,
     * `git log` and `git commit` instead of only being able to read `.git/HEAD`.
     *
     * ### What works
     *
     *  - **`https://` remotes.** `git clone`, `fetch`, `pull` and `push` against
     *    GitHub and friends: the payload carries `libcurl-gnutls.so.4`, its full
     *    transitive library closure, and a CA bundle at
     *    [CA_BUNDLE][ProotCommand.GUEST_CA_BUNDLE], and [ProotCommand.environment]
     *    points `GIT_SSL_CAINFO`/`SSL_CERT_FILE` at that file — necessary because
     *    the pinned base ships no `/etc/ssl` at all, so there is nothing else for
     *    a TLS peer to be validated against. Node is unaffected either way: it
     *    carries its own CA store.
     *  - **Everything local.** init, status, diff, log, commit, add, branch,
     *    checkout, merge, rebase, stash and the rest of the builtins; one real
     *    binary serves them all, and `git-remote-http` serves the HTTPS transport.
     *
     * ### What still does NOT work — a boundary, not a bug
     *
     *  - **`git@host:path` and `ssh://…`.** These are the other half of the source
     *    grammar pi advertises (`packages/coding-agent/README.md:417-422`, resolved
     *    at `src/utils/git.ts:172-199`). They need an **ssh client plus a key or an
     *    agent**, and none of that is shipped: `git-remote-http` links `libssh.so.4`
     *    — which is libcurl's `sftp://` scheme, not git's ssh transport — and there
     *    is no `ssh` binary, no `~/.ssh`, no agent forwarding and no way to answer a
     *    host-key or passphrase prompt. An ssh source therefore fails with
     *    "cannot run ssh: No such file or directory", which is the honest outcome.
     *    The UI should keep saying so rather than implying ssh works.
     *  - **`git commit` needs an identity** before it will do anything:
     *    `user.name` and `user.email` are unset, and the payload does not invent
     *    them — a commit attributed to a made-up author is worse than a clear
     *    "Please tell me who you are". One `git config --global user.email …` fixes
     *    it.
     *  - **Subcommands Ubuntu ships in *other* packages**: `git svn` (`git-svn`),
     *    `git send-email` (`git-email`), `git gui`/`gitk` (`git-gui`, `gitk`),
     *    `git web--browse`'s browsers, and `git instaweb` (no web server). The
     *    payload is the `git` package alone, so those are absent rather than
     *    broken.
     *
     * ### Why the payload looks the way it does
     *
     * It is a pinned set of Ubuntu `.deb`s in `runtime.lock.json` — git plus the 16
     * libraries the base does not ship — re-assembled into a `.tgz` by
     * `tools/fetch-runtime.mjs` (the Debian payload is an `ar` archive the app's
     * [TarExtractor] cannot read, the same reason Node is re-compressed from
     * `.tar.xz` there). Two consequences worth knowing:
     *
     *  - the closure is **computed, not guessed** — 33 sonames reached, 18 already
     *    in the base, 16 new, 0 unresolved — and the build re-checks it, so an
     *    upstream bump that moves a soname fails the build instead of the phone;
     *  - these libraries **do not receive Ubuntu security updates** the way a
     *    desktop install does. Refreshing them means bumping the pins, which is
     *    also why the UI must not promise more than the pins deliver.
     *
     * Reliability under proot is the one thing this cannot settle from here:
     * proot, its hardlink shim and `--link2symlink` sit under every file git
     * writes, and no device measurement of `git commit`/`gc` has been taken yet.
     * The npm source path, which most packages use, is unaffected by all of this.
     */
    private fun installTool(archive: String, binaryName: String) {
        val staging = File(paths.runtime, "${archive.removeSuffix(PAYLOAD_SUFFIX)}-stage")
        // Scratch, under the volatile tree, created by this method; see
        // [deleteTreeInsideVolatile] for the check that keeps that true.
        deleteTreeInsideVolatile(staging, "$binaryName 暂存目录")
        try {
            extractAsset(archive, staging)
            val binary = staging.walkTopDown()
                .filter { it.isFile && it.name == binaryName }
                .maxByOrNull { it.length() }
                ?: throw ProvisioningException("$binaryName not found in $archive")

            val dir = paths.agentBinDir()
            dir.mkdirs()
            val dest = File(dir, binaryName)
            binary.copyTo(dest, overwrite = true)
            dest.setExecutable(true, false)
        } finally {
            runCatching { deleteTreeInsideVolatile(staging, "$binaryName 暂存目录") }
        }
        publishTool(binaryName)
    }

    /**
     * Unpack the git payload (see [installTool]'s KDoc for what it contains and how
     * far it reaches).
     *
     * One line, because `git.tgz` is assembled at build time as a tree that already
     * has the guest's own shape — `usr/bin/git`, `usr/lib/git-core/…`,
     * `usr/lib/aarch64-linux-gnu/…`, `etc/ssl/certs/ca-certificates.crt`. So unlike
     * rg and fd there is no binary to hunt for and nothing to relocate: extracting
     * it over the rootfs *is* the install. It also needs no `/usr/local/bin` symlink
     * and no second copy in the agent dir, because `/usr/bin` is already on the PATH
     * [ProotCommand.environment] sets and no bind shadows `/usr` — the trap that
     * [PiPaths.agentBinDir] documents for `/root/.pi/agent` simply does not apply
     * here.
     *
     * The CA bundle rides along in the same archive, and
     * [ProotCommand.environment] is what makes git use it.
     */
    private fun installGit() {
        extractAsset(GIT_ARCHIVE, paths.rootfs)
    }

    /**
     * Re-assert the `/usr/local/bin/<tool>` symlink for every tool whose binary the agent
     * dir actually holds.
     *
     * ## What this does and does not do
     *
     * It **does** re-create the guest-visible symlink (`/usr/local/bin/<name>` →
     * `/root/.pi/agent/bin/<name>`) and re-apply the exec bit, for each name in
     * [TOOL_BINARIES]. It **does not** restore a missing binary, and it cannot: the two host
     * directories this used to bridge are one directory now (`PiPaths.agentBinDir()` ==
     * `rootfsAgentBinDir()` since 2026-09-23), so there is no surviving copy to copy from,
     * and reading the APK asset here is exactly the cost the fast path is not allowed to pay.
     * `publishTool` therefore returns without touching the symlink when the target is absent.
     *
     * ## Why it still runs on every boot
     *
     * Because the *symlink* is the part that can go missing without the binary doing so:
     * `wipe()` and a payload re-extract both replace `/usr/local/bin`, and `installTool` is
     * not re-run when the stamp matches. Cheap: two `isFile` probes.
     *
     * ## The consequence, stated so it is not mistaken for a repair
     *
     * If `bin/rg` itself disappears (a guest `rm`, or a future APK whose `ripgrep.list` drops
     * the literal), nothing here brings it back — the re-extract only happens when the
     * *packaged digest* changes. `installTool` and the payload lists are the only writers;
     * see `tools/fetch-runtime.mjs`'s `ripgrep`/`fd` blocks for why both spellings
     * (`rootfs/root/.pi/agent/bin/<tool>` and `rootfs/usr/local/bin/<tool>`) are listed.
     */
    private fun ensureToolsVisible() {
        TOOL_BINARIES.forEach { publishTool(it) }
    }

    /**
     * One tool's guest-visible spelling: `/usr/local/bin/<name>` pointing at the guest
     * path `/root/.pi/agent/bin/<name>`, plus the exec bit on the file it names.
     *
     * The symlink **must** name the guest path, not a host path — see [guestSymlink].
     */
    private fun publishTool(binaryName: String) {
        // One target, not two identical ones: `rootfsAgentBinDir()` is `agentBinDir()`
        // since the agent dir moved into the rootfs (2026-09-23). `source` and `target`
        // being the same file is exactly why the old two-copy loop could never copy
        // anything here — this is the same behaviour with the redundancy removed.
        val target = File(paths.agentBinDir(), binaryName)
        if (!target.isFile) return
        target.setExecutable(true, false)
        guestSymlink("$GUEST_LOCAL_BIN/$binaryName", "$GUEST_AGENT_BIN/$binaryName")
    }

    /**
     * The guest's **required configuration**, repaired idempotently — and the one function
     * both provisioning paths call.
     *
     * ## What it guarantees
     *
     *  - the two files Android cannot supply: `etc/resolv.conf` (glibc inside proot cannot see
     *    Android's per-network resolver, so without a static one every name lookup fails while
     *    the network is otherwise fine — the single most confusing failure mode of a proot'd
     *    userland, docs/pi-android-app-design.md §13) and `etc/hosts`;
     *  - the two directories pi and the app both address: `<rootfs>/root/.pi/agent` (pi's
     *    home, the guest's `/root/.pi/agent`) and `<rootfs>/workspace`;
     *  - plus the guest's group database ([ensureAndroidGroups]), which used to ride on the
     *    old `configureGuest()` and must keep running on **every** boot.
     *
     * ## Why the check and the write are the same function (the P0 defect)
     *
     * `provision` records each payload's state as soon as it is extracted and writes the stamp
     * only after this call. So a failure *here* — the realistic one being `ENOSPC` right after
     * the extraction filled the disk — leaves every payload recorded and the stamp unwritten;
     * the next launch then finds `plan` empty and goes to [finishCurrent], which used to skip
     * the configuration entirely. It wrote the stamp, the failure card disappeared, and
     * `/etc/resolv.conf` was missing for good: a "successful" boot whose guest cannot resolve
     * a single name. [finishCurrent] now calls *this* function, so the missing file is what
     * decides that the write happens — there is no second, unguarded copy of the write path to
     * forget.
     *
     * ## What it deliberately does not do
     *
     * When everything is in place it writes **nothing** (and reads no content): the fast path's
     * extra cost is the four existence probes behind [PiPaths.missingGuestConfig]. Changing the
     * *content* of the two files is therefore not repaired by this function — that is a
     * build/version decision and belongs to the payload revision, exactly as it was before.
     *
     * @return null when nothing needed doing, otherwise the one-line warning to show (today:
     *   only the `/etc/group` repair can produce one, and it verifies its own write).
     */
    private fun ensureGuestConfig(): String? {
        if (paths.missingGuestConfig().isNotEmpty()) configureGuestFiles()
        return ensureAndroidGroups()
    }

    /**
     * Write the guest's required configuration, unconditionally.
     *
     * Only called by [ensureGuestConfig] after it has established that something is missing —
     * so a boot that finds the tree configured pays nothing for this. Fields are idempotent:
     * every path here is either overwritten with the same bytes or `mkdirs()`-ed.
     */
    private fun configureGuestFiles() {
        val etc = File(paths.rootfs, "etc").also { it.mkdirs() }
        AtomicFiles.writeText(
            target = File(etc, "resolv.conf"),
            text = """
            # Written by pi-android. glibc in a proot cannot reach Android's
            # per-network resolver, so nameservers are pinned here.
            nameserver 223.5.5.5
            nameserver 8.8.8.8
            nameserver 1.1.1.1
            """.trimIndent() + "\n",
            worldReadable = true,
        )
        AtomicFiles.writeText(
            target = File(etc, "hosts"),
            text = """
            127.0.0.1   localhost
            ::1         localhost ip6-localhost
            """.trimIndent() + "\n",
            worldReadable = true,
        )
        // Official container-standard dpkg/apt tuning for flash storage (matches Ubuntu Docker
        // images): skip per-file fsync (10-40x faster apt install) and skip unused man/doc pages
        // & foreign-language apt translation indices while keeping standard Recommends intact.
        val dpkgCfgDir = File(etc, "dpkg/dpkg.cfg.d").also { it.mkdirs() }
        AtomicFiles.writeText(
            target = File(dpkgCfgDir, "01-pi-android"),
            text = """
            # Written by pi-android (official container-standard dpkg tuning for flash storage).
            force-unsafe-io
            path-exclude=/usr/share/doc/*
            path-include=/usr/share/doc/*/copyright
            path-exclude=/usr/share/man/*
            path-exclude=/usr/share/info/*
            """.trimIndent() + "\n",
            worldReadable = true,
        )
        val aptConfDir = File(etc, "apt/apt.conf.d").also { it.mkdirs() }
        AtomicFiles.writeText(
            target = File(aptConfDir, "99-pi-android"),
            text = """
            // Written by pi-android (official container-standard apt index tuning).
            Acquire::Languages "none";
            Acquire::GzipIndexes "true";
            """.trimIndent() + "\n",
            worldReadable = true,
        )

        // pi's home inside the guest: the same layout a desktop install has, so
        // settings, skills, extensions and themes are interchangeable. `paths.agentDir` and
        // `paths.projectsRoot` are the *same* two spellings `PiPaths.guestConfigTargets()`
        // checks, so "the function that writes them" and "the function that asks whether they
        // are missing" cannot drift into two different directories.
        paths.ubuntuAgentDir.mkdirs()
        paths.ubuntuProjectsRoot.mkdirs()
    }

    /**
     * Recover durable directories a previous, interrupted 「重建运行时」 left parked in
     * `<files>/pi/.preserve` ([DurablePreserve.recover]).
     *
     * ## Why this exists
     *
     * `wipe()` moves `rootfs/workspace/pi/workspaces` and `rootfs/root/.pi/agent` out of the
     * tree, deletes the tree and moves them back. A process killed between the delete and the
     * move-back leaves the user's sessions, workspaces and credentials in `.preserve` — and
     * nothing in this app ever looked at that directory again, so a fresh, empty agent
     * directory was the permanent outcome while the data sat on the same filesystem.
     * `wipe()` now *fails* when its own move-back does not complete (so the stamp stays
     * unwritten and the slow path runs again); this is the other half: the boot that finds a
     * stash picks it up.
     *
     * ## Cost
     *
     * One `isDirectory` probe when there is no stash — the normal case on every boot. The
     * `listFiles()` only happens when that directory exists, which is only ever true after an
     * interrupted or failed repair. Called from both [provision] (before any extraction, so
     * the directories are back before anything writes near them) and [finishCurrent].
     *
     * @return null when there was nothing to recover; otherwise one sentence for the boot
     *   screen's label. A **stranded** item (both sides have content) is never deleted, never
     *   overwritten and never hidden: it is reported, and the copy stays in `.preserve`.
     */
    private fun recoverStrandedDurableDirs(): String? {
        val preserve = File(paths.home, DurablePreserve.PRESERVE_DIR)
        if (!preserve.isDirectory) return null
        val recovery = runCatching {
            DurablePreserve.recover(
                DurableLayout.durableDirs(paths.home, paths.runtime),
                preserve,
            )
        }.getOrElse { error ->
            return "上次重建搁浅的耐久目录没能自动归位（${preserve.path}）：" +
                "${error::class.java.simpleName}: ${error.message}。" +
                "数据仍在那里，没有被删除、也没有被覆盖。"
        }
        if (!recovery.anything) return null
        return buildString {
            if (recovery.restored.isNotEmpty()) {
                append("已归位上次重建搁浅的耐久目录（${recovery.restored.size} 项）：")
                append(recovery.restored.joinToString("、") { it.path })
                append("。")
            }
            if (recovery.stranded.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("上次重建有 ${recovery.stranded.size} 项没能归位（原位置已有内容，按保守策略一个字节都没动）：")
                append(recovery.stranded.joinToString("、") { "${it.first.path} → ${it.second.path}" })
                append("。数据仍完整保存在 ${preserve.path}，请先备份，不要直接删。")
            }
        }
    }

    /**
     * The one sentence for [payloadWarnings], or null when this attempt had none.
     *
     * Deliberately names the consequence ("不会重试" / "下次启动会重新解包") rather than only
     * the fact: these are the failures that used to be silent, and the reason they are silent
     * is that the next attempt legitimately does something different, so no later error ever
     * points back here.
     */
    private fun payloadWarning(): String? {
        if (payloadWarnings.isEmpty()) return null
        return "本次载荷收尾有 ${payloadWarnings.size} 处没能完成：" +
            payloadWarnings.take(5).joinToString("、") +
            (if (payloadWarnings.size > 5) "…" else "") +
            "。旧残留会留在树里（不重解就不会重试，想清掉可以点「重建运行时」）；" +
            "状态没写全的载荷会在下次启动重新解包。"
    }


    /**
     * Make the guest's `/etc/group` know the gids this process actually has.
     *
     * ## What was wrong
     *
     * A freshly opened terminal printed five lines before the first prompt:
     *
     * ```
     * groups: cannot find name for group ID 3003
     * … 20531 / 50531 / 99909997 / 9997
     * root@localhost:/workspace#
     * ```
     *
     * The printer is **`/etc/bash.bashrc`**, not our code and not proot: Ubuntu's
     * interactive-shell rc runs `case " $(groups) " in *\ admin\ *|*\ sudo\ *)` (the
     * default `bash -i` sources it) to decide whether to print its sudo hint, and that
     * block is guarded only by `$HOME/.sudo_as_admin_successful` and
     * `$HOME/.hushlogin` — neither exists in this rootfs. coreutils' `groups` writes one
     * `cannot find name for group ID N` line to stderr for every gid it cannot resolve
     * through `/etc/group`. It is **not** a proot message: proot fakes uid/gid 0 (`-0`)
     * but does not touch the supplementary list, so the guest inherits the Android app's
     * groups — `inet` (3003), `everybody` (9997) and the per-install dynamic ids Android
     * assigned this install — while the payload's `/etc/group` carries only a stock
     * Ubuntu set (38 lines, none above gid 1000). Filtering the output would have hidden
     * it from the one place that can still show it, and `id`, `groups` and `ls -l` would
     * keep printing the same thing whenever the user ran them by hand.
     *
     * ## Why this is the fix, and what it costs
     *
     * The missing data is a *name* for a numeric id, so the fix writes the name — what a
     * desktop's `groupadd -g <id> <name>` does. Properties, each deliberate:
     *
     *  - **Deterministic**: the ids come from `/proc/self/status`'s `Groups:` line of the
     *    app process, i.e. exactly the numbers the guest sees. No time, no device state,
     *    nothing invented.
     *  - **Append-only and idempotent**: a gid that already has a line is left alone,
     *    name included, so an existing group never changes meaning; when nothing is
     *    missing there is **no write at all**, so repeated boots cannot drift the file.
     *  - **Verified**: the file is re-read and every gid looked up again, because
     *    `appendText` can "succeed" on a full filesystem. An unverified repair is the
     *    failure this is meant to remove.
     *  - **Names are namespaced** (`android-inet`, `android-gid-20531`) so they cannot
     *    collide with a real Ubuntu group — and, the one that matters, none of them is
     *    `sudo` or `admin`, which would flip the `bash.bashrc` branch above and print
     *    Ubuntu's sudo hint into the terminal instead of the errors.
     *
     * **What it affects:** the *names* `groups` / `id` / `ls -l` print for those gids
     * inside the guest, and nothing else. **What it does not:** permissions. proot and
     * Android enforce the numeric uid/gid, so a name grants no access, changes no file's
     * owner, and is invisible outside the guest. It touches no other `/etc` file and not
     * proot's `-0` fiction.
     *
     * Called from both ends of [ensureReady]: after a fresh unpack (the file is new) and
     * on the early-return path, because a device that already unpacked keeps its rootfs
     * and would otherwise need a runtime revision bump to lose the five lines.
     *
     * @return null when nothing needed doing (or the repair verified), otherwise a
     *   one-line warning, which the caller shows rather than swallows.
     */
    private fun ensureAndroidGroups(): String? {
        val file = File(paths.rootfs, "etc/group")
        if (!file.isFile) return null
        val key = "${file.path}:${file.length()}:${file.lastModified()}"
        if (verifiedGroupsKey == key) return null
        val wanted = androidGroupIds()
        if (wanted.isEmpty()) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val present = groupIdsIn(text)
        val missing = wanted.filter { it !in present }
        if (missing.isEmpty()) {
            verifiedGroupsKey = key
            return null
        }
        val appended = buildString {
            if (text.isNotEmpty() && !text.endsWith("\n")) append('\n')
            missing.forEach { gid -> append(androidGroupName(gid)).append(":x:").append(gid).append(":\n") }
        }
        runCatching { file.appendText(appended) }
        val after = runCatching { file.readText() }.getOrNull().orEmpty()
        val stillMissing = missing.filter { it !in groupIdsIn(after) }
        return if (stillMissing.isEmpty()) {
            verifiedGroupsKey = "${file.path}:${file.length()}:${file.lastModified()}"
            null
        } else {
            "guest 的 /etc/group 没能补全（缺 ${stillMissing.joinToString()}）：开终端可能仍看到 groups 报错"
        }
    }

    /** The third field of every `/etc/group` line — the numeric gid. */
    private fun groupIdsIn(text: String): Set<Int> = text.lineSequence()
        .mapNotNull { line -> line.split(':').getOrNull(2)?.trim()?.toIntOrNull() }
        .toSet()

    /**
     * This process's supplementary group ids, from `/proc/self/status`.
     *
     * `/proc` rather than `android.system.Os.getgroups()` or a shell `id -G`: the same
     * kernel data, no permission needed, and it is what the guest inherits through
     * proot. An unreadable file answers "none", which leaves the group database
     * untouched rather than guessing.
     */
    private fun androidGroupIds(): List<Int> {
        val status = runCatching { File("/proc/self/status").readText() }.getOrNull() ?: return emptyList()
        val line = status.lineSequence().firstOrNull { it.startsWith("Groups:") } ?: return emptyList()
        return line.removePrefix("Groups:").trim().split(' ', '\t')
            .mapNotNull { it.toIntOrNull() }
            .distinct()
    }

    /**
     * The name a repaired gid gets: `android-<aid>` for the Android AIDs this app can
     * plausibly hold, `android-gid-<n>` otherwise.
     *
     * The `android-` prefix is load-bearing twice: it makes the origin of the line
     * obvious to anyone reading `/etc/group` in the guest, and it keeps the name from
     * ever being `sudo`/`admin` — see [ensureAndroidGroups].
     */
    private fun androidGroupName(gid: Int): String {
        val aid = ANDROID_AID_GROUPS[gid]
        return if (aid == null) "android-gid-$gid" else "android-$aid"
    }

    private fun extractEngine() {
        // Optional: the engine may be installed on first run instead of shipped.
        val target = File(paths.rootfs, "opt/pi")
        if (!assetExists("runtime/$ENGINE_ARCHIVE")) {
            target.mkdirs()
            return
        }
        extractAsset(ENGINE_ARCHIVE, target)
        // Convenience launcher: `pi` on PATH inside the guest.
        //
        // Same preference order as the engine launch in `PiEngineHost`, for the same
        // reason: the packed entry starts in about a second where the unpacked one
        // takes tens of seconds, and a payload that lost its bundle must only get
        // slower, not stop working. The wrapper is written here, at unpack time, so
        // it can look at what actually arrived.
        //
        // The path written into the script is the **guest** spelling, not the host
        // File's. The whole point of proot is that a guest path is translated on the
        // way in — so a script naming `/data/user/0/<pkg>/files/pi/runtime/rootfs/…`
        // asks the guest for a path that does not exist there (`<rootfs>/data/…`),
        // and `pi` on PATH dies with "Cannot find module". This used to interpolate
        // `cli.path`, which is exactly that host path.
        val guestEngineRoot = "/opt/pi/node_modules/@earendil-works/pi-coding-agent"
        val hostEngineRoot = File(target, "node_modules/@earendil-works/pi-coding-agent")
        val guestCli = if (File(hostEngineRoot, "dist/bundle/cli.js").isFile) {
            "$guestEngineRoot/dist/bundle/cli.js"
        } else {
            "$guestEngineRoot/dist/cli.js"
        }
        if (File(hostEngineRoot, "dist").isDirectory) {
            val bin = File(paths.rootfs, "opt/pi/bin").also { it.mkdirs() }
            val wrapper = File(bin, "pi")
            AtomicFiles.writeTextIfChanged(
                target = wrapper,
                text = app.pi.bridge.DeviceBridgeController.buildVanillaCliPiScript(guestCli),
                executable = true,
                worldReadable = true,
            )
            guestSymlink("/usr/local/bin/pi", "/opt/pi/bin/pi")
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Create a symlink **inside the rootfs**, pointing at a **guest** path.
     *
     * The distinction is not cosmetic. proot translates paths on the way in, so a
     * link whose target is a host path (`/data/user/0/...`) is meaningless to the
     * guest: nothing resolves it, and the failure looks like a missing binary.
     * Only symlinks that Android itself follows — the `libtalloc.so.2` alias in
     * [PiPaths.lib], which lives outside the rootfs — may name host paths.
     */
    /**
     * 把 [guestTarget] 暴露在 guest 的 [guestLink] 上 —— 链接，或者这台设备上的等价物。
     *
     * ## 为什么不能只 `createSymbolicLink`（2026-11-04 真机报告）
     *
     * 那台设备的应用数据目录**拒绝 `symlink(2)`**：载荷里的链接由 `TarExtractor` 铺成实物
     * （所以失败页上 `/bin/bash`、`/bin/sh` 都是普通文件、`/bin` 是目录），但这里仍然直接
     * `createSymbolicLink` 而且**吞掉失败** —— `/usr/local/bin/node` 于是根本不存在，node
     * 载荷的闸门报「关键文件不完整：/usr/local/bin/node 不存在」，启动被卡住。同一个设备上
     * 一半修好了、另一半没有，这是我漏掉的第二处。
     *
     * ## 为什么是壳脚本、不是复制
     *
     * 目标都很大：`/opt/node/bin/node` 在真机上是上百 MB 到 GB 级，`node`/`npm`/`npx` 三份
     * 复制会把 rootfs 撑大几百 MB。壳脚本只有几十字节，语义等价（`exec` 目标、把参数原样
     * 转过去），而且 `#!/bin/sh` 本身在这台设备上是真实文件（`bin/sh` 已被铺开）。
     *
     * 壳脚本写不进去（磁盘满、目录只读）才是真失败：那时记一条警告，载荷闸门会在同一轮
     * 把缺哪个路径报出来，启动失败且**不写** digest/stamp。
     */
    /**
     * 建一条符号链接，三层：`java.nio` → `Os.symlink` → 交给调用方兜底。
     *
     * 第二层是为鸿蒙（nova 9 / HarmonyOS，安卓 10 底座）加的：那台设备的失败页显示
     * `/bin` 是**真实目录**、`/bin/bash` 与 `/bin/sh` 是真实文件 —— 说明 `Files.createSymbolicLink`
     * 被拒绝了，载荷因此走了复制兜底。而 `java.nio.file` 的链接实现在鸿蒙上并不完整，
     * `android.system.Os.symlink`（一条裸 syscall）通常是好的。先试 NIO、再试 syscall，
     * 两层都失败才让调用方铺实物：这样那台设备不需要为"一半修好"付磁盘和壳脚本的代价，
     * 而真正不支持链接的存储仍然由兜底接住。
     *
     * 返回 null 表示成功（链接已建立并且确实是链接）；否则返回一句话，调用方据此兜底。
     */
    private fun createLink(link: File, target: String): String? {
        val linkPath = link.toPath()
        val targetPath = java.nio.file.Paths.get(target)
        val nio = runCatching { java.nio.file.Files.createSymbolicLink(linkPath, targetPath) }
        val linked = nio.isSuccess && runCatching { java.nio.file.Files.isSymbolicLink(linkPath) }
            .getOrDefault(false)
        if (linked) return null
        if (runCatching { java.nio.file.Files.isSymbolicLink(linkPath) }.getOrDefault(false)) {
            runCatching { java.nio.file.Files.deleteIfExists(linkPath) }
        }
        val viaOs = runCatching { android.system.Os.symlink(target, link.path) }
        if (viaOs.isSuccess && runCatching { java.nio.file.Files.isSymbolicLink(linkPath) }
                .getOrDefault(false)
        ) {
            return null
        }
        return "Files.createSymbolicLink: ${nio.exceptionOrNull()?.let { it::class.java.simpleName + ": " + it.message }}; " +
            "Os.symlink: ${viaOs.exceptionOrNull()?.let { it::class.java.simpleName + ": " + it.message }}"
    }

    private fun guestSymlink(guestLink: String, guestTarget: String) {
        val link = File(paths.rootfs, guestLink.removePrefix("/"))
        val linkPath = link.toPath()
        // Fast path: if the symlink already points to the exact guest target, avoid unlinking & recreating.
        val existingTarget = runCatching {
            if (java.nio.file.Files.isSymbolicLink(linkPath)) {
                java.nio.file.Files.readSymbolicLink(linkPath).toString()
            } else {
                null
            }
        }.getOrNull()
        if (existingTarget == guestTarget) return
        link.parentFile?.mkdirs()
        if (link.exists() || java.nio.file.Files.isSymbolicLink(linkPath)) link.delete()
        if (createLink(link, guestTarget) == null) return
        val wrapped = runCatching {
            AtomicFiles.writeText(
                target = link,
                text = "#!/bin/sh\nexec $guestTarget \"\$@\"\n",
                executable = true,
                worldReadable = true,
            )
            true
        }.getOrDefault(false)
        if (wrapped) {
            substitutedLinks += guestLink
        } else {
            payloadWarnings +=
                "没能建立 $guestLink -> $guestTarget（设备不支持符号链接，壳脚本也写不进去）"
        }
    }

    private fun assetExists(name: String): Boolean = runCatching {
        assets.open(name).close()
        true
    }.getOrDefault(false)

    private fun stampFile() = paths.stampFile()

    /**
     * `.stamp` 的两部分，**一次读出来**：第一行是版本（`PiPaths.stampRevision` 的同一口径），
     * 第二行是 `RuntimeTreeAudit` 的 `audited` 标记。
     *
     * 快路径以前读两次（一次比版本、一次看标记），两次读的是同一个二十来字节的文件；合成一次
     * 不是性能问题，是让"戳记有什么"只有一个答案，免得以后的读者又拼出第三种口径。
     */
    private data class StampState(val revision: String?, val audited: Boolean)

    private fun stampState(): StampState {
        val stamp = stampFile()
        if (!stamp.isFile) return StampState(null, false)
        val lines = runCatching { stamp.readLines() }.getOrNull() ?: return StampState(null, false)
        return StampState(
            revision = lines.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            audited = lines.getOrNull(1)?.trim() == AUDITED_LINE,
        )
    }

    private fun isStampCurrent(revision: String): Boolean = stampState().revision == revision

    /**
     * Write the stamp that says this revision is unpacked. Returns null on success, or
     * the sentence to show when it could not be written.
     *
     * Atomic rather than `writeText` (see [writeStampAtomically]): this file is the
     * only thing that says the runtime is unpacked and it is read back by an equality
     * test, so a kill between the truncate and the write used to leave a short stamp
     * that reads as "not unpacked" — the next launch unpacks the whole runtime again,
     * and on a revision change `wipe()`s the guest tree first.
     *
     * A failure to write it is **reported, not fatal**. The runtime on disk is
     * complete and usable; refusing to boot because the *bookkeeping* failed would
     * turn "storage is full" into "the app will not start", and the honest cost of
     * continuing is that the next launch repeats this work (and says so again). The
     * caller puts the sentence in the last step's label, so it is on screen during
     * the boot that failed to record itself, and the diagnostic report shows the
     * stamp as empty on the next one.
     */
    private fun writeStamp(revision: String): String? =
        // Two lines: the revision every reader compares (`PiPaths.stampRevision` takes the
        // first), then the marker that says this tree was verified — which is what keeps
        // the fast path from probing on every launch.
        if (writeStampAtomically(stampFile(), revision + "\n" + AUDITED_LINE + "\n")) {
            null
        } else {
            "运行时版本戳记写入失败（${stampFile().absolutePath}）：本次解包可用，" +
                "但下次启动会重新解包。请检查存储空间。"
        }

    companion object {
        /** Cached `<path>:<len>:<mtime>` of `/etc/group` once verified in this process. */
        @Volatile
        private var verifiedGroupsKey: String? = null

        /** `.stamp` 的第二行：这棵树被 `RuntimeTreeAudit` 验过（见 `stampAudited`）。 */
        private const val AUDITED_LINE = "audited-1"

        /** `logcat` tag for the one line [reportKeptDirectories] emits. */
        private const val TAG = "RuntimeProvisioner"

        /** How many kept directories that line names before it elides the rest. */
        private const val KEPT_DIRECTORY_LOG_LIMIT = 5

        /**
         * The fallback revision, used only when [packagedRevision] cannot read the
         * assembler's digest.
         *
         * This used to be the whole mechanism, and the comment above it said so: the
         * number was bumped **by hand** and nothing verified it. That arrangement
         * fails in the direction that costs the most. Change a payload and forget to
         * bump it, and every device keeps the tree it already unpacked — the APK
         * installs, the app looks fine, and it is running the previous Node and the
         * previous pi. The build produced nothing, and nothing on the device
         * disagrees with anything else, so nobody finds out. The reverse mistake
         * (bumping it when nothing changed) deletes everything the user installed
         * inside the guest for no reason at all.
         *
         * So the number is derived now: [packagedRevision] reads a digest of the
         * payload bytes that `tools/fetch-runtime.mjs` writes at build time, and a
         * device that unpacked different bytes re-unpacks on its own. Nothing here
         * needs a human to remember anything. Editing this constant therefore has no
         * effect on a real build — which is the point — and it exists for the one
         * build with no assembler behind it (a bare `:app:assembleRelease` over a
         * checkout where `fetch-runtime.mjs` never ran), where the payloads are
         * absent too and provisioning fails on the payload audit before this value is
         * ever compared against a stamp.
         *
         * ## What a revision change costs now
         *
         * Nothing is deleted. The revision only decides whether the fixed cost of a cold
         * start applies: while it matches `.stamp` the boot is exactly what it always
         * was (one 16-character asset read and one string comparison). When it moves,
         * the per-payload digests are read once, only the payloads whose bytes changed
         * are extracted over the tree, and only the paths the previous version of a
         * changed payload owned are pruned. A revision that moves because a proroot
         * `.so` changed extracts nothing at all. The explicit repair path —
         * `ensureReady(rebuild = true)` — is the only thing that still deletes the guest
         * environment, and it exists for a tree that is genuinely broken. Session
         * history, credentials, settings, extensions, workspaces and the guest's own
         * `npm -g`/apt installs are all outside that path's reach unless the user asks.
         */
        const val RUNTIME_REVISION = "2"

        /**
         * Where [packagedRevision] reads the digest from.
         *
         * Beside `assets/runtime/`, not inside it: CI asserts that every entry under
         * that directory is one of the payloads, byte for byte, and a manifest is not
         * a payload. `tools/fetch-runtime.mjs` writes this path; the APK step in
         * `.github/workflows/ci.yml` asserts it survived packaging with a 16-character
         * value, because a rename on one side only would leave every device on the
         * fallback and silently restore the bug this replaced.
         */
        const val REVISION_ASSET = "runtime-revision.txt"

        /** The digest length `tools/fetch-runtime.mjs` writes, in hex characters. */
        private const val REVISION_LENGTH = 16

        /**
         * Where the per-payload metadata lives inside the APK:
         * `assets/runtime-payloads/<name>.digest` and `<name>.list`.
         *
         * A sibling of `assets/runtime/`, not a child: CI asserts that every entry under
         * `assets/runtime/` is one of the payloads byte for byte, and these are text
         * describing the payloads, not payloads. `tools/fetch-runtime.mjs` writes both
         * files; the app reads a payload's pair only after the stamp comparison says
         * this boot has something to decide.
         *
         * [DIGEST_LENGTH] is the same truncation `runtime-revision.txt` has always used:
         * 16 hex characters of a SHA-256, which is what the whole change-detection scheme
         * has rested on since the revision became derived. It detects a changed payload;
         * it is not a signature.
         */
        private const val PAYLOAD_META_DIR = "runtime-payloads"

        /** One payload digest's length in hex characters; see [PAYLOAD_META_DIR]. */
        private const val DIGEST_LENGTH = 16

        /**
         * The revision the packaged payloads carry — a digest of their bytes, or
         * [RUNTIME_REVISION] when the asset is not there.
         *
         * Read from the APK rather than compiled in so it cannot go stale. The read is
         * a few dozen bytes, once per boot and once per restart, which is why it is
         * done here instead of being cached in a field: there is nothing to gain and a
         * stale cache is one more way to miss a payload change.
         */
        fun packagedRevision(assets: AssetManager): String =
            runCatching {
                assets.open(REVISION_ASSET, AssetManager.ACCESS_BUFFER).use {
                    it.readBytes().decodeToString().trim()
                }
            }.getOrNull()
                ?.takeIf { value ->
                    value.length == REVISION_LENGTH && value.all { it.isDigit() || it in 'a'..'f' }
                }
                ?: RUNTIME_REVISION

        /**
         * Per-payload 16-hex SHA-256 digest written by `tools/fetch-runtime.mjs` into
         * `assets/runtime-payloads/<payloadName>.digest` (e.g. `"pi-engine"`), or `null` if absent.
         * Allows Termux to track `pi-engine.tgz` independently of Ubuntu-only payload bumps.
         */
        fun packagedPayloadDigest(assets: AssetManager, payloadName: String): String? =
            runCatching {
                assets.open("$PAYLOAD_META_DIR/$payloadName.digest", AssetManager.ACCESS_BUFFER).use {
                    it.readBytes().decodeToString().trim()
                }
            }.getOrNull()
                ?.takeIf { value ->
                    value.length == DIGEST_LENGTH && value.all { it.isDigit() || it in 'a'..'f' }
                }

        /**
         * The suffix every payload archive in `assets/runtime/` carries.
         *
         * **It must not end in `.gz`.** The Android Gradle Plugin gunzips an asset
         * whose *file extension is* `gz` while it merges assets —
         * `com.android.ide.common.resources.AssetItem` decides it with
         * `Files.getFileExtension(name).toLowerCase(Locale.US).equals("gz")` and then
         * renames with `Files.getNameWithoutExtension`, which removes only the final
         * `.gz`. So the assembler writing `ubuntu-base.tar.gz` (28.5 MiB) put
         * `ubuntu-base.tar` (106 MB) in the APK, this class still asked for
         * `runtime/ubuntu-base.tar.gz`, and `AssetManager.open()` answered with its
         * bare-path `FileNotFoundException` — the runtime never provisioned once, on
         * any build, and the device's own report said so:
         *
         *   packaged asset unreadable: runtime/ubuntu-base.tar.gz
         *   assets/runtime/ contains: fd.tar, node.tar, pi-engine.tar, ripgrep.tar, ubuntu-base.tar
         *
         * It is **not** AAPT2: aapt2 2.20-14304508, run directly against a directory
         * laid out like this one, ships `ubuntu-base.tar.gz` and `pi-engine.tgz`
         * under their own names. The rename is one stage earlier and therefore
         * outlives any change to the aapt2 command line. `.tgz` is the same gzip
         * bytes under an extension AGP leaves alone
         * (`Files.getFileExtension("ubuntu-base.tgz")` is `tgz`).
         *
         * The matching half of the fix is `androidResources { noCompress }` in
         * app/build.gradle.kts, which must name this suffix — and the full account,
         * including the commands that established it, is on `PAYLOAD_SUFFIX` in
         * tools/fetch-runtime.mjs.
         *
         * Nothing is recompressed by this: [TarExtractor.extractGzip] reads all six
         * payloads exactly as before.
         */
        private const val PAYLOAD_SUFFIX = ".tgz"

        private const val UBUNTU_BASE = "ubuntu-base$PAYLOAD_SUFFIX"
        private const val NODE_ARCHIVE = "node$PAYLOAD_SUFFIX"
        const val ENGINE_ARCHIVE = "pi-engine$PAYLOAD_SUFFIX"
        private const val RIPGREP_ARCHIVE = "ripgrep$PAYLOAD_SUFFIX"
        private const val FD_ARCHIVE = "fd$PAYLOAD_SUFFIX"
        private const val GIT_ARCHIVE = "git$PAYLOAD_SUFFIX"

        /**
         * The one guest directory a launcher that does **not** bind the agent dir
         * resolves `/root/.pi/agent` through — see [PiPaths.agentBinDir].
         */
        private const val GUEST_AGENT_BIN = "/root/.pi/agent/bin"

        /** The guest directory `ProotCommand.environment` puts on PATH (PiRuntime.kt). */
        private const val GUEST_LOCAL_BIN = "/usr/local/bin"

        /**
         * The tools [publishTool] keeps visible, named where both the install step and
         * the repair step ([ensureToolsVisible]) read the same list, so a third tool
         * cannot be added to one and forgotten by the other.
         *
         * git is deliberately **not** here. It needs a whole `/usr/lib/git-core` tree
         * and its libraries, and none of that belongs under `/root/.pi/agent`: it goes
         * to the ordinary Debian locations in the rootfs (`/usr/bin/git`,
         * `/usr/lib/git-core`), which are on PATH and are not shadowed by any bind — so
         * it is visible to all three launch paths with no agent-dir involvement at all.
         * See [installGit].
         */
        private val TOOL_BINARIES = listOf("rg", "fd")

        /**
         * Android's own names for the group ids an app can hold, used by
         * [androidGroupName] when it writes a missing gid into the guest's
         * `/etc/group`.
         *
         * Only ids an app process can legitimately appear in — the ones Android grants
         * through the manifest and the storage/permission model: `inet`/`net_raw` and
         * the bandwidth counters (a network-using app), `everybody` (present in every
         * app's group list), the storage ids (an app with `READ/WRITE_EXTERNAL_STORAGE`
         * on older releases), and `log`/`shell`/`cache`/`graphics`/`input`/`audio` for
         * the media and debug cases. Anything else — `20531`, `50531`, `99909997` in the
         * report are Android's dynamic per-install ids — gets a neutral
         * `android-gid-<n>`: naming them after an AID they are not would be a guess
         * written into a system file, and the numbers are what matter.
         *
         * The *names* carry the `android-` prefix at the call site, so this table can
         * never produce `sudo`/`admin` (`ensureAndroidGroups` says why that matters).
         */
        private val ANDROID_AID_GROUPS: Map<Int, String> = mapOf(
            1000 to "system",
            1001 to "radio",
            1002 to "bluetooth",
            1003 to "graphics",
            1004 to "input",
            1005 to "audio",
            1006 to "camera",
            1007 to "log",
            1008 to "compass",
            1009 to "mount",
            1010 to "wifi",
            1011 to "adb",
            1012 to "install",
            1013 to "media",
            1015 to "sdcard_rw",
            1023 to "media_rw",
            1028 to "sdcard_r",
            2000 to "shell",
            2001 to "cache",
            2002 to "diag",
            3001 to "net_bt_admin",
            3002 to "net_bt",
            3003 to "inet",
            3004 to "net_raw",
            3005 to "net_admin",
            3006 to "net_bw_stats",
            3007 to "net_bw_acct",
            9997 to "everybody",
        )

        /**
         * Every payload archive `tools/fetch-runtime.mjs` writes into
         * `app/src/main/assets/runtime/`, in the order the steps consume them.
         *
         * `required = false` only for the engine, mirroring [extractEngine]: the
         * audit must report it, but a package without it is still a package this
         * class can provision from, so it is not a reason to refuse to start.
         *
         * The list is the single place the six names are written down; the
         * companion constants above are what the extracting steps themselves use.
         */
        private val PAYLOADS = listOf(
            Payload(UBUNTU_BASE, required = true),
            Payload(NODE_ARCHIVE, required = true),
            Payload(RIPGREP_ARCHIVE, required = true),
            Payload(FD_ARCHIVE, required = true),
            Payload(GIT_ARCHIVE, required = true),
            Payload(ENGINE_ARCHIVE, required = false),
        )

        /**
         * Why the payloads exist and what their absence means. Appended to every
         * payload failure so the on-screen message carries the explanation with
         * it, instead of requiring a lookup in this file.
         *
         * [PAYLOADS] is the load-bearing list, and the suffix list in
         * app/build.gradle.kts (`tgz`, plus `xz`/`tar` for a future repack) is what
         * keeps all six openable: a compressed asset is the one
         * `AssetManager.openFd` cannot open. That list must name the suffix the
         * assets actually use — see [PAYLOAD_SUFFIX] for what happens otherwise.
         */
        private const val PAYLOAD_HINT =
            "The payload archives are generated at build time by tools/fetch-runtime.mjs " +
                "(app/src/main/assets/runtime/ is not in git); an APK built without that step has " +
                "assets/dexopt and nothing else."
    }
}
