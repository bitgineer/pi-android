package app.pi.ui.screens

import app.pi.ui.theme.PiTwoPaneEmptyDetail
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.pi.engine.PiEngineSession
import app.pi.i18n.tr
import app.pi.packages.AgentLayout
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.PiPaths
import app.pi.runtime.WorkspaceChoice
import app.pi.runtime.WorkspaceStore
import app.pi.runtime.PtyLauncher
import app.pi.ui.NavRequest
import app.pi.ui.PiSessionViewModel
import app.pi.ui.PiTopBar
import app.pi.ui.PiTopBarIcon
import app.pi.ui.WorkspaceSwitch
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiDialogBody
import app.pi.ui.components.PiDialogTitle
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.settingsPageTopInset
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiTwoPane
import app.pi.ui.theme.StateTone
import app.pi.ui.theme.piWidthClass
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.pi.ui.components.PiSkeletonListRow
import app.pi.ui.components.rememberPiShimmerPhase
import androidx.activity.compose.PredictiveBackHandler
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState
import kotlinx.coroutines.CancellationException
import app.pi.ui.components.PiCardGroupMetrics
import app.pi.ui.components.PiCardGroupPosition
import app.pi.ui.components.PiCardGroupRow

/**
 * Workspace & project files screen (`ProjectScreen`).
 *
 * Unified Material 3 dual-tree file browser (Linux container `/` & Android device storage),
 * project switcher, recursive filename/content search, multi-select batch operations,
 * on-demand session-changes sheet, and native multi-format file viewer.
 */
@Composable
fun ProjectScreen(
    contentPadding: PaddingValues,
    session: PiSessionViewModel,
    onBack: () -> Unit,
) {
    val shellState by remember(session) {
        session.state
            .map { Pair(it.workspace, it.engine) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = Pair(session.state.value.workspace, session.state.value.engine),
    )
    val workspaceState = shellState.first
    val engine = shellState.second
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 宽屏（Medium / Expanded）下文件树与查看器并排；Compact 仍是「列表 / 全屏查看器」二选一。
    val twoPane = piWidthClass().isTwoPane

    val paths = remember(context) {
        PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        )
    }
    val runtimePrefs = remember(context) { app.pi.runtime.RuntimePreferences.get(context) }
    val activeSystem by runtimePrefs.selectedSystemFlow.collectAsStateWithLifecycle()
    val activeLayout = remember(paths, activeSystem) { paths.layoutFor(activeSystem) }
    val guestRootfs = activeLayout.fileBrowserRoot

    val workspace = remember(context, activeSystem, workspaceState.revision, workspaceState.name) {
        PtyLauncher.workspaceHost(context)
    }
    val layout = remember(context, activeSystem, workspace) {
        AgentLayout(context.applicationContext, workspace)
    }
    val guestWorkspace = layout.guestWorkspace

    var refreshTick by remember { mutableIntStateOf(0) }
    val engineReady = engine == PiEngineSession.EngineState.Ready || engine == PiEngineSession.EngineState.Busy

    var workspaceEntries by remember { mutableStateOf<List<WorkspaceStore.Entry>>(emptyList()) }
    LaunchedEffect(refreshTick, activeSystem, workspaceState.revision) {
        workspaceEntries = withContext(Dispatchers.IO) { session.workspaceEntries() }
    }
    var projectTrust by remember { mutableStateOf<Map<String, Boolean?>>(emptyMap()) }
    LaunchedEffect(workspaceEntries, workspaceState.revision, engineReady, activeSystem) {
        val access = session.extensionsAccess()
        projectTrust = if (access == null || !engineReady) emptyMap() else access.resources.trustOf(workspaceEntries.map { it.guestPath })
    }

    val workspaceName = WorkspaceChoice.displayName(
        name = workspaceState.name,
        label = workspaceEntries.firstOrNull { it.name == workspaceState.name }?.label,
    )

    val engineDown = engine == null ||
        engine == PiEngineSession.EngineState.Stopped ||
        engine == PiEngineSession.EngineState.Failed

    val canonicalPaths by produceState(
        initialValue = Triple(
            guestRootfs.absolutePath.trimEnd('/'),
            workspace.absolutePath.trimEnd('/'),
            false,
        ),
        key1 = guestRootfs.absolutePath,
        key2 = workspace.absolutePath,
    ) {
        value = withContext(Dispatchers.IO) {
            val r = (runCatching { guestRootfs.canonicalPath }.getOrNull() ?: guestRootfs.absolutePath).trimEnd('/')
            val w = (runCatching { workspace.canonicalPath }.getOrNull() ?: workspace.absolutePath).trimEnd('/')
            Triple(r, w, true)
        }
    }
    val rootfsCanonicalPath = canonicalPaths.first
    val workspaceCanonicalPath = canonicalPaths.second
    val workspaceInRootfs = workspaceCanonicalPath == rootfsCanonicalPath ||
        workspaceCanonicalPath.startsWith("$rootfsCanonicalPath/")
    val homeCrumbs = remember(workspaceCanonicalPath, rootfsCanonicalPath, workspaceInRootfs) {
        val base = if (workspaceInRootfs) rootfsCanonicalPath else ""
        workspaceCanonicalPath.removePrefix(base).trimStart('/').split('/').filter { it.isNotEmpty() }
    }

    // Track user-driven directory navigation so async canonical settlement never clobbers crumbs.
    var userNavigated by remember(workspace.absolutePath) { mutableStateOf(false) }
    var browsingHostFs by remember(workspace.absolutePath) { mutableStateOf(!workspaceInRootfs) }
    var crumbs by remember(workspace.absolutePath) { mutableStateOf(homeCrumbs) }
    LaunchedEffect(workspace.absolutePath, canonicalPaths.third, homeCrumbs, workspaceInRootfs) {
        if (!userNavigated) {
            browsingHostFs = !workspaceInRootfs
            crumbs = homeCrumbs
        }
    }

    val browseRoot = if (browsingHostFs) File("/") else guestRootfs
    var locationSheet by remember { mutableStateOf(false) }
    var changesSheet by remember { mutableStateOf(false) }
    var listing by remember { mutableStateOf<List<WorkspaceEntry>?>(null) }
    var listingError by remember { mutableStateOf<WorkspaceOpen.Failed?>(null) }
    val currentDir = remember(browseRoot, crumbs) {
        crumbs.fold(browseRoot) { dir, segment -> File(dir, segment) }
    }
    val currentCanonicalDirPath = remember(browsingHostFs, rootfsCanonicalPath, crumbs) {
        val prefix = if (browsingHostFs) "" else rootfsCanonicalPath
        if (crumbs.isEmpty()) prefix.ifEmpty { "/" } else "$prefix/${crumbs.joinToString("/")}"
    }
    val currentLogicalPath = remember(crumbs) {
        if (crumbs.isEmpty()) "/" else "/" + crumbs.joinToString("/")
    }
    val insideWorkspace = (browsingHostFs == !workspaceInRootfs) &&
        crumbs.size >= homeCrumbs.size &&
        crumbs.subList(0, homeCrumbs.size) == homeCrumbs
    val atProjectRoot = insideWorkspace && crumbs.size == homeCrumbs.size
    val parentRelative = if (insideWorkspace) crumbs.drop(homeCrumbs.size).joinToString("/") else ""
    val whereLabel = if (insideWorkspace) {
        workspaceName + parentRelative.split('/').filter { it.isNotEmpty() }.joinToString("") { " / $it" }
    } else {
        if (browsingHostFs) currentLogicalPath else GuestWorkspacePath.shortenForDisplay(currentLogicalPath)
    }

    fun navigateTo(hostFs: Boolean, nextCrumbs: List<String>) {
        userNavigated = true
        browsingHostFs = hostFs
        crumbs = nextCrumbs
    }

    fun goHome() {
        userNavigated = false
        browsingHostFs = !workspaceInRootfs
        crumbs = homeCrumbs
    }

    fun jumpToContainer(guestPath: String) {
        navigateTo(
            hostFs = false,
            nextCrumbs = guestPath.trim('/').split('/').filter { it.isNotEmpty() },
        )
    }

    var externalPicker by remember { mutableStateOf(false) }

    fun jumpToPhoneStorage(hostPath: String) {
        if (storageAccessGranted(context)) {
            navigateTo(
                hostFs = true,
                nextCrumbs = hostPath.trim('/').split('/').filter { it.isNotEmpty() },
            )
        } else {
            externalPicker = true
        }
    }

    /** Safely navigates to any real directory [dir] (works across sandbox, search hits, and device storage). */
    fun enterDirectory(dir: File) {
        scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                (runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath).trimEnd('/')
            }
            if (resolved == rootfsCanonicalPath || resolved.startsWith("$rootfsCanonicalPath/")) {
                val rel = resolved.removePrefix(rootfsCanonicalPath).trim('/')
                navigateTo(
                    hostFs = false,
                    nextCrumbs = if (rel.isEmpty()) emptyList() else rel.split('/').filter { it.isNotEmpty() },
                )
            } else {
                navigateTo(
                    hostFs = true,
                    nextCrumbs = resolved.trim('/').split('/').filter { it.isNotEmpty() },
                )
            }
        }
    }

    var listedDir by remember { mutableStateOf<String?>(null) }
    var filterText by remember(currentDir.absolutePath) { mutableStateOf("") }
    var filterOpen by remember(currentDir.absolutePath) { mutableStateOf(false) }
    var selectionMode by remember(currentDir.absolutePath) { mutableStateOf(false) }
    var selectedPaths by remember(currentDir.absolutePath) { mutableStateOf<Set<String>>(emptySet()) }
    var clipboard by remember { mutableStateOf<WorkspaceClipboard?>(null) }
    // The row the user last touched is the only one that carries its overflow
    // affordance. A `⋯` on every row is a column of dots down the right edge that
    // says nothing about any of them; one `⋯` on the row you are on says "this
    // one". Tapping a row still does exactly what it always did — the reveal is
    // additive, and long-press still enters multi-select.
    var focusedKey by remember(currentDir.absolutePath) { mutableStateOf<String?>(null) }

    var searchScopeOrdinal by rememberSaveable { mutableIntStateOf(WorkspaceSearchScope.Folder.ordinal) }
    val searchScope = WorkspaceSearchScope.entries[searchScopeOrdinal.coerceIn(0, WorkspaceSearchScope.entries.lastIndex)]
    var recursiveHits by remember { mutableStateOf<List<WorkspaceEntry>>(emptyList()) }
    var contentHits by remember { mutableStateOf<List<ContentHit>>(emptyList()) }
    var recursiveSearching by remember { mutableStateOf(false) }
    var sortIndex by rememberSaveable { mutableIntStateOf(WorkspaceSort.Newest.ordinal) }
    var sortMenu by remember { mutableStateOf(false) }
    var showIgnored by rememberSaveable { mutableStateOf(false) }
    var hideDotFiles by rememberSaveable { mutableStateOf(false) }
    val sortMode = WorkspaceSort.entries[sortIndex.coerceIn(0, WorkspaceSort.entries.lastIndex)]

    val sortedEntries = remember(listing, sortMode, filterText, searchScope, showIgnored, hideDotFiles) {
        val all = listing.orEmpty().filter { entry ->
            val keepIgnored = showIgnored || !(entry.isDirectory && entry.name in PI_IGNORED_DIRS)
            val keepDot = !hideDotFiles || !entry.name.startsWith(".")
            keepIgnored && keepDot
        }
        val q = filterText.trim()
        val filtered = if (q.isEmpty() || searchScope != WorkspaceSearchScope.Folder) {
            all
        } else {
            all.filter { it.name.contains(q, ignoreCase = true) }
        }
        filtered.sortedWith(sortMode.comparator)
    }

    val searchRoot = if (insideWorkspace) workspace else currentDir
    LaunchedEffect(searchScope, filterText, showIgnored, searchRoot.absolutePath, refreshTick) {
        val q = filterText.trim()
        if (searchScope == WorkspaceSearchScope.Folder || q.isEmpty()) {
            recursiveHits = emptyList()
            contentHits = emptyList()
            recursiveSearching = false
            return@LaunchedEffect
        }
        recursiveSearching = true
        delay(160)
        when (searchScope) {
            WorkspaceSearchScope.Names -> {
                contentHits = emptyList()
                recursiveHits = withContext(Dispatchers.IO) {
                    WorkspaceFiles.searchRecursive(searchRoot, q, includeIgnored = showIgnored, limit = 120)
                }
            }
            WorkspaceSearchScope.Content -> {
                recursiveHits = emptyList()
                contentHits = withContext(Dispatchers.IO) {
                    WorkspaceFiles.searchContent(searchRoot, q, includeIgnored = showIgnored, maxHits = 80)
                }
            }
            WorkspaceSearchScope.Folder -> Unit
        }
        recursiveSearching = false
    }

    LaunchedEffect(refreshTick, currentDir.absolutePath) {
        listingError = null
        val clearJob = if (listedDir != currentDir.absolutePath) {
            launch {
                delay(150)
                if (listedDir != currentDir.absolutePath) listing = null
            }
        } else {
            null
        }
        val result = withContext(Dispatchers.IO) { WorkspaceFiles.list(currentDir) }
        clearJob?.cancel()
        result.fold(
            onSuccess = {
                listing = it
                listedDir = currentDir.absolutePath
            },
            onFailure = { error ->
                listing = emptyList()
                listedDir = currentDir.absolutePath
                listingError = WorkspaceOpen.Failed(
                    reason = tr("这个目录读不到了，可能被重命名或删掉；工作区里别的地方不受影响。", "Unable to read this directory — it may have been renamed or deleted. The rest of the workspace is unaffected."),
                    detail = "${error::class.java.name}: ${error.message}\n  ${currentDir.absolutePath}",
                )
            },
        )
    }

    // Project trust metadata for `.pi Project Config` quick cards & top-bar trust dot.
    var trustLoaded by remember { mutableStateOf(false) }
    var trustTrusted by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(refreshTick, workspaceState.revision, engineReady, activeSystem) {
        if (!engineReady) return@LaunchedEffect
        val r = session.extensionsAccess()?.resources?.trustState()
        val parsed = (r as? app.pi.packages.PiResourceCatalog.Parsed.Ok)?.value
        trustLoaded = parsed != null
        trustTrusted = parsed?.let { if (it.trusted) true else if (it.undecided) null else false }
    }
    val trustMeta = if (!trustLoaded) {
        null
    } else {
        when (trustTrusted) {
            true -> tr("已信任", "Trusted")
            null -> tr("待表态", "Pending")
            false -> tr("未信任", "Untrusted")
        }
    }

    // Session changes projected off the main thread & deduplicated by tool/diff items only so
    // active Chat text/thinking streaming never re-scans or triggers recomposition storms.
    val transcriptSnapshot by remember(session, guestWorkspace) {
        session.state
            .map { s ->
                s.transcript.filter { it is app.pi.protocol.ToolCall || it is app.pi.protocol.ToolDiff }
            }
            .distinctUntilChanged()
            .map { toolItems ->
                val pendingPath = WorkspaceFiles.pendingWrite(toolItems)?.path
                val changedFromSession = WorkspaceFiles.changedFiles(toolItems, guestWorkspace = guestWorkspace)
                val diffs = LinkedHashMap<String, app.pi.protocol.ToolDiff>()
                for (item in toolItems) {
                    if (item is app.pi.protocol.ToolDiff && item.path.isNotEmpty() && item.diffText.isNotBlank()) {
                        diffs[item.path] = item
                    }
                }
                Triple<String?, List<ProjectFile>, Map<String, app.pi.protocol.ToolDiff>>(
                    pendingPath,
                    changedFromSession,
                    diffs,
                )
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }.collectAsStateWithLifecycle(
        initialValue = Triple<String?, List<ProjectFile>, Map<String, app.pi.protocol.ToolDiff>>(
            null,
            emptyList(),
            emptyMap(),
        ),
    )
    val pendingWritePath = transcriptSnapshot.first
    val sessionChangedFiles = transcriptSnapshot.second
    val diffsByPath = transcriptSnapshot.third
    var localEdits by remember { mutableStateOf<Set<String>>(emptySet()) }
    val changed = remember(sessionChangedFiles, localEdits) {
        if (localEdits.isEmpty()) {
            sessionChangedFiles
        } else {
            val existing = sessionChangedFiles.mapTo(HashSet(sessionChangedFiles.size)) { it.path }
            val extras = localEdits.filter { it !in existing }.map { path ->
                ProjectFile(
                    path = path,
                    action = ProjectFileAction.Edited,
                    at = System.currentTimeMillis(),
                    added = 0,
                    removed = 0,
                )
            }
            if (extras.isEmpty()) sessionChangedFiles else (sessionChangedFiles + extras).sortedByDescending { it.at }
        }
    }
    val sessionChangedCount = if (engineDown) 0 else {
        changed.size + (if (pendingWritePath != null && changed.none { it.path == pendingWritePath }) 1 else 0)
    }
    val changedPaths = remember(changed, engineDown) {
        if (engineDown) emptyList() else changed.map { it.path }
    }

    // Sheet / dialog states
    var viewer by remember { mutableStateOf<WorkspaceViewerTarget?>(null) }
    var menuFor by remember { mutableStateOf<WorkspaceMenuTarget?>(null) }
    var rootSheet by remember { mutableStateOf(false) }
    var newSheet by remember { mutableStateOf(false) }
    var inputDialog by remember { mutableStateOf<WorkspaceInputDialog?>(null) }
    var deleteFor by remember { mutableStateOf<WorkspaceMenuTarget?>(null) }
    var batchDeleteConfirm by remember { mutableStateOf<List<File>?>(null) }
    var propertiesFor by remember { mutableStateOf<File?>(null) }
    var snack by remember { mutableStateOf<WorkspaceSnack?>(null) }
    var workspaceMenuFor by remember { mutableStateOf<WorkspaceStore.Entry?>(null) }
    var workspaceDelete by remember { mutableStateOf<WorkspaceStore.Preview.Ok?>(null) }
    var workspaceInterrupt by remember { mutableStateOf<WorkspaceStore.Entry?>(null) }

    var viewerDirty by remember { mutableStateOf(false) }
    var pendingFileSwitch by remember { mutableStateOf<PendingOpenFile?>(null) }

    // Predictable gesture Back: open file (wide only, handled by embedded WorkspaceViewer when dirty)
    // -> multi-select -> search -> step up folder -> home -> exit to Chat.
    val projectBack = rememberPiPredictiveBackState()
    LaunchedEffect(atProjectRoot, crumbs.size, filterOpen, selectionMode, viewer) {
        projectBack.resetImmediate()
    }
    fun popProjectLevel() {
        when {
            twoPane && viewer != null && !viewerDirty -> viewer = null
            selectionMode -> {
                selectionMode = false
                selectedPaths = emptySet()
            }
            filterOpen -> {
                filterOpen = false
                filterText = ""
            }
            atProjectRoot -> onBack()
            crumbs.isNotEmpty() -> navigateTo(browsingHostFs, crumbs.dropLast(1))
            else -> goHome()
        }
    }
    val hasInternalBack = (twoPane && viewer != null && !viewerDirty) ||
        selectionMode ||
        filterOpen ||
        !atProjectRoot
    PredictiveBackHandler(enabled = hasInternalBack) { progress ->
        try {
            projectBack.handle(progress, onCommit = ::popProjectLevel)
        } catch (_: CancellationException) {
            scope.launch { projectBack.animateBackToRest() }
        }
    }

    fun say(text: String, tone: StateTone = StateTone.Muted) {
        snack = WorkspaceSnack(text, tone)
    }

    fun pasteClipboard() {
        val clip = clipboard ?: return
        val destDir = currentDir
        scope.launch {
            var okCount = 0
            var firstErr: String? = null
            withContext(Dispatchers.IO) {
                for (src in clip.files) {
                    val res = when (clip.mode) {
                        WorkspaceClipboardMode.Copy -> WorkspaceFiles.copyTo(src, destDir)
                        WorkspaceClipboardMode.Cut -> WorkspaceFiles.moveTo(src, destDir)
                    }
                    res.fold(
                        onSuccess = { okCount++ },
                        onFailure = { if (firstErr == null) firstErr = it.message ?: it::class.java.simpleName },
                    )
                }
            }
            if (okCount > 0) {
                refreshTick++
                if (clip.mode == WorkspaceClipboardMode.Cut && firstErr == null) {
                    clipboard = null
                }
                val verb = if (clip.mode == WorkspaceClipboardMode.Copy) tr("复制", "Copied") else tr("移动", "Moved")
                say(
                    if (firstErr == null) {
                        tr("已$verb $okCount 项到当前目录", "$verb $okCount ${if (okCount == 1) "item" else "items"} here")
                    } else {
                        tr("已$verb $okCount 项，部分失败：$firstErr", "$verb $okCount, some failed: $firstErr")
                    },
                    if (firstErr == null) StateTone.Muted else StateTone.Warning,
                )
            } else if (firstErr != null) {
                say(tr("粘贴失败：$firstErr", "Paste failed: $firstErr"), StateTone.Error)
            }
        }
    }

    val importFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val destDir = currentDir
        scope.launch {
            val (count, err) = withContext(Dispatchers.IO) {
                importWorkspaceUris(context, destDir, uris)
            }
            if (count > 0) {
                refreshTick++
                say(
                    if (err == null) {
                        tr("已导入 $count 个文件到当前目录", if (count == 1) "Imported 1 file" else "Imported $count files")
                    } else {
                        tr("已导入 $count 个文件，部分失败：$err", "Imported $count, some failed: $err")
                    },
                    if (err == null) StateTone.Muted else StateTone.Warning,
                )
            } else if (err != null) {
                say(tr("导入失败：$err", "Import failed: $err"), StateTone.Error)
            }
        }
    }

    LaunchedEffect(snack) {
        if (snack != null) {
            delay(2600)
            snack = null
        }
    }

    fun resolveSession(raw: String, guestWorkspace: String): WorkspaceSessionFile? {
        val rootfsCanonical = runCatching { guestRootfs.canonicalFile }.getOrDefault(guestRootfs.absoluteFile)
        val workspaceCanonical = runCatching { workspace.canonicalFile }.getOrDefault(workspace.absoluteFile)
        fun isUnder(file: File, base: File): Boolean {
            val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
            return target.path == base.path || target.path.startsWith(base.path + File.separator)
        }
        fun allowed(file: File): File? {
            val target = runCatching { file.canonicalFile }.getOrNull() ?: return null
            if (isUnder(target, workspaceCanonical) || isUnder(target, rootfsCanonical)) return target
            if (target.path.startsWith("/storage/") || target.path.startsWith("/sdcard/")) return target
            return null
        }
        val relative = WorkspaceFiles.workspaceRelative(raw, guestWorkspace)
        if (relative.isNotEmpty()) {
            val candidate = allowed(File(workspace, relative))
            if (candidate != null && candidate.exists()) return WorkspaceSessionFile(candidate, relative)
        }
        if (raw.startsWith("/")) {
            if (raw.startsWith("/storage/") || raw.startsWith("/sdcard/")) {
                val direct = allowed(File(raw))
                if (direct != null && direct.exists()) {
                    return WorkspaceSessionFile(direct, workspaceDisplayPath(workspace, direct, guestRootfs))
                }
            }
            val guest = raw.trimStart('/')
            if (guest.isNotEmpty()) {
                val candidate = allowed(File(guestRootfs, guest))
                if (candidate != null && candidate.exists()) return WorkspaceSessionFile(candidate, raw)
            }
        }
        return null
    }

    fun loadViewerTarget(
        path: String,
        file: File,
        startInEdit: Boolean = false,
        initialLine: Int? = null,
    ) {
        scope.launch {
            viewerDirty = false
            viewer = withContext(Dispatchers.IO) {
                WorkspaceViewerTarget(
                    relativePath = path,
                    file = file,
                    kind = WorkspaceFiles.kindOf(file, sniffContent = true),
                    sizeBytes = if (file.isFile) file.length() else 0L,
                    modifiedAt = file.lastModified(),
                    editable = true,
                    startInEdit = startInEdit,
                    initialLine = initialLine,
                )
            }
        }
    }

    fun openRelative(
        path: String,
        file: File,
        startInEdit: Boolean = false,
        initialLine: Int? = null,
    ) {
        if (twoPane && viewer != null && viewerDirty && viewer?.file?.absolutePath != file.absolutePath) {
            pendingFileSwitch = PendingOpenFile(path, file, startInEdit, initialLine)
            return
        }
        loadViewerTarget(path, file, startInEdit, initialLine)
    }

    fun runFileOp(what: String, onDone: ((Boolean) -> Unit)? = null, block: () -> Result<*>) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { block() }
            result.fold(
                onSuccess = {
                    say(what)
                    refreshTick++
                    onDone?.invoke(true)
                },
                onFailure = { error ->
                    say(
                        tr("操作失败：", "Operation failed: ") + (error.message ?: error::class.java.simpleName),
                        StateTone.Error,
                    )
                    onDone?.invoke(false)
                },
            )
        }
    }

    // ------------------------------------------------------ Project-level ops ----

    fun switchWorkspaceTo(entry: WorkspaceStore.Entry) {
        session.viewModelScope.launch {
            when (session.switchWorkspace(entry.name, allowInterrupt = true)) {
                is WorkspaceSwitch.Ok -> {
                    userNavigated = false
                    localEdits = emptySet()
                    refreshTick++
                }
                is WorkspaceSwitch.AlreadyCurrent -> say(tr("已经在这个项目里。", "Already in this project."))
                is WorkspaceSwitch.Refused -> Unit
                is WorkspaceSwitch.Failed -> Unit
            }
        }
    }

    fun openDirectoryAsProject(dir: File) {
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { session.registerProjectDirectory(dir) }) {
                is WorkspaceStore.Create.Ok -> {
                    val entry = result.entry
                    refreshTick++
                    when (
                        WorkspaceChoice.decidePick(
                            isCurrent = entry.isCurrent,
                            turnRunning = session.wouldInterruptTurn(),
                            available = entry.available,
                        )
                    ) {
                        WorkspaceChoice.Pick.AlreadyHere -> say(tr("已经在这个项目里。", "Already in this project."))
                        WorkspaceChoice.Pick.ConfirmInterrupt -> workspaceInterrupt = entry
                        WorkspaceChoice.Pick.Switch -> {
                            say(tr("已切换项目 · ${entry.displayName}", "Switched to project · ${entry.displayName}"))
                            switchWorkspaceTo(entry)
                        }
                        WorkspaceChoice.Pick.Unavailable ->
                            say(tr("目录「${entry.displayName}」当前不可读。", "Folder \"${entry.displayName}\" is currently unreadable."), StateTone.Warning)
                    }
                }
                is WorkspaceStore.Create.Failed -> say(result.message, StateTone.Warning)
            }
        }
    }

    fun createNewWorkspace(dirName: String) {
        val clean = dirName.trim()
        if (clean.isEmpty()) return
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { session.createWorkspace(clean) }) {
                is WorkspaceStore.Create.Ok -> {
                    val entry = result.entry
                    say(tr("已新建项目 · ${entry.displayName}", "Created project · ${entry.displayName}"))
                    refreshTick++
                    when (
                        WorkspaceChoice.decidePick(
                            isCurrent = entry.isCurrent,
                            turnRunning = session.wouldInterruptTurn(),
                            available = entry.available,
                        )
                    ) {
                        WorkspaceChoice.Pick.Switch -> switchWorkspaceTo(entry)
                        WorkspaceChoice.Pick.ConfirmInterrupt -> workspaceInterrupt = entry
                        else -> rootSheet = true
                    }
                }
                is WorkspaceStore.Create.Failed -> say(result.message, StateTone.Warning)
            }
        }
    }

    fun renameWorkspaceTo(name: String, label: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { session.renameWorkspace(name, label) }
            when (result) {
                is WorkspaceStore.Rename.Ok -> {
                    say(tr("已重命名项目 · ${result.entry.displayName}", "Renamed project · ${result.entry.displayName}"))
                    refreshTick++
                }
                is WorkspaceStore.Rename.Failed -> say(result.message, StateTone.Warning)
            }
        }
    }

    fun previewWorkspaceDeleteFor(entry: WorkspaceStore.Entry) {
        scope.launch {
            val preview = withContext(Dispatchers.IO) { session.previewWorkspaceDelete(entry.name) }
            when (preview) {
                is WorkspaceStore.Preview.Ok -> workspaceDelete = preview
                is WorkspaceStore.Preview.Refused -> say(preview.message, StateTone.Warning)
            }
        }
    }

    fun deleteWorkspaceNow(preview: WorkspaceStore.Preview.Ok) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { session.deleteWorkspace(preview.confirmation) }
            when (result) {
                is WorkspaceStore.Delete.Ok -> {
                    val doneText = if (preview.target.removesFiles) {
                        tr("已删除项目 · ${preview.target.label}（${result.files} 个文件）", "Deleted project · ${preview.target.label} (${result.files} ${if (result.files == 1) "file" else "files"})")
                    } else {
                        tr("已从项目列表移除 · ${preview.target.label}", "Removed from projects · ${preview.target.label}")
                    }
                    say(doneText)
                    refreshTick++
                }
                is WorkspaceStore.Delete.Refused -> say(result.message, StateTone.Error)
                is WorkspaceStore.Delete.Failed -> say(result.message, StateTone.Error)
            }
        }
    }

    fun useExternalDirectory(path: String) {
        scope.launch {
            val app = context.applicationContext ?: context
            when (val result = withContext(Dispatchers.IO) { WorkspaceStore.registerExternal(app, path) }) {
                is WorkspaceStore.Create.Ok -> {
                    val entry = result.entry
                    say(tr("已打开项目 · ${entry.displayName}", "Opened project · ${entry.displayName}"))
                    refreshTick++
                    when (
                        WorkspaceChoice.decidePick(
                            isCurrent = entry.isCurrent,
                            turnRunning = session.wouldInterruptTurn(),
                            available = entry.available,
                        )
                    ) {
                        WorkspaceChoice.Pick.Unavailable ->
                            say(tr("「${entry.displayName}」现在读不到，已登记但未切换。", "\"${entry.displayName}\" is currently unreadable; registered without switching."), StateTone.Warning)

                        WorkspaceChoice.Pick.AlreadyHere -> Unit
                        WorkspaceChoice.Pick.ConfirmInterrupt -> workspaceInterrupt = entry
                        WorkspaceChoice.Pick.Switch -> switchWorkspaceTo(entry)
                    }
                }

                is WorkspaceStore.Create.Failed -> say(result.message, StateTone.Warning)
            }
        }
    }

    val listState = rememberLazyListState()
    val scrolled by remember(listState) {
        computedStateOf { listState.canScrollBackward }
    }

    // 文件查看器：Compact 下仍是原来那个全屏 Dialog；宽屏下内嵌进右栏（`embedded`）。
    val viewerFor: @Composable (WorkspaceViewerTarget, Boolean) -> Unit = { target, embedded ->
        WorkspaceViewer(
            target = target,
            onClose = { viewer = null },
            onMessage = { say(it) },
            onSaved = { path ->
                localEdits = localEdits + path
                refreshTick++
            },
            onMention = {
                viewer = null
                val token = app.pi.ui.chat.PiFileMentions.buildCompletionValue(
                    target.relativePath,
                    quoted = false,
                )
                val draft = session.composerDraft.text
                draft.value = if (draft.value.isBlank()) "$token " else draft.value.trimEnd() + " $token "
                session.requestNav(NavRequest.Chat)
            },
            onMore = {
                menuFor = menuTargetFor(
                    path = target.relativePath,
                    file = target.file,
                    fromSession = false,
                    knownKind = target.kind,
                    knownSize = target.sizeBytes,
                    knownModifiedAt = target.modifiedAt,
                )
            },
            onExtracted = { refreshTick++ },
            embedded = embedded,
            onDirtyChange = { viewerDirty = it },
        )
    }

    // 列表 pane = 现有文件树。Compact 下它拿到 `fillMaxSize()`，与现在逐像素一致；
    // 宽屏下它是 `PiTwoPane` 左栏（固定宽），查看器是右栏，两者各自滚动。
    val filesPane: @Composable (Modifier) -> Unit = { pane ->
        Column(pane.settingsPageTopInset(contentPadding)) {
            val currentEntry = remember(workspaceEntries, workspaceState.name) {
                workspaceEntries.firstOrNull { it.name == workspaceState.name }
            }
            val activeGuestPath = currentEntry?.guestPath ?: workspaceState.guestPath
            val prettyProjectPath = remember(activeGuestPath) {
                GuestWorkspacePath.shortenForDisplay(activeGuestPath)
            }
            PiTopBar(
                onBack = onBack,
                scrolled = false,
                titleContent = {
                    ProjectTopBarSwitcher(
                        workspaceName = workspaceName,
                        relativePath = prettyProjectPath,
                        isExternal = currentEntry?.external == true || workspaceState.isExternal,
                        trustLabel = trustMeta,
                        trustTrusted = trustTrusted,
                        onSwitchProject = { rootSheet = true },
                    )
                },
                actions = {
                    PiTopBarIcon(
                        onClick = {
                            val targetGuestCwd = when {
                                insideWorkspace -> if (parentRelative.isEmpty()) {
                                    guestWorkspace
                                } else {
                                    guestWorkspace.trimEnd('/') + "/" + parentRelative
                                }
                                !browsingHostFs -> currentLogicalPath
                                else -> currentDir.absolutePath
                            }
                            session.requestNav(NavRequest.TerminalAt(targetGuestCwd))
                        },
                        contentDescription = tr("在当前目录打开终端", "Open terminal here"),
                        icon = PiIcons.Terminal,
                    )
                    PiTopBarIcon(
                        onClick = { newSheet = true },
                        contentDescription = tr("新建文件或文件夹", "New file or folder"),
                        icon = PiIcons.Add,
                    )
                    PiTopBarIcon(
                        onClick = { refreshTick++ },
                        contentDescription = tr("刷新当前目录", "Refresh folder"),
                        icon = PiIcons.Refresh,
                    )
                },
            )

            val canUseHereAsProject by produceState(
                initialValue = false,
                key1 = currentDir.absolutePath,
                key2 = atProjectRoot,
                key3 = browsingHostFs,
            ) {
                value = if (atProjectRoot) {
                    false
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            currentDir.isDirectory && currentDir.canWrite() &&
                                currentDir.absolutePath != "/" &&
                                currentDir.canonicalPath != rootfsCanonicalPath
                        }.getOrDefault(false)
                    }
                }
            }
            val locationPillLabel = when {
                browsingHostFs -> "SD"
                crumbs.firstOrNull() == "root" -> "~"
                else -> "/"
            }
            WorkspacePathBar(
                workspaceName = workspaceName,
                inside = insideWorkspace,
                homeSize = homeCrumbs.size,
                crumbs = crumbs,
                rootLabel = if (browsingHostFs) tr("设备 /", "Device /") else ROOTFS_CRUMB_LABEL,
                locationLabel = locationPillLabel,
                canSetAsProject = canUseHereAsProject,
                scrolled = scrolled,
                onUp = { if (crumbs.isNotEmpty()) navigateTo(browsingHostFs, crumbs.dropLast(1)) },
                onOpenLocations = { locationSheet = true },
                onHome = { goHome() },
                onGo = { index -> navigateTo(browsingHostFs, crumbs.take(index)) },
                onSetAsProject = {
                    if (browsingHostFs) {
                        useExternalDirectory(currentDir.absolutePath)
                    } else {
                        openDirectoryAsProject(currentDir)
                    }
                },
            )

            val hasFloatingDock = selectionMode || clipboard != null
            val filtering = filterOpen || filterText.isNotEmpty()
            val isNamesSearchActive = searchScope == WorkspaceSearchScope.Names && filterText.isNotBlank()
            val isContentSearchActive = searchScope == WorkspaceSearchScope.Content && filterText.isNotBlank()
            val selectableFiles = remember(isNamesSearchActive, recursiveHits, sortedEntries, searchRoot.absolutePath, currentDir.absolutePath) {
                if (isNamesSearchActive) {
                    recursiveHits.map { File(searchRoot, it.path) }
                } else {
                    sortedEntries.map { File(currentDir, it.name) }
                }
            }
            val allSelected = selectableFiles.isNotEmpty() && selectableFiles.all { it.absolutePath in selectedPaths }

            LazyColumn(
                state = listState,
                cacheWindow = remember {
                    androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(
                        aheadFraction = 0.5f,
                        behindFraction = 0.2f,
                    )
                },
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    bottom = contentPadding.calculateBottomPadding() +
                        PiSpacing.scrollBottom +
                        if (hasFloatingDock) 76.dp else 0.dp,
                ),
            ) {
                if (engineDown) {
                    item(key = "engine-down-notice", contentType = "notice") {
                        WsNotice(
                            text = tr("引擎未运行：文件仍可直接浏览、编辑与新建。", "Engine is not running: you can still browse, edit, and create files."),
                            tone = StateTone.Warning,
                            glyph = "!",
                        )
                    }
                }
                workspaceState.note?.let { note ->
                    item(key = "workspace-note", contentType = "notice") { WsNotice(text = note, tone = StateTone.Warning, glyph = "!") }
                }

                item(key = "files-bar", contentType = "toolbar") {
                    WorkspaceInlineSearchSortBar(
                        fileCount = when {
                            listingError != null -> null
                            isContentSearchActive -> contentHits.size
                            isNamesSearchActive -> recursiveHits.size
                            else -> sortedEntries.size
                        },
                        changedCount = sessionChangedCount,
                        onOpenChanges = { changesSheet = true },
                        sortMode = sortMode,
                        sortMenuExpanded = sortMenu,
                        onSortMenuToggle = { sortMenu = it },
                        onSelectSort = { sortIndex = it.ordinal },
                        showIgnored = showIgnored,
                        onToggleIgnored = { showIgnored = !showIgnored },
                        hideDotFiles = hideDotFiles,
                        onToggleDotFiles = { hideDotFiles = !hideDotFiles },
                        filterOpen = filterOpen,
                        filterActive = filterText.isNotEmpty(),
                        onToggleFilter = {
                            filterOpen = !filterOpen
                            if (!filterOpen) filterText = ""
                        },
                        selectionMode = selectionMode,
                        selectedCount = selectedPaths.size,
                        allSelected = allSelected,
                        onToggleSelectionMode = if (isContentSearchActive) {
                            null
                        } else {
                            {
                                selectionMode = !selectionMode
                                if (!selectionMode) selectedPaths = emptySet()
                            }
                        },
                        onSelectAll = {
                            selectedPaths = if (allSelected) {
                                emptySet()
                            } else {
                                selectableFiles.map { it.absolutePath }.toSet()
                            }
                        },
                    )
                }

                val error = listingError
                val entries = listing
                if (error != null) {
                    item(key = "dir-error", contentType = "dir_error") {
                        WsErrBlock(
                            title = tr("读不到这个目录", "Unable to Read Directory"),
                            message = error.reason,
                            detail = error.detail,
                            actions = {
                                WsErrAction(tr("重试", "Retry")) { refreshTick++ }
                                WsErrAction(tr("回到项目根目录", "Back to Project Root")) { goHome() }
                            },
                        )
                    }
                } else if (entries == null) {
                    item(key = "dir-loading", contentType = "dir_skeleton") {
                        val shimmer = rememberPiShimmerPhase()
                        PiCardGroupRow(
                            position = PiCardGroupPosition.Single,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                            lightweight = true,
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                PiSkeletonListRow(phase = shimmer, titleFraction = 0.56f, subtitleFraction = 0.34f)
                                PiSkeletonListRow(phase = shimmer, titleFraction = 0.68f, subtitleFraction = 0.40f)
                                PiSkeletonListRow(phase = shimmer, titleFraction = 0.46f, subtitleFraction = 0.28f)
                            }
                        }
                    }
                } else if (entries.isEmpty()) {
                    item(key = "dir-empty", contentType = "dir_empty") {
                        PiCardGroupRow(
                            position = PiCardGroupPosition.Single,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                            lightweight = true,
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = WS_EMPTY_DIR_INSET,
                                        end = WS_EMPTY_DIR_INSET,
                                        top = WS_EMPTY_DIR_TOP,
                                        bottom = WS_EMPTY_DIR_BOTTOM,
                                    ),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    PiIcons.Folder,
                                    contentDescription = null,
                                    modifier = Modifier.size(36.dp),
                                    tint = PiTheme.palette.muted.copy(alpha = 0.45f),
                                )
                                Text(
                                    tr("这个目录是空的", "This folder is empty"),
                                    modifier = Modifier.padding(top = 8.dp),
                                    style = PiTheme.text.meta,
                                    color = PiTheme.palette.muted,
                                )
                                Spacer(Modifier.height(WS_EMPTY_DIR_BUTTON_GAP))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    WsChip(
                                        text = tr("新建文件", "New File"),
                                        glyphIcon = PiIcons.Add,
                                        solid = true,
                                        onClick = {
                                            inputDialog = WorkspaceInputDialog(
                                                kind = WorkspaceInputKind.NewFile,
                                                title = tr("新建文件", "New File"),
                                                where = whereLabel,
                                                relativeParent = parentRelative,
                                                absoluteParent = currentDir,
                                                initial = "",
                                            )
                                        },
                                    )
                                    WsChip(
                                        text = tr("导入文件", "Import"),
                                        glyphIcon = PiIcons.Upload,
                                        solid = false,
                                        onClick = { importFilesLauncher.launch(arrayOf("*/*")) },
                                    )
                                }
                                Text(
                                    tr("也可以从右上「+」里建文件夹或导入文件。", "You can also create folders or import files from \"+\" above."),
                                    modifier = Modifier.padding(top = WS_EMPTY_DIR_HINT_GAP),
                                    style = PiTheme.text.meta,
                                    color = PiTheme.palette.muted,
                                )
                            }
                        }
                    }
                } else {
                    if (filtering) {
                        item(key = "entry-filter", contentType = "filter") {
                            WorkspaceFilterField(
                                value = filterText,
                                onChange = { filterText = it },
                                searchScope = searchScope,
                                onSelectScope = { nextScope ->
                                    searchScopeOrdinal = nextScope.ordinal
                                    if (selectionMode) {
                                        selectionMode = false
                                        selectedPaths = emptySet()
                                    }
                                },
                            )
                        }
                    }

                    if (isContentSearchActive) {
                        if (recursiveSearching) {
                            item(key = "entry-content-loading", contentType = "search_skeleton") {
                                val shimmer = rememberPiShimmerPhase()
                                PiCardGroupRow(
                                    position = PiCardGroupPosition.Single,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                                    lightweight = true,
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Column(Modifier.fillMaxWidth()) {
                                        PiSkeletonListRow(phase = shimmer, titleFraction = 0.62f, subtitleFraction = 0.44f)
                                        PiSkeletonListRow(phase = shimmer, titleFraction = 0.50f, subtitleFraction = 0.36f)
                                    }
                                }
                            }
                        } else if (contentHits.isEmpty()) {
                            item(key = "entry-content-empty", contentType = "empty_msg") {
                                Text(
                                    tr("没有包含「${filterText.trim()}」的文本内容。", "No file contents matching \"${filterText.trim()}\"."),
                                    modifier = Modifier.padding(
                                        horizontal = PiSettingsMetrics.pageHorizontal,
                                        vertical = 16.dp,
                                    ),
                                    style = PiTheme.text.meta,
                                    color = PiTheme.palette.muted,
                                )
                            }
                        } else {
                            contentHits.forEachIndexed { index, hit ->
                                item(key = "hit:${hit.path}:${hit.lineNumber}:$index", contentType = "content_hit") {
                                    Box(Modifier.animateItem()) {
                                        val hitFile = File(searchRoot, hit.path)
                                        val hitCanonical = if (insideWorkspace) {
                                            "$workspaceCanonicalPath/${hit.path}"
                                        } else {
                                            "${currentCanonicalDirPath.trimEnd('/')}/${hit.path}"
                                        }
                                        val displayPath = remember(workspaceCanonicalPath, rootfsCanonicalPath, hitCanonical) {
                                            workspaceDisplayPathFast(workspaceCanonicalPath, rootfsCanonicalPath, hitCanonical)
                                        }
                                        PiCardGroupRow(
                                            position = PiCardGroupPosition.of(index, (contentHits.lastIndex) + 1),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                                                .padding(top = if (index > 0) PiCardGroupMetrics.itemGap else 0.dp),
                                            lightweight = true,
                                            contentPadding = PaddingValues(0.dp),
                                        ) {
                                            ContentSearchHitRow(
                                                hit = hit,
                                                menuRevealed = focusedKey == "hit:${hit.path}:${hit.lineNumber}:$index",
                                                onOpen = {
                                                    focusedKey = "hit:${hit.path}:${hit.lineNumber}:$index"
                                                    openRelative(displayPath, hitFile, initialLine = hit.lineNumber)
                                                },
                                                onMenu = {
                                                    menuFor = menuTargetFor(
                                                        path = displayPath,
                                                        file = hitFile,
                                                        fromSession = false,
                                                        knownKind = hit.entry.kind,
                                                        knownSize = hit.entry.sizeBytes,
                                                        knownModifiedAt = hit.entry.modifiedAt,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val shown = if (isNamesSearchActive) recursiveHits else sortedEntries
                        if (isNamesSearchActive && recursiveSearching) {
                            item(key = "entry-recursive-loading", contentType = "search_skeleton") {
                                val shimmer = rememberPiShimmerPhase()
                                PiCardGroupRow(
                                    position = PiCardGroupPosition.Single,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                                    lightweight = true,
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Column(Modifier.fillMaxWidth()) {
                                        PiSkeletonListRow(phase = shimmer, titleFraction = 0.58f, subtitleFraction = 0.36f)
                                        PiSkeletonListRow(phase = shimmer, titleFraction = 0.46f, subtitleFraction = 0.30f)
                                    }
                                }
                            }
                        } else if (shown.isEmpty()) {
                            item(key = "entry-filter-empty", contentType = "empty_msg") {
                                Text(
                                    tr("没有名字里带「${filterText.trim()}」的项。", "No items matching \"${filterText.trim()}\"."),
                                    modifier = Modifier.padding(
                                        horizontal = PiSettingsMetrics.pageHorizontal,
                                        vertical = 16.dp,
                                    ),
                                    style = PiTheme.text.meta,
                                    color = PiTheme.palette.muted,
                                )
                            }
                        }
                        shown.forEachIndexed { index, entry ->
                            val itemKey = if (isNamesSearchActive) "rec:${entry.path}" else "entry:${entry.path}"
                            item(key = itemKey, contentType = "file_entry") {
                                Box(Modifier.animateItem()) {
                                    val entryFile = if (isNamesSearchActive) File(searchRoot, entry.path) else File(currentDir, entry.name)
                                    val entryCanonical = remember(isNamesSearchActive, insideWorkspace, workspaceCanonicalPath, currentCanonicalDirPath, entry.path, entry.name) {
                                        if (isNamesSearchActive) {
                                            val base = if (insideWorkspace) workspaceCanonicalPath else currentCanonicalDirPath
                                            if (base == "/") "/${entry.path}" else "$base/${entry.path}"
                                        } else {
                                            if (currentCanonicalDirPath == "/") "/${entry.name}" else "$currentCanonicalDirPath/${entry.name}"
                                        }
                                    }
                                    val displayPath = remember(workspaceCanonicalPath, rootfsCanonicalPath, entryCanonical) {
                                        workspaceDisplayPathFast(workspaceCanonicalPath, rootfsCanonicalPath, entryCanonical)
                                    }
                                    val entryRelative = remember(entryCanonical, workspaceCanonicalPath) {
                                        val prefix = "$workspaceCanonicalPath/"
                                        if (entryCanonical.startsWith(prefix)) entryCanonical.removePrefix(prefix) else null
                                    }
                                    val matched = if (engineDown || entryRelative == null) {
                                        null
                                    } else {
                                        changedPaths.firstOrNull {
                                            WorkspaceFiles.sameFile(entryRelative, it, guestWorkspace)
                                        }
                                    }
                                    val entryDiff = matched?.let { path ->
                                        diffsByPath[path] ?: diffsByPath.entries.lastOrNull { (k, _) ->
                                            WorkspaceFiles.sameFile(k, path, guestWorkspace)
                                        }?.value
                                    }
                                    val isSelected = entryFile.absolutePath in selectedPaths
                                    PiCardGroupRow(
                                        position = PiCardGroupPosition.of(index, (shown.lastIndex) + 1),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                                            .padding(top = if (index > 0) PiCardGroupMetrics.itemGap else 0.dp),
                                        lightweight = true,
                                        contentPadding = PaddingValues(0.dp),
                                    ) {
                                        WorkspaceEntryRow(
                                            entry = entry,
                                            sessionChanged = matched,
                                            diff = entryDiff,
                                            subtitlePrefix = if (isNamesSearchActive) entry.path.substringBeforeLast('/', "").ifEmpty { null } else null,
                                            selectionMode = selectionMode,
                                            selected = isSelected,
                                            menuRevealed = focusedKey == itemKey,
                                            onOpen = {
                                                focusedKey = itemKey
                                                if (selectionMode) {
                                                    selectedPaths = if (isSelected) {
                                                        selectedPaths - entryFile.absolutePath
                                                    } else {
                                                        selectedPaths + entryFile.absolutePath
                                                    }
                                                } else if (entry.isDirectory) {
                                                    if (isNamesSearchActive) {
                                                        filterText = ""
                                                        filterOpen = false
                                                        enterDirectory(entryFile)
                                                    } else {
                                                        navigateTo(browsingHostFs, crumbs + entry.name)
                                                    }
                                                } else {
                                                    openRelative(displayPath, entryFile)
                                                }
                                            },
                                            onMenu = {
                                                menuFor = menuTargetFor(
                                                    path = displayPath,
                                                    file = entryFile,
                                                    fromSession = false,
                                                    knownKind = entry.kind,
                                                    knownSize = entry.sizeBytes,
                                                    knownModifiedAt = entry.modifiedAt,
                                                )
                                            },
                                            onLongPress = {
                                                selectionMode = true
                                                selectedPaths = selectedPaths + entryFile.absolutePath
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        val foldedAway = if (showIgnored) 0 else entries.count { it.isDirectory && it.name in PI_IGNORED_DIRS }
                        if (foldedAway > 0 && filterText.isBlank()) {
                            item(key = "folded-ignored", contentType = "folded_footer") {
                                Spacer(Modifier.height(8.dp))
                                PiCardGroupRow(
                                    position = PiCardGroupPosition.Single,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                                    lightweight = true,
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    WsRow(
                                        title = tr("已收起 $foldedAway 项（.git / node_modules）", "$foldedAway hidden (.git / node_modules)"),
                                        trail = { Text(tr("显示", "Show"), style = PiTheme.text.meta, color = PiTheme.palette.accent) },
                                        onClick = { showIgnored = true },
                                    )
                                }
                            }
                        }
                    }
                }

                // Show `.pi Project Config` quick cards ONLY at the project root (never in subfolders or SD storage).
                if (atProjectRoot && !filtering) {
                    item(key = "resources-footer", contentType = "resources_footer") {
                        WsSectionHeader(label = tr(".pi 项目配置", ".pi Project Config"))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ProjectConfigQuickCard(
                                title = tr("扩展与资源", "Resources"),
                                subtitle = trustMeta ?: tr(".pi 技能、扩展与信任", "Skills, extensions & trust"),
                                icon = PiIcons.Extension,
                                modifier = Modifier.weight(1f),
                                tone = PiTheme.palette.accent,
                                onClick = { session.requestNav(NavRequest.SettingsFocus("hub:resources:project")) },
                            )
                            ProjectConfigQuickCard(
                                title = tr("系统提示词", "System Prompt"),
                                subtitle = tr("AGENTS.md / SYSTEM.md", "AGENTS.md / SYSTEM.md"),
                                icon = PiIcons.FileText,
                                modifier = Modifier.weight(1f),
                                onClick = { session.requestNav(NavRequest.SettingsFocus("hub:prompts")) },
                            )
                        }
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().piPredictiveBackTransform(projectBack)) {
        if (twoPane) {
            PiTwoPane(
                showDetail = viewer != null,
                list = { pane -> filesPane(pane) },
                detail = { pane ->
                    Box(pane.settingsPageTopInset(contentPadding)) {
                        val openTarget = viewer
                        if (openTarget != null) {
                            viewerFor(openTarget, true)
                        } else {
                            PiTwoPaneEmptyDetail(
                                scene = PiIllustrationScene.Project,
                                title = tr("选择文件以预览或编辑", "Select a file to view or edit"),
                                subtitle = tr(
                                    "从左侧目录点击任意文件，支持语法高亮、Markdown/HTML 预览与实时编辑。",
                                    "Pick any file on the left for syntax highlighting, Markdown/HTML preview, and editing.",
                                ),
                            )
                        }
                    }
                },
            )
        } else {
            filesPane(Modifier.fillMaxSize())
        }

        val dockBottomPadding = contentPadding.calculateBottomPadding() + 10.dp
        if (selectionMode) {
            val selectedFiles = remember(selectedPaths) { selectedPaths.map(::File) }
            WorkspaceBatchActionBar(
                selectedCount = selectedFiles.size,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = dockBottomPadding),
                onMentionAll = {
                    if (selectedFiles.isNotEmpty()) {
                        scope.launch {
                            val tokens = withContext(Dispatchers.IO) {
                                selectedFiles.joinToString(" ") { f ->
                                    val disp = workspaceDisplayPath(workspace, f, guestRootfs)
                                    app.pi.ui.chat.PiFileMentions.buildCompletionValue(
                                        disp + if (f.isDirectory) "/" else "",
                                        quoted = false,
                                    )
                                }
                            }
                            val draft = session.composerDraft.text
                            draft.value = if (draft.value.isBlank()) "$tokens " else draft.value.trimEnd() + " $tokens "
                            selectionMode = false
                            selectedPaths = emptySet()
                            session.requestNav(NavRequest.Chat)
                        }
                    }
                },
                onCopy = {
                    if (selectedFiles.isNotEmpty()) {
                        clipboard = WorkspaceClipboard(WorkspaceClipboardMode.Copy, selectedFiles)
                        selectionMode = false
                        selectedPaths = emptySet()
                        say(tr("已复制 ${selectedFiles.size} 项，前往目标目录粘贴", "Copied ${selectedFiles.size} items — navigate and tap Paste"))
                    }
                },
                onCut = {
                    if (selectedFiles.isNotEmpty()) {
                        clipboard = WorkspaceClipboard(WorkspaceClipboardMode.Cut, selectedFiles)
                        selectionMode = false
                        selectedPaths = emptySet()
                        say(tr("已剪切 ${selectedFiles.size} 项，前往目标目录粘贴", "Cut ${selectedFiles.size} items — navigate and tap Paste"))
                    }
                },
                onCompress = {
                    if (selectedFiles.isNotEmpty()) {
                        val defaultName = if (selectedFiles.size == 1) {
                            "${selectedFiles.first().nameWithoutExtension.ifEmpty { selectedFiles.first().name }}.zip"
                        } else {
                            "archive.zip"
                        }
                        inputDialog = WorkspaceInputDialog(
                            kind = WorkspaceInputKind.CompressZip,
                            title = tr("压缩为 ZIP", "Compress to ZIP"),
                            where = whereLabel,
                            relativeParent = parentRelative,
                            absoluteParent = currentDir,
                            initial = defaultName,
                            dialogSub = tr("将 ${selectedFiles.size} 个条目打包到当前目录", "Archive ${selectedFiles.size} items into current folder"),
                            compressSources = selectedFiles,
                        )
                    }
                },
                onDelete = {
                    if (selectedFiles.isNotEmpty()) {
                        batchDeleteConfirm = selectedFiles
                    }
                },
            )
        } else {
            clipboard?.let { clip ->
                WorkspaceClipboardBar(
                    clipboard = clip,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = dockBottomPadding),
                    onPaste = { pasteClipboard() },
                    onCancel = { clipboard = null },
                )
            }
        }

        snack?.let { message ->
            WorkspaceSnackBar(
                message = message,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        bottom = contentPadding.calculateBottomPadding() +
                            if (selectionMode || clipboard != null) 78.dp else 8.dp,
                    ),
            )
        }
    }

    // ------------------------------------------------------------ Sheet: Session Changes ----
    if (changesSheet) {
        val liveTranscript by remember(session) {
            session.state.map { it.transcript }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = session.state.value.transcript)
        val livePendingWrite = remember(liveTranscript) { WorkspaceFiles.pendingWrite(liveTranscript) }
        SessionChangesSheet(
            pendingWrite = if (engineDown) null else livePendingWrite,
            changed = if (engineDown) emptyList() else changed,
            transcript = liveTranscript,
            guestWorkspace = guestWorkspace,
            onClose = { changesSheet = false },
            onOpenFile = { file ->
                changesSheet = false
                scope.launch {
                    val resolved = withContext(Dispatchers.IO) { resolveSession(file.path, guestWorkspace) }
                    if (resolved != null) {
                        openRelative(resolved.displayPath, resolved.file)
                    } else {
                        say(tr("找不到这个文件：${file.path}", "File not found: ${file.path}"), StateTone.Warning)
                    }
                }
            },
            onMenuFile = { file ->
                changesSheet = false
                scope.launch {
                    val resolved = withContext(Dispatchers.IO) { resolveSession(file.path, guestWorkspace) }
                    if (resolved == null) {
                        say(tr("找不到这个文件：${file.path}", "File not found: ${file.path}"), StateTone.Warning)
                    } else {
                        menuFor = menuTargetFor(
                            path = resolved.displayPath,
                            file = resolved.file,
                            fromSession = true,
                        )
                    }
                }
            },
        )
    }

    // ------------------------------------------------------------ Sheet: Switch Project ----
    if (rootSheet) {
        WorkspaceRootSheet(
            entries = workspaceEntries,
            trust = projectTrust,
            onClose = { rootSheet = false },
            onPick = { entry ->
                rootSheet = false
                when (
                    WorkspaceChoice.decidePick(
                        isCurrent = entry.isCurrent,
                        turnRunning = session.wouldInterruptTurn(),
                        available = entry.available,
                    )
                ) {
                    WorkspaceChoice.Pick.Unavailable ->
                        say(tr("「${entry.displayName}」现在读不到（可能是存储未挂载或权限被撤销），没有切换。", "\"${entry.displayName}\" is currently unreadable (storage unmounted or permission revoked); did not switch."), StateTone.Warning)

                    WorkspaceChoice.Pick.AlreadyHere -> say(tr("已经在这个项目里。", "Already in this project."))
                    WorkspaceChoice.Pick.ConfirmInterrupt -> workspaceInterrupt = entry
                    WorkspaceChoice.Pick.Switch -> switchWorkspaceTo(entry)
                }
            },
            onNew = {
                rootSheet = false
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.NewWorkspace,
                    title = tr("新建项目", "New Project"),
                    where = tr("选择保存位置并输入项目名称", "Choose location and enter a project name"),
                    relativeParent = null,
                    absoluteParent = null,
                    initial = "",
                )
            },
            onPickExternal = {
                rootSheet = false
                externalPicker = true
            },
            onMenu = { entry ->
                rootSheet = false
                workspaceMenuFor = entry
            },
        )
    }

    if (externalPicker) {
        WorkspaceExternalPicker(
            onClose = { externalPicker = false },
            onPick = { path ->
                externalPicker = false
                useExternalDirectory(path)
            },
        )
    }

    workspaceMenuFor?.let { entry ->
        WorkspaceRowMenuSheet(
            entry = entry,
            onClose = { workspaceMenuFor = null },
            onRename = {
                workspaceMenuFor = null
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.RenameWorkspace,
                    title = tr("重命名项目", "Rename Project"),
                    where = GuestWorkspacePath.shortenForDisplay(entry.guestPath),
                    relativeParent = null,
                    absoluteParent = null,
                    initial = entry.displayName,
                    workspaceName = entry.name,
                )
            },
            onDelete = {
                workspaceMenuFor = null
                previewWorkspaceDeleteFor(entry)
            },
        )
    }

    workspaceDelete?.let { preview ->
        val target = preview.target
        PiDialog(onDismissRequest = { workspaceDelete = null }) {
            PiDialogTitle(
                title = if (target.removesFiles) tr("删除项目", "Delete Project") else tr("从列表移除项目", "Remove Project from List"),
                glyph = "!",
                glyphTone = if (target.removesFiles) PiTheme.palette.error else PiTheme.palette.warning,
            )
            PiDialogBody(target.host.absolutePath, mono = true)
            if (target.removesFiles) {
                PiDialogBody(
                    tr(
                        "这个项目包含 ${target.files} 个文件 / ${target.dirs} 个目录（共 ${WorkspaceFiles.formatSize(target.bytes)}）。删除后无法恢复。",
                        "This project contains ${target.files} ${if (target.files == 1) "file" else "files"} and ${target.dirs} ${if (target.dirs == 1) "folder" else "folders"} (${WorkspaceFiles.formatSize(target.bytes)} total). Deletion is permanent.",
                    ),
                )
            } else {
                PiDialogBody(
                    tr(
                        "这仅将设备目录从项目列表中移除，不会删除或修改手机上的任何文件。",
                        "This only removes the folder from the project list; your files on device storage will not be touched.",
                    ),
                )
            }
            PiDialogActions {
                PiDialogAction(label = tr("取消", "Cancel"), primary = false, onClick = { workspaceDelete = null })
                PiDialogAction(
                    label = if (target.removesFiles) tr("永久删除", "Delete Permanently") else tr("从列表移除", "Remove"),
                    primary = true,
                    tone = if (target.removesFiles) PiTheme.palette.error else null,
                    onClick = {
                        workspaceDelete = null
                        deleteWorkspaceNow(preview)
                    },
                )
            }
        }
    }

    workspaceInterrupt?.let { entry ->
        PiDialog(onDismissRequest = { workspaceInterrupt = null }) {
            PiDialogTitle(
                title = tr("切换会中断正在运行的回合", "Switch Will Abort Running Turn"),
                glyph = "!",
                glyphTone = PiTheme.palette.warning,
            )
            PiDialogBody(tr("即将切换到项目「${entry.displayName}」。", "Switching to project \"${entry.displayName}\"."))
            PiDialogBody(
                tr("切换会停止当前正在进行的模型生成与工具调用，并在新项目中开启空白会话。", "Switching stops active model/tool calls and starts a fresh session in the new project."),
            )
            PiDialogActions {
                PiDialogAction(label = tr("取消", "Cancel"), primary = false, onClick = { workspaceInterrupt = null })
                PiDialogAction(
                    label = tr("仍然切换", "Switch Anyway"),
                    primary = true,
                    onClick = {
                        workspaceInterrupt = null
                        switchWorkspaceTo(entry)
                    },
                )
            }
        }
    }

    // ------------------------------------------------------------ Sheet: File Menu ----
    menuFor?.let { target ->
        val canSwitchAsProject = target.isDirectory &&
            target.file.absolutePath.trimEnd('/') != workspaceCanonicalPath &&
            target.file.absolutePath.trimEnd('/') != rootfsCanonicalPath &&
            target.file.absolutePath != "/"
        WorkspaceMenuSheet(
            target = target,
            onClose = { menuFor = null },
            onOpen = {
                menuFor = null
                openRelative(target.path, target.file)
            },
            onEdit = {
                menuFor = null
                openRelative(target.path, target.file, startInEdit = true)
            },
            onOpenWithApp = {
                menuFor = null
                val file = target.file
                scope.launch {
                    val result = openWithOtherApp(context, file)
                    say(result.sentence, if (result.ok) StateTone.Muted else StateTone.Warning)
                }
            },
            onShareFile = {
                menuFor = null
                val file = target.file
                scope.launch {
                    val result = shareWorkspaceFile(context, file)
                    say(result.sentence, if (result.ok) StateTone.Muted else StateTone.Warning)
                }
            },
            onCopy = {
                menuFor = null
                clipboard = WorkspaceClipboard(WorkspaceClipboardMode.Copy, listOf(target.file))
                say(tr("已复制 · ${target.file.name}，前往目标目录粘贴", "Copied · ${target.file.name} — navigate and tap Paste"))
            },
            onCut = {
                menuFor = null
                clipboard = WorkspaceClipboard(WorkspaceClipboardMode.Cut, listOf(target.file))
                say(tr("已剪切 · ${target.file.name}，前往目标目录粘贴", "Cut · ${target.file.name} — navigate and tap Paste"))
            },
            onDuplicate = {
                menuFor = null
                val source = target.file
                runFileOp(tr("已创建副本 · ${source.name}", "Duplicated · ${source.name}")) {
                    WorkspaceFiles.duplicate(source)
                }
            },
            onCompress = {
                menuFor = null
                val stem = target.file.nameWithoutExtension.ifEmpty { target.file.name }
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.CompressZip,
                    title = tr("压缩为 ZIP", "Compress to ZIP"),
                    where = whereLabel,
                    relativeParent = parentRelative,
                    absoluteParent = target.file.parentFile ?: currentDir,
                    initial = "$stem.zip",
                    dialogSub = target.path,
                    compressSources = listOf(target.file),
                )
            },
            onExtractZip = if (!target.isDirectory && WorkspaceFiles.isZipFile(target.file)) {
                {
                    menuFor = null
                    val zip = target.file
                    val dest = zip.parentFile ?: currentDir
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { WorkspaceFiles.unzipTo(zip, dest) }
                        res.fold(
                            onSuccess = { count ->
                                refreshTick++
                                say(tr("已解压 $count 项到当前目录", "Extracted $count ${if (count == 1) "item" else "items"} here"))
                            },
                            onFailure = { err ->
                                say(tr("解压失败：", "Extract failed: ") + (err.message ?: err::class.java.simpleName), StateTone.Error)
                            },
                        )
                    }
                }
            } else {
                null
            },
            onExport = {
                menuFor = null
                val file = target.file
                scope.launch {
                    val result = withContext(Dispatchers.IO) { exportWorkspaceFile(context, file) }
                    say(result.sentence, if (result.ok) StateTone.Muted else StateTone.Warning)
                }
            },
            onEnter = {
                menuFor = null
                filterText = ""
                filterOpen = false
                enterDirectory(target.file)
            },
            onOpenAsProject = if (canSwitchAsProject) {
                {
                    menuFor = null
                    openDirectoryAsProject(target.file)
                }
            } else {
                null
            },
            onRename = {
                menuFor = null
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.Rename,
                    title = tr("重命名", "Rename"),
                    where = target.path,
                    relativeParent = null,
                    absoluteParent = target.file.parentFile,
                    initial = target.file.name,
                    dialogSub = target.path,
                )
            },
            onDelete = {
                menuFor = null
                deleteFor = target
            },
            onCopyPath = {
                menuFor = null
                val copied = copyToClipboard(context, target.path)
                say(
                    if (copied) tr("已复制 · ${target.path}", "Copied · ${target.path}") else tr("剪贴板不可用，路径：${target.path}", "Clipboard unavailable, path: ${target.path}"),
                    if (copied) StateTone.Muted else StateTone.Warning,
                )
            },
            onProperties = {
                menuFor = null
                propertiesFor = target.file
            },
            onMention = {
                menuFor = null
                val token = app.pi.ui.chat.PiFileMentions.buildCompletionValue(
                    target.path + if (target.isDirectory) "/" else "",
                    quoted = false,
                )
                val draft = session.composerDraft.text
                draft.value = if (draft.value.isBlank()) "$token " else draft.value.trimEnd() + " $token "
                session.requestNav(NavRequest.Chat)
            },
        )
    }

    if (locationSheet) {
        val activeEntry = workspaceEntries.firstOrNull { it.name == workspaceState.name }
        WorkspaceLocationSheet(
            currentPath = currentLogicalPath,
            projectGuestPath = activeEntry?.guestPath ?: workspaceState.guestPath,
            projectInRootfs = workspaceInRootfs,
            browsingHostFs = browsingHostFs,
            crumbs = crumbs,
            quickLocations = remember(activeLayout) { activeLayout.quickJumpLocations() },
            isTermux = activeSystem == app.pi.runtime.termux.GuestSystem.Termux,
            onClose = { locationSheet = false },
            onCopyPath = { copied -> say(tr("已复制路径 · $copied", "Copied path · $copied")) },
            onJumpProject = { goHome() },
            onJumpContainer = { target -> jumpToContainer(target) },
            onJumpPhoneStorage = { target -> jumpToPhoneStorage(target) },
            onJumpCrumbDepth = { depth -> navigateTo(browsingHostFs, crumbs.take(depth)) },
        )
    }

    if (newSheet) {
        WorkspaceNewSheet(
            where = whereLabel,
            onClose = { newSheet = false },
            onNewFile = {
                newSheet = false
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.NewFile,
                    title = tr("新建文件", "New File"),
                    where = whereLabel,
                    relativeParent = parentRelative,
                    absoluteParent = currentDir,
                    initial = "",
                )
            },
            onNewDir = {
                newSheet = false
                inputDialog = WorkspaceInputDialog(
                    kind = WorkspaceInputKind.NewDir,
                    title = tr("新建文件夹", "New Folder"),
                    where = whereLabel,
                    relativeParent = parentRelative,
                    absoluteParent = currentDir,
                    initial = "",
                )
            },
            onImportFiles = {
                newSheet = false
                importFilesLauncher.launch(arrayOf("*/*"))
            },
        )
    }

    inputDialog?.let { dialog ->
        WorkspaceNameDialog(
            dialog = dialog,
            onClose = { inputDialog = null },
            onPickDeviceLocation = {
                inputDialog = null
                externalPicker = true
            },
            onSubmit = { typed ->
                val problem = if (dialog.kind == WorkspaceInputKind.RenameWorkspace ||
                    dialog.kind == WorkspaceInputKind.NewWorkspace
                ) {
                    null
                } else {
                    WorkspaceFiles.nameProblem(typed)
                }
                if (problem == null) {
                    inputDialog = null
                    when (dialog.kind) {
                        WorkspaceInputKind.NewFile -> {
                            val parent = dialog.absoluteParent ?: File(workspace, dialog.relativeParent.orEmpty())
                            val created = File(parent, typed)
                            runFileOp(
                                what = tr("已新建文件 · $typed", "Created file · $typed"),
                                onDone = { ok ->
                                    if (ok) {
                                        scope.launch {
                                            val display = withContext(Dispatchers.IO) {
                                                workspaceDisplayPath(workspace, created, guestRootfs)
                                            }
                                            openRelative(display, created, startInEdit = true)
                                        }
                                    }
                                },
                            ) {
                                WorkspaceFiles.createFile(parent, typed)
                            }
                        }

                        WorkspaceInputKind.NewDir -> runFileOp(tr("已新建文件夹 · $typed", "Created folder · $typed")) {
                            WorkspaceFiles.createDir(
                                dialog.absoluteParent ?: File(workspace, dialog.relativeParent.orEmpty()),
                                typed,
                            )
                        }

                        WorkspaceInputKind.Rename -> {
                            val target = File(dialog.absoluteParent ?: workspace, dialog.initial)
                            val renamed = File(target.parentFile, typed)
                            runFileOp(
                                what = tr("已重命名 · $typed", "Renamed · $typed"),
                                onDone = { ok ->
                                    if (ok && viewer?.file?.absolutePath == target.absolutePath) {
                                        scope.launch {
                                            val display = withContext(Dispatchers.IO) {
                                                workspaceDisplayPath(workspace, renamed, guestRootfs)
                                            }
                                            openRelative(display, renamed)
                                        }
                                    }
                                },
                            ) { WorkspaceFiles.rename(target, typed) }
                        }

                        WorkspaceInputKind.CompressZip -> {
                            val dest = dialog.absoluteParent ?: currentDir
                            val sources = dialog.compressSources
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    WorkspaceFiles.zipEntries(sources, dest, typed)
                                }
                                res.fold(
                                    onSuccess = { outFile ->
                                        refreshTick++
                                        selectionMode = false
                                        selectedPaths = emptySet()
                                        say(tr("已压缩 · ${outFile.name}", "Compressed · ${outFile.name}"))
                                    },
                                    onFailure = { err ->
                                        say(tr("压缩失败：", "Compress failed: ") + (err.message ?: err::class.java.simpleName), StateTone.Error)
                                    },
                                )
                            }
                        }

                        WorkspaceInputKind.RenameWorkspace -> dialog.workspaceName?.let { target ->
                            renameWorkspaceTo(target, typed)
                        }

                        WorkspaceInputKind.NewWorkspace -> createNewWorkspace(typed)
                    }
                } else {
                    say(problem, StateTone.Warning)
                }
            },
        )
    }

    propertiesFor?.let { targetFile ->
        WorkspacePropertiesSheet(
            file = targetFile,
            guestRootfs = guestRootfs,
            onClose = { propertiesFor = null },
            onCopyText = { copiedPath ->
                val ok = copyToClipboard(context, copiedPath)
                say(
                    if (ok) tr("已复制路径 · $copiedPath", "Copied · $copiedPath") else tr("剪贴板不可用", "Clipboard unavailable"),
                    if (ok) StateTone.Muted else StateTone.Warning,
                )
            },
        )
    }

    batchDeleteConfirm?.let { victims ->
        PiDialog(onDismissRequest = { batchDeleteConfirm = null }) {
            PiDialogTitle(
                title = tr("批量删除", "Delete Selected"),
                glyph = "!",
                glyphTone = PiTheme.palette.error,
            )
            PiDialogBody(
                tr(
                    "永久删除选中的 ${victims.size} 个项目？文件与文件夹会从磁盘永久删除，无法恢复。",
                    "Permanently delete ${victims.size} selected ${if (victims.size == 1) "item" else "items"}? Files and folders cannot be recovered.",
                ),
            )
            PiDialogActions {
                PiDialogAction(label = tr("取消", "Cancel"), primary = false, onClick = { batchDeleteConfirm = null })
                PiDialogAction(
                    label = tr("永久删除", "Delete Permanently"),
                    primary = true,
                    tone = PiTheme.palette.error,
                    onClick = {
                        val targets = victims
                        batchDeleteConfirm = null
                        scope.launch {
                            var deleted = 0
                            var firstErr: String? = null
                            withContext(Dispatchers.IO) {
                                for (f in targets) {
                                    WorkspaceFiles.delete(f).fold(
                                        onSuccess = { deleted++ },
                                        onFailure = { if (firstErr == null) firstErr = it.message ?: it::class.java.simpleName },
                                    )
                                }
                            }
                            selectionMode = false
                            selectedPaths = emptySet()
                            refreshTick++
                            if (deleted > 0) {
                                say(
                                    if (firstErr == null) {
                                        tr("已删除 $deleted 项", "Deleted $deleted ${if (deleted == 1) "item" else "items"}")
                                    } else {
                                        tr("已删除 $deleted 项，部分失败：$firstErr", "Deleted $deleted, some failed: $firstErr")
                                    },
                                    if (firstErr == null) StateTone.Muted else StateTone.Warning,
                                )
                            } else if (firstErr != null) {
                                say(tr("删除失败：$firstErr", "Delete failed: $firstErr"), StateTone.Error)
                            }
                        }
                    },
                )
            }
        }
    }

    deleteFor?.let { target ->
        PiDialog(onDismissRequest = { deleteFor = null }) {
            PiDialogTitle(
                title = if (target.isDirectory) tr("删除文件夹", "Delete Folder") else tr("删除文件", "Delete File"),
                glyph = "!",
                glyphTone = PiTheme.palette.error,
            )
            PiDialogBody(target.path, mono = true)
            PiDialogBody(
                tr(
                    "删除「${target.file.name}」？文件会从磁盘永久删除，无法恢复。",
                    "Delete \"${target.file.name}\"? It will be permanently removed from disk and cannot be recovered.",
                ) + if (target.fromSession) {
                    tr(" pi 在本次会话里对它做过的改动不会保留。", " Changes made by pi in this session will not be kept.")
                } else {
                    ""
                },
            )
            PiDialogActions {
                PiDialogAction(label = tr("取消", "Cancel"), primary = false, onClick = { deleteFor = null })
                PiDialogAction(
                    label = tr("永久删除", "Delete Permanently"),
                    primary = true,
                    tone = PiTheme.palette.error,
                    onClick = {
                        val victim = target
                        deleteFor = null
                        runFileOp(
                            what = tr("已删除 · ${victim.file.name}", "Deleted · ${victim.file.name}"),
                            onDone = { ok ->
                                if (ok && viewer?.file?.absolutePath == victim.file.absolutePath) {
                                    viewer = null
                                }
                            },
                        ) {
                            WorkspaceFiles.delete(victim.file)
                        }
                    },
                )
            }
        }
    }

    pendingFileSwitch?.let { next ->
        PiDialog(onDismissRequest = { pendingFileSwitch = null }) {
            PiDialogTitle(
                title = tr("当前文件尚未保存", "Unsaved changes"),
                glyph = "!",
                glyphTone = PiTheme.palette.warning,
            )
            PiDialogBody(
                tr(
                    "切换到「${next.file.name}」会放弃当前编辑器的未保存改动（本地草稿仍会自动保留）。确定切换？",
                    "Switching to \"${next.file.name}\" will discard unsaved edits in the current editor. Switch anyway?",
                ),
            )
            PiDialogActions {
                PiDialogAction(
                    label = tr("继续编辑", "Keep Editing"),
                    primary = false,
                    onClick = { pendingFileSwitch = null },
                )
                PiDialogAction(
                    label = tr("放弃并切换", "Discard & Switch"),
                    primary = true,
                    tone = PiTheme.palette.error,
                    onClick = {
                        pendingFileSwitch = null
                        loadViewerTarget(next.path, next.file, next.startInEdit, next.initialLine)
                    },
                )
            }
        }
    }

    // Compact：打开的文件盖成全屏 Dialog（与现在完全一致）。宽屏下它在上面的右栏里。
    if (!twoPane) {
        viewer?.let { target -> viewerFor(target, false) }
    }
}

private data class PendingOpenFile(
    val path: String,
    val file: File,
    val startInEdit: Boolean,
    val initialLine: Int?,
)
