package app.pi.ui.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.BuildConfig
import app.pi.engine.EngineExitCause
import app.pi.engine.PiEngineSession
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.service.BackgroundProtection
import app.pi.packages.EngineRestartCoordinator
import app.pi.runtime.EnvironmentCheck
import app.pi.runtime.GuestEngine
import app.pi.runtime.PiPaths
import app.pi.runtime.RuntimeChoice
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.RuntimeSelection
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxCapability
import app.pi.ui.PiTopBar
import app.pi.ui.PiTopBarIcon
import app.pi.ui.RuntimeSwitchState
import app.pi.ui.components.PiCardGroup
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiInlineBanner
import app.pi.ui.components.PiMetaLine
import app.pi.ui.components.PiPrimaryButton
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.PiStatusBadge
import app.pi.ui.components.PiTextAction
import app.pi.ui.components.piClickable
import app.pi.ui.components.rememberPiClipboard
import app.pi.ui.models.ModelsCard
import app.pi.ui.models.ModelsCardPadding
import app.pi.ui.models.ModelsSectionLabel
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Redesigned Dual-System 「引擎与运行环境」 Screen.
 *
 * Built from the ground up around the isolated dual-system architecture (**Ubuntu 24.04** +
 * **Termux Native**) with ZERO legacy pre-launch probe gates:
 *  1. **Active Engine Hero Card**: instant (<5ms) active-system metrics (`Pi SDK`, `Node.js`,
 *     foreground service, home directory), Restart/Start control, and 1-tap dual-system
 *     [EnvironmentCheck] (`node`, `pi`, `git`, `rg`, `fd`).
 *  2. **Dual-System Switcher**: Ubuntu 24.04 vs Termux Native with per-system readiness,
 *     per-system disk size, one-tap atomic switch, and clean Termux/Ubuntu uninstall.
 *  3. **Context-Aware Execution Layer**:
 *     - Ubuntu active -> direct zero-probe 4-engine selector (`TAWCROOT`, `PRoot`, `Proroot`,
 *       `Chroot (Root)`) with instant local availability and fast Root refresh.
 *     - Termux active -> native Android Bionic execution & APT auto-relocation hook status.
 *  4. **Dual-System Storage & Safe Cleanup**: single-pass hardlink-deduplicated scan across BOTH
 *     systems separating Ubuntu, Termux, protected user data, and cleanable caches.
 *  5. **Diagnostics & System-Specific Maintenance**: recent unexpected incident card (never shown
 *     on intentional switches), redacted Diagnostics Report export, and active-system Repair/Rebuild.
 */
@Composable
fun RuntimeEngineScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    activeSystem: GuestSystem,
    onSelectSystem: (GuestSystem) -> Unit,
    onUninstallTermux: () -> Unit,
    onUninstallUbuntu: () -> Unit = {},
    activeEngine: () -> GuestEngine?,
    engineState: () -> PiEngineSession.EngineState?,
    engineDiagnostics: () -> EngineDiagnostics?,
    recentFailures: () -> List<String>,
    engineEntry: () -> String?,
    runtimeSwitch: RuntimeSwitchState,
    onSelectEngine: (GuestEngine) -> Unit,
    restartEngine: (suspend (reason: String, allowInterrupt: Boolean) -> EngineRestartCoordinator.Outcome)?,
    isTurnRunning: () -> Boolean,
    onStartEngine: () -> Unit,
    onRepairRuntime: () -> Unit,
    onRebuildRuntime: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = rememberPiClipboard()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette

    val paths = remember(context) {
        PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        )
    }
    val runtimePrefs = remember(context) { RuntimePreferences.get(context) }
    val runtimeSelection = remember(paths, runtimePrefs) { RuntimeSelection(paths, runtimePrefs) }
    val selectedEngine by runtimePrefs.selectedEngineFlow.collectAsStateWithLifecycle()

    val termuxCap = remember(context) {
        TermuxCapability.check(context.applicationInfo.targetSdkVersion, Build.SUPPORTED_ABIS)
    }

    var refreshEpoch by remember { mutableIntStateOf(0) }
    var storageEpoch by remember { mutableIntStateOf(0) }
    var rootCheckEpoch by remember { mutableIntStateOf(0) }
    var checkingRoot by remember { mutableStateOf(false) }

    var fastFacts by remember { mutableStateOf<RuntimeFacts.FastSnapshot?>(null) }
    var availability by remember { mutableStateOf<Map<GuestEngine, RuntimeSelection.Availability>>(emptyMap()) }
    var storage by remember { mutableStateOf<RuntimeFacts.StorageBreakdown?>(null) }
    var storageScanning by remember { mutableStateOf(true) }
    var bgStatus by remember { mutableStateOf<BackgroundProtection.Status?>(null) }
    var bgRefreshEpoch by remember { mutableIntStateOf(0) }
    var bgHardeningBusy by remember { mutableStateOf(false) }

    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerIsWarning by remember { mutableStateOf(false) }

    var envCheckRunning by remember { mutableStateOf(false) }
    var envCheckReport by remember { mutableStateOf<EnvironmentCheck.Report?>(null) }

    var showStderr by remember { mutableStateOf(false) }
    var reportText by remember { mutableStateOf<String?>(null) }
    var reportBusy by remember { mutableStateOf(false) }
    var showReportPreview by remember { mutableStateOf(false) }

    var restarting by remember { mutableStateOf(false) }
    var clearingCache by remember { mutableStateOf(false) }

    var confirmRestart by remember { mutableStateOf(false) }
    var confirmRepair by remember { mutableStateOf(false) }
    var confirmRebuild by remember { mutableStateOf(false) }
    var confirmUninstallTermux by remember { mutableStateOf(false) }
    var confirmUninstallUbuntu by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                bgRefreshEpoch++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun setNotice(text: String, warning: Boolean = false) {
        bannerText = text
        bannerIsWarning = warning
    }

    // Clear stale self-check report when switching between Ubuntu and Termux.
    LaunchedEffect(activeSystem) {
        if (envCheckReport?.system != activeSystem) {
            envCheckReport = null
        }
        reportText = null
    }

    // 1) Fast metadata snapshot (<5ms) + local Ubuntu container availability (zero 60s probes).
    LaunchedEffect(activeSystem, selectedEngine, refreshEpoch, runtimeSwitch.inFlight, PiLocale.isZh) {
        val loaded = withContext(Dispatchers.IO) {
            val fast = RuntimeFacts(paths).readFast(activeSystem)
            val availMap = if (activeSystem == GuestSystem.Ubuntu) {
                GuestEngine.entries.associateWith { runtimeSelection.availability(it, forceRefreshRoot = false) }
            } else {
                emptyMap()
            }
            fast to availMap
        }
        fastFacts = loaded.first
        if (activeSystem == GuestSystem.Ubuntu) {
            availability = loaded.second
        }
    }

    // Dedicated on-demand Root refresh for Chroot row.
    LaunchedEffect(rootCheckEpoch) {
        if (rootCheckEpoch == 0) return@LaunchedEffect
        checkingRoot = true
        val chrootAvail = withContext(Dispatchers.IO) {
            runtimeSelection.availability(GuestEngine.Chroot, forceRefreshRoot = true)
        }
        availability = availability + (GuestEngine.Chroot to chrootAvail)
        checkingRoot = false
        setNotice(
            if (chrootAvail.available) {
                tr("已检测到 Root 与 chroot 可用。", "Root & chroot detected and ready.")
            } else {
                chrootAvail.detail ?: tr("未检测到可用的 Root（su）权限。", "No usable Root (su) permission found.")
            },
            warning = !chrootAvail.available,
        )
    }

    // 2) Asynchronous single-pass hardlink-deduplicated dual-system storage scan.
    LaunchedEffect(storageEpoch, refreshEpoch, activeSystem, runtimeSwitch.inFlight) {
        storageScanning = true
        val measured = withContext(Dispatchers.IO) {
            runCatching { RuntimeFacts(paths).measureStorage(context.cacheDir) }.getOrNull()
        }
        if (measured != null) storage = measured
        storageScanning = false
    }

    // 3) Background permissions audit (re-checked automatically when returning from Android Settings).
    LaunchedEffect(bgRefreshEpoch, refreshEpoch) {
        bgStatus = withContext(Dispatchers.IO) {
            runCatching { BackgroundProtection.audit(context) }.getOrNull()
        }
    }

    val liveState = engineState()
    val liveEngine = activeEngine()
    val lastExit = engineDiagnostics()
    val failures = recentFailures()
    val entryLabel = engineEntry()

    suspend fun ensureReport(): String {
        reportText?.let { return it }
        reportBusy = true
        val built = try {
            withContext(Dispatchers.IO) {
                DiagnosticsReport.build(
                    context = context,
                    paths = paths,
                    engine = engineDiagnostics(),
                    failures = recentFailures(),
                    engineEntry = entryLabel,
                )
            }
        } finally {
            reportBusy = false
        }
        reportText = built
        return built
    }

    fun runEnvironmentCheck() {
        if (envCheckRunning) return
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        envCheckRunning = true
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                EnvironmentCheck.run(
                    paths = paths,
                    storage = android.os.Environment.getExternalStorageDirectory(),
                    system = activeSystem,
                    ubuntuEngine = if (activeSystem == GuestSystem.Ubuntu) (liveEngine ?: selectedEngine) else null,
                )
            }
            envCheckReport = report
            envCheckRunning = false
            setNotice(
                if (report.ok) {
                    tr(
                        "环境自检通过（${report.engineLabel} · ${report.durationMs} ms）。",
                        "Environment check passed (${report.engineLabel} · ${report.durationMs} ms).",
                    )
                } else {
                    tr("环境自检发现异常，请展开结果查看详情。", "Environment check found issues; see details below.")
                },
                warning = !report.ok,
            )
        }
    }

    fun runCacheCleanup() {
        if (clearingCache) return
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        clearingCache = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                RuntimeFacts(paths).clearSafeCaches(
                    appCacheDir = context.cacheDir,
                    sweepProrootConfigs = { runtimeSelection.sweepProrootConfigs().dead },
                )
            }
            clearingCache = false
            storageEpoch++
            refreshEpoch++
            val freedText = if (res.freedBytes > 0L) RuntimeFacts.formatBytes(res.freedBytes) else "0 B"
            setNotice(
                tr(
                    "已安全清理双系统缓存（释放 $freedText），用户数据与已装软件未受影响。",
                    "Safely cleared dual-system caches ($freedText freed); user data and installed packages untouched.",
                ),
            )
        }
    }

    fun requestSystemSwitch(target: GuestSystem) {
        if (target == activeSystem || runtimeSwitch.inFlight) return
        if (isTurnRunning()) {
            setNotice(
                tr("当前有回合正在运行，请等待结束后再切换系统。", "A turn is currently running; wait for it to finish before switching systems."),
                warning = true,
            )
            return
        }
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSelectSystem(target)
    }

    val listState = rememberLazyListState()
    val scrolled by remember(listState) {
        computedStateOf { listState.canScrollBackward }
    }

    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(
            title = tr("引擎与运行环境", "Engine & Runtime"),
            onBack = onBack,
            scrolled = scrolled,
            actions = {
                PiTopBarIcon(
                    icon = PiIcons.Refresh,
                    contentDescription = tr("刷新状态", "Refresh status"),
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        reportText = null
                        refreshEpoch++
                        storageEpoch++
                    },
                )
            },
        )

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(PiSpacing.small),
        ) {
            // Instant feedback banner
            val notice = bannerText
            if (notice != null) {
                item(key = "banner", contentType = "banner") {
                    val tone = if (bannerIsWarning) palette.warning else palette.accent
                    PiInlineBanner(
                        text = notice,
                        tone = tone,
                        icon = if (bannerIsWarning) PiIcons.Warning else PiIcons.CheckCircle,
                        onDismiss = { bannerText = null },
                        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    )
                }
            }

            // =================================================================
            // 1. Active Engine Hero Card + Inline Dual-System Environment Check
            // =================================================================
            item(key = "hero", contentType = "card") {
                ActiveEngineHeroCard(
                    activeSystem = activeSystem,
                    liveState = liveState,
                    liveEngine = liveEngine,
                    selectedEngine = selectedEngine,
                    fastFacts = fastFacts,
                    runtimeSwitch = runtimeSwitch,
                    restarting = restarting,
                    envCheckRunning = envCheckRunning,
                    onStart = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStartEngine()
                        setNotice(tr("正在启动引擎…", "Starting engine…"))
                    },
                    onRestart = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        confirmRestart = true
                    },
                    onEnvCheck = { runEnvironmentCheck() },
                )
            }

            if (envCheckReport != null || envCheckRunning) {
                item(key = "env-check", contentType = "card") {
                    EnvironmentCheckResultCard(
                        running = envCheckRunning,
                        report = envCheckReport,
                        activeSystem = activeSystem,
                        onDismiss = { envCheckReport = null },
                    )
                }
            }

            // =================================================================
            // 1b. Minimal Background Permissions Card (3 system permissions)
            // =================================================================
            bgStatus?.let { status ->
                item(key = "bg-permissions", contentType = "card") {
                    BackgroundPermissionsCard(
                        status = status,
                        hardeningBusy = bgHardeningBusy,
                        onBatteryClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (status.ignoringBatteryOptimizations) {
                                BackgroundProtection.openOemBackgroundSettings(context)
                            } else {
                                BackgroundProtection.requestIgnoreBatteryOptimizations(context)
                            }
                        },
                        onNotificationClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            BackgroundProtection.openNotificationSettings(context)
                        },
                        onChildProcessClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (status.rootAvailable || status.shizukuReady) {
                                if (!bgHardeningBusy) {
                                    bgHardeningBusy = true
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            BackgroundProtection.applyPrivilegedHardening(context)
                                        }
                                        bgHardeningBusy = false
                                        bgRefreshEpoch++
                                        setNotice(res.detail, warning = !res.ok)
                                    }
                                }
                            } else {
                                BackgroundProtection.openDeveloperOptions(context)
                            }
                        },
                    )
                }
            }

            // =================================================================
            // 2. Dual-System Switcher (Ubuntu 24.04 vs Termux Native)
            // =================================================================
            item(key = "label:system", contentType = "label") {
                ModelsSectionLabel(tr("运行系统", "Guest System"), Modifier.padding(top = 8.dp))
            }
            item(key = "system-card", contentType = "card") {
                DualSystemSwitcherCard(
                    activeSystem = activeSystem,
                    fastFacts = fastFacts,
                    storage = storage,
                    termuxCap = termuxCap,
                    busy = runtimeSwitch.inFlight,
                    onSelect = ::requestSystemSwitch,
                    onRequestUninstallTermux = {
                        if (activeSystem == GuestSystem.Termux && isTurnRunning()) {
                            setNotice(
                                tr("当前有回合正在运行，请等待结束后再卸载 Termux。", "A turn is currently running; wait for it to finish before uninstalling Termux."),
                                warning = true,
                            )
                        } else {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            confirmUninstallTermux = true
                        }
                    },
                    onRequestUninstallUbuntu = {
                        if (activeSystem == GuestSystem.Ubuntu && isTurnRunning()) {
                            setNotice(
                                tr("当前有回合正在运行，请等待结束后再卸载 Ubuntu。", "A turn is currently running; wait for it to finish before uninstalling Ubuntu."),
                                warning = true,
                            )
                        } else {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            confirmUninstallUbuntu = true
                        }
                    },
                )
            }

            // =================================================================
            // 3. Context-Aware Execution Layer (Ubuntu Engines OR Termux Native)
            // =================================================================
            item(key = "label:executor", contentType = "label") {
                ModelsSectionLabel(
                    if (activeSystem == GuestSystem.Termux) {
                        tr("原生执行层", "Native Execution")
                    } else {
                        tr("Ubuntu 容器引擎", "Ubuntu Container Engine")
                    },
                    Modifier.padding(top = 8.dp),
                )
            }
            item(key = "executor-card", contentType = "card") {
                if (activeSystem == GuestSystem.Termux) {
                    TermuxNativeExecutionCard(
                        fastFacts = fastFacts,
                    )
                } else {
                    UbuntuContainerEngineCard(
                        selectedEngine = selectedEngine,
                        liveEngine = liveEngine,
                        availability = availability,
                        busy = runtimeSwitch.inFlight,
                        checkingRoot = checkingRoot,
                        onSelectEngine = { engine ->
                            if (!runtimeSwitch.inFlight) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelectEngine(engine)
                            }
                        },
                        onRefreshRoot = {
                            if (!checkingRoot && !runtimeSwitch.inFlight) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                rootCheckEpoch++
                            }
                        },
                    )
                }
            }

            // =================================================================
            // 4. Dual-System Storage & Safe Cache Cleanup
            // =================================================================
            item(key = "label:storage", contentType = "label") {
                ModelsSectionLabel(tr("存储与缓存", "Storage & Cache"), Modifier.padding(top = 8.dp))
            }
            item(key = "storage-card", contentType = "card") {
                DualSystemStorageCard(
                    breakdown = storage,
                    scanning = storageScanning,
                    clearing = clearingCache,
                    onRescan = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        storageEpoch++
                    },
                    onClearCaches = { runCacheCleanup() },
                )
            }

            // =================================================================
            // 5. Diagnostics & System-Specific Maintenance
            // =================================================================
            item(key = "label:diag", contentType = "label") {
                ModelsSectionLabel(tr("诊断与维护", "Diagnostics & Maintenance"), Modifier.padding(top = 8.dp))
            }

            if (lastExit != null || failures.isNotEmpty()) {
                item(key = "incident-card", contentType = "card") {
                    RecentIncidentCard(
                        lastExit = lastExit,
                        failures = failures,
                        showStderr = showStderr,
                        onToggleStderr = { showStderr = !showStderr },
                    )
                }
            }

            item(key = "report-card", contentType = "card") {
                DiagnosticsExportCard(
                    busy = reportBusy,
                    onCopy = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch {
                            val text = ensureReport()
                            clipboard.copy(tr("Pi 诊断报告", "Pi Diagnostics Report"), text)
                            setNotice(tr("已复制脱敏诊断报告到剪贴板。", "Copied redacted diagnostics report to clipboard."))
                        }
                    },
                    onShare = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch {
                            val text = ensureReport()
                            val msg = DiagnosticsExport.share(context, text, DiagnosticsExport.fileName())
                            setNotice(msg)
                        }
                    },
                    onPreview = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch {
                            ensureReport()
                            showReportPreview = true
                        }
                    },
                    onSave = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch {
                            val text = ensureReport()
                            val msg = withContext(Dispatchers.IO) {
                                DiagnosticsExport.saveToDownloads(context, text, DiagnosticsExport.fileName())
                            }
                            setNotice(msg)
                        }
                    },
                )
            }

            item(key = "maintenance-card", contentType = "card") {
                SystemMaintenanceCard(
                    activeSystem = activeSystem,
                    busy = runtimeSwitch.inFlight,
                    onRepair = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        confirmRepair = true
                    },
                    onRebuild = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        confirmRebuild = true
                    },
                )
            }

            // Compact build & device footer
            item(key = "build-footer", contentType = "card") {
                PiCardGroup(
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                ) {
                    item(key = "ver", contentPadding = PaddingValues(0.dp)) {
                        InfoFactRow(
                            label = tr("应用版本", "App Version"),
                            value = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        )
                    }
                    item(key = "abi", contentPadding = PaddingValues(0.dp)) {
                        InfoFactRow(
                            label = tr("设备与架构", "Android & ABI"),
                            value = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
                        )
                    }
                    item(key = "rev", contentPadding = PaddingValues(0.dp)) {
                        InfoFactRow(
                            label = tr("当前环境版本戳", "Active Revision"),
                            value = fastFacts?.stampRevision ?: tr("未就绪", "Not ready"),
                        )
                    }
                }
            }
        }
    }

    // =========================================================================
    // Dialogs
    // =========================================================================
    if (confirmRestart) {
        PiSettingsDialog(
            onDismissRequest = { confirmRestart = false },
            title = tr("重启引擎", "Restart Engine"),
            body = if (isTurnRunning()) {
                tr(
                    "当前有回合正在执行。重启将等待安全停止或拒绝中断，已写入磁盘的会话不会丢失。",
                    "A turn is currently running. Saved sessions on disk will not be lost.",
                )
            } else {
                tr(
                    "重新拉起当前系统的本地 Node 与 Pi SDK 宿主进程，已保存的会话与设置不会丢失。",
                    "Restart the local Node & Pi SDK host for the active system. Saved sessions and settings are preserved.",
                )
            },
            confirmationLabel = tr("重启", "Restart"),
            onConfirm = {
                confirmRestart = false
                val fn = restartEngine
                if (fn == null) {
                    setNotice(tr("重启入口未接入。", "Restart handler unavailable."), warning = true)
                } else {
                    restarting = true
                    scope.launch {
                        val outcome = fn(tr("引擎页手动重启", "Manual restart from Engine screen"), false)
                        restarting = false
                        when (outcome) {
                            is EngineRestartCoordinator.Outcome.Ok -> {
                                setNotice(tr("引擎已重启并就绪。", "Engine restarted and ready."))
                                refreshEpoch++
                            }
                            is EngineRestartCoordinator.Outcome.Refused -> setNotice(outcome.message, warning = true)
                            is EngineRestartCoordinator.Outcome.Failed -> setNotice(outcome.message, warning = true)
                        }
                    }
                }
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmRestart = false },
        )
    }

    if (confirmRepair) {
        val isTermux = activeSystem == GuestSystem.Termux
        PiSettingsDialog(
            onDismissRequest = { confirmRepair = false },
            title = if (isTermux) {
                tr("修复 Termux Pi 引擎", "Repair Termux Pi Engine")
            } else {
                tr("无损修复 Ubuntu 运行时", "Repair Ubuntu Runtime")
            },
            body = if (isTermux) {
                tr(
                    "重新解压内置 Pi SDK 与 sdk-host，并检查 APT 自动重定位钩子。不会删除你通过 pkg 安装的软件、~/.pi/agent 或 ~/projects。",
                    "Re-extracts built-in Pi SDK & sdk-host and verifies the APT auto-relocation hook. User pkg packages, ~/.pi/agent, and ~/projects are preserved.",
                )
            } else {
                tr(
                    "按内置载荷重新校验并覆盖系统核心文件，不删除你通过 apt/npm/pip 安装的软件、~/.pi/agent 或 ~/projects。",
                    "Re-verifies and re-extracts built-in core payloads without deleting apt/npm/pip packages, ~/.pi/agent, or ~/projects.",
                )
            },
            confirmationLabel = tr("开始修复", "Repair"),
            onConfirm = {
                confirmRepair = false
                onRepairRuntime()
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmRepair = false },
        )
    }

    if (confirmRebuild) {
        val isTermux = activeSystem == GuestSystem.Termux
        PiSettingsDialog(
            onDismissRequest = { confirmRebuild = false },
            title = if (isTermux) {
                tr("重装 Termux 环境", "Reinstall Termux Environment")
            } else {
                tr("重建 Ubuntu 容器", "Rebuild Ubuntu Container")
            },
            body = if (isTermux) {
                tr(
                    "将清空 Termux 的 \$PREFIX（tmx/usr）与包缓存并重新部署。tmx/home 下的 ~/.pi/agent、~/projects 以及 Ubuntu 系统完全不受影响。",
                    "Wipes Termux \$PREFIX (tmx/usr) and package caches and reinstalls cleanly. ~/.pi/agent, ~/projects under tmx/home, and Ubuntu remain untouched.",
                )
            } else {
                tr(
                    "将删除 Ubuntu 容器系统目录并重新解压（你在容器内手动安装的 apt/npm/pip 软件会被清除）。~/.pi/agent、~/projects、persist 与 Termux 系统会被完整保留。",
                    "Deletes and re-extracts the Ubuntu container rootfs (custom apt/npm/pip packages will be removed). ~/.pi/agent, ~/projects, persist, and Termux are preserved.",
                )
            },
            confirmationLabel = if (isTermux) tr("重装 Termux", "Reinstall") else tr("重建 Ubuntu", "Rebuild"),
            confirmationTone = palette.error,
            onConfirm = {
                confirmRebuild = false
                onRebuildRuntime()
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmRebuild = false },
        )
    }

    if (confirmUninstallTermux) {
        PiSettingsDialog(
            onDismissRequest = { confirmUninstallTermux = false },
            title = tr("卸载 Termux 原生系统", "Uninstall Termux Native System"),
            body = tr(
                "将删除整个 Termux 目录（<files>/tmx 与 <cache>/tmx），释放全部占用空间。若当前正在使用 Termux，会自动切回 Ubuntu 24.04。Ubuntu 的会话、设置与项目完全不受影响。",
                "Deletes the entire Termux tree (<files>/tmx and <cache>/tmx) to free disk space. If Termux is currently active, Pi will switch back to Ubuntu 24.04. Ubuntu data is untouched.",
            ),
            confirmationLabel = tr("确认卸载", "Uninstall"),
            confirmationTone = palette.error,
            onConfirm = {
                confirmUninstallTermux = false
                onUninstallTermux()
                refreshEpoch++
                storageEpoch++
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmUninstallTermux = false },
        )
    }

    if (confirmUninstallUbuntu) {
        PiSettingsDialog(
            onDismissRequest = { confirmUninstallUbuntu = false },
            title = tr("卸载 Ubuntu 24.04 容器", "Uninstall Ubuntu 24.04 Container"),
            body = tr(
                "将删除 Ubuntu 系统文件、内置 Node 与 Pi 引擎以释放空间；若当前正在使用 Ubuntu，会自动切换到 Termux 原生系统。你的会话、认证、扩展、设置（~/.pi/agent）与项目（~/projects）会完整保留，日后切回 Ubuntu 时直接从 APK 离线重新解包，无需联网。",
                "Deletes Ubuntu system files, Node, and Pi runtime to free disk space; if Ubuntu is currently active, Pi switches to Termux Native automatically. Sessions, auth, extensions, settings (~/.pi/agent) and projects (~/projects) are preserved, and switching back to Ubuntu later unpacks offline from the APK with no internet needed.",
            ),
            confirmationLabel = tr("确认卸载", "Uninstall"),
            confirmationTone = palette.error,
            onConfirm = {
                confirmUninstallUbuntu = false
                onUninstallUbuntu()
                refreshEpoch++
                storageEpoch++
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmUninstallUbuntu = false },
        )
    }

    if (showReportPreview) {
        val preview = reportText.orEmpty()
        PiSettingsDialog(
            onDismissRequest = { showReportPreview = false },
            title = tr("诊断报告预览", "Diagnostics Report Preview"),
            content = {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    shape = PiShapes.cardInner,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    SelectionContainer {
                        Text(
                            preview,
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                            style = PiTheme.text.monoSmall,
                            color = palette.text,
                        )
                    }
                }
            },
            confirmationLabel = tr("复制全文", "Copy All"),
            onConfirm = {
                clipboard.copy(tr("Pi 诊断报告", "Pi Diagnostics Report"), preview)
                showReportPreview = false
                setNotice(tr("已复制脱敏诊断报告到剪贴板。", "Copied redacted diagnostics report to clipboard."))
            },
            dismissalLabel = tr("关闭", "Close"),
            onDismissButton = { showReportPreview = false },
        )
    }
}

// =============================================================================
// Section Composables
// =============================================================================

@Composable
private fun ActiveEngineHeroCard(
    activeSystem: GuestSystem,
    liveState: PiEngineSession.EngineState?,
    liveEngine: GuestEngine?,
    selectedEngine: GuestEngine,
    fastFacts: RuntimeFacts.FastSnapshot?,
    runtimeSwitch: RuntimeSwitchState,
    restarting: Boolean,
    envCheckRunning: Boolean,
    onStart: () -> Unit,
    onRestart: () -> Unit,
    onEnvCheck: () -> Unit,
) {
    val palette = PiTheme.palette
    val statusColor = when {
        runtimeSwitch.inFlight || restarting -> palette.accent
        liveState == PiEngineSession.EngineState.Ready -> palette.success
        liveState == PiEngineSession.EngineState.Busy -> palette.accent
        liveState == PiEngineSession.EngineState.Starting -> palette.warning
        liveState == PiEngineSession.EngineState.Failed -> palette.error
        else -> palette.muted
    }
    val statusTitle = when {
        runtimeSwitch.inFlight -> tr("切换中", "Switching")
        restarting -> tr("重启中", "Restarting")
        liveState == PiEngineSession.EngineState.Ready -> tr("运行中", "Running")
        liveState == PiEngineSession.EngineState.Busy -> tr("回合执行中", "Turn Active")
        liveState == PiEngineSession.EngineState.Starting -> tr("启动中", "Starting")
        liveState == PiEngineSession.EngineState.Failed -> tr("异常退出", "Exited")
        else -> tr("已停止", "Stopped")
    }
    val executorSubtitle = when (activeSystem) {
        GuestSystem.Termux -> tr("Termux 原生系统 · Android Bionic", "Termux Native · Android Bionic")
        GuestSystem.Ubuntu -> {
            val eng = liveEngine ?: selectedEngine
            tr("Ubuntu 24.04 · ${RuntimeChoice.displayName(eng)}", "Ubuntu 24.04 · ${RuntimeChoice.displayName(eng)}")
        }
    }
    val serviceValue = when {
        fastFacts == null -> "—"
        fastFacts.serviceRunning && fastFacts.wakeLockHeld -> tr("保活 · 唤醒锁", "Alive · WakeLock")
        fastFacts.serviceRunning -> tr("运行中", "Running")
        else -> tr("未运行", "Idle")
    }
    val isStoppedOrDead = liveState == null ||
        liveState == PiEngineSession.EngineState.Stopped ||
        liveState == PiEngineSession.EngineState.Failed

    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top status header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (runtimeSwitch.inFlight || restarting || liveState == PiEngineSession.EngineState.Starting) {
                    PiSpinner(size = 14.dp, strokeWidth = 2.dp, color = statusColor)
                } else {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        statusTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.text,
                    )
                    Text(
                        executorSubtitle,
                        style = PiTheme.text.meta,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                fastFacts?.engineStartupMs?.let { ms ->
                    Text(
                        text = formatStartupMs(ms),
                        style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
            }

            // In-flight atomic switch strip
            if (runtimeSwitch.inFlight) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = PiShapes.cardInner,
                    color = palette.accent.copy(alpha = 0.08f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PiSpinner(size = 14.dp, strokeWidth = 1.8.dp, color = palette.accent)
                        Text(
                            runtimeSwitch.label ?: tr("正在原子切换运行环境…", "Switching runtime atomically…"),
                            style = PiTheme.text.meta,
                            color = palette.text,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // 2x2 real active-system metrics grid
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroMetricTile(
                        label = "Pi SDK",
                        value = fastFacts?.piVersion ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    HeroMetricTile(
                        label = "Node.js",
                        value = fastFacts?.nodeVersion ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroMetricTile(
                        label = tr("前台保活", "Keep-Alive"),
                        value = serviceValue,
                        modifier = Modifier.weight(1f),
                    )
                    HeroMetricTile(
                        label = tr("宿主家目录", "Guest Home"),
                        value = if (activeSystem == GuestSystem.Termux) "~/ (tmx/home)" else "/root",
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Primary action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiPrimaryButton(
                    label = if (isStoppedOrDead) tr("启动引擎", "Start Engine") else tr("重启引擎", "Restart Engine"),
                    leadingIcon = if (isStoppedOrDead) PiIcons.Play else PiIcons.Refresh,
                    enabled = !runtimeSwitch.inFlight && !restarting,
                    onClick = if (isStoppedOrDead) onStart else onRestart,
                    modifier = Modifier.weight(1f),
                )
                PiSecondaryButton(
                    label = if (envCheckRunning) tr("自检中…", "Checking…") else tr("环境自检", "Self-Check"),
                    leadingIcon = PiIcons.Verified,
                    enabled = !envCheckRunning && !runtimeSwitch.inFlight,
                    onClick = onEnvCheck,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HeroMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    Surface(
        modifier = modifier,
        shape = PiShapes.cardInner,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                label,
                style = PiTheme.text.meta,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = PiTheme.text.meta.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = PiFontFeatures.TABULAR,
                ),
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EnvironmentCheckResultCard(
    running: Boolean,
    report: EnvironmentCheck.Report?,
    activeSystem: GuestSystem,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    tr("环境自检结果", "Environment Self-Check"),
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                if (report != null) {
                    Text(
                        text = "${report.engineLabel} · ${report.durationMs} ms",
                        style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        color = palette.muted,
                        maxLines = 1,
                    )
                    PiStatusBadge(
                        label = if (report.ok) tr("通过", "Pass") else tr("异常", "Issues"),
                        tone = if (report.ok) palette.success else palette.error,
                        dot = true,
                    )
                }
            }
            if (running) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PiSpinner(size = 15.dp, strokeWidth = 1.8.dp, color = palette.accent)
                    Text(
                        if (activeSystem == GuestSystem.Termux) {
                            tr("正在 Termux 原生环境中验证 node / pi / git / rg / fd…", "Checking node / pi / git / rg / fd in Termux…")
                        } else {
                            tr("正在 Ubuntu 容器中验证 node / pi / git / rg / fd…", "Checking node / pi / git / rg / fd in Ubuntu…")
                        },
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                }
            } else if (report != null) {
                if (report.launchError != null) {
                    Text(
                        report.launchError,
                        style = PiTheme.text.monoSmall,
                        color = palette.error,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        report.items.forEach { item ->
                            val tone = when {
                                item.ok -> palette.success
                                item.required -> palette.error
                                else -> palette.warning
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(tone),
                                )
                                Text(
                                    item.name,
                                    style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.text,
                                    modifier = Modifier.width(46.dp),
                                )
                                Text(
                                    item.version ?: if (item.ok) "ok" else tr("未安装", "missing"),
                                    style = PiTheme.text.monoSmall,
                                    color = if (item.ok) palette.muted else tone,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    PiTextAction(
                        label = tr("收起", "Dismiss"),
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun DualSystemSwitcherCard(
    activeSystem: GuestSystem,
    fastFacts: RuntimeFacts.FastSnapshot?,
    storage: RuntimeFacts.StorageBreakdown?,
    termuxCap: TermuxCapability,
    busy: Boolean,
    onSelect: (GuestSystem) -> Unit,
    onRequestUninstallTermux: () -> Unit,
    onRequestUninstallUbuntu: () -> Unit,
) {
    val palette = PiTheme.palette
    val ubuntuSelected = activeSystem == GuestSystem.Ubuntu
    val termuxSelected = activeSystem == GuestSystem.Termux
    val termuxInstalled = fastFacts?.termuxInstalled == true
    val termuxReady = fastFacts?.termuxReady == true
    val ubuntuUnpacked = fastFacts?.ubuntuUnpacked == true
    val ubuntuReady = fastFacts?.ubuntuReady == true

    val ubuntuSize = storage?.ubuntuTotalBytes?.takeIf { it > 0L }?.let(RuntimeFacts::formatBytes)
    val ubuntuReclaimSize = storage?.ubuntuSystemBytes?.takeIf { it > 0L }?.let(RuntimeFacts::formatBytes)
    val termuxSize = storage?.termuxTotalBytes?.takeIf { it > 0L }?.let(RuntimeFacts::formatBytes)

    PiCardGroup(
        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
    ) {
        // Ubuntu 24.04 row
        item(key = "sys:ubuntu", contentPadding = PaddingValues(0.dp)) {
            SystemOptionRow(
                title = tr("Ubuntu 24.04 容器", "Ubuntu 24.04 Container"),
                subtitle = tr(
                    "完整 glibc Linux 发行版与 apt 生态，内置离线包，无需网络即可启动。",
                    "Full glibc Linux container with apt ecosystem; bundled offline and ready anywhere.",
                ),
                activeBadge = if (ubuntuSelected) tr("当前系统", "Active") else null,
                activeBadgeTone = palette.success,
                metaLabel = listOfNotNull(
                    ubuntuSize,
                    when {
                        ubuntuSelected -> null
                        ubuntuReady -> tr("已就绪", "Ready")
                        else -> tr("未解包", "Not unpacked")
                    },
                ).joinToString(" · ").takeIf { it.isNotEmpty() },
                selected = ubuntuSelected,
                enabled = !busy,
                onClick = { onSelect(GuestSystem.Ubuntu) },
            )
        }
        // Termux Native row
        item(key = "sys:termux", contentPadding = PaddingValues(0.dp)) {
            SystemOptionRow(
                title = tr("Termux 原生系统", "Termux Native System"),
                subtitle = if (!termuxCap.supported) {
                    termuxCap.reason ?: tr("当前构建或架构不支持 Termux 原生执行。", "Current build or ABI does not support native Termux.")
                } else {
                    tr(
                        "Android Bionic 原生零转译执行，极速冷启动，独立数据区（~/.pi/agent 与 projects 互不干扰）。",
                        "Zero-translation native Bionic execution with fast startup and strictly isolated user data.",
                    )
                },
                activeBadge = when {
                    termuxSelected -> tr("当前系统", "Active")
                    termuxInstalled && !termuxReady && termuxCap.supported -> tr("待补全", "Incomplete")
                    else -> null
                },
                activeBadgeTone = if (termuxSelected) palette.success else palette.warning,
                metaLabel = listOfNotNull(
                    termuxSize,
                    when {
                        !termuxCap.supported -> tr("不支持", "Unsupported")
                        termuxSelected -> null
                        termuxReady -> tr("已就绪", "Ready")
                        termuxInstalled -> null
                        else -> tr("可部署", "Installable")
                    },
                ).joinToString(" · ").takeIf { it.isNotEmpty() },
                selected = termuxSelected,
                enabled = !busy && termuxCap.supported,
                onClick = { onSelect(GuestSystem.Termux) },
            )
        }

        if (ubuntuUnpacked && termuxReady) {
            item(key = "sys:uninstall-ubuntu", contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piClickable(
                            enabled = !busy,
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Click,
                            onClick = onRequestUninstallUbuntu,
                        )
                        .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        PiIcons.Delete,
                        contentDescription = null,
                        tint = palette.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        tr("卸载 Ubuntu 容器并释放空间", "Uninstall Ubuntu & free space"),
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = palette.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (ubuntuReclaimSize != null) {
                        Text(
                            ubuntuReclaimSize,
                            style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            color = palette.muted,
                        )
                    }
                }
            }
        }

        if (termuxInstalled) {
            item(key = "sys:uninstall-termux", contentPadding = PaddingValues(0.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piClickable(
                            enabled = !busy,
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Click,
                            onClick = onRequestUninstallTermux,
                        )
                        .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        PiIcons.Delete,
                        contentDescription = null,
                        tint = palette.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        tr("卸载 Termux 系统并释放空间", "Uninstall Termux & free space"),
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = palette.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (termuxSize != null) {
                        Text(
                            termuxSize,
                            style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            color = palette.muted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemOptionRow(
    title: String,
    subtitle: String,
    activeBadge: String?,
    activeBadgeTone: Color,
    metaLabel: String?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                enabled = enabled && !selected,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(ModelsCardPadding),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioDot(selected = selected, enabled = enabled)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    title,
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                    color = if (enabled) palette.text else palette.muted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!metaLabel.isNullOrBlank()) {
                    Text(
                        metaLabel,
                        style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
                if (activeBadge != null) {
                    PiStatusBadge(label = activeBadge, tone = activeBadgeTone, dot = true)
                }
            }
            Text(
                subtitle,
                style = PiTheme.text.meta,
                color = palette.muted,
            )
        }
    }
}

@Composable
private fun UbuntuContainerEngineCard(
    selectedEngine: GuestEngine,
    liveEngine: GuestEngine?,
    availability: Map<GuestEngine, RuntimeSelection.Availability>,
    busy: Boolean,
    checkingRoot: Boolean,
    onSelectEngine: (GuestEngine) -> Unit,
    onRefreshRoot: () -> Unit,
) {
    val palette = PiTheme.palette
    val ordered = listOf(GuestEngine.Tawcroot, GuestEngine.Proot, GuestEngine.Proroot, GuestEngine.Chroot)

    PiCardGroup(
        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
    ) {
        ordered.forEach { engine ->
            item(key = "eng:${engine.name}", contentPadding = PaddingValues(0.dp)) {
                val avail = availability[engine]
                val isSelected = selectedEngine == engine
                val isLive = liveEngine == engine
                val canRun = avail?.available ?: (engine != GuestEngine.Chroot)
                val badgeSpec: Pair<String, Color>? = when {
                    isLive -> tr("运行中", "Live") to palette.success
                    isSelected -> tr("已选择", "Selected") to palette.accent
                    !canRun && engine != GuestEngine.Chroot -> tr("缺组件", "Missing") to palette.error
                    else -> null
                }
                val passiveMeta: String? = when {
                    badgeSpec != null -> null
                    !canRun && engine == GuestEngine.Chroot -> tr("需 Root", "Root needed")
                    engine == GuestEngine.Tawcroot -> tr("推荐", "Recommended")
                    else -> tr("可用", "Ready")
                }
                val description = when (engine) {
                    GuestEngine.Tawcroot -> tr(
                        "静态单二进制容器，无 Root、极低 syscall 开销，适合绝大多数机型。",
                        "Static container binary; rootless with minimal syscall overhead.",
                    )
                    GuestEngine.Proot -> tr(
                        "经典 ptrace 兼容引擎，稳定性最高，适合作为任意设备兜底。",
                        "Classic ptrace container with broadest device compatibility.",
                    )
                    GuestEngine.Proroot -> tr(
                        "实验性用户态 LD_PRELOAD 挂钩，部分内核下更快，失败自动回滚。",
                        "Experimental user-space LD_PRELOAD hook; rolls back automatically on failure.",
                    )
                    GuestEngine.Chroot -> tr(
                        "内核原生 chroot，零转译开销；需要 Magisk / KernelSU / APatch 授予 su。",
                        "Kernel-native chroot with zero translation overhead; requires su root access.",
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piClickable(
                            enabled = !busy && (canRun || engine == GuestEngine.Chroot),
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Click,
                            onClick = { onSelectEngine(engine) },
                        )
                        .padding(ModelsCardPadding),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioDot(selected = isSelected, enabled = canRun || engine == GuestEngine.Chroot)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                RuntimeChoice.displayName(engine),
                                style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                                color = if (canRun || isSelected) palette.text else palette.muted,
                                modifier = Modifier.weight(1f),
                            )
                            if (badgeSpec != null) {
                                PiStatusBadge(
                                    label = badgeSpec.first,
                                    tone = badgeSpec.second,
                                    dot = isLive,
                                )
                            } else if (passiveMeta != null) {
                                Text(
                                    text = passiveMeta,
                                    style = PiTheme.text.meta,
                                    color = if (engine == GuestEngine.Tawcroot) palette.accent else palette.muted,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            description,
                            style = PiTheme.text.meta,
                            color = palette.muted,
                        )
                        if (engine == GuestEngine.Chroot) {
                            Row(
                                modifier = Modifier.padding(top = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val detail = avail?.detail
                                if (!detail.isNullOrBlank()) {
                                    Text(
                                        detail,
                                        style = PiTheme.text.meta,
                                        color = if (canRun) palette.success else palette.muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                } else {
                                    Spacer(Modifier.weight(1f))
                                }
                                PiTextAction(
                                    label = if (checkingRoot) tr("检测中…", "Checking…") else tr("刷新 Root", "Refresh Root"),
                                    enabled = !checkingRoot && !busy,
                                    onClick = onRefreshRoot,
                                )
                            }
                        } else {
                            val detailText = avail?.detail
                            if (!canRun && !detailText.isNullOrBlank()) {
                                Text(
                                    detailText,
                                    style = PiTheme.text.meta,
                                    color = palette.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TermuxNativeExecutionCard(
    fastFacts: RuntimeFacts.FastSnapshot?,
) {
    val palette = PiTheme.palette
    val hookOk = fastFacts?.termuxAptHookInstalled == true
    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    PiIcons.CheckCircle,
                    contentDescription = null,
                    tint = palette.success,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    tr("直接运行在 Android Bionic（零容器转译）", "Direct Android Bionic execution (zero container)"),
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                tr(
                    "通过精确 16 字节重定位（com.termux/files → app.pi/files/tmx），Node.js、git、rg、fd 与全部 pkg 软件直接原生执行，无需 proot / tawcroot。",
                    "Exact 16-byte ELF relocation (com.termux/files -> app.pi/files/tmx) runs Node.js, git, rg, fd, and pkg binaries natively with zero container overhead.",
                ),
                style = PiTheme.text.meta,
                color = palette.muted,
            )
            PiHairline()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    tr("APT / pkg 自动重定位钩子", "APT / pkg auto-relocation hook"),
                    style = PiTheme.text.meta,
                    color = palette.text,
                )
                PiStatusBadge(
                    label = if (hookOk) tr("已启用", "Active") else tr("待修复", "Missing"),
                    tone = if (hookOk) palette.success else palette.warning,
                    dot = hookOk,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    tr("数据隔离与设备桥接", "Data isolation & Android bridge"),
                    style = PiTheme.text.meta,
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                PiMetaLine(
                    items = listOf(tr("独立 home", "Isolated home"), tr("全能力共享", "Shared bridge")),
                    color = palette.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DualSystemStorageCard(
    breakdown: RuntimeFacts.StorageBreakdown?,
    scanning: Boolean,
    clearing: Boolean,
    onRescan: () -> Unit,
    onClearCaches: () -> Unit,
) {
    val palette = PiTheme.palette
    val total = breakdown?.totalBytes ?: 0L
    val ubuntuSys = breakdown?.ubuntuSystemBytes ?: 0L
    val termuxSys = breakdown?.termuxSystemBytes ?: 0L
    val userData = breakdown?.userDataBytes ?: 0L
    val cleanable = breakdown?.cleanableCacheBytes ?: 0L

    val ubuntuColor = palette.accent
    val termuxColor = palette.success
    val userColor = palette.muted
    val cacheColor = palette.warning

    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        tr("双系统总占用", "Total Dual-System Usage"),
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                    Text(
                        when {
                            breakdown != null -> RuntimeFacts.formatBytes(total)
                            scanning -> tr("正在扫描…", "Scanning…")
                            else -> "—"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = palette.text,
                    )
                }
                if (breakdown != null && breakdown.deviceTotalBytes > 0L) {
                    Text(
                        text = tr(
                            "剩余 ${RuntimeFacts.formatBytes(breakdown.deviceAvailableBytes)}",
                            "${RuntimeFacts.formatBytes(breakdown.deviceAvailableBytes)} free",
                        ),
                        style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
            }

            // Proportional segmented bar
            if (total > 0L) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val segs = listOf(
                        ubuntuSys to ubuntuColor,
                        termuxSys to termuxColor,
                        userData to userColor,
                        cleanable to cacheColor,
                    ).filter { it.first > 0L }
                    segs.forEach { (bytes, color) ->
                        val frac = (bytes.toFloat() / total.toFloat()).coerceAtLeast(0.03f)
                        Box(
                            Modifier
                                .weight(frac)
                                .fillMaxHeight()
                                .background(color),
                        )
                    }
                }
            }

            // Category legend
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StorageLegendRow(
                    color = ubuntuColor,
                    label = tr("Ubuntu 24.04 系统与引擎", "Ubuntu 24.04 System & Runtime"),
                    size = breakdown?.let { RuntimeFacts.formatBytes(it.ubuntuSystemBytes) } ?: "—",
                )
                StorageLegendRow(
                    color = termuxColor,
                    label = tr("Termux 原生系统与包", "Termux Native System & Packages"),
                    size = breakdown?.let { RuntimeFacts.formatBytes(it.termuxSystemBytes) } ?: "—",
                )
                StorageLegendRow(
                    color = userColor,
                    label = tr("受保护用户数据（会话 / 设置 / 项目）", "Protected User Data (Sessions / Projects)"),
                    size = breakdown?.let { RuntimeFacts.formatBytes(it.userDataBytes) } ?: "—",
                )
                StorageLegendRow(
                    color = cacheColor,
                    label = tr("可安全清理缓存", "Cleanable Caches"),
                    subtitle = buildCacheSubtitle(breakdown),
                    size = breakdown?.let { RuntimeFacts.formatBytes(it.cleanableCacheBytes) } ?: "—",
                )
            }

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiSecondaryButton(
                    label = if (scanning) tr("扫描中…", "Scanning…") else tr("重新扫描", "Rescan"),
                    leadingIcon = PiIcons.Refresh,
                    enabled = !scanning && !clearing,
                    onClick = onRescan,
                    modifier = Modifier.weight(1f),
                )
                val cleanLabel = when {
                    clearing -> tr("清理中…", "Clearing…")
                    cleanable >= 1024L -> tr("清理缓存 (${RuntimeFacts.formatBytes(cleanable)})", "Clear (${RuntimeFacts.formatBytes(cleanable)})")
                    else -> tr("清理缓存", "Clear Caches")
                }
                if (cleanable >= 1024L * 1024L) {
                    PiPrimaryButton(
                        label = cleanLabel,
                        leadingIcon = PiIcons.Cleaning,
                        enabled = !clearing,
                        onClick = onClearCaches,
                        modifier = Modifier.weight(1.25f),
                    )
                } else {
                    PiSecondaryButton(
                        label = cleanLabel,
                        leadingIcon = PiIcons.Cleaning,
                        enabled = !clearing,
                        onClick = onClearCaches,
                        modifier = Modifier.weight(1.25f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageLegendRow(
    color: Color,
    label: String,
    size: String,
    subtitle: String? = null,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = PiTheme.text.meta,
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            size,
            style = PiTheme.text.monoSmall,
            color = palette.muted,
        )
    }
}

@Composable
private fun RecentIncidentCard(
    lastExit: EngineDiagnostics?,
    failures: List<String>,
    showStderr: Boolean,
    onToggleStderr: () -> Unit,
) {
    val palette = PiTheme.palette
    val cause = lastExit?.let { EngineExitCause.summary(it.exitCode, it.stderr) }
    val stderrText = lastExit?.stderr?.trim().orEmpty()

    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    PiIcons.Error,
                    contentDescription = null,
                    tint = palette.error,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    tr("最近一次异常退出", "Recent Engine Incident"),
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                lastExit?.exitCode?.let { code ->
                    PiStatusBadge(
                        label = tr("退出码 $code", "Exit $code"),
                        tone = if (code == 0) palette.muted else palette.error,
                        dot = code != 0,
                    )
                }
            }
            if (!cause.isNullOrBlank()) {
                Text(cause, style = PiTheme.text.meta, color = palette.text)
            }
            if (failures.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    failures.take(4).forEach { msg ->
                        Text(
                            "• $msg",
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (stderrText.isNotEmpty()) {
                PiTextAction(
                    label = if (showStderr) tr("收起 stderr 尾部输出", "Hide stderr tail") else tr("查看 stderr 尾部输出", "Show stderr tail"),
                    leadingIcon = if (showStderr) PiIcons.ExpandLess else PiIcons.ExpandMore,
                    onClick = onToggleStderr,
                )
                if (showStderr) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        shape = PiShapes.cardInner,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        SelectionContainer {
                            Text(
                                stderrText.takeLast(3000),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(11.dp),
                                style = PiTheme.text.monoSmall,
                                color = palette.text,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsExportCard(
    busy: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onPreview: () -> Unit,
    onSave: () -> Unit,
) {
    val palette = PiTheme.palette
    ModelsCard {
        Column(
            modifier = Modifier.padding(ModelsCardPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        tr("诊断报告", "Diagnostics Report"),
                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.text,
                    )
                    Text(
                        tr(
                            "汇总双系统状态、环境自检、崩溃日志与路径审计，自动脱敏密钥与令牌。",
                            "Collects dual-system state, live self-check, crash logs, and path audit with automatic secret redaction.",
                        ),
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                }
                if (busy) {
                    PiSpinner(size = 16.dp, strokeWidth = 1.8.dp, color = palette.accent)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiSecondaryButton(
                    label = tr("复制", "Copy"),
                    leadingIcon = PiIcons.Copy,
                    enabled = !busy,
                    onClick = onCopy,
                    modifier = Modifier.weight(1f),
                )
                PiSecondaryButton(
                    label = tr("分享", "Share"),
                    leadingIcon = PiIcons.Share,
                    enabled = !busy,
                    onClick = onShare,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PiTextAction(
                    label = tr("预览原文", "Preview"),
                    enabled = !busy,
                    onClick = onPreview,
                )
                PiTextAction(
                    label = tr("保存到 Download", "Save to Downloads"),
                    enabled = !busy,
                    onClick = onSave,
                )
            }
        }
    }
}

@Composable
private fun SystemMaintenanceCard(
    activeSystem: GuestSystem,
    busy: Boolean,
    onRepair: () -> Unit,
    onRebuild: () -> Unit,
) {
    val palette = PiTheme.palette
    val isTermux = activeSystem == GuestSystem.Termux
    PiCardGroup(
        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
    ) {
        item(key = "maint:repair", contentPadding = PaddingValues(0.dp)) {
            MaintenanceRow(
                icon = PiIcons.Build,
                title = if (isTermux) tr("修复 Termux Pi 引擎", "Repair Termux Pi Engine") else tr("无损修复 Ubuntu 运行时", "Repair Ubuntu Runtime"),
                subtitle = if (isTermux) {
                    tr("重解内置 Pi SDK、sdk-host 并校验 APT 重定位钩子，保留 pkg 与用户数据。", "Re-extract Pi SDK, sdk-host & APT hook; keeps pkg packages and user data.")
                } else {
                    tr("重新校验并覆盖内置核心载荷，不删除已装软件与用户数据。", "Re-extract built-in payloads without deleting installed packages or user data.")
                },
                tone = palette.accent,
                enabled = !busy,
                onClick = onRepair,
            )
        }
        item(key = "maint:rebuild", contentPadding = PaddingValues(0.dp)) {
            MaintenanceRow(
                icon = PiIcons.Warning,
                title = if (isTermux) tr("重装 Termux 环境", "Reinstall Termux Environment") else tr("重建 Ubuntu 容器", "Rebuild Ubuntu Container"),
                subtitle = if (isTermux) {
                    tr("清空 tmx/usr 并全新部署；保留 ~/.pi/agent、~/projects 与 Ubuntu。", "Wipes tmx/usr and reinstalls; preserves ~/.pi/agent, ~/projects, and Ubuntu.")
                } else {
                    tr("删除 Ubuntu rootfs 并重新解压；保留 ~/.pi/agent、~/projects 与 Termux。", "Resets Ubuntu rootfs; preserves ~/.pi/agent, ~/projects, and Termux.")
                },
                tone = palette.error,
                enabled = !busy,
                onClick = onRebuild,
            )
        }
    }
}

@Composable
private fun MaintenanceRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tone: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                enabled = enabled,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(ModelsCardPadding),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tone else palette.muted,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) palette.text else palette.muted,
            )
            Text(
                subtitle,
                style = PiTheme.text.meta,
                color = palette.muted,
            )
        }
    }
}

@Composable
private fun BackgroundPermissionsCard(
    status: BackgroundProtection.Status,
    hardeningBusy: Boolean,
    onBatteryClick: () -> Unit,
    onNotificationClick: () -> Unit,
    onChildProcessClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val showThirdRow = status.sdkRequiresPhantomControl || status.rootAvailable || status.shizukuReady
    var userToggledExpanded by remember { mutableStateOf<Boolean?>(null) }
    val expanded = userToggledExpanded ?: !status.allPermissionsReady

    PiCardGroup(
        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
    ) {
        // Header row: single compact line when all ready; expands to segmented 3 system permissions.
        item(key = "bg:header", contentPadding = PaddingValues(0.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Click,
                        onClick = { userToggledExpanded = !expanded },
                    )
                    .padding(horizontal = ModelsCardPadding, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (status.allPermissionsReady) PiIcons.CheckCircle else PiIcons.Warning,
                    contentDescription = null,
                    tint = if (status.allPermissionsReady) palette.success else palette.warning,
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        tr("后台运行权限", "Background Permissions"),
                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                        color = palette.text,
                    )
                    if (!expanded) {
                        val summary = when {
                            status.oomProtectedPids > 0 ->
                                tr("已全部就绪 · Root 内核免杀生效中", "All ready · Root OOM shield active")
                            status.allPermissionsReady ->
                                tr("已全部就绪 · 默认最高后台保护", "All ready · Maximum protection active")
                            else ->
                                tr("点击展开查看缺失的系统权限", "Tap to grant missing system permissions")
                        }
                        Text(
                            summary,
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (status.allPermissionsReady) {
                    PiStatusBadge(
                        label = tr("已就绪", "Ready"),
                        tone = palette.success,
                        dot = true,
                    )
                }
                Icon(
                    imageVector = if (expanded) PiIcons.ExpandLess else PiIcons.ExpandMore,
                    contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        if (expanded) {
            // 1) Ignore Battery Optimizations
            item(key = "bg:battery", contentPadding = PaddingValues(0.dp)) {
                BackgroundPermissionRow(
                    title = tr("忽略电池优化", "Unrestricted Battery"),
                    subtitle = if (status.ignoringBatteryOptimizations) {
                        tr("已允许后台无限制运行（点此可核对厂商省电设置）", "Unrestricted background allowed (tap for OEM settings)")
                    } else {
                        tr("允许后台无限制耗电，防止切出后被系统冻结", "Allow unrestricted battery to stop background freezes")
                    },
                    tagText = if (status.ignoringBatteryOptimizations) tr("已允许", "Allowed") else tr("去开启", "Allow"),
                    tagColor = if (status.ignoringBatteryOptimizations) palette.success else palette.warning,
                    onClick = onBatteryClick,
                )
            }

            // 2) Persistent Foreground Notification
            item(key = "bg:notification", contentPadding = PaddingValues(0.dp)) {
                BackgroundPermissionRow(
                    title = tr("后台常驻通知", "Background Notification"),
                    subtitle = if (status.notificationsEnabled) {
                        tr("前台保活服务已处于最高进程优先级", "Foreground keep-alive service running at top priority")
                    } else {
                        tr("开启通知以维持前台保活服务不被系统降权", "Enable notifications to keep foreground priority")
                    },
                    tagText = if (status.notificationsEnabled) tr("已允许", "Allowed") else tr("去开启", "Allow"),
                    tagColor = if (status.notificationsEnabled) palette.success else palette.warning,
                    onClick = onNotificationClick,
                )
            }

            // 3) Child-Process / Phantom Process Limit (Android 12+ or Root/Shizuku)
            if (showThirdRow) {
                item(key = "bg:child-process", contentPadding = PaddingValues(0.dp)) {
                    val privileged = status.rootAvailable || status.shizukuReady
                    val privilegedDone = status.childProcessProtected && (!status.rootAvailable || status.oomProtectedPids > 0)
                    val thirdSubtitle = when {
                        status.rootAvailable && status.oomProtectedPids > 0 ->
                            tr("已通过 Root 写入内核免杀 (-1000) 并解除子进程限制", "Root OOM shield (-1000) and child-process unlock active")
                        status.rootAvailable ->
                            tr("检测到 Root，点击立即写入内核免杀 (-1000) 并解除限制", "Root detected; tap to apply kernel OOM shield (-1000)")
                        status.shizukuReady && status.phantomMonitorDisabled ->
                            tr("已通过 Shizuku 解除子进程限制并加入后台白名单", "Child-process limit lifted & whitelisted via Shizuku")
                        status.shizukuReady ->
                            tr("检测到 Shizuku，点击一键解除子进程限制", "Shizuku ready; tap to lift child-process limit")
                        status.phantomMonitorDisabled ->
                            tr("已停用系统子进程限制", "Child-process restrictions disabled")
                        else ->
                            tr("在「开发者选项」中打开「停用子进程限制」", "Enable \"Disable child process restrictions\" in Developer Options")
                    }
                    val thirdTagText = when {
                        hardeningBusy -> tr("加固中…", "Applying…")
                        privileged && privilegedDone ->
                            if (status.rootAvailable) tr("Root 已加固", "Root Shield") else tr("Shizuku 已加固", "Shizuku Active")
                        privileged -> tr("一键加固", "Apply")
                        status.phantomMonitorDisabled -> tr("已解除", "Lifted")
                        else -> tr("去设置", "Open")
                    }
                    val thirdTagColor = when {
                        hardeningBusy -> palette.accent
                        privileged && privilegedDone -> palette.success
                        privileged -> palette.accent
                        status.phantomMonitorDisabled -> palette.success
                        else -> palette.warning
                    }
                    BackgroundPermissionRow(
                        title = tr("解除后台子进程限制", "Disable Child-Process Limit"),
                        subtitle = thirdSubtitle,
                        tagText = thirdTagText,
                        tagColor = thirdTagColor,
                        enabled = !hardeningBusy,
                        onClick = onChildProcessClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun BackgroundPermissionRow(
    title: String,
    subtitle: String,
    tagText: String,
    tagColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                enabled = enabled,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                color = palette.text,
            )
            Text(
                subtitle,
                style = PiTheme.text.meta,
                color = palette.muted,
            )
        }
        PiStatusBadge(label = tagText, tone = tagColor)
    }
}

// =============================================================================
// Primitives & Formatters
// =============================================================================

@Composable
private fun RadioDot(selected: Boolean, enabled: Boolean) {
    val palette = PiTheme.palette
    val ringColor = when {
        selected -> palette.accent
        enabled -> palette.borderMuted
        else -> palette.borderMuted.copy(alpha = 0.5f)
    }
    Box(
        modifier = Modifier
            .padding(top = 3.dp)
            .size(18.dp)
            .clip(CircleShape)
            .border(1.5.dp, ringColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(
                Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(palette.accent),
            )
        }
    }
}

@Composable
private fun InfoFactRow(label: String, value: String) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ModelsCardPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            style = PiTheme.text.meta,
            color = palette.muted,
        )
        Text(
            value,
            style = PiTheme.text.monoSmall,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

private fun formatStartupMs(ms: Long): String = when {
    ms < 1000L -> "$ms ms"
    else -> String.format(Locale.US, "%.1f s", ms / 1000.0)
}

private fun buildCacheSubtitle(breakdown: RuntimeFacts.StorageBreakdown?): String? {
    if (breakdown == null) return null
    val parts = buildList {
        if (breakdown.pkgCacheBytes > 0L) {
            add(tr("包缓存 ${RuntimeFacts.formatBytes(breakdown.pkgCacheBytes)}", "pkgs ${RuntimeFacts.formatBytes(breakdown.pkgCacheBytes)}"))
        }
        if (breakdown.scratchCacheBytes > 0L) {
            add(tr("临时 ${RuntimeFacts.formatBytes(breakdown.scratchCacheBytes)}", "tmp ${RuntimeFacts.formatBytes(breakdown.scratchCacheBytes)}"))
        }
        if (breakdown.compileCacheBytes > 0L) {
            add(tr("已保留加速缓存 ${RuntimeFacts.formatBytes(breakdown.compileCacheBytes)}", "kept V8 ${RuntimeFacts.formatBytes(breakdown.compileCacheBytes)}"))
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
