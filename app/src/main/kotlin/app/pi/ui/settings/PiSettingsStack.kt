package app.pi.ui.settings

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.DeviceCapabilityStore
import app.pi.engine.PiEngineSession
import app.pi.i18n.tr
import app.pi.packages.EngineRestartCoordinator
import app.pi.protocol.PiResponses
import app.pi.runtime.GuestEngine
import app.pi.runtime.PiPaths
import app.pi.runtime.PiProjectConfig
import app.pi.runtime.PtyLauncher
import app.pi.runtime.RuntimeChoice
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.termux.GuestSystem
import app.pi.ui.RuntimeSwitchState
import app.pi.ui.device.DeviceCapabilityScreen
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.LocalPiSharedKey
import app.pi.ui.theme.LocalPiSharedScope
import app.pi.ui.theme.PiSharedKeys
import app.pi.ui.theme.PiSharedScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import app.pi.ui.theme.PiNavTransition
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import app.pi.ui.navigation.PiSettingsRoute
import app.pi.ui.navigation.PiTwoPaneSceneStrategy
import app.pi.ui.navigation.SettingsRouteViewModel
import app.pi.ui.navigation.navigateSingleTop
import app.pi.ui.navigation.popToRoot
import app.pi.ui.navigation.rememberPiTwoPaneSceneStrategy
import app.pi.ui.theme.PiWidthClass

/**
 * The whole settings stack in one composable: level 0 home, level 1 group,
 * level 2 search (spec §6.1).
 *
 * It exists so the parent can wire the 设置 destination with a single call and
 * get correct back behaviour for free — predictive back walks the stack instead
 * of leaving the app, which is the rule the spec sets in §3.1. The individual
 * screens are still public, so a nav-graph based host can call them directly.
 *
 * Pass [store] to bind the real runtime store; without it the stack falls back to
 * an in-memory store seeded with pi's defaults.
 *
 * ## The branches that are not pi settings at all
 *
 * 设备能力, 扩展包 and the credential form are **app-side screens with no pi
 * counterpart**: pi has no notion of the phone it runs on, no package UI outside
 * its CLI, and no `models.json` editor. They are branches of this stack rather
 * than groups in the catalog because the catalog is a transcription of pi's own
 * settings documents, and mixing app-only state into it would make the two
 * indistinguishable.
 */
@Composable
fun PiSettingsStack(
    contentPadding: PaddingValues,
    /**
     * 顶栏左侧的返回箭头：底栏拆掉之后，设置首页只能回到对话。
     *
     * 它与内部层级共用下面那一个 `BackHandler`（内层 → 上一级，首页 → 这里），
     * 所以全应用仍然只有一处「导航返回」的注册，不会和覆盖层的返回抢按键。
     */
    onBack: () -> Unit,
    settingsVm: SettingsRouteViewModel? = null,
    store: PiSettingsStore? = null,
    /** Every theme the app can load, so the picker is not limited to `themes`. */
    knownThemes: List<PiThemeEntry> = emptyList(),
    /** Caveats of the theme in effect, shown with the picker. */
    themeNotes: List<String> = emptyList(),
    themeError: String? = null,
    /** Called after any write, so app-side readers can re-read the key. */
    onSettingWritten: (String) -> Unit = {},
    onRunAction: ((PiSetting) -> Unit)? = null,
    /**
     * The engine's restart, for the two branches that change files pi only reads
     * at startup: the package screen (through `EngineRestartCoordinator`) and the
     * credential form (`models.json`, see [app.pi.ui.models.ModelsScreen]). Null keeps both
     * screens honest: they say the restart is not wired instead of offering a
     * button that cannot work.
     */
    restartEngine: (suspend (reason: String, allowInterrupt: Boolean) -> EngineRestartCoordinator.Outcome)? = null,
    /** Live turn state, so a restart is refused rather than interrupting a turn. */
    isTurnRunning: () -> Boolean = { false },
    /** 扩展 / MCP 页问宿主的入口；引擎没起来时返回 null。 */
    extensionsAccess: () -> app.pi.host.ExtensionsAccess? = { null },
    /**
     * `get_available_models` — pi's own metadata for the models it already has,
     * used to label what a scan matched and what fell back to app defaults. It is
     * the only model list pi exposes over RPC (`rpc-types.ts:20-74`); no command
     * returns the built-in catalog itself.
     */
    availableModels: List<PiResponses.ModelInfo> = emptyList(),
    onLoadAvailableModels: () -> Unit = {},
    /** 宿主的高级命令入口；引擎没跑时返回 null（「引擎」页据此显示说明）。 */
    advanced: () -> app.pi.host.HostAdvanced? = { null },
    /** 「模型与供应商」页的宿主能力；引擎没跑时返回 null。 */
    modelsHost: () -> app.pi.ui.models.ModelsHost? = { null },
    /**
     * A key to open this stack on, e.g. `enabledModels` for pi's
     * `/scoped-models` (see `NavRequest.SettingsFocus`). Consumed once, through
     * [onFocusConsumed], so re-entering the destination does not re-navigate.
     */
    focusKey: String? = null,
    onFocusConsumed: () -> Unit = {},
    /**
     * Called after a screen wrote pi's files through a layer of its own (the
     * hand-edited files), so the owner of the settings store
     * can drop its cached documents. The store is the ViewModel's, so the
     * invalidation lives there — this stack only reports that a write happened.
     */
    onExternalSettingsWrite: () -> Unit = {},
    /**
     * The engine's last-exit facts, for 导出诊断报告. A lambda rather than a value
     * because the capture happens in the ViewModel the moment the engine dies, and
     * the screen must read the newest one — including a death that happens while
     * the screen is composed.
     *
     * The default ([null]) keeps the screen honest: with no engine owner wired it
     * says the exit is not recorded instead of inventing one.
     */
    engineDiagnostics: () -> EngineDiagnostics? = { null },
    /**
     * The failures the app has already recorded (boot failure, last RPC error,
     * extension notices), for the report's 最近的失败 section. A lambda for the
     * same reason as [engineDiagnostics].
     */
    recentFailures: () -> List<String> = { emptyList() },
    /**
     * Which of pi's two entries this process's engine was launched on
     * (`PiEngineHost.EngineEntry.label`), for the report's 引擎入口 section. A lambda for the
     * same reason as [engineDiagnostics]: the host records it at launch, and the report must
     * read the newest value — including a launch that happened while this screen is composed.
     */
    engineEntry: () -> String? = { null },
    /**
     * 设置首页那一行「终端」要打开的全屏终端页。
     *
     * 终端从底部目的地降为首页一行（`03-navigation-decision.md:24`），但它的屏幕不是
     * 这个栈里的一级：它盖住整屏、由 `PiRoot` 的覆盖层状态承载，而 `PiRoot` 又是唯一
     * 管返回键的地方。所以这里只把「用户点了那一行」转成一个 lambda 交出去，栈自己不开
     * 这一屏，也不新增一个内部层级。
     *
     * `null` 时那一行不画（与 设备能力 / 扩展包 / 开源许可 三行的约定一致）。
     */
    onOpenTerminal: (() -> Unit)? = null,
    runtimeSwitch: RuntimeSwitchState = RuntimeSwitchState(),
    activeGuestSystem: () -> GuestSystem = { GuestSystem.Ubuntu },
    onSelectGuestSystem: (GuestSystem) -> Unit = {},
    onUninstallTermux: () -> Unit = {},
    onUninstallUbuntu: () -> Unit = {},
    activeRuntimeEngine: () -> GuestEngine? = { null },
    liveEngineState: () -> PiEngineSession.EngineState? = { null },
    onSelectRuntimeEngine: (GuestEngine) -> Unit = {},
    onStartEngine: () -> Unit = {},
    onRepairRuntime: () -> Unit = {},
    onRebuildRuntime: () -> Unit = {},
    liveContextUsage: PiResponses.ContextUsage? = null,
    liveModelLabel: String? = null,
    isCompacting: Boolean = false,
    onRunCompaction: (() -> Unit)? = null,
    runtimeDiagnostics: List<app.pi.ui.RuntimeDiagnostic> = emptyList(),
    onDismissRuntimeDiagnostics: () -> Unit = {},
) {
    val activeStore = store ?: rememberInMemoryPiSettingsStore()
    // Single source of truth for the Settings sub-graph: Navigation 3 persistent back stack.
    val settingsBackStack = rememberNavBackStack(PiSettingsRoute.Home)
    val topRoute = settingsBackStack.lastOrNull() as? PiSettingsRoute ?: PiSettingsRoute.Home

    fun pushRoute(route: PiSettingsRoute) {
        settingsBackStack.navigateSingleTop(route)
    }

    fun replaceFromHome(route: PiSettingsRoute) {
        settingsBackStack.popToRoot(PiSettingsRoute.Home)
        if (route != PiSettingsRoute.Home) {
            settingsBackStack.navigateSingleTop(route)
        }
    }

    fun popRoute() {
        if (settingsBackStack.size > 1) {
            settingsBackStack.removeLastOrNull()
        } else {
            onBack()
        }
    }
    val vmUiState by settingsVm?.uiState?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(app.pi.ui.navigation.SettingsRouteUiState()) }
    var localUpdateSheetOpen by remember { mutableStateOf(false) }
    var localUpdateOutcome by remember { mutableStateOf(app.pi.update.AppUpdater.peekCached()) }
    val updateSheetOpen = if (settingsVm != null) vmUiState.updateSheetOpen else localUpdateSheetOpen
    val updateOutcome = if (settingsVm != null) vmUiState.updateOutcome else localUpdateOutcome
    fun setUpdateSheetOpen(open: Boolean) {
        if (settingsVm != null) settingsVm.setUpdateSheetOpen(open) else localUpdateSheetOpen = open
    }
    fun setUpdateOutcome(outcome: app.pi.update.AppUpdater.CheckOutcome?) {
        if (settingsVm != null) settingsVm.setUpdateOutcome(outcome) else localUpdateOutcome = outcome
    }

    val context = LocalContext.current
    LaunchedEffect(context, settingsVm) {
        if (settingsVm != null) {
            settingsVm.checkForUpdate(context, force = false)
        } else {
            app.pi.update.AppUpdater.checkForUpdate(context, force = false)
                .onSuccess { localUpdateOutcome = it }
        }
    }
    val paths = remember(context) {
        PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        )
    }

    // A restart asked for from the 进程 section. It is not routed through
    // `EngineRestartCoordinator`: that machine answers "a *resource* change is
    // waiting to be picked up", while these are process options that only take
    // effect on a fresh process. The rail that matters — never interrupting a
    // turn — is the engine's own (`PiEngineHost.restart` refuses while `Busy`),
    // and this passes `allowInterrupt = false`, so a running turn is a refusal
    // with the engine's own sentence, not a killed turn.
    var localRestartPrompt by remember { mutableStateOf(false) }
    var localRestartNote by remember { mutableStateOf<String?>(null) }
    val restartPrompt = if (settingsVm != null) vmUiState.restartPromptOpen else localRestartPrompt
    val restartNote = if (settingsVm != null) vmUiState.restartNote else localRestartNote
    fun setRestartPrompt(open: Boolean) {
        if (settingsVm != null) settingsVm.setRestartPromptOpen(open) else localRestartPrompt = open
    }
    fun setRestartNote(note: String?) {
        if (settingsVm != null) settingsVm.setRestartNote(note) else localRestartNote = note
    }
    val scope = rememberCoroutineScope()

    // External-change epoch. `PiSettingsFileStore` caches both documents until the
    // app itself writes one, so a file edited by pi, a terminal, or the AI kept
    // showing the old value. `PiDirectoryWatch` reports real changes (inotify while
    // this stack is composed, plus one mtime/size comparison on ON_RESUME); each
    // report drops that cache and bumps this epoch, which re-builds the group rows
    // and therefore re-reads the values. No timer, and nothing at all while the
    // settings destination is not on screen.
    var filesEpoch by remember { mutableStateOf(0) }

    // 本 App 自己写完一个设置之后的 epoch —— 行能不能刷新，只由它保证。
    //
    // 行是在 composition 里读 `store.read(...)` 的，而真实 store（`PiSettingsFileStore`）
    // **不是快照状态**：`read()` 只是普通函数，文档缓存在 `@Volatile var cached` 上
    // （`settings/PiSettingsFileStore.kt:260-304`），所以写它谁也订阅不到。对比
    // `InMemoryPiSettingsStore`（`PiSettingsInMemory.kt:20-31` 的 `mutableStateMapOf`），
    // 那里的 KDoc 明说「写一个设置只重组显示它的那些行」（`:11-13`）——预览与测试因此
    // 看不出这个缺陷，真机才看得到。
    //
    // 写完之后的唯一通知是 `onSettingWritten` → `PiSessionViewModel.onSettingWritten`
    // （`PiSessionViewModel.kt:1242-1277`）里的 `refreshPrefs()` / `refreshTheme()`，也就是
    // `_state` / `_theme` 两个 StateFlow。而设置目的地**不读**这两个流：`PiRoot` 只把
    // `uiState` 用在 `navRequest` 上（`PiRoot.kt:587-588`，它自己的说明在 `:843`），行读的是
    // store。strong skipping 下不稳定参数按 `===` 比较、捕获不稳定的 lambda 按捕获值
    // memoize（`docs/scroll-perf-list.md:26`、`:104`、`:394`），而 `PiSettingsStack` 这一层
    // 的参数在 `_state` 发布时逐个不变（`store` 来自 `remember(session)`、`knownThemes` 来自
    // 等值的 StateFlow 不会发布、lambda 捕获的是同一批 state 对象）⇒ **整棵设置树被跳过**，
    // 行上的值停在旧值上，直到离开分组再进来（那时 `SettingsGroupScreen` 重新组合并重读
    // store）。用户报的正是这个：「调了不管事，必须得切个屏再切回去才有变化」。
    //
    // 为什么不能靠上面的 `filesEpoch`：它只由 `PiDirectoryWatch` 报**外部**改动时 ++，而
    // `app.*` 写的是 `app-prefs.json`（`settings/PiSettingsFileStore.kt:349`、`:376`）——它是
    // `agentDir` 的**同级**文件，既不在被监视的目录里（`:292` 只盯 `paths.agentDir` 与工作区
    // 的 `.pi`），也不在 `SETTINGS_WATCHED` 的名字里（`:733-745`）。`theme` 之所以看起来是
    // 即时生效的，恰恰因为它写的是被监视的 `settings.json`：`PiFileWatch.kt:44-45` 自己记着
    // 这个依赖——「以前每个事件都回调一次，于是"改一个开关"会让整页重读两遍」。也就是说，
    // 「改开关 → 页面重读」过去完全靠文件监视，而 `app.*` 的设置没有这一层。
    var writeEpoch by remember { mutableStateOf(0) }

    // 行必须重读的那个 epoch：外部改动与本 App 自己的写入各占一半。在这里（`PiSettingsStack`
    // 自己的作用域里）读它，而不是只在某个分支的实参里现算，是为了让首页也吃到它：停在首页
    // 时分组页与搜索页都不在组合里，若 epoch 只在它们的分支里被读，首页摘要（「主题 dark」
    // 那类）就没有任何东西能把它重读——`docs/settings-audit-impl.md:232` 记的那条
    // 「SettingsHome 靠父级重组，不是显式契约」的缺口。
    val rowsEpoch = filesEpoch + writeEpoch

    // Keyed on the **path**, not just the context: 切换工作区 changes the directory
    // without changing the Activity's context, and a bare `remember(context)` would
    // keep reading the old workspace for the rest of the process's life
    // (`PiSessionViewModel.switchWorkspace`). The path is computed once per
    // composition — it is a settings read, not a directory scan.
    val runtimePrefs = remember(context) { RuntimePreferences.get(context) }
    val currentSystem by runtimePrefs.selectedSystemFlow.collectAsStateWithLifecycle()
    val selectedEngine by runtimePrefs.selectedEngineFlow.collectAsStateWithLifecycle()
    val activeAgentDir = remember(paths, currentSystem) { paths.layoutFor(currentSystem).hostAgentDir }

    // 仅在设置/工作区 epoch 或系统切换时解析一次，不在每次重组上触发磁盘 stat/mkdirs。
    val workspace = remember(context, rowsEpoch, currentSystem) { PtyLauncher.workspaceHost(context) }
    PiDirectoryWatch(
        directories = remember(activeAgentDir, workspace) { listOf(activeAgentDir, PiProjectConfig.root(workspace)) },
        names = remember { SETTINGS_WATCHED },
        onChanged = {
            onExternalSettingsWrite()
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { activeStore.read("theme") }
                    runCatching { activeStore.read("app.appearance.typography") }
                }
                filesEpoch++
            }
        },
    )

    val runtimeHomeSummary = run {
        val active = activeRuntimeEngine()
        val state = liveEngineState()
        val stateText = when {
            runtimeSwitch.inFlight -> tr("切换中…", "Switching…")
            state == PiEngineSession.EngineState.Ready -> tr("运行中", "Running")
            state == PiEngineSession.EngineState.Busy -> tr("回合执行中", "Busy")
            state == PiEngineSession.EngineState.Starting -> tr("启动中", "Starting")
            state == PiEngineSession.EngineState.Failed -> tr("异常退出", "Failed")
            else -> tr("已停止", "Stopped")
        }
        if (currentSystem == GuestSystem.Termux) {
            tr("Termux 原生 · $stateText · 诊断与维护", "Termux Native · $stateText · Diagnostics & repair")
        } else {
            val engineName = RuntimeChoice.displayName(active ?: selectedEngine)
            tr("Ubuntu · $engineName · $stateText", "Ubuntu · $engineName · $stateText")
        }
    }

    val handleSettingWritten: (String) -> Unit = { key ->
        onSettingWritten(key)
        writeEpoch++
    }

    val openSetting: (String) -> Unit = { key ->
        val setting = PiSettingsCatalog.byKey[key]
        when {
            key == "hub:resources" || key == "hub:resources:project" || key == "defaultProjectTrust" -> {
                replaceFromHome(
                    PiSettingsRoute.Resources(
                        startOnProject = key.endsWith(":project") || key == "defaultProjectTrust",
                    ),
                )
            }
            key == "hub:models" || key.startsWith("hub:models:") || key == "hub:scoped-models" -> {
                replaceFromHome(
                    PiSettingsRoute.Models(
                        initialProvider = key.removePrefix("hub:models:")
                            .takeIf { key.startsWith("hub:models:") && it.isNotBlank() },
                        initialScoped = key == "hub:scoped-models",
                    ),
                )
            }
            key == "hub:mcp" -> replaceFromHome(PiSettingsRoute.Mcp)
            key == "hub:runtime" -> replaceFromHome(PiSettingsRoute.Runtime)
            key == "hub:device" -> replaceFromHome(PiSettingsRoute.DeviceCapabilities)
            key == "hub:licenses" -> replaceFromHome(PiSettingsRoute.Licenses)
            key == "hub:update" -> setUpdateSheetOpen(true)
            key == "hub:terminal" -> onOpenTerminal?.invoke()
            key == "hub:prompts" -> replaceFromHome(PiSettingsRoute.Group("prompts"))
            key == "hub:tools" -> replaceFromHome(PiSettingsRoute.Group("tools"))
            setting != null && setting.group == G_MODELS_SCREEN -> replaceFromHome(PiSettingsRoute.Models())
            setting != null -> replaceFromHome(PiSettingsRoute.Group(setting.group, highlightKey = key))
        }
    }

    LaunchedEffect(focusKey) {
        val key = focusKey ?: return@LaunchedEffect
        openSetting(key)
        onFocusConsumed()
    }

    val openModelFlow: () -> Unit = { replaceFromHome(PiSettingsRoute.Models()) }
    val hostActions: Map<String, () -> Unit> = emptyMap()

    fun sharedKeyId(route: PiSettingsRoute): String? = when (route) {
        PiSettingsRoute.Home -> null
        is PiSettingsRoute.Models -> "models"
        is PiSettingsRoute.Resources -> "resources"
        PiSettingsRoute.Mcp -> "mcp"
        PiSettingsRoute.Runtime -> "runtime"
        PiSettingsRoute.DeviceCapabilities -> "device"
        PiSettingsRoute.Licenses -> "licenses"
        is PiSettingsRoute.Group -> when (route.groupId) {
            "tools", "prompts", "appearance", "messages", "compaction", "retry" -> route.groupId
            "resources" -> "resources-options"
            else -> "group:${route.groupId}"
        }
    }

    val settingsFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val settingsKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var routeInitialized by remember { mutableStateOf(false) }
    LaunchedEffect(topRoute) {
        if (routeInitialized) {
            settingsFocusManager.clearFocus(force = true)
            settingsKeyboard?.hide()
        } else {
            routeInitialized = true
        }
    }

    Box(Modifier.fillMaxSize()) {
        val renderRoute: @Composable (PiSettingsRoute) -> Unit = { route ->
            when (route) {
                PiSettingsRoute.Mcp -> McpServersScreen(
                    contentPadding = contentPadding,
                    onBack = ::popRoute,
                    userFile = File(activeAgentDir, "mcp.json"),
                    projectFile = File(PiProjectConfig.root(workspace), "mcp.json"),
                    access = extensionsAccess,
                    onFilesWritten = onExternalSettingsWrite,
                )

                PiSettingsRoute.Licenses -> LicensesScreen(
                    contentPadding = contentPadding,
                    onBack = ::popRoute,
                )

                PiSettingsRoute.Runtime -> RuntimeEngineScreen(
                    contentPadding = contentPadding,
                    onBack = ::popRoute,
                    activeSystem = currentSystem,
                    onSelectSystem = onSelectGuestSystem,
                    onUninstallTermux = onUninstallTermux,
                    onUninstallUbuntu = onUninstallUbuntu,
                    activeEngine = activeRuntimeEngine,
                    engineState = liveEngineState,
                    engineDiagnostics = engineDiagnostics,
                    recentFailures = recentFailures,
                    engineEntry = engineEntry,
                    runtimeSwitch = runtimeSwitch,
                    onSelectEngine = onSelectRuntimeEngine,
                    restartEngine = restartEngine,
                    isTurnRunning = isTurnRunning,
                    onStartEngine = onStartEngine,
                    onRepairRuntime = onRepairRuntime,
                    onRebuildRuntime = onRebuildRuntime,
                )

                is PiSettingsRoute.Models -> app.pi.ui.models.ModelsScreen(
                    contentPadding = contentPadding,
                    onBack = ::popRoute,
                    host = modelsHost,
                    store = activeStore,
                    freshness = rowsEpoch,
                    onSettingWritten = handleSettingWritten,
                    onExternalSettingsWrite = onExternalSettingsWrite,
                    availableModels = availableModels,
                    onLoadAvailableModels = onLoadAvailableModels,
                    initialProviderQuery = route.initialProvider,
                    initialOpenScoped = route.initialScoped,
                    runtimeDiagnostics = runtimeDiagnostics,
                    onDismissRuntimeDiagnostics = onDismissRuntimeDiagnostics,
                )

                PiSettingsRoute.DeviceCapabilities -> DeviceCapabilityScreen(
                    store = DeviceCapabilityStore.get(LocalContext.current),
                    onBack = ::popRoute,
                    contentPadding = contentPadding,
                    advanced = advanced,
                    extensionsAccess = extensionsAccess,
                    restartEngine = restartEngine,
                    isTurnRunning = isTurnRunning,
                )

                is PiSettingsRoute.Resources -> app.pi.ui.resources.ResourcesHubScreen(
                    contentPadding = contentPadding,
                    startOnProject = route.startOnProject,
                    onBack = ::popRoute,
                    access = extensionsAccess,
                    advanced = advanced,
                    onOpenCommandSettings = { pushRoute(PiSettingsRoute.Group("resources")) },
                    onSettingsSynced = {
                        onExternalSettingsWrite()
                        writeEpoch++
                    },
                )

                is PiSettingsRoute.Group -> when (route.groupId) {
                    "tools" -> ToolsScreen(
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        advanced = advanced,
                        extensionsAccess = extensionsAccess,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                    )

                    "prompts" -> app.pi.ui.resources.SystemPromptHostScreen(
                        contentPadding = contentPadding,
                        access = extensionsAccess,
                        store = activeStore,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                    )

                    "appearance" -> AppearanceScreen(
                        store = activeStore,
                        agentDir = activeAgentDir,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        knownThemes = knownThemes,
                        themeError = themeError,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                    )

                    "messages" -> ChatMessagesScreen(
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                        highlightKey = route.highlightKey,
                    )

                    "compaction" -> CompactionScreen(
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                        contextUsage = liveContextUsage,
                        activeModelLabel = liveModelLabel,
                        isCompacting = isCompacting,
                        onRunCompaction = onRunCompaction,
                        availableModels = availableModels,
                        onLoadAvailableModels = onLoadAvailableModels,
                        highlightKey = route.highlightKey,
                    )

                    "retry" -> NetworkRetryScreen(
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                        highlightKey = route.highlightKey,
                    )

                    "resources" -> PackageCommandOptionsScreen(
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        onSettingWritten = handleSettingWritten,
                        onBack = ::popRoute,
                        onRestartEngine = { setRestartPrompt(true) },
                        highlightKey = route.highlightKey,
                    )

                    else -> SettingsGroupScreen(
                        groupId = route.groupId,
                        store = activeStore,
                        freshness = rowsEpoch,
                        contentPadding = contentPadding,
                        onBack = ::popRoute,
                        highlightKey = route.highlightKey,
                        knownThemes = knownThemes,
                        themeNotes = themeNotes,
                        themeError = themeError,
                        onSettingWritten = handleSettingWritten,
                        onRunAction = onRunAction,
                        hostActions = hostActions,
                        onRestartEngine = { setRestartPrompt(true) },
                        availableModels = availableModels,
                        onLoadAvailableModels = onLoadAvailableModels,
                    )
                }

                PiSettingsRoute.Home -> SettingsHome(
                    store = activeStore,
                    contentPadding = contentPadding,
                    onBack = onBack,
                    freshness = rowsEpoch,
                    onOpenGroup = { id ->
                        if (id == "resources") {
                            replaceFromHome(PiSettingsRoute.Resources())
                        } else {
                            replaceFromHome(PiSettingsRoute.Group(id))
                        }
                    },
                    onOpenKey = openSetting,
                    onOpenModels = openModelFlow,
                    activeModelLabel = liveModelLabel,
                    onOpenRuntime = { replaceFromHome(PiSettingsRoute.Runtime) },
                    runtimeSummary = runtimeHomeSummary,
                    onOpenMcp = { replaceFromHome(PiSettingsRoute.Mcp) },
                    onOpenUpdate = { setUpdateSheetOpen(true) },
                    updateOutcome = updateOutcome,
                    onOpenDeviceCapabilities = { replaceFromHome(PiSettingsRoute.DeviceCapabilities) },
                    onOpenLicenses = { replaceFromHome(PiSettingsRoute.Licenses) },
                )
            }
        }

        // Unified Navigation 3 NavDisplay powered by PiTwoPaneSceneStrategy:
        // stays mounted across phone / foldable / tablet / desktop resizes without tearing down
        // ViewModelStore or SaveableStateHolder, and automatically pairs SettingsHome + detail
        // routes while letting Resources expand full-width.
        val settingsTwoPaneStrategy = rememberPiTwoPaneSceneStrategy<NavKey>(
            minWidthClass = PiWidthClass.Medium,
            useFixedListWidth = true,
        )
        SharedTransitionLayout {
            val sharedScope = this
            val renderEntry: @Composable (PiSettingsRoute) -> Unit = { route ->
                val keyId = sharedKeyId(route)
                CompositionLocalProvider(
                    LocalPiSharedScope provides PiSharedScope(
                        sharedScope,
                        LocalNavAnimatedContentScope.current,
                    ),
                    LocalPiSharedKey provides keyId?.let { PiSharedKeys.settingsRow(it) },
                ) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        renderRoute(route)
                    }
                }
            }
            NavDisplay(
                backStack = settingsBackStack,
                onBack = {
                    if (settingsBackStack.size > 1) {
                        settingsBackStack.removeLastOrNull()
                    }
                },
                sharedTransitionScope = sharedScope,
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator(),
                ),
                sceneStrategies = listOf(settingsTwoPaneStrategy, SinglePaneSceneStrategy()),
                transitionSpec = { PiNavTransition.horizontal(forward = true) },
                popTransitionSpec = { PiNavTransition.horizontal(forward = false) },
                predictivePopTransitionSpec = { PiNavTransition.predictivePop() },
                entryProvider = entryProvider {
                    entry<PiSettingsRoute.Home>(
                        metadata = PiTwoPaneSceneStrategy.listPane(
                            detailPlaceholder = {
                                app.pi.ui.theme.PiTwoPaneEmptyDetail(
                                    scene = app.pi.ui.components.PiIllustrationScene.Models,
                                    title = tr("选择一个设置项", "Select a setting"),
                                    subtitle = tr(
                                        "从左侧目录进入模型、扩展、外观或运行环境配置。",
                                        "Choose Models, Extensions, Appearance, or Runtime from the left pane.",
                                    ),
                                )
                            },
                        ),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.Models>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.Resources> { renderEntry(it) }
                    entry<PiSettingsRoute.Mcp>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.Runtime>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.DeviceCapabilities>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.Licenses>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                    entry<PiSettingsRoute.Group>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) { renderEntry(it) }
                },
            )
        }
    }

    if (updateSheetOpen) {
        AppUpdateSheet(
            onDismiss = { setUpdateSheetOpen(false) },
            onOutcomeUpdated = { setUpdateOutcome(it) },
        )
    }

    // The 进程 section's "restart so these take effect" step. Two dialogs, not
    // one: the first states the cost before anything happens, the second reports
    // what the engine answered (it refuses on its own while a turn is running, and
    // its sentence is the one worth showing).
    if (restartPrompt) {
        PiSettingsDialog(
            onDismissRequest = { setRestartPrompt(false) },
            title = tr("重启引擎", "Restart Engine"),
            body = if (isTurnRunning()) {
                tr(
                    "现在有回合正在运行。重启会终止模型调用、工具调用与正在跑的命令，它们都不会恢复；" +
                        "已写入磁盘的会话不会丢失。",
                    "A turn is currently running. Restarting will abort the active model call, tool calls, and running commands; saved sessions will not be lost.",
                )
            } else {
                tr(
                    "重启会终止正在进行的回合，已写入磁盘的会话不会丢失。",
                    "Restarting interrupts any active turn. Sessions already written to disk will not be lost.",
                )
            },
            confirmationLabel = tr("重启", "Restart"),
            onConfirm = {
                setRestartPrompt(false)
                val engine = restartEngine
                if (engine == null) {
                    setRestartNote(
                        tr(
                            "重启未接入：设置页还没有拿到引擎的重启入口。文件与设置都已保存。",
                            "Restart unavailable: no engine restart handler is connected. Files and settings have been saved.",
                        ),
                    )
                } else {
                    scope.launch {
                        setRestartNote(
                            when (val outcome = engine(tr("设置里更改了进程开关", "Process settings changed"), false)) {
                                is EngineRestartCoordinator.Outcome.Ok ->
                                    tr("引擎已重启，新的进程设置已生效。", "Engine restarted. New process settings are now active.")

                                is EngineRestartCoordinator.Outcome.Refused -> outcome.message
                                is EngineRestartCoordinator.Outcome.Failed -> outcome.message
                            },
                        )
                    }
                }
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { setRestartPrompt(false) },
        )
    }

    val restartResult = restartNote
    if (restartResult != null) {
        PiSettingsDialog(
            onDismissRequest = { setRestartNote(null) },
            title = tr("重启引擎", "Restart Engine"),
            body = restartResult,
            confirmationLabel = tr("知道了", "OK"),
            onConfirm = { setRestartNote(null) },
        )
    }
}

/**
 * 设置页要盯着的**外部改动**（交给 `PiDirectoryWatch` 做前缀匹配）。
 *
 * 只列 pi 读的文件与目录，不列 `sessions/`：会话目录在一个回合里会被反复写，把它算进来等于
 * 让设置页跟着对话的节奏重组，而设置页里没有任何一行显示会话。
 *
 * `SYSTEM.md` / `APPEND_SYSTEM.md` 是本轮加进来的：设置页有两条读它们的行（可编辑的两个
 * 提示词行）和一条显示它们的行（`PROMPT_SOURCE_KEY`），在「Pi 文件」或终端里改完必须让
 * 这几行重读。它们不是 `settings.json`，所以只能靠名字进这张表 —— 不加的话外部改动会一直
 * 停在旧值上，直到别的原因触发一次重组。
 */
private val SETTINGS_WATCHED = listOf(
    "settings.json",
    "models.json",
    "auth.json",
    "models-store.json",
    "trust.json",
    "mcp.json",
    "SYSTEM.md",
    "APPEND_SYSTEM.md",
    "extensions",
    "skills",
    "prompts",
    "themes",
)
